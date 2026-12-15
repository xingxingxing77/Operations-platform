# 缓存防护、共享严格缓存组件与逻辑过期

> 2026-12-15 R-P5 按 R-P0~R-P8 的落地结果重写。本文描述**现行行为**；历史实现（迁移前 admin 自己实现三防、member 无读穿）只在变更记录里留一句，不再作为现状。
> 一手判据与变异读数在 [`方案/02-已完成项证据归档.md`](../../方案/02-已完成项证据归档.md) 的 R-P0~R-P8 各段，定期复跑命令见 `AGENTS.md` §5。

## 1. 两个身份缓存怎么工作

| 身份缓存 | 服务 / 键 | 基准有效期 | 失效调用点（当前是否在事务里） |
|---|---|---|---|
| 后台用户 | `UmsAdminCacheServiceImpl`（`mall-admin`）：`mall-dev:cache:admin:<编号>` | `redis.expire.common`（86400 秒） | `UmsAdminServiceImpl` 的 `update`:207、`delete`:220、`updatePassword`:308、`logout`:337；这四个方法都**没有** `@Transactional`，今天实际行为是立刻失效，统一走 `invalidateAfterCommit` 是给将来加事务兜底 |
| 会员 | `UmsMemberCacheServiceImpl`（`mall-portal`）：`mall-dev:cache:member:<编号>` | `redis.expire.common`（86400 秒） | `UmsMemberServiceImpl` 七处 `delMember`：`:327`、`:384`、`:552`、`:586`、`:748`、`:778`、`:908`；其中 `:327 confirmPasswordReset`、`:384 updatePassword`、`:586 cancelMember` 有**接口级** `@Transactional`（注解在 `UmsMemberService` 接口上，实现类没有），其余立刻失效 |

两个缓存都只做「编号 → 业务对象」的只读身份查询，读穿、三防、抖动、回源名额全部委托给 `mall-common` 的 `StrictCacheClient`：

- 入口：`getOrLoad(spec, key, loadId, type, dbLoader)`（`StrictCacheClient.java:159`）；需要分辨来路（指标、测试、告警分支）用 `read(...)`（`:164`），返回 `CacheOutcome` 的 `HIT` / `EMPTY` / `REBUILT` / `WAITED` / `FALLBACK` / `STALE`（`:23`）。
- 后台当前管理员读穿入口是 `UmsAdminServiceImpl.getCurrentAdmin()`（`:318`）；会员入口是 `UmsMemberCacheServiceImpl.getMemberReadThrough`（`UmsMemberServiceImpl` 内部调用）。
- 旧键前缀 `mall-dev:ums:admin:*` / `mall-dev:ums:member:*` 已停止写入，靠自身 TTL 自然过期；切换时只删本项目前缀的键，⛔ 不用 `FLUSH`。
- 不给身份缓存加进程内短缓存（2026-12-12 拍板；R-P0 实测 Redis 连不上时带令牌请求先卡在会话读取，本地缓存救不了，还会让停用/登出延迟生效）。

## 2. 统一外层格式（信封 `CacheEnvelope`）

所有新缓存值都是同一层信封 JSON（`CacheEnvelope.java:17`，`v` 固定排最前，序列化不写 Java 类名）：

```json
{"v":12,"s":"PRESENT","w":1733900000000,"f":1733903600000,"h":1733986400000,"d":{...业务数据...}}
```

| 字段 | 含义 |
|---|---|
| `v` | 版本号；严格模式下进程内递增，逻辑过期刷新/失效靠版本守卫比较 |
| `s` | `PRESENT` 有数据；`EMPTY` 数据库确认没有（空值标记），`d` 为空 |
| `w` | 写入时刻（毫秒时间戳） |
| `f` | 新鲜截止时间；严格模式和空值标记等于 `w`，逻辑过期 = `w` + 新鲜时长 |
| `h` | 最晚允许返回旧数据的时间，同时是 Redis 物理过期点；严格模式 = `w`，逻辑过期 = `w` + 最晚上限（默认 24 小时） |
| `d` | 业务数据（展示数据由显式类型 + 展示标记接口约束） |

- 组件用 `StringRedisTemplate` + 不调 `activateDefaultTyping` 的 Jackson；时间字段写 ISO 字符串，Redis 里可读、不带 `@class`（判据见 R-P1 ⑨）。
- 读出来解析不了或时间窗口不合法（新鲜截止 − 写入时刻不在基准 0.5~2 倍、`h < f`、`h − w` 超过最晚上限）都按未命中覆盖重建。

## 3. 锁、空值标记、失效与并发控制

- **重建锁**：键 `<数据键>:lock`（`StrictCacheClient.java:78`），`SET NX PX 10 秒`，值是随机令牌；`releaseLock` 用 Lua（`CacheScripts.java:15`）先比对令牌再删，只删自己那把。
- **双检**：拿到锁后再读一次缓存，已经有值就不查库。没抢到锁的请求按 50 毫秒一轮最多等 10 轮（9 次等待约 450 毫秒，含往返最坏约 520 毫秒），每轮先再试一次抢锁。
- **空值标记**：库里查不到写 `EMPTY` 信封，默认 60 秒；期间重复读直接返回空不查库。写侧变更用 `invalidate` 主动清。
- **有效期抖动**：正常值 TTL 在基准 ±10% 内随机，夹到至少 1 秒（基准 1 秒时避免算出 0 秒被 Redis 拒绝）；基准 86400 秒时落在 77760~95040 秒。
- **带锁回源名额**：每个业务名一个进程内 `Semaphore`，默认 32；只限「抢到锁的回源」这一路。名额满了按没抢到锁的路径等，等满上限后**直接查库并 WARN，不写缓存**（2026-12-12 拍板：登录身份读不到等于把人踢出去，按编号查一条很轻）。⚠️ 兜底直查库不占名额，库慢、兜底堆积时实际并发查库数会超过 32。
- **兜底不写缓存**：锁始终拿不到或名额始终满时直查库，但**不写缓存**，避免与持锁者竞争写旧值；锁本身不主动删，自带 TTL 自灭。
- **回源异常**：抢锁时 Redis 抖动会向上抛，但 `finally` 一律归还名额、按「锁到手才释放」处理，不会把名额漏掉导致该业务此后永远走兜底。
- **写缓存失败降级**：序列化或写入失败只记 WARN，本次读照常返回查到的值，下一次读再重建。
- **失效时机**：`invalidate` 立刻删；`invalidateAfterCommit`（`StrictCacheClient.java:210`）在事务里等提交成功后再失效、回滚不失效，没事务等价立刻失效。它只缩小竞态窗口，**不能**消除「读线程查完库 → 写侧失效 → 读线程写回旧值」；逻辑过期规则用版本守卫堵这个窗口，严格缓存目前仍靠「失效后下一次读重建 + 有效期」。
- **条件装配**：`@Component` + `@ConditionalOnClass({StringRedisTemplate.class, TransactionSynchronization.class})`（`StrictCacheClient.java:70` 附近）；`mall-auth` 排除了 Redis 依赖，无条件注册会让它启动时报 `NoClassDefFoundError`。实测 `mall-auth` 类路径扫描 0 候选、`mall-admin` 1 候选。

## 4. 键分级表（先分「能丢的缓存」和「不能丢的状态」）

| 级别 | 键族 / 例子 | 丢了会怎样 | 本方案怎么管 |
|---|---|---|---|
| 身份与权限（缓存） | 后台用户 `mall-dev:cache:admin:<编号>`、会员 `mall-dev:cache:member:<编号>` | 能回源；**绝不能返回旧值** | 走共享组件的严格读取（`allowStale=false`）；旧前缀自然过期 |
| 权限路径表（缓存） | 哈希 `auth:pathResourceMap`，不带过期时间 | 下次重建前取不到 | `UmsResourceServiceImpl` 整体覆盖式重写；R-P4-6 起只存纯文本（`StringRedisTemplate` 哈希），网关读同一键与格式。发布顺序：先起后台/调 `GET /mall-admin/resource/initPathResourceMap` 重写为纯文本，再切网关 |
| 登录态（状态） | 登录会话（sa-token，`Authorization:login:*` / `Authorization:memberLogin:*`），7 天 | 用户重新登录，可接受 | 10 号库；会话读取先失败 → 带令牌请求返回固定「服务暂时不可用」文案 |
| 订单号流水（状态） | `mall-dev:oms:orderId<日期>`，不带过期时间 | Redis 重启/丢数据后从 1 重数，会撞已有单号 | R-P4-2 `OrderSnSequence` 键缺失时按库里当天最大序号只升不降补计数，撞 `uk_order_sn` 时补计数重生成重试一次；`oms_order.order_sn` 唯一索引（R-P4-3）兜底 |
| 下单防重复标记（状态） | `mall-dev:order:idem:{会员}:{请求号}`，120 秒 | 重复请求重复建单 | R-P4-4 加列 `oms_order.submit_request_no` + 唯一索引 `uk_member_submit_request_no (member_id, submit_request_no)`；只覆盖带 `X-Mall-Order-Idem` 的客户端（H5 不带该头为 NULL，行为同接入前），这类客户端有 Redis 闸门 + 库内回查 + 唯一约束三层 |
| 秒杀余量（状态） | `mall-dev:seckill:stock:*`，按场次窗口 | 会场余量归零或读不到 | 已能自愈：键不在或值不可解析时按「场次量 − 未取消已占用」重算写回（`SeckillSessionService.ensureStock`），不超卖；判据 `SeckillConcurrencyIT.rebuildAfterKeyLossSubtractsUncancelledOccupancy`（R-P4-5 照引重跑 27/27） |
| 秒杀通行证（状态） | `mall-dev:seckill:pass:*`，按场次窗口 | 抢购被拒，需重新取 | 后果安全，无需额外保护 |
| 一次性凭据（状态） | 验证码、找回密码凭据、发码计数（`mall-dev:ums:authCode:*` 等） | 验证失败，重新获取/申请 | 保持现状 |
| 防刷 / 派生（可丢） | 登录限流计数（5 号库 `mall:admin:rl:login:*`）、审批挑战、热搜词配额与榜单 `mall-dev:search:*` | 限流窗口重置或榜单重算 | 保持现状；登录口有 Sentinel 每对端 20/s 第一层兜底且 Redis 不可达时 fail-open |
| 进程内缓存（可丢） | `mall-ai` 检索结果 `mall-ai/app/retrieval/cache.py` | 重算 | R-P7 同步/异步入口按查询键合并并发未命中（同一键只算一次，失败共享异常且登记清掉） |
| 展示类（还没有业务接入） | 商品详情的标题、图片、描述 | 允许短暂返回旧值 | 仅组件能力（R-P6）；展示数据类实现 `DisplayCacheValue`，⛔ 不含价格、库存、上下架字段；**本项不接任何业务数据** |

**Redis 实例配置（R-P4-1，2026-12-15 已执行）**：本机原生 Redis（`127.0.0.1:6379`，与别项目共用）写入 `maxmemory 256mb`、`maxmemory-policy volatile-lru`、`appendonly yes`、`requirepass`（口令走 `MALL_REDIS_PASSWORD`，⛔ 不进仓库）。别项目 0 号库的键全部不带 TTL、`volatile-lru` 淘汰不了；256MB 是整实例硬约束，满了之后双方写入都可能失败。变更单与事故记录见 [`docs/operations/native-primary-docker-backup.md`](../operations/native-primary-docker-backup.md) §7。

## 5. 逻辑过期读取（R-P6 组件能力，只给展示类；不接业务数据）

接口：`getOrLoadDisplay` / `readDisplay`（`StrictCacheClient.java:177、183`），泛型 `<T extends DisplayCacheValue>`。

1. **只给展示类**：规格必须是 `CacheSpec.display(biz, freshTtlSeconds[, maxStaleSeconds])`（`allowStale=true`）；用 `CacheSpec.of(...)`（身份类规格）调 `readDisplay` 直接抛 `IllegalArgumentException`。数据类须实现 `DisplayCacheValue` 标记接口，只放可展示字段，⛔ 不含价格、库存、上下架。
2. **读路径**：新鲜期内（`now < f`）直接返回 `HIT`，不排刷新；`f ≤ now < h` 且总开关开着时返回旧值 `STALE` 并安排后台刷新；`now ≥ h` 不再返回旧值，WARN 后走严格重建。
3. **后台刷新**：默认固定 2 线程、排队上限 256（满了记失败并 ERROR 告警）。同一进程内同一数据键用 `inFlightRefreshes` 去重，再加一把 Redis 刷新锁 `<数据键>:refresh:lock`（`SET NX PX` 锁时长，令牌释放）兜跨实例。
4. **版本比较写回**：刷新开始时排队就记下 `guardVersion(<数据键>:ver)`；写回用 `CacheScripts.versionedWrite()`（`CacheScripts.java:22`）比较守卫键，刷新期间发生失效导致版本变了就放弃写回并 WARN。刷新成功清掉守卫；失败计数并 ERROR 日志（下次读会再排一次刷新，直到最晚时间由物理过期兜底）。
5. **主动失效**：`invalidate` 对展示类执行 `CacheScripts.invalidateWithVersion()`（`CacheScripts.java:35`）——同一条 Lua 里删数据键，并以 `max(守卫当前值, 信封版本) + 1` 写守卫（守卫存活毫秒 = 最晚上限），保证「删数据 + 版本加一」原子。
6. **物理过期上限**：默认 24 小时（`CacheSpec.DEFAULT_MAX_STALE_SECONDS=86400`）；写入 TTL = 最晚时间差，信封 `h − w ≤ 24 小时`。刷新一直失败最多旧到这个点，过了走严格重建；信封时间窗口不合法（新鲜窗不在基准 0.5~2 倍、`h < f` 或超过最晚上限）当坏值丢弃重建。
7. **总开关**：配置 `mall.cache.stale-enabled`（默认 `true`；`@Value("${mall.cache.stale-enabled:true}")`）。关掉后过期值不返回，读路径同步走严格重建；不做后台刷新。
8. **空值/坏值**：空值标记照常返回空；`dbLoader` 为 null 时空值写回用 60 秒 TTL 并在最晚窗口内有效，不把 null 当正常展示值长存 24 小时。

## 6. 可调参数

| 参数 | 位置 / 来源 | 默认值 | 说明 |
|---|---|---|---|
| 业务名 `bizName` | `CacheSpec` | 必填 | 进键前缀 `mall-dev:cache:<业务名>:<键>`，也用于分指标、分回源名额；同一业务名须始终用同一套参数（名额上限只按第一次创建的生效） |
| 基准有效期 `baseTtlSeconds` | `CacheSpec.of(biz, ttl)` / `redis.expire.common` | 86400 秒 | 严格模式为 TTL 基准（±10% 抖动）；展示模式为新鲜期 |
| 空值标记 `nullTtlSeconds` | `CacheSpec` | 60 秒 | |
| 重建锁 `lockTtlSeconds` | `CacheSpec` | 10 秒 | 刷新锁同用这个时长 |
| 等待节奏 `waitMillis` / `waitRounds` | `CacheSpec` | 50 毫秒 / 10 轮 | 最长约 500 毫秒等待 |
| 带锁回源名额 `maxConcurrentLoads` | `CacheSpec` | 32 | 进程内、按业务名；兜底直查库不占名额 |
| 逻辑过期开关 `allowStale` | `CacheSpec.of` / `CacheSpec.display` | `false` / `true` | 严格缓存永远 false |
| 最晚物理过期 `maxStaleSeconds` | `CacheSpec.display` | 86400 秒（24 小时） | 必须 ≥ 新鲜期 |
| 返回旧值总开关 | Spring 配置 `mall.cache.stale-enabled` | `true` | 关掉后逻辑过期也不返回旧值 |
| 后台刷新线程/队列 | 组件内默认执行器 | 2 线程 / 256 | 满了记失败并 ERROR；进程退出 `@PreDestroy` 关闭 |
| Redis 实例配置 | `F:\Redis\redis.conf`（仓外，变更单 §7） | `maxmemory 256mb` / `volatile-lru` / `appendonly yes` / `requirepass` | 整个实例范围，影响同机别项目；口令走 `MALL_REDIS_PASSWORD` |
| Redis 内存告警阈值 | `mall-ai` 规则 `M4`（`REDIS_MEMORY_HIGH`） | 0.7（256MB 下约 180MB） | 快照 `used_memory/maxmemory > 0.7` 命中；上限为 0、字段缺失、快照超 120 秒均失败关闭 |

## 7. 指标名

- `cache.load`（Counter）：标签只带 `biz` 与 `result`；`result` 取值 `hit` / `empty` / `rebuilt` / `waited` / `fallback` / `stale`（旧值来路）。标签值不含键名、会员编号或用户编号。
- `cache.load.duration`（Timer）：标签只带 `biz`，记录一次读取从进到拿到结果的耗时。
- `cache.refresh`（Counter，R-P6）：标签 `biz` 与 `result`（`success` / `failure`），只在逻辑过期后台刷新时记；失败同时打 ERROR 告警日志「缓存后台刷新失败」。
- 指标实现：`CacheMetrics.java:19-21`；registry 为空时只计数不埋点（`mall-common` 对 micrometer-core 是 provided）。

## 8. 已知边界

- **回源名额只限带锁回源**：兜底直查库不占名额；库表变慢/兜底堆积时实际并发查库数会超过 32（R-P1 补强实测：查库 30 毫秒峰值 32，400 毫秒峰值 40，后者为审核方读数）。
- **`invalidateAfterCommit` 不能消除旧值写回**：读线程查完库 → 写侧失效 → 读线程写回旧值的窗口还在；逻辑过期用版本守卫堵住，严格缓存不返回旧值且有效期一天，风险窗口只有一次主键查询。
- **会员 `addIntegrationAndGrowth` 没有事务**：更新会员表与成长值历史分两步，缓存失效没有事务可挂；加事务会改变支付/成长值链路的失败语义，留给单独一批。
- **空值标记的活体缺口**：后台与会员的唯一读穿入口编号来自登录会话，能建出会话的账号必在库里，HTTP 面无法构造「会话在、账号不在」；空值标记由单测证明，活体未构造。
- **多实例回源名额是每进程的**：单实例等价全局；多实例时每个实例各 32 个名额。
- **逻辑过期未接任何业务数据**：仅组件能力（2026-12-12 拍板）；目前没有展示类缓存接入，`DisplayCacheValue` 只有测试样本。⛔ 不给身份、权限、库存、订单、支付类数据使用。
- **严格缓存没有版本守卫**：版本比较写回与带版本失效的 Lua 目前只在 `allowStale=true` 的展示类路径上主动调用；严格路径靠会话/身份 TTL 与主动失效。
- **别项目键与实例硬上限**：原生 Redis 与别项目共用；别项目无 TTL 键淘汰不掉，256MB 满后写会失败，由用户协调调高上限或清理；内存告警通过快照 `redis` 段 + M4 规则暴露（读不到报 `missing`，不冒充 0）。
- **权限路径表新旧格式不能互读**：后台与网关都改纯文本后，发布需先起后台（或手工调 init）再切网关；旧键清理只删本项目前缀。

## 9. 判据与变异记录（摘要，详情见 `方案/02-已完成项证据归档.md`）

| 批次 | 判据 / 变异 | 读数（2026-12-14~15） |
|---|---|---|
| R-P0 盘点 | 原生 Redis 只读探针；会话在 db10；Redis 不可用文案 | 题面 `maxmemory=0/noeviction/appendonly=no`；带令牌请求返回固定 500 文案、不带令牌 401；会话键在 10 号库 |
| R-P1 共享组件 | `StrictCacheClientTest` 18 条 + `StrictCacheClientLockIT` 1 条 | 18/18、IT 1/1；6 发变异 M1~M6 各红（空值标记/双检/令牌比对/名额/提交后失效/类名检查）；补强后 `@ConditionalOnClass`、名额不泄漏、抖动夹紧、时间类型、写失败降级均绿 |
| R-P2 后台缓存迁移 | `UmsAdminCacheReadThroughTest` 7/7；`AdminAuthGuardIT` 9 + `AdminSessionGuardIT` 5；活体四条 | 7/7、14/14；活体键 `mall-dev:cache:admin:1` TTL 93840、无类名、改资料/登出删键；空值标记活体标 ⚪ 由单测证明 |
| R-P3 会员缓存迁移 | `UmsMemberCacheReadThroughTest` 7/7；3 个受影响 IT 15/15；活体四条 | 7/7、15/15；活体键 `mall-dev:cache:member:12`、改资料后值变新、登出删键、注销后旧令牌 20 次 401 且 `Com_select` 增量 1 |
| R-P4 状态键保护与清理 | 9 小批 + 审查 7 点补丁 | 订单号计数恢复与唯一索引（D92 四步、两栏一致）、下单请求号列+唯一约束、秒杀 IT 33/33、权限路径表纯文本活体 200、序列化白名单守卫 + sa-token 模板收紧、静态检查阳性对照 `StaticCacheGuardTest` 5/5、删死配置与秒杀订单缓存；门禁 936 |
| R-P6 逻辑过期 | `StrictCacheClientTest` 新增九条（①~⑨）+ 真实 Lua IT 1 条 | 单测 27/27（原 18 + 新 9）；三发变异各红：去版本比较 → ⑤ 红、去物理上限 → ② 红、去单任务去重 → ⑥ 红；`StrictCacheClientLockIT` 2/2（真实 Redis 验证版本化失效/写回）；不接业务数据 |
| R-P7 检索缓存合并 | `test_retrieval_cache_coalescing.py` 7 条（同步 20 线程、异步 20 协程、不同键互不等待、过期重算、失败共享与登记清理） | 定向 74 passed（含原有检索用例）；变异去同步合并 → 20 线程用例与失败用例红，还原后 7/7 绿 |
| R-P8 Redis 内存告警 | 快照 `redis` 段 + M4 规则 `REDIS_MEMORY_HIGH` | Java `MetricsSnapshotCollectorTest` 9/9；Python 全量 1369 passed + 33 skipped；原生探针 `used_memory=1241076 / maxmemory=268435456`；三发变异各红；门禁 939 |
