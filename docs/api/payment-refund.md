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

`OmsPortalOrderServiceImpl.paySuccess(...)`（`:389-408`，`@Transactional`）的因果链：
1. 闸门返回 false（第二次回调）⇒ **立刻 `return 0`**，`getDetail`/`updateSkuStock` 根本不执行 ⇒ `pms_sku_stock.stock` 只减一次、`lock_stock` 只释放一次；
2. 闸门返回 true 才 `portalOrderDao.updateSkuStock(orderDetail.getOrderItemList())`（恢复锁定库存并扣真实库存）。
3. 🔴 同一次放行还会**入账积分与成长值**（P-23／批79，`:404-405` 调 `addIntegrationAndGrowth`），且这条副作用**必须连带失效会员缓存**：会员实体是「缓存读优先」，写了库不清缓存 ⇒ 下一单 `getCurrentMember` 仍读到旧分，`getUseIntegrationAmount` 判 `积分不可用`，用户看到的是一条 `code:500` 的拒绝而不是"没到账"。判据 `OrderCalcAndIdempotencyIT.integrationEarnedByPaymentIsSpendableOnTheNextOrder`（`docs/testing.md` §35，两发变异分别钉住"入账"与"失效"这两步）。
另有 `paySuccessByOrderSn(orderSn, payType)`（`:484-496`）：先用 `status=0 AND delete_status=0` 查单，查不到就什么都不做（所以「已支付」的单被再次回调不会走第二条路径扣库存）。
⚠️ 现状：这里 `orderList.get(0)` 取第一条，依赖 `order_sn` 的唯一性（本轮未查该列的索引定义 ⇒ **未验**）。
**已进网**：顺序两打一扣、并发两路一扣、`cancelTimeOutOrder` 不扫已付单 —— `docs/testing.md` §18。

## 3. 主动查单兜底（回调丢了怎么办）

`GET /mall-portal/alipay/query`（`AlipayController.java:66`）→ `AlipayServiceImpl:138-152`，三条分支都**不**直接落账：调用异常（`:138`）→ 只 `log.error`；通道返回成功但本地无单（`:145-147`）→ 拒绝；**金额与订单应付不一致**（`:148-151`，同样 `compareTo`）→ 拒绝。只有全过才复用同一闸门 `paySuccessByOrderSn`（`:152`）。
⇒ 查单与回调共用一把锁，不存在「两条路各扣一次」。

## 4. 退款：入口在后台，五道门 + 一个永不更换的幂等键

**对外入口**（2026-09-22 13:1x 起）：`POST /mall-admin/returnApply/{id}/refund` —— 后台登录后调用，
操作人取当前管理员用户名，作为**审计字段**传给下游（不是鉴权依据）。
**内部执行接口**：`POST /mall-portal/internal/returnApply/{id}/refund`（`OmsPortalInternalRefundController`），
必须带请求头 `X-Mall-Internal-Token`（常量在 `InternalAuthInterceptor.HEADER`）。admin 侧的请求头由
`PortalRefundFeignConfig` 统一注入，不在每个方法上手写；Feign 走 Nacos 服务发现**直连提供者、不经网关**
⇒ 网关的登录态与白名单在这条链上全部不适用，凭据就是唯一的身份来源（机制见 D41）。

`AlipayRefundServiceImpl.refund(applyId, operator)` 的门序（`:59` 起，行号是 2026-09-23 批14 抽出 `RefundChannel` 接缝后的现状；改前那份是 09-22 的 `:49` 起）：

| 顺序 | 门 | 落点 |
|---|---|---|
| ① | 总开关 `alipay.refund.enabled`（**默认 false**）——🔴 批14 起它**不住在服务里了**，改由所选通道自己答：`RefundChannel.ensureUsable()` | 服务侧 `:64` 第一行调用；实现在 `AlipayRefundChannel:78-80`（未开即失败，文案带开关名）。选到 `local` 桩时这一步恒通过 ⇒ 顺序判据由 `RefundStatusGateTest.switchIsCheckedBeforeStatus` 用**真通道 bean**钉住 |
| 🔴 ①′ | **凭据四格就绪**（批297 · A5 新增）：`alipay.gatewayUrl` / `alipay.appId` / `alipay.appPrivateKey` / `alipay.alipayPublicKey` 缺一格、或仍是仓库副本里那串占位值（`CHANGE_ME`、`your appId`、`your alipayPublicKey`、`your appPrivateKey`）⇒ 拒，并**点名缺哪几格** | `AlipayRefundChannel:81-85`（清单函数 `:97-104`）。🔴 它排在 ① 之后、② 之前 ⇒ 与 ④′ 同一条理由：**缺凭据的一方不许占幂等号**（`RefundStatusGateTest.enabledSwitchWithoutCredentialsBindsNothing` 断 `bindings==0` 且 `statusUpdates==0`）。为什么需要这一格：① 与 ①′ 是两个**互相独立**的状态，「开关先置 true、密钥还没换」这种半配会被 ① 读成「通道可用」，然后先占 `RF{applyId}-1`、再撞 SDK 签名异常、最后写 `refund_status=2` —— 报错读起来像代码坏了。同族口径来自 `AliyunSmsChannel.ensureUsable`（`:99-102`，凭据留空即拒） |
| ② | 申请存在 | `:65-68`，`selectRefundContext` 为 null 即失败 |
| ③ | 申请状态必须是 **2 已完成**（`APPLY_FINISHED=2`） | `:73-75`。🔴 原值是 1，而 1 在 `mall.sql:760` 里是「退货中」⇒ 门判错状态、货未收回即可退款，2026-09-22 修正并登记 **T-45**；两侧口径由 `RefundStatusGateTest` 钉住 |
| ④ | 已退成功直接返回上下文（**不再调通道**） | `:76-78` |
| 🔴 ④′ | **退货物流单号非空**（`oms_order_return_apply.company_no`）——**T-48①，本行是批296 补登记的：这道门 09-28 就落进主干了，而这张表一直漏着它**（同族失分见 `原待拍板与移交件 05` 档 A `T-48` 那行把落点写成 `:80`，现役码在 `:83-85`） | `:83-85`，话术 **「退货物流单号为空，不能退款」**。🔴 **位置是判据不是随手放的**：排在 ④ 之后 ⇒ 已退成功的申请被重复查询照旧短路返回，不被这道门打死（`RefundStatusGateTest.alreadyRefundedShortCircuitIsNotBlockedByTrackingGate`）；排在 ⑥ `bindRefundTrade` 之前 ⇒ 挡下的一方**不占幂等号**，否则下次重发会被 ⑥ 读成「正在处理中」而永久退不了款（`emptyTrackingNumberIsRejectedBeforeBindingIdempotencyKey`，null 与 `"   "` 空白串两半都挡）。业务口径 = **拿不到单号就不许出钱**（用户 2026-10-11 02:5x 原话「无物流单号怎么能退呢」）；`selectRefundContext` 那一列的映射由 IT 钉（单测桩读不出漏列） |
| ⑤ | 金额：`returnAmount` 非空且 `> 0`，且**不得超过订单实付 `pay_amount`** | `:86-92`，服务端封顶，不信前端金额 |
| ⑤′ | 🔴 **批14 新增**：号已在库、状态却仍是「已发起(0)」⇒ 先问通道一句 `queryRefunded` 再决定，问到 `TRUE` 只回填状态、**一次都不重发** | `:106-118`（答 `FALSE`/`null` 才按**原幂等号**重发）。钉它的是 `RefundChannelLocalIT.unknownResultIsResolvedByQueryInsteadOfResending`（🔴 变异证明：把那句查单换成 `null` ⇒ 当场红 `expected: 1 / but was: 0`）|
| ⑥ | 幂等号先落库再调通道 + T-47「抢到号（1 行）才允许走到通道」 | `:93-105`（`bindRefundTrade` 的 `WHERE refund_trade_no IS NULL`），`RefundIdempotencyGateTest` |
| 已删 | ~~归属：操作者用户名必须等于申请单的 `member_username`~~ | 原 `:57-59` **整段删除**（拍板 D-1）。管理员名与会员名不是同一身份模型：继续比要么恒定失败，要么退化成"调用方传谁就像谁"的假校验。身份与权限边界改由「内部凭据 + 后台权限」承担，`operator` 只作审计字段 |

### 4.0 T-48① 单号门：售后 SLA 口径与影响面（批296 · 2026-10-11）

**业务承诺（用户 2026-10-11 02:5x 拍板，原话「A3 的无物流单号怎么能退呢」）**：
**没有退货物流单号 = 系统里没有证据证明货真的寄回来了 = 不许出钱**。这条改的是售后的收款前置，
不是退款金额或幂等语义；`status=2 已完成`（后台点过「确认收货」）单独**不再**构成退款条件 ——
它是人工动作，而单号是系统里唯一可机读的那一半证据（两个口径同时成立才退款）。

**报错话术**（逐字，来自 `Asserts.fail` ⇒ 走全局异常体 `{"code":500,"message":"…"}`，不返回 HTTP 500）：

| 落点 | 文案 | 触发形状 |
|---|---|---|
| 退款执行 `AlipayRefundServiceImpl:84` | `退货物流单号为空，不能退款` | `company_no` 为 NULL 或**全空白串**（`isBlank()`，故 `"   "` 也算没填） |
| C 端填单号 `OmsPortalOrderReturnApplyServiceImpl:179` | `退货物流单号不能为空` | 会员往 `/returnApply/{id}/express` 提交空/空白单号 ⇒ 写不进去，也就没法用空串把门骗开 |

**影响面（谁会被这道门挡、有几种合法的满足方式）**：
- 挡的只有**出钱那一跳**：`POST /mall-admin/returnApply/{id}/refund`（→ 内部 `/internal/returnApply/{id}/refund`）。
  🔴 **不挡申请**：`POST /returnApply/create` 时用户还没寄回东西、本来就没有单号，所以 `create` 无此校验（`ServiceImpl:75-97`
  的 non-selective `insert` 也不写这两列）——闸加在执行侧是**刻意的落点**，加在申请侧会把售后入口打死。
- 满足方式**只有两条**，都写同一列 `company_no`，退款门读同一列：
  ① 会员自填 `POST /mall-portal/returnApply/{id}/express`（要求申请状态已是 1 退货中，`:186-188`，值会 `trim()`）；
  ② 后台补录：`POST /mall-admin/returnApply/update/status/{id}` 带 `status=2` + `companyNo`（`mall-admin` ServiceImpl `:78-79`，行号是 MO-D104-2c 改门后的现状；改前那份是 `:73-74`）。
  ⚪ 补录口**只作补录**：它不做任何「填了就额外放行」的语义，也没有第二条绕过路 —— 因为写库与读门是同一列。
- **已退成功的申请不受影响**：门排在幂等短路之后，重复查询照旧直接返回上下文。
- **被挡时不占幂等号**：这是钱的影响面而不是观感问题 —— 若先落号再被挡，重发会永久读到「正在处理中」，
  一笔本该退的款再也退不出去。
- 通道现状：本机 `mall.refund.channel=local`（`alipay.refund.enabled` 保持 `false`）⇒ 上面所有读数都是**形状**，
  🔴 **支付宝真通道未验**，凭据到位前不许把它当「退款成功已实测」。

**判据在哪**（批296 活体复证，两档 + 变异两发，读数见 `docs/testing.md` §101）：
单测 `RefundStatusGateTest` 6 条（含阳性对照 `trackingNumberPresentReachesTheChannel`、顺序
`alreadyRefundedShortCircuitIsNotBlockedByTrackingGate`）；IT `RefundChannelLocalIT` 9 条
（真 MySQL，唯一能证明 `PortalPaymentDao.xml:49` 真把 `company_no` 映射进上下文的一档）。


**契约变更记录**：
- **删除** `POST /mall-portal/returnApply/{id}/refund`（C 端会员自助退款）。删除前复测调用面：
  `mall-app-web` 与 `mall-admin-web` 两仓 `grep -rn refund src` 均 **0 命中**，回归网里没有用例打这条 HTTP 路径。
  不选"保留但恒拒"的理由：留着会让后来人分不清它是否仍然有效，反而更可能被再次接入（D42）。
- **新增** `POST /mall-admin/returnApply/{id}/refund`（后台侧，需登录态，权限层与 `/update/status/{id}` 同一套）。
- **新增内部接口** `POST /mall-portal/internal/returnApply/{id}/refund`（不对公网暴露；缺凭据回**真 HTTP 401**）。守卫只挂在 `/internal/**` 前缀上（`InternalAuthConfig.PATH_PATTERN`），新增内部接口不必逐个登记。

### 4.0-bis 售后申请的状态转移门（MO-D104-2c · 2026-10-17）

`oms_order_return_apply.status`（0 待处理 / 1 退货中 / 2 已完成 / 3 已拒绝，口径见 `document/sql/mall.sql:760`）
**只有后台这一枚写口** = `OmsOrderReturnApplyServiceImpl.updateStatus:50-104`；portal 侧三枚 UPDATE
（`PortalPaymentDao.xml:24-46`）只写 `refund_trade_no/refund_amount/refund_status`，不碰 `status`
⇒ 这张状态机走不走得通，全押在 `updateStatus` 那条 WHERE 上。

| 请求体 `status` | 语义 | 合法来源态（改后） | 为什么是这一档 |
|---|---|---|---|
| 1 | 确认退货 | `0` | C 端填寄回单号只认 1（`OmsPortalOrderReturnApplyServiceImpl:186-188`）⇒ 1 必须是「确认」写出来的 |
| 2 | 完成退货 / 签收（含 T-48① 的后台补录 `:78-79`） | `0`、**`1`** | 退款门只认 2（`AlipayRefundServiceImpl:76`）⇒ 从 1 必须能进 2；`0` 直接完成照旧合法（既有判据 ③ 与补录口都靠它） |
| 3 | 拒绝退货 | `0` | 会员已寄回（1）的单不该由「拒绝」改写 ⇒ 判据 ⑧ 钉住 |
| 其它 | — | 不进 SQL，直接 `return 0`（`:89-90`） | 既有分支一律不动 |

🔴 **本批收正的是一条断链，不是新增限制**：MO-M11-11-2（`aad4112b`，2026-10-15 22:33）补「事务 + 状态门」时把三支一律写成
`WHERE status = 0` ⇒ 「确认退货」把行置成 1 之后，**「完成退货」永久拿 0 行**（后台读到的现象是 `CommonResult.failed()`，
`OmsOrderReturnApplyController:68-72`），而退款门只认 2 ⇒ 走过确认那一跳的单**既结不了也退不了款**。
这正是 **D104 第 2 条代价①**点名的形状（「CAS 让既有合法调用路径拿 0 行 ⇒ 必须回滚那一处并单独重议语义，不是放宽判据」）
⇒ 处置 = 把门改成**按目标态各自的合法来源**（`andStatusIn(legalSourceStatuses)`，`:102`），终态与越权改写照旧全拒。

**判据**：`mall-admin` 的 `OmsReturnApplyGuardIT` 由 5 格 → **8 格**（⑥ 真流程链 `0→1→2` 且第二支不许改写第一支的 `handle_man`；
⑦ 已完成/已拒绝各行三支全拒、整行逐字不动；⑧ 退货中不许被拒绝）。
**三发制读数**（单类跑，⛔ 合跑按用户 10-13 冻结令；log 全在 `.qoder-tmp/d104-2c/`）：判据先行（产品码按字节还原成改前）
**8 跑 / 1 Failures** = 只有 ⑥，逐字 `expected: 1 but was: 0` / 38.78 s → 落码首绿 **8/0/0/0** / 35.30 s →
**M1** 摘整道状态门 ⇒ **恰红 4** = ②③⑦⑧ / 36.02 s → **M2** 把「完成退货」的来源收回到只有 0（= 复刻改前形态）⇒ **恰红 1** = ⑥ / 35.71 s
→ 两刀各按字节还原，回读 sha256 逐字 `aeaa0011cf91ba960e53f755a55e169d6f33beb47186fbd267c897257f2456f8`（= 落码版）→ 复绿 **8/0/0/0** / 36.14 s。
门禁 `mvn -o test` **BUILD SUCCESS / 628**（45+224+48+295+16 / 29.777 s）⇒ 不回退；三格新判据都在 `@Tag("integration")` 类里、
不进门禁档，所以 628 涨 0 是预期（改了产品码但没新增单测档断言）。

⚪ **流程件那句「半途失败整体回滚」本批不适用**（如实写，不勾 ✅）：`updateStatus` 方法体只有**一枚** UPDATE（`:102-103`），
MySQL 单语句本身原子 ⇒ 盘上没有「半截现场」这个可观察对象；而 `@Transactional` 自 `aad4112b` 起就在位（`:49`）。
⛔ 不为此再造第二枚写点（那是发明需求）。同族旁证见 `AGENTS.md` §6.2：本仓两次现证「只断值没变的判据在摘掉 `@Transactional` 后照样全绿」。

### 4.1 真跑读数（2026-09-22 13:4x~13:5x，起 portal:8085 + admin:8080 + gateway:8201；夹具 `oms_order_return_apply id=4`，`status=1`、`refund_trade_no` 原为 NULL）

| 走法 | 结果 |
|---|---|
| 直连 `POST :8085/internal/returnApply/4/refund` **不带凭据** | **真 HTTP 401** + `{"code":401,"message":"缺少内部凭据"}` |
| 同上带**错凭据** | 真 HTTP 401 + `内部凭据无效` |
| 同上带**对凭据** | HTTP 200 + `code:500 退款通道未开启（alipay.refund.enabled=false）…` ⇒ 进到业务层，被总开关挡下 |
| 后台 `POST :8080/returnApply/4/refund`（登录后带 token） | HTTP 200 + `code:500` 同一文案 ⇒ admin→portal Feign 确实带上了凭据且被接受 |
| 后台同一条**不带登录态** | HTTP 200 + `code:401 暂未登录或token已经过期` |
| 阳性对照：`GET :8085/seckill/sessions`、`GET :8080/admin/info`（带 token） | 均 200（否则"本来就不通"会伪装成"鉴权生效"） |
| C 端旧路径 `POST :8085/returnApply/4/refund` | **真 HTTP 404**（Boot 原生体，非 CommonResult）⇒ 删除已生效 |
| **经网关** `POST :8201/mall-portal/internal/...`（哪怕带对凭据） | HTTP 200 + `code:401 暂未登录` ⇒ 凭据不能替代登录态，内部接口经公网入口不可达 |

⚠️ 两点边界：① 本轮跑完回读 `oms_order_return_apply id=4` 的 `refund_trade_no/refund_status/refund_amount` **仍是 NULL** —— 开关挡在「先落号」之前，所以**共享库没被写脏**；② 有这些读数也**不等于退款成功被验过**，`refund_status=1` 的回填要等支付宝沙箱密钥（D42 里 B1 仍等材料），在那之前成功分支一律标 ⚠️ 未验。



**退款单号规则**：`RF{applyId}-{retry}`（`buildRefundTradeNo`，`:44-46`），注释写明「当前只用 1 号，失败重发沿用同一个号，保证通道侧幂等键稳定」——**换号等于二次退款**。落库靠条件更新兜住：
```sql
-- PortalPaymentDao.xml:24-31
UPDATE oms_order_return_apply SET refund_trade_no = #{refundTradeNo}, refund_amount = #{refundAmount}, refund_status = 0
WHERE id = #{applyId} AND refund_trade_no IS NULL
```
⇒ 「先落号再调通道」（`bindRefundTrade` 在 `:87`，整段 `:82-92`）：崩在中间也不会丢幂等键，重跑读到已有 `refund_trade_no` 就不再新建。🔴 **T-47（2026-09-22）**：这里原来不看受影响行数，于是并发下抢输的线程也会往下调通道，"幂等"实际只剩支付宝按 `out_request_no` 去重兜底；现改为 `bind == 0` 即重读上下文 —— 赢家已退成功走幂等短路，否则抛「该退货申请的退款正在处理中，请勿重复提交」，**只有抢到才调通道**（`RefundIdempotencyGateTest` 钉住，含阳性对照 `winningTheBindRaceDoesReachTheChannel`。🔴 批297 现读该类 `Tests run: 4` —— 本文件此前一直写「3 条」，那是 `0c84359`（T-47 那一批）的话，第四条 `unknownResultIsAskedByQueryBeforeBeingResent` 由 `56d1da4`（批14）与 ⑤′ 同批加进来时没登记 ⇒ 数字漂了 9 批，此处按读数更正）。
⚠️ 现状：`updateRefundStatus`（`PortalPaymentDao.xml:33-37`）是**无条件按 id 更新**，状态迁移的约束在调用侧与 SQL 条件（`refund_trade_no IS NULL`）上，不在这一句里。

⚠️ **这张表是 09-22 的读数，今天不再可复现**：那时没有 `mall.refund.channel` 这个键，dev 也只有真通道一条路 ⇒ 「带对凭据」停在总开关。
批14 之后 `application-dev.yml` 配的是 `local` ⇒ 同样四步走法今天会**进到链路并真回填 `refund_status=1`（🔴 钱没动）**。
要在 dev 复现当年那行「被总开关挡下」，得显式把通道切回 `alipay`。

## 4.2 退款结果的两步回填：**号在调用通道之前、状态在通道成功之后**（批297 · A5 读码现证）

A5 那条待办原话是「`refund_trade_no` 成功回调侧回填」。🔴 读码判定：**这一格不需要"补"** —— 本仓的形状是
刻意把「落号」放在调通道**之前**，成功侧只写状态。两处都不在《未验清单》里，它们是已交付的契约：

| 哪一步 | 写什么 | 落点 | 被哪条判据钉着 |
|---|---|---|---|
| 落号（调用之前） | `refund_trade_no = RF{applyId}-1`、`refund_amount`、`refund_status = 0` | 服务 `AlipayRefundServiceImpl:93-105` ⇒ SQL `PortalPaymentDao.xml:24-31`（条件 `AND refund_trade_no IS NULL`，影响 0 行即别人抢到了） | `RefundIdempotencyGateTest`（4 条，含阳性对照）；IT `stubChannelExecutesRefundAndWritesBackTradeNoAndStatus`（`RefundChannelLocalIT:172-184`，断到 `RF{id}-1` 与 `refund_amount` 逐值） |
| 成功回填 | `refund_status = 1` + 按 `order_id` 退券 | `markRefunded` `:133-145` ⇒ SQL `PortalPaymentDao.xml:33-37` | 同上一条 IT 的 `refundStatus(APPLY_OK) == 1`（库里回读，不是服务返回值）；退券两格见 §4.5 |
| 查单兜底回填 | 同上（同一个 `markRefunded`，⛔ 不是第二条写成功态的代码） | `:106-118` 里 `:111` | IT `unknownResultIsResolvedByQueryInsteadOfResending`（`:209-227`：断查单恰好 1 次、**重发 0 次**） |
| 失败/未知 | `refund_status = 2`，**号不换** | `invokeChannel` `:152-172`（异常与 false 两路都写 2） | `:158` 的注释即契约：「单号绝不更换，重发在支付宝侧仍是同一笔退款请求，不会二次退钱」 |

⛔ **不要在成功分支里"再回填一次号"**：换号 = 支付宝把它看成另一笔退款 = 二次出钱。
幂等键只在 `refund_trade_no IS NULL` 那一刻生成一次，之后这一列只读（`buildRefundTradeNo` `:57-59` 只用序号 1）。
这条读码结论是 A5 那格待办的真实边界：**能补的是「凭据就绪」那一问（§4 表 ①′），不是回填本身。**

残余的两处真实边界（不是本批引入的，登记在册）：
① `updateRefundStatus` 是无条件 `WHERE id = ?`（`:33-37`），状态迁移的约束在调用侧与 `refund_trade_no IS NULL` 那半上；
② 真通道的 `queryRefunded` 恒 `null`（`AlipayRefundChannel:140`，`alipay.trade.fastpay.refund.query` 没接），
⇒ 「请求已发出、响应未写回」那个窗口在真通道上只能靠重入时**原号重发**，由支付宝按 `out_request_no` 去重兜底。
🔴 **本行自 MO-D104-3a（2026-10-17）起已过时**：那枚查询接口已接进通道（新口径见 §4.7），但**没有一条一手读数**（凭据不配、开关仍 `false`）⇒ 「兜底能力有了形状，验证仍欠着」。

> 门序表标题仍写「五道门」：①′ 是 ① 那一步（`ensureUsable()`）里的**第二问**，不是第六道业务门 ——
> ①②③④④′⑤⑤′⑥ 的编号与行号保持批296 校准后的现值，⛔ 别再漂一次。

## 4.5 退款与券/积分：✅ **退款成功即退还该单用掉的券**（用户 2026-10-05 裁决，批176 已实施）

**实现（批176）**：退款服务把两条成功路径收进**同一个** `markRefunded(context)`（`AlipayRefundServiceImpl`）——
主链路 `invokeChannel` 与**查单兜底**那条（号已落库、状态停在「已发起」时先问通道）**共用**它 ⇒ ⛔ 不会出现"只有一条路退券"的漏退。
券的退还走 `PortalCouponDao.returnUsedCouponByOrder(orderId)`：`UPDATE sms_coupon_history SET use_status=0, order_id=NULL, order_sn=NULL WHERE order_id=? AND use_status=1`。
🔴 **批337 起这一句成了全仓唯一的退券口**：取消/超时两支原来各走 `updateCouponStatus(...,0,null,null)`（按会员+券模板取 `get(0)`，不带 order_id），
`per_limit>1` 时会翻掉**另一张单**的券，现已并到这一句（见 `docs/api/member-order.md` 的批337 更正块）。

- 🔴 **按 `order_id` 精确回退**（⛔ 不复用取消那支按 `member_id+coupon_id` 取 `get(0)` 的写法 —— 同券多行时会误清"另一张在用行"）。
- 🔴 **条件更新天然幂等**：第二发命中 0 行；且「已退成功」的在 `refund()` 开头就短路返回、**根本进不到**退券那一步（判据②专门钉它）。
- ⚠️ **退还失败不阻断退款**（钱已出门）：只落一条 warn。⇒ 可能出现"退款成功但券仍占用"而当前**没有失败账能看见它**（是否建账见 `docs/decisions.md` **D82①**）。
- 与取消那支同口径：清 `order_id/order_sn`；`use_count` **不动**（券模板计数代表发放量，不随单次退款回退）。
- 判据：`RefundChannelLocalIT` **9 条全绿**（反写后的判据① + 幂等判据②）；门禁 **370** 不动。

### 4.5.2 退款与**积分/成长值**：✅ 退款成功即**同笔冲销**（欠账批② · 2026-10-11 · D95 第二半）

**改前**：退款链路**从来没有**积分/成长值冲销（全仓 `grep 冲销` 零命中）⇒ 钱退了、当初挣的分还在。**改后**：挂在**同一个** `markRefunded(context)` 里，就在退券旁边。

- **只冲一次**：成功态由**无条件写**改成 **CAS** —— `PortalPaymentDao.markRefundSuccessOnce`（`WHERE id=? AND (refund_status IS NULL OR refund_status <> 1)`）⇒ 只有影响 1 行的那一次才做冲销（与 `markPaidByOrderSn` 同形；⛔ 不加第二道"查过没有"）。
- **冲多少**：按 **`return_amount / order_pay_amount` 比例**（退款额是**按订单项**算的 ⇒ 部分退可能；**整单退比例恰为 1、逐值等于订单原值**）；订单/金额读不到 ⇒ 冲 **0**（⛔ 不退化成按全额冲）。
- **冲成负数**：**允许** —— 会员可先花掉积分再退款，截零会让「赚分 → 花分 → 退款」变成**净赚**；负数 = 欠账，花不了。
- 实现 = **同一入口的负数调用**（`UmsMemberService.reverseIntegrationAndGrowth` → `addIntegrationAndGrowth(id,-i,-g)`，⛔ 不是第二套加账路径；等级那条只升不降 ⇒ 不降档）。
- ⚠️ **失败不阻断退款**（钱已出门）：只落一条 warn ⇒ 仍可能"钱退了而积分未冲销"，**当前没有失败账能看见它**（与上面券那条同族的 `D82①`）。
- 判据：`RefundIntegrationReversalTest` **6 条**（单测、零容器）+ `RefundChannelLocalIT` **新增真库一格**（回读 `ums_member` 的**前后差值** −99/−49）⇒ 该类 **9 → 10**。
- ⚠️ **残余**：幂等位是**申请级**的（订单级没有"已冲销"位）⇒ 同一订单多张申请各自退成功会各冲一次；现行流程不可达，根治要 DDL（按 **D92** 四步硬序另议）。

> 🔴🔴 **先读这一行**：用户 10-05 18:5x 裁决「**退款要退券**」并要求**先做**。下面「现状是**不退券**」那一整段是**改前**的读数与判据，
> ⛔ **不得据它去写前端/文档/实现**。反写要点（四条实现 + 幂等两窗口）就在本节下半，可直接照做。

## 4.5.1 改前现状（批168 立的明文口径 + 判据 · 🟡 待反写）

**口径（现状，不是建议）**：一笔退款从受理到钱走完，⛔ **一个券字段都不动**；而**取消/超时**那一支是退券的。
两条链在"券"这件事上不对称，这是**事实描述**，是不是缺陷归业务拍（本批没改语义，只把现状钉成判据）。

| 这一支 | 干了什么 | 证据 |
|---|---|---|
| 退款（`AlipayRefundServiceImpl` + `PortalPaymentDao.xml:24-37`） | 只写 `oms_order_return_apply` 的 `refund_trade_no`/`refund_amount`/`refund_status`；`selectRefundContext` 是显式列清单，上下文里**没有券** | 🔴 现证：退款链 6 个写库落点逐文件搜 `coupon/券/use_status/integration/积分` = **7 个文件逐文件 0 命中**（口径：`grep -icE 'coupon|券|use_status|integration|积分'` 的**出现次数**，Python 复核同数）；阳性对照 = 同一 pattern 在 `OmsPortalOrderServiceImpl.java` **300 处 / 184 行** |
| 取消 / 超时（`OmsPortalOrderServiceImpl.java:452`、`:508`） | 调 `updateCouponStatus(...,0,null,null)`（实现 `:819-836`）⇒ `sms_coupon_history.use_status` 回 0、`order_id`/`order_sn` 清回 NULL | 已进网：`OrderCalcAndIdempotencyIT` 的 P-36 判据（本仓既有） |

**判据（✅ 已实测，本批新增）**：`RefundChannelLocalIT.successfulRefundLeavesTheUsedCouponUntouched` ——
铺一张券 + 一条**正被本单占用**的领取记录（`use_status=1` 且 `order_id` 指向这张单，与取消那支的查找条件同形状），
走完退款到成功 ⇒ 断言 ① `use_status` 仍 1 ② `order_id` 仍等本单 ③ `order_sn` 不变 ④ 券模板 `use_count` 不回退；
🔴 **阳性对照两半**：券行必须先被证"真存在真占用"（否则"没变"可以是"没铺"），且退款自己那两列必须**真的变了**
（`refund_status` NULL→1、幂等号 `RF{applyId}-1` 落库）—— 缺后一半，"券没动"就什么都证明不了。
读数：本类 `Tests run: 8, Failures: 0`（改前 7 条 + 本批 1 条）；变异两发 **R1**（让退款顺手把 `use_status` 改 0）与
**R2**（让退款顺手清 `order_id/order_sn`）各红在对应那格 ⇒ 判据有牙。

**如果哪天要改成"退款也退券"**（登记实现要点，⛔ 本批不做）：
1. 落点是 `AlipayRefundServiceImpl.java:136` 之后（`refunded==true` 才退），🔴 但 `:108` 那条**查单兜底成功**的路径不经过 `:136`
   ⇒ 两处要合进同一个 `settle(applyId, 1)`，否则兜底那一格漏退。
2. ⛔ **不能直接复用取消那支**：`updateCouponStatus` 的守卫（`:824`）按 `(member_id, coupon_id, use_status)` 取 `get(0)`、
   **不按 `order_id` 过滤** ⇒ 同券多张在用时（`per_limit > 1`，见 `docs/decisions.md` **D34**）会误清"另一张正在用的行"。
   要按 `apply.order_id` 精确回退。
3. 幂等窗口：退券写在 `:136` 之后而进程崩在其前 ⇒ 重放被幂等挡回、券**永不退**（漏退）；写在前 ⇒ `refund_status` 仍是 0，
   会走 `:103` 的重发分支**退第二次**。⇒ 这件事必须和退款幂等一起设计，⛔ 不是加一行调用。
4. 同族未决：积分（`use_integration`）同样零退还 —— 那是 **D76/P-23** 那条「入账时点」的下游，一并拍。


## 4.7 退款查单真接口（MO-D104-3a · 2026-10-17 · 🔴 通道未验，只到"形状"这一档）

D104 第 3、4 条把这一件从「不做」改成「建口，但**不翻档**」。原文的正确解法不是拿 `local` 桩跑绿再把
`execute_approved_refund` 的 `enabled` 翻 true（那等于把未验通道登记成已验 = 假绿），而是给真通道补上对账能力。
`document/ops/actions.yaml` 里那枚 `enabled` **仍为 `false`**、`alipay.refund.enabled` 仍为 `false`、三样凭据仍不配。

**决策表**（`AlipayRefundChannel.queryRefunded`，唯一入口在服务侧 `AlipayRefundServiceImpl:112`）：

| 通道拿到的形状 | 答 | 为什么只能这么答 |
|---|---|---|
| `refund_status=REFUND_SUCCESS` | `TRUE` | 这个接口的枚举里只有这一个确定信号 ⇒ 服务侧只回填、不重发 |
| 查询成功但没有 `refund_status` | `null`（说不清） | 🔴 **接口回 10000 只代表"这次查询成功了"，不代表退款成功**；`out_request_no` 与退款时不一致时照样回 10000 但没有退款信息 |
| `refund_status` 是别的值（处理中） | `null` | 官方明写「退款后 10 秒内查询可能还没处理成功、后面又处理成功」⇒ 这不是"没退成"的证据 |
| 查单接口自己失败（`sub_code` 非空） | `null` | 查询失败说明不了钱的位置，⛔ 不许答成 `FALSE` |
| SDK 抛异常（网络/签名断在中途） | `null`，且**不外抛** | 抛出去会把整条退款请求炸在 `:112` 那一跳；「问一句问不出结果」不该变成「这次退款报错」 |

保守方向不会办错钱：`TRUE` 之外的两档在调用侧走的是同一条路（按**同一枚** `out_request_no` 重发，支付宝按号去重），
但反过来把「说不清」读成「已退成功」会直接写出 `refund_status=1` 的假账。

**取证的三档强度**（⛔ 别混着读）：
- **一手（本仓实际依赖的那枚 jar 现证）**：接口名 `alipay.trade.fastpay.refund.query`、请求字段 `out_trade_no`/`out_request_no`、
  响应字段 `refund_status`/`refund_amount` —— 量法是 `javap` 解 `alipay-sdk-java 4.40.630.ALL`
  （`pom.xml:51` 那枚版本，仓在 `E:\apache-maven-3.9.9\repo\com\alipay\sdk\...`）。
  ⚠️ 顺带现证一条容易踩的：这枚 SDK 的 `AlipayResponse.isSuccess()` 读的是 **`subCode` 是否为空**，
  **不是** `code == "10000"`（字节码 `getfield subCode` → `StringUtils.isEmpty`）⇒ 夹具里光设 `code` 会得到恒假的响应。
- **二手（官方文档口径，本仓没有一手读数证实）**：`REFUND_SUCCESS` 这个字面量、以及上面「10000 ≠ 退款成功」「间隔 10 秒」两条。
  出处见本节末。⇒ 落码把它写成**逐值相等**的具名常量（判据 ⑥ 钉住不许 `contains` / 忽略大小写），并注明它是文档口径。
- **零手**：真支付宝到底回什么形状——**一条都没有**（无凭据）。所以本节的每一格都只到"我方代码的形状"这一档。

**判据**：`AlipayRefundChannelQueryTest` **6 格**（默认门禁档，mock `AlipayClient`，零 Spring、零网络）。
四刀变异各有牙：M1 把「接口成功」当「已退」⇒ 恰红 3（②③⑥）；M2 摘 `try/catch` 让异常外抛 ⇒ 恰红 1（⑤）；
M3 把 `out_request_no` 写成订单号 ⇒ 恰红 1（①）；M4 把接口失败答成 `FALSE` ⇒ 恰红 1（④）。

**与既有接缝口径的冲突（就地改判，⛔ 不是遗漏）**：本节推翻的是 **MO-M11 工单 11-1（2026-10-15）** 那句
「`AlipayRefundChannel#queryRefunded` 继续恒 `null`……不许按 SDK 文档猜一个实现塞进去」。当时成立是因为
盘上只有博客口径；D104（2026-10-17，晚两天）明确要求建口，而本批用的**不是**猜的形状——请求/响应字段与接口名都从本仓那枚 jar 现证。
仍然保留的是它的下半句：**转正必须等凭据到位、单独成批、带沙箱一手读数**（`docs/api/payment-refund.md` §6.3 那四格）。

二手出处：阿里云 mPaaS `trade.refund.query` 响应参数表（`refund_status` 枚举值 `REFUND_SUCCESS`、10 秒查询间隔建议）、
支付宝开放平台 `alipay.trade.fastpay.refund.query` 与「如何判断退款成功」支持文档（10000 仅代表接口成功）。

## 4.8 主动查单的通道层与档位登记（P4-3 · 2026-11-23 · 🔴 alipay 通道未验，回放/桩已实测）

**查单侧的通道抽象**（P4-3）：`PayQueryChannel` 接口 + 三个互斥实现，由 `mall.ops.pay-query.channel` 选路
（`local` 桩 / `alipay` 真通道 / `replay` 录制回放；缺省 = 无通道 = 查单口整体 409 失败关闭）。
真适配器 `AlipayPayQueryChannel` 与 `AlipayServiceImpl.query` 的两处刻意区别：**不带**「查单成功即落地支付」副作用
（对账口查单不许顺手把要观察的异常修掉）、成功响应旁路落一行录制件（`PayQueryRecorder`，写失败只告警）。
回放通道 `RecordedReplayPayQueryChannel` 读 JSONL 录制件（样例 `document/fixtures/pay-query-replay-sample.jsonl`），
按 `order_sn` 精确回放、未命中回 null 失败关闭——「不配真凭据也能跑通回放」走的就是它。

**档位 = 诚实标注，⛔ 运行时自动判绿**：响应新增 `channel`（通道自报名）与 `channel_tier`（桩/未验/回放/已验）；
档位全集登记在 `GET /internal/ops/payments/channels`（静态三行 + 当前生效通道）。真通道翻「已验」只有一条路：
人工在真凭据环境跑通并留一手读数（照 §6.3 的勾格纪律），改常量 + 更新本节，不做任何自动检测。

**测试面**：`AlipayPayQueryChannelTest` 4 发 + `RecordedReplayPayQueryChannelTest` 5 发 +
`InternalOpsPayQueryControllerTest` 7 发（全默认门禁档）+ `PayQueryChannelEndpointIT` 3 发（IT 档，replay 端到端）；
变异证明：回放未命中改编造事实 ⇒ 恰红 2（端到端失败关闭发 + 单测 miss 发）。门禁 786→**802**。
local 桩的场景名与 `ops-seed-faults.sql` 逐名核对过（A_CALLBACK_LOST_×3 / A_TX_ROLLBACK_×2 / NORMAL_DELAY_×2 /
PAY_AMOUNT_MISMATCH_×4 全对上），改形制未动任何 case 标签（git diff 现证零变化）。

## 5. 未验与待办清单

| 项 | 状态 |
|---|---|
| 真实支付宝通道（验签成功分支、退款成功分支） | ⚠️ **未验**（无沙箱密钥），只有失败路径与代码证据。🔴 **批14 不许它被勾掉**：本批抽的是接缝，`local` 桩的成功是它自己答应的，一条真通道读数都没有；真通道的退款查询（`alipay.trade.fastpay.refund.query`）也没接——`AlipayRefundChannel.queryRefunded` 恒 `null` 是**刻意**的（没有一手返回形状就不写分支）。🔴 **MO-D104-3a（2026-10-17）改判后半句**：查询接口已接进通道（§4.7），**这一行照旧不许翻绿** —— 新那一半用的仍是 mock 客户端，一手读数还是零 |
| `order_sn` 的唯一索引 | ⚠️ 本轮未查 DDL ⇒ 不写结论 |
| 幂等：顺序/并发/超时扫描不扫已付单 | ✅ **已进网**（`PaymentCallbackIT`，`docs/testing.md` §18） |
| 退款入口后台化（Q9） | ✅ **真跑已实测（2026-09-22 13:4x，§4.1 那张表）**：三条判据各有读数 —— 后台正向（`POST :8080/returnApply/4/refund` 带 token ⇒ `code:500` 那句开关文案 = 进到业务层、Feign 凭据被接受）、会员打的旧路径（真 HTTP 404）、直连 `:8085` 无凭据（真 HTTP 401）。🔴 批297 把这行从 🟡 翻成 ✅ 的依据是**盘上的 §4.1 读数**，不是新跑的一枪；那一档读数量的是**开关挡住之前**的形状，⛔ 别拿它当「退款成功已实测」（那是下面第 1 行，仍然未验）。⚠️ 边界照 §4.1 那句写：这批之后 dev 换成 `local` 桩，同样走法今天会进到链路并真回填 `refund_status=1`（钱没动） |
| 退款成功回写 `refund_status=1` 的通道异步通知 | ⚠️ 本轮读码未见独立回调入口 ⇒ 记为「未确证」，别当已实现。⇒ 所以「请求已发出、响应未写回」那个窗口现在只有**重入时先查单**这一条补账路（`⑤′`），而它对真通道恒答 `null`。🔴 **末半句自 MO-D104-3a 起作废**：真通道那半已接查询接口（§4.7 决策表），补账路从「只能原号重发、靠通道去重」变成「先问一句、问得出 `REFUND_SUCCESS` 就只回填」；⚠️ 但**一手形状仍零读数**，所以这条写的是"能力有了形状"，不是"账能对上了" |
| 退款链路的**形状**（号规则 / 回填 / 不重发 / 两道资损门） | ✅ **09-23 批14 进网**：`RefundChannelLocalIT` 9 条（真 MySQL + `local` 桩 + `@SpringBootTest`；批168/176 各加一条、批296 加单号门一条 ⇒ 本文件此前写的「6 条」是批14 那档的数）+ `RefundChannelSelectionTest` 3 条（prod 拿不到桩）+ 两份 refund 单测换证据形状。🔴 交账口径：这些绿证明的是**我方代码**，桩的读数一律标「通道未验」 |
| 🔴 退款通道的**凭据就绪自检**（①′，批297 新增） | ✅ **我方那一半已实测**（单测 5 条 + 服务侧 1 条，`docs/testing.md` §102）：缺哪几格点名哪几格、占位串不算凭据、缺凭据时**不占幂等号**。**⚠️ 但这一格不把上面第 1 行翻绿** —— 它证明的是「配置读得到」，不是「支付宝收下了这笔」 |
| 退款与券：**不退券** 是现状还是缺陷 | ✅ **用户 2026-10-05 已裁决「退款要退券」，批176 已实施**（§4.5 上半：两条成功路径合进同一个 `markRefunded`，按 `order_id` 精确回退，`RefundChannelLocalIT` 判据①②）。🔴 批297 把这行从 🟡 翻成 ✅，依据是盘上的 §4.5 与 `AlipayRefundServiceImpl:49-51/136` 那三行代码，不是本批新跑的读数。⚠️ 仍未决的同族只剩**积分**（`use_integration` 零退还，归 **D76/P-23**「入账时点」那条，链上第 7 行批299/A4） |
| `updateRefundStatus` 无状态守卫（`WHERE id=?`） | ⚪ 现证登记（批14）：与 `T-42` 同族的「先写再说」形状。本批的查单分支只从状态 0 进入，不构成回退面，但这扇门本身没有闸门 ⇒ 留给统一处置 |

## 6. 🔴「给凭据即完工」清单（批297 · A5 · 用户 2026-10-11 口径）

用户原话（逐字）：**「A5 只要做好功能和业务正常即可，通过的标准就是我只要给真凭据就算完工，但是目前我不给凭证，你只要确保功能正常就算完工。」**
⇒ 本批的完工定义 = **功能与业务正常（用 `local` 桩证明）**，⛔ 不是「通道验通」。这一节是给**凭据到位那一刻**准备的操作单：
🔴 三处、一条命令、四格；⛔ 不许为了跑通把凭据写进文件/提交信息/对话（真值只在 Nacos 的 `ENC(...)` 与环境变量）。

### 6.1 凭据一到，只填这三处

| 处 | 填什么 | 在哪填 | 填错的后果（都有判据钉着） |
|---|---|---|---|
| **1** | 三枚凭据：`alipay.appId`、`alipay.appPrivateKey`、`alipay.alipayPublicKey` | **Nacos 里那枚 `mall-portal` 的 prod/dev dataId**（仓库副本 `config/portal/mall-portal-prod.yaml:33-35` 与 `mall-portal-dev.yaml:33-35` 现在放的是占位串 `your appId` / `your alipayPublicKey` / `CHANGE_ME`(dev) / `your appPrivateKey`(prod)，改副本不生效） | ①′ 当场拒并**点名缺哪几格**（`AlipayRefundChannel:81-85`，配置名用的就是 Nacos 里看得见的写法）；占位串没换掉也算没配（`:57` 那张占位集） |
| **2** | `alipay.refund.enabled: true` | `mall-portal/src/main/resources/application.yml:113-114`（或在 Nacos 覆盖同名键） | 没改 ⇒ 报的是 ① 那句「退款通道未开启（alipay.refund.enabled=false）」，⛔ 别把它读成凭据不对 —— 两句文案不同就是为了让这两种情况分得开 |
| **3** | 通道选择：`mall.refund.channel` 置为 `alipay` | dev 现在写死 `local`（`application-dev.yml:26`）⇒ 要在 dev 打沙箱就改这一行；**prod 不用改**（`application.yml:190` 基线就是 `alipay`，`AlipayRefundChannel:27` 的 `matchIfMissing=true`） | 忘了改 ⇒ 拿的是 `local` 桩，日志里会出现 `【通道未验】local 退款桩生效`（`LocalStubRefundChannel:50`）且 `refund_status` 真被写成 1 而**钱没动**（这条日志就是它的报警器） |

⚪ 还有第四格**不算完工条件**：`alipay.guard.check-seller-id`（`application.yml:110`，现值 `false`，注释写「生产必须置 true 并填 seller-id」）—— 它管的是**支付回调**验签，不在退款链上；退款的成功判据只有 `response.isSuccess()` 一条（`AlipayRefundChannel:129`）。

### 6.2 凭据到位后跑的这一条命令（零花费自检，⛔ 不动钱）

前置：按 §3.9 那两把钥匙起 `mall-portal`（`mall.refund.channel=alipay` + `alipay.refund.enabled=true`），然后——

```bash
MSYS_NO_PATHCONV=1 curl -s -X POST "http://localhost:8085/internal/returnApply/999999999/refund" \
  -H "X-Mall-Internal-Token: ${MALL_INTERNAL_TOKEN}"
```

**读的是返回文案，三种文案对应三处里的哪一处没填**（这条命令不需要真订单、不发支付宝请求、库里也不会多出行 —— 用的是一枚不存在的申请号）：

| 返回的 `message` | 意思 | 下一步 |
|---|---|---|
| `缺少内部凭据` / 真 HTTP 401 | 请求头没带上或 `MALL_INTERNAL_TOKEN` 不对 | 先修凭据之外的这半（守卫与支付宝无关） |
| `退款通道未开启（alipay.refund.enabled=false）…` | 第 **2** 处没生效 | 改 `alipay.refund.enabled` 后重启再看 |
| `支付宝退款凭据未配置完整，缺：alipay.xxx …` | 第 **1** 处漏了文案里点名那几格（含"忘换占位符"） | 照点名补格，四格齐了这条自然消失 |
| `退货申请不存在` | 🔴 **①与①′都过了 = 凭据读得到、通道自检放行** | 可以进 6.3 的第 ② 格 |

⚠️ 最后一行只证明**我方读到了配置**，不证明支付宝收下了这笔 —— 它**不许**用来把 §5 表第一行（真通道）从 ⚠️ 翻绿。

### 6.3 勾这四格才算完工（每格都写清"量哪个读数、落哪个文件"）

| 格 | 判据（沙箱一手读数） | 怎么量 | 现在 |
|---|---|---|---|
| ① | **通道就绪自检放行** | 6.2 那条 curl 回 `退货申请不存在` | 🟡 工装已就位（①′ 有 6 条判据钉着），读数等凭据 |
| ② | **一笔真退款成功** | 沙箱下单并支付 ⇒ `create` 申请 ⇒ `express` 或后台 `status=2` 填 `companyNo`（④′ 那格要过）⇒ 后台 `POST /mall-admin/returnApply/{id}/refund` ⇒ 库里 `refund_status=1`、`refund_amount` 与申请金额逐值相等、响应 `fund_change` 有值 | 🟡 未验（形状由 `RefundChannelLocalIT.stubChannelExecutesRefundAndWritesBackTradeNoAndStatus` 钉，桩的读数按「通道未验」交账） |
| ③ | **同一枚申请再点一次不重复出钱** | 再打一次后台那条 ⇒ 通道调用 0 增量、`refund_trade_no` 逐字仍是 `RF{applyId}-1`、`refund_status` 仍 1；🔴 并用**沙箱控制台的对账单**证只有一笔退款记录（我方计数不能替代通道侧那一格） | 🟡 未验（我方侧由 `alreadyRefundedApplyDoesNotTouchTheChannelAgain` + 服务短路 `:76-78` 钉） |
| ④ | **失败/未知不吞、原号可重发** | 造一次明确失败（金额超实付 ⇒ 服务端挡；或沙箱余额不足 ⇒ 通道答 false）⇒ `refund_status=2`、号不换、再点一次走的是**同一枚** `out_request_no`；支付宝侧对同一 `out_request_no` 只认一笔 | 🟡 未验（我方侧由 `RefundIdempotencyGateTest` 4 条 + `invokeChannel:152-172` 钉） |

🔴 **勾法**：②③④ 三格拿到沙箱一手读数之后，才允许把 §5 表第 1 行「真实支付宝通道（验签成功分支、退款成功分支）」从 ⚠️ 改成 ✅，
并在同一格里写清三时刻（源码 mtime、`target/classes/*.class` mtime、进程 StartTime + PID）与那笔沙箱订单号 —— 只有 ① 的话这格仍然不许勾。
⛔ 也别把 ②③④ 顺手做成「接退款查单」：`alipay.trade.fastpay.refund.query` 是另一件事（`AlipayRefundChannel.queryRefunded` 恒 `null` 是刻意的），要单独成批带判据。
🔴 **MO-D104-3a（2026-10-17）注**：这一条已经**按它自己的要求单独成批做掉了**（§4.7：判据 6 格 + 四刀变异）⇒ 「恒 `null` 是刻意的」那半句作废；
但本句的**结构要求原样保留**，而且它对 ②③④ 仍然生效：**查单那一格绿≠沙箱一手读数**，②③④ 三格该拿的读数一格都没少，`enabled` 也因此照旧 `false`。

---

🔴 **补记（MO-M11 工单 11-1「退款结果查询」复核，2026-10-15，零改码）**：该工单的**local 桩那一半已经存在**
—— `LocalStubRefundChannel#queryRefunded` 有进程内记忆（`settled` + `queryCalls`），把「执行→回填→**查单**」
跑通看形状；相关判据 7 个类 **38 passed**（含 `RefundChannelLocalIT`）。
**真通道那一半仍受凭据阻塞**（⛔ 三样凭据按用户口径不配、`alipay.refund.enabled=false`）⇒
`AlipayRefundChannel#queryRefunded` **继续恒 `null`**（上一条⛔ 的「刻意的」口径不变）：
本仓没有凭据也就**没有一手读数证明过** `alipay.trade.fastpay.refund.query` 的返回形状，
⛔ **不许按 SDK 文档猜一个实现塞进去**（那是"看起来实现了"，与 `docs/operations/` 的「通道未验」纪律冲突）。
要转正必须等凭据到位、单独成批、带沙箱一手读数。

🔴 **本节的「继续恒 `null`」已被 MO-D104-3a（2026-10-17）就地改判**（判据在 `AlipayRefundChannelQueryTest`，口径见 §4.7）：
真查询接口接上了，用的**不是**"照博客猜的形状"——请求/响应字段与接口名都从本仓那枚 `alipay-sdk-java 4.40.630.ALL` 由 `javap` 现证。
本节末半句（**转正要凭据 + 单独成批 + 沙箱一手读数**）照旧生效，且这一批一条一手读数都没拿到。

