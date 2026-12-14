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
