# 缓存三防与读穿闸门（admin 缓存）

> 记录 2026-11-01 落码的缓存穿透/击穿/雪崩三防。判据与实测读数在 §3，全部为一手读数。

## 1. 现状盘点（2026-11-01 读码取证）

- 全仓**唯一带读穿语义的缓存热路径** = 后台用户缓存：`UmsAdminServiceImpl.java:318` `getCurrentAdmin()`，每个带鉴权的后台请求都走它。
- 会员缓存（`mall-portal` 的 `UmsMemberCacheServiceImpl`）**现证没有读路径**：`getMember`/`setMember` 在业务代码里零调用（只有 `UmsMemberServiceImpl:326` 的 `delMember` 在用），三防对它无处安放，**不施工**；若未来给 member 加读穿，应复刻本件的三防形状。
- 商品详情等其余读路径不过 Redis（直查 DB），不存在"缓存被绕开放大 DB"的穿透面。

## 2. 三防设计（`UmsAdminCacheServiceImpl#getAdminReadThrough`，`UmsAdminCacheServiceImpl.java:65`）

| 问题 | 机制 | 取值 |
|---|---|---|
| 缓存穿透 | 库中查无此 id 时写**空值标记**（String `"__NULL__"`，与真实对象的 Jackson 类型可区分），命中标记直接回 null 不再打库 | 标记 TTL 60s；写侧变更的 `delAdmin` 连带清掉 |
| 缓存击穿 | miss 后 **SETNX 重建锁**（键 `<主键>:rebuildLock`）+ 拿锁后**双检** + 拿不到锁等 50ms ×2 轮读他人结果，仍 miss 则**兜底直查库但不写缓存**（避免与持锁者竞争写旧值） | 锁 TTL 10s（持锁进程挂掉靠它自愈）；兜底路径是"尽力而为"，宁可多一次主键查询也不把读请求做成失败 |
| 缓存雪崩 | 正常值 TTL 在基准 ±10% 内取随机抖动，同批写入的键过期时刻被抖开 | 基准 = `redis.expire.common`（86400s），抖动区间 [77760, 95040) |

- 失效路径只有 `delAdmin`（业务写侧在变更后调用），锁不主动删、靠 TTL 自灭。
- **顺修的旧缺陷**：改造前 `getCurrentAdmin` 在 DB 也查无此 id 时会执行 `setAdmin(null)` 往 Redis 写 null 值（Jackson 序列化成 `"null"` 串，下次 `getAdmin` 强转 `(UmsAdmin)` 会抛 `ClassCastException`）——读穿接管后该路径消失。
- 接口面变化：`RedisService` 新增 `setIfAbsent(key, value, time)`（SETNX 语义）；`UmsAdminCacheService` 删除零调用的 `getAdmin`/`setAdmin`，新增 `getAdminReadThrough(adminId, dbLoader)`。调用点只有 `UmsAdminServiceImpl.java:327` 一处。

## 3. 判据与变异（2026-11-01 实测）

- 判据类 `UmsAdminCacheReadThroughTest`（mall-admin）**6 格全绿**（1.6s）：①穿透防住（重建一次+标记 60s+delAdmin 后恢复重建）②正常值读穿阳性对照 ③TTL 全落抖动区间且不恒定 ④锁被占时等待读他人重建结果不打库 ⑤标记命中短路 ⑥锁被占且他人未重建 ⇒ 兜底直查库**不写缓存**。
- 变异证明三发（各摘一处守卫重跑、恰红后复原）：
  - **M1 摘空值标记写入** → 恰红①（重放第二次打库）。
  - **M2 摘抖动** → 恰红③（TTL 恒等于基准的防恒等断言）。
  - **M3 摘锁** → 首跑**全绿**，判出④的牙在"双检"上而非锁上（变异只摘锁时双检仍兜住"读他人结果"）⇒ 补⑥（咬"锁被占时不得自行重建写缓存"）后重跑恰红⑥。这一发是 §6.2"变异仍全绿=断言恒真"的当批现证：锁与双检各有分工，④+⑥ 合起来才咬住互斥语义。
- 门禁 **810 → 816**（+6 全属新类；`mvn -o test` BUILD SUCCESS / 33.731s；分模块 common 54 + admin 368 + search 48 + portal 330 + gateway 16，F=E=skip=0，surefire XML 逐模块求和核对）。

## 4. Redis 不可用时的真实行为（2026-12-14 R-P0 实测）

- **场景**：共用 Redis 不停服，只把 portal 的 `spring.data.redis.port` 指到无人监听的 6390（等价于 Redis 连不上）。
- **带登录态旧令牌**：`GET /sso/info`、`GET /cart/list` → HTTP **200** + `{"code":500,"message":"服务暂时不可用，请稍后重试"}`，耗时 0.02~0.16 s；服务端日志 `外部依赖不可用 type=org.springframework.data.redis.RedisConnectionFailureException`。
- **对照**：不带令牌 → `code:401 暂未登录或token已经过期`（没有被误判成"服务暂时不可用"）；公共接口照常 `code:200`。
- **口径来源**：`mall-common/.../GlobalExceptionHandler.java:35、52-57` 把 Redis 连接失败/命令超时等外部依赖异常统一映射成固定文案（不回显连接串、端口）。⇒ 运维和前端看到这个码时，先查 Redis 可达性，不要读成业务失败。
- **为什么身份缓存不加进程内本地缓存**（2026-12-12 拍板、本次实测佐证）：登录会话本身存在 Redis，Redis 不可用时请求先卡在会话读取；本地身份缓存救不了这种故障，反而会让停用/登出延迟生效。

## 5. 共享严格缓存组件（R-P1，2026-12-14 交付；同日按独立审核补强）

- **位置**：`mall-common` 的 `com.dev.mall.common.cache` 包。对外四个方法：`getOrLoad`（读，缺了带锁回源并写回）、`read`（同一条链路，额外返回"这次是怎么拿到的"，供指标和告警分支用）、`invalidate`（立刻清）、`invalidateAfterCommit`（事务提交后再清）。
- **键格式**：`mall-dev:cache:<业务名>:<键>`，锁键再加 `:lock`；值里不写 Java 类名，时间字段存 ISO 字符串。
- **注册条件**：`@ConditionalOnClass(StringRedisTemplate, TransactionSynchronization)`。`mall-auth` 在 pom 里排除了 Redis 依赖，无条件注册会让它启动时报 `NoClassDefFoundError`（报错与缓存无关，排查容易走弯路）。2026-12-14 实测：`mall-auth` 类路径扫描 **0 个候选**、容器刷新通过；`mall-admin` 类路径 **1 个候选**。
- **回源名额的真实口径**：`maxConcurrentLoads` 只限「抢到锁的回源」这一路。名额满了按 2026-12-12 拍板直接查库并告警，兜底不占名额（宁可多查一次库也不拒绝请求）。所以库表变慢、兜底请求堆积时，实际并发查库数会超过上限：查库 30 毫秒时峰值 32，400 毫秒时峰值 40（后者为审核方读数，本会话未复核）。
- **有效期抖动**：基准 ±10%，结果夹到至少 1 秒（基准 1 秒时抖动可能算出 0 秒，Redis 会拒绝 0 秒过期）。
- **写缓存失败**：只记 WARN，读请求照常返回查到的值，下一次读再重建；不让写缓存失败变成请求失败。
- **失效时机**：`invalidateAfterCommit` 只缩小竞态窗口，**不能**消除「读线程查完库 → 写侧失效 → 读线程把旧值写回」这一窗口；彻底堵靠版本号（R-P6）。
- **使用约定**：同一业务名必须始终用同一套参数（名额上限只按第一次创建的生效，后面的静默忽略）。
- **证据**：判据与修复前红读数在 `方案/02-已完成项证据归档.md` 的 R-P1 补强段；日志 `.qoder-tmp/rp1fix/`。

## 6. 后台用户缓存已迁到共享组件（R-P2，2026-12-14）

- **现状**：`UmsAdminCacheServiceImpl` 只剩键映射（编号转字符串）与基准有效期（`redis.expire.common`），读穿/空值标记/互斥/抖动/回源名额全部走 `StrictCacheClient`。**§2、§3 描述的是迁移前的旧实现**，留作历史；R-P5 会按现状重写本文件。
- **键**：`mall-dev:cache:admin:<编号>`（旧 `mall-dev:ums:admin:<编号>` 不再写入，靠自身 TTL 自然过期；不做批量删除）。
- **旧缺陷消失**：迁移前重建结束在 `finally` 里直接 `DEL` 锁，不认锁的持有者；现在释放由组件脚本比对令牌，只删自己那把。
- **失效时机**：四个调用点（`UmsAdminServiceImpl` 的 `update`/`delete`/`updatePassword`/`logout`）当前都没有 `@Transactional`，实际行为是"立刻失效"；统一走 `invalidateAfterCommit` 是为将来加事务兜底。
- **实测**：单测 7/7（原 6 条经组件 + "别人的锁不碰"）；`AdminAuthGuardIT` 9 + `AdminSessionGuardIT` 5 全绿；活体四条（键与 TTL、锁出现又消失、改资料删键、登出删键）见 `方案/02` 的 R-P2 段。
- **已知边界**：活体面无法构造"会话里的编号在库里不存在"（能登录的账号必在库），空值标记只能由单测证明。

## 7. 会员缓存已迁到共享组件（R-P3，2026-12-14）

- **现状**：`UmsMemberCacheServiceImpl` 的会员对象缓存只剩键映射与基准有效期，读穿/空值标记/互斥/抖动/回源名额走 `StrictCacheClient`；旧 `getMember`/`setMember` 已删（全仓零其他调用方），接口新方法 `getMemberReadThrough`。验证码、找回凭据、配额计数仍是原来的存取方式，未动。
- **键**：`mall-dev:cache:member:<编号>`（旧 `mall-dev:ums:member:<编号>` 自然过期）。
- **失效时机**：七处 `delMember` 逐处核对——`confirmPasswordReset`、`updatePassword`、`cancelMember` 的事务注解在**接口** `UmsMemberService` 上（实现类上没有），这三处等提交后失效；`updateProfile`、`updateIntegration`、`addIntegrationAndGrowth`、`logout` 无事务，立刻失效。
- **已知缺口**：`addIntegrationAndGrowth` 更新会员表后又插成长值变更历史，两张表却没有事务；加事务会改变支付/成长值链路的失败语义，留给单独一批，不在缓存迁移里顺手加。
- **活体口径**：改资料接口在控制器里会回读资料，缓存失效后被立刻重建 ⇒ 会员端"改完键就不在"不成立；能观察的是"缓存值变成新值"（值未失效时会还是旧值）。登出后旧令牌 20 次全 401、`Com_select` 增量为 1。

## 8. 状态键"丢失或被淘汰后"结论表（R-P4-5，2026-12-15）

> 前提（2026-12-12 拍板）：Redis 实例改为 `volatile-lru` + 256MB 上限后，**没有给单个键加保护的手段**——带过期时间的状态键也在可淘汰范围内。所以每个状态键要么不带 TTL（淘汰不了），要么丢了/被淘汰后不出事。

| 状态键 | 键/逻辑库 | 丢失或被淘汰后的后果 | 怎么堵 / 结论 |
|---|---|---|---|
| 订单号当日计数器 `mall-dev:oms:orderId<日期>` | 10 号库，不带 TTL | 键不带 TTL，淘汰不了；Redis 重启/丢数据后从 1 重数，会撞已有订单号 | 下单前键缺失时按库里当天最大序号补计数再自增（R-P4-2 `OrderSnSequence`）；`oms_order.order_sn` 唯一索引只做兜底（R-P4-3），撞号时补计数重试一次 |
| 下单防重复标记 `mall-dev:order:idem:{会员}:{请求号}` | 10 号库，120 秒 | 重复请求会重复建单 | 加列 + 唯一约束：`oms_order.submit_request_no` + `uk_member_submit_request_no (member_id, submit_request_no)`（R-P4-4），**只覆盖带 `X-Mall-Order-Idem` 的客户端**；这类客户端有 Redis 闸门 + 库内回查 + 唯一约束三层。H5 不带该头（提交请求号为 NULL）时既不进 Redis 闸门也不做库内回查，行为同接入幂等前（两次请求仍可各成一单） |
| 秒杀余量键 `mall-dev:seckill:stock:*` | 10 号库，按场次窗口 | 会场余量归零或读不到 | 已能自愈：键不在或值不可解析时按"场次量 − 未取消已占用"重新算出并写回（`SeckillSessionService.ensureStock`，`:140-158`）；判据 `SeckillConcurrencyIT.rebuildAfterKeyLossSubtractsUncancelledOccupancy`（键缺失 + 已占用 1 件 → 余量 = 场次量 − 1；已取消不算占用），不会超卖（R-P4-5 照引既有测试，不重写） |
| 秒杀通行证键 `mall-dev:seckill:pass:*` | 10 号库，按场次窗口 | 抢购被拒，需重新取通行证 | 后果安全，不需要额外保护 |
| 登录会话（sa-token，`Authorization:login:*` / `Authorization:memberLogin:*`） | 10 号库（R-P0 实测，不是 0 号库） | 用户被踢回登录页，重新登录即可 | 后果可接受，写进文档即可 |
| 验证码、找回密码凭据 | 10 号库（`mall-dev:ums:authCode:*` 等），按窗口/90 秒 | 验证失败，重新获取/重新申请 | 后果安全 |
| 登录限流计数 `mall:admin:rl:login:*` | 5 号库，按窗口 | 限流窗口重置（短时失去逐账号/IP 计数） | 后果可接受；登录口还有 Sentinel 每对端 20/s 第一层兜底，且 Redis 不可达时本就 fail-open |

> **权限路径表格式切换的发布顺序（R-P4-6）**：后台写入与网关读取都改成 `StringRedisTemplate` 纯文本后，新旧格式（旧值带 JSON 引号/类名）不能互读。多实例发布时先启动后台（`PathResourceRulesHolder` 的 `@PostConstruct` 会重写规则表；或手工调 `GET /mall-admin/resource/initPathResourceMap`），确认哈希值是纯文本后再切网关，避免混版本期间权限校验失败。
