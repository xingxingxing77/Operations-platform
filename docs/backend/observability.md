# 可观测性现状：Trace / Zipkin / Sentinel

> 全部为 2026-09-20 实测。区分三态的标注规则见 `docs/README.md` 维护铁律 3。

## 1. 谁接了什么

| 模块 | Micrometer Tracing → Zipkin | Sentinel（MVC 层限流） | actuator |
|---|---|---|---|
| `mall-gateway` (8201) | ✅ 已接（提交 `10c3463`） | ❌ 未接（网关层流控另立任务，见 D11） | ✅ |
| `mall-portal` (8085) | ✅ 已接（`10c3463`） | ✅ **已接并实测**（本轮） | ✅ |
| `mall-admin` / `mall-search` / `mall-auth` / `mall-demo` | ❌ | ❌ | ✅（Boot Admin client 在） |

依赖与配置**全在模块本地 `application.yml`，未发布到 Nacos**：`mall-portal/pom.xml:22-32`（tracing 两件套 + sentinel starter，版本由 Boot 3.5 / SCA 2025.0.0.0 BOM 管，不写 `<version>`）；`mall-portal/src/main/resources/application.yml:8-13`（sentinel）、`:56-78`（tracing/actuator）、`:52-54`（`logging.pattern.level`）。

## 2. 链路追踪（已实测）

- 采样 `management.tracing.sampling.probability=1.0`（dev 全量），propagation 走 W3C 默认。
- 日志 traceId 靠 `logging.pattern.level` 注入，**不需要改 `mall-common/logback-spring.xml`**（它 include Boot 的 `defaults.xml` + `console-appender.xml`）。
- Zipkin 容器 `zipkin:9411`，`STORAGE_TYPE=mem` + `-Xmx512m` → **重启即空**，只用于开发期看链路，别当审计留痕。
- 实测跨服务连续：`/api/v2/services` → `["mall-gateway","mall-portal"]`；`/api/v2/dependencies` → `{"parent":"mall-gateway","child":"mall-portal","callCount":6}`。证据与当时踩的两条探测命令错误见 `logs/2026-09-20-seckill-comment-payment.md` §15。
- ⚠️ 只有 gateway 与 portal 在链上，其余模块的请求在第一跳就是断的（不是丢数据，是根本没埋点）。

## 3. Sentinel（本轮接入，四条判据全过）

**结论：纳入本期，未降级 Resilience4j。** 判据逐条证据见 `plan/2026-09-20-可观测性Sentinel限流spike结论.md`（该文件在 `plan/`，不入 git；本节是它的入库摘要）。

| 判据 | 结果 |
|---|---|
| 启动无 Bean 冲突 | ✅ `Started MallPortalApplication in 12.31 seconds`，日志 `ERROR` 0 条，`register SentinelWebInterceptor with urlPatterns: [/**]` |
| dashboard 能看到 mall-portal 注册 | ✅ `/app/mall-portal/machines.json` → `ip 192.168.100.1, port 8719, healthy true, version 1.8.9` |
| `count=1` QPS 规则下第 2 个并发请求被拒 | ✅ 8 并发 → 1×HTTP 200 + 7×HTTP 429；走网关同样；实时指标 `passQps=1, blockQps=7` |
| `/actuator/health` 仍 UP | ✅ 10 个组件全 UP（含新增 `sentinel` 组件） |

配置形态（`application.yml:8-13`）：

```yaml
spring.cloud.sentinel:
  eager: true                 # 启动即注册，不等第一个请求
  transport.dashboard: localhost:8858
  transport.port: 8719        # 固定命令端口，便于 dashboard 回连
```

### 3.1 使用方必须知道的四条

1. **拦截响应不是本仓的响应壳。** Sentinel 返回真 **HTTP 429** + `text/plain` 的 `Blocked by Sentinel (flow limiting)`；本仓业务响应一律 HTTP 200 + body `code`。→ 客户端**只按 HTTP status 判 429，绝不解析其 body**（`docs/api/README.md` 已记）。H5/后台的「请求过于频繁」提示分支**尚未做**，登记在 D18 的代价里。
2. **规则不持久，两侧都会丢。** 客户端重启后：从客户端读 `/v1/flow/rules` → `[]`，从 dashboard 内存仓库读 `/v2/flow/rules?app=mall-portal` → **也是 `[]`**。所以当前这套**只够开发和演示**，生产要接持久规则源（`spring.cloud.sentinel.datasource.flow.nacos.*` + 已缓存的 `sentinel-datasource-nacos:1.8.9`）。**授权已覆盖（2026-09-20 订正）**：用户授权的 Nacos 发布范围是 **7 组**新增键（`seckill.*` / `alipay.guard.*` / `alipay.refund.enabled` / `management.tracing.*`+`management.zipkin.tracing.endpoint` / `logging.pattern.level` / `spring.rabbitmq.listener.simple.*` / **`spring.cloud.sentinel.*`**，见 `plan/automation-queue.md` 铁律 5 与 D22）→ 规则持久化现在是**已授权、未排期**，不再是缺授权；本期仍未接，见 D17。
3. **资源名就是 MVC 原始路径**（`/seckill/grab`、`/seckill/sessions`），不带网关前缀。经网关访问 `:8201/mall-portal/seckill/sessions` 命中的是同一个资源，已实测。
4. **8719 是无鉴权 HTTP 接口**，宿主上 `LISTENING`（`netstat` 实测）。规则下发、指标查询都能直接调。容器化/跨网段部署前必须限制该端口的可达范围，否则限流开关外泄。

### 3.2 复现命令（Windows + Git Bash）

```bash
export MSYS_NO_PATHCONV=1                                  # 否则 / 开头参数被改写成 F:/Git/...
curl -s -c cookie.txt -X POST localhost:8858/auth/login -d "username=sentinel&password=sentinel"   # form，不是 JSON
curl -s -b cookie.txt -X POST localhost:8858/v1/flow/rule -H 'Content-Type: application/json' \
  --data-binary "@$(pwd -W)/flow-rule.json"                # 建规则；改是 PUT /v1/flow/save.json
```

dashboard 镜像：`bladex/sentinel-dashboard:1.8.9`（`docker.1ms.run` 前缀可拉），已 profile 化写进 `document/docker/docker-compose-observability.yml`（`--profile flow`），未改上游那份 `docker-compose-env.yml`。

## 4. actuator / health 的两个实测坑

- **`mall-mongo` 停着时 `GET :8085/actuator/health` 首查会挂 30s 以上**（mongo 组件走 server selection timeout，而不是快速失败）。用 `curl -m 10` 探它会拿到 `http=000`，**看起来像服务挂了，其实是环境** → 判据要么 `-m 45`，要么先把 `mall-mongo` 起起来。起容器后组件全 UP（含 `sentinel`）。
- **`/mall-portal/actuator/**` 在网关上是 401**（白名单不覆盖被路由的服务，见 `docs/architecture.md` 配置生效链）→ Prometheus 之类必须按服务端口直连抓，或先补网关白名单。

## 5. 明确没做

| 项 | 状态 |
|---|---|
| 网关层 Sentinel（`sentinel-spring-cloud-gateway-v6x-adapter` + `GatewayFlowRule`） | 未做，计划 C3 决策另立任务 |
| `mall-admin`/`mall-search` 等模块接入 | 未做（`mall-admin` 当前没起，无实测条件） |
| Nacos 持久规则源 | 未做（**已授权、未排期**）。`spring.cloud.sentinel.*` 已在用户授权的 7 组新增键内（D22），发布前把 diff 写进 `logs/` 并按四条硬条件执行即可；本期仍未接（D17） |
| Prometheus / Grafana | 未装（无面板需求，actuator + Spring Boot Admin 已覆盖，见 D10） |
| 生产阈值取值（`count` 该给多少） | 未定，属业务口径，与秒杀价/库存/限购数值同一批待用户拍板 |

## 6. 结构化请求日志（`WebLogAspect`）与凭据脱敏 —— ✅ 2026-09-22 00:0x 统一步验 Ⓒ 已实测（`T-38`/`T-37`/`T-39` 与搜索侧四条成立；`T-40附带` 不通过 ⇒ `T-43`；覆盖面缺口 ⇒ `T-44`）

> ✅ **2026-09-22 03:5x 收口 `T-44`**：新增配置 `mall.log.mask-data-result-uris`（默认 `/sso/getAuthCode`）——命中该 URI 时把响应体的 `data` 也当敏感键遮成 `******`，**不改默认敏感键表**（否则所有接口的 `data` 都会被遮）。纯函数侧两条单测在 `WebLogSanitizerTest`，行为侧实测见上面 §9 的对应行。

**谁在记**：`mall-common/log/WebLogAspect`（`@Order(1)`）以 `@Around` 包住控制器方法，把 `WebLog`（url/uri/method/**ip**/耗时/入参/返回值/`@Operation.summary`）以 INFO 级写出，并用 `Markers.appendEntries` 把同名字段带进 logstash 结构化字段。
**切点形状**（决定"哪些接口有日志"，非显而易见）：

```
execution(public * com.dev.mall.controller.*.*(..))            // mall-admin
|| execution(public * com.dev.mall.*.controller.*.*(..))        // mall-portal / mall-search 的 controller 包
|| execution(public * com.dev.mall.portal.seckill.*Controller.*(..))   // B6 补：秒杀没有 .controller. 这一段
```

| 事实 | 说明 |
|---|---|
| 落盘点 | `logback-spring.xml` 的 `FILE_DEBUG`（`:20-40`）与 `FILE_ERROR`（`:42-62`）滚动到 `${LOG_FILE_PATH}/{debug,error}/<app>-<date>-<i>.log`；root level 是 **DEBUG**（`:190`、`:211`）。所以「入日志」= 真的写进磁盘，不是只进 stdout |
| `ip` 字段改前恒空 | 改前取 `request.getRemoteUser()`（容器级认证主体名，本仓是 Sa-Token 应用态鉴权，容器层没有 Principal）→ 现改 `resolveClientIp()`：**默认只信 `getRemoteAddr()`**；`X-Forwarded-For` 只在 `mall.log.trust-forwarded-for=true` 时取第一跳（与 D27 同一条教训：网关没配 `trusted-proxies` 时客户端头原样透传） |
| 凭据脱敏 | `WebLogSanitizer.mask()` 递归入参与响应，命中敏感键写 `******`；判定 = **精确表 + 子串表**双闸（`password`/`authcode`/`token`/`tokenhead`/`secret*`/`accesskey*`/`sign(ature)`/`credential`… + `userPassword`/`refreshToken` 这类派生命名）。**返回新树**，就地改写会把 token 从响应里抹掉变成业务故障 |
| 截断 | 字符串值统一截到 `mall.log.max-value-chars`（默认 2000），尾部标 `...(truncated,N)`，防大响应（搜索结果页）撑爆文件。**注意**：它只截"写出去的字符串"，**不省序列化的开销** ⇒ 大响应域该关的是下面这条 |
| 响应体开关 | `mall.log.log-result`（portal/admin 默认 `true`；**mall-search 置 `false`**）⇒ 只记入参与耗时。搜索返回整页文档，`toJsonLike` 要把整棵对象树转出来才谈得上截断，开着不值当（D39） |
| 非 HTTP 线程守卫 | `RequestContextHolder` 为 null 时直接放行不记（放宽切点后必需：同包还有 `@RabbitListener` 与 `@Scheduled` 类） |
| `mall-search` 现在**有**请求日志 | 2026-09-21 D39 起：`MallSearchApplication` 用 `@Import({RequestParamGuardConfig.class, WebLogAspect.class})` 接上（它只扫 `com.dev.mall.search`，不 import 就拿不到 mall-common 的 Bean） |
| 级别 | `logback-spring.xml` 两处 `<root>`（`:190` logstash 分支、`:211` 本地分支）**已降到 INFO**，但显式保留 `<logger name="com.dev.mall" level="DEBUG"/>` —— 🔴 **MyBatis 的 SQL 日志走 mapper 接口所在包的 logger（`com.dev.mall.mapper.*`）**，只降 root 会连 SQL 一起干掉，那正是排障最需要的东西。临时提级不必重启：`/actuator/loggers/com.dev.mall` POST 改级别（该端点在暴露清单里；它的匿名写权限收掉与否属 B2 移交件） |

**异常兜底现状（T-40 只补了一半，故意的）**：`NotLoginException`→`code:401`、`NotPermissionException`→`code:403` 落在 `mall-portal/config/PortalSaTokenExceptionHandler` 与 `mall-admin/config/AdminSaTokenExceptionHandler`（各 `@Order(0)`，因为 mall-common 的 `GlobalExceptionHandler` 无 `@Order` = LOWEST_PRECEDENCE；sa-token 不在 mall-common 的依赖里，公共 advice 写不了这两个 handler）。
🔴 **没有给 `Exception` 加 catch-all**：那会把 `NoResourceFoundException`/`HttpRequestMethodNotSupportedException` 一并接成 `HTTP 200 + code:500`，直接推翻 B1 已实测的「dev 端点关闭时 `paySuccess` 返回 HTTP 404」，并让 405/400 失去语义 ⇒ 逐类登记属对外契约决定，已交用户。
