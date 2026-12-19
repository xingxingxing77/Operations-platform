# 会员订单接口（下单 / 订单 / 购物车 / 浏览记录）

> 覆盖 `mall-portal` 的订单域。逐条按 2026-09-21 的代码与真链路实测写，标 `⚠️ 未验` 的是只有读码证据的。
> 响应壳、鉴权形态、分页字段见 [README.md](README.md)；本批修复的取证全表见 [../security-review.md](../security-review.md) §3。

## 0. 测试与调用前提

- 网关根址 `http://localhost:8201/mall-portal`，会员态放 `Authorization: Bearer <token>`（`application.yml:129,147`）。
- 登录 `POST /sso/login`（form 参数 `username`/`password`，BCrypt 校验在 `UmsMemberServiceImpl.java:155`）。
- **归属拒绝的形态**：HTTP 200 + body `code:500` + 断言文本（`Asserts.fail` → `ApiException` → `GlobalExceptionHandler.java:19`），**不是 401/403**。写断言时别看状态码。

## 1. 订单（`/order`）

| 接口 | 鉴权前提 | 归属校验落点 | 备注 |
|---|---|---|---|
| `POST /order/generateConfirmOrder` | 会员登录 | 服务端按当前会员取购物车（`ServiceImpl:74-95`） | — |
| `POST /order/generateOrder` | 会员登录 | 购物车按 `currentMember.getId()` 取（`:107`） | **整体在一个事务里**（`:98`），跨 `lockStock`/`insert`/`insertList`/券/积分/删购物车 6 处写；实测失败时全部回滚。🔴 **批114（2026-10-02）修**：`use_integration` 现在 insert **前**落库 —— 改前只在 insert 后 set（只改内存）⇒ 该列恒 NULL，取消/超时两条退分分支读 DB 恒为 null，**会员下单用掉的积分取消后永不退还**；判据 `OrderCalcAndIdempotencyIT.usedIntegrationIsPersistedAndRefundedOnCancel`（含变异：摘掉即红） |
| `GET /order/list` | 会员登录 | `criteria.andMemberIdEqualTo(member.getId())`（`:404-405`）；🔴 批239 起可选 `keyword` 只**收窄自己那一堆单**（见 §1.5） | — |
| `GET /order/detail/{orderId}` | 会员登录 | ✅ 本轮补：入口先 `checkOrderOwner`（`:441`） | 改前 A 可读 B 的订单；改后不存在/非本人都是 `code:500` |
| `POST /order/cancelUserOrder` | 会员登录 | ✅ 本轮补：Service `cancelOrder(Long)` 内先校验归属再带 memberId 取消（`:325-330`） | 改前 A 能把 B 的待付单置 4 |
| `POST /order/cancelOrder` | 会员登录 | ✅ 本轮补：投递延时消息**之前**校验归属（`Controller:52`） | 这是「投他人单让别人订单被取消」的入口 |
| `POST /order/confirmReceiveOrder` | 会员登录 | 已有（`:380-388`）；🔴 **MO-M11 工单 11-3 起改为条件更新**（见下） | 改前「读 status==2 校验 → `updateByPrimaryKey` 全行覆盖」⇒ **并发两发都能过校验、都能成功**；改后 `WHERE id=? AND status=2 AND delete_status=0` 只让一发拿到 1 行 |
| `POST /order/deleteOrder` | 会员登录 | 已有（`:453-458`） | 只软删已完成/已关闭 |
| `POST /order/paySuccess` | 🔴 **不再对会员开放** | 见 §1.1 | — |
| `POST /order/cancelTimeOutOrder` | 🔴 **不再对会员开放** | 见 §1.1 | — |

> 🔴 **MO-M11 工单汇总（业务写口守卫补齐，5 条）**：本页涉及的两条改在这里 ——
> **11-3 收货改 CAS**：`confirmReceiveOrder` 由 `updateByPrimaryKey`（按 id 全行覆盖）改为
> `WHERE id=? AND status=2 AND delete_status=0` 条件更新（0 行 ⇒ 同口径 `Asserts.fail("该订单还未发货！")`）。
> 判据：`ConfirmReceiveOrderCasIT`（**5 格**，含**并发恰一次**——改前实测 `expected 1 but was 2`）。🔴 **MO-D104-2a（10-17）变异读数补档**：摘 CAS 谓词 ⇒ 恰红并发那一格；只摘「0 行 ⇒ 拒绝」兜底 ⇒ 也只红并发那一格；**同时**摘前置校验与兜底（保留条件更新本身）⇒ 红 4 格（未发货/已收货/并发/顺序两发）。⇒ 现证结构事实：`confirmReceiveOrder` 的**前置校验与 CAS 兜底互为同口径双保险**，单摘任一枚前三格都不红，所以「第二发被挡且 `receive_time` 逐字同值」这条要靠双摘才见牙（新增的第 ⑤ 格即钉这条，且先断 `receive_time` 非 null）。
> **11-5 超时关单转正**：§1.1 那条 dev 专用的 `/order/cancelTimeOutOrder` 已另开**受控口**
> `POST /internal/ops/orders/timeout-cancel`（`/internal/**` 前缀门要 `X-Mall-Internal-Token` +
> `mall.ops.enabled` 门控注册），业务语义一行不改。判据：`InternalOpsTimeoutCancelIT`（6 格）。
> 🔴 **2026-10-16 MO-M11card4 补**：该口现收**可选** body `{ "batch_limit": 1~500 }`（注册表
> `run_timeout_cancel_sweep.params_schema` 声明的那枚）—— 有它 = **本轮有界扫描**（最多关这么多单、
> 其余留待下一轮），体缺席 = 逐字退回原全扫语义；越界/非整数 ⇒ `code:404` 校验失败且**不触发扫描**。
> `mall-admin` 网关（`PortalOpsClient#timeoutCancelSweep`）下发的就是这个冻结值（取自计划 `params`）。
> 该动作已翻 `enabled=true`，判定集 = 验证器 **W1**（以「执行行 `create_time − normal_order_overtime`」
> 为界重跑扫描谓词、残余必须为 0）+ **V6**。
> 另两条不属本页：**11-4 后台软删补状态门**（`mall-admin` 的 `OmsOrderServiceImpl#delete` 补
> `status IN (3,4)`，与 §1 里会员侧 `POST /order/deleteOrder` 同口径；判据 `OmsOrderSoftDeleteGuardIT`）、
> **11-2 退货处理状态门 + 事务**（见 [t48-return-tracking-guard-design.md](../backend/t48-return-tracking-guard-design.md)）。
> 🔴 **`enabled` 翻转现状（2026-10-16 MO-M11card4 更正）**：**11-5 对应的 `run_timeout_cancel_sweep` 已翻 `enabled=true`**（网关执行器 + 判定集 W1/V6 + 组 18 IT，卡 M11 第五件）；11-2 / 11-3 / 11-4 三条的 `enabled` **仍未翻**（横门 8.13 十条未过）。
> 🔴 **档位补记（MO-M11 复算，2026-10-18）**：11-1~11-4 的守卫/写口已由 `D104-3a` / `D104-2c` / `D104-2a` / `D104-2b` 落码 ⇒ 注册表四行从 `needs_api`/`needs_guard` 按现形改为 **`candidate`**（`enabled` 仍 `false`：缺 HTTP 档 + 审批链端到端）；`needs_guard` 这一档自此无住户。判据 = `ActionRegistryIT` 四格（2026-10-18 首绿 17/0/0/0，四刀各恰红一格）。

### 1.1 两条 dev 专用端点（D30）

`/order/paySuccess`（模拟支付，本人待付单免付即置已支付并真实扣库存）与 `/order/cancelTimeOutOrder`（**扫全站**超时单并一次性关闭）整体移入 `OmsPortalOrderDevOpsController.java`，由 `@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")`（`:24`）决定**映射是否存在**：

| 键 | 基线 `application.yml` | `application-dev.yml` | 实测行为 |
|---|---|---|---|
| `mall.order.dev-endpoints.enabled` | `false`（`:156-157`） | `true`（`:17-18`） | 开：本人调 `paySuccess` → `code:200 支付成功`、非本人 → `code:500`；关：**HTTP 404**（其余会员接口不受影响） |

- 真支付宝回调**不走这两条**：`AlipayServiceImpl.java:101,152` → `paySuccessByOrderSn` → Service `paySuccess`，门控不影响生产支付。
- 🔴 **`cancelTimeOutOrder` 的 `data` 自 2026-09-23 批4 起是「本轮真关掉的单数」**（改前恒 `null`，因为控制器把服务层返回值丢了）：`code:200 + data=N + message="已取消超时订单 N 单"`，`N=0` 也照实回 `0`（不是 `null`）。⚠️ 该响应体形状**只由零容器单测 `OmsPortalOrderDevOpsControllerTest`（两条）钉住，HTTP 端到端半边本轮未复测**（要起 portal 且开 `mall.order.dev-endpoints.enabled`，本批是零 JVM 的 C 档）。
- 前端 `mall-app-web/src/pages/money/pay.vue:41,100-104` 在 `VITE_USE_ALIPAY!=='true'` 时依赖 `/order/paySuccess` → **联调必须用 dev 配置起 portal**。
- 🔴 **门控的代价（2026-10-01 批104 更正：这一格已不是"没有任何入口"）**：`dev-endpoints` 门控只关掉 **HTTP 入口** —— `/order/paySuccess`、`/order/cancelTimeOutOrder` 在 prod 是 404（`mall.order.dev-endpoints.enabled` 基线 `false`）；但**超时取消的兜底定时器在 prod 是开的**：`OrderTimeOutCancelTask` 的 `@Component` 已由「注释掉」换成配置门控（`@ConditionalOnProperty(mall.order.timeout-cancel.enabled)`），`application-prod.yml:15` = `true`（**D47**／2026-09-23 批14 前置）。~~prod 里超时取消没有任何入口（`OrderTimeOutCancelTask.java:13` 的 `@Component` 是注释掉的）~~ 旧口径存档 —— 那是 2026-09-21 `dev-endpoints` 门控刚落地时的账，`D47` 当晚已补；详情见 `../decisions.md` `D30` 代价①（现带更正）与「已知未做」表。

### 1.2 取消订单的两层归属与 MQ 语义

`OmsPortalOrderService.java:49,56` 有两个签名，语义**不同**：

- `cancelOrder(Long orderId)` —— HTTP 语义：先 `checkOrderOwner`，再带当前会员 id 走过滤（`ServiceImpl:325-330`）。
- `cancelOrder(Long orderId, Long memberId)` —— `memberId != null` 时把它并进查询条件（`:335-340`，判空在 `:338`）；`memberId == null` 表示**系统发起**，不限归属。`CancelOrderReceiver.java:22` 传的就是 `null`，因为 MQ 消费线程没有请求上下文，`getCurrentMember()` 会 NPE。

⚠️ **第二层（memberId 过滤）没有对外入口，只有代码证据** —— 它是给「绕过 HTTP 直调 Service」兜底的，等 Q5-B6 用单测固化。

### 1.3 订单来源位 `sourceType`（批55 P-18 + **P-18b 秒杀那条也接上**，09-30，零 DDL）

**两个下单口都吃这个入参**（口径**同一份**，实现 = `portal/util/OrderSourceType.normalize`）：
`POST /order/generateOrder` 的 `OrderParam` 与 **`POST /seckill/grab` 的 `SeckillGrabParam`** 各多一个**可选** `sourceType`
（语义沿用列注释：`0->PC订单 / 1->app订单`）。改前三处事实：
`OmsPortalOrderServiceImpl.java:152` 写死 `setSourceType(1)` ⇒ ① PC 单与 H5 单在库里长得一样；② 后台那条过滤（`OmsOrderQueryParam.java:22` + `OmsOrderDao.xml:21`）
与 admin-web 的「来源」下拉（`views/oms/order/index.vue:100,338`）**自打有 portal 就一直筛不出 PC 单** —— 不是筛错，是那列压根没有 0。

四条口径：
1. 🔴 **不传 = 仍然是 1**。这条改的是"能不能分开"，不是"默认值"⇒ H5 与任何没改的调用方行为逐字不变（判据②专门钉这个，它是兼容性的阳性对照）。
2. **只认 0/1**，别的值 `Asserts.fail("订单来源只能是 0（PC）或 1（app）")` ⇒ `HTTP 200 + code:500`，且守卫排在任何写之前（库里零新增，判据③）。
   ⚪ 为什么不"未知就归成 0"：悄悄改写等于把"分不清"变成"分错"，后者更难查。
3. ⚠️ **它是统计口径，不是安全边界**：值由客户端自报，服务端不做真伪判断（要判来源得靠 UA/凭据那一层，本仓没有）。拿它做风控或权限依据是误用。
4. 🔴 **与 orderSn 有耦合**：`generateOrderSn`（`:727`）的第 9~10 位就是这一列（`%02d`）⇒ **PC 单编号平台位是 `00`**、不传仍是 `01`。
   现证全仓 IT 里 `orderSn` 只有"反查订单 id"与"列表要含这一字段"两类用法，没有按编号内容做判据的 ⇒ 平台位变化不撞既有判据（`OrderCalcAndIdempotencyIT` 11 条全绿）。

判据：`OrderCalcAndIdempotencyIT` P-18①②③（8→11 条 / 60.04 s / F=E=skip=0）+ 三把变异 K1（默认档翻成 0）/ K2（撤掉脏值那一支）/ K3（退回写死 1）。
🟡 **同族第二处没改**：`seckill/SeckillOrderWriter.java:122` 仍写死 1 ⇒ **秒杀的 PC 单还是被标成 app**（登记为前端仓 `plan/04` 的 **P-18b**，
本轮刻意避开另一枚会话正在改的 `seckill/` 包）。

🔴 **2026-09-30 翻面（P-18b 已交）**：上面那句的前提**已不成立** —— `SeckillOrderWriter.buildOrder` 不再写死，
改吃 `SeckillGrabParam.sourceType`（入参链 `SeckillController.grab` → `SeckillTradeService.grab` → `place/buildOrder`），
归一实现与普通下单**同一份**（`portal/util/OrderSourceType`）。
两条口的三条口径（不传=1 / 只认 0/1 / 守卫在任何写之前）**逐条相同**；秒杀侧的守卫刻意放在 `grab` 的入参门禁里，
⛔ 不拖到 `buildOrder`（那时 Redis 配额 CAS 与 purchase 落库都已经发生了）。
判据见 `SeckillConcurrencyIT` 的 `p18b*` 三条（真 HTTP 真链路：带 0 落 0 / 不传落 1 / 脏值拒且库里零新增）。

### 1.4 券核销的订单绑定（批81 P-36，2026-10-01，零 DDL）

`sms_coupon_history.order_id` / `order_sn` 两列一直存在，但 `updateCouponStatus`（`OmsPortalOrderServiceImpl.java:807`）
改前只写 `use_time` / `use_status` ⇒ 券被订单核销后**不知道用在哪一单**：`/member/coupon/listHistory` 回的
`orderId` / `orderSn` 两键恒为 `null`，会员侧「领取记录」里已经画好的「用在哪单」那一格**永不渲染**（列是死的）。

现行为三条：

1. **核销**（建单成功后 `:194`）把 `order_id` / `order_sn` 写成这一单的值（订单对象在手：`order.getId()` / `order.getOrderSn()`）。
2. **退券**两支（超时取消 `:442`、会员取消 `:498`）传 `null` ⇒ 两列**清回 NULL**。不清更坏：它会把一张
   已取消的单当成"用在哪单"画出来。
3. 🔴 实现必须用 `updateByPrimaryKey`，⛔ **不能**用 `updateByPrimaryKeySelective` —— 后者"非空才写"，
   传 `null` 等于这一列**不更新**，退券根本清不掉（变异 M2 专门钉这支）。

🔴 **批337 更正上面第 2、3 条（那是 P-36 当时的读数，今天行为已变）**：`updateCouponStatus` 这一个口子**同时**管核销与退券，
而退券那一支的选行条件是（会员, 券模板, 已使用）取 `get(0)` —— **不带 order_id**。同一张模板领了两张
（`per_limit>1`，`insertHistoryIfQuotaLeft` 明确支持多领）挂在两张在途订单上时，取消 A 单翻掉的是 **B 单** 那张券：
B 单的折扣还留在订单上、券却回到「未使用」可以再花一次，A 单自己那张仍挂着「已使用」。
现在的三条：① 核销 = `bindCouponToOrder`（原口子只留这一支，`get(0)` 在这里合法：两张未使用挑哪张都对、挑中即挂单，
⛔ 别顺手"优化"）；② 退券 = 超时取消与会员取消两支都走 `returnCouponByOrder(orderId, couponId)`，
底层是**退款那支已在跑的** `PortalCouponDao.returnUsedCouponByOrder`（`UPDATE ... WHERE order_id=? AND use_status=1`，
清 `order_id`/`order_sn` 由 SQL 做，条件更新天然幂等）；③ 上面第 3 条那句「必须 updateByPrimaryKey」的约束随退券那支一起消失，
核销支只写非空值，用哪句都一样。判据：`CouponReleaseByOrderTest` 4 条（含"旧的 mapper 逐条改写路径一次都不碰"那半，
以及状态 CAS 输掉时不放券的阳性对照）；变异 M5（`returnCouponByOrder` 恒早退）⇒ 红 2/4。

判据：`OrderCalcAndIdempotencyIT` **15** 条（14→15：新增 `cancellingOrderClearsCouponOrderBinding`；原券用例补两条挂单断言）
+ 两把变异 M1（核销那支传 `null,null` ⇒ 两条挂单断言红）/ M2（改回 `...Selective` ⇒ 退券那条红在 `expected: null, but was: "<orderId>"`）。
✅ **真链路活体**（本机 portal `:8085` + 云机库）：下单后 `sms_coupon_history` = `use_status=1 | order_id=178 | order_sn=202610010100000001`
（与 `oms_order` 那行逐字同），取消后 = `0 | NULL | NULL`；探针行已清、`pms_sku_stock` id 98/102 证据行未动。
⚠️ 三模块 IT 合跑本轮未取数 ⇒ 合计由 **171 推算 172**（`portal 141→142` 是本类实测的单类增量，不是合跑读数）。

### 1.5 `GET /order/list` 的订单号搜索（批239 · P-42 G-18，零 DDL、零新增网关放行）

`GET /order/list?status=&pageNum=&pageSize=&keyword=` —— 🔴 `keyword` 是**可选**参数：不传、传空串、纯空白都等价于改前行为（逐字同结果），
所以既有调用方（H5 订单页、admin 侧的内部口）一行都不必改。落点：`OmsPortalOrderController.java:73-81`（`@RequestParam(required = false) String keyword`）
→ `OmsPortalOrderServiceImpl.java:652`（`list` 四参版只是 `keyword=null` 的别名）→ `:676 listForMember(...)`，筛选那三行在 `:691-695`。

口径三条（前端按这个写，别猜）：

- **归属只从登录态来**：`andMemberIdEqualTo(member.getId())` 与 `keyword` 是 **AND** 关系 ⇒ `keyword` 只能收窄"我自己那一堆单"，⛔ 不存在"输别人的单号就能看到别人的单"（判据第 4 发专门拿 B 的订单号去 A 的会话里搜，断言 `total=0`）。
- **`LIKE` 的两个通配符和转义符本身先转掉**（`:695`：先 `\`→`\\`，再 `%`→`\%`、`_`→`\_`）⇒ 用户输 `O2024%` 搜的是**字面量**，不会因输入带 `%` 变成"整张表都算命中"。
  ⚠️ 靠的是 MySQL 的**默认转义符就是反斜杠**（`Example` 生成的 `LIKE` 不带 `ESCAPE` 子句也能生效）——换库/换方言时这条要重新验，别当通用 SQL 性质。
- **匹配的是 `oms_order.order_sn`，不是商品名、不是 id**：`status` 与 `keyword` 可叠加（先按状态分 tab 再按单号搜就是这个形状）。

判据：`CommentReadAndOrderSearchIT.orderListKeywordNarrowingIsSafe`（含"带 `%`/`_` 的字面量输入"两发判别样本）+ 变异 M1（摘掉转义 ⇒ 红）。
🔴 **live 档的口径要说准（批240）**：真链路上只验到「`keyword` 可达、不报 SQL 错、分页壳正常、匿名被挡在 `code:401`」——
那一枪的探针会员**名下没有订单** ⇒ 传 `keyword` 与不传**两侧都 `total=0`，这不构成筛选判别**（按 §6.1 属"数到 0"那类假绿形状）。
判别力（命中 1 行、`%`/`_` 当字面量、B 搜 A 的单号得 0 行）**只有 IT 档实测**；要补 live 得真下一单（改库存 + 写订单行），属另一次授权。取证 `logs/2026-10-08-批240-批239三把读口的网关档.md` §二.6。
取证 `logs/2026-10-08-批239-P42纯读口三件.md`。

## 2. 购物车（`/cart`）

| 接口 | 归属校验 | 备注 |
|---|---|---|
| `POST /cart/add` | 服务端覆写 `memberId` + 🔴 核商品/规格真存在 + 🔴 **价格与身份列由服务端回填**（`OmsCartItemServiceImpl.java:48`→`loadVerifiedSnapshot:83`→`applyServerSnapshot:126`） | 所以不存在「往别人车里塞商品」，不存在「插一条指向空气的行」（代价见 §4 末条），也**不存在「客户端自己定价格」**（见 §2.1）。🔴 **批239 起 `data` 从「一个数字」变成对象**（见 §2.2） |
| `POST /cart/update/attr` | ✅ 条件更新带 `memberId` + `delete_status=0`，0 行则不新增并返回 0（`:212`）；🔴 它内部走的就是 `add` ⇒ 价格回填这条写口共用（`OmsCartItemServiceImplTest` 之外，`OwnershipGuardIT` 第 5 条按真 HTTP 钉住） | 改前按主键软删且**硬编码 `return 1`** → 越权失败也报成功；改前那次提交的 `price` 也会原样入库 |
| `POST /cart/delete`、`/cart/clear`、`/cart/update/quantity` | 已有 memberId 条件（`:104-110`、`:94-101`、`:131-137`） | — |
| `GET /cart/list/promotion` | 按当前会员取 | 满减分摊的计算口径见 §4；🔴 算不出优惠的行按 §4 末条**降级返回**，不再整页 500 |

🔴 **`/cart/add` 的四种拒绝**（前三种 09-26 实测、第四种 2026-10-02 批115 补，全是 `HTTP 200` + 业务壳，不是 HTTP 4xx）：没带 `productId` ⇒ `"请选择商品"`；商品行不存在 ⇒ `"商品不存在"`；带了 `productSkuId` 但该规格不存在**或不挂在这个商品下** ⇒ `"商品规格不存在"`；`quantity` 缺省/为 0/为负 ⇒ `"购买数量必须大于 0"`（改前 null 会在合并分支拆箱 NPE、0/负 会写出「0 件/负件」的脏行）。
⚪ 故意**不**核 `delete_status`/`publish_status`：那是「能不能下单」的口径，归下单链路；本条要堵的只是「一个错入参把这个会员的购物车页长期打死」。

### 2.1 车行的价格与身份列归服务端（批33 P-25，09-26 22:3x~23:0x 一手读数）

`POST /cart/add` 收的是 `@RequestBody OmsCartItem`，改前除 `memberId`/`memberNickname`/`deleteStatus` 三列外**原样入库**，
于是"客户端给多少就是多少"。真发一发的两端对照（同一发请求、同一工装 `.qoder-tmp/b33-p25-probe.py`，规格 99 现价 2999.00）：

| 库里那一行 | 改前（`before`） | 改后（`after`） |
|---|---|---|
| `price` | `0.01`（= 客户端给的） | `2999.00`（= 规格现价） |
| `product_name` | `客户端瞎写的商品名` | `小米8 全面屏游戏智能手机 6GB+64GB 黑色 全网通4G 双卡双待` |
| `product_category_id` | `1`（客户端给的；真值 19） | `19` |
| `product_sku_code` | `CLIENT-SKU-CODE` | `201808270027002` |
| `/order/calcAmount` 的 `totalAmount` | `0.01` | `2999.0` |

🔴 **危害不止"一分钱买手机"**：`product_category_id` 是分类券判定用的键（`SmsCouponProductCategoryRelation`），
能改成任何分类就等于让这一行去蹭它不该蹭的券 —— 台账里那条 `payAmount=-199.99` 走的正是「压小总价 + 蹭一张面额大于总价的券」这两步。

口径三条（前端要按这个写契约，别猜）：

- **覆盖是无条件的**：不做「库里为 NULL 就留着客户端那份」这种兜底，那等于把洞留在最坏的一支上。
  现读依据（`pms_product` 38 行的 name/pic/sub_title/brand_name/product_sn/product_category_id/price 全部零 NULL；
  `pms_sku_stock` 96 行的 price/sku_code 零 NULL）⇒ 覆盖成 NULL 这种事在现网不会发生。
  唯 `pms_sku_stock.pic` 有 54/96 为 NULL，所以那一列单独走「规格图空则用商品图」——这是数据形态决定的，不是后门。
- **两张表都没价就拒**：回 `HTTP 200` + `code:500` + `"商品价格未设置，暂时无法加入购物车"`（现网 0 行会命中，写它只是不留兜底路径）。
- **`productAttr` 与 `quantity` 仍归客户端**：前者是买家勾选的规格描述串（服务端无可派生等价物），后者本来就是意图；
  两条都不参与金额与券判定。⚪ 除这两列以外别再往 `/cart/add` 的 body 里塞业务字段并指望它生效。

⚠️ 一条**语义**要认：入库的仍是「加购那一刻的服务端价」，不是每次读购物车都重算 ——
商品改价后老车行仍显示旧价（无促销那条分支 `OmsPromotionServiceImpl.handleNoReduce` 用的是车行快照），
这是价格快照设计，不是漏洞；本批只把「快照的来源」从客户端换成了服务端。要改成"实时跟价"得先定口径，不在本批。

### 2.2 `POST /cart/add` 的返回体（批239 · P-42 G-12）：`data` 由数字变成对象

改前 `data` 是**影响行数这一个数字**（`CommonResult.success(1)` 的形状）⇒ 前端加完购拿不到 `cartId`，
「立即购买」这类流程只能再按 `productId`+`productSkuId` 反查一遍购物车（兄弟仓 `mall-agent-web` 的 `plan/04` 里 G-12 那条就是这个）。

现在（`OmsCartItemController.java:33-50`，读回那一行走 `OmsCartItemServiceImpl.addAndReturn:87-94`）：

```json
{"code":200,"message":"操作成功","data":{"count":1,"cartId":123,"quantity":2,"productSkuId":99}}
```

- ⛔ **旧键 `count` 刻意保留且语义不变**（还是影响行数）：把老键改名会静默打死只读 `data` 这个数字的调用方，而新增三个键才是这次要解决的问题。
- `cartId` 取自 `getCartItem(cartItem)` —— 与 `add` 判定"是不是已存在那一行"用的是**同一个条件、同一个方法**，所以不存在"回出来的 id 不是刚加的那一行"。
  读不到就 `Asserts.fail("加购成功但读不到那一行，请到购物车页刷新后重试")`（`HTTP 200` + `code:500`），⛔ 不回 `data:null` 让前端自己猜。
- ⚠️ `addAndReturn` 内部**自调用** `add(...)` 不经 Spring 代理 ⇒ 事务形态与改前**逐字一致**；那条 `@Transactional` 本来就写在接口上，本项目是 CGLIB 类代理、本仓已知它在接口上不生效 —— 本次刻意不动它的形状（动了就是连带改事务边界，不在这一批）。

🔴 **兼容性是现证不是推测**（2026-10-08 逐行核过两个前端仓）：H5 `mall-app-web/src/pages/product/product.vue:823` 只读 `res.message`；
PC `mall-agent-web/src/views/ProductView.vue:155` 直接丢弃返回值 ⇒ 两侧都不读那个数字。⚠️ 但 PC 的 `src/apis/cart.ts` 把返回类型标成了 `number`
（`unwrap<number>`），**形状变了而类型没变** ⇒ TS 编译期不会报错、运行期 `data.count` 才是 1；那一处标注要由 PC 侧改（已写进交回的回执）。

判据：`CommentReadAndOrderSearchIT.cartAddReturnsCartId` —— 加购后拿返回的 `cartId` 直接 `GET /cart/list` 里对得上同一行（`productSkuId`/`quantity` 一并断言）。
🔴 **live 档已补（批240，经网关 `:8201`）**：`POST /cart/add {productId:27,productSkuId:99,quantity:1}` ⇒ `data` 是对象
`{'count': 1, 'cartId': 900303, 'quantity': 1, 'productSkuId': 99}`；同 sku 再加一件 ⇒ **同一行** `cartId=900303`、`quantity=2`；
`GET /cart/list` ⇒ `data` 是数组、1 行、id 集合 `[900303]` 与返回的 `cartId` 同行；匿名不带 token ⇒ `code:401`。
（夹具规格**显式挑 99**，避开 `pms_sku_stock` 的 98/102 那两行禁改证据；加购不扣库存这条也顺带现证：`99 → stock=98 / lock_stock=0` 前后不变。）

## 3. 浏览记录（`/member/readHistory`，载体是 Mongo）

- 集合 `mall-port.memberReadHistory`，`_id` 是 **ObjectId**、`memberId` 是 **NumberLong**（`domain/MemberReadHistory.java:12-17` 是 `@Document` + `@Id String id`）。
- `POST /delete` ✅ 本轮重写（`MemberReadHistoryServiceImpl.java:48-68`）：按 `_id(ObjectId) + memberId` 双条件删，返回**数据库给出的真实条数**。
  - 改前的实现用只带 String id 的壳实体 `deleteAll` → **实测一条都删不掉**（连本人的也不行），却 `return ids.size()` 谎报条数。
  - ⚠️ 通用坑：`mongoTemplate.remove(query, EntityClass)` 会按 `@Id` 的 **String** 类型转换 `_id` 条件值 → 传 ObjectId 反而匹配不上。这里用的是 **集合名重载** `remove(query, getCollectionName(...))` 绕开实体映射。派生方法 `deleteAllByMemberIdAndIdIn(Long, List<String>)` 会踩同一个坑，别改回去。
- 非法 id（非 24 位 hex）→ `code:500 操作失败`，不抛异常。

## 4. 促销分摊口径（T-08）

- 🔴 **算不出优惠的行按「降级」返回，不再整页 500**（09-26，`OmsPromotionServiceImpl.java:39,126-152`）。三种形状会走到这条路：① 商品行压根查不到（被硬删，或历史遗留的 `product_id` 悬空行）⇒ 该组全部按 `promotionMessage:"商品已失效"`；② 商品在但这行的 SKU 被删 ⇒ 只摘这一条，`"规格已失效"`，同组其它行照算促销；③ 这行没带 `productSkuId` 且所在组是无优惠组 ⇒ 维持 `"无优惠"`（`getOriginalPrice` 现在对 null 规格回 null，`:306-310`）。
  - 降级行**仍然出现在列表里**，字段沿用加入购物车那一刻存下的快照（`price/productName/productPic/quantity`），`reduceAmount:0`；🔴 `realStock` 回 `null` —— 那个数是「库存 − 锁定」算出来的，商品都查不到了就没资格报数。
  - 一手读数（09-26 联调，会员 id 12）：插一条 `product_id=999997` 的行后 `GET /cart/list/promotion` 回 `HTTP 200 code:200`、两条里我这行 `{"promotionMessage":"商品已失效","price":199.0,"reduceAmount":0,"realStock":null}`，同车那条真商品的行不受影响；改前同一条请求是 `HTTP 500`（`promotionProduct.getPromotionType()` 的 NPE）。
- 🔴 **满减/打折文案已剥无意义尾零（P-38，批219，10-07）**：`满500.00元，减50.00元` ⇒ `满500元，减50元`、`打8.00折` ⇒ `打8折`、`打7.50折` ⇒ `打7.5折`（**有效**小数位不动，如 `1000.50 ⇒ 1000.5`）。数字在 builder 进句前过 `plainAmount()`（`stripTrailingZeros().toPlainString()`，null 语义不变）。⚠️ 下游按**整句**文案比对的断言/探针要改成「剥尾零后比」，⛔ 别拿带 scale 的旧串钉期望。
- 🔴 **`CartPromotionItem` 多了一列 `availability`（P-22-b，09-27）**：这一行**能不能买**，取 `CartItemAvailability` 枚举名，五个值 `AVAILABLE` / `PRODUCT_GONE`（商品查不到或 `delete_status=1`）/ `PRODUCT_OFF_SHELF`（`publish_status=0`）/ `SKU_GONE`（这行指向的 sku 已不在该商品下）/ `STOCK_SHORT`（`realStock < quantity`）。三条口径：
  - **优先级**：商品在不在 > 删了没 > 下架没 > 规格在不在 > 库存够不够；**判不出来一律 `AVAILABLE`**（`publish_status`/`delete_status`/`realStock` 读不到是"没证据"，凭 null 判失效会把一车好行赶出结算）。
  - 🔴 **只贴标签，不改金额**：上面那套促销/分摊算法一字未动，所以「下架」的行照样带 `单品促销` 与 `reduceAmount` —— 消费端（PC 购物车）要**不给小计、不进结算参数**。`promotionMessage` 说的是促销怎么算的，**不能拿来分区**。
  - 判定收在 `OmsPromotionServiceImpl.availabilityOf`（`pricedBySku()` 与批31 的降级分流共用同一个促销类型口径，否则会出现「金额按可用算、标签说规格已失效」）；`PortalProductDao.xml#getPromotionProductList` 为此多带 `p.publish_status`、`p.delete_status` 两列（🔴 仍然**不是**过滤条件 —— 查询面不变，只是把状态交给调用方判）。
  - 一手读数（09-27 16:4x，member 12，四行合成夹具）：`qty=987/realStock=487` ⇒ `STOCK_SHORT`；`publish_status=0` 的合成商品 ⇒ `PRODUCT_OFF_SHELF`；商品在而它指向的 sku 已删 ⇒ `SKU_GONE` + `promotionMessage:"规格已失效"` + `realStock:null`；正常行 ⇒ `AVAILABLE`。夹具按 id 删净并回读（车行集合回到基线、合成商品与 sku 计数 0、`pms_sku_stock` 98/102 逐字未动）。
  ✅ **那"挡住"的一半也已落（批37 P-31，09-27 18:2x）**：下单与试算共用的 `calcAmountOf` 开头加了 `assertAllSellable(cartPromotionItemList)`，
  任一行 `availability != AVAILABLE` ⇒ 整单 `Asserts.fail`，文案点名是哪几件、为什么（`有 2 件商品暂时不能下单：甲（商品已下架）、乙（商品规格已变更）。请先在购物车里删除或换规格`）。
  三条口径：① **判据不重算** —— 直接消费批35 打好的那一列，两处各判迟早漂（G-11/P-19 那族根因）；
  ② **整单拒、不静默跳行** —— 下单是写，少一行就是少一件货还照收别的钱（批31 同一条理由）；
  ③ **`availability == null` 放行** —— 没证据不下结论（旧构建/裸列表那条路不会被误伤）。
  🔴 守卫刻意**不挂在** `generateConfirmOrder`（那是读接口，结算页要能打开看到是哪一行不能买，H5/PC 都靠它渲染）⇒ 拒发生在试算与下单两处。
  一手读数（`OrderCalcAndIdempotencyIT.offShelfProductCannotBeOrdered`，Testcontainers 真 MySQL + 真 HTTP，60.68 s / 8 条全绿）：
  自铺 `publish_status=0` 的商品（前置断言现证这一列真是 0）→ 试算回 `商品已下架`、`generateOrder` 回同一句且**点名商品名**、
  `oms_order` 行数**零新增**、`oms_order_item WHERE product_id=该商品` = 0；🔴 阳性对照：同一会员的正常行照旧 `code:200` 下得了单（+1 单）⇒ 不是守卫过宽。
  变异 G1（撤掉那句调用）⇒ **只有这条 IT 红**（单测测的是那句话本身，测不到它有没有被挂上）⇒ 这条 IT 不是装饰。
- 满减（`promotionType==4`）分摊：`OmsPromotionServiceImpl.java:89` 要求 `totalAmount != 0`，`:98` 用 **显式 `divide(totalAmount, 6, HALF_EVEN)`**（09-26 因插入降级分流而漂移的两处行号，已按现值改过）。
  - **为什么必须显式 scale**：不带 scale 的 `divide(divisor, RoundingMode)` 重载，商的 scale 取**被除数**的 scale（价格只有 2 位）→ 比例被截到 2 位。实测三件 649/699/649 满 1000 减 120：改前合计 **118.80**（少给 1.20 元），改后 **119.99988**。
  - 除零分支**当前种子数据不可达**（`select ... where price=0` 全仓 0 条 sku；`pms_product_full_reduction` 的 19 条 `full_price=0.00` 只让「选档」恒匹配，不影响除数）→ 这一条只有代码路径证据。
- 优惠券分摊同族第二处：`OmsPortalOrderServiceImpl.java:696-703`（`calcPerCouponAmount`），总价为 0 时该行分摊取 0 而不是除零。
- 积分分摊 `:159` **不是**缺陷点：`:154` 的 `integrationAmount==0 → Asserts.fail` 在除法之前，`totalAmount=0` 时根本进不到循环（交接蓝图把它列为第二处是错的，见 `plan/` 交接文件 §3-T-08 的更正）。

## 5. 会员验证码、领券与入参上下界（BUG-B4 带来的契约变化）

✅ **本节判据已跑过黑盒**（分两次）：验证码三档限频与作废语义 = 2026-09-21 21:5x 首验 + **2026-09-22 16:1x 重取**（读数：间隔键 `3`/TTL `60`、当日第 11 次被拒、错 1~4 次码键仍在而第 5 次码键+计数键同时消失、伪造 `X-Forwarded-For` 不换桶）；分页/批量入参上下界 = 同轮 `T-29`/`T-30` 四条全中。取证 `logs/2026-09-22-Q10找回密码防刷收口-判据重取与XFF实验.md` §2 与 `logs/2026-09-21-统一步验-环境与B4.md` §4。

### 5.1 `GET /sso/getAuthCode?telephone=[&scene=]`（免登录）

| 情形 | 返回（HTTP 200 + body） |
|---|---|
| 同一手机号 <60s 内第二次 | `code:500` + `验证码发送过于频繁，请稍后再试` |
| 滚动 24h 内第 11 次 | `code:500` + `该手机号获取验证码已达当日上限` |
| `telephone` 为空 | `code:500` + `请输入手机号` |
| 通道不可用（`mall.sms.channel=disabled`，基线即此） | `code:500` + `短信通道未配置（mall.sms.channel=disabled）…` ⇒ 🔴 **不再"假装已发送"**，也不再烧配额（检查排在计数之前） |
| 正常 | `code:200` + `验证码已发送至该手机号`，`data:null`。🔴 **响应体里永远没有验证码** —— `mall.member.auth-code-echo` 已于批29 第三步整个废掉（键也没了），开发取码走 `mall.sms.channel=logging` 的日志行 |

- 阈值键：`mall.member.auth-code-send-interval-seconds`(60) / `auth-code-daily-limit`(10) / `auth-code-max-verify-fail`(5)，都有 `@Value` 默认值 ⇒ 不配也跑。
- Redis 键形态（🔴 批29 第二步起**一律带 scene 段**）：验证码本体 `mall-dev:ums:authCode:<scene>:<telephone>`，计数器 `mall-dev:ums:authCode:{sendInterval|sendDaily|verifyFail}:<scene>:<telephone>`。`scene ∈ {register, pwd-reset}`，🔴 **不传 = `register`**（H5 现在就是这么打的，做成必填会当场打死注册流程）。两个场景的码与配额**物理分开**：否则「申请注册」拿到的码可以喂给改密（混淆代理），且注册侧试错会烧掉改密侧配额。
- ⚠️ **「当日」是滚动 24 小时（从第一次发送起算），不是自然日** —— 前端文案若要写「今日」需对齐这个语义。

### 5.2 `POST /sso/register` 的验证码语义变了（同段原本的 `POST /sso/updatePassword` 已于批29 D-1 删除）

> 🔴 **09-25 批29 D-1**：`/sso/updatePassword` 已从路由上删除、**不留兼容层**（删前现证 H5 仓 `grep -rn updatePassword mall-app-web/src` → 0 命中、PC 仓只在引导态文案里提到它）。它不合格有三条：入参是客户端自报 `telephone`、验证码没有投递通道却被当成唯一的门、改完不踢会话。已登录改密走 §5.5；本节下面那两条语义**现在只随 `register` 路径生效**（`verifyAuthCode` 仍被 `register` 调）。

1. **一次性消费**：比较与删除在 **Redis 侧一次做完**（Lua `GET==ARGV → DEL`），同一个码不能用第二次。🔴 不是「先 GET 再 DEL」—— 那种写法在并发下能让两个请求都读到同一个码、都判通过。⚠️ 存储自批29 第二步起是 `SHA-256(code\ntelephone\nscene)` **摘要而不是明文码**（`util/AuthCodeDigest`）：任何能读 Redis 的位置（日志采集、监控、被入侵的从库）都不该拿到可用的码。⇒ 部署那一刻 Redis 里旧的明文键不再被读，等于在途码全部作废（dev 无影响，上线需知会）。
2. **失败计数作废**：同一手机号累计错 5 次（窗口 = 验证码 TTL 90s）后该码作废，必须重新取码 ⇒ 前端「重试提交」的循环次数被封顶。
3. 成功/失败的响应形态不变（仍 `code:500` + `验证码错误`），**没有新增 429/403 分支** ⇒ 前端不需要改，但把「验证码错误」当可无限重试的实现应改成「N 次后引导用户重新获取」。

### 5.3 `POST /coupon/add/{couponId}`（会员主动领券）

- 名额扣减与领取历史写入合并在**一个事务**里，顺序是「先原子扣名额（`count > 0` + 三个时间窗守卫）→ 再按限领额度插历史」，两步任一拿 0 行即整体失败。
- ⚠️ **失败文案有三条并存，不是"合并成一条"**（2026-09-21 23:1x 实测更正本段旧说法）：SQL 闸门（`decreaseCount` 拿 0 行）恒为 **`优惠券已经领完或不在领取时间范围内`**（不再区分是名额、`enable_time` 还是 `end_time` 挡的）；但 Java 侧的两条预检在**读到旧快照时仍会先命中**，各自保留原文案 —— `count<=0` → **`优惠券已经领完了`**、`enableTime` 未到 → **`优惠券还没到领取时间`**。⇒ 同一张券在并发下的失败方拿到哪一条**不确定**（实测三次里两种都出现过），前端与判据都只能按「`code:500` + message 含关键子串」断言，**不要断精确全文**。
- 限领（`per_limit`）判定改由 SQL 完成 ⇒ **并发下同一会员不会再领到超出 `per_limit` 张**；`per_limit` 为 NULL 视为不限领（与改前一致）。
- ✅ **已实测**（2026-09-21 23:1x，真 MySQL + 真并发，取证 `logs/2026-09-21-统一步验-领券原子性与T40直连.md` §2）：`count=1` 双会员并发 → 恰好 1 成功、`count` 落 0 不为负；`per_limit=1` 同人并发两次 → history 只 1 行**且 `count` 只回退 1**（失败方那次扣减被 `@Transactional` 回滚撤销，名额没白丢）；`per_limit=2` 第三次被拒；`per_limit=NULL` 两次都成功。
- 🔴 **调用方注意（路径与鉴权）**：应用内路径是 `/member/coupon/add/{couponId}`（`UmsMemberCouponController.java:27,36`），经网关应为 `/mall-portal/member/coupon/add/{couponId}`（`/mall-portal/**` 带 `StripPrefix=1`）——⚠️ **这条是按读码推的，本轮没起网关**；统一步验清单与若干日志里写的 `/mall-portal/coupon/add/{id}` **少了一个 `member` 段**，照它打网关会 404。鉴权只在**网关**做（`secure.ignore.urls` 不含 `/mall-portal/member/**`）；直连 `:8085` 时未登录由 portal 侧 advice 转成 `HTTP 200 + code:401`（**这条本轮实测**）。

### 5.4 分页与批量入参的上下界（一处拦截器，`mall-portal` 与 `mall-admin` 同时生效）

- `pageSize` 不在 `[1,100]`、`pageNum < 1`、`ids` 的 **token 数** > 200 ⇒ `HTTP 200` + `{"code":404,"message":"..."}`（`CommonResult.validateFailed`），`Content-Type` 显式带 `charset=UTF-8`。
- `ids` 两种形态都算：`ids=1&ids=2` 与 `ids=1,2`（后者 Spring 会绑成多个元素，只数参数个数会被绕过）。
- 参数**不存在**时不拦（各接口的 `@RequestParam(required=false, defaultValue=...)` 自己决定默认值）；非数字的 `pageSize` 也不由拦截器报错，留给 Spring 绑定。
- 覆盖服务：`mall-portal`、`mall-admin`（包扫描自动带入）+ `mall-search`（B5 起靠 `@Import`，见 `docs/api/search.md`）。


### 5.5 已登录改密 `POST /sso/password/update`（批29 甲组 C-1）
契约与判据正文在前端仓 `E:\java-agent\mall-agent-web\plan\06` §2/§4/§7/§11（J1/J2/J6）。

| 项 | 现值 |
|---|---|
| 登录 | **要**（会员态）。身份只从会话取 ⇒ 入参里**没有** `telephone`/`memberId`，多传被 Jackson 丢掉（不是报错，更不是照改） |
| 入参 | `@RequestBody {oldPassword, newPassword, keepCurrentSession?}` |
| 成功 | `code:200` + `密码修改成功，请用新密码重新登录`；只 `updateByPrimaryKeySelective` 写 `password` 一列 |
| 会话作废 | 默认 `keepCurrentSession=false` ⇒ `StpMemberUtil.logout(memberId)` **全端登出**；`true` ⇒ 按 `getTokenValueListByLoginId` 逐条 `logoutByTokenValue`，**保留当前这条**。🔴 必须显式清会话：`StpLogicJwtForSimple` 下签名不承重，换密钥不会让已发 token 失效（阶段 0 实测） |
| 强度下限（06 §7） | ≥8 位；不得纯数字；不得等于旧密码、不得等于或包含用户名/手机号。**不做** HIBP 之类在线泄露库查询（外部依赖 + 口令前缀出网 = 引入新风险换不确定收益） |
| 失败 | `code:500` + `旧密码不正确` / `新密码至少 8 位` / ...；🔴 任何失败**都不改库、也不踢会话**（失败就下线 = 给撞库者一个 DoS 开关） |
| 审计 | `event=member_password_changed member_id= scene=A result=... session_revoked=N`（成功 info / 失败 warn），走既有 logback 管道；⛔ 不建表（DDL 禁令） |
| 读数 | `MemberPasswordGuardIT` **9/9**（37.08 s 首跑 / 35.83 s 还原复跑）；变异 A 摘掉 `revokeSessions` ⇒ J1+J6 两条共 **3 红**，变异 B 摘掉回显裁剪 ⇒ N-8 **1 红**；`logs/2026-09-25-批29甲组-会员改密与登录反枚举.md` |

### 5.6 `GET /sso/info` 不再回显口令散列（批30 N-8）

改前 `return CommonResult.success(member)` 直接把 `UmsMember` 实体回给浏览器 ⇒ **BCrypt 散列整份进浏览器**（`UmsMember.java:18` 无 `@JsonIgnore`）。现在走 `getCurrentMemberForDisplay()`：把副本的 `password` 置 null，而 portal 的 `ObjectMapper` 是 `Include.NON_NULL`（`config/JacksonConfig.java:29`）⇒ **这个键整条消失**，不必建 18 字段的 VO 与实体长期漂移。

🔴 **`06` §2 C-1 那句「手机号脱敏」已于 2026-10-03 批130 结案，用户拍的档 = 只遮中间四位**：同一处、同一分寸再加一条 —— `phone` 在**展示副本**上被 `StrUtil.hide(phone, 3, 7)` 遮 ⇒ 11 位号出来是 `199****9751`。
⛔ 遮罩只落在这里：`getCurrentMember()`／会话／库里仍是完整号，注册查重、找回密码按号定位、P-35 注销拿到的都是原值（判据带「库里逐字未变」的阳性对照，M3 变异正是拿这条打的）。
⚠️ 当年那句「脱敏会直接把结算页打断」的两个前端仓现证**都不成立**：PC 会员页 `ProfileView.vue:16` 本来就在前端调 `phoneMask()`（与本档形状逐字同 ⇒ 双遮幂等），而结算页取的是**收货地址**的 `phoneNumber`（`ums_member_receive_address`，另一张表）；H5 仓 `createOrder.vue:10` 同样取 `currentAddress.phoneNumber`、全仓对会员 `phone` 零引用。⇒ 服务端遮这一层不切断任何填单路径。
判据 `MemberBirthdayShapeIT.memberPhoneIsMaskedOnDisplayCopyOnly`（真 HTTP + 裸 JDBC 回读；三发变异 M1 摘遮罩 / M2 改位置 / M3 回写库 ⇒ 各红一条不同断言，见 `docs/testing.md` §36）。

### 5.7 登录失败文案合一（批30 N-9 · 反枚举）

`找不到该用户！` 与 `密码不正确！` 合并为同一句 **`用户名或密码错误`**（改前这条口是用户名枚举器）。内部日志仍分得清（`reason=no_such_user|bad_password`，不牺牲可观测性）。🔴 `该账号已被禁用！` **保留**：状态门排在密码校验之后，只有拿对凭据的人才看到它 ⇒ 不新增存在性泄露。

### 5.8 改密/找回时的在途凭据作废（批29 第二步补的 J6 那半格）

`POST /sso/password/update` 成功路径上除了清会话，还会 `delAuthCodeAllScenes(phone)` + `delResetToken(phone)`（后者批29 第三步补）⇒ 攻击者即使骗发过一次验证码或骗到一枚找回 token，**上一轮的凭据在这次改密之后都不再能用**。⛔ 这一步不能省：只踢会话不清凭据 = 换密码却留着旧钥匙。判据：`PasswordResetFlowIT.loggedInPasswordChangeRevokesInFlightResetToken`。

### 5.9 找回密码两条匿名口 `POST /sso/password/reset/request` 与 `/reset/confirm`（批29 第三步 C-2/C-3）

🔴 **当前状态 = 「已实现未开启」**：端点、凭据模型、反枚举、通道抽象都已落码并跑过 IT，但
① 通道基线是 `disabled` ⇒ 打 C-2 得到的是「短信通道未配置」这条明确失败（真短信凭据属外部件，用户 09-25 20:3x 终裁先不采购）。
⚪ 白名单那半**已翻面**（09-25 23:1x 用户点名批准、提交 `b902df9`）：`secure.ignore.urls` 现在已含 `/mall-portal/sso/password/reset/request` 与 `/confirm`，而改密口 `/sso/password/update` **不在**放行名单（仍要会员登录态）⇒ 挡着「能用」的只剩上面那一条通道。🔴 同一提交另现证一条口径：**gateway 这份白名单只在仓库 `application.yml` 里**，云机 Nacos 的 `mall-gateway-dev.yaml` 没有 `secure.ignore.urls` ⇒ 本仓「仓库 + Nacos 两处同改」的老规矩对 gateway 不成立（该现证出自 `b902df9`，**本会话未复验**，只登记出处）。
**既不许读成「自助找回可用」，也不许读成「这条没做」。**

| 端点 | 入参（`@RequestBody`） | 出参 | 口径 |
|---|---|---|---|
| C-2 `/sso/password/reset/request` | `{telephone}` | `code:200` + `若该手机号已注册，重置凭据已发送` | 🔴 **手机号存在与否，响应逐字节相同**（判据 J3）。差异只进内部日志（`event=member_password_reset_requested result=no_such_member\|issued`）。未注册的号：不产凭据、不投递、但**同样吃掉该号自己的间隔/当日配额**（否则配额差异又变成枚举面） |
| C-3 `/sso/password/reset/confirm` | `{telephone, resetToken, newPassword}` | `code:200` + `密码重置成功，请用新密码登录` | 失败一律同一句 `重置凭据无效或已过期，请重新申请`（不区分「没这号 / token 错 / 已过期 / 号与凭据不匹配」）。⚠️ 字段叫 **`resetToken`** 而不是契约表里的 `code`：`code` 是 `CommonResult` 的通用响应键、进不了日志消毒器的敏感表，而 `token` 在子串规则里 ⇒ 改名是**由构造保证「凭据不落日志」**（契约回写已登记） |

凭据模型（06 §3，判据 J5 的 B 链路那半）：
- `SecureRandom(32B)` → **base64url 无填充 43 字符**；Redis 里只存 `SHA-256(token)`，值形如 `<64 位摘要>|<memberId>|<ipHash>`，TTL = `mall.member.reset-token-ttl-seconds`(900s，契约上限 15 分钟)。
- 键：`mall-dev:ums:authCode:reset:<telephone>` ⇒ **一个号同时只有一枚在途凭据**，重新申请即覆盖。
- 消费 = Lua 里「比对前 64 位摘要 + 删除 + 返回后半段」**一次做完**（与第二步的验证码消费同一套 `GETDEL` 语义，不是读后删）。
- 试错封顶：`resetTokenFail` 计数器（🔴 **单独一档**，不与 6 位码的 `verifyFail` 共用，否则降级路径的试错会烧掉找回配额）累计 5 次即作废该凭据并清零。
- 弱绑定：`ipHash = SHA-256(clientIp)` 前 16 位，**只审计不拒**（现状 `trusted-proxies` 未配置、匿名流量共用源 IP ⇒ 硬绑会挡死真实用户；判据 `ipChangeDoesNotBlockConfirm` 钉住「不拒」这个方向，别反过来改成拒）。
- 成功之后：改库 → 清会员缓存 → 清两场景验证码 → **全端登出**（`revokeSessions(id, false)`，无「保留当前设备」这一档，因为这条链路本来就没有会话）→ `event=member_password_changed member_id=… scene=B session_revoked=…`。⚪ 这条路径上**不再**多删一次 token：删除只由那次 Lua 原子消费做（多补一句 Java 侧 `delResetToken` 会让 J5「不能用两次」的断言恒真 —— 变异 F 就是这么被抓出来的）。

⛔ 明确没做的两件：① 没有把 C-2/C-3 加进网关白名单（顺序见 06 §10，先加白名单再落守卫就是开着洞上线）；② **没有**给 6 位短信码留一条能走通找回的路 —— `getAuthCode?scene=pwd-reset` 那枚码在找回链路上是 J4 的反面对照物，正式凭据只有 token（两条改密门并存正是 D-1 要消掉的东西）。

### 5.10 短信通道三档 `mall.sms.channel`（批29 第三步，接缝形状照抄 §退款通道 `RefundChannel`）

| 值 | 实现 | 装配条件 | 用途 |
|---|---|---|---|
| `disabled` | `DisabledSmsChannel` | 基线（`application.yml` 写死 + `matchIfMissing=true`） | 能力缺席时**明确失败**，不静默假装发送 |
| `logging` | `LoggingSmsChannel` | 只有 `application-dev.yml`（与 IT 的属性）会配 | 凭据进日志不进接口：`【通道未验】logging 短信通道生效 … credential=` |
| `aliyun` | `AliyunSmsChannel` | 显式配 | 凭据门（四项缺一即拒）+ 重试 3 次指数退避 + 连续 5 趟失败降级。**投递本体是占位**：仓里没有 dysmsapi SDK、离线也拉不进，手写签名又没有可信测试向量 ⇒ 第 4 步接真通道时替换 `invokeSend` 一个方法 |

🔴 三枚实现由同一个属性互斥装配，**默认档是 `disabled`** ⇒ 生产不改配置就拿不到「把凭据打进日志」那枚（判据 `SmsChannelSelectionTest.defaultsToDisabled`，与退款侧 `RefundChannelSelectionTest` 同一条理由）。

⚠️ **未做且不能现在做**：`plan/06` §9 的「IP 第二桶」（同来源对不同手机号轮着申请）—— 网关匿名流量共用一个源 IP 且 `trusted-proxies` 从未配置（`docs/api/search.md:94-102` 现证同一根因），按明文 IP 加桶会把 NAT 后的真实用户整批挡死 ⇒ 排在 `trusted-proxies` 之后，属移交件。

### 5.12 券包读口对 `start_time IS NULL` 的判定（P-40，批220，零 DDL）

- 🔴 **规则**：`sms_coupon.start_time` 可空（列可空、建券路径可留空）⇒ **空 = 没设开始 = 视为已开始**。`GET /member/coupon/list` 的未使用/已使用两组按 `(start_time IS NULL OR NOW() > start_time)` 判定（`SmsCouponHistoryDao.xml#getCouponList`）；已过期组只看 `end_time`，不受影响。
- **改前症状**（PC 批73 活体成对读数）：空开始券领得到（`listHistory` 见）、结算页勾得上（`getDetailList` 压根不判 start_time），唯独**券包三组全不可见**——同券两说。批220 的真库 IT `MemberCouponListSqlIT` 4/4 钉住四种形状（空开始可见 / 正常券阳性对照 / 未来开始被挡且改回过去即出现 / 已结束与**他人券**不进列表）；变异摘容忍 ⇒ 恰红「空开始」那条。
- ⚠️ **现网计数（修前量的）**：云机 dev `sms_coupon` 6 行、`start_time IS NULL` **0 行**（阳性对照 `IS NOT NULL` = 6）⇒ 今天不构成活体事故、**路径可达**（批73 夹具实证）——「可达的坑」与「正在发生的洞」两种话要分开写。

### 5.13 会员等级随成长值**自动补晋升**（P-39，批221，零 DDL · 只升不降）

- 🔴 **规则**：每次成长值入账（`addIntegrationAndGrowth`，支付与评价两条链的唯一入口）之后，`member_level_id` 会被**补晋升**到「`growth_point ≤ 新成长值` 里最高的一档」；⛔ **只升不降**（种子/后台可能手工给了高档而成长值还没跟上，自动降档属行为变更，不做）；已是最高档 / 够不着更高档 ⇒ 不写库。
- **修前症状**：`member_level_id` 只在注册写一次 ⇒ 成长值一路涨、等级永远「普通会员」，而 `GET /member/level/current` 到顶后「下一档」回 `null` ⇒ 页面出现**「普通会员 …… 已是最高等级」同屏**（PC 批64 现证，触发值 `growth=34292`）。
- **修后形状**：上例的会员在下一次入账时被升到**钻石会员**，同屏文案变成「钻石会员 …… 已是最高等级」——读接口那套「下一档」算法（§7 N-1 行）一字未动，矛盾从**写侧**消解。
- 判据：单测 `MemberLevelPromotionTest` 5 条（跨档升 / 未达门槛不升 / 只升不降 / 已顶不写库 / 跳档+SQL 形状）+ 真库 IT `MemberLevelPromotionIT` 3 条（用**真种子四档**驱动：990+20⇒1010 升黄金 / 500+10 不升 / 白金不被降）；变异 M1（摘晋升调用）⇒ 恰红 3 格、M2（摘只升不降守卫）⇒ 恰红 2 格，红集互不重叠。

## 6. C 端「申请售后」入口（`POST /returnApply/create`）—— 批23 接线后的真实契约

**入口形状**（`mall-app-web`，09-24 批23 第一棒接线；批26 扩到 `status=1`）：订单详情页 `orderDetail.vue` 在 `order.status === 3` 与 `order.status === 1` 两组按钮里均有「申请售后」，开**同页内联填单层**，选订单项 + 填四项后提交；**没有新路由、没有新页面、零新依赖**。

**请求体只有 8 个键**（`src/types/order.d.ts` 的 `OmsOrderReturnApplyPayload` 用 `Pick` 把它钉成类型，多传在编译期就过不去）：

| 键 | 为什么必须由前端给 |
|---|---|
| `orderId` | 后端按主键取订单，再比 `member_id` 与 `delete_status`（`OmsPortalOrderReturnApplyServiceImpl:50-54`） |
| `productId` + `productAttr` | 定位退的是哪一行。`productAttr` 要传订单项的**原始 JSON 串**（`matchOrderItem` 走 `andProductAttrEqualTo` 精确匹配，见 `:120-128`）——传格式化后的「颜色:红;」会判成「规格不匹配」 |
| `reason`（必填）/`description`/`proofPics`/`returnName`/`returnPhone` | 人填的四项。`proofPics` 暂时恒传空串：C 端没有接凭证上传（上传端点在 admin 侧），留空不影响建单 |

🔴 **金额与快照一律服务端覆盖**（`:68-89`）：`orderSn`/`memberUsername`/`productName`/`productPic`/`productBrand`/`productCount`/`productPrice`/`productRealPrice` 全部从**订单与订单项**重写，`returnAmount` 走 `refundAmountOf(orderItem, order)`、`status` 恒 `0`（待处理）。⇒ 前端传了也没用，所以**类型里根本不给**。

**服务端已有的四道门**（都在同一个 `@Transactional` 里，`create()`）：归属与 `deleteStatus`、状态只允许 **1/2/3**、同商品「该商品已提交过退货申请」去重（`status != 2` 的历史行都算）、订单项匹配。失败体是 **`HTTP 200 + body code:500`** 加对应文案。

⚠️ **`reason` 服务端不校验**（现证：`OmsOrderReturnApplyParam.java` 零 `@NotBlank`、控制器 `:31` 无 `@Valid`）⇒ 「必填」目前是**前端守卫**（空则 toast「请填写退货原因」，不发请求）。要后端也守，属改语义，未做。

✅ **判据 4（端到端）已实测（09-24 06:0x，真起真停：4 容器 + `mall-portal`/`mall-gateway` 两枚 JVM + node `dev:h5`）**：① 只发那 8 个键 ⇒ `http=200 body_code=200`，库里 `status=0`、`return_amount` 等于订单项实付（探针里 2999.00 / H5 真点那笔 649.00）、`member_username` 取登录态；② 同 item 再发一次 ⇒ `http=200 body_code=500` +「该商品已提交过退货申请」（UI 上 toast 同句、表单不关）；③ **变异证明**：故意把 `productCount=999`/`returnAmount=0.03`/`productPrice=0.01`/`status=1`/`memberUsername=attacker`/`orderSn=FORGED-SN`/`productName|productBrand=FORGED-*` 一起塞进请求体 ⇒ 读回库里**逐个仍是服务端值、毒化值命中 0** ⇒ 上面那句「金额与快照一律服务端覆盖」是被证明的，不是自述；④ 阳性对照：少传或乱传 `orderId` ⇒ `http=200 body_code=500` +「订单不存在或不属于当前会员」。跑完删掉自造行并回读 `count(*)` 复原（22→24→22）。

✅ **前端入口的状态门（09-24 批26 已与后端对齐；本批复跑真点已验）**：批23 实测到的缺口 —— H5「申请售后」只在 `order.status === 3` 渲染（`orderDetail.vue:112-124` 的 `v-if`），而**后端 `create()` 允许 1/2/3** ⇒ `status=1`（已支付未发货）在 H5 上**没有入口** —— 已按用户 09-24 14:1x 第③条裁决「按推荐＝与后端对齐」放开：`orderDetail.vue` 新增 `v-if="order.status === 1"` 那组，**只放「申请售后」**（复用同一个 `openReturnForm`，不给「取消订单」——货没发要退也得走售后那条有归属校验/去重/服务端覆盖的路；另仓提交 `307b472`）。**真点一手读数（09-24 23:3x，orderId=89 status=1，member 12 的现成待发货单，未改订单任何列）**：页面渲染「申请售后」→ 点击打开同一个 `.return-form`（退货原因/问题描述/退货人姓名/退货人电话 4 字段 + 商品项默认选中）→ 提交实发 `POST http://localhost:8201/mall-portal/returnApply/create`，体**恰 8 键、与 status=3 那条逐键一致**（无金额/快照/状态）→ 库内新增 `id=33 status=0 return_amount=2999.00 product_count=1 member_username=b1probea`（金额与服务端取值仍是服务端算的）→ 跑完删行、回读 `count(*)` 22→23→22 复原。**阴性对照**：同页打开 `status=4` 的订单 93（reload 后）⇒ `.footer` 整块不渲染、无该按钮 ⇒ 断言不恒真。

⚪ 读数取证：`logs/2026-09-24-批23-判据4端到端与H5真点.md`；可复跑工装 `.qoder-tmp/b23-e2e.py`（16 条断言，rc 0 = PASS）。

🔴 **后台到底看不看得见 `proofPics`（09-26 现证，推翻 PC 前端仓登记的那条 `Q1-e`）**：
| 端点 | SQL 选择列 | 实测响应里的 `proofPics` |
|---|---|---|
| `GET /mall-admin/returnApply/{id}`（详情） | `SELECT ra.*` + `BaseResultMap`（第 26 行就映射了 `proof_pics`） | **有值**，就是入库那串 key |
| `GET /mall-admin/returnApply/list`（列表） | `OmsOrderReturnApplyDao.xml` 的 `getList` 只选 8 列 | **值为 `null`**（列表本来不打算显示凭证缩略图） |

⚠️ 两条方法学，都比结论有用：① **判"某字段读不读得到"不能 grep 字段名**——`OmsOrderReturnApplyResult extends OmsOrderReturnApply` +
`SELECT ra.*` 这种组合下，字段名在 Java/XML 里零命中是必然的（登记 `Q1-e` 就是这么误判的）；② **也不能只看响应里"键在不在"**——
Jackson 会把整个 bean 的 30 个字段都序列化出来，未投影的那些一律 `null` ⇒ 判据必须比**值**。
⇒ 结论：`Q1-e` 不成立，后台处理退货时看得见凭证，**本项无需改后端**；PC 侧要显示凭证仍需自己按 `VITE_MEDIA_BASE` 拼 key（同 §5.11 的 Q1-d 口径）。

### 5.11 C 端图片上传口 `POST /member/file/upload`（批29 乙组 Q1-a~Q1-d）

会员态、`multipart/form-data`、字段名固定 `file`。**返回体只含对象 key**：

```json
{"code":200,"message":"操作成功","data":{"key":"member/997601/20260925/cffec60b….png"}}
```

| 情形 | 返回（HTTP 都是 200，读 body 的 `code`） |
|---|---|
| 未登录/token 失效 | `code:401`（portal 无拦截器，由 `getCurrentMember()` 抛未登录；经网关时 `/member/**` 本来就不在免登录名单 ⇒ **零新增放行**） |
| 空文件 | `code:404`（`validateFailed`）+ `文件为空` |
| 魔数不是 png/jpg/gif/bmp/webp | `code:404` + `只允许上传图片（jpg/png/gif/bmp/webp）` |
| 文件头读不出来 | `code:404` + `文件无法解析` |
| MinIO 写失败 | `code:500` + `图片上传失败，请稍后重试`（不透传 MinIO 异常文本，里面带 endpoint 与桶名） |

- 🔴 **为什么不回 URL**：后台那份 `MinioUploadDto` 回的是 `endpoint/bucket/object` 拼出来的绝对地址，host 指向本机 ⇒ 一旦被前端原样塞进 `pics`/`proofPics`，毒 host 就永久写进 `varchar(1000)`，换环境打不开且清不掉（洗库属 DDL 级禁令）。用户 09-25 拍的形态是 **库里只存 key、展示端拼 base**（前端仓 `04` Q1-f 待接线）。
- 🔴 **入库侧的白名单才是真闸门**（Q1-c）：`POST /comment/create` 的 `pics[]` 与 `POST /returnApply/create` 的 `proofPics` 在写库前逐元素校验必须形如
  `member/<当前会话 memberId>/yyyyMMdd/<32位十六进制>.<五档扩展名>` —— 任意外链、绝对路径、`..`、大写扩展名、带查询串、**别人的 key** 一律整批拒
  （`code:500` + `图片地址不合法：只允许引用本账号上传的图片`；被拒时 `insert` 一次都不发生）。改前这两处是 `String.join(",", pics)` / 直接透传，**塞什么存什么**。
- 🔴 **张数没有上限，但"合计长度"有（09-26 补的第二道门）**：`pms_comment.pics` 与 `oms_order_return_apply.proof_pics` 都是
  `varchar(1000)`（`document/sql/mall.sql:771,935`），而库里 `sql_mode` 带 `STRICT_TRANS_TABLES`（现读 `@@sql_mode`）⇒ 超长**不是截断，是抛错**。
  改前实测：20 枚**形状完全合法**的 key（join 后 1119 字符）打 `POST /comment/create` ⇒ `HTTP 500` 且 **body 全空**
  （`DataIntegrityViolationException` 不在 `GlobalExceptionHandler` 的映射表里，那里刻意不加 catch-all，见 D39）——
  用户视角是"提交评价转圈报错"，谁也不知道为什么。
  改后同一发：`HTTP 200 + code:500 + "图片数量过多：合计 1119 字符，超过 1000 上限，请减少张数后重新提交"`，且一行都不落库。
  ⚪ 守卫落在 `MemberMediaKeys.assertOwnedKeys` 的末尾（两条写口共用），**故意不另设"最多 N 张"常数**：
  张数上限是列宽除以 key 长度算出来的（当前形态一条 57 字符 ⇒ 17 张）；要放宽只能改列宽 = DDL，不在我方权限内（§2 禁令）。
- ⚠️ 大小闸门只有 Spring 的 `spring.servlet.multipart.max-file-size: 10MB`（portal 改前**没有这段配置** ⇒ 默认 1MB 且无人知道）+ `max-request-size: 12MB`；MinIO 这半边代码里没有额外字节数校验（契约 Q1-b 原话）。
- ⚪ portal 不建桶、不动桶策略（那是 `mall-admin/.../MinioController.java:66-78` 的既有行为，且现网策略是手工活）。
- 判据落点：`MemberMediaKeysTest`(5) 纯规则、`MemberMediaGuardWiringTest`(6) 证明守卫接在 insert 之前、`MemberFileUploadIT`(3) 真 MinIO 落盘与回显形状。

## 7. 批30 P0 五条读取口（09-26 00:3x 落地，全部零 DDL、零新增网关放行）

| # | 端点 | 登录 | 关键口径（🔴 都是"读的人会被误导"的那处） |
|---|---|---|---|
| N-1 | `GET /member/level/current` | 要 | 等级、成长值、六项权益布尔、下一档名与门槛。**「下一档」= 严格高于 `max(本档门槛, 我的成长值)` 的最小档**；已到顶回 `null`（不是 0——0 会被渲染成"再涨 0 点就升级"）。种子是 普通 1 / 黄金 1000 / 白金 5000 / 钻石 15000 ⇒ 成长值 300 的黄金会员，下一档是**白金**而不是自己当前档 |
| N-2 | `GET /product/commentSummary/{productId}` | **不要**（挂已放行的 `/product/**`） | 只算 `show_status = 1`。`avgStar` = `ROUND(AVG(star),1)`；`goodRate` = `star>=4 占比 × 100`（0~100 的百分数，1 位小数）；`picCount` 数 `pics` 非 NULL 且非空串。🔴 **没有可展示评价时 `data` 整个为 null**，不回 `commentCount:0`+`avgStar:0`——那会被前端读成"0 分差评"（契约判据⑦） |
| N-3 | `GET /returnApply/list`、`GET /returnApply/detail/{id}` | 要 | 归属按**会话里的会员名**过滤（`oms_order_return_apply` 没有 `member_id` 列，零 DDL 前提下只有这一条路）。投影 VO `PortalReturnApplyItem` **不含 `returnPhone`**，且列表必须带 `orderId/orderSn/productName/returnAmount/reason`（⚪ 后台那条 `admin/returnApply/list` 的投影不回这几列，09-25 22:0x 现证 23/23 行为 null ⇒ C 端不许照抄）。越权与不存在的 id 同一句 `退货申请不存在或不属于当前会员`。`company`/`companyNo` 是**会员寄回**用的物流公司/单号（T-48①），不是后台填的收货地址；收货地址 v1 只回 `companyAddressId` |
| N-4 | `GET /order/statusCount` | 要 | 一条 `GROUP BY status` 问完六键 `all/unpaid/unshipped/received/done/closed`（替代前端打 5 次 `list?pageSize=1` 取 total 的兜底）。状态字典按建表注释：0 待付款 / 1 待发货 / 2 已发货 / 3 已完成 / 4 已关闭 / **5 无效订单**；只数 `delete_status = 0` 且 `status IN (0..4)` ⇒ status=5 与已删除的单一律不进 `all`。⚪ 这里的 `0` 是"真的没单"，与 N-2 的 null 语义不同 |
| N-5 | `OrderParam` 新增 `note` | 要 | `oms_order.note varchar(500)` 列本来就在，改前 `grep setNote` 在下单实现 0 命中 ⇒ 结算页"给商家留言"只能隐藏。现在 trim 后落库；>500 字符直接拒（`给商家留言不能超过 500 字`），不让 MySQL 1406 冒成一条 500。🔴 **活体判据已补（批151 · `OrderCalcAndIdempotencyIT` 三条）**：① 带留言下单 ⇒ 列里是 **trim 后**的值（首尾空白被去掉，改前那行 `setNote` 不存在时恒 NULL）；② **不传 `note` 与只传纯空白都落 NULL**（空白不是空串，用 `note IS NULL` 问库；同方法内配"带内容必落库"的阳性对照）；③ **501 字拒 + `oms_order` 零新增 / 500 字（列宽边界）放行且 `CHAR_LENGTH` 正好 500**。三发变异各咬一条（M1 摘 `setNote`、M2 三元只留 `trimmed`、M3 上界改 `> 501`） |

🔴 五条的"挂哪一段"是设计的一部分：N-2 要匿名可读 ⇒ 挂 `/product/**`（已放行）；N-1/N-3/N-4 天然要登录 ⇒ 挂 `/member|/returnApply|/order/**`（不在白名单，靠会话归属守）⇒ **本批没有动过 `secure.ignore.urls` 一行**。

## 8. 批30 P1：结算试算、下单幂等、媒体回显 host（09-26 01:2x）

### 8.1 `POST /order/calcAmount`（会员态，N-6）

请求体与 `generateOrder` 同源（`OrderParam`：`cartIds` + `couponId` + `useIntegration`；`memberReceiveAddressId` 可不填）。
响应 `data` 是 `OrderAmountVo`：`totalAmount / freightAmount / promotionAmount / couponAmount / integrationAmount / integration / payAmount`。

- 🔴 **它与下单共用同一段计算**（`OmsPortalOrderServiceImpl#calcAmountOf`：建订单项 → 券分摊 → 积分分摊 → 实付 → 金额装配）。
  改前是两套：结算页读的 `generateConfirmOrder` 只算 `total − promotion`，券和积分**只在下单那一刻才算**
  ⇒ "结算页显示的应付不是最终应付"是结构问题。现在 `payAmount` 与下单后 `oms_order.pay_amount` **逐分相等**（判据③，IT 现证）。
- ⚪ 只读库：不锁库存、不生成订单、不改券状态。但**库存守卫共用** ⇒ 库存不足时试算和下单给同一条失败（`库存不足，无法下单`），不留两套口径。
- 🔴 **`payAmount` 算成负数会被直接拒**（批33 P-25 第二条）：`OmsPortalOrderServiceImpl.calcPayAmount:813` 是试算与下单共用的唯一收口，负数 ⇒ `HTTP 200` + `code:500` + `"本单优惠后金额为负数，优惠与订单金额不匹配，请重新结算"`，两种优惠叠出负数也一样（`OrderPayAmountFloorTest` 四条，含"正好 0"这条边界——0 元单不是异常）。⚠️ 券的**门槛是有的**，但那是 `sms_coupon.min_point`，比在 `UmsMemberCouponServiceImpl.listCart:118-151`，管的是"够不够资格用这张券"；而"减完不许为负"改前无人负责 ⇒ 本闸补的是这半格。
- 🔴 **门槛比较已改成逐值比（批36 P-30，09-27）**：老写法 `totalAmount.subtract(minPoint).intValue() >= 0` 里 `intValue()` 是**向零截断**，
  所以误判面不是"带小数的门槛"，而是**任何门槛下方不足 1 元那一整段**（现网 6 张券 `min_point` 全是整数：`27=100 / 28=1000 / 29=4000 / 30=2000 / 31=500 / 39=1`，`NULL` 0 张，一样中招）。
  现在收进 `reachesMinPoint()` 用 `compareTo`；`minPoint` 为 null 当"没设门槛"放行（老写法在 null 上是 `subtract(null)` 的 NPE ⇒ 整页 500，那比多放行一张严重得多）。
  指定分类/指定商品那两支还各有半句 `totalAmount.intValue() > 0`（分类内 0.50 元被当成"没有钱"）⇒ 同步换成 `compareTo(BigDecimal.ZERO) > 0`，
- 🔴 **悬空券流水不进结算候选（P-41，批227，10-07）**：后台删掉一张已发出去的券后，会员的 `sms_coupon_history` 仍指向那张不存在的券 ⇒ 候选 JOIN 出的 `coupon` 为 null。修前 `UmsMemberCouponServiceImpl.listCart:183` 直接 `getCoupon().getUseType()` ⇒ **`POST /order/generateConfirmOrder` 整页 HTTP 500**（活体：PC 批79 于 16:31 实测，栈 `Cannot invoke "SmsCoupon.getUseType()" ... getCoupon() is null`）。修在**候选查询这一层**：`SmsCouponHistoryDao.xml#getDetailList` 加 `AND c.id IS NOT NULL`（语义「券都没了，它就不是候选」；⛔ 不在 Java 里逐处补空判——那会把同一条语义抄第二遍）⇒ 同一探针号（1000040，两条悬空流水仍在）复打 **HTTP 200 + code:200**（本仓批227 17:2x 复证，jar 17:02 晚于 XML 修复）；判据 `DanglingCouponHistoryFilterIT` 3 条，变异摘掉该条件 ⇒ 3 格全红且**原样复现上面的 NPE 栈**。
- 🔴 **写侧一致性补齐（P-41 候选②，批234，10-07）**：删券口现在**连带置失效**——`SmsCouponServiceImpl.delete()` 在三连删之后把该券名下 `use_status=0`（从未使用）的领取流水置为 **2**（schema 注释既有失效值，全仓无第二处按行值写它）；**已使用（=1）的行一个字段不动**（连着 `order_id`/`order_sn`，是真实使用审计）。顺序在后 ⇒ 置失效失败最坏退回悬空形态，读侧（上一条）兜底，不会复活结算页 500。判据 `CouponDeleteHistoryInvalidationIT` 4 格（真 MySQL：未使用→2 / 已使用不动 / 活券不受牵连 / 无流水删券照旧），变异 M1 摘调用 ⇒ 红 2 格、M2 摘 `use_status=0` 过滤 ⇒ 红在审计格；共享 dev 库零写入（P-41 复现样本 65/76/80/81 按用户令原样保留）。
  🔴 而"分类内 0 元仍判不可用"这条老语义没翻面（判据⑥钉着）。
  - **消费端后果**：`/member/coupon/list/cart/{type}` 的 `type=1`（可用）会变少 —— 一部分券从"可用"挪进"不可用"。这是用户 09-26 裁决过的可接受结果（"差 3 毛也算够"不该成立）。
  - 一手两端读数（探针号 member 12，合成商品 0.50 元 ×1 ⇒ T=0.50，持券 39 门槛 1.00）：**改前** `type=1=[39]`、`type=2=[]`（0.50 对 1.00 判成够格）；
    **改后** `type=1=[]`、`type=2=[39]`。试算那处 `POST /order/calcAmount {couponId:39, cartIds:[…]}` 改后回 `code:500 该优惠券不可用`
    （`OmsPortalOrderServiceImpl:980` 的 `getUseCoupon` 走的正是同一个 `listCart(…,1)` ⇒ 门槛与试算同源，不会两处各判一套）；不带券那回 `code:200 totalAmount=0.5 payAmount=0.5` 是阳性对照。
    ⚪ 一句**推断**（没量到改前的试算读数，代码已改）：改前这一发不会走到"该优惠券不可用"，而会走到批33 那道负额闸 —— 要量就把变异 N1 装回去重启 portal 一次。
  - 夹具按 id 删净并回读：`oms_cart_item` member12 回到基线集合 `[142,160..166]`（含软删）、合成商品/sku `900003` 计数 0、`sms_coupon`/`sms_coupon_history` 仍 6/18 条、券 39 的领取记录 `use_status=0` 未动、`pms_sku_stock` 98/102 逐字未动。
  - ✅ **同族那处也已改（批38，09-27 19:1x）**：`OmsPromotionServiceImpl.getProductFullReduction` 两处一起换成 `compareTo` ——
    ① 选档判定 `.subtract(fullPrice).intValue() >= 0`（差不到 1 元也算满足该档）；② **排序比较器**同样带截断（两档相差不足 1 元被截成"相等"⇒ 稳定排序不动 ⇒ 下游"取第一个满足的档"按插入顺序选到**低档**，用户少减钱）。
    🔴 **现网可达性照实说**：09-27 只读现证 `pms_product_full_reduction` 36 档 `full_price` **全是整数**、`pms_sku_stock` 96 个价与 `pms_product` 20 个价也**全是整数**
    ⇒ 整数减整数不产生小数 ⇒ **本批改完没有任何一件商品的档位或实付发生变化**，它是**潜在修正**（后台把价格/档位填成两位小数是合法输入，一旦带小数误判面就是"档下方不足 1 元"那一整段）。
    判据因此用**带小数的夹具**（钉代码不钉数据）：`CartFullReductionThresholdTest` 4 条 + 三发变异（H1 选档退回截断 ⇒ 1 红、H2 排序退回截断 ⇒ 1 红、H3 `>=`→`>` ⇒ 3 红）。
    ⚪ 同文件 `getProductLadder`（打折按件数）比的是整数 `count`，**没有这个毛病**，本批未动。
- ⚠️ 金额是未舍入的计算值（实测 `integrationAmount` 回 `2.00000` 而落库是 `2.00`）⇒ **比较金额要用数值，不要比字符串**。
- 积分规则取自 `ums_integration_consume_setting` id=1（种子 `100/50/100/1` = 100 积分抵 1 元、单笔上限 50%、最小使用单位 100、可与券同用）。

### 8.2 下单幂等 `X-Mall-Order-Idem`（N-7）

| 情形 | 结果 |
|---|---|
| 不带请求头 | 行为与改前**逐字一致**（两次请求 = 两单）⇒ H5 现状不被打破 |
| 带键、首次 | 正常下单；订单 id 写回该键（TTL `mall.order.idem-ttl-seconds`=120 s） |
| 带键、重复（首单已完成） | `code:200` + `data = {"orderId": <首单 id>, "duplicated": true}` ⇒ **不再走购物车/库存/券任何一步** |
| 带键、重复（首单还在处理中） | `code:500` + `订单正在处理中，请勿重复提交`（不编造订单号） |
| 键不合形（非 8~64 位 `[A-Za-z0-9_-]`） | `code:500` + `幂等键不合法…`，且**校验排在任何写之前** ⇒ 零订单、零 Redis 键 |

- 键形态：`mall-dev:order:idem:<memberId>:<客户端键>`。🔴 带 memberId 是必需的：否则两个人用同一个字符串当键，后者会拿到前者的订单 id。
- ⛔ **不加数据库唯一索引**（那是 DDL，§2 禁令）。⇒ 这枚闸门是**尽力而为**：挡"用户连点/前端重发"，
  不承诺两个进程真并发在同一毫秒各成一单的情况——要彻底堵只有唯一索引。这条与支付侧 `PaymentIdempotentGuard`（靠条件 UPDATE 影响行数）的区别写在类注释里。

### 8.3 `minio.public-endpoint`（N-10，后台那份）

`mall-admin` 的上传回显 host 现在由 `minio.public-endpoint` 控制；**留空 = 沿用 `minio.endpoint`**（dev 行为不变）。
上传/删除本身仍走内网 `endpoint`。✅ **历史数据里的 `localhost:9000` 已于 2026-10-03 批131 归一**（D78；用户 19:4x「② 你可以自己确定」⇒ 定值 `http://localhost:9000/mall`）——🔴 活库现读是 **433 行 / 543 处**（那句 493 是 **seed dump 口径**，差 50 处 = 后来新增的车行/订单行），实际写集 **14 行**（`ums_admin.icon` 5 / `ums_member.icon` 2 / `pms_product.detail_html` 1 / `pms_product.detail_mobile_html` 6）：把 `https://localhost:9000`（实测 `code=000`，MinIO 的 9000 只发 HTTP）与协议相对 `//localhost:9000`（78 处，换机即裂）收成已实测可用那一种；后置两不变量 = 非目标写法归 0 且**总处数 543 前后不变**。备份留云机 `~/backups/mall.pre-p10-20261003200354.sql`。⚠️ **dev 库里 `localhost` 这个 host 本身仍在串里**（环境事实，不是残留缺陷）⇒ 换机器看图仍裂，要真断开得先有媒体域+TLS+OSS 那一跳；细则见 `docs/operations/runbook.md` §8「批131」段。
新上传的回显从此受这个键控制。portal 那份（批29 乙组）本来就只回对象 key，不受影响。

## 9. 批30 P2 三件：价格区间、收藏可区分、默认地址（09-26 15:2x~15:5x，全部零 DDL、零新增网关放行）

🔴 **本节三格都有真读数**（两趟，读数出处 `logs/2026-09-26-批30P2-价格区间收藏区分与默认地址.md` §4 与 §6）：
① 门禁 `mvn -o test` **150 全绿**（09-26 15:38，29.156 s，逐模块 common 32 / admin 22 / search 13 / portal 77 / gateway 6，F=E=0）；
② §9.2 那条端点的**变异 M**（15:5x，A 档零服务：注入改前形状 ⇒ 3 条里恰好 1 条红，还原复跑 ⇒ 3/3 绿）；
③ 🔴 **N-11 / N-13 的行为判据已真跑**（16:2x~16:5x，C 档 Testcontainers 真 ES + 真 MySQL + 真 Redis）：
   `PortalReadEndpointsIT` **8/8**、`SearchEsChainIT` **3/3**，并进**三模块 IT 合跑真数 132 全绿**（admin 21 + search 3 + portal 108，18:27 min，F=E=0）；
   变异 **L**（摘 portal 两行 `criteria.andPrice*`）与 **K**（摘 ES 侧 `hasMin||hasMax` 那道 range）各**恰好咬一条**（两条读数同为「期望筛后条数、实得未筛的 20」）。
   ⚠️ 第一趟跑出来 portal 红过一条，根因是**判据自己发了非法入参** `pageSize=500`（本仓 `RequestParamGuardInterceptor` 的上界是 100，`T-29`/D33 的既定行为）⇒ 改夹具为 `pageSize=100`，守卫一行没动。

### 9.1 `minPrice` / `maxPrice`（N-11，两条 search 同语义）

| 端点 | 形状 |
|---|---|
| `GET /mall-portal/product/search` | 新增两个**可选**参数，`BigDecimal`，单位元；`price` **闭区间**，只给一端 = 半开区间 |
| `GET /mall-search/esProduct/search` | 同上（ES 侧 `range` 打在 `price` 上）；与 `brandId`/`productCategoryId` 合进**同一个 bool** 之后再 `withFilter` |

- 守卫：任一端为负、或 `minPrice > maxPrice` ⇒ `Asserts.fail("价格区间不合法")` → 本仓失败体（`code:500` + 该文案）。
  ⛔ **不许退化成"静默空集"**：填反了和"真没货"对前端是两件事。
- 🔴 ES 侧为什么必须合并成一个 bool：`NativeQueryBuilder.withFilter` 是**赋值**语义，连调两次后一次会把前一次整条顶掉
  ⇒ 改前"品牌 + 价格"同时给的时候，先给的那个条件静默失效。回归判据因此配一条阳性对照「带区间必须比只带品牌少」，
  否则那条断言在两种条件下都成立（恒真）。
- ⚪ 两端分页基数仍不一致（portal 1 基 / ES 0 基，见 `docs/api/search.md` §2），新增参数不改变这一点。

### 9.2 `POST /member/productCollection/add` 的返回体变了（N-12）

| 情形 | 改前 | 改后 |
|---|---|---|
| 首次收藏 | `code:200` `data:1` | `code:200` `data:1` `message:"收藏成功"` |
| 早已收藏 | 🔴 `code:500` `message:"操作失败"`（通用失败体） | `code:200` `data:0` `message:"该商品早已收藏"` |

- 服务层 `MemberCollectionServiceImpl.add` 一直回 1/0（Mongo 里查得到就不写），**把信息丢掉的是控制器**。
- ⚠️ 调用方影响（🔴 这是 H5 在打的端点）：以前靠 `code !== 200` 判失败的写法，现在重复收藏会走成功分支。
  要区分只看 `data`：`1` = 新增，`0` = 早就收藏过。两个前端仓的接线未改，
  现状是把 `code:500` 弹成"收藏失败"提示 ⇒ 这一格属 🟡 未联调。
- 存储是 MongoDB ⇒ 本批三条断言跑在**零容器**的控制器单测里（`MemberCollectionAddShapeTest`，mock 掉 service），
  真 Mongo 往返不在本节读数内。

### 9.3 `GET /member/address/default`（N-13）

- 回当前会话会员 `default_status = 1` 的那一条；🔴 **没有默认地址回 `data = null` + `code:200`**（"没设默认"是业务态，不是错误），
  匿名打仍是 `code:401`。
- 多行 `default_status = 1` 时按 `id` **升序**取第一条 —— 排序不是装饰，因为库里**可能仍存在**多条默认行。
  ~~`POST /member/address/add` **不清旧默认值**（只有 `update` 清）~~ 🔴 **批223（2026-10-07，用户 blanket 授权下的行为变更）已补齐**：
  `add`/`update` 共用 `clearOldDefault` **唯一落点**，`add` 在**插入前**清、接口补 `@Transactional`（与 `update` 同形）⇒
  **新写入不再攒多默认行**；读取侧的 `id ASC` 确定性**保留**（历史行不清——修前现网多默认会员 0 个，动存量=无证改可见状态）。
- ⚠️ 路由优先级：同一个类里挂着 `GET /{id}`，字面段 `/default` 靠 `PathPattern` 的特异度胜出。
  这条**读码推不出来**，所以判据挂在真 MVC 上：若落进 `/{id}`，`"default"` 转 `Long` 会失败并回 `code:500`，
  绝不可能带出默认地址那一行 ⇒ "200 + 那一行"本身就含了阴性对照。
## 10. 批54：会员资料编辑口 `POST /sso/profile/update`（前端仓 `plan/04` 的 **P-20**，09-28 02:0x，零 DDL、零新增网关放行）

**形状**：`@RequestBody MemberProfileUpdateParam` ⇒ 七个可编辑列，**全部可选，不传 = 不改这一列**：
`nickname`(≤64)｜`icon`(对象 key)｜`gender`(0/1/2)｜`birthday`(严格 `yyyy-MM-dd`，不许晚于今天)｜`city`(≤64)｜`job`(≤100)｜`personalizedSignature`(≤200)。
成功回 `CommonResult.success(getCurrentMemberForDisplay(), "资料已更新")` —— 走的是 §5.6 那份裁过 `password` 的投影，前端拿到即可刷新，不用再打一次 `/sso/info`
（⚪ PC 端实现选的是"保存成功后再走一次 `auth.fetchMember()`"，理由是刷新只留一条路径、不在两处各写一份投影解析；两种都对，别再新增第三种）。
✅ **2026-10-02 批109 已修**（`UmsMember.birthday` 加 `@JsonFormat(pattern="yyyy-MM-dd", timezone="Asia/Shanghai")`，**IANA** 时区才认 1986~1991 的 +09 夏令时；固定 `GMT+8` 会把 1990-05-06 算成 05-05）⇒ `/sso/info` 出**纯日期** `yyyy-MM-dd`。判据 `UmsMemberBirthdayJsonTest` 2/2 + 变异 2/2 红。**（以下为改前形状的原文存档）** 🔴 **改前：`birthday` 那一列的回包形状有个坑（前端仓登记为 P-33）**：库里是 DATE 列，实体用 `java.util.Date` 装它且没有 `@JsonFormat`
⇒ 回的是**带时区的 datetime 串**（09-28 面板现证：库里 `1990-05-06` ⇒ 回 `"1990-05-05T15:00:00.000+00:00"`，1986~1991 中国夏令时把偏移撑成 +09），
**入站收 `yyyy-MM-dd`、出站却不原样回那一天** ⇒ 消费方要么按本地日归一（PC 端 `dateText()` 这么挡的，只在浏览器与服务端同 tz 时成立），要么等本仓把这一列投成 `yyyy-MM-dd`。

**四道闸（每条都有判据，见 `mall-portal/src/test/java/com/dev/mall/portal/it/MemberProfileUpdateIT.java` 七发）**：
1. 🔴 **身份与权益列没有入参位置**——DTO 里压根没有 `phone`/`password`/`status`/`memberLevelId`/`integration`/`growth`/`sourceType` 的 setter，
   多传的被 Jackson 丢掉（`FAIL_ON_UNKNOWN_PROPERTIES` 默认关）；被改的账号只从会话取（`getCurrentMember().getId()`），入参里也没有 `memberId`。
   J2 同时断"B 那一行逐字未变"与"A 的 phone/积分/状态/等级/来源未变"，两头都堵。
2. 🔴 **`icon` 复用评价/退货那道归属守卫**（`MemberMediaKeys.isOwnedKey`）：只收 `member/<自己的 id>/yyyyMMdd/<32hex>.<五档扩展名>`，
   外链、别人的 key、目录回溯、带查询串的 URL 五形全拒，且文案点名规则（J4 成对跑：合法 key 必须能过）。
   ⚠️ 与 §5.11 的入库白名单同源 ⇒ 两处要一起改记得这两个调用点（`grep MemberMediaKeys`）。
3. **超长自己先判**：库里 `sql_mode` 带 `STRICT_TRANS_TABLES`，交给 MySQL 只会抛一个 `DataIntegrityViolation`（用户看不懂、`GlobalExceptionHandler` 刻意不接 catch-all，D39）
   ⇒ 服务端按列宽（`information_schema` 现读）先拒并给出「昵称最长 64 字符，当前 65 字符」这种话（J5；变异 M3 撤掉断言后确实变成 Error 而不是 Failure，坐实了这句）。
4. **写完必失效会员缓存**（`memberCacheService.delMember`）：Redis 里那份 `UmsMember` 是**带散列**的，不失效会让 `/sso/info` 与本次响应继续回旧值（变异 M4 当场被 J1 抓到）。

**审计**：`LOGGER.info("event=member_profile_updated member_id={} fields={}")` —— 只记**改了哪几个字段名**，不记值（值里是个人数据）；
🔴 不落表：`ums_risk_event` 现库不存在（09-28 批49 现证），建表 = 触 DDL 禁令（`AGENTS.md` §2），执行权在用户/DBA。

⚪ **刻意没做的两格**（都归产品裁决，不是漏实现）：① 清空头像——传空串被拒而不是清掉，误清一次用户自己恢复不了；
② 用户名/手机号变更——涉及登录凭据与找回通道的重绑定，不是"资料编辑"。

## 11. 会员自助注销 `POST /sso/member/cancel`（前端仓 `plan/04` 的 **P-35**，10-03 交付，零 DDL、零新增网关放行）

🔴 **这一节是 10-03 批135 补写的**：端点在 `docs/` 里此前**零命中**（`grep -rn "sso/member/cancel" docs/` 空），
也就是交付时只落了 `logs/` 与队列，没同步行为面文档 —— 违反收口六件套第 ④ 条，按实记一句，不做追溯修饰。

**契约**：入参只有 `password` + `confirm`（`MemberCancelParam`），🔴 **没有 `memberId` 可自报** —— 被注销的账号
只从会话取（`getCurrentMember().getId()`），与 §5.5 改密口、§10 资料口同一套纪律，多传字段被 Jackson 丢掉而不是照办。
挂在 `/sso/**` 且不在网关免登录名单 ⇒ 天然要会员登录态。回执 `code:200` + `data:null` + 文案「账号已注销，所有登录会话已失效」。

**确认强度**：已登录 + 口令 BCrypt 再校验 + 显式 `confirm=true`。🔴 短信通道基线是 `mall.sms.channel=disabled`
（§5.10：`DisabledSmsChannel` 明确失败、不假装发送；开发取码走 dev profile 的 `logging` 档日志行，见 §5.1）
⇒ 注销链路上**没有** SMS 二次确认，这是用户口径下用 `confirm` 顶替的（`MemberCancelParam` 类注释写明），不是漏实现。

**级联四步（`UmsMemberServiceImpl.cancelMember`，按序）**：
1. **随号删**：购物车行、收货地址、商品收藏、浏览历史（这两枚在 **Mongo**）、`sms_coupon_history`；
2. **订单保留不删**（财务/售后凭据），脱敏：收件人姓名/电话/详细地址改成占位，🔴 **批233 起 `member_username` 一并遮罩**
   （用户 10-07 拍「遮」：留首字符 + `***`，`alice → a***`，空/缺 → `***`；**`member_id` 刻意不动** —— 订单仍可追溯到匿名化后的会员行）；
3. **会员行软删 + 匿名化**：`username → deleted_<id>`、`nickname` 占位、`icon/signature → NULL`、
   🔴 `phone → NULL`（**不能置空串**：`phone` 上有唯一索引，多个空串会撞键，而 NULL 不参与唯一性）、
   `password` 换成 CSPRNG 随机散列（⛔ 不是置 null —— 要让之后的 `checkpw` 走正常失败分支而不是抛异常）、`status=0`；
   ⚠️ 这里用 `updateByPrimaryKey`（整行）而不是 selective，因为 selective 会**跳过 null 列**、`phone` 就清不掉；
4. **缓存失效 + 踢全部会话**（`revokeSessions(memberId, false)`，不保留当前会话）。

🔴 **批233 补（2026-10-07）**：第 2 步的脱敏此前**不含** `member_username`（批137 发现：注销后订单行仍留原登录名，
而会员行已变 `deleted_<id>`）—— 用户拍「遮」后落地：`maskUsername` 留首字符 + `***`。
判据三件：`MemberCancelCascadeIT` 判据④扩（A 的 `member_username` 落遮罩 / B 不连坐 / `member_id` 不改写在原处）+
`MemberCancelTest.usernameMaskEdges`（空/缺/单字）+ 变异（摘 `setMemberUsername` 一行 ⇒ 单测与 IT **各红一格**）。

🔴 **券名额回退的方向语义（`PortalCouponDao.rollbackCountsOnHistoryDelete`）**：领取是 `count-1 / receive_count+1`
（`count` = **剩余名额**），所以回退必须 `count+1 / receive_count-1`。
⚠️ 这条方向此前**只有源码对照、没有活体判据**（P-35 收口时自己标的 🟡；批130 复核正是抓到 `count` 被误写成 `-1` 的真 bug）。
10-03 批135 把它转成活体判据：`CouponGuardIT.cancelRollbackExactlyCancelsAClaimAndKeepsQuotaSumInvariant`
（**往返恒等** + `count + receive_count` **之和不变**）与 `cancelRollbackClampsAtZeroAndSkipsRowsWithNothingToReturn`
（`GREATEST` 夹逼不为负 + 两列都 0 的空行不写，后面紧跟一条 `receive_count>0` 要放行的阳性对照）。
活库同步量过（云机 `mall` 库，10-03 23:5x 复测，只读 SQL `.qoder-tmp/b135-quota-live*.sql`）：`sms_coupon_history`
共 **18** 行、**17** 行挂在现存 6 张券上，**逐券** `receive_count` == 该券历史行数（不等者 **0** 张）、
6 张券全满足 `publish_count == count + receive_count`（不等者 **0** 张），且落在 `receive_count=0` 或 `count=0` 的券上的历史行 = **0**
⇒ 不存在"注销给已回收完的券凭空抬出一格名额"的活账，该不变量现进网。⚠️ 唯一 1 行游离（`id=65` → 已不存在的券 `38`）：
注销它时那条回退 UPDATE 命中 **0 行**、不报错也不写脏数据 —— 正是 `WHERE id = #{couponId}` 这个形状决定的（那是**种子遗留行，本批不删**，属 DML 决定，登记见日志 §5）。

**判据**：`MemberCancelTest` 8 条（确认位/口令空/口令错/无登录态四发"拒且**一张表都不动**"，
口令对才软删+匿名化、订单只脱敏不删、随号数据各删一次且券按每条历史各回退一次、缓存失效+踢全部会话）
+ `CouponGuardIT` 10-03 新增 2 条（上面那段回退方向，真 MySQL）
+ 🔴 `MemberCancelCascadeIT` 批137 再加 1 条（累计该类 4 条）：**订单只脱敏不删** —— A 的订单行与订单项
  必须**还在**、`delete_status` 仍 0、`member_id` 不许改写，收件人三格落占位（「已注销」/「`00000000000`」/「已注销」），
  B 的三格一个字不动。变异三发各红在不同断言行：M5 摘掉整步脱敏 ⇒ `:360`；**M6 把 selective 更新换成 `deleteByExample` ⇒ `:348`**；
  M7 把归属条件换成全员 ⇒ `:367`。⚠️ **断言顺序是判据的一部分**：「保留不删」四条必须排在「三格变占位」之前，
  否则 M6 那发会先在「占位」那条红（订单被删 ⇒ 读回来是 `null`），真正要抓的语义反而归不到位
+ 🔴 `MemberCancelCascadeIT` 3 条（10-04 批136，真 MySQL + 真 Mongo + 真 HTTP 登录态）：
① Mongo 两集合按人清零且对照会员一条不少；② MySQL 三张表按人删干净 + **券名额每条历史各回退一次**
（A 两条历史 ⇒ `count` 5→7、`receive_count` 3→1；只 +1 就是循环写成了"整次注销回退一次"）；
③ **第二个注销者也必须成** —— 这条量的就是上面那句「`phone` 置 NULL 而不是空串，因为 `idx_phone` 是唯一索引」：
变异把 `setPhone(null)` 改成 `setPhone("")` 后，第二发注销在真库上抛
`DuplicateKeyException: Duplicate entry '' for key 'ums_member.idx_phone'`（原文 `.qoder-tmp/b136-m4-detail.txt`），
⛔ 桩测永远撞不到这个键。

⚪ **仍欠（照实记，别当已交付）**：① 前端页在 **PC 仓**（跨仓，本仓不代做）；
② ~~收藏/浏览历史的删除没有 Mongo 活体判据~~ ⇒ ✅ **10-04 批136 已补**（上面 ③ 条，`MemberCancelCascadeIT`）；
③ ~~订单脱敏那一步（`maskOrderReceiverInfo`）在 IT 里**没有断**~~ ⇒ ✅ **10-04 批137 已补**（上面第 ④ 条）。
④ ⚪ **新发现的一条口径问题，⛔ 本批不自拍**：`maskOrderReceiverInfo` 只改收件人三项，
   `oms_order.member_username` 里**仍是原登录名**（注销后会员行那侧已变 `deleted_<id>`，两行从此不一致）。
   要不要连它一起遮 = 产品/隐私口径（与批130 手机号同款），⚠️ 而且它与「订单必须可追溯」相互拉扯 ——
   同一行里 `member_id` 是**刻意保留**的（判据就钉着「不许改写」），⛔ 遮 username 不遮 member_id 说不通 ⇒ 归你拍，登记在 `plan/09` §2.1。


## 四条 NULL 下网与「商品不存在」的业务化报错（2026-10-13 批338）

四条同一个形状：**列在 DDL 里可空、写侧不保证填它，读侧却用拆箱比较或 `compareTo(null)`**。今天都收成 `static` 一处判定，失败方向一律是**业务提示**，⛔ 不是 HTTP 500。

| 面 | 列与出处 | 现行口径 | 落点 / 判据 |
|---|---|---|---|
| 促销类型 | `pms_product.promotion_type int(1) NULL DEFAULT NULL`（`mall.sql:1125`） | `NULL` = 不命中任何促销档，走「无优惠」那支（购物车/结算照常渲染） | `OmsPromotionServiceImpl#promotionIs(Integer,int)`（`:48/:65/:88` 三处）+ `PmsPortalProductServiceImpl:129/:136` 改 `Integer.valueOf(3/4).equals(...)`｜`NullColumnGuardFamilyTest` ①a/①b |
| 会员积分 | `ums_member.integration int NULL`（`:2728`），而 `register` 只写 5 个字段（`UmsMemberServiceImpl:195-205`） | 持有列 **NULL 按 0 计** ⇒ 上层回「积分不可用」；入参缺失也算不可用 | `OmsPortalOrderServiceImpl#hasEnoughIntegration(use,held)`（`:973`）｜同上 ②a |
| 券有效期 | `sms_coupon.end_time datetime NULL`（`:1789`），领取侧 SQL 本就容得下 `end_time IS NULL`（`PortalCouponDao.xml:14`） | 没填截止日 = **不过期**（可达门槛就进可用列），⛔ 不许把整张结算券列表打红 | `UmsMemberCouponServiceImpl#notExpired(endTime,now)`（`:191/:204/:217`）｜同上 ③ |
| 商品详情 | `GET /product/detail/{id}` 在网关匿名白名单里 | 查不到或 `delete_status=1` ⇒ `code:500` +「商品不存在或已删除」，⛔ 不再是 `product.getBrandId()` 的 NPE（形状与后台 `PmsProductServiceImpl#update` 一致） | `PmsPortalProductServiceImpl#detail`｜同上 ④a/④b/④c（④c 是反向格：在册商品不许被新守卫误挡） |

🔴 **现库读数**（2026-10-13 18:0x，本机 `cm-mysql` 的 `mall` 库；口令只在容器内展开）：
`promotion_type IS NULL` = **0** 行、`sms_coupon.end_time IS NULL` = **0** 行（潜在形状），
`ums_member.integration IS NULL` = **34 / 46** 会员 ⇒ **积分那一格是活体故障**（七成会员走到就用不了），
`pms_product_ladder count=0 AND discount=0` = **25** 行但属主商品无一为 `promotion_type=3`（⇒ 批336 的读侧滤网是下网，不是当天止血）。

另附本批把 **批336 那句 SQL 守卫**在真库证掉的六格（`SkuStockLockGuardIT`，改库存与 `lock_stock` 的账在门禁档评估不了）：
低于锁定量的改量被 `IF(...)` 拒绝（`stock` 保持原值而 `price` 照写 ⇒ 证明确实执行到了）、恰好等于锁定量允许、
`lock_stock=NULL` 按 0 计（`IFNULL`）、已异常行（`stock<lock_stock`）不推得更坏、三次 DAO 写之后新增异常行 = 0、
服务口 `/sku/update` 被前置校验拒且账面零变化 + 整批前置校验让同批合法那条也不留半套。

## 支付域事件台账只读口 `GET /internal/ops/trade-events`（MO-D104-7c，2026-10-17）

C 端**不可达**（`/internal/**` 前缀不经网关对外），登记在本页是因为它读的是本页 §1 那张订单表的**副作用账**，
且它是支付域唯一一条「事件可读」的出口。行为面与口径见 `docs/backend/mq-queues.md` §8。

| 项 | 契约 |
|---|---|
| 方法与路径 | `GET /internal/ops/trade-events`（控制器 `InternalOpsTradeEventController.java`，整类只读，⛔ 无写方法） |
| 门 | 两道，缺一不可：① 请求头 `X-Mall-Internal-Token`（`InternalAuthInterceptor` 对 `/internal/**` 统一要，缺/错 ⇒ 实测 401）；② `mall.ops.enabled=true`（`@ConditionalOnProperty`，关档 ⇒ 路由不注册 = 404 语义） |
| 入参 | `orderId`（**必传**，long；缺席 ⇒ 实测 HTTP 400 由 Spring 自己发，`GlobalExceptionHandler` 刻意不收 4xx）；`limit`（可选，缺省 50，**1~200**，越界 ⇒ `code:404 limit 必须在 1~200 之间`，⛔ 不静默截断） |
| 出参 | `data` = 事件行数组，按 `id` **倒序**（最近 N 条）；每行 `id / create_time / event_type / source / order_id / order_sn / schema_version / payload / idempotency_key / published_at` |
| `payload` | 库里是 JSON 列，出口**解析成结构化对象**再出（决策 D8：⛔ 让下游拿正则抓 TEXT）。入账行有 `pay_type`/`item_count`，回调行有 `stage`（`sign` 验签没过 / `verdict` 逐字段核对没过）+ `detail`/`trade_status`/`total_amount` |
| 🔴 命中口径 | `order_id = :orderId` **或** `order_sn = 该订单的 order_sn`。后一半是必需的：验签失败的通知走到落账时订单还没解析出来 ⇒ 那一行 `order_id` 是 NULL、只有 `order_sn`；只按 id 过滤 ⇒ H2「回调到达但被拒」永远读空（变异刀 M1 摘掉它，实测恰红 R1+R3） |
| `published_at` | 恒 NULL，而 portal 的 `ObjectMapper` 是 `Include.NON_NULL`（`config/JacksonConfig.java:29`）⇒ **这个键在 JSON 里整条不出现**。这就是「第一跳不投 MQ」的读数形态，relay 落地后它才会出现 |
| 权限面 | 🔴 `ops_reader` / `ops_writer` 对 `ops_trade_event` **零授权**（7b 的 T6 现证：表级/列级/库级各 0 行）⇒ 台账的读法只有这一条 HTTP 口，走的是 portal 自己的应用账号；⛔ 别为省这枚端点给 ops 账号放权 |
| 判据 | `TradeEventReadApiIT`（portal，5 格：R1 H2 转实非空 + 阳性对照、R2 入账行结构化可读、R3 内部凭据门（缺/错/对三档同请求）、R4 `mall.ops.enabled` 门控声明、R5 参数边界与 limit 截断）；mall-ai 侧 `tests/test_ops_trade_events_tool.py`（11 格） |

## 券额度补发/回收口 `POST /internal/ops/reconcile/coupon-quota`（MO-D104-3c，2026-10-17）

- **管的账**：领取链路是三件事 —— `decreaseCount`（`count-1 / receive_count+1`）+ `insertHistoryIfQuotaLeft`（限领守卫可能挡下）+ 落一条 `sms_coupon_history`。三件事没有跨语句原子性 ⇒ 会出现「名额扣了而 history 没落」或反之。这一口把两列拉回**同一个真源**：`receive_count := COUNT(history where coupon_id=?)`，而 `count` 反向补/收同样的量。
- 🔴 **真源只有一个：`sms_coupon_history` 的行数。⛔ 不许拿账面 `receive_count` 复算账面** —— 那样任何偏差恒等于 0，这枚口就是假的。
- **方向与守恒**：`drift = receive_count - historyRows`。`>0` ⇒ 名额被白占 ⇒ **补发** `count+drift`；`<0` ⇒ 有人绕过守卫领走 ⇒ **回收**。两列**同笔**写、方向相反 ⇒ **`count + receive_count` 恒定**，这一对前后相等（响应里的 `quota_total_before/after`）就是注册表 `verifier` 那句「额度守恒」的可读数形态，⛔ 只用 `result` 一个词交账不算。
- **三道守卫**（服务层预检 + SQL 各一道，⛔ 不合并成一道）：① `drift==0 ⇒ 不写、直接 `ALREADY_CONSISTENT`、0 行`（重复调用就落这里，注册表 `idempotency_scope=coupon:{coupon_id}:quota` 靠它）；② `count+drift < 0 ⇒ 409 QUOTA_RECLAIM_EXCEEDS_REMAINING`，账面一格不动（负剩余 = 凭空多出一个发券口子，与 `rollbackCountsOnHistoryDelete` 的 `GREATEST` 夹逼同口径）；③ UPDATE 的 `WHERE` 带**双列现值** CAS，读到写之间被人领过/退过 ⇒ 0 行 ⇒ 409 `CONCURRENT_STATE_CHANGE`，⛔ 拿旧值当成功。
- **形状**：body 只有 `coupon_id`（注册表 `params_schema` 声明的就这一枚）⇒ **偏差值不由请求体给**，运维点不出「补成几」（与 `stock-lock-ledger`/D104-1 同一口径）。`409 COUPON_ID_REQUIRED|COUPON_ID_INVALID`；`404 COUPON_NOT_FOUND`。⚪ 同族偏离照旧：目标是券模板行不是订单 ⇒ ⛔ 不套订单粒度的 `ops_lock_execution_auth`。
- **判据**：`CouponQuotaReconcileIT` **7 格**（Testcontainers 真 MySQL，夹具号段 996_0xx，⛔ 不动现库）：①补发方向 + 守恒 ②回收方向 + 守恒 ③已一致 ⇒ 0 行账面不动（阳性对照）④**重复调用 0 行**（流程件原判据原文）⑤回收超剩余 ⇒ 拒且账面逐字不动 ⑥两列 NULL 不算偏差（`COALESCE` 那半没接线就报假偏差）⑦入参三形状。变异读数：**M0 改前形态**（本口存在但不复算 ⇒ `drift=0`）⇒ 红 **①②④⑤**；**M1 方向反** ⇒ 恰红 3（①②⑤）；**M2 摘掉负剩余预检** ⇒ 恰红 1（⑤，剩下 SQL 那道挡 ⇒ 错误码变成 `CONCURRENT_STATE_CHANGE`，证明两道各有承重）；**M3 摘掉「已一致不写」** ⇒ 恰红 3（③④⑥）。
- ⚠️ **残余（如实登记）**：① 判据走 service 直调，**没有 HTTP 档** ⇒ `mall.ops.enabled` 门控与 `/internal/**` 令牌对它是结构级成立（本线 🟡 第 ⑪ 格）；② 注册表那枚动作已由 **`Q9`（2026-10-17 20:0x）** 按现形改 `status: candidate`，`status_reason` / `lock_rule` / `impl_ref` 三处同源过期文案同批改（`ActionRegistryIT.couponQuotaRowMatchesTheBuiltWriteFace` 钉住，`enabled` 仍 `false`）；③ `enabled` 照旧 `false` 未翻 —— 翻它的前置缺「HTTP 档 + 审批链端到端」两格，⛔ 拿 7 格直调绿翻档就是假绿。

## 逐单库存偏差修复口 `POST /internal/ops/reconcile/order-stock-delta`（MO-M11-6c / 工单 11-6 写半，2026-10-19）

- **管的账**：C-3 那类「支付实扣/取消释放偏差」——订单已不在「未付款且未软删」态、却仍占着 `lock_stock`（取消后锁未释放 / 已付款残留）。只读复算半（`GET /stock-delta`，MO-D104-3b）已能「归因到单」；本口把偏差行拉回真源。
- 🔴 **目标值不由请求体给**：body 只有 `order_id`（注册表 `params_schema` 就这一枚）；写成多少 = 服务层**事务内**现算的 Σ在途（与 D104-1 写口 / 只读复算口**逐字同源**：`status=0 AND IFNULL(delete_status,0)=0` 才占锁）。运维点不出「补成几」。
- **全有或全无**：逐行 CAS（`expectCurrent` = 本事务刚读的现值，目标 = Σ在途），任一行 0 行 ⇒ 整单 409 `CONCURRENT_STATE_CHANGE`，⛔ 拿半截现场交账；已一致的行直接跳过（重入落 `ALREADY_CONSISTENT`）。复用 `casReconcileSkuLockStock`，**零 DDL**。
- **证据行 98/102**：服务层清单外 + SQL `id NOT IN (98,102)` 双道硬拒（AGENTS.md §2），恒零写入；单只引用证据行 ⇒ 结果 `ALREADY_CONSISTENT`（证据行不出结论，⛔ 不是偏差也不是 404）。
- 🟠 **8.51 范围定界**：只修**锁定账方向**（lock_stock → Σ在途）。C-3 TODO 里 `stock>=n` 那半（支付实扣没落真实库存的「补扣减」）触**真实库存**，属业务规则面 ⇒ 未含，另行授权。
- **形状**：`409 PRECONDITION_FAILED(ORDER_ID_REQUIRED|ORDER_ID_INVALID)`；`404 ORDER_NOT_FOUND`（⛔ 零行不许读成「一致」）；无商品行 ⇒ `NO_STOCK_ROWS`（订单在、没东西可修）。
- **判据**：`OrderStockDeltaRepairIT` **5 格**（Testcontainers，夹具 990_00x/990_30x 段，⛔ 不动 98/102）：①真偏差修复 + 幂等 ②已付款/软删口径 ③证据行零触碰 ④入参三形状 + 404 ⑤NO_STOCK_ROWS。首红=编译级 → 首绿 5/5；变异**刀1 摘证据行分支**恰红 ③、**刀2 摘写半**恰红 ①②，还原 sha256 `594684d3…` 全等。门禁 655 持平。
- ⚠️ **残余（如实登记）**：判据走 service 直调，**HTTP 运行时档**（令牌 401 / 门控 404 的运行时读数）与**审批链端到端**两格未补 ⇒ 注册表 `enabled` 照旧 `false`（翻档=假绿，同族四动作同口径）；admin 侧执行器（`OpsRepairGateway#buildExecutors` C-3 项）与验证器（`OpsRepairVerifier#verifyOrderStockDelta` 判定集 L1/E + `Readings#orderItemSkus` 独立重算）已落，端到端验收归安全验收批。

## 12. 购物车与结算按商家分组（B-MT3，2026-12-16）

- `GET /cart/grouped`（会员登录）：归属只取当前登录会员；`oms_cart_item.merchant_id` 是加购时从 `pms_product.merchant_id` 取的服务端快照（`OmsCartItemServiceImpl.applyServerSnapshot:183`，请求体自报的 `merchantId` 被无条件覆盖）。返回 `{groups:[{merchantId,merchantName,items,subtotal}],totalSubtotal}`，按 `merchantId` 升序、组内按购物车行 id 升序；`items` 是带促销与可购性标记的 `CartPromotionItem`，`subtotal = Σ(price − reduceAmount) × quantity`（券前）；`totalSubtotal` 等于各组 subtotal 之和，只含当前会员自己的行（`listGrouped:212` / `OmsCartItemController:59`）。query 里的 `merchantId` 不参与分组；旧 `/cart/list`、`/cart/list/promotion` 原样保留。
- `POST /order/generateConfirmOrder` 新增 `data.merchantGroups`（`SettlementMerchantGroup` 按商家分组，组 `subtotal` 与 `/cart/grouped` 同口径），原有 `cartPromotionItemList` / `calcAmount` 形状不变。`POST /order/calcAmount` 新增 `data.merchantGroups`，每组带 `totalAmount/promotionAmount/couponAmount/integrationAmount/freightAmount/subtotal/payAmount`，每个 `SettlementItem` 带行合计 `couponAmount`（券额分摊可追溯到明细；平台券仍先用，按现有整单分摊算法落到明细，再按 `oms_order_item.coupon_amount` 列回写）。第一版父单运费默认 0，因此组 `freightAmount` 恒 0、`payAmount` 为扣完券/积分后的该组商品应付；按商家运费分摊随 MT4 子单落地。
- 结算重校验 `OmsPortalOrderServiceImpl.assertMerchantUnchanged:1503`：`generateConfirmOrder:123`、`calcAmountOf:324`（`calcAmount` 与 `generateOrder` 共用）逐行读取 `pms_product.merchant_id` 当前值并与购物车快照 `oms_cart_item.merchant_id` 比对；不一致抛 `ApiException(MerchantErrorCode.ORDER_MERCHANT_CHANGED)`（body `code:409`，message 前缀 `ORDER_MERCHANT_CHANGED`，HTTP 仍 200 走门户既有异常壳）。校验排在锁库存/插单之前 ⇒ 不生成任何父单/明细，也不消费购物车行。拒单/事务内异常时 `OrderSubmitIdempotentGuard.releaseClaim:87` 只删除仍为 pending 的幂等占位（比较与删除用 Lua 原子完成，已写入首单 id 的键不删），同幂等键可立刻按刷新后的购物车重试；合并加购不刷新已有行的旧归属快照，归属变化后按结算拒绝处理（需刷新/重加购物车）。
- 数据：`oms_cart_item.merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营'` + `idx_member_merchant (member_id, merchant_id)`（`document/sql/upgrade-merchant-mt3.sql`，`schema-changes.md` 第 45 行）；`merchant_id=0` 展示「平台自营」，其余查 `ums_merchant.name`，查不到展示「未知商家」。
- 证据：`MerchantCartSettlementIT` 3/3（三店混购 3 组、组内小计之和=总小计；伪造 `merchantId` 与别人购物车行不生效；确认/试算分组小计与购物车一致；平台券 30.00 组与明细之和相等；归属变化时试算/确认/下单三分支均拒绝且 0 新单 + 恢复归属后正常下单阳性对照）；变异（去掉按商家分组 / 去掉重校验）各红后还原；`MerchantCartSettlementIT` + `OrderCalcAndIdempotencyIT` + `OrderDiscountCouponIT` 30/30；门禁 952 持平。

## 14. 支付、售后与退款按子单（B-MT5，2026-12-17）

- **售后申请**：`POST /mall-portal/returnApply/create` 新增可选 `orderItemId`、`returnQuantity`（兼容旧字段 `productCount`）、`refundRequestNo`；`subOrderId` / `merchantId` 即使传入也忽略，服务端从订单明细推导 `sub_order_id` 与商家快照 `merchant_id`，按明细单件 `real_amount × return_quantity` 计算退款金额并写入 `return_quantity` / `order_item_id` / `refund_request_no`。同一明细/子单的累计额度 = 非拒绝申请（待处理/退货中/已完成/处理中退款）的退款金额与数量之和，创建与退款执行前均校验：单项 ≤ 明细行实付（单件实付 × 购买数量）、子单 ≤ 子单商品实付（`total_amount − promotion_amount − coupon_amount − integration_amount`），超限返回 `RETURN_APPLY_OVER_REFUND`；同内容同 `refundRequestNo` 幂等返回成功、异内容返回 `RETURN_APPLY_DUPLICATE_REQUEST`。无子单的存量订单继续走旧父单路径（`sub_order_id`/`order_item_id` 写法与旧金额/旧重复校验保持兼容）。
- **查询字段**：`GET /returnApply/list` 与 `GET /returnApply/detail/{id}` 的 `PortalReturnApplyItem` 追加 `subOrderId`、`merchantId`、`orderItemId`、`returnQuantity`、`refundRequestNo`、`refundStatus`、`appealTime`；`detail` 仍只返回本人申请（越权/不存在同一句失败）。
- **会员申诉（P5-05）**：新增 `POST /returnApply/{id}/appeal`，仅本人、状态为已拒绝(3)且在可配置时限内（默认 48h，`mall.merchant.return-appeal-hours`）可申诉，成功写 `appeal_time`，重复申诉幂等返回 1；未拒绝返回 `RETURN_APPLY_STATUS_CONFLICT`，超时返回 `RETURN_APPLY_ARBITRATION_EXPIRED`。
- **退款与副作用**：退款执行仍由后台/商家接口经内部接口 `POST /internal/returnApply/{id}/refund` 调 portal；新子单订单退款成功后子单 `refund_status` 投影为 1 处理中 / 2 部分退 / 3 全部退 / 4 拒绝（退款不重算父单状态）。部分退款不返券，整父单全部明细全部数量成功退款才返还平台券一次（条件更新幂等）；抵扣积分 `use_integration` 按累计退款比例退回（来源类型 `REFUND_POINTS_RETURN=5`），赠送积分/成长值按累计比例冲销（允许负余额）；任一副作用失败不阻断退款，写 `oms_refund_side_effect_fail_log`（`COUPON_RETURN` / `POINTS_RETURN` / `INTEGRATION_REVERSAL` / `GROWTH_REVERSAL`，`uk_apply_effect`），可经内部接口 `GET /internal/returnApply/side-effect-fail/list` 与 `POST /internal/returnApply/side-effect-fail/{id}/retry` 查询重试。
- **商家/平台接口**：商家面 `GET /mall-merchant/merchant/return-apply/list`、`GET /mall-merchant/merchant/return-apply/{id}`、`POST /mall-merchant/merchant/return-apply/update/status/{id}`、`POST /mall-merchant/merchant/return-apply/{id}/refund`（归属只取商家令牌上下文，非本商家 404，更新条件带 `merchant_id`，退款越权不调通道）；平台面 `POST /mall-admin/returnApply/{id}/arbitrate`（已拒绝 + 已申诉 + 未超时，先提交仲裁状态再转调退款；通过置 2、驳回保持 3 写 `REJECT`）、平台列表/详情返回子单与退款字段、失败账 `/mall-admin/returnApply/side-effect-fail/**`（重试先原子抢占状态 0→3 防并发重复执行）。接口契约见 `docs/api/merchant.yaml`，错误码见 `docs/api/error-codes.md` §F（`RETURN_APPLY_STATUS_CONFLICT` / `RETURN_APPLY_OVER_REFUND` / `RETURN_APPLY_DUPLICATE_REQUEST` / `RETURN_APPLY_ARBITRATION_EXPIRED`）。
- **数据/证据**：`document/sql/upgrade-merchant-mt5.sql`（schema-changes #47：`oms_order_return_apply` 7 列 + 4 索引、新表 `oms_refund_side_effect_fail_log` 11 列）；`OrderRefundBySubOrderIT` 4/4、`RefundSideEffectFailIT` 2/2、`MerchantReturnApplyIT` 3/3、旧退款/门户回归 26/26 + `OmsReturnApplyGuardIT` 8/8、`OrderSplitLifecycleIT` 8/8；三发变异均红后还原；门禁 977 全绿（含本批 common +5）。

## 13. 下单拆单与子单履约（B-MT4，2026-12-16）

- **拆单**：`generateOrder` 在父单插入后按购物车商家快照把订单拆成 1 父单 + N 子单（新表 `oms_sub_order`，`legacy=0`）；`orderItemDao.insertList` 每条明细回填 `sub_order_id`。响应新增 `data.subOrderList`，父单仍为支付单位。功能开关 `mall.merchant.enabled` 默认 `true`；置 `false` 时只建父单不建子单（回退分支）。
- **六项金额**：子单 `total_amount/freight_amount/promotion_amount/coupon_amount/integration_amount/pay_amount` 与父单逐项之和相等，`discount_amount` 恒 0；平台券先按各子单券前商品实付权重分到子单（`OrderSplitService.planSplit:69`），再按明细权重分到明细、尾差按固定升序逐分吸收；父单 `coupon_amount` 取券优惠总额、明细 `coupon_amount` 写单件四舍五入值（规格 §2.3）；运费分摊算法按 §2.4 落地（当前父单运费恒 0）。守恒断言见 `OrderSplitService.assertConservation:249`，任一不相等整笔回滚。
- **子单号**：`父单号 + "-" + 商户 id 的 19 位零填充`（`OrderSplitService.subOrderSn`），字符串升序与商户 id 升序一致；`uk_sub_order_sn` 与 `uk_parent_merchant(parent_order_id, merchant_id)` 唯一约束兜底。
- **父单状态投影**：`ParentOrderStatusProjector.derive`（`mall-common`）与 `OrderSplitService.deriveParentStatus:317`：存在 0⇒0；全部 ∈{4,5}⇒4；全部 ∈{3,4,5} 且至少一个 3⇒3；存在 2/3⇒2；存在 1⇒1；空集合/越界/非法组合拒绝并回滚。每次子单状态变化（支付/取消/发货/确认/自动确认）同事务重算父单，`confirm_status` 仅在父单投影为 3 时置 1。
- **支付/取消联动**：`paySuccess` 成功那一发把全部新子单 0→1 并校验投影=1；支付前整父单取消（会员取消与超时取消）把全部新子单 0→4，随后仍按原整父单逻辑逐 SKU 释放 `lock_stock`、退券退积分；`doCancelOrder:728` 与 `cancelOneTimeOutOrder:659` 共用 `closeUnpaidSubOrders`。⛔ 无单独取消子单入口。
- **履约**：商家面 `POST /mall-merchant/merchant/sub-order/{id}/ship`（商家令牌，`MerchantSubOrderController:54`）只能给自己子单发货，`UPDATE ... WHERE id=? AND merchant_id=? AND status=1` CAS 1→2，非本商家 404、状态冲突 409 `SUB_ORDER_STATUS_CONFLICT`、重复发货不覆盖物流字段；平台管理员可代发货 `POST /mall-admin/order/sub-order/{id}/ship`（`OmsOrderController:46`，不按商家过滤）。会员 `POST /mall-portal/order/confirmReceiveSubOrder?subOrderId=`（`OmsPortalOrderController:126` / `OmsPortalOrderServiceImpl.confirmReceiveSubOrder:985`）仅本人父单、子单 status=2 CAS 2→3；只确认部分子单父单保持 2，全部完成后父单才 3 且 `confirm_status=1`。旧 `POST /order/confirmReceiveOrder` 仅对无新子单的存量订单生效，新订单调用被拒并要求按子单确认。
- **自动确认收货**：按子单扫描（`OmsPortalOrderServiceImpl.autoConfirmReceive:1030`），候选/ CAS 均排除存在处理中售后（申请状态 0/1）的子单；B-MT5 起优先按 `oms_order_return_apply.sub_order_id = s.id` 直接过滤，旧售后无 `sub_order_id` 时按 `order_id+product_id` 回退关联该子单明细；某子单有售后只跳过它，不影响同父单其他子单；子单 `legacy=1` 与无子单订单继续走旧父单自动确认路径。
- **接口**：商家 `GET /mall-merchant/merchant/sub-order/list`（`status`/`keyword`/分页，`merchantId` 只取令牌上下文）、`GET /mall-merchant/merchant/sub-order/{id}`（返回含 `items`；非本商家 404）、`POST /mall-merchant/merchant/sub-order/{id}/ship`；会员 `GET /order/list` 与 `GET /order/detail/{orderId}` 返回父单嵌套 `subOrders`（含 `items` 与 `merchantName`），存量订单 `subOrders` 为空由前端合成伪子单。
- **数据/证据**：`document/sql/upgrade-merchant-mt4.sql`（schema-changes #46：新表 `oms_sub_order` 29 列 + `oms_order_item.sub_order_id`/`idx_sub_order`）；`OrderSplitServiceTest` 9/9、`OrderSplitLifecycleIT` 8/8、`MerchantSubOrderIT` 2/2、旧链路回归 32/32、三发变异均红后还原；门禁 972 全绿（其中 admin 444 含并行会话提交的 11 条，本批新增 9 条）；审查修复补零权重尾差/负实付拦截/分位对齐/支付前实付和校验/legacy 发货守卫。

## 15. 整子单全退运费补记（B-MT9-2a，2026-12-19）

- **列**：`oms_order_return_apply.freight_refund_amount decimal(10,2) NOT NULL DEFAULT 0.00`（schema-changes #52）；创建售后时只算商品金额、该列落 0。
- **退款执行时复核**：`AlipayRefundServiceImpl.refund` 在 `validateNewPathQuota` 与 `bindRefundTrade` 之前调 `SubOrderFreightRefundService.applyFullRefundFreightIfNeeded`（短事务）：锁子单 → 复核「本次 `freight_refund_amount=0`、无其他非拒绝申请带运费 > 0、其他非拒绝申请 `refund_status` 都已等于 1、全部非拒绝申请（含本次）按明细 `return_quantity` 合计等于该子单全部明细 `product_quantity`、`sub_order.freight_amount>0`」→ 条件更新本次 `return_amount += freight_amount`、`freight_refund_amount = freight_amount`（`WHERE id=? AND freight_refund_amount=0`）并重读上下文。被拒绝申请不计入全退判定；拒绝后仲裁通过（`arbitrate_result=APPROVE`、无寄回单号也可退）再执行时重新复核；包邮（运费 0）无变化；金额绑定后冻结，之后其他申请才成功也不回头补。
- **额度校验**：执行前 `validateNewPathQuota` 用 `RefundQuotaGuard.assertWithin` 双金额重载——明细上限只算商品金额（其他申请按 `return_amount − freight_refund_amount` 计），子单上限 = 子单商品实付 + 本笔运费（其他申请按 `return_amount` 计），本次商品金额/含运费金额分别入参；创建阶段仍只按商品金额。
- **积分/成长值比例**：`RefundSideEffectService` 累计/本笔比例基数改为 `return_amount − freight_refund_amount`（`sumBefore` 同步扣运费），运费不参与赠送积分/成长值冲销比例。
- **证据**：`SubOrderFullRefundFreightIT` 6/6（包邮全退、有运费部分退、分次退到全退且只补一次、拒绝后仲裁通过、前一笔失败重试后补、并发两笔至多一笔带运费且冻结）、退款回归 5 类 25/25 + `LegacyBackfilledOrderIT` 3/3；门禁 1042（common 96 + admin 508 + search 48 + portal 364 + gateway 26）；`RefundQuotaGuardTest` 增加双金额重载用例。
