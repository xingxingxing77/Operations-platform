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
| `POST /order/generateOrder` | 会员登录 | 购物车按 `currentMember.getId()` 取（`:107`） | **整体在一个事务里**（`:98`），跨 `lockStock`/`insert`/`insertList`/券/积分/删购物车 6 处写；实测失败时全部回滚 |
| `GET /order/list` | 会员登录 | `criteria.andMemberIdEqualTo(member.getId())`（`:404-405`） | — |
| `GET /order/detail/{orderId}` | 会员登录 | ✅ 本轮补：入口先 `checkOrderOwner`（`:441`） | 改前 A 可读 B 的订单；改后不存在/非本人都是 `code:500` |
| `POST /order/cancelUserOrder` | 会员登录 | ✅ 本轮补：Service `cancelOrder(Long)` 内先校验归属再带 memberId 取消（`:325-330`） | 改前 A 能把 B 的待付单置 4 |
| `POST /order/cancelOrder` | 会员登录 | ✅ 本轮补：投递延时消息**之前**校验归属（`Controller:52`） | 这是「投他人单让别人订单被取消」的入口 |
| `POST /order/confirmReceiveOrder` | 会员登录 | 已有（`:380-388`） | — |
| `POST /order/deleteOrder` | 会员登录 | 已有（`:453-458`） | 只软删已完成/已关闭 |
| `POST /order/paySuccess` | 🔴 **不再对会员开放** | 见 §1.1 | — |
| `POST /order/cancelTimeOutOrder` | 🔴 **不再对会员开放** | 见 §1.1 | — |

### 1.1 两条 dev 专用端点（D30）

`/order/paySuccess`（模拟支付，本人待付单免付即置已支付并真实扣库存）与 `/order/cancelTimeOutOrder`（**扫全站**超时单并一次性关闭）整体移入 `OmsPortalOrderDevOpsController.java`，由 `@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")`（`:24`）决定**映射是否存在**：

| 键 | 基线 `application.yml` | `application-dev.yml` | 实测行为 |
|---|---|---|---|
| `mall.order.dev-endpoints.enabled` | `false`（`:156-157`） | `true`（`:17-18`） | 开：本人调 `paySuccess` → `code:200 支付成功`、非本人 → `code:500`；关：**HTTP 404**（其余会员接口不受影响） |

- 真支付宝回调**不走这两条**：`AlipayServiceImpl.java:101,152` → `paySuccessByOrderSn` → Service `paySuccess`，门控不影响生产支付。
- 前端 `mall-app-web/src/pages/money/pay.vue:41,100-104` 在 `VITE_USE_ALIPAY!=='true'` 时依赖 `/order/paySuccess` → **联调必须用 dev 配置起 portal**。
- 🔴 门控的代价：prod 里超时取消**没有任何入口**（定时器 `OrderTimeOutCancelTask.java:13` 的 `@Component` 是注释掉的），登记在 `../decisions.md` 的「已知未做」表。

### 1.2 取消订单的两层归属与 MQ 语义

`OmsPortalOrderService.java:49,56` 有两个签名，语义**不同**：

- `cancelOrder(Long orderId)` —— HTTP 语义：先 `checkOrderOwner`，再带当前会员 id 走过滤（`ServiceImpl:325-330`）。
- `cancelOrder(Long orderId, Long memberId)` —— `memberId != null` 时把它并进查询条件（`:335-340`，判空在 `:338`）；`memberId == null` 表示**系统发起**，不限归属。`CancelOrderReceiver.java:22` 传的就是 `null`，因为 MQ 消费线程没有请求上下文，`getCurrentMember()` 会 NPE。

⚠️ **第二层（memberId 过滤）没有对外入口，只有代码证据** —— 它是给「绕过 HTTP 直调 Service」兜底的，等 Q5-B6 用单测固化。

## 2. 购物车（`/cart`）

| 接口 | 归属校验 | 备注 |
|---|---|---|
| `POST /cart/add` | 服务端覆写 `memberId`（`OmsCartItemServiceImpl.java:41`） | 所以不存在「往别人车里塞商品」 |
| `POST /cart/update/attr` | ✅ 本轮补：条件更新带 `memberId` + `delete_status=0`，0 行则不新增并返回 0（`:118-134`） | 改前按主键软删且**硬编码 `return 1`** → 越权失败也报成功 |
| `POST /cart/delete`、`/cart/clear`、`/cart/update/quantity` | 已有 memberId 条件（`:104-110`、`:94-101`、`:131-137`） | — |
| `GET /cart/list/promotion` | 按当前会员取 | 满减分摊的计算口径见 §4 |

## 3. 浏览记录（`/member/readHistory`，载体是 Mongo）

- 集合 `mall-port.memberReadHistory`，`_id` 是 **ObjectId**、`memberId` 是 **NumberLong**（`domain/MemberReadHistory.java:12-17` 是 `@Document` + `@Id String id`）。
- `POST /delete` ✅ 本轮重写（`MemberReadHistoryServiceImpl.java:48-68`）：按 `_id(ObjectId) + memberId` 双条件删，返回**数据库给出的真实条数**。
  - 改前的实现用只带 String id 的壳实体 `deleteAll` → **实测一条都删不掉**（连本人的也不行），却 `return ids.size()` 谎报条数。
  - ⚠️ 通用坑：`mongoTemplate.remove(query, EntityClass)` 会按 `@Id` 的 **String** 类型转换 `_id` 条件值 → 传 ObjectId 反而匹配不上。这里用的是 **集合名重载** `remove(query, getCollectionName(...))` 绕开实体映射。派生方法 `deleteAllByMemberIdAndIdIn(Long, List<String>)` 会踩同一个坑，别改回去。
- 非法 id（非 24 位 hex）→ `code:500 操作失败`，不抛异常。

## 4. 促销分摊口径（T-08）

- 满减（`promotionType==4`）分摊：`OmsPromotionServiceImpl.java:86` 要求 `totalAmount != 0`，`:96` 用 **显式 `divide(totalAmount, 6, HALF_EVEN)`**。
  - **为什么必须显式 scale**：不带 scale 的 `divide(divisor, RoundingMode)` 重载，商的 scale 取**被除数**的 scale（价格只有 2 位）→ 比例被截到 2 位。实测三件 649/699/649 满 1000 减 120：改前合计 **118.80**（少给 1.20 元），改后 **119.99988**。
  - 除零分支**当前种子数据不可达**（`select ... where price=0` 全仓 0 条 sku；`pms_product_full_reduction` 的 19 条 `full_price=0.00` 只让「选档」恒匹配，不影响除数）→ 这一条只有代码路径证据。
- 优惠券分摊同族第二处：`OmsPortalOrderServiceImpl.java:696-703`（`calcPerCouponAmount`），总价为 0 时该行分摊取 0 而不是除零。
- 积分分摊 `:159` **不是**缺陷点：`:154` 的 `integrationAmount==0 → Asserts.fail` 在除法之前，`totalAmount=0` 时根本进不到循环（交接蓝图把它列为第二处是错的，见 `plan/` 交接文件 §3-T-08 的更正）。
