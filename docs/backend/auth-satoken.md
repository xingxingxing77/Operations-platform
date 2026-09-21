# 鉴权链：会员态与后台态（`StpMemberUtil` vs `StpUtil`）

> 2026-09-21 由 BUG-B2 收口时按**实测**写：所有判据都是当轮真跑真链路拿到的（改前/改后读数见 [../security-review.md](../security-review.md) §4）。

## 1. 一次请求在网关里的顺序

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

## 5. CORS

`GlobalCorsConfig.java:26-33`：来源清单读 `mall.cors.allowed-origin-patterns`，默认 `http://localhost:*,http://127.0.0.1:*` + `allowCredentials(true)`。改前是 `allowedOriginPattern("*")`，实测任意 Origin（如 `http://evil.example`）都会拿到回显的 ACAO + `Allow-Credentials: true` = 任意站点可带凭证读接口。**生产必须在 Nacos 的 mall-gateway 配置里换成运营给的域名清单**（`decisions.md` D31）。
