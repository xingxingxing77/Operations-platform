# admin 鉴权变更单（`T-13` 本体）—— D52 代价① 的归属解法 · **纸面件，未执行**

> 状态：**待用户点头**。`AGENTS.md` §2 明令 `T-13` 已移交运维、不许借机执行 ⇒ 本文件只交到「一句话就能开工」为止，**没有动任何代码**。
> 来源：2026-09-24 14:1x 用户裁决 ①「（D52/D53 的代价）要找到解决方案」。批24/25 解掉了 D53 的三个代价；
> D52 代价①（页面那条 `DELETE /sku/delete/{pid}/{skuId}` 匿名可写）**根因不在批22**——是整个 `mall-admin` 没有鉴权。

## 1. 现证：两半都已经在了，中间没接

| 环节 | 读数 | 位置 |
|---|---|---|
| 服务端已引入 sa-token 三件依赖 | `sa-token-spring-boot3-starter` / `sa-token-redis-jackson` / `sa-token-jwt` | `mall-admin/pom.xml:50/54/62` |
| 服务端已配好 token 名与有效期 | `token-name: Authorization`、`timeout: 604800`、`active-timeout: -1` | `mall-admin/src/main/resources/application.yml:93-99` |
| **但没有任何拦截器注册** | `grep -rn "SaInterceptor\|checkLogin\|addInterceptor" mall-admin/src/main` 命中只有 `RequestParamGuardConfig` 与 `InternalAuthConfig` 两处**非登录**守卫 | 同上模块 `config/` |
| 后台前端**每个请求已经在带** `Authorization` | `config.headers.Authorization = token`（从 pinia 的 `userStore.userInfo.token` 取） | `mall-admin-web/src/utils/http.ts:15-19` |

⇒ 结论：这不是"要新造一套鉴权"，是**把已经有的一半接上**。前端不用改，页面照常工作；不带 token 的请求从"能干活"变成 401。

## 2. 改动形状（一处新增，零处修改）

`mall-admin/src/main/java/com/dev/mall/config/SaTokenWebConfig.java`（新）：
`WebMvcConfigurer#addInterceptors` 注册 `SaInterceptor`，`addPathPatterns("/**")` + 下面第 3 节的白名单；
执行体只做 `StpUtil.checkLogin()`。与 `InternalAuthConfig`（`/internal/**`）互不重叠：`/internal/**` 走内部凭据，走不进登录校验。

🔴 三条实现约束（都是本仓踩过的）：
1. 顺序：`RequestParamGuardConfig`、`InternalAuthConfig`、本条三者都往 `addInterceptors` 里加 ⇒ 新加一条**不许改另两条的 path 集合**，
   否则 `/internal/**` 会既被要内部凭据又被要登录态（两套凭据打架，故障形态是"看运气谁能过"）。
2. 宿主类必须是 bean 且注解在实现类上（§8：本仓两次因"注解在接口上/类不是 bean"误判过）。
3. 失败体照 `InternalAuthInterceptor` 那套：`HTTP 401` + `CommonResult.failed(UNAUTHORIZED, ...)`，
   且**不带默认值兜底**（fail-loud，见 D41 口径）。

## 3. 白名单（逐条列，每条给理由）

| 放行 | 端点 | 理由 | 不给放行的后果 |
|---|---|---|---|
| 登录 | `POST /admin/login`（`UmsAdminController:61`） | 拿 token 的那一发 | 永远登不进去 |
| 健康检查 | `GET /actuator/health` | 探针/编排要用；`exposure.include` 已收在 `health,info,metrics,loggers,threaddump`（`application.yml:44`） | 容器被判定不健康 |
| 服务间内部口 | `/internal/**` 全前缀 | 由 `X-Mall-Internal-Token` 自己守（`InternalAuthInterceptor.PATH_PATTERN:39`） | admin↔search 那条 Feign 链路直接断 |
| **待定（要用户点）** | `POST /admin/register`（`:45`） | 后台是否对外开放注册是**业务口径**，不是技术口径 | 若不该开放却放行了 = 任何人可自助建后台账号 |

🔴 明确**不放**的（现状本来就匿名可写，接上鉴权后应当变 401）：`/sku/update/{pid}`、`/sku/delete/{pid}/{skuId}`（D52 代价① 的那两条）、
`/product/update/{id}`、`/file/upload`（`T-36` 已从匿名白名单摘掉）、以及 `home/*`、`brand/*`、`oms/*` 等全部业务口。

## 4. 会被这次改动打断的调用面（执行前逐条自查）

1. **四张 admin IT**：`ProductUpdateGuardIT`、`SkuDeleteGuardIT`、`MinioUploadEchoIT`、`EsSyncFailLogIT` 用 MockMvc 直发，不带登录态 ⇒ 全 401。
   处置：判据里显式带一个"已登录"的 seam（`StpUtil.login(...)` 在测试夹具里造 token，或 IT profile 下关掉这条拦截器并**在日志里写明"这条判据没覆盖鉴权本身"**——不许拿关掉的读数当真验过）。
2. **`.qoder-tmp/b21-e2e.py`、`b21-failpath.py`** 等真 HTTP 探针（直连 `:8080`）⇒ 要加 `Authorization` 头。
3. **经网关 `:8201`** 的调用：网关自己那套白名单不变，但落到 admin 之后还要过一次登录校验 ⇒ `mall-gateway` 的路由测试与 `docs/architecture.md` 的端口白名单段要同步。
4. **`SearchIndexFeignConfig` 那条 admin→search 的出向链路不受影响**（改的是 admin 的入向）。

## 5. 判据（每条都要带变异，按 §6 铁律）

| # | 判据 | 变异（把守卫摘掉必须红） |
|---|---|---|
| 1 | 不带 `Authorization` 调 `GET /product/list` ⇒ **HTTP 401**（本仓 portal 是 `200 + body code:401`，admin 这条要的就是**真 401**，两个码都读） | 摘掉 `SaInterceptor` 注册 ⇒ 红 |
| 2 | 带**伪造** token ⇒ 401（不是 500） | 把 `checkLogin` 换成"只要头非空就放行" ⇒ 红 |
| 3 | 登录拿到的 token 能过 1 的同一发（**阳性对照**，反证类判据不带正向对照等于没测） | — |
| 4 | `/admin/login`、`/actuator/health`、`/internal/**` 三者在**无登录态**下依旧不被本拦截器拒（白名单真的生效） | 白名单少写一条 ⇒ 对应那条红 |
| 5 | D52 代价① 收口：不带凭据的 `DELETE /sku/delete/{pid}/{skuId}` 从"能删"变成 401，且 `SkuDeleteGuardIT` 的三条语义不变 | 摘守卫 ⇒ 判据 5 红且 IT 面暴露 |

## 6. 回滚与上线顺序

- **回滚 = 一行**：把 `SaTokenWebConfig` 的注册注释掉（或 `admin.auth.enabled=false` 配置门控，🔴 **默认 true**；门控只是回滚通道，不是特性开关——别拿它当"可以先不配"的理由）。
- 上线顺序：应用滚动 → 立刻用第 5 节判据 1/3/4 各打一发热验 → 观察后台页面首屏与商品保存两条链路。
- 数据侧零动作：不改表、不改 Nacos、不动 Sa-Token 的 JWT 模式（D46 已定：维持 Simple 模式，签名不承重）。
  🔴 换密钥/清会话那套是 `T-15` 的独立议题，本条**不借机做**。

## 7. 与既有账的关系（避免被当成重复劳动）

- `docs/security-review.md` 的 `T-13`：本文件就是它的**执行件**；用户撤销移交 ⇒ 另开一批（暂名批28）按第 2/3 节落地并补第 5 节判据。
- `D52` 代价①：落地后该行翻成「已被批28 闭合」；`docs/api/product-admin.md` §1 那句「与 `/sku/update/{pid}` 同一档：admin 自身无登录鉴权」同时作废。
- `docs/decisions.md` D50（Nacos 免请示）**不覆盖本条**——本条是代码变更不是配置发布。

## 8. 未验边界（照实写，不当已完成）

本文件**全部是纸面**：第 1 节的四个读数是 grep/文件现证，第 2~6 节没有一条跑过。
谁执行谁负责把第 5 节五条判据跑出真实读数，并按 §6 六件套回写。

---

## 9. 补录（批231，2026-10-07）：`/error` 从守卫白名单排除 —— 错误分发那趟没有 Sa-Token 上下文

批88 真后端验证实测：任何错误都会经容器的 ERROR 分发再进一次 MVC 拦截链
（栈：`AdminAuthWebConfig$AdminLoginInterceptor.preHandle:85` ← `StandardHostValve.custom` → `ApplicationDispatcher.forward` → `/error`），
而那一趟 Sa-Token 上下文未初始化 ⇒ `checkLogin` 抛 `SaTokenContextException`，把**任意** 400/500 放大成 Tomcat HTML 500
（两例：`type=NaN` 的 400 与 feign 503）。
**批231 修法**：`WHITE_LIST` 增 `"/error"`（一条，带机制注释）；`/error` 不做登录校验也不泄内容
（Boot 默认错误体仅 timestamp/status/error/path，`include-message=never`）。
判据 = `AdminAuthGuardIT` 判据6「GET /error 不被守卫拒」（类 8→9；变异摘掉该行 ⇒ 1/1 FAILURE）；
成对读数 = 400 类 `text/html(Tomcat 体)` → `application/json {status:400…}`、匿名 `/error` 401(守卫) → 放行、
`SaTokenContextException` 日志 9 行 → 0；门禁 `mvn -o test` 417 不回退。
⚠️ 本文 §8「未验边界」写于纸面阶段；批28 已执行（判据 `AdminAuthGuardIT`），本条是该守卫的第二笔行为变更。
⚠️ 观测点风险（本批学习面）：同一拦截器在 MockMvc（判据 4d：401）与真实容器 ERROR 分发（批88：500/HTML）表现不同——
当年 4d 的注释把前者当成了全部事实，已就地更正。
