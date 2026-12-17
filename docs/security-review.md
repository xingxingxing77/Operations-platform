# 安全与资损面台账

> 这份是**逐条带证据的现状台账**，不是理想态清单。每条只允许三种判定：
> **已防（本轮实测）** / **已防（本轮未复验，指向既有证据）** / **未防**。
> 判据一律指到 `文件:行号` 或可复跑的命令，写不出证据的标 `⚠️ 未验`。

---

## 1. 前端明文凭据驻留本地存储 —— 已防（本轮实测，2026-09-20 15:0x~15:2x）

**面**：H5 C 端曾把账号与**明文密码**写进 `localStorage`，并在登录页回读自动填充。任何能读该存储的途径（同源 XSS、浏览器扩展、共用/丢失的设备）拿到的都是**可复用的口令**，而不是一个会过期的 token。

**改前实测**（`http://localhost:5174/#/pages/public/login`，浏览器内执行 `uni.getStorageInfoSync()`）：

```
keys = ["__DC_STAT_UUID","member","password","username"]
username = "test"   password 为明文、长度 6、前缀 "12"
```

即残留是**真实存在的**（旧构建写入），不是假设。

**改的三处**（仓 `E:\java-agent\mall-app-web`，独立 git 仓）：

| 位置 | 改动 |
|------|------|
| `src/stores/member.ts:29-32` | 只写 `token`；删除 `setStorageSync('username'\|'password')`，改为 `removeStorageSync` 两个历史 key（让已中招设备下次**登录**即清掉，不必等登出） |
| `src/stores/member.ts:43-46` | `memberLogout()` 在 `token` 之外补清 `username` / `password` |
| `src/pages/public/login.vue:44-46` | 两个 ref 初值由 `uni.getStorageSync(...)` 改为空串 → 不再回读 |

全仓复核：`grep -rnE "(setStorageSync|getStorageSync)\(\s*['\"](username|password)['\"]" src/` → **0 命中**（仅剩 `removeStorageSync` 四处）。

**验收证据**：

1. `npm run build:h5` → `DONE Build complete.`，exit 0（**不用 `npm run tsc`**，该仓 vue-tsc 与 typescript 版本不匹配跑不了）。
2. 输入框不再自动填充：storage 里有 `username`/`password` 时，页面两个 `<input>` 的 `value` 仍为空串（穿透 shadow DOM 枚举：`{inputCount:2, inputs:[{type:"text",value:""},{type:"password",value:""}]}`）。
3. 真实登录链路（`test/123456` 经网关 `:8201` → portal `:8085`）成功：路由跳回 `#/`，`token` = `Bearer eyJ...`（198 字符），**`username`/`password` 两个 key 已消失** → `keys = ["__DC_STAT_UUID","member","token"]`。
4. 真实登出（「我的-设置」→ 退出登录 → 确认弹窗）后：`keys = ["__DC_STAT_UUID","member"]`，`token`/`username`/`password` 全部不存在。

**残余风险（未防）**：`token` 本身仍存 `localStorage`，同源 XSS 依然能窃取会话。本期口径是「只存会过期的凭证，不存可复用口令」——把 token 迁到 HttpOnly Cookie 需要后端配合（Sa-Token 目前按 `Authorization` 头读），**未做**，见 `docs/backend/auth-satoken.md`（⬜ 待补，队列 Q7）。

**顺带**：`src/utils/http.ts:106` 在鉴权失败时也会调 `memberLogout()` → 自动登出路径同样享受本次清理，无需另改。

---

## 2. 其余面（指向既有证据，**本轮未复验**，队列 Q8 负责逐条复做判定）

| 面 | 判定 | 证据位置 |
|----|------|----------|
| 幂等命中返回他人订单（换号串单） | 已防：命中必须比对 `record.memberId == 当前 memberId` | `docs/decisions.md` D4 |
| 退货金额/商品由客户端决定 | 已防：金额与商品服务端封顶 + `getItem` 判空 | `docs/decisions.md`（阶段三加固 6 项）、`docs/api/payment-refund.md`（⬜ 待补） |
| 退款触发权在会员侧 | 🟡 **代码已改（未起服务实测）**：C 端那条入口 2026-09-22 已删除，退款改由后台 `POST /mall-admin/returnApply/{id}/refund` 经内部接口转调；归属门同步删除（管理员名 ≠ 会员名，比了必假），限制条件变成「内部凭据 + 状态 + `alipay.refund.enabled` + 金额封顶」。🔴 同轮发现并修正 **T-45**：状态门原写 `APPLY_FINISHED=1`，而建表注释 `mall.sql:760` 里 1 是「退货中」、2 才是「已完成」⇒ 原实现允许**货还没收到就退款**，现改 2，并由 `RefundStatusGateTest` 三条钉住（status=1 被挡且未落幂等键 / status=2 过门 / 开关先于状态） | D20、D41、D42、队列 Q9 |
| **全站超时订单取消**的触发权在会员侧（`T-41`） | **已防（2026-09-21 实测）**：整条映射改为只在 `mall.order.dev-endpoints.enabled=true` 时注册（生产默认 false → 实测 HTTP 404），并补 `@Transactional` + 会员判空。杀伤面已实测复现过：改前 A 调一次该接口就把 B 的待付订单置 4 | §3 第 9 行、D30 |
| `paySuccess` 是**免付开关**（`T-05` 定性已更正） | **已防（2026-09-21 实测）**：与 `T-41` 同一道门控（dev 才注册）；`checkOrderOwner` 保留，非本人调用实测 `code:500 订单不属于当前会员`。真支付宝回调走 `AlipayServiceImpl:101,152` 的 `paySuccessByOrderSn`，不经过这条映射 | §3 第 5 行、D30 |
| 免登录验证码接口可被无限刷 | ✅ **已防且已实测**：`SecureRandom` 取代 `new Random()`；手机号维度 `60s` 间隔 + 滚动 24h `10` 次；校验失败 `5` 次即作废该码；**校验成功即一次性消费**。四步读数 09-21 21:5x 首次全中，**2026-09-22 16:1x 重取并把③改成带阳性对照的形态**（错 1~4 次码键仍在、第 5 次码键与计数键同时消失 + 服务端 `验证码连续校验失败 5 次，已作废`）、①②③另有 5 条 JVM 单测进网（`docs/testing.md` §21）。🔴 **XFF 换桶实验本轮已做**：带两个不同伪造头打同一手机号，第一次成、第二次照样拒，`keys *8.8.8.8*`/`*203.0.113.7*` 全空 ⇒ 限频键里**没有 IP 维度**，"免疫 XFF"从推定变成实测。**残留**：以手机号为键 ⇒ 可被用来「烧掉受害手机号当日配额」，要加 IP 维度需先定 `trusted-proxies`（D27） | D21、队列 Q10、§6、**D34** |
| CORS 任意源 + 带凭证 | **已防（2026-09-21 实测）**：来源清单改为配置项 `mall.cors.allowed-origin-patterns`（默认只放开 `http://localhost:*`、`http://127.0.0.1:*`），实测非白名单 Origin 不再拿到 ACAO | §4 第 4 行、D31 |
| Sentinel 命令端口 8719 无鉴权 | **未防**（宿主 `LISTENING`，规则下发/指标查询可直接调；容器化前必须限可达范围） | `docs/backend/observability.md` §3.1 第 4 条 |
| 未登录**直连** `:8085/seckill/grab` 返回 HTTP 500 | **🔴 已修（2026-10-01 批88 实测复核 —— 原写「未修」是陈账）**：直连 `:8085/seckill/grab` 未登录现在回 **HTTP 200 + `{"code":401,"message":"暂未登录或token已经过期"}`**，**不再是 500**（同口带假票 200、免登录口 `/seckill/sessions` 200 作阳性对照，证明不是路径错）。修法是**模块级** `@ControllerAdvice`：`mall-portal/.../config/PortalSaTokenExceptionHandler`（`@ExceptionHandler(NotLoginException)` ⇒ `CommonResult.unauthorized`；源码 mtime **2026-09-21 19:13**）+ admin 侧同名件。⚠️ 原判断里「`GlobalExceptionHandler` 不含 `NotLoginException`」**这句本身仍成立**，但 portal/admin 各有一枚兄弟 Advice 兜住 ⇒ **该症状已不成立**。⚠️ `docs/decisions.md`「已知未做」表那条讲的是**另一个机制**（`getCurrentMember()` 里 `userDto.getId()` 的 NPE），**本批没测、仍按原口径**。实例身份：源码 `PortalSaTokenExceptionHandler.java` mtime `2026-09-21 19:13:20`、class mtime `2026-10-01 15:19:02`、portal **PID 28380** / **StartTime `2026-10-01 21:23:48`**。**（原文存档）** ~~未修（既有缺陷：`mall-common/.../GlobalExceptionHandler.java:15` 确有 `@ControllerAdvice`，但只兜 `ApiException`/两类校验异常，不含 `NotLoginException`；走网关时被 `SaReactorFilter` 先拦成 `code:401`，只在绕过网关时暴露）~~ | `docs/decisions.md` 「已知未做」表末行（含 2026-09-21 对「全仓无 Advice」这一旧错表述的更正取证） |

---

## 3. 阶段 0 · BUG-B1 越权与资损（九条）—— 已防（2026-09-21 13:4x~14:3x 全链路实测）

**测试条件**：`nacos/redis/mysql/rabbitmq/mongo` 五容器 + `mall-gateway:8201` + `mall-portal:8085`；两个本轮注册的会员 A=`b1probea`(id 12) / B=`b1probeb`(id 13)；所有请求经网关发，判据只看 body `code`（本仓未登录/业务失败都是 HTTP 200 + `code`，见 [api/README.md](api/README.md)）。
**断言形态**：归属拒绝实测为 **HTTP 200 + `code:500` + 断言文本**（`Asserts.fail` → `ApiException` → `GlobalExceptionHandler:19` 兜住），不是 401/403。

| # | 缺陷与改前实测 | 修法（文件:行号） | 改后实测 |
|---|---|---|---|
| T-01 | `detail(Long)` 只按主键查、全程无比对 → **A 读 B 的订单 88 实测返回 `code:200` 且 `memberId=13`**；订单不存在时返回字段全 null 的空明细仍报成功 | `OmsPortalOrderServiceImpl.java:439-441` 入口先 `checkOrderOwner(orderId)` | A 读 B 单 → `code:500 订单不属于当前会员`；读自己 → 200；读 999999 → `code:500 订单不存在` |
| T-02 | `cancelOrder(Long)` 查询条件无 memberId → **A 取消 B 的待付订单 88 实测成功（status 0→4，B 的库存被 A 释放）** | `:325-330`（1 参 = HTTP 语义：先校验归属再带 memberId 委托）+ `:332-370`（2 参重载，memberId 并进条件）；`CancelOrderReceiver.java:22` 改调 `(orderId, null)` | A 取消 B 单 → `code:500`；B 取消自己 → 200；A 取消自己 → 200 且 `lock_stock` 归还 |
| T-03 | `POST /order/cancelOrder` 不校验归属就投延时取消消息 → **A 投 B 的订单 90 实测 `code:200` 且队列 +1** | `OmsPortalOrderController.java:52` 投递前 `checkOrderOwner`；第二层是 T-02 的 memberId 过滤（消费端兜底） | A 投 B 单 → `code:500` 且 TTL 队列深度不变；A 投自己 → 200 且队列 +1 |
| T-04 | 下单主流程跨 6 处写。🔴 **原定性「无事务」被实测推翻**：`@Transactional` 只写在接口 `OmsPortalOrderService.java:24,42,48` 上，**实测确实生效**（锁库存后抛异常 → `lock_stock` 回到原值）→ 真风险是「保证只挂在接口注解上，换代理方式即静默失效」 | 注解显式落到实现类 `:98,:292,:325,:332`；`:250-255` 把 MQ 投递移到 `afterCommit` | 清空 TTL 队列后对照：失败下单 → `lock(101)` 0→0 且队列 0→0；成功下单 → `lock` 0→8（=数量）且队列 0→1 |
| T-05 | 会员对自己待付订单调 `/order/paySuccess` 即免付置已支付并真实扣库存（**不是越权**，`Controller` 早有 `checkOrderOwner`） | 整条映射移入 `OmsPortalOrderDevOpsController.java:24`（`@ConditionalOnProperty(mall.order.dev-endpoints.enabled)`），基线 `application.yml` 默认 false、`application-dev.yml` 才 true | dev 开：本人调 → 200「支付成功」+ `stock` 100→99、`lock` 归 0；B 调 A 单 → `code:500`。开关关（重启实测）→ **HTTP 404**，其余会员接口全部正常 |
| T-06 | `updateAttr` 按主键软删（WHERE 无 memberId）且**硬编码 `return 1`** → **A 用 B 的 cartItemId 实测把 B 的行置 `delete_status=1`，前端还收「成功」** | `OmsCartItemServiceImpl.java:118-134`：条件更新带 `memberId`+`delete_status=0`，0 行则不新增并 `return 0` | A 改 B 的项 → `code:500 操作失败` 且 B 行 `delete_status` 仍 0；A 改自己 → 200 且原行置 1 |
| T-07 | `delete(List<String>)` 无 memberId 条件 + `return ids.size()`。🔴 **实测出更严重的第三面**：库里 `_id` 是 ObjectId，而它拿只带 String id 的壳实体去删 → **一条也删不掉**（A 自己的记录也剩着），却回 `data:2` 谎报成功 | `MemberReadHistoryServiceImpl.java:48-68` 改 `MongoTemplate` 按 `_id(ObjectId)+memberId` 删，返回 `DeleteResult.getDeletedCount()`；用**集合名**重载绕开 `@Id` 的 String 类型转换 | A 删 B 的 4 条 → `code:500` 且 B 全部仍在；A 删「自己 1 条 + B 1 条」→ `code:200 data:1`，只有自己的消失；非法 id → `code:500` 不崩栈 |
| T-08 | `originalPrice.divide(totalAmount, HALF_EVEN)` 不带 scale → 商只保留被除数 2 位小数。**除零不可达**（全仓 `price=0` 的 sku 为 0 条，`full_price=0.00` 只让「选档」恒匹配，不影响被除数）；真害是**分摊少给**：三件 649/699/649 满 1000 减 120 → 实测合计 **118.80**（缺 1.20 元） | `OmsPromotionServiceImpl.java:86` 加 `totalAmount!=0` 保护、`:96` 显式 `scale=6`；同族第二处 `OmsPortalOrderServiceImpl.java:696-703`（优惠券分摊，无 0 保护）一并补 | 同一车三项重测：38.99844+42.003+38.99844 = **119.99988**（残差 1.2e-4 元，落库 2dp 归整）。除零分支**不可构造**（需 0 价 sku）→ 该支只有代码路径证据 |
| T-41 | 定时器 `OrderTimeOutCancelTask.java:13` 曾是 `//@Component` → 全站超时取消的**唯一活入口是会员接口**。🔴 **实测复现杀伤面**：A 调一次 `/order/cancelTimeOutOrder`，**B 的待付订单 92 被一并置 4**；且 SQL `getTimeOutOrders`（`PortalOrderDao.xml`）不按 `order_type` 过滤 → 秒杀待付单也在扫描范围内 | 与 T-05 同道门控（`OmsPortalOrderDevOpsController.java:39-44`）+ 实现类 `@Transactional` + 会员判空（三件不动）；🔴 **09-23 批14 前置补两件**：定时器由「注释掉」换成配置开门控（`@ConditionalOnProperty mall.order.timeout-cancel.enabled`，dev/prod 各置 true，**D47**）+ 扫描 SQL 加 `IFNULL(o.order_type, 0) = 0` 把秒杀单让给 `SeckillPreheatTask` 那把 60 秒扫描 | dev 开：200「操作成功」；开关关：**HTTP 404**；NPE 面（会员缺失）为静态修，**未实测**；✅ 「不碰秒杀单」现为在网断言（`PaymentCallbackIT.timeoutCancelDoesNotSweepSeckillOrders`，6/6 三跑 + 变异证明摘掉守卫**只有它红**），门控三条见 `OrderTimeOutCancelTaskGateTest`；⚪ 「cron 真跑一轮」仍**未实测**（没起 JVM 等十分钟） |

**三条与交接文件不符的实测更正**（交接蓝图 `plan-archive/handoff/2026-09-21-会话交接-BUG-B1越权与资损实施.md` 的 §3-T-04/§3-T-07/§3-T-08/§6.3 以本节为准）：① T-04「无事务」不成立，是「只在接口上声明」；② T-07 现状不是能删他人，而是一条都删不掉；③ T-08 除零不可达，真害是分摊少给 1.20 元，且第二处除法在 `:696` 而非积分分摊 `:159`（`:154` 的判断确实在除法之前，挡得住）。
**MQ 回归护栏（防止把 T-02 修成改死系统路径）**：`overtime` 临时调 1 分钟 → 会员自己的单投递 → 85 秒后实测 `mall.order.cancel` 消费完成（订单 93 → status 4、`lock_stock` 归 0、TTL 队列排空），消费端走 `(orderId, null)` 系统语义不受归属校验影响。⚠️ 顺带实测到一条运维事实：**同队列里 120 分钟 TTL 的消息会堵在队首，后面 60 秒的消息不到期**（RabbitMQ 只对队首做 TTL 到期）→ 见 `error/2026-09-21-BUG-B1后-mall订单取消链路.md` §2。
**未固化的部分**：以上断言是 curl/HTTP 黑盒证据，**尚未固化成 MockMvc 用例**（Q5-B6 负责），第二层 memberId 过滤（绕过 HTTP 直调）无对外入口，只有代码证据。

---

## 4. 阶段 0 · BUG-B2 鉴权与凭据（七条 + Q-04）—— 2026-09-21 15:3x~16:2x 实测

**测试条件**：`nacos/redis/mysql` 三容器 + `gateway:8201` + `portal:8085` + `admin:8080`（都带 `-Dfile.encoding=UTF-8`）。后台账号：超管 `test`(id 1，角色 5 = 全部 31 条资源)；本轮另建过一个**零角色**账号做对照，用完已删。
🔴 **七条里有四条的二手定性被实测改写**（T-09/T-12/T-15 + Q-04），照原话交付会得出错误结论。

| # | 二手断言 | 实测定性 | 修法（`文件:行号`） | 判据（改前 → 改后） |
|---|---|---|---|---|
| T-09 | 「网关权限 fail-open：Redis 无规则即全放行」🔴P0 | **表述不准，但缺陷为真、且比原文更可控**：登录层每条路由前缀都强制（无 token 一律 `code:401`）；权限层只对**已登记进 `ums_resource`** 的路径生效。实测缺口不是「一片空白」而是**精确 6 条**（165 个后台方法级路径 vs 31 条 `/**` 规则）：`/mall-admin/comment/list`、`/comment/{id}/status`、`/aliyun/oss/policy`、`/aliyun/osscallback`、`/minio/upload`、`/minio/delete` | `SaTokenConfig.java` 新增开关 `mall.auth.deny-admin-path-without-rule`（基线 false）：为 true 时未登记的 `/mall-admin/**` 抛 `NotPermissionException` → 403 | 零角色账号：`/comment/list` **200 拿到真实评价数据 → 403**（开关闭→保持 200，现状不断功能）；`/brand/list` 一直是 403「没有相关权限」（规则存在，本来就把得住）；超管两条都 200（无回归） |
| T-10 | 「权限源强转 NPE」🟡P1 | 成立：`StpInterfaceImpl.java:23` 取 `(UserDto) StpUtil.getSession().get(STP_ADMIN_INFO)` 后**直接解引用**，键缺失即 NPE，经网关 error 分支变成 500 | `:23-28` 判空后返回 `Collections.emptyList()`，按「无权限」正常走 403 | ⚠️ **未实测**：要触发得让会话里没有 `STP_ADMIN_INFO`，正常登录流程必然写入它 → 只有代码证据 |
| T-11 | 「网关异常信息外泄」🟡P1 | **成立并已实测**：`SaTokenConfig` 的兜底分支把 `e.getMessage()` 原样返回 | 改固定文案「服务处理异常」+ 细节只进 `log.warn`（带 uri） | 带超管 token 停掉 `mall-redis` → 改前响应体 **`{"code":500,"message":"Redis command timed out"}`**（把依赖组件与故障状态吐给调用方）→ 改后 **`{"code":500,"message":"服务处理异常"}`**。另一条独立触发：我往规则表塞了一个非 JSON 值（Jackson 反序列化炸）也回「服务处理异常」 |
| T-12 | 「CORS 任意源带凭证 **+ 双 ACAO 头**」🔴P0 | **前半成立、后半不成立**：`allowedOriginPattern("*") + allowCredentials(true)` 实测把 `Origin: http://evil.example` 原样回显并附 `Access-Control-Allow-Credentials: true` = 任意站点可带凭证读接口；**双 ACAO 头没有出现过**（错误路径只有一个手写的 `*`，成功路径只有 CorsWebFilter 的一个） | `GlobalCorsConfig.java` 来源清单改读 `mall.cors.allowed-origin-patterns`（默认 `http://localhost:*,http://127.0.0.1:*`）；`SaTokenConfig` 去掉手写 `Access-Control-Allow-Origin: *` | 改前 evil.example → `ACAO=http://evil.example` + `ACAC=true`；改后 evil.example → **无 ACAO**，`http://localhost:5174`/`http://127.0.0.1:8080` → 照常回显 + `ACAC=true`（H5/后台 dev 不受影响） |
| T-13 / Q-04 | 「admin 业务层零鉴权，待判绑定地址」 | **两条都成立**：`grep -rn "@SaCheckPermission" mall-admin/src/main/java` → **0 命中**（后台鉴权单点在网关）；admin 实测绑 `0.0.0.0:8080`，且 `http://192.168.1.13:8080/actuator/health` 与 `http://192.168.100.1:8080/...` **都返回 200（不带任何 token）** → 局域网可绕过网关直连后台服务 | ✅ **2026-09-25 批28 已做代码面**（用户当日 00:4x 撤销移交后实施）：`AdminAuthWebConfig` 给 mall-admin 接上登录守卫 —— 直连端口匿名/伪造 token ⇒ **真 HTTP 401**，白名单 `/admin/login`、`/internal/**`、`/actuator/health`，回滚 = `admin.auth.enabled=false`（D52 代价① 的归属解法；判据读数待验证方 Qoder）。**部署面那半仍未做**（`server.address` 绑 127.0.0.1 / 容器网络隔离 / 主机防火墙，仍归运维） | 本轮实测到 `:8085`（portal）同样绑 `0.0.0.0` 但经 LAN 地址连不通 → **暴露面实际由 Windows 防火墙规则决定，不由应用决定**。⚠️ 所以「portal 挡得住」不是结论，生产（Linux/容器）没有这层默认拦阻。🔴 **2026-10-02 批114 实测定案（T-13 代码面补洞）**：`AdminAuthWebConfig` 的 MVC 拦截器**不覆盖 actuator** —— javap 证据（Boot `WebMvcEndpointManagementContextConfiguration` 不给端点映射挂用户拦截器）+ IT 一手读数（匿名 `GET /actuator/info`=**200**、`GET /actuator/metrics`=**200**）；`loggers` 写面已从 **mall-admin 与 mall-gateway** 两处 `management.endpoints.web.exposure` 摘掉（匿名 `POST /actuator/loggers` 读到 **401**=经 `/error` 兜底，非 200；判据 `AdminAuthGuardIT` 判据4d）。其余只读端点（info/metrics/threaddump）匿名可达**未处置**，与 Boot Admin 采集「带 token 还是白名单」一起仍待用户/运维 |
| T-14 | 「规则加载清空 MAP / 启动硬依赖 Redis」🟡P1 | 两条都成立：`UmsResourceServiceImpl.java:84-85` 是 `del` 后 `hSetAll`，**中间规则表是空的**（那一刻已登记路径也不做权限校验）；运行期确实硬依赖 Redis（见 T-11 那条实验），但失败方向是**拒绝**不是放行 | 改成「先覆盖写 → 再删多余 field」，只用最现有的 `hGetAll/hSetAll/hDel`，不新增 RedisService 方法 | 用应用自己的接口做周期实验：`/resource/create` → `/resource/delete/{id}` 期间以 5ms 间隔轮询 `hlen auth:pathResourceMap` → **最小值 31（全程 >0）**、探针 field 已消失、表回到 31；**改前等价实验**（手工 `del` 后再写）轮询到 **`hlen 最小=0`** ⇒ 空窗真实存在 |
| T-15 | 「明文密钥与硬编码 JWT secret」🔴P0 | **降级为「必须换但不紧急」**。清单：`sa-token.jwt-secret-key: sa-secret-key123`（`mall-admin/.../application.yml:115`、`mall-portal/.../application.yml:149`）、数据源 `password: root`（admin:14 / portal:20 / search:14 / demo:14）、RabbitMQ `password: mall`（portal:46）、Druid 监控台 `login-password: druid`（admin:23 / portal:29 / search:23）。Nacos 里另有 3 处真口令（只读核对，未发布） | **未改代码**：轮换密钥与清 git 历史是不可逆动作，按队列禁止清单先问用户 | 🔴 已实测：后台 token 是 **HS256 JWT**（`{"typ":"JWT"},{"loginType":"login","loginId":1,"rnStr":…}`，尽管 yml 写 `token-style: uuid`），且**仓库常量确实是签名密钥**（我本地算出的签名与服务端签发的字节级一致）。⚠️ 但**离线伪造不成功**：用该密钥新签一个 `loginId=1` 的 token → `code:401`；把已有 token 的 `loginId` 改成 999 重签 → `code:401`；去掉 `rnStr` → `code:401` ⇒ 运行时还要求服务端会话存在，**单靠这把密钥不能冒充管理员**。🔴 **2026-10-02 批115 补**：清单外还有一处 —— `mall-monitor` 的 Spring Boot Admin 登录口令在 `application.yml`（`macro/123456`）与 `SecuritySecureConfig:74-81` 里**各硬编码一份**；已改为从 `SecurityProperties` 统一读 + yml 用 `${MALL_MONITOR_ADMIN_PASSWORD}` **无默认值**（fail-loud，缺配置起不来是刻意的） |

### 本轮顺带查出的两条（不在 40 项清单里）

1. 🔴 **网关错误响应的中文字节 = 平台默认字符集**。Sa-Token `SaReactorOperateUtil.writeResult` 调不带字符集的 `String.getBytes()`（`javap` 实测），本机 `file.encoding=GBK`（Java 17 + 中文 Windows）→ 响应头声明 `charset=utf-8` 但字节是 GBK，**改前**所有 401/403 的 message 严格 UTF-8 客户端解析必炸（我自己两次把它当成判据工具的错）。加 `-Dfile.encoding=UTF-8` 启动后实测恢复正常。⇒ 已写进 runbook §1 的启动命令；Linux 容器默认为 UTF-8 故 prod 不受影响，但**别把这条当环境噪音**，任何 Windows/GBK 环境跑后台都会复现。🔴 **2026-10-01 批86 已从代码面修掉（= PC 仓登记的 `P-34`）**：`mall-gateway/SaTokenConfig.handleException` 现在把非 ASCII **一律转义成 JSON 的反斜杠-u 形式**再交给 Sa-Token（`writeResult` 那个 `getBytes()` 于是影响不到字节）⇒ **不再依赖 `-Dfile.encoding=UTF-8` 这条运行纪律**。一手读数（**故意不带**该参数启动）：响应体 84 字节且**纯 ASCII**（`{"code":401,"message":"\u6682\u672a\u767b\u5f55\u6216token\u5df2\u7ecf\u8fc7\u671f"}`，解析回原中文）；变异（把转义摘掉）⇒ 立刻退回 48 字节 GBK（`d4 dd ce b4 …`）。
2. 🟡 **`/mall-admin/minio/upload` 在网关白名单里**（免登录可上传），同时它又落在 T-09 的 6 条未登记缺口里 → 打开 deny 开关也**不会**收掉它（白名单在权限层之前）。这是 B5 `T-36`（上传无校验）的同一条路径，处置时两处要一起看。

### 未固化与未验（诚实清单）

- 上面每一条判据**当时**只有 curl/HTTP 黑盒证据。🔴 **2026-09-23 批3 起本段过期一半**：T-09/T-10/T-11/T-12/T-14 五条已进回归网（8 条断言，见 §13），
  未进的是 **T-13/Q-04/T-15 三条** —— 它们本轮**没有代码改动**（T-13 的处置在部署面、T-15 的密钥轮换已移交），无判据可固化；B1 的九条同样欠着，一起挂 Q5-B6。
- 🔴 T-10 的 NPE 分支当时标 ⚠️ 未实测（「要触发得让会话里没有 `STP_ADMIN_INFO`，正常登录流程必然写入它」）—— 该前提批3 已推翻：**在 JVM 内直接构造那种会话即可**，
  现由 `GatewayAuthFilterTest#missingSessionUserInfoFallsBackToForbiddenNotNpe` 兜住（403 + 补齐权限码后放行的阳性对照）。
- 打开 `deny-admin-path-without-rule` 的**前置条件**是先补 `ums_resource` 登记（6 条）+ 给角色绑定，本轮**没有**代做（属业务数据播种，且我实测到开关在规则表被清空时会把超管也挡在门外 —— 见 T-14 那条实验里的 `code:403`）。

---

## 5. 阶段 0 · BUG-B3 秒杀一致性与资损（八条）—— 2026-09-21 16:4x~17:0x 实测

**测试条件**：`nacos/redis/mysql/rabbitmq` 四容器 + gateway + portal + admin（都带 `-Dfile.encoding=UTF-8`）。用**同一个运行中的旧进程先取改前读数、再用新进程复验**，所以每条都有真对照，不是代码推定。
🔴 八条里 **一条被推翻、两条被降级为「设计如此 + 有兜底」**。

| # | 二手断言 | 实测定性 | 处置 | 改前 → 改后读数 |
|---|---|---|---|---|
| T-16 | 跨零点场次时间窗永远 NOT_STARTED 🔴P0 | **成立**（方向略有差别：16:00~00:30 这种「已过当前时刻」的形态判成 `ENDED`，00:05~00:30 判成 `NOT_STARTED`，同一个根因） | `SeckillWindow` 统一折算绝对时间，`end<=start` 记次日；`statusAt` 成为全仓唯一判定（`listSessions`/`describe`/`sessionStatus`/`grab`/`issuePass` 原来各写一份字符串比较） | 场次 5 改 16:00~00:30：`describe` **ENDED → IN_PROGRESS**；`grab` 不再被 `-4` 拒 |
| T-17 | 跨零点库存键 TTL 退化 60s → 余量回涨**超卖** 🔴P0 | **前半成立、后半不成立**：TTL 确实退化；但「超卖」被 DB 守卫 `AND stock - lock_stock >= count` 挡住，失守的是**活动额度**而非普通库存 | ① TTL 走 `secondsToEnd`（跨零点为正）；② `ensureStock` 重建值从「总量」改成「总量 − 未取消已占用」，与 `reconcile` 同口径 | 键 TTL **58~59 秒 → 29007 秒**；有 1 件占用的商品重建余量 **100 → 99**；另测「Redis 灌 9999」→ 仍能建成订单 ⇒ 活动额度失守与 Redis 是否过期无关，属**独立风险**（见下「未防」行） |
| T-23 | 回补与事务非原子 / Lua 参数异常 500 🟡P2 | **后半成立**：`readStock` 的 `Integer.parseInt` 对脏值直接抛 → **会场页整页 HTTP 500**（不是业务失败）。前半（Redis 回补在 DB 事务外）是**既有设计**，由 5 分钟一次的 `reconcile` 按差值校正，实测兜底有效 | `readStock` 容错 + `ensureStock` 按差值自愈 + Lua 内 `tonumber` 结果判空（防「attempt to compare nil」） | 把 stock 设成 `not-a-number`：`describe` **500 → 200 且余量被校准为 100**，WARN 入日志 |
| T-22 | memberId 为 null 拼出共享键 🟡P2 | **不成立**（🔴 **2026-10-01 批93 复核：其中「无 token ⇒ HTTP 500」这半已改观** —— 直连 `POST :8085/seckill/pass` 无票现回 **HTTP 200 + `{"code":401,"message":"暂未登录或token已经过期"}`**，兜底由 portal 的模块级 `PortalSaTokenExceptionHandler` 接住（批88 同口径）；⚠️ 但这与 `getCurrentMember()` 在**会话存在 / `userDto` 空**时那条 NPE 是**两回事** —— 🔴 那条**已于 2026-10-01 批97 实测复现**（见本行末））。**（原文存照）** ~~实测直连 `:8085/seckill/pass` 无 token 得到 **HTTP 500**（NPE 在 `UmsMemberServiceImpl.getCurrentMember()` 里，**根本走不到拼键**）~~，`--scan "*seckill:pass:*null*"` 无结果 | 仍在 `issuePass`/`grab` 入口加 memberId 判空（纵深，覆盖其它调用方）；**真正的 500 根因未修**：属 B6 的「兜底缺 `NotLoginException`」与 B2 的 T-13 端口暴露面交叉，登记在 `error/` | ~~500 → 500（未变）~~ ⇒ **200 + `code:401`**（批93 实测；原「未变」存照，见左）。🔴 **2026-10-01 批97 补：那条 NPE 是真的、且可达 —— 已一手复现**。**触发条件不是「匿名」**（匿名＝无会话 ⇒ 200+`code:401`），而是「**票仍有效、会话没了**」（Redis 会话被驱逐/过期，JWT 票还在期内）。**复现配方**：① 起 `mall-portal`；② `POST /sso/login` 拿票 ⇒ `/sso/info` **200**（前置）；③ `redis-cli DEL "Authorization:memberLogin:session:<memberId>"`（键名现读 `Authorization:memberLogin:session:12`，string 型＝一份序列化的 `SaSession`）；④ **同一张票**再打 `/sso/info` ⇒ **HTTP 500 + Boot 原生 error body**（形如 {\"timestamp\":…,\"status\":500,\"error\":\"Internal Server Error\"}，**没有 `code`**）。**栈**：`java.lang.NullPointerException: Cannot invoke "com.dev.mall.common.dto.UserDto.getId()" because "userDto" is null` at `UmsMemberServiceImpl.getCurrentMember(UmsMemberServiceImpl.java:488)` ← `getCurrentMemberForDisplay(:381)`。🔴 **修法（若要）是两行**：`:487` 取到 `userDto` 后判空 ⇒ 抛 `NotLoginException`（或 `Asserts.fail`），与同文件 `member==null` 那支（`:493-495`）同口径 ⇒ 500 变 `200 + code:401`。⚠️ 批97 **只测不改**（当时）。🔴 **2026-10-01 批105 已修**：用户拍板「修」⇒ `:487` 后判空抛 `NotLoginException`（两行；**不用** `Asserts.fail`，避免回 `code:500`）；判据 `CurrentMemberSessionGuardIT`（2 条：会话缺 memberInfo ⇒ 200+`code:401`、阳性对照）+ 一发变异（摘掉判空 ⇒ 复现上面那条 NPE、恰好 1 红）；门禁 **295** 不回退。**（原文存档）** ~~本批只测不改：`docs/decisions.md`「已知未做」里 `getCurrentMember()` 那条是**有意不做**（B3／B4 的沿革）⇒ ⛔ 不越过已记录的裁量擅自改。~~ |
| T-21 | 通行证 pass 值从未被校验 🟡P2 | **成立**：Lua 只做 `EXISTS`+`GETDEL`，`SeckillGrabParam` 无 `pass` 字段，前端也不回传 | 取消回显值（`SeckillPassResult` 去字段），语义改为「服务端一次性资格标记」。未做「真校验」，那要跨仓改前端 | 响应 `{expireSeconds,message}`；第二次抢同一商品仍 `LIMITED`（限购与一次性未受影响） |
| T-18 | 取消队列无 DLX，重试耗尽静默丢消息 🟡P1 | **成立但后果被兜底**：`rabbitmqctl -p /mall list_queues name arguments` 实测 `mall.seckill.cancel` = `[]`（无 `x-dead-letter-*`，`mall.order.cancel` 同样为 `[]`）；而 `sweepUnpaidExpired` 每 60s 扫一次 | **不改队列**：队列参数建后不可改，加 DLX 要新建队列 + 迁移在途消息 = 运维动作。**实测兜底有效**：把订单 95 的 `create_time` 前推 16 分钟、不发任何消息 → ≤75 秒内被扫到并 `status 0→4`、`lock_stock` 归还（195-0） | — |
| T-19 | 取消后永久失去购买资格 🟡P1 | **现状实测成立**：A 的单被兜底取消后再抢同一商品 → `LIMITED`（`bought` Hash 有意保留 + DB 唯一索引） | 🔴 **2026-09-23 15:5x 拍板：甲档 = 只放开「超时未付取消」** —— 超时取消即退 `bought` 额度 + `oms_seckill_purchase` 唯一索引改成「含 `cancelled` 位可复用」；🔴 **主动取消仍挡**（防「抢-取消-再抢」循环刷）；实施前置是那条 DDL 由用户/DBA 执行（**禁自动执行**），纸面方案与回滚脚本 = 批13、实施 = 批18 | — |
| T-20 | Redis 与 DB 两套库存口径 🟡P1 | **设计如此**（Redis=热路径活动额度，DB=账务与守卫），本轮把两者的**重建口径统一成同一个 `correctRemaining`** | 文档 + 读数；那条**未防**已于 2026-09-23 由 M0 收口：活动额度的上界写进 Lua 原子区（`seckill-quota-cas.lua`，扣减与回补同一把，见 **D44**）。改前一手读数：场次量 3、把 `mall-dev:seckill:stock:990001:43` 灌成 9999 ⇒ 五路全 `SUCCESS`、建单 5、`pms_sku_stock.lock_stock` 被真锁 5 件；改后：五路只成交 3、脏值 + 真 MQ 三条回补之后余量 = 3（改前形态 10002）、读侧一次 `describe` 即把值与 TTL 一起带回 | — |

**未固化**：🔴 **2026-09-23 批4 起本段作废一半** —— 八条里，本批之前已进网四格：
`T-16`（`SeckillConcurrencyIT#windowGate` + `#windowAcrossMidnight`，09-22 Q5-d）、`T-22`（`#issuePassGateKeepsNullMemberOutOfRedis` + `#memberGate`）、
`T-19`（`#purchaseRecordBlocksRebuyEvenWhenCancelled` 两态 + `SeckillGuardIT` 唯一键那条）、`T-20`（M0 的两条 CAS 断言）、
**本批新增** `T-17` 后半（`#rebuildAfterKeyLossSubtractsUncancelledOccupancy`：键缺失时按「场次量 − 未取消已占用」重建，
`cancelled=0` 算占用、`=1` 不算，两个方向同条）与 `T-23` 两半（`#unparseableStockValueIsCalibratedNotThrown` 脏值不抛并按 DB 差值重建、
`#casLeavesDirtyValueAloneAndStillWorksOnCleanValue` Lua 不参与脏值算术），三条都带同用例内的阳性对照，
且**做过变异证明**（把 `correctRemaining` 改回裸场次量、把 `readStock` 的 `try/catch` 摘掉 ⇒ `expected: 2` 与 `NumberFormatException: "not-a-number"` 两处各红，取证 `logs/2026-09-23-批4-B3后四条进网与T25返回值可观测.md`）。
`T-21` 的处置（**取消回显值**而不是补校验）由 JVM 单测钉住：`SeckillContractTest#passResultCarriesNoCredentialToForward` 断 `SeckillPassResult` 声明字段集合恰为 `{expireSeconds, message}` 且无凭据形态字段名，
阳性对照 = 同一段反射在 `SeckillGrabResult` 上确实能看到 `orderId`/`orderSn`（防「反射过滤器写错导致恒绿」）；一次性语义本身（`EXISTS`+`GETDEL`）已在 `#sameMemberConcurrentGrabOnlyOnce` 里。
`T-18` **没有可固化的代码面**：DLX 要新建队列 + 迁移在途消息 = 已移交的运维动作，而它的兜底两半（`selectUnpaidExpired` 只挑到期未付秒杀单、
`handleTimeoutCancel` 不二次回补）已分别在 `SeckillGuardIT` #8 与 `SeckillConcurrencyIT` E 里；「`@Scheduled` 真的被触发」是 M-REG 网外第 ② 块（批7），不属本批。
`T-17` 前半（TTL 退化成 60s）只在 `SeckillWindow.secondsToEnd` 的纯函数格上钉住了（跨零点尾巴为正 + `preheatReentrant` 断 TTL > 60s）：
🔴 `stockTtl(window)` 内部用 `new Date()`、没有 `now` 形参 ⇒ 「次日尾巴那次预热的 TTL」在 JVM 内**测不出来**，别为了凑数写假断言。
**测试数据**：秒杀订单 95（A，已被兜底取消）、96（B，待付，15 分钟后会被兜底扫掉）；`bought` Hash 里 A→商品 41、B→商品 42 的占用**保留**（清了会掩盖限购事实，需要重置请手工删键）；场次 5 的时间**已恢复** 16:00~18:00。

## 6. 阶段 0 · BUG-B4 健壮性（八条 + 净新增两条）—— ✅ 2026-09-21 **统一步验十条判据全部实测完毕**（21:2x~21:5x 手工轮 8 条 + 23:0x~23:17 自动化轮 `T-27`/`T-27附带` ⇒ **10/10**；净新增两条里 `T-42` 仍**未修**）

> **本轮实测读数（环境：nacos+redis+mysql+rabbitmq 容器 + gateway/portal/admin JVM，都带 `-Dfile.encoding=UTF-8`；完整过程 `logs/2026-09-21-统一步验-环境与B4.md` §4，判据级数字在 `plan/automation-queue.md` 的「B4 本轮读数」表）**：
> `T-24` ✅ 并发抢 `stock=1` → 恰好 1 成功、失败方 `code:500 库存不足，无法下单：probe-sku101`、`lock_stock 0→1` 无负数 ｜
> `T-25` ✅ 已付单（`overtime=1` + `create_time` 前推 30 分钟）过 `cancelTimeOutOrder` 后 **status 保持 1**、`stock/lock` 不变 ｜
> `T-25附带` ✅ 并发两次 `cancelUserOrder` 都 `code:200`、`lock_stock` **只回退一次**（1→0）｜
> `T-26` ✅ 四步全中（`sendInterval` TTL=60、播种 `sendDaily=10` 后第 11 次被拒、错 5 次后**正确码仍失败** + portal `验证码连续校验失败 5 次，已作废`）｜
> `T-28` ✅ 三条（`status` 缺/null → `code:500 处理状态不能为空`；`status=abc`/空串 → **HTTP 400 而非 NPE**；会员 `status=NULL` → `该账号已被禁用！`）+ `grep -c NullPointerException` 在 portal2/admin2/gateway4 **全 0** ｜
> `T-29` ✅ `100000/0/101` 三档与 `pageNum=0` 全 `code:404`、对照 `pageSize=20` → `code:200 list=20`、`charset=UTF-8` 中文不乱码 ｜
> `T-30` ✅ 逗号拼 201 与重复参数 201 **都**被挡（`code:404 单次批量操作最多 200 条`）｜
> `T-31` ✅ 五条非法入参 body 失败且 **DB 逐字节未变**；**关键回归过了**：`lock_stock=2` 时正常改价 → `lock_stock` 仍 2、`promotion_price` 仍 2500.00（`REPLACE INTO` 时代的两个毁数据点没复发）。
> `T-27` ✅ **（23:0x~23:17 自动化轮补测，连跑 3 次）** 插新券 `count=1` + A/B 并发 `POST :8085/member/coupon/add/{id}` → 每次**恰好 1 个 `code:200`**、DB `count 1→0`（全表 `WHERE count<0` = **0 行**）、`receive_count` 只 +1、`history` 只 1 行｜
> `T-27附带` ✅ **三条全中，且拿到机制级证据** `per_limit=1` 同人并发两次 → 一个 200 一个 `code:500 您已经领取过该优惠券`、**`count 10→9`（只回退 1）**、A 的 history 只 1 行；`per_limit=2` 第三次拒；`per_limit=NULL` 两次都成功（不误拒）。portal DEBUG 显示两条 `decreaseCount` **当时都 `Updates: 1`**、`insertHistoryIfQuotaLeft` 一 1 一 **0** ⇒ 「不丢名额」靠的是 `@Transactional` **回滚失败方的扣减**（不是 UPDATE 守卫挡的）；`Deadlock`/`Lock wait timeout`/` ERROR ` 三个 grep 全 0。夹具四张券（32~35）与 6 条 history 已删并回读：种子 27~31 逐字节未变、history 回 16 行
> ⚠️ **三条照实记的偏差**：① `T-28①`/`T-30` 两条判据点名的端点（`/order/return/apply/updateStatus/{id}`、`/mall-admin/product/deleteBatch`）**在仓库里不存在**，真实落点是 `returnApply/update/status/{id}` 与 `brand/delete/batch` ⇒ 判据成立但**引文要改**；② `T-25` 的「返回值不把该单计入」**不可观测**（`OmsPortalOrderDevOpsController:41-44` 丢掉 service 返回值），本轮以 DB 状态为准；③ 🔴 跑 `T-31` 附带那条（`/product/update/{id}` 同一条 `lock_stock` 断言）时**造成了一次真实数据损坏** —— `lock_stock` 断言本身 ✅，但 `PmsProductServiceImpl.update()` 的先删后插把未列出的 3 个 SKU / 5 条属性值 / 1 条满减 / 2 条阶梯删掉了，已按 `document/sql/mall.sql` 原文字节级恢复并回读核对 ⇒ **净新增 `T-42`（未修，见 §9 台账）**，取证 `error/2026-09-21-统一步验轮-数据损坏与两条启动阻塞.md`。
> ⚠️ **23:1x 自动化轮再补三条**：① 上面这块「本轮实测读数」是 21:5x 写的，但**本节的表格「验证状态」列当时没跟着翻面**（`T-24`/`T-25`/`T-24附带`/`T-26`/`T-28`/`T-31` 六行仍写 ⬜）⇒ 本轮已按已记录的读数改成 ✅ 并各带一句真实数字，这是**文档内自相矛盾**不是新结论；② 领券失败文案**两种并存**（Java 预检 `:56`/`:60` 与 SQL 闸门 `:66`），断言只能按「`code:500` + 含关键子串」，`docs/api/member-order.md` §5.3 原来写成「已合并成一条」已按实测改正；③ 统一步验清单与多处日志里写的领券路径 `/mall-portal/coupon/add/{id}` **少一个 `member` 段**，真实应用内路径是 `/member/coupon/add/{couponId}`（`UmsMemberCouponController.java:27,36`）——本轮走直连 `:8085` 故不受影响，但**经网关的这条判据仍待跑**。
> 🔴 **本批判据当时全部是黑盒实测，一条都没进回归网**（2026-09-21 21:5x 写下的状态）：`T-24`/`T-27` 的两条守卫 SQL 与 `@Transactional` 回滚语义在 `mvn -o test` 里没有对应断言 ⇒ 改坏了 CI 不会红。
> ✅ **2026-09-22 Q5-a 已把这几条收进 Testcontainers 网**：`CouponGuardIT` 6 条 + `OrderStockGuardIT` 4 条 = **10 条**，命令级连跑 3 次全绿（默认门禁仍 43 条，`@Tag("integration")` 没漏进）。现在兜着的是：`stock=5` 上 20 线程并发 `lockSkuStock` **恰好 5 行且无负数**、`count=1` 两会员并发领券**恰好 1 成功且 `count` 不为负**、同人并发两次 `add()` 后 **`count` 停在 9（不是 8）= 失败方扣减被回滚**、`updateOrderStatus` 的 `expectStatus` CAS（重复回调 0 行）。**仍不在网里**：秒杀侧 `lockSeckillStock`（Q5 步骤 3）、`releaseSkuStockLock`/`updateSkuStock` 的无守卫释放（`T-24附带`，修法在用户手上，故意没写成「期望为负」）、以及 `generateOrder` 的 HTTP 层（Q5 步骤 2）⇒ 逐条见 `docs/testing.md` §12。



**本批条件与前几批不同**：按用户 17:2x 指示（`verification_mode: deferred-batch-verify`），B4 **零 JVM、零容器**，所以本节**没有任何黑盒读数**，只有读码定性与代码层事实。全部判据（含夹具与预期形态）在 `plan/automation-queue.md` 的「统一步验清单 · B4」表里，跑完才允许把本节改成「已防」。
两道门禁的真实读数：`mvn -o -pl mall-common,mall-portal,mall-admin -am compile` 无错；`mvn -o test` **26 条全绿**（`mall-common` 6 / `mall-search` 4 / `mall-portal` 16，18:38 复跑）——基线由 20 涨到 26，新增的 6 条是 `mall-common` 史上第一批测试。
🔴 八条里 **一条定性被推翻（T-27 方法不存在）、两条被加重（T-31 的破坏面、T-24 的释放侧）、两条被判定不成立或不需要动（T-29 的分页拆箱、perLimit 需要 DDL）**。

| # | 二手断言 | 一手定性（读码到行号） | 处置 | 验证状态 |
|---|---|---|---|---|
| T-24 | 普通下单锁定 TOCTOU 超卖 🔴P0 | **成立**：`lockStock` 是 `selectByPrimaryKey` → `setLockStock(读值+qty)` → `updateByPrimaryKeySelective` 的绝对值读-改-写，`hasStock` 判同请求快照，`@Transactional` 不修丢失更新 | 抄秒杀那条实测样板：新增 `lockSkuStock` = `SET lock_stock = lock_stock + #{count} WHERE id=? AND stock - lock_stock >= #{count}`，0 行即 `Asserts.fail`；数量非法先失败 | ✅ **21:5x 实测**（并发抢 `stock=1` → 恰好 1 成功、失败方「库存不足」、`lock_stock 0→1` 无负数；读数见本节开头 + 队列 B4 表） |
| T-25 | `updateOrderStatus` 丢状态条件 🟡P1 | **成立且与支付侧不对称**：`cancelTimeOutOrder` 无条件批量置 4 再逐单释放，而 `PortalPaymentDao.xml` 的 `markPaidById` 带 `AND status = 0` ⇒ 取消可覆盖已支付单并把库存/券/积分再释放一遍 | `updateOrderStatus` 增 `expectStatus`；超时取消改**逐单** 0→4 条件更新，拿 0 行即 `continue`；返回值从「查到几条」改为「真关掉几条」 | ✅ **21:5x 实测**（已付单过 `cancelTimeOutOrder` 仍 `status=1`、`stock/lock` 不变）。⚠️ 原判据的「返回值不把该单计入」**不可观测**（`OmsPortalOrderDevOpsController:41-44` 丢掉 service 返回值），本轮以 DB 状态为准。🔴 **该不可观测性已在 2026-09-23 批4 收口**（控制器回传真实单数 + 两条单测），见 §9 表末行 |
| T-24/T-25 附带 | 释放/扣减无 WHERE 守卫 | **成立**（`updateSkuStock`/`releaseSkuStockLock` 可写负数，现网种子数据即证据：`pms_sku_stock` sku 98 `lock_stock=-24`、102 `-8`）。但**结论修正：不需要「释放记录表」** | 不加 `lock_stock >= qty`（会把重复释放从「静默写负」变成「静默跳过」），改为**用订单状态本身当释放闸门**：`cancelOrder(orderId,memberId)` 的更新改成 `updateByExampleSelective(status=4, id AND status=0 AND delete_status=0 [+member_id])`，0 行即 return ⇒ 两条释放路径（HTTP/MQ 取消、超时批量取消）现在都在状态 CAS 之后 | ✅ **21:5x 实测**（并发两次 `cancelUserOrder` 都 `code:200`、`lock_stock` **只回退一次** 1→0、无负数） |
| T-26 | 免登录验证码可爆破 + `Random` 可预测 🔴P1 | **成立**：`new Random()`、无频次键、失败不计数、校验成功不消费（`/sso/getAuthCode` 在网关白名单） | `SecureRandom` 静态单例；三个 Redis 计数键 `sendInterval`(60s)/`sendDaily`(滚动 24h,10 次)/`verifyFail`(5 次作废，窗口=验证码 TTL)；**校验成功即 `delAuthCode` 一次性消费**；`incr` 后补 `expire` 防「进程挂在 incr 与 expire 之间把手机号永久锁死」 | ✅ **21:5x 实测四步全中**（`sendInterval` TTL=60、播种后第 11 次被拒、错 5 次后**正确码仍失败** + `验证码连续校验失败 5 次，已作废`）。✅ **XFF 伪造实验 2026-09-22 16:1x 已做，判为空操作**：两个不同伪造头打同一手机号 → 第一次成、第二次照样拒，Redis 里只出现手机号维度的三个键（`keys` 按伪造 IP 查为空）⇒ 限频键是手机号不是 IP，本修法不受 D27 影响。同日另取一版**不提交正确码**的判据（改看码键+计数键存在性与服务端 WARN，并先跑"错 1~4 次码键仍在"当阳性对照），因为共享 dev 库上"用正确码"这条路一旦判据方向反了就会真改会员密码。取证 `logs/2026-09-22-Q10找回密码防刷收口-判据重取与XFF实验.md` |
| T-27 | 「`sendCoupon` 超发且无事务」 | **方法不存在**（`grep -rn "sendCoupon" --include=*.java .` → 0 命中）；真实点是 `UmsMemberCouponServiceImpl.add():76-78` 的 `setCount(getCount()-1)` + `updateByPrimaryKey`，且 `add()` **确实无 `@Transactional`** | 新 `PortalCouponDao.decreaseCount`（`count > 0` + 三个时间窗守卫的相对更新）+ `add()` 加 `@Transactional`，顺序改「先原子扣名额，0 行即失败」 | ✅ **2026-09-21 23:1x 实测（连跑 3 次全绿）**：插新券 `count=1`，A(12)/B(13) 并发 `POST :8085/member/coupon/add/{id}` → **恰好 1 个 `code:200`**、`count 1→0` 且全表 `WHERE count<0` = 0 行、`receive_count` 只 +1、`history` 只 1 行。⚠️ 失败文案两种并存（Java 预检 `:56` 与 SQL 闸门 `:66`），判据按「`code:500` + 含『已经领完』」断 |
| T-27 附带 | 每人限领 N 张的并发 | **成立**：`countByExample` 判同请求快照，并发下同一会员可领 2 张。**结论修正：不需要给 `sms_coupon_history` 加唯一约束** —— 那张表 `per_limit` 可大于 1，加 `(coupon_id, member_id)` 唯一索引会把「正常领第二张」也打死 | 限领判定与写入合并成一条 `INSERT ... SELECT ... FROM (SELECT COUNT(*) ...) AS quota WHERE #{perLimit} IS NULL OR quota.claimed < #{perLimit}`（派生表绕开 MySQL「不能同表 insert+select」限制），0 行即「您已经领取过该优惠券」；快照 `countByExample` 已删 | ✅ **2026-09-21 23:1x 实测三条全中**：`per_limit=1` 同人并发两次 → history 只 1 行、**`count 10→9`（只回退 1）**；`per_limit=2` 第三次拒；`per_limit=NULL` 两次都成功。🔴 机制级证据（portal DEBUG）：两条 `decreaseCount` 当时**都是 `Updates: 1`**，`insertHistoryIfQuotaLeft` 一 1 一 0 ⇒ 「不丢名额」靠的是 `@Transactional` **回滚失败方那次扣减**，不是 UPDATE 守卫挡的；`Deadlock`/`Lock wait timeout`/` ERROR ` 三个 grep 全 0 |
| T-28 | Integer 拆箱 NPE 群 🟡P2 | **逐条成立**：`updateStatus` 的 `status.equals(1)`（缺字段即 NPE）、`order.getStatus()!=2`、`getStatus()==3` 或 `==4`、`status==-1`、`member.getStatus()!=1`、`coupon.getCount()<=0`、`count>=getPerLimit()`、`useType.equals(0/1/2)`；另两处 unchecked：`getCurrentMember` 的 `(UserDto)` 强转与 `logout` 同形 | 统一 `Integer.valueOf(x).equals(v)` 或先判空；`login` 对 `status=null` **取 fail-closed**（判为禁用）；`logout` 未登录幂等返回；`confirmReceiveOrder`/`deleteOrder` 补订单与会员判空；`setMember(null)` 那条确定 NPE 的分支给可读失败 | ✅ **21:5x 实测 ①②③ 全中**（缺 `status`→`code:500 处理状态不能为空`；`status=abc`/空串→**HTTP 400 而非 NPE**；会员 `status=NULL`→fail-closed 禁用），三个 JVM 日志 `grep -c NullPointerException` 全 0。⚠️ **共享入口 `getCurrentMember()` 未收敛**（B3「别踩⑤」禁止，见 §未做）；两条判据点名的端点路径**在仓库里不存在**，真实落点是 `returnApply/update/status/{id}` 与 `brand/delete/batch` |
| T-29 | 分页参数无上下界 🟡P2 | 无界**成立**；「拆箱 NPE」**不成立**——全仓 `@RequestParam` 的 `pageNum`/`pageSize` 零条缺 `defaultValue` | 一处拦截器（`mall-common` `RequestParamGuardInterceptor` + `RequestParamGuardConfig`，admin/portal 启动类都扫 `com.dev.mall` 故同时生效；mall-search 只扫自己包不受影响）：`pageSize∈[1,100]`、`pageNum≥1`，拒绝体 HTTP 200 + `code:404`、**显式 UTF-8 写字节** | ✅ 唯一有测试的一条：6 条 JVM 内 mock 断言（未经过真实 DispatcherServlet/网关） |
| T-30 | 后台批量操作无条数限制 🟡P2 | **成立且有两种形态**：`ids` 重复参数与 `ids=1,2,3` 逗号拼串（Spring 会绑成 3 个元素 ⇒ 只数参数个数会被绕过） | `ids` 按 **token 数** 计（两种形态合并计数）≤ 200 | ✅ 同上（含逗号拼串那条断言） |
| T-31 | 后台改价无状态与范围校验 🔴P0 | **加重为「每次编辑都在毁数据」**：`PmsSkuStockDao.xml` 的 `REPLACE INTO` 列清单**漏 `lock_stock`、`promotion_price`**，而 REPLACE = DELETE + INSERT ⇒ 后台每调一次 `/sku/update/{pid}`，该 SKU 在途锁定库存被清回默认 0、单品促销价变 NULL（DDL 依据 `document/sql/mall.sql:1660-1673`）。且 `pid` 完全不参与校验，提交任意 `id` 即改写任意 SKU | ① `REPLACE INTO` → `INSERT ... ON DUPLICATE KEY UPDATE`（MySQL 5.7 故用 `VALUES()`；更新列**不含** `lock_stock`/`promotion_price`/`product_id`）；② `update()` 八项前置校验：非空、条数上限、商品存在且未删、SKU 必须属于 `pid`、`skuCode` 非空、`price>0`、`stock>=0`、`stock >= 现存 lock_stock`，`productId` 由服务端覆写 | ✅ **21:5x 实测含关键回归**（`lock_stock=2` 时正常改价 → `lock_stock` 仍 2、`promotion_price` 仍 2500.00，五条非法入参 DB 逐字节未变）。🔴 但**同一条目附带那句 `/product/update/{id}` 断言造成了一次真实数据损坏**（先删后插语义删掉 3 SKU + 5 属性值 + 1 满减 + 2 阶梯，响应却 `code:200`）⇒ 已按 `mall.sql` 原文恢复，缺陷登记 **`T-42`**（未修，见 §9） |
| 净新增 | 商品更新可跨商品改写 SKU（`PmsProductServiceImpl.handleUpdateSkuStockList():199` 对带 `id` 的提交项直接 `updateByPrimaryKeySelective`，不核对归属；且 `update()` 无 `@Transactional`，八张关系表是「先删后插」的裸写序列） | **成立**。中途抛异常会留下已被清空的关系数据 | 新增 `validateSkuStockUpdate` 并**提到第一个写操作之前**：商品存在/未删、条数上限、`id` 必须在本商品原 SKU 集合内、取值合法、`stock>=lock_stock`、提交值 `lockStock` 置 null（锁定库存只归下单链路）。**`@Transactional` 未加**（见 §未做） | ⬜ 待统一步验 |

**未做（不掩饰，分三档）**：① 真没子系统：无；② **只缺我方实现**：🔴 **2026-10-01 批94 复核更正 —— 前两项已不成立**：`PmsProductService.update()` **接口 `:31` 就挂着 `@Transactional`**（批15 的变异已判掉「无事务」这条旧口径）、`updateSkuStock` 的库存守卫也在（`PmsProductServiceImpl.java:275` `Asserts.fail("库存不能小于已锁定数量 …")`）；**只剩** `getCurrentMember()` 共享入口收敛（禁止项，须配全量回归）。**（原文存照）** ~~`PmsProductServiceImpl.update` 的事务、`updateSkuStock` 的 `stock >= qty` 守卫（同 T-24 附带的取舍）~~、③ 纯前端没借口：`/sku/update/{pid}` 现在会返回「库存不能小于已锁定数量」这类失败，admin 前端是否把 message 显示出来属统一步验要看的行为。
**阈值已由用户 18:3x 拍板「按推荐的做」追认**：验证码 `60s / 10 次·滚动24h / 5 次失败作废`、`mall.web.max-page-size=100`、`max-batch-ids=200`、后台单次 SKU 上限 `100`。全部键都有 `@Value` 默认值 ⇒ **不发 Nacos 也按默认跑**；要按环境调阈值则属已授权 7 组之外的 Nacos 写入，仍须先问。

## 7. 阶段 0 · BUG-B5 搜索、热搜与上传（五条）—— ✅ 2026-09-21 **23:30~23:46 统一步验第三轮已跑出真实读数**（原 18:3x~18:5x 静态修复，行为判据本轮才落地；下表「验证状态」列的 ⬜ 由本节末的读数块统一兑现）

**条件同 §6**：`deferred-batch-verify`，**零 JVM、零容器**，本节的验证列全部是 ⬜。门禁读数：`mvn -o -pl mall-search,mall-admin,mall-gateway -am compile` 无错；`mvn -o test` **34 条全绿**（18:58，common 6 / **admin 2** / search 10 / portal 16）—— 基线 26→34，其中 **10 条是本轮新增的纯 JVM 判据**（高亮消毒 4、热搜策略 2、上传入参 2、其余为既有）。
🔴 五条里 **两条鉴权定性被推翻**（`T-32` 的「无鉴权」、`T-36` 的「policy 回显 AK」），一条被**改成更重的前置缺陷**（`T-36` 真问题是匿名可上传）。

| # | 二手断言 | 一手定性（读码到行号） | 处置 | 验证状态 |
|---|---|---|---|---|
| T-32 | `importAll` 全量载入内存 OOM **且接口无鉴权** 🔴P1 | OOM **成立**：`EsProductServiceImpl.importAll():50-59` 一条 `SELECT` 全表 + join 两张属性表（行数=商品×属性）+ 一次 `saveAll`。鉴权 **走网关时不成立**：`SaTokenConfig.java:66` 的兜底 `SaRouter.match("/mall-search/**","/mall-demo/**", r -> StpUtil.checkLogin())` 要后台态，会员 token 也过不了；**mall-search 自身零鉴权**（pom 无 sa-token），而 2026-09-20 已实测过「直连 `127.0.0.1:8081` 可读」（§6.5 那次杂散写入的成因），**写侧已于 2026-09-21 实测：直连匿名 `POST /esProduct/delete/26` → `code:200` 且 `_doc/26` 回 `found:false`（真删）**，见本节末 `T-32附带` | 按主键游标分批（先只取 id、再整批按 id 取文档，**不对 join 结果加 LIMIT** 否则会把同一商品的属性列表劈开、后一批覆盖成残缺），批大小 `search.import.batch-size`=200，每批打进度日志。鉴权半边**当时不改代码**，转成统一步验判据并已跑出读数 | ✅ 内存形状已实测（`-Xmx256m` + 4 条批次日志、ES 20 == DB 20）；✅ 直连写侧已实测且**证明确无校验**；🔴 **仍未守**（2026-09-22 复核：`MallSearchApplication` 的 `@Import` 只带了 `RequestParamGuardConfig` + `WebLogAspect`，没有 `InternalAuthConfig` ⇒ D41 那份机制的 search 半边是欠账，接入即第②步） |
| T-36 | OSS/MinIO 上传无校验（路径穿越、policy 回显 AK）🟡P1 | **最重的不是"无校验"而是"匿名可上传"**：网关白名单第 88 行 `- "/mall-admin/minio/upload"`（B2 当轮登记过「白名单 + 未登记资源」双重缺口但没动）。`MinioController.upload():63-72`：objectName = `日期/` + **`getOriginalFilename()` 原样** ⇒ 带 `../` 可写桶内任意路径、同名即覆盖；`contentType` 直接取客户端值 ⇒ 可把 `.html`/`.svg` 存进**公开只读桶**。OSS 那半边 **定性不准**：`OssServiceImpl.policy():76` 回的是 `AccessKeyId`，PostObject 协议本就要求前端带它，`SecretKey` 不出服务端 ⇒ **不是泄露，不改**（照任务单改会改坏上传） | 白名单删掉该条（🔴 **2026-09-21 实测：Nacos 侧从来没有白名单副本 ⇒ 仓库 yml 就是运行时唯一真值，"要同步过去"那句是错的**，取证 `logs/2026-09-21-统一步验-环境与B4.md:75-79`）；上传改「**只看文件头魔数**判 png/jpg/gif/bmp/webp + 服务端生成 `日期/UUID.ext` + contentType 由判定给 + 空文件拒」；`delete(objectName)` 挡 `..` 与绝对路径；两处 `e.printStackTrace()` 改 `LOGGER.error` | ✅ **全部已实测**（2026-09-21 统一步验 Ⓑ，读数在本节末 `T-36` 行）：匿名经网关上传 → `code:401`、`evil.html` → `code:404 只允许上传图片`、`../../evil.png` 未逃逸、`delete objectName=../x/y` → `code:404 objectName 不合法`。🟡 唯一剩余子句 = **admin-web 上传控件回归**（`T-36` 前端半边，归阶段七） |
| T-34 | 高亮未过滤 HTML → 存储型 XSS 🟡P1 | 服务端半边**成立**：`:180` 把含后台录入原文的 `<em>` 片段原样放进 `highlightName`。客户端半边**未证**：`mall-app-web/src/utils/highlight.ts` 只做 `<em>→<span style>` 替换后交给 `<rich-text :nodes>`，各端 rich-text 有标签白名单且不执行 `script`（2026-09-20 只测过样式行为，**没测过恶意载荷**）⇒ 严重性只能表述为「输出面不安全」 | `sanitizeHighlight()`：先 `HtmlUtils.htmlEscape` 全量转义，再只还原 `<em>`/`</em>`。**修法不依赖客户端结论** | ✅ 4 条单测（`EsProductHighlightSanitizeTest`，纯 JVM）：自己的 em 保留、`<script>`/`<img onerror>`/引号被转义、null 保持 null。真机载荷可执行性仍 ⬜ |
| T-33 | 热搜刷榜 🟡P1 | **部分不成立**：`record():55-59` 的 per-(clientIp, word) `setIfAbsent` 已把同一词封顶到每窗口 1 分（D27 交付）。剩余真实风险是①**换一个不同的词**即可绕开（一分钟内可灌任意多个词进全体访客的热榜）②任何形态字符串都能成为展示词 | **不回退 D27**。加：每来源**词数**配额 `max-words-per-window`=20（键 `...:dedup:quota:<ip>`）、`JUNK_KEYWORD` 形态过滤（markup/URL/控制字符）、`blocklist` 黑名单钩子（词表待业务给）。「按会员限频」**做不了**：本服务无 sa-token 依赖也无可信身份头 | ✅ 6 条单测（含**边界断言**：正斜杠不拒，因为「iPhone 15/16」这类正常词会有）。配额与黑名单生效仍 ⬜（要 Redis） |
| T-35 | ES 与 DB 不同步 / 变更类接口用 GET 🟡P2 | 两条都成立但性质不同。🔴 **2026-10-01 批93 复核更正 —— 后一句已过期**：同一 `grep` 现读得 **5 文件命中**（`feign/SearchIndexClient.java`、`feign/SearchIndexFeignConfig.java`、`service/ProductIndexSyncService.java`、`service/impl/ProductIndexSyncServiceImpl.java`、`service/impl/PmsProductServiceImpl.java`）⇒ 走的是本行自己列的 **(b) 单条同步**档 + **D53/D54** 失败账 `pms_es_sync_fail_log`（与 `AGENTS.md` §2 的「批58 更正」同口径）。**（原文存照）** ~~不同步：`grep -rn "esProduct\|importAll\|mall-search" mall-admin/src/main/java` → 零命中，商品增删改完全不通知 ES（D26 的「手工 importAll 重建」就是现状）。~~GET：`EsProductController.java:45` 的 `/delete/{id}` 确实挂 GET | `/delete/{id}` 改 POST（**全仓前端零调用点**：`grep` 两个前端仓只有 `/esProduct/search` 与 `/search/hotwords` 两条读接口）。**同步链路属功能开发不是缺陷修复** —— 补它要先定被调方鉴权形态（Feign 走直连不经网关，等于把敞口从"直连端口"扩到"服务间调用"），已把三档口径（手工/单条同步/MQ 事件）交给用户 | ⬜ 405 形态与 ES 陈旧复现待测；~~同步未做~~ **同步已做**（见左，批93 复核） |

> 🔴 **23:30~23:46 自动化轮实测读数（环境：nacos+redis+mysql+**es**+**minio** 容器 + gateway/search/admin 三个 JVM，mall-search 带 `-Xmx256m`；取证 `logs/2026-09-21-统一步验-B5搜索上传与热搜.md`）**：
> `T-32` ✅ 分批导入：默认 `batch-size=200` 时**一批就到底**（只 1 条进度日志 ⇒ **判据原文「出现多条」在 20 条商品的数据量下不可达**，本轮改用 `-Dsearch.import.batch-size=5` 强制切批）→ **4 条**进度日志 `5/id=30 → 10/35 → 15/40 → 20/45`，`afterId` 单调；`-Xmx256m` 下 **0 次 OOM、0 条 ERROR**；ES 父文档 `count=20` **等于** `SELECT COUNT(*) FROM pms_product WHERE delete_status=0 AND publish_status=1`=20；**属性没被劈开**（DB `pms_product_attribute_value` 行数 vs ES `attrValueList` 长度：26=5/5、**30=6/6（第一批最后一个）**、**31=6/6（第二批第一个）**、45=5/5）。
> `T-32附带` ✅/⚠️ **直连 `:8081` 无 token 写侧确实敞着**：`POST /esProduct/delete/26` → `HTTP 200 + code:200` 且 `GET /pms/_doc/26` 回 **`found:false`**（真删，随后 `POST /esProduct/create/26` 恢复 `found:true`）；**经网关同一批两条都是 `code:401` 且文档未受影响** ⇒ 按拍板②这是**已知未修（内部鉴权排在步验之后独立开轮）**，**不记回归失败**。
> `T-33` ✅ 三条全中：① 25 个不同词只涨 **20**（`zcard 5→25`、榜上 `probez*` 恰好 20 条），配额键 `...:dedup:quota:127.0.0.1` **TTL=58 ≤ 60**；② `<img src=x onerror=alert(1)>` 与 `https://evil.example.com` **都不进榜**、`iPhone 15/16` **进榜**（正斜杠不拒是故意的）+ 正常词 `probebb77` 同窗口进榜做阳性对照；③ 临时把 `search.hotword.blocklist` 配成 `代购,推广`（**用 `--spring.config.additional-location` 指一份 UTF-8 yaml**，避免中文过 shell 被 GBK 改写）后「找代购/代购/推广链接测试」三条都不计分，同窗口对照词计分（`zcard 27→28`）。⚠️ ①②之间的**窗口时序坑**：第一次跑 ② 时三个词全不进榜，是**配额刚被 ① 用满**造成的假阴性，清掉配额键重跑才是真结果。
> `T-34` ✅ 服务端半边：把 26 号商品名改成 `XSSPROBE<script>alert(1)</script>TAIL` → `create/26` 重建 → `GET /esProduct/search?keyword=XSSPROBE` 的 **`highlightName` = `<em>XSSPROBE</em>&lt;script&gt;alert(1)&lt;/script&gt;TAIL`**（唯二裸标签是 `<em>`/`</em>`）。🔴 **本轮新事实**：同一响应体里 **`name` 字段仍是原文带裸 `<script>`**（只有 `highlightName` 消毒）⇒ 前端**只能绑 `highlightName`**；读 `mall-app-web` 侧确实是 `pages/product/list.vue:52-54` 用 `rich-text :nodes="toRichTextNodes(item.highlightName)"`、`utils/highlight.ts` 只把 `<em>` 换成带样式的 `<span>` ⇒ 定性上无风险，但**真机 DOM 不弹窗这条仍未实测**（要 app-web + 浏览器）。**测完已按 `HEX(name)` 逐字节还原**（`E58D8E...3020`）并重建 ES 文档。
> `T-35` ✅ ① `GET /esProduct/delete/26` → **HTTP 405**（照实记是哪一种：405 不是 404，且是 Boot 原生 error body —— mall-search 不扫 `com.dev.mall` 故没有 `CommonResult` 形状，与 `docs/api/search.md` 的「刻意不扩扫描面」一致），**文档未受影响**；② `POST` 同路径 → `code:200` 且 `found:false`（真删）；③ 🔴 **同步缺口按预期复现**：`UPDATE pms_product SET price=3789.00 WHERE id=26` 后 ES 文档与 `search/simple` 返回**仍是 3788.0** ⇒ 未同步是**已移交项**，本轮只复现不修；**随后价格还原 3788.00 并 `create/26` 重新对齐**。
> `T-36` ✅ ②③④⑤ 四条 + ① 回归：② 带后台 token 经网关 `POST /mall-admin/minio/upload` 传真 PNG → `code:200`，对象名是 **`20260921/<服务端 UUID>.png`**（客户端名 `client-filename-DEADBEEF.png` 只出现在回显 `name` 字段，**不进对象键**）；③ `evil.html`（内容 `<script>`）→ `code:404 只允许上传图片（jpg/png/gif/bmp/webp）`；④ multipart filename 给 `../../evil.png` + **合法 PNG 内容** → 落键仍是 `20260921/8a0f…png`、URL 里**无 `..`**，且容器内 `find / -name 'evil*'` **0 命中**（没逃出自己的桶）；⑤ `POST /minio/delete objectName=../x/y` → `code:404 objectName 不合法`；① **回归**：匿名经网关上传（真 multipart）→ `code:401`。⚠️ **判据形态坑**：`/minio/delete` 对不存在的对象也返回 `code:200`（S3 语义）⇒ 「删掉了」不能看响应，要看 `/data/mall` 目录（本轮两个探针对象已删，桶内**只剩 09-19 那两个既有对象**，未动）。
> `B4覆盖` ✅ `pageSize=100000`/`101` 与 `pageNum=0` 全 `code:404`（`pageSize 必须在 1~100 之间` / `pageNum 必须从 1 开始`）、`pageSize=20` 仍 `code:200 list=20` ⇒ `@Import` 的守卫在 mall-search 生效；`POST /delete/batch?ids=` 逗号 201 个 → `code:404 单次批量操作最多 200 条`，**3 个不存在的 id** 穿过守卫（`code:200`）且 ES 文档数**仍是 20**（阳性对照：没误删真数据）。
> 🔴 **本批唯一未证的子句**：`T-34` 的「H5 端 DOM 无 script 节点」与 `T-36` 的「admin-web 上传控件回归」都要前端在跑，本轮按批次最小集没起 ⇒ 留在 Ⓒ 之后与前端阶段七 §12 手工清单一起收。**测试残留已全部清掉**：热搜榜回 5 条基线（分数与开跑前一致）、探针对象删除、商品 26 的名称/价格与 ES 均逐字节还原。
> 🔴 **2026-09-22 17:3x 第②步收口 —— `T-32` 的鉴权半边不再是"已知未修"**：四个 ES 写端点已挪到 `/internal/esProduct` 前缀并被 `InternalAuthInterceptor` 覆盖。直连三档（无凭据**真 HTTP 401**「缺少内部凭据」/ 错值 401「内部凭据无效」/ 对值进到业务层 `code:200`）+ 老路径四条直连真 404 + 🔴 阳性对照 `GET /esProduct/search/simple` → `code:200 total=20`（证明 401/404 不是"服务连不上"）+ 纵深：经网关带对凭据仍 `code:401 暂未登录`，且这两次没让 search 侧计数上涨（`internal.auth.fail` 停在 2.0，两条互印）。老敞口的改前一手读数就是本节 `T-32附带`（匿名真删掉过 26 号文档）。取证 `logs/2026-09-22-Q10后第2步-search写侧内部凭据守卫.md`。
> 门禁：本轮**零代码改动**，`mvn -o test` 仍 **43 条全绿**（common 15 / admin 2 / search 10 / portal 16，BUILD SUCCESS）；环境按 runbook §3.1 **全停**。

**顺带修掉的一条 B4 结论错误**：B4 把入参拦截器的覆盖面写成「admin + portal，mall-search 不吃」。本轮要给 `/search/simple?pageSize=` 与 `/delete/batch?ids=` 加上界，所以必须纠正而不是留错：`MallSearchApplication` 加 `@Import(RequestParamGuardConfig.class)`，并同步改回 `docs/architecture.md`、`docs/api/member-order.md` §5.4、`docs/decisions.md` D33 三处措辞。**没有选「扩 mall-search 的扫描包」** —— 那会连带把 mall-common 的其它自动配置一起吃进来。

## 8. 阶段 0 · BUG-B6 日志与观测（四条）—— ✅ 2026-09-21 18:5x~19:1x 静态修复 → **2026-09-22 00:0x 统一步验 Ⓒ 已跑出行为读数**（阶段 0 最后一批；`T-40附带` **当时判据不通过** ⇒ 净新增 `T-43`，🔴 **同日 03:5x 已修并实测，见本节末 §9 与 `docs/decisions.md:265` —— 现在读到「不通过」只描述 00:0x 那一次读数，不是现状**；`T-38` 覆盖面缺口 ⇒ `T-44`，都在 §9）

**条件同 §6/§7**：零 JVM、零容器。门禁读数：`mvn -o -pl mall-common,mall-portal,mall-admin -am compile` 无错；`mvn -o test` **40 条全绿**（19:14，common 12 / admin 2 / search 10 / portal 16），基线 34→40。取证与自纠全文见 `logs/2026-09-21-BUG-B6-日志与观测-静态修复.md`。

| # | 断言 | 一手定性 | 处置 | 验证状态 |
|---|---|---|---|---|
| T-38 | 请求参数与响应体全量入日志（**明文密码/验证码/token 落盘**）🔴P1 | **成立，且确证"落盘"**：`WebLogAspect:74-75`（改前）把 `@RequestBody`/`@RequestParam` 与整个响应体放进 `WebLog`，`:87` 以 INFO 写出；`logback-spring.xml` 的 `FILE_DEBUG`/`FILE_ERROR` 滚动写文件且 root level 是 DEBUG ⇒ 不是只在 stdout。命中面：`/sso/login` 的 `password`、`/sso/getAuthCode` 的 `telephone`（dev 开回显时还有验证码）、`/sso/login` 响应的 `token`/`tokenHead`、支付宝回调的 `sign` | 新 `WebLogSanitizer`：敏感键 **精确表 + 子串表**双闸 → `******`；递归且**返回新树**（不改响应对象）；字符串统一截断（`max-value-chars`=2000）。✅ 6 条纯 JVM 单测钉住（含「`code` 不误遮」「原对象不被改」两条反向断言） | ✅ **已实测（🔴 **2026-10-01 批95 真日志实测**）**：起 portal、发一发 `POST /sso/login`（口令故意用 `T38ProbePw123`）⇒ 当天 `mall-portal` 日志里 **口令 0 命中**；用户名按设计保留（2 行）。**（原待办存照）** ~~⬜ 需真日志文件 grep 断言（清单 B6）~~ |
| T-37 | `getRemoteUser()` 记 IP 恒为 null 🟡P1 | **成立（读码）**：那是容器级认证主体名，本仓鉴权是 Sa-Token 应用态，容器层无 Principal | `resolveClientIp(request, trustForwardedFor)`：默认 `getRemoteAddr()`；`X-Forwarded-For` 仅在显式 `mall.log.trust-forwarded-for=true` 时取第一跳（D27 同一条教训） | ✅ **已实测（🔴 **2026-10-01 批95 真日志实测**）**：真容器日志行的 `"ip"` = **`0:0:0:0:0:0:0:1`**（IPv6 回环），**不是 null**。**（原待办存照）** ~~🟡 单测只证到 mock 层（`assertNull(getRemoteUser())`）；真容器形态待统一步验看日志行~~ |
| T-39 | 切面漏掉秒杀 Controller 💭P3 | **成立**：切点要求 `.controller.` 那一段，而秒杀在 `com.dev.mall.portal.seckill`。**净新增发现**：同包有 `SeckillCancelReceiver`(`@RabbitListener`) 与 `SeckillPreheatTask`(`@Scheduled`) ⇒ 若只把切点放宽成 `seckill.*.*(..)`，非 HTTP 线程会进 `doAround` 并在 `attributes.getRequest()` 上 **NPE**（改前对该假设无任何判空） | 切点只补 `seckill.*Controller.*` **+** 同时加 `RequestContextHolder == null` 守卫（前者防今天、后者防明天）；删掉两个空方法体的 `@Before`/`@AfterReturning` | ✅ **已实测（🔴 **2026-10-01 批95 真日志实测**）**：`GET :8085/seckill/sessions` 在当天日志里**有 `WebLogAspect` 行**（`"url":"http://localhost:8085/seckill/sessions"`）。**（原待办存照）** ~~⬜ 待统一步验看秒杀接口是否出现在日志里~~ |
| T-40 | 兜底缺 `NotLoginException` **与未知异常** 🟡P2 | 前半成立（B3 已实测直连 `:8085` 未登录是裸 500）。后半**有意不做** | 只补前半：portal/admin 各一个 `@ControllerAdvice @Order(0)`（sa-token 不在 mall-common 依赖里，公共 advice 写不了；common 的那个无 `@Order`=LOWEST 故必须显式排序）把 `NotLoginException`→`code:401`、`NotPermissionException`→`code:403`。**不加 `Exception` catch-all**：它会把 `NoResourceFoundException`/`HttpRequestMethodNotSupportedException` 接成 `HTTP 200 + code:500` ⇒ **直接推翻 B1 已实测的「门控关掉时 HTTP 404」**，而 Boot 3 默认 error body 不含异常信息（`server.error.include-message=never`，此条为配置事实、未在本仓实测）⇒ 真 500 时**用户与日志都拿不到原因** ⇒ 改为**逐类登记**（D39）：mall-common 另加 `@Order(100)` 的 `DataAccessResourceFailureException`/`RedisConnectionFailureException`/`ResourceAccessException` → 固定文案「服务暂时不可用」（**不回显 `e.getMessage()`**，那条里就是连接串）+ `LOGGER.error` 全栈；✅ 3 条单测钉住（含「文案不含 `jdbc`/内网 IP/`password`」与「`ApiException` 形态未被改坏」两条反向断言）。**仍不加 catch-all**（理由同上，404/405 语义要留） | ✅ **未登录形态已实测（批95）**：直连 `POST :8085/seckill/pass` 无票 ⇒ **HTTP 200 + `{"code":401,"message":"暂未登录或token已经过期"}`**（批88 同口径）；**依赖失败形态**见上方 `T-43` 行（停 `mall-redis` ⇒ `200 + code:500 服务暂时不可用`，已实测）。catch-all 的决定已收敛为「逐类登记」。**（原待办存照）** ~~⬜ 未登录形态与依赖失败形态均需实测~~ |

**断网面（不掩饰）**：脱敏表是**穷举式**的，新增一个叫 `passCode` 的字段就会漏网 ⇒ 更稳的形状是给凭据字段加注解（`@SensitiveField`）或规定「凭据只进专用 DTO」——**该形状已于 2026-09-24 批19 剩余半边落地**（提交 `007cc2b`，`mall-common/src/main/java/com/dev/mall/common/log/SensitiveField.java` + `WebLogSanitizer.annotatedSensitiveKeys()` + `WebLogAspect.java:157-161`），本句的「本批未做」已过期。🔴 **两点照实**：① 注解与穷举表**并存不是替代**，Map 载荷那一档仍只能靠键名；② 当前 8 处标注的字段名（`password` ×6、`accessKeyId`、`signature`）**本来就全在内置表里**（`grep -rn -A2 "^    @SensitiveField" --include=*.java .`）⇒ 本半边今天**没有扩大覆盖面**，它买到的是「下一个新凭据字段不必再改表」这条性质，增益要等下一个字段名才兑现。`mall-search` 至今**没有请求日志切面**（只扫自己的包），开不开属日志策略，交用户。**2026-09-21 统一步验轮的更正**：mall-search 已在 B5 用 `@Import` 接上切面（⑦ 拍板=开日志关响应体），该句过期；B6 六条判据仍 ⬜（只测到「未登录转 `HTTP 200 + code:401`」这一半，且是靠 ③ 的清会话顺带证到的）。

## 9. 统一步验轮净新增（不在原 40 项任务单里）

> ✅ **2026-09-22 03:3x~04:0x（用户 03:1x 改口径「执行判断，直接做」之后）三条一并收口**：`T-43`（依赖兜底超时族，实测转 `200+code:500`）、`T-44`（按 URI 遮 `data`，实测明文验证码不再落盘）、**`T-45`**（跨零点场次次日凌晨判 `NOT_STARTED`：`SeckillWindow.startAt` 在 `end<start` 且 `now` 落在 `[00:00,end]` 时把开场时刻回退一天；3 条 JVM 单测 + IT 那条断言从「钉住缺陷」翻成「验收」）。🔴 同时**更正本轮上一版写下的一条结论**：「停容器后接口 20~60 秒才自愈」不成立 —— 实测 `docker start mall-redis` 后 12s 即 `code:200 获取验证码成功`，中间几次 500 是 **60s 发送频控**（T-26 的规则）不是没恢复；另外「裸 500」的两种形态都实测到了：**长连接在场时是 `QueryTimeoutException`（超时）、JVM 刚起时是 `RedisConnectionFailureException`（拒连）**，所以只补前者会漏、只列后者也会漏 ⇒ 两条都在清单里才成立。

| 项 | 定性与一手读数 | 状态 |
|---|---|---|
| `T-42` 后台商品更新的「先删后插」会静默删除未列出的子表行 | `PmsProductServiceImpl.update()`（🔴 批15 改判：接口上一直有 `@Transactional`，见本行修法列）对 `skuStockList` / `productAttributeValueList` / `fullReductionList` / `ladderList` 逐个 handler 都是「按 `productId` 先 delete 再按 payload insert」⇒ **调用方只提交部分行 = 删掉其余行，而响应仍是 `code:200 操作成功`**。一手证据（2026-09-21 21:3x 本轮亲手触发）：`POST :8201/mall-admin/product/update/27` 带 `{id,brandId,stock,skuStockList:[sku101]}` → 回读 `select group_concat(id) from pms_sku_stock where product_id=27` = **`101`**（98/99/100 消失）、属性值 5→**0**、满减 1→**0**、阶梯 2→**0**、`pms_sku_stock` 全表 96→**93** | ✅ **批15 已修第一步（18:54~20:1x 实测）**：六类关系表改成"没提交这一类就整类不碰"（`null` 与 `[]` 分档，因为前端送的是全量对象、清空表达成 `[]`、删一行表达成 `splice`，见 `ProductAttrDetail.vue:448-455`；🔴 2026-10-19 现读：**改前位置已不可寻**，现行 splice 在 `:471`/`:479`），SKU 那支另去掉"未提交的行全部 delete"；判据 = `ProductUpdateGuardIT` 四条（真 MySQL + MockMvc 真打接口），变异 M2/M3/M4 各咬一条。🔴 **本行原写"update() 无 @Transactional"是错的**：接口 `PmsProductService.update():31` 自 748bde5 就有它（M1 只摘实现类那行 ⇒ 四条全绿；M6 两份同时摘 ⇒ 回滚判据红）⇒ 与 `T-04` 同一族：**"实现类上没有"≠"没有事务"**。行为收窄一条待你拍：后台删单个规格不再删 SKU（口径见 D51 与本批日志 §7）。旧稿的判据与两种修法在 `plan/automation-queue.md` 的 `BUG-T-42` 项与 `error/2026-09-21-统一步验轮-数据损坏与两条启动阻塞.md` §3.1）。**数据已按 `document/sql/mall.sql` 原文字节级恢复并回读核对**（含 98 的 `stock=85` 保留损坏前值、`lock_stock=-24/-8` 两条证据行未动）。与 B4 的 `T-31`（跨商品改写、`validateSkuStockUpdate`）同族但**不是同一件事**：B4 收的是"改写别人的行"，这条是"删掉没提交的行"。⚠️ **2026-10-07 更正（跨仓注释同步）**：本行里"删一行表达成 `splice`，见 `ProductAttrDetail.vue:448-455`"与"行为收窄一条待你拍：后台删单个规格不再删 SKU"**都已过期** —— 后者由本仓批22 交付显式端点 `DELETE /sku/delete/{pid}/{skuId}`（与内部口共用同一段守卫，见 D52），前端逐行点名调它（`src/views/pms/product/components/ProductAttrDetail.vue:475`）⇒ 后台"删某一行规格"的能力已恢复，且"少提交一行"仍不等于删一行 |
| `T-43` 依赖失败兜底**实测不通过**（裸 HTTP 500）🔴P1 | 停 `mall-redis` 后 `GET :8085/sso/getAuthCode` 与 `POST /sso/login` 都是 **`HTTP 500` + Boot 原生 error body**（`{"timestamp":…, "status":500}`），而判据要求 `HTTP 200 + code:500 服务暂时不可用，请稍后重试` ⇒ 不成立。一手根因：`GlobalExceptionHandler:43-44` 的清单是 `{DataAccessResourceFailureException, RedisConnectionFailureException, ResourceAccessException}`，实际抛的是 **`io.lettuce.core.RedisCommandTimeoutException`**（今天 error 日志 4 次，逐次对应我的 4 个请求）—— `docker stop` 让端口黑洞而非 RST ⇒ 表现为超时不是拒连。**日志侧半边是过的**（完整栈在 `%TEMP%\logs\error\mall-portal-*.log`），响应体也没泄内部信息。另记：容器 `docker start` 后 `PONG` 立刻正常但接口仍 500 约 20~60 秒（Lettuce 自愈非瞬时） | ✅ **04:0x 已修并实测（走 c 方案：加 `TransientDataAccessResourceException`，不加 catch-all）**；停 `mall-redis` 后 `GET /sso/getAuthCode` 与 `POST /sso/login` 都变回 **`HTTP 200 + code:500 服务暂时不可用，请稍后重试`**（改前是裸 500 + Boot body）；纯 DB 的 `GET /seckill/sessions` 仍 `code:200`；advice 自己打了 `外部依赖不可用 type=...`；46→50 条单测里两条钉住「超时族被接、坏 SQL/完整性异常不被接」。取证 `logs/2026-09-22-Q5集成测试f-三件缺陷收口.md` §2 |
| `T-44` 验证码与手机号明文落盘 🟡P2 | `getAuthCode` 那行是 `"parameter":{"telephone":"19900002222"},"result":{…,"data":"555615"}` ⇒ 手机号 + 当次有效验证码同行；`WebLogSanitizer` 按**字段名**脱敏，而验证码是响应 `data` 上的**裸字符串** ⇒ 无名可配。放大条件：`application-dev.yml:15` 的 `auth-code-echo: true`（基线 false） ⇒ dev 里能读日志的人可直接走完 `/sso/updatePassword` | ✅ **03:5x 已修并实测（按 URI 追加遮 `data`，不动默认表）**；`GET /sso/getAuthCode?telephone=19900004444` 后今天那行日志变成 `"parameter":{"telephone":"19900004444"},"result":{"code":200,"message":"获取验证码成功","data":"******"}}` ⇒ **验证码不再落盘**（响应体仍回显，dev 流程不受影响）；其它接口的 `data` 不被遮（单测两条钉住正反例）。🔴 **09-25 批29 第三步把根因摘了**：`mall.member.auth-code-echo` 这个开关键已从代码与两份 yml 中删除，`/sso/getAuthCode` 的响应体不再带凭据（判据 = `AuthCodeSceneIT` 断「响应体里不许出现 6 位数字」+ 通道确实收到码），按 URI 遮 `data` 那条规则转为**纵深防御**（详见 `docs/api/member-order.md` §5.1/§5.10 与 D55）。🔴 **2026-10-01 批95 真日志实测**：发一发 `GET /sso/getAuthCode?telephone=19900004567` ⇒ 响应体 `{"code":200,"message":"验证码已发送至该手机号"}`（**无 `data`**），当天日志那行的 `result` **同样无 `data`** ⇒ 验证码既不在响应体、也不在盘上；手机号 `telephone` 按设计仍留（2 行）。 |
| `dev` 端点丢掉 service 返回值 | `OmsPortalOrderDevOpsController:41-44` 的 `cancelTimeOutOrder` 曾恒 `CommonResult.success(null)`，而 B4 已把 service 改成返回「真关掉几条」⇒ 队列里"返回值不把该单计入"这条判据**不可观测**（当时改用 DB `status` 读数替代，`T-25` 仍 ✅） | ✅ **2026-09-23 批4 已修并进网**：控制器改为 `Integer count = portalOrderService.cancelTimeOutOrder(); return CommonResult.success(count, "已取消超时订单 " + count + " 单");`（与 `OrderTimeOutCancelTask:25` 同源，服务层签名 `OmsPortalOrderService.java:43` 本来就是 `Integer`，**没有动服务层**）。零容器单测 `OmsPortalOrderDevOpsControllerTest` 两条钉住：mock 返回 3 ⇒ `data=3`；**阳性对照 = mock 返回 0 也必须回传数字 `0` 而不是 null**（null 是「没执行/不可观测」，0 是「执行了且一单没关」，对调用方是两件事）。门禁 81→84 的那三条增量里占两条；⚠️ **端到端 HTTP 半边未实测**（要起 portal 且开 `mall.order.dev-endpoints.enabled`，本批是 C 档零 JVM），断的是控制器不把服务层返回值扔掉这一格 |
| mall-common 的 servlet 专用 bean 打死反应式网关 | 两处（`WebLogAspect.resolveClientIp(HttpServletRequest,boolean)` = B6 新增、`RequestParamGuardInterceptor` = B4 新增）在装配期被 `getDeclaredMethods()` 急切解析签名 → `NoClassDefFoundError: jakarta/servlet/http/HttpServletRequest`，**`-am compile` 与纯单测都测不出来** | ✅ 已修并实测（两处 `@ConditionalOnWebApplication(SERVLET)`；网关 12.009s / 14.242s 两次启动成功）。纪律已写进 `docs/operations/runbook.md` §3.2 |

## 10. 「出钱与评价」两条链的资损/伪造面台账（Q8 · 2026-09-22 10:0x 按读码补齐）

> 与 §3（B1 九条）、§6（B4）不重复：本节只管**退款发起权、评价可伪造性**这两类，逐条给「已防 / 未防 / 未验」判定与一手落点。
> 本轮**零运行态**（没起服务、没发一条 HTTP/SQL）⇒ 判定分两档：✅ 已进回归网（有 JVM 断言）与 ✅ 代码防（读码 + 既往黑盒），二者在「证据形态」列里分开写。

| 面 | 一手落点 | 判定 | 证据形态 |
|---|---|---|---|
| 重复支付回调导致二次扣库存 | `PortalPaymentDao.xml:4-12,14-22`（`AND status=0 AND delete_status=0`）+ `PaymentIdempotentGuard.java:22-24` + `OmsPortalOrderServiceImpl.java:272-286` | ✅ **已防** | **已进网**：`PaymentCallbackIT` 3 条（顺序/并发/超时扫描不扫已付），`docs/testing.md` §18 |
| 回调伪造（别的 app/卖家/金额的报文给本仓订单落账） | `AlipayCallbackVerifier.java:14-24,28-59`（7 个 `Verdict`）+ 验签在调用方 `AlipayServiceImpl.java:84-88` | ✅ **已防（金额用 `compareTo`）** | 读码 + §6 阶段三黑盒读数；🔴 **真实通道分支未验**（无沙箱密钥），见 `docs/api/payment-refund.md` §5 |
| 退款金额由前端控制 | `AlipayRefundServiceImpl.java:66-70`（取 `returnAmount` 且**超过订单实付即拒**）+ `PortalPaymentDao.xml:39-53`（金额与商品名一律从申请单/订单一侧读） | ✅ **已防（服务端封顶）** | 读码 + 阶段三「伪造 `memberUsername/orderSn/productPrice` 全被服务端真值覆盖」黑盒读数（§12 阶段三段） |
| 同一笔退货申请触发两次退款（换幂等键） | `AlipayRefundServiceImpl.java:41-46`（`RF{applyId}-1` 固定号）+ `PortalPaymentDao.xml:24-31`（`WHERE ... AND refund_trade_no IS NULL`） | ✅ **已防** | 读码：先落号再调通道 ⇒ 崩溃重跑不换号；已成功则短路 `:63-65` |
| 退款状态回写没有 CAS | `PortalPaymentDao.xml:33-37`（`updateRefundStatus` 无条件按 id 更新） | 🟡 **现状·未防**（窗口很小：幂等键一次性 + 已成功短路在前） | 只有代码证据；**未实测并发回写**。定性：不作为缺陷挂账，但列进「若做 Q9 后台化要一起收」的清单 |
| 退款**发起权在 C 端会员手上** | C 端 `POST /mall-portal/returnApply/{id}/refund` **已删除**；改为后台 `POST /mall-admin/returnApply/{id}/refund` → 内部接口 `/internal/returnApply/{id}/refund` + `X-Mall-Internal-Token` 守卫（缺凭据回**真 HTTP 401**）；归属门同步删除 | ✅ **已真跑实测**（2026-09-22 13:4x：直连三档 = 无凭据真 401 / 错值真 401 / 对值进到业务层；后台正向 `code:500 通道未开启`；未登录 `code:401`；C 端旧路径真 404；经网关带对凭据仍 `401 暂未登录`。读数以 `apply id=4` 为夹具，跑完回读三个退款列仍 NULL） | 队列 **Q9**：三条真跑判据在 Q9-c（起 portal + admin 两个 JVM），机制与"只做一套"的约束见 D41/D42 |
| 伪造评价人（冒充他人昵称/头像/会员身份） | `OmsPortalCommentServiceImpl.java:47-65`（`memberId`/`memberNickName`/`memberIcon`/`productName`/`productAttribute` 全服务端覆盖）+ `CommentCreateParam.java:12-15`（入参只有 4 个字段） | ✅ **已防** | 读码 + 阶段二黑盒读数（总计划 §12 阶段二段） |
| 越权评价他人订单项 / 评价未支付订单 | `OmsPortalCommentServiceImpl.java:43-46`（`selectOrderItemForComment(orderItemId, member.getId())` 为 null 即拒，归属与支付态一条 SQL 内判完） | ✅ **已防** | 读码 + 阶段二黑盒（不存在订单项被拦） |
| 同一订单项重复评价 | `:66-70`（`DuplicateKeyException` → 友好文案）+ `document/sql/upgrade-comment.sql:11`（**`uk_order_item` 唯一键**才是真闸门） | ✅ **已防（并发安全）** | 读码；⚠️ **未进回归网**（`docs/testing.md` §5 的网外清单里含评价域） |
| 评价正文的注入/长度面 | `CommentCreateParam.java:30-31` 只见 `content` 为裸 `String`（**无 `@Size`/无敏感词**），展示侧 `list` 直接回原文 | ⚠️ **未验** | 需要判两件事：① C 端渲染是否用 `<text>`（若是则 Vue 转义，风险只在富文本渲染处）；② 后台列表用 Element 表格默认转义 ⇒ 需要一次真机/真页验证，归**阶段七 §12** |
| 匿名读评价的可见性 | `OmsPortalCommentServiceImpl.java:78`（只出 `show_status=1`）+ 网关白名单 `mall-gateway/src/main/resources/application.yml:82`（**只放 `comment/list/**`**，`create` 仍需登录） | ✅ **已防** | 读码 + 阶段二黑盒（下架后匿名列表归零） |
| 后台「隐藏菜单」被当成鉴权 | 前端匹配规则 `mall-admin-web/src/stores/permission.ts:8-12,41-42,73-81` + 挂载 `src/router/guard.ts:20-27`；后端权限层只覆盖登记过的路径（`mall-gateway/.../SaTokenConfig.java:37-41,69-80`，注释：165 条路径只登记 31 条资源） | 🔴 **未防（前端隐藏≠接口保护）** | 读码 + `docs/frontend/admin.md` §3；收紧开关 `mall.auth.deny-admin-path-without-rule` 默认 false，属已移交的 **`T-13`** 口径，本轮不动 |
| ES 索引的写侧（能整库删索引、能重写任意商品文档） | **改前**：四个 POST 写端点挂在 `/esProduct` 前缀下，而 mall-search 只扫自己的包 ⇒ mall-common 的 `InternalAuthConfig` 对它不生效，直连 `:8081` 零校验（09-21 实测 `POST /esProduct/delete/26` → `code:200` 且 `_doc/26` 回 `found:false`，见 §6 末 `T-32附带`）。**改后**：写端点整体挪进 `EsProductInternalController`（类级 `/internal/esProduct` `:34`，四方法 `:40/:49/:57/:65`）+ `@Import(InternalAuthConfig.class)` ⇒ 落在 `InternalAuthInterceptor.PATH_PATTERN`（`/internal/**`）覆盖面内 | ✅ **已防并实测**（2026-09-22 17:3x）：直连无凭据 → **真 HTTP 401**「缺少内部凭据」、错值 → 401「内部凭据无效」、对值进到业务层 `code:200`；老路径四条直连全真 404；经网关带对凭据仍 `code:401 暂未登录`（凭据≠登录态）；`internal.auth.fail` COUNT=2.0 且 tag 只有 `reason`；search 侧 fail-loud 单独验过 | 判据脚本 `.qoder-tmp/step2_judgments.py` 与 `step2_depth.py`，读数全在 `logs/2026-09-22-Q10后第2步-search写侧内部凭据守卫.md` |

## 11. M1② 评价图片上传通道的端到端读数（2026-09-23 02:1x，四发全中）

> 起 `mall-nacos/mall-mysql/mall-redis/mall-minio` + `mall-admin`/`mall-gateway` JVM（PID 由端口反查、与日志里的 PID 一致才杀），
> 打完按 runbook §3 停净（端口读数 0）。**全部走网关**：`POST http://localhost:8201/mall-admin/minio/upload`，`-F file=@<夹具>`。

| # | 判据 | 读数 | 判定 |
|---|---|---|---|
| 1 | **匿名上传必须被拒**（`T-36` 把 `minio/upload` 从网关白名单摘掉的后果） | `http=200` + body `code=401`，message「暂未登录或token已经过期」 | ✅ 已防（端到端首次实测，此前只有配置读码证据） |
| 2 | 带后台 token + 真 PNG ⇒ 能传 | `http=200` + `code=200`，`data.url = http://localhost:9000/mall/20260923/cce44ad0…​.png`、`name=t1.png` | ✅ 通路正常（这是判据 3 的**阳性对照**：没有它，判据 3 的"被拒"可能只是链路坏了） |
| 3 | 内容是 HTML 但**名字伪装成 .png** ⇒ 必须被拒 | `http=200` + `code=404`（`validateFailed`），message「只允许上传图片（jpg/png/gif/bmp/webp）」 | ✅ 已防，且落点是 `MinioController.java:50-58` 的**读文件头 12 字节**（不看客户端给的 `contentType`，也不看文件名） |
| 4 | 内容是真 PNG 但名字叫 `.txt` ⇒ 应通过 | `http=200` + `code=200`，对象名仍是服务端生成的 `….png`（`name=t3.txt`） | ✅ 与 3 合起来证明"按文件头判、按服务端生成名存"，两半缺一不可 |

🔴 判据 2 顺带把 §8（runbook）那条纠偏**从读码升级为实测**：入库的 `pic` 确实是**绝对但 host 指向本机**的 `http://localhost:9000/...` ⇒ 换设备/换机器必图裂。修法与授权需求见 `docs/operations/runbook.md` §8。
⚠️ 未防/未做：桶是**公开只读**（`MinioController.java:70-77` 建桶时设 policy），所以任何被成功上传的对象都可被知道 URL 的人读取 —— 这是既定取舍（商品图对外可见），登记不改。

## 12. M-REG 网外③ 网关侧端到端读数（2026-09-23 03:0x~03:1x，三条判据 + 推翻一条上批结论）

> 起 `mall-nacos/mall-redis/mall-mysql/mall-rabbitmq` + `sentinel-dashboard` 五台容器 + `mall-portal`(PID 9120→23976)/`mall-gateway`(PID 24876→13704) 两枚 JVM，另起 `mall-app-web` 的 `npm run dev:h5`(PID 13768) 只为拿页面 DOM 读数。
> 全部判据跑完即按 runbook §3.1 停净：**端口 `LISTENING` 读数 0、`docker ps` 里 `mall-*`/`sentinel*` 计数 0、引擎未动、别人容器未动**。规则不需要还原（D17：只活在被停掉的 JVM 里）。

| # | 判据 | 读数 | 判定 |
|---|---|---|---|
| 1 | **真 HTTP 429 能透传到消费者**（`count=1,grade=1` 打在 `/seckill/sessions`） | 直连 `:8085` 8 路瞬时并发 = `5×200 + 3×429`；经网关 `:8201/mall-portal/…` 8 路 = `7×200 + 1×429`；**同一秒内串行 6 发 = `6×429`**；`count=0` 时经网关单发 = `http=429` | ✅ 限流在网关这条路上成立。**但 QPS 规则在瞬时并发下是近似的**（多线程读到同一份 pass 快照）⇒ 「N 路并发恰好 M 单」这类断言不许拿它当证据，已把这条写进 `docs/backend/observability.md` §3 表格的更正行 |
| 2 | **网关匿名 401 拦截的响应形态** | `GET :8201/mall-admin/product/list?pageNum=1&pageSize=2`（无 token）→ `http=200` + `content-type: application/json; charset=utf-8` + body `{"code":401,"message":"暂未登录或token已经过期"}` | ✅ 本仓失败体形状（HTTP 码不携带信息，body `code` 才是判据），网关侧与业务侧同形 |
| 3 | **CORS 来源白名单仍然成立**（`mall.cors.allowed-origin-patterns`，§2 表 T-12 那行） | 带 `Origin: http://evil.example` → **`http=403`**、响应头里**没有任何 `Access-Control-Allow-*`**；🔴 **阳性对照**：带 `Origin: http://localhost:5174` → `http=200` + `ACAO=http://localhost:5174` + `ACAC=true` | ✅ 非白名单源被拒、白名单源照常回显 ⇒ §2 那行「已防（2026-09-21 实测）」**不是陈旧结论，09-23 复核仍成立**；缺了对照就无法区分「被白名单挡」和「链路坏了」 |
| 4 | **前端 429 分支在真页面上出得来 toast**（M1① 的最后一格） | H5 页 `http://localhost:5174/#/pages/seckill/index`（`VITE_API_BASE_URL` 指网关）在规则 `count=0` 下加载 ⇒ DOM 里唯一命中节点 `<p class="uni-simple-toast__text">人太多了，稍后再试</p>`，父链 `DIV.uni-sample-toast < UNI-TOAST.uni-fade-…`；页面同时停在「秒杀会场 / 加载中…」（`sessions` 为空数组，`http.ts` 已 `reject`） | ✅ 文案与 `mall-app-web/src/utils/http.ts:117-124` 的 `res.statusCode === 429` 分支逐字相同，且 `grep -rn "人太多了" src/` 三处命中里只有这一处会渲染成 `uni-sample-toast`（`src/apis/ai.ts:114` 是 AI 的 `statusError` 字符串、`src/pages/seckill/index.vue:273` 是按钮态文案）⇒ **归属唯一，不是别处来的文本** |

⚠️ **判据 4 只到「toast 出现」这一格**：它的**自动消失没验** —— 采样时 `document.visibilityState = 'hidden'`（内置浏览器面板没开），本机已知这会节流页面定时器（`logs/2026-09-22-AI前端FA0-契约与传输探针.md` 量过 15s→34.6s），`uni.showToast` 的 hide 计时器随之不跑 ⇒ 属**环境造成的未验**，不是代码缺陷；开面板后按同一姿势可直接看到淡出。

🔴 **推翻上批（09-23 02:1x）那条「环境问题」**：那批用 `curl :8719/setRules … rule=<json>` 下发、拿到 `success` 但 `getRules` 读回 `[]`，据此把 M1① 判成「卡在 dashboard↔客户端注册链路」并转 blocked。本轮同一条链一次通过，真因是**参数名叫 `data` 不叫 `rule`**（`ModifyRulesCommandHandler` 的 `@CommandMapping` desc 原文可查，取证姿势见 `docs/backend/observability.md` §3.3），而 `setRules` 对**非法 JSON 与缺参数都回 `success`** ⇒ 「返回 success」这句话当时不该被当成判据。dashboard 的 `machines.json` 注册链路本轮**仍未取到读数**（`/auth/login` 用 JSON 体被拒 `-1 Invalid username or password`，`observability.md` §3.2 早就写着要用 form），登记在 `error/2026-09-23-批1网关侧-setRules参数名与dashboard注册链路.md`。

## 13. M-REG 批3：BUG-B2 五条改码判据进回归网（2026-09-23 05:0x~05:2x，**零容器**）

> 状态头那条「B2 的权限层守卫在 admin 侧 ⇒ 要先给 admin 建 Testcontainers 基建」的接缝判断**按实测改写**：
> T-09/T-10/T-11/T-12 四条的改动点全在 `mall-gateway`（`SaTokenConfig.java`、`component/StpInterfaceImpl.java`、`GlobalCorsConfig.java`），
> 只有 T-14 在 admin（`UmsResourceServiceImpl.java:78-94`）。而网关那三条是 **Reactor `WebFilter`**，
> `SaReactorFilter.filter()` 第一行自己把 exchange 写进 Sa-Token 上下文 ⇒ **用 `MockServerWebExchange` 直接驱动真过滤器即可**，
> 既不需要 portal 同形断言、也不需要给 admin 建容器：本批 Docker 引擎在跑但**一个容器都没起**，业务 JVM 零起。
> 规则表按 `docs/testing.md` §8 的建议自建 1 条已登记资源（不读共享 Redis 那 31 条），依赖异常用假 `RedisTemplate` 造（§8 第三条建议），没停过任何共享容器。

| # | 判据 | 落点（测试方法） | 读数 | 判定 |
|---|---|---|---|---|
| 1 | T-09 定性：**登录层对每个后台前缀都强制** | `GatewayAuthFilterTest#registeredAdminPathStillRequiresLogin` | 无 token 打已登记路径 → 业务链未执行 + body `"code":401` | ✅ 把「fail-open」的旧表述钉成「权限层只对已登记路径生效，但登录层不漏」 |
| 2 | T-09 现状基线：deny 开关**关闭**时未登记路径放行 | `#unregisteredPathPassesWhileDenySwitchIsOff` | `/mall-admin/comment/list`（规则表里没有）+ 有权限的会员态 → 进业务链 | ✅ 与拍板口径②同形：这是**已知未修面**，不许记成回归失败 |
| 3 | T-09 修法：开关**打开**后未登记路径 403，且不误伤已登记路径 | `#unregisteredPathIsDeniedOnceSwitchIsOn` | 同一条路径 → `"code":403` 且不进业务；阳性对照：已登记 + 有权限仍进业务 | ✅ 开关两侧都有断言，翻开关不会无人看守 |
| 4 | T-10：会话缺 `adminInfo` 走 403 不是 NPE→500 | `#missingSessionUserInfoFallsBackToForbiddenNotNpe` | 反证：`"code":403` 且 body 不含 `"code":500`；阳性对照：给同一 token 补上权限码后同一路径进业务 | ✅ 原判据的「未实测」标记作废（见 §4 诚实清单） |
| 5 | T-11：鉴权链里的依赖异常不外泄 | `#dependencyFailureLeaksNothingAndTypedBranchesSurvive` | `entries()` 抛含 `jdbc:mysql://…root/pw` 的原文 → body 不含 `Redis command timed out`/`jdbc:mysql`/`root/pw`；`CommonResult.getMessage()` 恒等于固定文案「服务处理异常」且 `code=500`；`Content-Type` 含 `application/json`；错误响应**没有** `Access-Control-Allow-Origin`；阳性对照：无 token 仍 `"code":401` | ✅ 三件一起钉：不回显原文、类型分支没被固定文案吃掉、手写 ACAO 不再回来 |
| 6 | T-12：CORS 来源清单 | `GlobalCorsConfigTest#onlyListedOriginsGetCredentialsAllowed` | `Origin: http://evil.example` 预检 → **403 + 无 ACAO**；阳性对照 `Origin: http://localhost:5174` → `ACAO` 回显该源 + `ACAC=true` 且 ACAO **只有一个值** | ✅ 与 §12 判据 3 的黑盒读数同形，现在多了 JVM 内的兜 |
| 7 | T-14：规则重建**无空窗**（调用顺序形态） | `ResourceRebuildOrderTest#rebuildOverwritesBeforeDeletingStaleFields` | 记录到的 `RedisService` 调用序列精确等于 `hGetAll → hSetAll → hDel`（**没有** `del`）；重建结果含 `/mall-admin/brand/list` | ✅ §8 那条「时序断言在 MockMvc 里不稳」按建议改成顺序断言 |
| 8 | T-14 阳性对照：只删多余 field | `#onlyTheStaleFieldIsRemoved` | `hDel` 的参数精确等于旧表里多出的那 1 条，**不含**仍存在的 field | ✅ 没有它，第 7 条可能只是「什么都没干」的空转 |

🔴 三条**工装级**新事实（会反复浪费后人时间，取证见 `error/2026-09-23-批3网关侧零容器固化-三处工装陷阱.md`）：
① 不起 Spring 时必须 `new SaTokenContextRegister()`，否则 core 的默认 `routeMatcher` 抛 `NotImplException` ⇒ **所有请求都被兜成 500**，看着像配置坏了；
② 网关错误体经 `String.getBytes()`（平台默认字符集）⇒ 测试里中文断不住，**编码无关的部分**才在 body 上断（`"code":NNN`、不含敏感原文），中文在未过字符集的 `CommonResult.getMessage()` 上断；
③ `CorsWebFilter` 的预检判据必须是**绝对 URI + 带 `Access-Control-Request-Headers`**：相对路径 mock 请求会让 `UrlBasedCorsConfigurationSource` 匹配不到 `/**`，于是**任何 origin 都 403 且无 ACAO**，反证那一半会假绿。

门禁：`mvn -o test` **73 → 81 全绿**（common 27 / admin 4 / search 13 / portal 31 / **gateway 6**，05:21:15→05:21:34 BUILD SUCCESS）。
⚠️ 未做（按 C 档 ≤8 条的批容量取舍）：T-14 的「新旧规则完全一致时不调 `hDel`」需要把 `hGetAll` 桩改成有状态；`docs/testing.md` §8 那张表的翻面受**别会话在制品**挡住（同批2 对 §6 的处置）。
M-REG 的 BUG-B2 至此**除三条无改码项外全部进网** ⇒ 下一批 = §2.5 批4（BUG-B3 后 4 条 + `T-25`）。

## 14. P-24 修复的安全复核（2026-09-26 20:1x~20:3x，改的是网关）

**授权来源**：用户 09-26 令「你可以修改后端，都交给你开发」⇒ 本轮后端开发权在本会话（平时归 TraeWork，见 `AGENTS.md` §0 分工条）。

**改了什么**：`GlobalCorsConfig` 把 CORS 过滤器的顺序显式设成 `SaTokenConsts.ASSEMBLY_ORDER - 1`（=-101），让它跑在鉴权过滤器（-100）之前。动机是可用性缺陷不是安全缺陷：鉴权失败响应缺 `Access-Control-Allow-Origin` ⇒ 浏览器吞成 "Network Error"，PC 前端把「会话过期」读成「网关挂了」。

| # | 复核判据 | 读数 | 判定 |
|---|---|---|---|
| 1 | **来源清单没有被扩大** | 配置仍只读 `mall.cors.allowed-origin-patterns`，默认两个本机 pattern，`allowCredentials(true)` 不变；`SaTokenConfig` 的错误分支**仍然一枚 ACAO 都不手写**（`GatewayAuthFilterTest` 那条「不再有手写 ACAO」的断言照旧绿） | ✅ D31/T-12 那道防依旧成立，本轮没动清单语义 |
| 2 | **清单外的源能不能因此读到东西** | `Origin: http://evil.example` 打需登录口 → **无 `Access-Control-Allow-*`**（现在是 CORS 层的 403 空 body，改前是鉴权层的 401 体）；JVM 内同形断言在 `GatewayAuthFilterTest#unlistedOriginGetsNoAcaoAndServerToServerCallIsUnchanged` | ✅ 未防面没有扩大；变的只是"谁先拒"，两条支路浏览器都读不到内容 |
| 3 | **新增可读面里有什么** | 白名单内的本机 dev server 现在能读到 ③④⑤ 三支的 body：`{"code":401,"message":"暂未登录或token已经过期"}`、`{"code":403,"message":"没有相关权限"}`、`{"code":500,"message":"服务处理异常"}` | ✅ 三类失败体只有 code + 固定文案，**不含** `e.getMessage()`（B2 那轮的 T-11 回归网在挡，测试里连三个敏感串都断过不许出现） |
| 4 | **鉴权有没有被"顺手放开"** | 阳性对照三处：五发黑盒里 ③④⑤ 的 `code` 仍是 401/401/401；无 `Origin` 的服务端调用仍回 401；JVM 内那条 401 断言与 ACAO 断言写在同一条用例里 | ✅ 「修可读性」与「放行」是两件事，且都有反证 |
| 5 | **双 ACAO 头**（B2 那轮否掉的二手断言，这次是真实风险点） | 五发 + 预检各支 `Access-Control-Allow-Origin` **枚数都 = 1**（探针按 `get_all` 数枚数，不是 `get` 取首个） | ✅ 只有一处产出（`OrderedCorsWebFilter`），网关代理下游时也没叠第二枚 ⇒ 下游服务都不自己发 CORS 头 |

🔴 一条**留给后人的判断依据**：本次刻意选"改过滤器顺序"而不是"在 `handleException` 里补头"。后者只治 `NotLoginException`/`NotPermissionException` 那一支，治不到 `BackResultException`（`SaReactorFilter.java:137-139` 同样短路写响应）和将来任何在鉴权里短路的分支，而且会把来源清单复制成两份 ⇒ 两份清单不一致就是新的 T-12。

门禁：`mvn -o test` **150 → 165 全绿**（common 32 / admin 22 / search 13+3 / portal 77+9 / **gateway 6+3**；demo、monitor 恒 0）。变异复核：order 改成 `+1` ⇒ 网关三条新用例全红（"401 带 ACAO"那条红在 ACAO 为 null，正是改前的形状）；摘掉 `@Import` 里的 advice ⇒ search 那条红；撤掉降级分流与 null 规格守卫 ⇒ portal 六条红，且报出的 NPE 文本就是改前那两条（`promotionProduct is null → getPromotionType()`、`skuStock is null → getPrice()`）。
运行时环境：本轮起过 `mall-portal`(PID 5300)/`mall-gateway`(PID 7240)/`mall-search`(PID 31244)，按端口反查 PID + 核 `StartTime` 认身份后停净；云机中间件走既有 SSH 隧道，未新建未重启。

---

## 15. 凭据会不会进日志：/sso/login 两发的现证与一条口径限定（2026-09-26 23:3x，批34）

来料是 PC 前端仓登记的 P-26（口令走 query）。修法落在**发起侧**（后端零改动，见该仓 `logs/2026-09-26-P26口令不再进URL-*.md`），
但"服务端到底有没有把口令抄进日志"这一问归本仓回答——它一直是「待现证」，挂着就等于没结论。

两条读数（起 portal + gateway 各一枚，口令只在脚本内从 `docs/operations/runbook.md:172` 现读，不打印、不落文件）：

| 面 | form body 那一发 | query 那一发 | 工装 |
|---|---|---|---|
| 结果 | `code:200` + 拿到 token | `code:200` + 拿到 token | `.qoder-tmp/b34-gwlogface.py` ⇒ 证明 `@RequestParam` 两种绑定都吃，改协议不是必需 |
| 应用日志（`mall-portal` 的 DEBUG/INFO 新行） | 不含口令值 | 不含口令值 | `.qoder-tmp/b34-logface.py`：按"本轮新增字节里搜口令值"判，只打印出现/不出现 |
| 网关日志 | 新增 **0 行** | 新增 **0 行** | 这份配置的 gateway 根本不记 URI，所以两种发法都不落 |

🔴 **口径限定**（别把这条读数读成"日志面安全"）：证的是**当前这份 dev 配置**不落。
query 版的真实暴露面是**客户端侧**——URL 会进浏览器网络面板、历史、`Referer`，以及任何将来被打开的 access log；
form body 版只进 body。⇒ 结论是「发起侧别发 query」，而不是「服务端日志可以放心」。

⚪ 顺带一条：应用日志里**会**出现账号名（`WebLogAspect` 那类 DEBUG/INFO 行），这是用户标识不是凭据，本批不动、也不当成缺陷。
如果哪天要做"日志脱敏"，起点是把账号名与手机号一并纳入 `@SensitiveField` 那套（批19 的 `007cc2b` 还欠着五段日志）。


## 16. 批339 新查出的两格（B2 族：鉴权与凭据）—— 已修 + 判据在网

| # | 格子 | 一手证据 | 处置 |
|---|---|---|---|
| 1 | **停用/删除管理员不吊销旧票** ⇒ 7 天全权（直连后台端口时资源规则也不过） | `UmsAdminServiceImpl#update/delete` 改前只 `delAdmin`；`status` 只在 `login():100` 读；`AdminAuthWebConfig:91` 只 `checkLogin()`；`application.yml:125-127` `timeout: 604800` + `active-timeout: -1` | ✅ 已修：按 loginId `StpUtil.logout`；端到端由 `AdminSessionGuardIT` 真票证「停用 ⇒ 同一张票 401」；单测 6 条钉触发与失败响亮（详 `docs/backend/auth-satoken.md`）|
| 2 | **后台读口序列化 BCrypt 散列**（`/admin/list`、`/admin/{id}`） | `UmsAdmin.java:14` 有 `password` 列且全仓 `JsonIgnore` **零命中**；`register` 里显式 `setPassword(null)` 证明原意 | ✅ 已修：读侧清列（⛔ 不加 model 注解，否则吃掉改密码入参）；判据 ①a/①b |

⚠️ 同族**仍不归代码面**：`/admin/**` 未登记路径的 `deny-admin-path-without-rule` 开关（D31，默认 false）与直连端口暴露（T-13 部署面）——
本批只把「停用后要能立刻把人踢下线」这把刀补上，没有改变暴露面本身。

---

## 17. 商家隔离（B 线 MT1~MT6）—— 已防（2026-12-17 本轮实测）

**面**：平台招商后商家 A 与商家 B 共享同一个 `mall` 库。任何商家面接口（外部前缀 `/mall-merchant/**` → 服务内 `/merchant/**`）若漏了归属过滤，商家 A 凭自己的令牌就能读写 B 的商品、SKU、子单、售后或审计数据；批量接口混入他人 id、请求体/查询参数自报 `merchantId`、上传路径前缀、搜索、异步 ES 刷新、子单关联售后、平台面误入都是同族的越权入口。

**口径**（2026-12-15 用户裁定，D120~D125）：资源不属于当前商家一律 **404**（不区分“存在但无权”），未登录 **401**，跨面令牌 **403**，平台管理员不受商家隔离限制；商家面 `merchantId` 只从商家令牌建立的 `MerchantContext` 取，请求体/查询参数/header 自报值一律忽略；批量操作任一 id 不属于当前商家则**整批拒绝**、不部分生效；商家面无批量导出接口（清单外路径 404，生命周期清单由静态闸双向核对覆盖）。

**改的三处**（B-MT6，2026-12-17）：

| 位置 | 改动 |
|------|------|
| `mall-common/src/main/java/com/dev/mall/common/annotation/PlatformOnly.java` + `MerchantScoped.java` | 平台商家管理接口（`/admin/merchant/**`）显式标 `@PlatformOnly`；商家面 `/merchant/**` 标 `@MerchantScoped`，二者互斥 |
| `mall-admin/.../component/MerchantAuthInterceptor.java` + `MerchantScopeContract.java` + `config/MerchantAuthWebConfig.java` | `@MerchantScoped` 从“标记”变“闸门”：拦截器进控制器前核对方法/类注解，缺声明兜底 500 `MERCHANT_SCOPE_MISSING`、误标 `@PlatformOnly` 按跨面 403；启动期 `MerchantScopeContract` 扫描全部 `/merchant/**`（公开 `POST /merchant/login` 豁免）与 `/admin/merchant/**`，缺注解直接抛 `IllegalStateException` 让启动/测试上下文失败 |
| `mall-admin/.../component/MerchantAuditInterceptor.java` + `service/MerchantAuditService(+Impl)` + `dao/MerchantAuditDao(+xml)` + `dto/MerchantAuditLog.java` + `controller/PlatformMerchantController.java#audit` | 商家面每个非 GET 写请求（POST/PUT/PATCH/DELETE）在 `MerchantAuthInterceptor` 放行后，结束后追加一条审计行到新表 `ums_merchant_audit_log`（schema-changes #48，D92 四步执行）：商家、操作人 id/账号、动作 `控制器简名#方法名`、对象 id（路径变量/批量 `ids`，截断 255）、最终 HTTP 状态、时间；失败请求（4xx/5xx）也留痕。平台只读口 `GET /admin/merchant/audit`（`@PlatformOnly`）按商家/操作人/动作/对象 id 分页查询。写审计是旁路账：异常只告警、不改变已写出的响应 |
| `mall-admin` / `mall-portal` / `mall-search` 测试夹具 | `upgrade-merchant-mt6.sql` 挂入 `AdminItMiddleware.SCHEMA_SCRIPTS`（109→110）、`MallMysqlContainer`（106→107）、`SearchItMiddleware`（82→83），三模块表数期望各自独立同步 |

**验收证据**：

| 判据 | 一手读数 |
|---|---|
| 清单 22 条商家面接口 100% 有作用域声明、负向用例编号与源码双向一致 | `MerchantScopeScanTest` **4/4 绿**（`.qoder-tmp/mt6/scan-green4.log`）：清单解析 22 行、源码扫描 ≥22 个 `/merchant/**` handler；清单↔代码双向核对零违规；平台 `/admin/merchant/**` 全带 `@PlatformOnly`；拦截器层缺注解 500 / 误标 403；启动契约缺注解抛错、已标注/公开登录口/平台口放行 |
| 扫描器有牙（阳性对照） | 同测试内存夹具喂「缺 `@MerchantScoped`」「带注解但不取 `MerchantContext.require()`」「清单外新增接口」→ 三类违规逐条报出，合规接口不误报；`MerchantScopeContract.validate` 喂假 `HandlerMethod` 缺注解抛 `IllegalStateException`、标了放行 |
| 清单全部商家接口跨商家负向 | `MerchantIsolationIT` **3/3 绿**（`.qoder-tmp/mt6/it-merchant-isolation2.log`）：测试现场解析清单 22 条并逐条核对覆盖，A 令牌访问 B 的商品/SKU/子单/售后逐条 404/403 且 B 数据不变（M1-01~M1-04、M2-01~M2-11、M4-01~M4-03、M5-01~M5-04）；A 改 B 商品 404、试图改归属 403、批量 `ids=A,B` 整批 404 且两行不变 |
| 文件上传 / 搜索 / 异步 / 子单关联售后 / 批量导出 | 同 IT：匿名上传 401、A 上传对象 key 固定 `/mall-it-mt6/merchant/<A>/`（query 伪造 B 不生效）；A 搜索关键字指向 B 名不返回 B；A 改自己商品只触发 `ProductIndexSyncService.refreshAfterCommit(A)`、从不触发 B；B 售后挂在 B 子单上 A 列表不含/详情 404/状态更新 404/退款 404 且不调通道；商家面无导出映射 `/merchant/product/export` 404 且不泄露商品数据，清单外路径由静态闸双向覆盖 |
| 平台管理员全量可见；审计（谁/哪个商家/动作/对象 id） | 同 IT：平台令牌看 `/admin/merchant/list` 含 A/B、`/product/list` 含 A/B 商品；A 成功改自己商品与越权改 B 商品（404）各落一条审计——`merchantId=A`、`operatorUserId=USER_A`、`operatorUsername=it_mt6_a`、`action=MerchantProductController#update`、`targetId=id=<A>/<B>`、`httpStatus=200/404`，按商家/动作过滤生效、B 无审计行；审计读口匿名 401、商家令牌 403 `MERCHANT_REALM_FORBIDDEN` |
| 原有隔离测试不回退 | `MerchantAuthIT` / `MerchantProductIT` / `MerchantSubOrderIT` / `MerchantReturnApplyIT` 回归 **21/21 绿**（5:14 min，`.qoder-tmp/mt6/it-merchant-regression.log`）；B-MT6 证据归档段有逐项读数 |
| 变异（摘掉一条作用域校验 → 对应用例红） | 摘掉 `MerchantProductServiceImpl.requireOwned` 的归属数量校验 ⇒ `MerchantIsolationIT` 对应用例红，逐字还原后复绿（日志见 `.qoder-tmp/mt6/mutation-*.log`） |

**边界与残余**：审计写入是 `afterCompletion` 同步旁路插入（表在 `ums_merchant_audit_log`），写失败只记 WARN 不阻断业务；不保存请求体/响应体原文（不落凭据）；`/merchant/login` 是唯一公开商家口，其 body 伪造 `merchantId` 由 `MerchantServiceImpl` 只按账号表反查忽略；上传入口 `MerchantMinioController#upload` 委托 `uploadForMerchant` 内部 `MerchantContext.require()` 取前缀；菜单口只返回 `realm='merchant'` 的菜单定义行（无商家数据）。
