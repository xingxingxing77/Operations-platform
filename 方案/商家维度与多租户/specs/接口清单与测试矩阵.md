# 接口清单与测试矩阵（B-MT0 定稿）

> 归属：B-MT0（设计与规则定稿，2026-12-15）；执行状态只看 [`../../01-统一任务栏.md`](../../01-统一任务栏.md) 的 B-MT0~B-MT9。
> 本文件是**接口命名、鉴权/错误码语义、商家接口清单与测试矩阵**的唯一书面位置；MT1~MT6 开工与 MT6 扫描按本清单逐行对照。
> 契约机器投影（`docs/api/merchant.yaml`）在对应后端批次同步落；本清单先冻结路径、方法、归属过滤落点与负向用例编号。
> 相关规格：[`金额分摊规格.md`](金额分摊规格.md)、[`状态投影规格.md`](状态投影规格.md)、[`迁移与切换规格.md`](迁移与切换规格.md)、[`结算输入说明.md`](结算输入说明.md)。

---

## 1. 面与路径命名

### 1.1 三个面

| 面 | 网关外部前缀 | 网关路由 | 服务内路径 | 落点服务 |
|---|---|---|---|---|
| 商家面 | `/mall-merchant/**` | 新增路由 `mall-merchant`，`StripPrefix=1` | `/merchant/**` | `mall-admin`（新 `MerchantAuthController` 等） |
| 平台面 · 商家管理 | `/mall-admin/merchant/**` | 新增路由 `mall-admin-merchant`（排在 `/mall-admin/**` 之前），`RewritePath=/mall-admin/merchant/(?<rest>.*) → /admin/merchant/${rest}` | `/admin/merchant/**` | `mall-admin`（`PlatformMerchantController`，走现有 `StpUtil`） |
| 平台面 · 其余 | `/mall-admin/**` | 现有路由 `mall-admin`，`StripPrefix=1` | 现有 `/product/**`、`/order/**`、`/returnApply/**` 等 | `mall-admin` |
| 会员面 | `/mall-portal/**` | 现有路由 `mall-portal`，`StripPrefix=1` | 现有 `/cart/**`、`/order/**`、`/returnApply/**`、`/product/**` | `mall-portal` |
| 检索 | `/mall-search/**` | 现有路由 `mall-search`，`StripPrefix=1` | 现有 `/esProduct/**` | `mall-search` |

> 🔴 路径撞车已在本规格定死：`/mall-admin/merchant/**` 经独立路由改写到服务内 `/admin/merchant/**`，与商家面的服务内 `/merchant/**` 分开；⛔ 不得把平台商家管理控制器也映射到 `/merchant/**`（否则 `AdminAuthWebConfig` 与商家拦截器作用域重叠）。

### 1.2 网关路由草案（B-MT1 实施）

```yaml
# 顺序：具体路由必须在 /mall-admin/** 之前
- id: mall-admin-merchant
  uri: lb://mall-admin
  predicates:
    - Path=/mall-admin/merchant/**
  filters:
    - RewritePath=/mall-admin/merchant/(?<rest>.*), /admin/merchant/$\{rest}
- id: mall-merchant
  uri: lb://mall-admin
  predicates:
    - Path=/mall-merchant/**
  filters:
    - StripPrefix=1
```

- 网关 `SaTokenConfig` 白名单放 `POST /mall-merchant/merchant/login`（登录口）与 `POST /mall-merchant/merchant/register`（注册口，注册即登录）；其余 `/mall-merchant/**` 由商家拦截器与网关校验覆盖；服务内白名单同理。
- `AdminAuthWebConfig` 的登录拦截器排除 `/merchant/login`、`/merchant/logout` 与商家面路径（仅对 `/admin/**` 与既有后台路径生效）；商家面由 `MerchantAuthInterceptor` 用 `StpMerchantUtil` 校验（`loginType=merchantLogin`，独立键空间），登录口与注册口由 `MerchantAuthWebConfig` 排除并免写审计。两套令牌共用 `Authorization: Bearer <token>` 头，但用不同 `StpLogic` 校验，互不认账。

### 1.3 鉴权与错误语义（统一口径）

| 情形 | HTTP 状态 | `CommonResult.code` | 建议业务码（interface 实现/登记 `error-codes.md`） |
|---|---|---|---|
| 未登录、令牌缺失/失效、商家被禁用、账号被禁用 | 401 | 401 | `MERCHANT_UNAUTHENTICATED` / `MERCHANT_DISABLED` |
| 已登录但跨面（商家令牌访问平台接口 / 平台令牌访问商家接口） | 403 | 403 | `MERCHANT_REALM_FORBIDDEN` |
| 资源不存在或不属于当前商家（改 id、改 query、请求体伪造、批量混入他人 id） | **404** | 404 | `MERCHANT_RESOURCE_NOT_FOUND`（不区分“不存在/存在但无权”） |
| 商家状态冲突（如发货时子单已不是待发货、非法状态转换） | 409 | 409 | `SUB_ORDER_STATUS_CONFLICT` / `RETURN_APPLY_STATUS_CONFLICT` |
| 换商家被阻、归属变化、超退等业务拒绝 | 400 或 409（按现有 `Asserts` 业务失败口径，MT1 落码时统一） | 500/409 按现有封装统一 | `PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED`、`ORDER_MERCHANT_CHANGED`、`RETURN_APPLY_OVER_REFUND`、`RETURN_APPLY_ARBITRATION_EXPIRED` |
| 平台管理员 | 不受商家隔离限制；资源存在则 200/按业务 | — | — |

> 口径来自 2026-12-15 裁定：**资源不属于当前商家一律 404，未登录 401，平台管理员不受限**。商家面接口的 `merchantId` 只从商家令牌/`MerchantContext` 取，请求体/查询参数/header 里自报的 `merchantId` 一律忽略并纳入负向用例。
> 商家令牌访问平台接口 403；平台令牌访问商家接口 403（MT1 验收第 5 条）。

### 1.4 新增错误码登记草案（MT1/MT2/MT4/MT5 落地时同步 `docs/api/error-codes.md`）

| 码 | 语义 | 落点 |
|---|---|---|
| `MERCHANT_UNAUTHENTICATED` | 商家未登录/令牌失效 | 401 |
| `MERCHANT_DISABLED` | 商家或商家账号被禁用 | 401 |
| `MERCHANT_USERNAME_TAKEN` | 商家注册用户名已被占用 | 409 |
| `MERCHANT_REALM_FORBIDDEN` | 跨面令牌 | 403 |
| `MERCHANT_RESOURCE_NOT_FOUND` | 资源不存在或非当前商家 | 404 |
| `PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED` | 商品有有效购物车/在途订单，禁止换商家 | MT2 |
| `ORDER_MERCHANT_CHANGED` | 结算时商品当前归属与购物车快照不一致 | MT3 |
| `SUB_ORDER_STATUS_CONFLICT` | 子单状态冲突（CAS 0 行） | MT4 |
| `RETURN_APPLY_STATUS_CONFLICT` | 售后单状态冲突/非法来源 | MT5 |
| `RETURN_APPLY_OVER_REFUND` | 单项或子单累计退款超限 | MT5 |
| `RETURN_APPLY_DUPLICATE_REQUEST` | 同一 `refund_request_no` 并发重复 | MT5 |
| `RETURN_APPLY_ARBITRATION_EXPIRED` | 超过仲裁时限 48h（可配置） | MT5 |

---

## 2. 商家接口清单（每个商家面接口一行）

> 归属过滤落点列写「服务端取上下文 + SQL WHERE 条件」；**没有空行**，MT6 的扫描按此表逐行核对，清单外新增商家面接口必须先补本表。

### 2.1 账号与菜单（B-MT1 / 前端 FE0）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M1-01 | `POST /mall-merchant/merchant/login` | `POST /merchant/login` | 无（公开登录口）；`merchant_id` 从 `ums_merchant_user` 查得，忽略 body 自报 | N01：body 伪造 `merchantId=B` 不生效，只返回账号所属商家；禁用商家登录 401 | FE0 |
| M1-02 | `POST /mall-merchant/merchant/logout` | `POST /merchant/logout` | 只登出 `StpMerchantUtil` 当前令牌；不触碰平台会话 | N02：无令牌 401；A 登出不影响 B | FE0 |
| M1-03 | `GET /mall-merchant/merchant/profile` | `GET /merchant/profile` | `MerchantContext.require()` 取 `merchantId`，SQL `WHERE id = #{merchantId}` | N03：query/body 带 `merchantId=B` 忽略；禁用后旧令牌 401 | FE0 |
| M1-04 | `GET /mall-merchant/merchant/menus` | `GET /merchant/menus` | `MerchantContext.require()` + `ums_menu.realm='merchant'`；不返回平台菜单 | N04：商家登录看不到 `platform` 菜单；改参数无效果 | FE0 |
| M1-05 | `POST /mall-merchant/merchant/register` | `POST /merchant/register` | 无（公开注册口）；创建 `status=1` 商家与 `role=OWNER` 账号并直接签发商家令牌（注册即登录） | N05：重复用户名 409；缺字段/非法用户名 400；注册成功后 token 可访问 profile | FE0 |

### 2.2 商品与库存（B-MT2 / 前端 FE1）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M2-01 | `GET /mall-merchant/merchant/product/list` | `GET /merchant/product/list` | Service 注入 `MerchantContext.require()`；DAO `pms_product.merchant_id = ?` | N05：A 列表不含 B 商品；body/query `merchantId=B` 忽略 | FE1 |
| M2-02 | `GET /mall-merchant/merchant/product/updateInfo/{id}` | `GET /merchant/product/updateInfo/{id}` | 查询 `id + merchant_id` 双条件；0 行 ⇒ 404 | N06：A 用 B 的 productId 查 ⇒ 404 且不返回数据 | FE1 |
| M2-03 | `POST /mall-merchant/merchant/product/create` | `POST /merchant/product/create` | `merchantId` **只从上下文取**覆盖请求体；`merchant_id` 强制写入 | N07：body 传 `merchantId=B` 被忽略，落库仍为 A | FE1 |
| M2-04 | `POST /mall-merchant/merchant/product/update/{id}` | `POST /merchant/product/update/{id}` | `UPDATE ... WHERE id=? AND merchant_id=?`；0 行 ⇒ 404；`merchant_id` 不可由请求改 | N08：A 改 B 商品 ⇒ 404 且 B 行不变；A 试图改 `merchant_id` 被拒 | FE1 |
| M2-05 | `POST /mall-merchant/merchant/product/update/publishStatus` | `POST /merchant/product/update/publishStatus` | 先按 `ids` 逐条校验归属；混入非本人 id ⇒ 整批 404 不部分生效 | N09：`ids=[A商品, B商品]` 整批拒绝且两行都不变 | FE1 |
| M2-06 | `POST /mall-merchant/merchant/product/update/deleteStatus` | `POST /merchant/product/update/deleteStatus` | 同上；`UPDATE ... WHERE id IN (?) AND merchant_id=?` | N10：A 删 B 商品 ⇒ 404 且 B 行不变 | FE1 |
| M2-07 | `GET /mall-merchant/merchant/product/simpleList` | `GET /merchant/product/simpleList` | `merchant_id = ?` + keyword | N11：结果不含 B 商品 | FE1 |
| M2-08 | `GET /mall-merchant/merchant/sku/{pid}` | `GET /merchant/sku/{pid}` | 先 `product(id+merchant_id)` 存在才查 SKU | N12：A 用 B 的 pid 查 SKU ⇒ 404 | FE1 |
| M2-09 | `POST /mall-merchant/merchant/sku/update/{pid}` | `POST /merchant/sku/update/{pid}` | 先核 `pid` 归属；SKU 更新条件 `product_id + sku_id` | N13：A 改 B 的 SKU ⇒ 404 且 SKU 不变 | FE1 |
| M2-10 | `DELETE /mall-merchant/merchant/sku/delete/{pid}/{skuId}` | `DELETE /merchant/sku/delete/{pid}/{skuId}` | 先核 `pid` 归属，再走现有 SKU 删除守卫 | N14：A 删 B 的 SKU ⇒ 404 且 SKU 仍在 | FE1 |
| M2-11 | `POST /mall-merchant/merchant/minio/upload` | `POST /merchant/minio/upload` | 商家登录态；文件名/对象 key 前缀固定 `merchant/{merchantId}/`，不接受自报前缀 | N15：无令牌 401；body 传他人 `merchantId` 不能改路径前缀 | FE1 |

### 2.3 子单与发货（B-MT4 / 前端 FE3）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M4-01 | `GET /mall-merchant/merchant/sub-order/list` | `GET /merchant/sub-order/list` | `oms_sub_order.merchant_id = 上下文` + 状态/单号筛选 | N16：A 列表不含 B 子单；query `merchantId=B` 忽略 | FE3 |
| M4-02 | `GET /mall-merchant/merchant/sub-order/{id}` | `GET /merchant/sub-order/{id}` | 查询 `id + merchant_id`；0 行 ⇒ 404 | N17：A 查 B 子单 ⇒ 404 | FE3 |
| M4-03 | `POST /mall-merchant/merchant/sub-order/{id}/ship` | `POST /merchant/sub-order/{id}/ship` | 先按 `id + merchant_id` 取子单；`UPDATE ... WHERE id=? AND merchant_id=? AND status=1` CAS；0 行 ⇒ 409/404 | N18：A 给 B 子单发货 ⇒ 404 且 B 状态不变；重复发货/状态不符拒绝 | FE3 |

### 2.4 售后与退款（B-MT5 / 前端 FE4）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M5-01 | `GET /mall-merchant/merchant/return-apply/list` | `GET /merchant/return-apply/list` | `oms_order_return_apply.merchant_id = 上下文`（快照列）+ 状态/时间筛选 | N19：A 列表不含 B 售后；query `merchantId=B` 忽略 | FE4 |
| M5-02 | `GET /mall-merchant/merchant/return-apply/{id}` | `GET /merchant/return-apply/{id}` | `id + merchant_id`；0 行 ⇒ 404 | N20：A 查 B 售后 ⇒ 404 | FE4 |
| M5-03 | `POST /mall-merchant/merchant/return-apply/update/status/{id}` | `POST /merchant/return-apply/update/status/{id}` | 查 `id + merchant_id`；状态来源必须合法（沿用现有 0→1/2/3 合法来源表）；`UPDATE ... WHERE id=? AND merchant_id=? AND status IN (...)` | N21：A 操作 B 售后 ⇒ 404 且 B 状态不变；重复/跨状态拒绝 | FE4 |
| M5-04 | `POST /mall-merchant/merchant/return-apply/{id}/refund` | `POST /merchant/return-apply/{id}/refund` | `id + merchant_id` + 子单归属校验后，转调 portal 内部退款口（带内部凭据）；退款按 `金额分摊规格.md` §5 执行 | N22：A 退 B 的售后 ⇒ 404 且不调通道；同一请求重复执行只出一次钱 | FE4 |

### 2.4.1 结算与提现（B-MT9-3 / 前端 FE6）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M9-01 | `GET /mall-merchant/merchant/settlement/balance` | `GET /merchant/settlement/balance` | `MerchantContext.require()` 取 `merchantId` 查余额与费率；无余额行按 0 展示不建行 | N47：query/body 带 `merchantId=B` 忽略，只返回 A；A/B 余额独立 | FE6 |
| M9-02 | `GET /mall-merchant/merchant/settlement/ledger` | `GET /merchant/settlement/ledger` | `WHERE merchant_id = 上下文` + 类型/时间筛选 | N48：A 流水不含 B 的账本行；query `merchantId=B` 忽略 | FE6 |
| M9-03 | `GET /mall-merchant/merchant/settlement/settlements` | `GET /merchant/settlement/settlements` | `WHERE merchant_id = 上下文` + `subOrderId`/时间筛选 | N49：A 查 B 的 `subOrderId` 返回空；A 列表不含 B 结算行 | FE6 |
| M9-04 | `POST /mall-merchant/merchant/settlement/withdrawal/apply` | `POST /merchant/settlement/withdrawal/apply` | 锁余额行 `merchant_id = 上下文`；金额/最低额/可用余额校验与 `requestNo` 幂等；只冻自己余额 | N50：body 伪造 `merchantId=B` 仍只扣 A；超可用/低于最低额/欠款/非法金额 400；同 `requestNo` 同额幂等、异额 409 | FE6 |
| M9-05 | `GET /mall-merchant/merchant/settlement/withdrawal/list` | `GET /merchant/settlement/withdrawal/list` | `WHERE merchant_id = 上下文` + 状态/时间筛选 | N51：A 列表不含 B 提现；query `merchantId=B` 忽略 | FE6 |
| M9-06 | `GET /mall-merchant/merchant/settlement/withdrawal/{id}` | `GET /merchant/settlement/withdrawal/{id}` | `id + merchant_id` 匹配；不匹配/不存在 404 | N52：A 查 B 提现 404 | FE6 |
| M9-07 | `POST /mall-merchant/merchant/settlement/withdrawal/{id}/cancel` | `POST /merchant/settlement/withdrawal/{id}/cancel` | 查 `id + merchant_id`；CAS `status=0→4`，仅本人待审核可取消 | N53：A 取消 B 提现 404 且 B 状态/余额不变；重复取消/已审核不可取消 409 | FE6 |

### 2.4.2 月结单与发票（B-MT9-4 / 前端 FE6）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 跨商家/负向用例 | 前端批次 |
|---|---|---|---|---|---|
| M9-08 | `GET /mall-merchant/merchant/settlement/statement/list` | `GET /merchant/settlement/statement/list` | `WHERE merchant_id = 上下文` + 月份筛选；`merchantId` 参数不参与 | N54：A 列表不含 B 月结单；非法月份 400 | FE6 |
| M9-09 | `GET /mall-merchant/merchant/settlement/statement/{id}` | `GET /merchant/settlement/statement/{id}` | `id + merchant_id` 匹配；不匹配/不存在 404 | N55：A 查 B 月结单 404 | FE6 |
| M9-10 | `POST /mall-merchant/merchant/settlement/invoice/apply` | `POST /merchant/settlement/invoice/apply` | 锁月结单行 `id + merchant_id`；金额取月结单净服务费 | N56：A 用 B 的 `statementId` 404；净服务费 ≤0 400；同月已有待开票/已开票 409；被拒后可重申 | FE6 |
| M9-11 | `GET /mall-merchant/merchant/settlement/invoice/list` | `GET /merchant/settlement/invoice/list` | `WHERE merchant_id = 上下文` + 月份/状态筛选 | N57：A 列表不含 B 发票；非法状态 400 | FE6 |
| M9-12 | `GET /mall-merchant/merchant/settlement/invoice/{id}` | `GET /merchant/settlement/invoice/{id}` | `id + merchant_id` 匹配；不匹配/不存在 404 | N58：A 查 B 发票 404 | FE6 |

### 2.5 会员面（现有 `/mall-portal/**` 扩展，归属=当前会员）

| 编号 | 方法 · 外部路径 | 服务内路径 | 归属过滤位置 | 负向用例 | 前端批次 |
|---|---|---|---|---|---|
| P3-01 | `GET /mall-portal/cart/grouped` | `GET /cart/grouped` | 按当前会员 `member_id` 查购物车；按 `merchant_id` 分组返回 `groups[{merchantId,merchantName,items,subtotal}]`；旧 `/cart/list` 保留 | N23：只返回当前会员购物车；伪造 `merchantId` 查询参数不改变分组归属 | FE2 |
| P3-02 | `POST /mall-portal/order/generateConfirmOrder` | `POST /order/generateConfirmOrder`（现有） | 按当前会员 `cartIds`；按商家分组返回；不信任客户端归属 | N24：传他人 cartId 不可用（按会员取购物车）；分组金额和=总小计 | FE2 |
| P3-03 | `POST /mall-portal/order/calcAmount` | `POST /order/calcAmount`（现有） | 同 P3-02；走同一 `calcAmountOf` | N25：试算与下单金额逐分相等（同购物车/优惠） | FE2 |
| P3-04 | `POST /mall-portal/order/generateOrder` | `POST /order/generateOrder`（现有） | 会员当前购物车；结算时重新读取 `pms_product.merchant_id` 与购物车快照比对，不一致 ⇒ 拒绝 `ORDER_MERCHANT_CHANGED` | N26：加购后改归属（模拟）⇒ 拒绝且 0 新单/0 子单；幂等请求不重复建单 | FE2 |
| P4-05 | `GET /mall-portal/order/list` | `GET /order/list`（现有） | 会员 `member_id`；返回父单 + 嵌套 `subOrders` | N27：只返回当前会员订单；子单归属含于父单 | FE3 |
| P4-06 | `GET /mall-portal/order/detail/{orderId}` | `GET /order/detail/{orderId}`（现有） | `checkOrderOwner(orderId)`；返回 `subOrders` 与明细 `subOrderId` | N28：查他人订单拒绝（沿用现有归属校验）；legacy 订单返回兼容结构 | FE3 |
| P4-07 | `POST /mall-portal/order/confirmReceiveSubOrder` | `POST /order/confirmReceiveSubOrder`（新） | 当前会员拥有该父单；`sub_order_id` 属于该父单；子单 `status=2` CAS | N29：确认他人子单拒绝；只确认 A ⇒ 父单不完成；非已发货子单拒绝 | FE3 |
| P4-08 | `POST /mall-portal/order/confirmReceiveOrder` | `POST /order/confirmReceiveOrder`（现有） | **仅 legacy=1 订单**走父单确认；新订单返回提示按子单确认 | N30：新订单调父单确认被拒且状态不变；legacy 订单仍可用 | FE3 |
| P4-09 | `POST /mall-portal/order/cancelOrder` / `cancelUserOrder` | `POST /order/cancelOrder` 等（现有） | 当前会员且父单 `status=0` CAS；同一事务全部子单 0→4 | N31：仅支付前可取消；取消后子单全 4、库存只释放一次；重复取消不二次释放 | FE3 |
| P5-01 | `POST /mall-portal/returnApply/create` | `POST /returnApply/create`（现有） | 当前会员拥有订单；服务端由 `orderItemId` 推导 `sub_order_id/merchant_id`；校验 `returnQuantity` 与累计退款额度 | N32：退他人订单/明细拒绝；超退第二笔拒绝；body 伪造 `merchantId` 忽略；同一 `refundRequestNo` 幂等 | FE4 |
| P5-02 | `GET /mall-portal/returnApply/list` | `GET /returnApply/list`（现有） | 当前会员；返回带 `subOrderId/orderItemId/returnQuantity` | N33：列表不含他人售后 | FE4 |
| P5-03 | `GET /mall-portal/returnApply/detail/{id}` | `GET /returnApply/detail/{id}`（现有） | 当前会员 + 售后单归属 | N34：查他人售后拒绝 | FE4 |
| P5-04 | `POST /mall-portal/returnApply/{id}/express` | `POST /returnApply/{id}/express`（现有） | 当前会员 + 售后单归属；状态合法 | N35：填他人售后单号拒绝 | FE4 |
| P5-05 | `POST /mall-portal/returnApply/{id}/appeal` | `POST /returnApply/{id}/appeal`（新） | 当前会员 + 售后单被商家拒绝 + 48h（可配置）内 | N36：非本人拒绝；超时拒绝 `RETURN_APPLY_ARBITRATION_EXPIRED`；商家未拒绝不可申诉 | FE4 |
| P5-06 | `GET /mall-portal/product/detail/{id}` / `GET /mall-portal/product/search` | 现有（含 `merchantId/merchantName`） | 读取商品当前归属；不暴露商家后台字段 | N37：返回店名；未上架/删除商品行为不回退 | FE2 |
| P5-07 | `GET /mall-search/esProduct/search`（经网关 `/mall-search/**`） | 现有（索引加 `merchantId/merchantName`） | 检索结果展示店名；按商家筛选（如实现） | N38：`merchantName` 与商品归属一致；无归属脏数据不导致 500 | FE2 |

### 2.6 平台面新增/扩展接口（`/mall-admin/**`，平台管理员不受商家隔离限制）

| 编号 | 方法 · 外部路径 | 服务内路径 | 鉴权 | 负向用例 | 前端批次 |
|---|---|---|---|---|---|
| A1-01 | `GET /mall-admin/merchant/list` | `GET /admin/merchant/list` | 平台 `StpUtil` | N39：商家令牌访问 403；未登录 401 | FE1 |
| A1-02 | `POST /mall-admin/merchant/{id}/approve` | `POST /admin/merchant/{id}/approve` | 平台 `StpUtil` | N40：商家令牌 403；重复审核幂等/状态冲突拒绝 | FE1 |
| A1-03 | `POST /mall-admin/merchant/{id}/disable` | `POST /admin/merchant/{id}/disable` | 平台 `StpUtil` | N41：禁用后该商家旧令牌 401；其他商家不受影响 | FE1 |
| A2-01 | 现有 `/mall-admin/product/**`、`/mall-admin/sku/**` | 现有 | 平台 `StpUtil` | N42：平台看全部/改全部不受限；现有回归不变 | FE1 |
| A4-01 | 现有 `/mall-admin/order/list`、`/mall-admin/order/{id}` | 现有（扩展返回 `subOrders`） | 平台 `StpUtil` | N43：看全部；legacy 订单兼容 | FE3 |
| A5-01 | 现有 `/mall-admin/returnApply/list`、`/{id}`、`/update/status/{id}`、`/{id}/refund` | 现有（扩展子单字段与全量退款规则） | 平台 `StpUtil` | N44：平台可看全部/处理/仲裁；越权不存在概念，非法状态转换仍拒绝 | FE4 |
| A5-02 | `POST /mall-admin/returnApply/{id}/arbitrate` | `POST /returnApply/{id}/arbitrate`（新） | 平台 `StpUtil`；仲裁仅对已拒绝且会员已申诉/未超时的售后单 | N45：未申诉/时限外拒绝；仲裁结果落可查记录并触发后续 refund 流程 | FE4 |
| A6-01 | 商家操作审计日志（读接口） | `GET /admin/merchant/audit`（可选，或复用现有审计查询） | 平台 `StpUtil` | N46：审计含操作人、商家、动作、对象 id；商家令牌 403 | FE5 |

> 说明：`02-前端设计方案.md` 里的接口建议路径（如 `/merchant/info`、`/merchant/return-apply/{id}/approve`）以本清单为**命名准绳**：`/merchant/profile`、`/merchant/menus`、`/merchant/return-apply/update/status/{id}`、`/merchant/return-apply/{id}/refund`；前端按本清单落契约与类型，差异在 B-MT7 联调时统一。

---

## 3. 测试矩阵（与清单逐行对应）

### 3.1 单测（不连容器）

| 领域 | 用例编号 | 断言 | 批次 |
|---|---|---|---|
| 金额分摊 | T01 | §6 三店混购六项逐分守恒（商品额/运费/促销/券/积分/实付） | MT0 规格、MT4 |
| 金额分摊 | T02 | 尾差正负吸收：子单按 `sub_order_sn` 升序、明细按 `order_item.id` 升序逐分，和等于总额 | MT4 |
| 金额分摊 | T03 | 券前商品实付合计 0 且券额 >0 ⇒ 拒绝 | MT4 |
| 金额分摊 | T04 | 运费按商品实付权重分摊、全 0 兜底、尾差顺序固定 | MT4 |
| 状态投影 | T05 | `deriveParentStatus` 对 §3.3 的 55 行合法组合逐行一致；空集合/非法组合拒绝 | MT0 规格、MT4 |
| 状态投影 | T06 | 每步子单状态变化后父单重算；非法落库组合回滚 | MT4 |
| 退款金额 | T07 | 单项累计额度（已成功+处理中+本笔 ≤ 明细行实付）、子单累计额度 | MT5 |
| 退款金额 | T08 | 两件商品分别部分退、同一子单两次不同售后、累计超退第二笔拒绝 | MT5 |
| 退款金额 | T09 | 同售后单/同 `refund_request_no` 重复执行只发生一次退款/一次副作用 | MT5 |
| 优惠冲销 | T10 | 部分退款不返券；整单全退只返一次；券条件更新幂等 | MT5 |
| 优惠冲销 | T11 | 抵扣积分退回封顶 `use_integration`；赠送积分/成长值累计比例冲销封顶原值、允许负余额 | MT5 |
| 副作用失败 | T12 | 模拟券/积分处理失败 ⇒ 退款仍成功 + 失败记录可查 + 重试成功 | MT5 |
| 隔离 | T13 | `MerchantScopeScanTest` 按接口清单核对作用域校验 + 阳性对照（故意漏拦截的接口必须报出） | MT1~MT6 |

### 3.2 集成测试（连库 / HTTP 契约）

| 领域 | 用例编号 | 断言 | 批次 |
|---|---|---|---|
| 账号/鉴权 | I01（N01~N04） | 商家登录、profile/menus 只返回自己；禁用后旧令牌 401；body/query 伪造 `merchantId` 忽略；商家令牌访问平台 403、平台令牌访问商家 403 | MT1 |
| 商品/库存 | I02（N05~N15） | 商家 CRUD 隔离；平台管理员全量可见；换商家被有效购物车/在途订单拒绝；库存 `lockStock/releaseSkuStockLock` 回归全绿 | MT2 |
| 分组/重校验 | I03（N23~N26） | 三店混购购物车 3 组、组小计和=总小计；加购后改归属 ⇒ 下单拒绝 `ORDER_MERCHANT_CHANGED` 且 0 新单/0 子单 | MT3 |
| 拆单/回滚 | I04（N27~N31） | 1 父 + 3 子六项守恒；子单插入失败整笔回滚（含库存锁定）；重复幂等键返回同一父单不新增子单；整父单取消库存逐 SKU 只释放一次 | MT4 |
| 履约/投影 | I05（N16~N18, N29~N30） | A 发货 B 不变；部分确认父单不完成；全部确认父单 3；售后阻断自动确认只跳过带售后子单；legacy 旧确认路径兼容 | MT4 |
| 支付/退款 | I06（N19~N22, N32~N36） | 支付一次全部子单 0→1、库存只扣一次；重复回调不二次扣库存；退 A 商品 X 不影响 B/C 与 A 商品 Y；单项/子单超退拒绝；同请求重复只出一次钱；券/积分/成长值逐项对账；副作用失败记录可重试；存量订单退款走旧路径 | MT5 |
| 隔离加固 | I07（N39~N43 等） | 清单全部商家接口 100% 有作用域校验/至少一条负向用例；批量混入 A/B、导出、搜索、上传、异步任务、子单关联售后不泄漏；扫描器阳性对照通过 | MT6 |
| 商品展示/检索 | I08（N37~N38） | `mall-portal` 商品详情/搜索与 `mall-search` 结果带 `merchantId/merchantName` 且与商品归属一致；无归属脏数据不 500；未上架/删除商品行为不回退 | MT2/MT3 |
| 平台管理与仲裁 | I09（N44~N46） | 平台看全部/审核/禁用/仲裁/查审计；商家令牌访问平台接口 403；仲裁仅对已拒绝且申诉未超时的售后单生效；审计含操作人/商家/动作/对象 id | MT1/MT5/MT6 |
| 前端契约/端到端 | E01 | 三店混购 → 支付 → 三家分别发货/确认 → 只退一个子单的一件商品；两仓真接口契约测试 | MT7/MT8 |

### 3.3 回归与基线

| 层 | 口径 | 批次 |
|---|---|---|
| 默认门禁 | `mvn -o test` 不下降（涨了写原因） | 每批 |
| `mall-ai` pytest | `mall-ai/.venv/Scripts/python.exe -m pytest -q` 不下降 | 变更 Python 时/每批照引 |
| 三模块 IT 合跑 | 每 3~4 批或里程碑取真数；B-MT4/B-MT5/B-MT8 节点必须跑 | B-MT4/MT5/MT8 |
| 迁移三栏 | 结构/数据/逐父单金额守恒（迁移规格 §4）；备份副本恢复演练 | B-MT8 |
| 变异证明 | 新写的负向守卫（零写/禁动作/权限/失败关闭）各做一次变异；其余按仓规配速 | 对应批次 |

### 3.4 清单 ↔ 测试矩阵对应检查

- 本文件 §2 每个接口行的「负向用例」编号都必须能在 §3 中找到同号或明确映射（N01~N46）；MT6 的 `MerchantScopeScanTest` 以 §2 清单为输入，逐行检查归属过滤注解/条件与负向用例存在性；
- **逐号映射（N → 测试用例）**：N01、N02、N03、N04 → I01；N05、N06、N07、N08、N09、N10、N11、N12、N13、N14、N15 → I02；N16、N17、N18 → I05；N19、N20、N21、N22 → I06；N23、N24、N25、N26 → I03；N27、N28、N29、N30、N31 → I04；N32、N33、N34、N35、N36 → I06；N37、N38 → I08；N39、N40、N41、N42 → I07（平台管理/鉴权另在 I09 复核）；N43 → I07；N44、N45、N46 → I09；
- 清单新增接口而未补本表/未配负向用例 ⇒ 该批验收不通过；
- 本文本批只做文档定稿，不写测试代码；MT0 验收检查清单与矩阵逐行对应关系（见 `../../02-已完成项证据归档.md` B-MT0 段）。
