# 支付回调与退款链路（加固点、幂等闸门、退款单号规则）

> 素材来源：2026-09-22 09:0x~09:1x 逐文件读码（行号当场核过）。端到端行为证据分两档：**幂等三条已于 2026-09-22 进回归网**（`PaymentCallbackIT` 3 条，见 `docs/testing.md` §18，读数 05:20:56/05:21:42/05:22:29 连跑 3 次全绿）；**真实支付宝通道未验**（无沙箱密钥，验签成功分支与退款成功分支只能靠失败路径 + 单测覆盖，见总计划 §12 阶段三「未验」）。
> 全仓约定：业务失败是 `HTTP 200` + body `code:500`。

## 1. 回调入口与六道校验

入口 `POST /mall-portal/alipay/notify`（`mall-portal/.../controller/AlipayController.java:55`）→ `AlipayServiceImpl.notify(...)`（`.../service/impl/AlipayServiceImpl.java:77`）。顺序与短路点：

| # | 校验 | 落点 | 不通过时 |
|---|---|---|---|
| 1 | **验签**（需要 SDK 与公钥，所以在调用方做，不进 verifier） | `AlipayServiceImpl.java:84-88` | `log.warn` + 直接返回，不落账 |
| 2 | `trade_status == TRADE_SUCCESS` | `AlipayCallbackVerifier.java:28-32` | `Verdict.TRADE_NOT_SUCCESS` |
| 3 | 本地订单存在（按 `out_trade_no`） | `AlipayCallbackVerifier.java:33-35` | `ORDER_NOT_FOUND` |
| 4 | `app_id` 匹配（可关） | `:36-38` | `APP_ID_MISMATCH` |
| 5 | `seller_id` 匹配（**可选**，未配则不判） | `:39-43` | `SELLER_MISMATCH` |
| 6 | 金额存在且 `BigDecimal.compareTo(...) == 0` | `:44-59` | `AMOUNT_MISSING` / `AMOUNT_MISMATCH` |

`Verdict` 共 7 个值（`PASS` + 上面六个）：`AlipayCallbackVerifier.java:14-24`；类注释 `:9-11` 明写职责边界 ——「验签在调用方完成，这里只管这笔钱确实属于这个订单、这个商户、这个应用」。
任一非 `PASS`：`log.error` 带 `verdict`/`out_trade_no`/`total_amount` 后**不落账**（`AlipayServiceImpl.java:94-98`）；全过才 `paySuccessByOrderSn(outTradeNo, 1)`（`:100-101`，注释即「重复回调不会再扣一次库存」）。
🔴 金额一律 `compareTo`，不用 `equals`/`==` —— `BigDecimal.equals` 会因 scale 不同判不等，那是**假阴性**（漏放一笔真钱）。

## 2. 幂等闸门：CAS 在 SQL 里，不在 Java 里

```sql
-- mall-portal/src/main/resources/dao/PortalPaymentDao.xml:14-22
UPDATE oms_order SET status = 1, payment_time = NOW(), pay_type = #{payType}
WHERE id = #{orderId} AND status = 0 AND delete_status = 0
```
`markPaidByOrderSn`（`:4-12`，按 `order_sn` 同形状）。Java 侧只是把「影响行数 > 0」翻译成语义：`PaymentIdempotentGuard.java:22-24`。

`OmsPortalOrderServiceImpl.paySuccess(...)`（`:272-286`，`@Transactional`）的因果链：
1. 闸门返回 false（第二次回调）⇒ **立刻 `return 0`**，`getDetail`/`updateSkuStock` 根本不执行 ⇒ `pms_sku_stock.stock` 只减一次、`lock_stock` 只释放一次；
2. 闸门返回 true 才 `portalOrderDao.updateSkuStock(orderDetail.getOrderItemList())`（恢复锁定库存并扣真实库存）。
另有 `paySuccessByOrderSn(orderSn, payType)`（`:484-496`）：先用 `status=0 AND delete_status=0` 查单，查不到就什么都不做（所以「已支付」的单被再次回调不会走第二条路径扣库存）。
⚠️ 现状：这里 `orderList.get(0)` 取第一条，依赖 `order_sn` 的唯一性（本轮未查该列的索引定义 ⇒ **未验**）。
**已进网**：顺序两打一扣、并发两路一扣、`cancelTimeOutOrder` 不扫已付单 —— `docs/testing.md` §18。

## 3. 主动查单兜底（回调丢了怎么办）

`GET /mall-portal/alipay/query`（`AlipayController.java:66`）→ `AlipayServiceImpl:138-152`，三条分支都**不**直接落账：调用异常（`:138`）→ 只 `log.error`；通道返回成功但本地无单（`:145-147`）→ 拒绝；**金额与订单应付不一致**（`:148-151`，同样 `compareTo`）→ 拒绝。只有全过才复用同一闸门 `paySuccessByOrderSn`（`:152`）。
⇒ 查单与回调共用一把锁，不存在「两条路各扣一次」。

## 4. 退款：五道门 + 一个永不更换的幂等键

入口 **在 C 端**：`POST /mall-portal/returnApply/{id}/refund`（`OmsPortalOrderReturnApplyController.java:45-51`，`@Operation` 文案即「需 `alipay.refund.enabled` 且申请已处理完成」）。🔴 队列 **Q9 已拍板「做」**：把触发权移到后台（`mall-admin` 经 Feign 转调，先例 `mall-auth/.../UmsMemberService.java:12`），因为退款是资损动作，触发权应与「审核退货申请」同侧 —— **本轮只登记，不动它**。

🔴 **2026-09-22 12:09 三件一次定完（D41/D42，本节记的是"将改成什么"，代码未动）**：

- **契约**：后台 `POST /mall-admin/returnApply/{id}/refund`（与既有 `/update/status/{id}` 同风格）→ `@FeignClient("mall-portal")` 打 **`/returnApply/{id}/refund-internal`** + 头 `X-Mall-Internal-Token`。🔴 内部路径与 C 端路径**必须分开**，否则「被摘掉」与「被凭据保护」两种拒法在测试里互相遮蔽。
- **凭据**：`X-Mall-Internal-Token` 走 env + Nacos 同名键、**无默认值、缺失 fail-loud**（先例形状 = `mall-admin/src/main/resources/application.yml:117` 与 portal `:151` 的 `${SA_TOKEN_JWT_SECRET}`，花括号内不带 `:`）。这套同时是 `T-13` 与 ES/DB 单条重建的**同一份机制**，只做一份。
- **C 端这条对外路径：删除**（不留恒拒）。删除面已复测：app 仓与 admin 仓 `grep -rn refund src` 均 **0 命中**，回归网里无用例打它 ⇒ 基线 50 条不动。
- **归属门的去向**：`:57-59` 那层**整段删**（`.refund(` 全仓唯一调用点就是本行入口），第二参数改语义为 operator 只记审计。⇒ 下面「五道门」里的**归属那一档自实施起消失**，改由「内部凭据 + 后台权限」担保。

**⇒ 本文档的变更记录要在 Q9-b 落地那一轮同步改写**（对外少一条 `POST /mall-portal/returnApply/{id}/refund`，多一条 admin 侧入口）。

`AlipayRefundServiceImpl.refund(applyId, operatorMemberUsername)`（`:49-80`）的门：

| 顺序 | 门 | 落点 |
|---|---|---|
| ① | 总开关 `alipay.refund.enabled`（**默认 false**，`:37-38`） | `:50-52` 未开即失败，文案带开关名 |
| ② 申请存在 | `:53-56` | `selectRefundContext` 为 null 即失败 |
| ③ | 归属：操作者用户名必须等于申请单的 `member_username` | `:57-59`（`operatorMemberUsername == null` 也拒 ⇒ 拿不到登录态不给退） |
| ④ | 状态：申请必须「处理完成」`APPLY_FINISHED` | `:60-62` |
| ⑤ | 已退成功直接返回上下文（**不再调通道**） | `:63-65` |
| ⑥ | 金额：`returnAmount` 非空且 `> 0`，且 **不得超过订单实付 `pay_amount`** | `:66-70`（服务端封顶，不信前端金额） |

**退款单号规则**：`RF{applyId}-{retry}`（`:41-46`），注释写明「当前只用 1 号，失败重发沿用同一个号，保证通道侧幂等键稳定」——**换号等于二次退款**。落库靠条件更新兜住：
```sql
-- PortalPaymentDao.xml:24-31
UPDATE oms_order_return_apply SET refund_trade_no = #{refundTradeNo}, refund_amount = #{refundAmount}, refund_status = 0
WHERE id = #{applyId} AND refund_trade_no IS NULL
```
⇒ 「先落号再调通道」（`:71-75`）：崩在中间也不会丢幂等键，重跑读到已有 `refund_trade_no` 就不再新建。
⚠️ 现状：`updateRefundStatus`（`PortalPaymentDao.xml:33-37`）是**无条件按 id 更新**，状态迁移的约束在调用侧与 SQL 条件（`refund_trade_no IS NULL`）上，不在这一句里。

## 5. 未验与待办清单

| 项 | 状态 |
|---|---|
| 真实支付宝通道（验签成功分支、退款成功分支） | ⚠️ **未验**（无沙箱密钥），只有失败路径与代码证据 |
| `order_sn` 的唯一索引 | ⚠️ 本轮未查 DDL ⇒ 不写结论 |
| 幂等：顺序/并发/超时扫描不扫已付单 | ✅ **已进网**（`PaymentCallbackIT`，`docs/testing.md` §18） |
| 退款入口后台化（Q9） | 🟡 **口径已全定**（D41/D42：D-1 整段删归属门、D-2 内部凭据无默认值 fail-loud、D-3 删除 C 端路径），**代码未动** ⇒ 实施与真跑判据在队列 Q9-b/Q9-c |
| 退款成功回写 `refund_status=1` 的通道异步通知 | ⚠️ 本轮读码未见独立回调入口 ⇒ 记为「未确证」，别当已实现 |
