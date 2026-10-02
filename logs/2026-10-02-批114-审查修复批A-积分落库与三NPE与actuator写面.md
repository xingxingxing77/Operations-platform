# 批114 · 审查修复批A：积分落库 / 三处 NPE / actuator 写面（2026-10-02 18:20~19:2x · C 档）

**批次**：批114 —— 用户 18:1x 令「审查本项目前后端代码看是否有 bug，先修后端高危档（批A）」；上一棒会话的批112/113 于 18:17 收口（队列 18:17:31 最后写入）⇒ 本批领 114 号。
**档位**：C 档（只起本机 Docker 27.5.1 引擎，Testcontainers 自起自收；**零业务 JVM、零 node**）。
**会话**：`trae-1002-batchA-review-fix`。

## 现象 / 要解决什么

用户令先做一轮前后端代码审查（6 路并行只读审查 + 对重点发现逐条复读行号核验，覆盖 mall-dev 8 模块 / mall-ai / mall-agent-web / mall-admin-web / mall-app-web）。审查判「有 bug，其中一条是真实资损」，用户裁**先修批A（后端高危）**：

1. **P0（资损）**：`oms_order.use_integration` 永不落库 —— 下单用掉的积分在取消/超时后**永不退还**。
2. **P1（崩溃）**：下单收货地址不存在/非本人 ⇒ NPE 裸 500；admin `getCurrentAdmin`/`logout` 会话缺 `adminInfo` ⇒ NPE 裸 500（T-22 同族 admin 半边）；admin `update` 不存在 id ⇒ NPE 裸 500。
3. **P1（暴露面）**：gateway/admin 的 `/actuator/**` —— 写面 `loggers` 匿名可改日志级别；「拦截器是否覆盖 actuator」批28 当时只有假设，需**实测定案**。

## 排查过程

1. **P0 根因（读码 + 全仓 grep）**：`OmsPortalOrderServiceImpl.generateOrder` 里 `order.setUseIntegration(...)` 只出现在 `orderMapper.insert(order)` **之后**（全仓仅此一处 setter）⇒ 该列恒 NULL；而扣分（`memberService.updateIntegration`）是真落库的 ⇒ 退分分支（`cancelOrder:500`、`cancelOneTimeOutOrder:444`）读 DB 值恒为 null、条件恒 false。修法：把该 setter 移到 insert 前（一行搬移，扣分时机不动）。
2. **地址 NPE**：`memberReceiveAddressService.getItem()` 按「当前会员」过滤、传不存在/非本人的 id 返回 null，`address.getName()` 直接 NPE。修法：判空 `Asserts.fail("收货地址不存在，请重新选择")`（与相邻 `请选择收货地址！` 同口径）。
3. **admin 两处 NPE**：与批105 会员侧同一修法 —— 判空后抛 `NotLoginException`（由 `AdminSaTokenExceptionHandler` 转 HTTP 200 + code:401）；`update` 判空后 `Asserts.fail("用户不存在")`。
4. **actuator 实测定案（两法）**：① javap（Boot 3.5.14 `spring-boot-actuator-autoconfigure`）—— `WebMvcEndpointManagementContextConfiguration` **从不**给端点映射 `setInterceptors`，用户 MVC 拦截器只挂在 `WebMvcConfigurationSupport` 建的映射上 ⇒ 覆盖不到 actuator；② IT 探针一手读数（临时探针，读数固化进判据注释后删除）：匿名 `GET /actuator/info` = **200**、`GET /actuator/metrics` = **200**（覆盖不到，坐实）、`GET /actuator/health` = 200（白名单）、`POST /actuator/loggers`（已摘除） = **401**（经 `/error` 兜底被登录守卫接住，**非 200**）。⇒ 修法：把 `loggers` 从 **mall-admin 与 mall-gateway** 两处 `management.endpoints.web.exposure.include` 摘掉（**写面**确定性关闭，不依赖框架拦截语义）；gateway 白名单对 `/actuator/**` 的"穿透"事实写进 yml 注释（`SaTokenConfig` 只对四个服务前缀做登录校验）。
5. **反夹具串味（本批新踩）**：P0 判据首跑红 —— 前置读到 `807` 而非 `800`：`getCurrentMember()` 是**缓存读优先**，别的用例（P-23 的 paySuccess 入账 +7）把旧实体重新缓存进来了。修法：用例起手 `memberCacheService.delMember(MEMBER_ID)`（已注明理由）。⇒ 同族纪律：**动 `ums_member` 夹具的用例，先删缓存再回读**。
6. **变异证明（5 发）**：M1 摘掉 insert 前 setter ⇒ P0 判据红（`use_integration` 读到 null）；M2 摘地址判空 ⇒ 红（`NullPointerException: ...getName() because "address" is null`，与改前逐字相同）；M3/M4/M5 摘 admin 三处判空 ⇒ `AdminSessionGuardIT` **3/3 全红**（`UserDto.getId() because "userDto" is null` ×2 + `UmsAdmin.getPassword() because "rawAdmin" is null`）。全部逐字还原后复跑回绿。

## 交付物

- **生产（4 文件）**：`mall-portal/.../OmsPortalOrderServiceImpl.java`（setter 前移 + 地址判空）、`mall-admin/.../UmsAdminServiceImpl.java`（两处 NotLoginException + update 判空 + import）、`mall-admin/src/main/resources/application.yml`（exposure 摘 loggers + 注释）、`mall-gateway/src/main/resources/application.yml`（同 + 白名单注释更正）。
- **测试（3 文件）**：`OrderCalcAndIdempotencyIT` **+2**（P0 落库与退分 / 地址判空；另 +1 缓存清理注入）、`AdminAuthGuardIT` **+1**（判据4d loggers 不可写）、**新建 `AdminSessionGuardIT`**（3 条：info/logout 破会话 401、update 不存在 id 业务失败 + 阳性对照）。
- **文档**：`docs/api/member-order.md`（generateOrder 行：积分落库口径 + 判据指针）、`docs/security-review.md`（T-13 行追加批114 实测定案）。
- **台账**：`plan/05` T-13 行、`plan/08` 卡·批114、队列状态头 + `plan/queue-archive-状态头.md`（旧六键原文搬出）、本日志 + `logs/README.md` 索引行。

## 一手读数

| 项 | 读数 |
|---|---|
| portal `OrderCalcAndIdempotencyIT`（全类） | **Tests run: 17, F=0, E=0** / 60.65 s / BUILD SUCCESS / 01:15 min（`.qoder-tmp/bA-portal-final.log`）⇒ 该类 15→17 |
| portal 变异 M1+M2（两发同跑） | **2 tests: 1 Failure + 1 Error**（`.qoder-tmp/bA-portal-mutation.log`）；M2 的异常串与批A 前逐字相同 |
| admin `AdminSessionGuardIT`（新类） | **3/3 绿** / 187.2 s（首跑）；**最终合跑 3/3 绿**（`.qoder-tmp/bA-admin-final.log`） |
| admin `AdminAuthGuardIT`（含判据4d） | **8/8 绿** / 45.79 s（final）；首跑判据4d 读到 **401**（预期 404 ⇒ 按实测改成 `isIn(401,404)` 并把读数固化进注释） |
| admin 变异 M3+M4+M5 | **3 tests: 0 Failure + 3 Errors**（全红，`.qoder-tmp/bA-admin-mutation.log`） |
| 默认门禁 `mvn -o test` | **297** = 32+0+68+31+156+0+10，**BUILD SUCCESS / 01:07 min**（`.qoder-tmp/bA-gate.log`）⇒ 基线不回退（本批判据全带 `@Tag("integration")`） |
| IT 合跑基线 | 分模块读数：portal 147→**149**（+2）、admin 34→**38**（+1+3）、search 4 ⇒ 合跑应为 **191**（**推算**；下一枪三模块合跑必须校。类数 32→33） |
| javap 证据 | `WebMvcEndpointManagementContextConfiguration`（Boot 3.5.14）**零** `setInterceptors`/`Interceptor` 引用（`.qoder-tmp/javap-actuator.txt`） |

## 三分法

- ✅ **已实测（一手读数）**：P0 落库与取消退分（17/17 含新判据；变异红）、地址判空（+变异红）、admin 两处会话 NPE 与 update NPE（3/3 + 变异 3/3 全红）、admin 判据4d、门禁 297、javap 覆盖判定、`info/metrics` 匿名 200 与 `loggers` 401 两项探针读数。
- 🟡 **已修未实测**：`mall-gateway` exposure 摘 `loggers` —— 本批无 gateway IT、未起网关 JVM ⇒ 只有配置与代码级证据。**恢复后第一条命令**：`ssh -fN mallcloud` → 起 gateway（runbook §1 口径）→ `curl -s -o /dev/null -w "%{http_code}" -X POST http://localhost:8201/actuator/loggers/com.dev.mall -H "Content-Type: application/json" -d '{"configuredLevel":"TRACE"}'` ⇒ 期望 **非 200**（端点不存在；旧行为是 200 可写）。
- ⚪ **非代码问题 / 待用户口径**：actuator **读面**（`info/metrics/threaddump` 匿名 200 已实测）与 Boot Admin 采集口径（「带 token 还是白名单」）—— 批28 已挂、本批实测定案后仍**未处置**，见队列 `next_run_hint`。

## 环境与停净

本批只跑 maven（默认门禁 + 两组 IT，Testcontainers 容器由 ryuk 自起自收）；**未起任何业务 JVM / node**；Docker 引擎（27.5.1）在本批开工前就由用户/上一棒起着，**保持原样未动**。无遗留进程；`plan/.automation.lock` 收口删除。

## 附录 · 审查遗留清单（未修；均已给出行号证据，下一棒按此续）

**后端 P2（mall-dev）**：ES 深分页 —— `RequestParamGuardInterceptor` 只限 `pageNum≥1` 无上界（`mall-common/.../RequestParamGuardInterceptor.java:40-43`）⇒ 匿名 `GET /mall-search/esProduct/search?pageSize=100&pageNum=101` 撞 ES 窗口可能 500（ES 默认 `max_result_window=10000` 需一条实测）；购物车 `quantity` 未校验（`OmsCartItemServiceImpl:48-69`，null 合并分支拆箱 NPE）；券 `listByProduct` NPE（`UmsMemberCouponServiceImpl:196-198`）；热搜配额键仅首次设 TTL（`SearchHotwordServiceImpl:74-77`）。
**mall-ai**：`rerank_server/server.py:104` 缺 `MALL_INTERNAL_TOKEN` 时 fail-open（默认绑 127.0.0.1 危害有上限）；`app/llm.py:43-45` `last_usage` 单例并发串账（需并发实测）；`app/java_client.py:206/245/270` json 解析异常逃逸 + 4xx 被重试；`jobs/embedding_job.py:82-154` 单页 100，语料超量会把有效向量当 `gone` 真删。
**前端三仓**：mall-admin-web 明文口令落 `localStorage` 并回填（`src/stores/user.ts:25,64` + `login/index.vue:51`）；mall-app-web 提交订单无防重（`createOrder.vue:105,251-263`，可生成两单）；mall-agent-web 定时器无清理（`HomeView.vue:66-69`）、token 存储 `JSON.parse` 无 try（`utils/auth.ts:70`）。
**legacy**：`mall-monitor` 硬编码默认口令 `macro/123456`（`SecuritySecureConfig.java:74-81`）⇒ 建议登记 `plan/05` 交用户（改环境注入）。