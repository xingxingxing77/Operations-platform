# 鉴权链：会员态与后台态（`StpMemberUtil` vs `StpUtil`）

> 2026-09-21 由 BUG-B2 收口时按**实测**写：所有判据都是当轮真跑真链路拿到的（改前/改后读数见 [../security-review.md](../security-review.md) §4）。

## 1. 一次请求在网关里的顺序

🔴 **第 0 步：CORS 过滤器排在鉴权之前**（`GlobalCorsConfig.java:42,54-64`，order = `SaTokenConsts.ASSEMBLY_ORDER - 1 = -101`）。这不是风格问题：
`CorsWebFilter` 自己不实现 `Ordered` ⇒ 默认落到 `LOWEST_PRECEDENCE`，而 `SaReactorFilter` 是 `@Order(-100)` 且**捕获鉴权异常后自己 `writeWith` 写响应、不再往下走 chain**（`SaReactorFilter.java:140-142`，源码已核）——
于是 401/403/「服务处理异常」三类响应体上**永远没有 `Access-Control-Allow-Origin`**，浏览器把它吞成 "Network Error"，前端分不清「会话过期」和「网关挂了」。这就是 P-24，09-26 修。
副作用一条（安全含义不变）：清单外的 Origin 现在在 CORS 这一层就被 403，不再先撞鉴权回 401 —— 两条支路浏览器都读不到内容。
⚪ 不带 `Origin` 的服务端调用（curl、IT、服务互调）完全不受影响：`DefaultCorsProcessor` 对非 CORS 请求直接放行（`process()` 开头 `CorsUtils.isCorsRequest` 判 false 就 return）。

`mall-gateway/src/main/java/com/dev/mall/config/SaTokenConfig.java` 注册 `SaReactorFilter`：

| 步骤 | 代码位置 | 行为 |
|---|---|---|
| 1 拦所有 | `:53` `addInclude("/**")` | 全部进鉴权逻辑 |
| 2 白名单 | `:55` `setExcludeList(ignoreUrlsConfig.getUrls())` | 命中即**跳过后面所有步骤**（含权限层）。清单全文见 [architecture.md](../architecture.md) |
| 3 预检 | `:59` `SaRouter.match(SaHttpMethod.OPTIONS).stop()` | CORS 预检直接结束 |
| 4 会员态 | `:61` `match("/mall-portal/**", r -> StpMemberUtil.checkLogin()).stop()` | **`stop()` 意味着 C 端到此为止，不再走权限层** |
| 5 后台态 | `:63` `match("/mall-admin/**", r -> StpUtil.checkLogin())` | 无 `stop()` → 继续往下进入权限层 |
| 6 其他前缀 | `:66` `match("/mall-search/**","/mall-demo/**", r -> StpUtil.checkLogin()).stop()` | 要求**后台态**（C 端搜索接口靠白名单放行，见 `docs/api/search.md` §1） |
| 7 权限层 | `:69` 读 Redis `auth:pathResourceMap` → `:84-89` | 只对**登记过的路径**要求 `StpUtil.checkPermissionOr(...)` |

🔴 三条容易踩错的语义：
1. **权限层的作用域只有 `/mall-admin/**`**（第 4/6 步都 `stop()`）。所谓「fail-open」不是匿名能进，而是**未登记的后台路径对任意已登录后台账号放行**——实测缺口精确为 6 条，列在 `security-review.md` §4 T-09 行。
2. **`/mall-admin/**` 白名单项在权限层之前生效**：`/mall-admin/admin/login`、`/admin/register`、`/minio/upload` 走不到任何校验。
3. 未登记路径的收紧是**配置开关** `mall.auth.deny-admin-path-without-rule`（`:40-41,86-88`，基线 false）。打开后未登记的后台路径抛 `NotPermissionException` → 403；⚠️ 实测：规则表被清空时**连超管和重建入口本身都会被 403**（自锁），健康检查命令见 [runbook.md §1.2](../operations/runbook.md)。

## 2. 两套登录态不能混用

| | 会员（C 端） | 后台（admin） |
|---|---|---|
| 工具类 | `StpMemberUtil`（loginType `memberLogin`） | `StpUtil`（loginType `login`） |
| 会话里的用户对象 | `AuthConstant.STP_MEMBER_INFO = "memberInfo"`（`:56`） | `AuthConstant.STP_ADMIN_INFO = "adminInfo"`（`:61`） |
| 权限码来源 | 无（`StpInterfaceImpl:29` 直接返回 null） | `StpInterfaceImpl.java:19-32` 从会话里的 `UserDto.getPermissionList()` 取 |
| token 头 | `sa-token.token-name=Authorization` + `token-prefix=Bearer`（各服务 `application.yml`） | 同左 |
| 业务层二次校验 | 订单归属等按 `getCurrentMember()` 判（见 [api/member-order.md](../api/member-order.md)） | 🔴 **全仓 `@SaCheckPermission` 0 处**（实测 grep）→ 后台鉴权单点在网关 |

⚠️ **异步线程（MQ 消费、定时任务）没有请求上下文**：`StpMemberUtil.getSession()` 拿不到东西，`UmsMemberServiceImpl.getCurrentMember()` 会 NPE（`userDto.getId()` 无判空）→ 需要 memberId 的消息必须把 memberId 放进消息体，或按 `cancelOrder(orderId, null)` 那样显式走「系统语义」（见 [backend/mq-queues.md](mq-queues.md) §7）。

## 3. token 的真实形态与信任边界（2026-09-21 实测）

- 后台 token 实测是 **HS256 JWT**：header `{"typ":"JWT","alg":"HS256"}`，payload `{"loginType":"login","loginId":1,"rnStr":"…"}` —— 尽管 `application.yml` 里 `token-style: uuid`。
- 签名密钥是仓库常量 `sa-token.jwt-secret-key: sa-secret-key123`（`mall-admin/.../application.yml:115`、`mall-portal/.../application.yml:149`）：**用它在本地算出的签名与服务端签发的 token 字节级一致**。
  ⚠️ **2026-09-21 19:4x 状态更新（未执行，已拍板）**：该常量已判为「硬编码高危凭据」，用户批准**外置到 Nacos/环境变量**（`docs/decisions.md` **D38**）。两条必读事实：① **这把密钥有三处使用方** —— admin yml、portal yml，以及 **mall-gateway**（它在 `com.dev.mall.util.StpMemberUtil:47` 同样装了 `StpLogicJwtForSimple`，`SaTokenConfig.java:61` 用它 `checkLogin()`，但网关仓库 yml 里没有这个键 ⇒ 真值来自 Nacos）；**三处不同步 = 全站 401**。
  ✅ **2026-09-21 21:2x 统一步验轮已执行完毕，并把上面这条判断改正**（逐条读数 `logs/2026-09-21-统一步验-环境与B4.md` §3.2、决策更正 `docs/decisions.md` D38 落地段）：
  ① **「三处不同步 = 全站 401」不成立** —— 轮换**前**网关就是"没配这个键"的状态，而实测「会员/后台 token × 直连/经网关」四种走法全部 `code:200`。同步照做（语义一致 + 将来换 Stateless 才不埋雷），但风险等级要按实测记。
  ② 🔴 **Simple 模式下签名字不参与登录判定**：token 串实质是 **Redis 会话的键**，键名实测 `Authorization:memberLogin:token:<jwt>`（后台侧 `Authorization:login:token:<jwt>`、会话体 `Authorization:login:session:<id>`，**都没有 `satoken` 前缀**）⇒ 换密钥后**轮换前签发的 token 仍 `code:200`**，只有清掉这 52 个 `Authorization:*` 键才让它变 `HTTP 200 + code:401 暂未登录或token已经过期`（重新登录即恢复）。这与 §3 的「离线新签/篡改 `loginId`/去掉 `rnStr` 三种伪造全 401」是同一件事的两面：**这套配置里 JWT 密钥不是登录承重件，Redis 才是**。清会话的正确姿势是 `docker exec mall-redis sh -c "redis-cli -p 6379 --scan --pattern 'Authorization:*' | xargs -r -n 50 redis-cli -p 6379 DEL"`，**不要碰 `auth:pathResourceMap`**（权限规则表，`hlen=31`）。
  ③ 现在 `mall-admin`/`mall-portal` 的 yml 只有 `${SA_TOKEN_JWT_SECRET}`（**无默认值**）⇒ **没 Nacos 起不来是设计行为**（fail-loud），别补默认值；离线场景用同名环境变量注入。② **sa-token 1.42.0 不支持双密钥并行验签**（源码里 `jwtSecretKey()` 只读单个配置值），所以"双跑 24 小时"这条不成立，改走"低峰 + 主动清 Redis 会话"。轮换步骤在 `docs/operations/runbook.md` §6。
- 🔴 但**持有密钥不等于能冒充身份**（三种做法实测全 `code:401`）：新签一个 `loginId=1` 的 token / 把已有 token 的 `loginId` 改 999 重签 / 去掉 `rnStr` —— 都要求服务端存在对应会话。所以密钥明文入仓是**必须换但不紧急**的问题（`decisions.md` T-15 行）；轮换与清 git 历史属不可逆动作，需用户授权。

## 4. 鉴权失败长什么样（判据必读）

| 情况 | HTTP | body |
|---|---|---|
| 未登录 / token 无效 | **200** | `{"code":401,"message":"暂未登录或token已经过期"}` |
| 无权限（含未登记路径被 deny 开关拒） | **200** | `{"code":403,"message":"没有相关权限"}` |
| 网关内未知异常 | **200** | `{"code":500,"message":"服务处理异常"}` ← 改前是 `e.getMessage()`（实测吐过 `"Redis command timed out"`） |
| 业务层归属拒绝 | **200** | `{"code":500,"message":"订单不属于当前会员"}`（`ApiException` → `GlobalExceptionHandler`） |
| Sentinel 限流 | **429** | 非 JSON，只按状态码判 |

⚠️ 这些响应的**字节编码取决于 JVM 的 `file.encoding`**（Sa-Token 写响应用了不带字符集的 `String.getBytes()`）→ 启动必须带 `-Dfile.encoding=UTF-8`，见 [runbook.md §1](../operations/runbook.md)。

🔴 **三类失败响应带不带 CORS 头**（09-26 现证，改前四发对照见 `mall-agent-web/plan/03 §0.3`）：带 `Origin: http://localhost:5175` 打网关，① 匿名白名单口、② 带 token 的正常口、③ 无 token 的 401、④ 会员 token 打未白名单的 `/mall-search/**`、⑤ 坏 token 的 401 —— **五支全部回且只回一枚** `Access-Control-Allow-Origin: http://localhost:5175` + `Access-Control-Allow-Credentials: true`，预检（带 `Access-Control-Request-Headers: authorization`）另带回 `Allow-Methods: POST` 与 `Allow-Headers`。清单外 Origin（`http://evil.example`）**依旧拿不到任何 `Access-Control-Allow-*`**（现在是 CORS 层的 403，空 body）。

## 5. CORS

`GlobalCorsConfig.java:29-36`：来源清单读 `mall.cors.allowed-origin-patterns`，默认 `http://localhost:*,http://127.0.0.1:*` + `allowCredentials(true)`（09-26 因文件头新增三个 import，这段从 `:26-33` 漂到 `:29-36`；其它文档里仍写旧行号的，以这里为准）。改前是 `allowedOriginPattern("*")`，实测任意 Origin（如 `http://evil.example`）都会拿到回显的 ACAO + `Allow-Credentials: true` = 任意站点可带凭证读接口。**生产必须在 Nacos 的 mall-gateway 配置里换成运营给的域名清单**（`decisions.md` D31）。

🔴 口径两条，别在下一轮被"顺手优化"掉：
1. **来源清单只此一份**（`CorsConfiguration`）——错误响应上的 ACAO 也由它算，不是在 `SaTokenConfig` 里手写。`SaTokenConfig.java:100-104` 那条注释挡的就是"手写一个 `*`"：既与带凭证模式冲突，又会叠出第二枚 ACAO。
2. **要放开的是过滤器顺序，不是响应头**。把 ACAO 手写到 `handleException` 里能治 401 那一支，但治不到 `BackResultException` 那支、也治不到将来任何在鉴权里短路写响应的分支；改顺序（§0 步）是一次覆盖所有支路的做法。回归面：`GatewayAuthFilterTest` 那三条 P-24 用例（排序器落位 / 401 带唯一 ACAO / 清单外与无 Origin 两个反证）。
## 6. 三份 `application.yml` 的键位差异（2026-09-22 09:0x~09:1x 逐文件读码，行号为当轮 `sed` 所见）

| 键 | mall-portal | mall-admin | mall-gateway |
|---|---|---|---|
| `token-name` | `Authorization` `:129` | 同段 | `Authorization` `:129` |
| `token-prefix` | `Bearer` `:147` | `Bearer` `:113` | `Bearer` `:149` |
| `is-read-header` / `is-read-cookie` | `true` / `false` `:143-145` | `true` / `false` `:109-111` | `true` / `false` `:143-145` |
| `token-style` | `uuid` `:139`（**实际发出的是 JWT**，见 §3 第 1 条实测） | `uuid` `:105` | `uuid` `:141` |
| `timeout` | **604800 = 7 天** `:131` | **604800 = 7 天** `:97` | **2592000 = 30 天** `:131` |
| `active-timeout` | `-1` `:133` | `-1` `:99` | `-1` `:133` |
| `is-concurrent` / `is-share` | `true` / `false` `:135-137` | `true` / `false` `:101-103` | `true` / `false` `:135-137` |
| `jwt-secret-key` | `${SA_TOKEN_JWT_SECRET}` 无默认值 `:151` | 同 `:117` | 🔴 **本地 resources 全文 grep `SA_TOKEN_JWT_SECRET\|jwt-secret` = 0 命中** |

🔴 **10-04 批141 复测：上面那一表的行号是 09-22 当轮 `sed` 所见，今天逐文件现读已全部漂了**（值没变、行号漂 4~28 行）。
按 `AGENTS.md` §1「代码+实测」优先，⛔ 别照表里的 `:NNN` 跳读，**以本条现读为准**（取法：逐文件按行首 `^\s*<键>\s*:` 定位，
工装 `.qoder-tmp/b141-yml-lines.py`，输出 `.qoder-tmp/b141-yml-lines.txt`）：

| 键 | mall-portal（现 204 行） | mall-admin（现 155 行） | mall-gateway（现 178 行） | 表里旧值 |
|---|---|---|---|---|
| `token-name` | `:133` | `:104` | `:157` | `:129` / 同段 / `:129` |
| `token-prefix` | `:151` | `:122` | `:175` | `:147` / `:113` / `:149` |
| `is-read-cookie` | `:147` | `:118` | `:171` | `:143-145` 那组 |
| `is-read-header` | `:149` | `:120` | `:173` | 同上 |
| `token-style` | `:143` | `:114` | `:167` | `:139` / `:105` / `:141` |
| `timeout` | **`:135` = 604800** | **`:106` = 604800** | **`:159` = 2592000** | `:131` / `:97` / `:131` |
| `active-timeout` | `:137` | `:108` | `:161` | `:133` / `:99` / `:133` |
| `is-concurrent` | `:139` | `:110` | `:163` | `:135-137` 那组 |
| `is-share` | `:141` | `:112` | `:165` | 同上 |
| `jwt-secret-key` | `:155` | `:126` | 零命中（与表里那格一致 ✅） | `:151` / `:117` / 0 |

⚠️ **两处读数陷阱**（本批复测时踩到，⛔ 下次别再当成 sa-token 的寿命键）：
① `timeout` 在 portal `:44` 与 admin `:30` 还各有一枚，那是 **Hikari 的 `3000ms` 连接超时**，与登录态无关；
② 三枚键名相同的 `timeout` 里只有 sa-token 段那枚才是 7 天/30 天那件事（§6 表本来就在讲 sa-token，取数要按缩进层级认爹）。
🔴 **本条同时暴露 `AGENTS.md`/`plan/06` §10 那把行号尺子的一个洞**：它只认 `<路径或文件名>:N` 形状，
而这张表把文件名放在**表头**、行号写成裸 `:NNN` ⇒ 24 个引用一个都没进过尺子。修法见 `plan/06` §12。

- 🔴 **网关没有这把钥匙是现状而不是事故**，与 §3 的实测一致（Simple 模式下签名字不参与登录判定，网关那句 `checkLogin()` 查的是 Redis 会话键）。**别把它当缺陷去「补齐」**：补齐等于把 §3 ① 已被推翻的「三处不同步 = 全站 401」重新当回事。
- `timeout` 三条不齐全等：真正给用户发 token 的是 portal `/sso/login` 与 admin `/admin/login`，所以**登录态的实际寿命由服务侧的 604800 与 Redis 键 TTL 决定**；网关那条 2592000 只在网关自己 `login()` 时生效（本仓网关不登录任何人）。⚠️ 这条是**读码推断**，未实测「改网关 timeout 是否影响已发 token」。

## 7. 服务侧只兜「异常形状」，不兜鉴权（`T-40` 的产物）

| 文件 | 兜什么 | 输出 |
|---|---|---|
| `mall-portal/.../config/PortalSaTokenExceptionHandler.java:19-27` | `NotLoginException`（`StpMemberUtil.getSession()` 在无会员会话时抛） | `HTTP 200` + `code:401` + `log.warn` |
| `mall-admin/.../config/AdminSaTokenExceptionHandler.java:22-35` | `NotLoginException` → `code:401`；`NotPermissionException` → `code:403` | 同上 |

- 两个都是 `@ControllerAdvice` + **`@Order(0)`**，所以 `mall-common` 的 `GlobalExceptionHandler` 必须 `@Order(100)` 排在它们**之后**，否则更宽的 handler 会把专用响应抢掉（该类注释 + `docs/decisions.md` D39）。
- 🔴 **服务侧没有任何登录拦截器**（全仓 `grep -rn "addInterceptor|SaInterceptor"` 只剩 `StpMemberUtil.checkLogin()` 的定义本身 `mall-portal/.../util/StpMemberUtil.java:333-335`，无调用方）⇒ 绕过网关直连 `:8085`/`:8080` 时**请求会真的进业务代码**，这两个 advice 只保证返回形状是 401/403 而不是裸 500。真正的收口（内部鉴权凭据/端口暴露）是 **`T-13`，已移交运维**，本轮不动。

## 8. 写测试与自动化时的四条硬事实

1. ✅ **会员态只能由真 HTTP 分发产生**：本项目装 `SaTokenContextForThreadLocal`，上下文由 web 过滤器建立 ⇒ `RequestContextHolder` + `MockHttpServletRequest` 会抛 `SaTokenContextException: SaTokenContext 上下文尚未初始化`（栈 `StpLogic.login:464 → setTokenValueToStorage:224 → SaHolder.getStorage → SaTokenContextForThreadLocalStaff.getModelBox:73`）。正解是 `@AutoConfigureMockMvc`，样板 `SeckillConcurrencyIT`。取证 `error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md`（含 ✅ 解法段）。
2. ✅ **不要在测试里 `SaManager.setSaTokenContext(...)`** —— 进程级改写会污染同一 Spring 上下文的其它用例。
3. 🔴 **同名类陷阱**：`com.dev.mall.portal.util.StpMemberUtil`（portal）≠ `com.dev.mall.util.StpMemberUtil`（**mall-gateway**），import 错直接编译失败。
4. ✅ **`is-concurrent: true` + `is-share: false`** ⇒ 同一账号并发在线且每次登录发新 token（互不挤掉），所以并发用例是「每线程各登录一次」（A 用例 6 会员并发抢单能跑通就靠这条）。登录请求是 **form 参数不是 JSON**，响应取 `data.token` + `data.tokenHead("Bearer ")`。


## 停用 / 删除管理员即吊销会话（2026-10-13 批339）

**改前的洞**：`/admin/updateStatus/{id}?status=0` 与 `/admin/delete/{id}` 只调 `adminCacheService.delAdmin(id)` 清业务缓存，
而 `status` **只在 `login()` 读一次**，每个请求的守卫只是 `StpUtil.checkLogin()`（`AdminAuthWebConfig:91`），
票据又是 `application.yml:125-127` 的 `timeout: 604800`（7 天）+ `active-timeout: -1`（不做活跃续期）
⇒ 被停用或被删除的账号拿着旧票**还能用满 7 天**，直连后台端口时连网关的资源规则都不过。

**现在的口径**：

| 动作 | 触发 | 落点 |
|---|---|---|
| `update()` 且提交 `status=0` | 吊销该 `loginId` 的 Sa-Token | `UmsAdminServiceImpl#revokeAdminSession(id, "停用")` → `#logoutByLoginId(id)`（`StpUtil.logout(adminId)`）|
| `delete()` 删到行 | 同上，原因「删除」 | 同一条接缝 |
| 状态改回 `1` / 删不存在的 id | **不触发**（不误伤在职账号） | 判据②a/②b 钉住 |
| 吊销本身失败 | ⛔ 不静默：`LOGGER.error` + `code:500`「账号已停用，但吊销其在线会话失败…请重试或人工踢下线」 | 判据②c（重试是幂等的）|

**边界（必须知道再改）**：本仓 Sa-Token 虽是 JWT-Simple，但登录时 `StpUtil.login(admin.getId())` 并写了服务端会话
（`STP_ADMIN_INFO`），所以按 `loginId` 吊销确实能废掉旧票 —— 这一格由 `AdminSessionGuardIT#disablingRevokesTheLiveToken`
在容器里真证（真登录拿票 ⇒ 停用 ⇒ 同一张票打 `/admin/info` 变 `code:401`，并带「停用前能用」的空匹配对照）。
🔴 若哪天改成**纯无状态验签**（不查服务端会话），这条路会静默失效，那时必须换会话黑名单/短票 + 刷新令牌。

判据：`AdminCredentialAndSessionTest` 6 条（单测档没有 Sa-Token 上下文，静态门是哑的，所以钉「谁被触发」与「失败响亮」）
+ IT 1 格（真票失效）。同批另修一格：`/admin/list`、`/admin/{id}` **不再序列化 `UmsAdmin.password`**
（全仓零 `@JsonIgnore` ⇒ 改前任何登录管理员能整批拉走 BCrypt 散列离线破解）；清洗在**读侧**，
⛔ 不给 model 加注解 —— 那会连 `/admin/update` 的改密码请求体一起吃掉（`register` 里显式 `setPassword(null)` 才是这份代码的原意）。
