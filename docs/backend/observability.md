# 可观测性现状：Trace / Zipkin / Sentinel

> §3 ~ §3.8 为 2026-09-20 起各批实测；§1 覆盖表与 §2 追踪/存储口径在 2026-12-17 T-P3 更新，新增代码/配置项与真栈未验证项分开标注（读数见 `docs/testing.md` §165）。区分三态的标注规则见 `docs/README.md` 维护铁律 3。

## 1. 谁接了什么

| 模块 | Micrometer Tracing → Zipkin | Sentinel（MVC 层限流） | actuator |
|---|---|---|---|
| `mall-gateway` (8201) | ✅ 已接（提交 `10c3463`；brave+zipkin-reporter，`management.tracing/zipkin`，dev 采样 1.0） | ❌ 未接（网关层流控另立任务，见 D11） | ✅ |
| `mall-portal` (8085) | ✅ 已接（`10c3463`；brave+zipkin-reporter，`management.tracing/zipkin`，dev 采样 1.0） | ✅ **已接并实测**（§3） | ✅ |
| `mall-admin` (8080) | ✅ 已接（L1c；brave+zipkin-reporter，`management.tracing/zipkin`，dev 采样 1.0） | ✅ **已接并实测**（§3.7） | ✅（Boot Admin client 在） |
| `mall-search` (8081) | ✅ 已接并真栈实测（T-P3：brave+zipkin-reporter、`management.tracing.sampling.probability=1.0`、`management.zipkin.tracing.endpoint`；真实 `/esProduct/search` 后 Zipkin `/api/v2/services` 出现 `mall-search`，与 gateway 同 trace 形成跨服务边） | ✅ **已接并实测**（§3.7） | ✅（Boot Admin client 在） |
| `mall-ai` | ⚠️ 自定义 Zipkin v2 导出器（`mall-ai/app/tracing.py`）：仅部署/Nacos 配置 `mall.ops.trace.zipkin-endpoint` 时导出，且仅 `/ops/**` 带合法 `traceparent` 的请求起 span；endpoint 空 = 只传播不导出（本次真栈未启动 mall-ai，部署/Nacos 真值待复核；协议未改） | ❌ 不适用（非 Java/Sentinel） | ✅（FastAPI `/health`、`/ready`，非 Boot actuator） |
| `mall-auth` / `mall-demo` | ❌ 未接 | ❌ 未接 | ✅（Boot Admin client 在） |

Java 侧的 tracing/sentinel 依赖与配置在模块本地 `application.yml`（版本由 Boot / SCA BOM 管，不写 `<version>`）；`mall-ai` 的 `mall.ops.trace.zipkin-endpoint` 走 Nacos / 环境变量，不在本地 yml。具体位置与验证命令见 `docs/operations/runbook.md` §13。

## 2. 链路追踪（已实测 + T-P3 更新口径）

- 采样 `management.tracing.sampling.probability=1.0`（dev 全量），propagation 走 W3C 默认；gateway / portal / admin / search 本地 `application.yml` 均按此配置，prod 由环境/Nacos 覆盖。
- `gateway`/`portal` 的 Zipkin endpoint 写死 `http://localhost:9411/api/v2/spans`；`admin`/`search` 用环境占位 `${ZIPKIN_ENDPOINT:http://localhost:9411/api/v2/spans}`（与现有服务同端口，不写凭据）。
- 日志 traceId 靠 `logging.pattern.level` 注入（gateway / portal / admin 已配；`mall-search` T-P3 只加 tracing/zipkin 两键，未加 logging pattern）；**不需要改 `mall-common/logback-spring.xml`**（它 include Boot 的 `defaults.xml` + `console-appender.xml`）。
- Zipkin 容器 `cm-zipkin`（`openzipkin/zipkin:3`，`127.0.0.1:9411:9411`）：`document/docker/docker-compose-commerce-mind.yml` 已设 `STORAGE_TYPE=elasticsearch`、`ES_HOSTS: http://elasticsearch:9200`（指向现有 `cm-es`，ES 8.12；zipkin 3.6.1 实测可写入/读回）。2026-12-17 真栈验证：临时同配置容器 `t-p3-zipkin` 重启后 `/api/v2/services` 仍为 `mall-admin/mall-gateway/mall-portal/mall-search`，`service-map` 仍返回同批节点与边；索引由 Zipkin 在 ES 自建（`zipkin-span-YYYY-MM-DD`），不建 MySQL 库，不改变 `restart:"no"`/内存上限/仅本机绑口。⛔ 仍只用于开发期看链路，别当审计留痕。
- 2026-09-20 实测（历史读数）：`/api/v2/services` → `["mall-gateway","mall-portal"]`；`/api/v2/dependencies` → `{"parent":"mall-gateway","child":"mall-portal","callCount":6}`。证据与当时踩的两条探测命令错误见 `logs/2026-09-20-seckill-comment-payment.md` §15。
- T-P3（2026-12-17）补齐 `mall-search` 的 Brave→Zipkin 代码/配置；`mall-ai` 仅确认导出器口径与配置键（不改协议、不改代码）。真栈实测（`docs/testing.md` §165）：经网关向 portal/search 发真实请求后，`/api/v2/services` 出现 `mall-admin / mall-gateway / mall-portal / mall-search`，admin `GET /ops/observability/service-map` 返回 4 个节点与边 `mall-gateway→mall-portal (2)`、`mall-gateway→mall-search (1)`；Zipkin（ES 存储）重启后同批节点/边仍可读。`mall-ai` 未在本轮真栈启动（按需项），其 endpoint 部署真值仍待环境复核。

## 3. Sentinel（本轮接入，四条判据全过）

**结论：纳入本期，未降级 Resilience4j。** 判据逐条证据见 `plan-archive/support/2026-09-20-可观测性Sentinel限流spike结论.md`（该文件在 `plan/`，不入 git；本节是它的入库摘要）。

| 判据 | 结果 |
|---|---|
| 启动无 Bean 冲突 | ✅ `Started MallPortalApplication in 12.31 seconds`，日志 `ERROR` 0 条，`register SentinelWebInterceptor with urlPatterns: [/**]` |
| dashboard 能看到 mall-portal 注册 | ✅ `/app/mall-portal/machines.json` → `ip 192.168.100.1, port 8719, healthy true, version 1.8.9` |
| `count=1` QPS 规则下第 2 个并发请求被拒 | ✅ 2026-09-20 记的是 8 并发 → 1×200 + 7×429。🔴 **2026-09-23 03:1x 复跑不可复现**：同一资源、同一条 `count=1,grade=1` 规则，8 路瞬时并发 = **5×200 + 3×429**（经网关那次 = **7×200 + 1×429**），而**同一秒内串行 6 发 = 6×429**、间隔 1.2s 后连发 5 次 = `200,429,429,429,429`。⇒ QPS 规则在**瞬时并发**下是近似的（多线程读到同一份 pass 快照），**串行下精确**。**要「N 路并发恰好 M 单」这种断言，得用 `grade=0`（线程数）或 DB/Redis 守卫，不许拿 QPS 规则当并发正确性证据** |
| `/actuator/health` 仍 UP | ✅ 10 个组件全 UP（含新增 `sentinel` 组件） |

配置形态（`application.yml:8-13`）：

```yaml
spring.cloud.sentinel:
  eager: true                 # 启动即注册，不等第一个请求
  transport.dashboard: localhost:8858
  transport.port: 8719        # 固定命令端口，便于 dashboard 回连
```

### 3.1 使用方必须知道的四条

1. **拦截响应不是本仓的响应壳，而且**🔴 **连 `Content-Type` 都没有**。2026-09-23 03:1x 经网关抓到的完整响应头是逐字这几条：`transfer-encoding: chunked`、`Vary: Origin` / `Vary: Access-Control-Request-Method` / `Vary: Access-Control-Request-Headers`、`Date:`，**没有 `Content-Type`**（直连 `:8085` 同样没有）⇒ 本节旧稿写的「+ `text/plain`」**不成立**，那是照 Sentinel 源码里 `DefaultBlockExceptionHandler` 的默认实现推的，本机这套走的是 MVC 拦截器那条路。body 仍是纯文本 `Blocked by Sentinel (flow limiting)`（`http.client` 一手读数）。→ 客户端**只能按 HTTP status 判 429，绝不解析其 body、也不要按 `Content-Type` 判**。✅ **H5 侧提示分支已做并端到端实测**（`mall-app-web/src/utils/http.ts:117-124` 的 `res.statusCode === 429` 分支 ⇒ `uni.showToast('人太多了，稍后再试')`；页面级 DOM 读数见 `docs/security-review.md` §12）⇒ D18 代价里那条「尚未做」已兑现。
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

### 3.3 🔴 不经过 dashboard、直接对客户端下发规则（2026-09-23 03:1x 实测，**判据用这条**）

上面 §3.2 那两条走 dashboard 的命令要登录态、要回连，链路长。判据只需要「规则在客户端内存里生效」，所以**打客户端自己的命令口更短也更权威**：

```bash
# 关键：参数名是 data=，不是 rule=（ModifyRulesCommandHandler 的 @CommandMapping desc 原文：
#   "modify the rules, accept param: type={ruleType}&data={ruleJson}"，见 sentinel-transport-common-1.8.9-sources.jar）
curl -s -X POST localhost:8719/setRules --data-urlencode "type=flow" --data-urlencode "data@rule.json"
curl -s "localhost:8719/getRules?type=flow"        # ← 唯一可信的判据：读回必须非 []
```

三条实测纪律：
1. **`setRules` 回 `success` 不携带任何信息** —— 参数名写错（`rule=`）、JSON 写成非法值、甚至**整个 `data` 参数缺失**，三种都回 `success`。取证：`~/logs/csp/sentinel-record.log.<date>.0` 里对应的是 `Receiving rule change (type: flow): null`，随后 `getRules` 读回 `[]`、打流量全 `200`。**⇒ 「下发成功」这句话不许当判据，只有 `getRules` 读回非空算数。**
2. **参数名写错时静默成功**：09-23 02:1x 那批就是栽在 `rule=` 上，据此把 ① 判成了「dashboard↔客户端注册链路的环境问题」并转 blocked —— 🔴 **该结论已被本轮推翻**：客户端命令口、URL 限流上下文（`:8719/tree` 里能看到 `sentinel_spring_web_context` 下挂着 `/seckill/sessions`）、规则下发、真 429 全链路一次通过，**没有任何环境阻塞**。
3. **规则只活在这个 JVM 进程里**（D17）⇒ 停 JVM 即消失，不需要「还原」，但也**不许把上一批的读数当本批的前提**，每批都要重新 `setRules` + 读回。


## 3.4 网关层 Sentinel + Nacos 持久规则源（批305 · 2026-10-11 已实测）

> ✅ **2026-10-12 批316 更新：网关侧路由级限流当前在生效**（三判据 + 轻流量读数全过，见 `plan/08` 卡·G1 结案块与 `docs/testing.md` §124）。**历史（批315 警示）**：路由级 Sentinel 条目在 10-11 20:51 起的一族进程里**静默**不再创建、规则不拦；该坏态在重建 + Nacos 重启后**不复现、根因未归因**。**防复发**：`mall-gateway` 的 `config/SentinelScgStartupCheck.java` 把「规则 N 条 / 0 条(WARN)」写进启动日志 —— 再出现时 grep `[sentinel-scg]`。

**分层分工（写死，⛔ 不留「各拦一半、谁也说不清谁拦的」）**：

| 层 | 拦什么 | 粒度 | 资源名 | 规则源 |
|---|---|---|---|---|
| **网关**（`mall-gateway`，批305 新增） | 洪峰进网关即挡，省下游与路由开销 | **路由粒度**（routeId，如 `mall-portal`） | `routeId` | **Nacos**（重启不丢） |
| `mall-portal` MVC 层 | 绕过网关直连 `:8085` 时的细粒度 | **路径粒度**（如 `/seckill/sessions`） | MVC 资源名 | **Nacos**（批306 已接，dataId `mall-portal-flow-rules.json`） |

🔴 **为什么网关只到路由粒度**（本批踩过、别重复）：SCG 过滤器的资源名取自
`GATEWAY_ROUTE_ATTR.get().getId()`（`sentinel-spring-cloud-gateway-v6x-adapter:1.8.9`
`SentinelGatewayFilter` 字节码现证），**不是请求路径**。实测：即使把 `GatewayApiDefinitionManager`
的 API 分组 `seckill_api -> /seckill/**` 注册好、`GatewayApiMatcherManager` 的 matcher map 里也确实有它，
`GatewayFlowRule(resourceMode=CUSTOM_API_NAME, resource=seckill_api)` **仍不生效** —— 网关指标里的资源名
始终是 `mall-portal`。⇒ 路径级 `/seckill/**` 在网关拦不了，由 portal MVC 层承担。

**配置**（`mall-gateway/src/main/resources/application.yml`）：
```yaml
spring.cloud.sentinel:
  eager: true
  transport: { dashboard: localhost:8858, port: 8719 }   # 客户端命令口 8719
  datasource.flow.nacos:
    server-addr: localhost:8848
    dataId: mall-gateway-flow-rules.json                  # 规则本体（阈值），group=DEFAULT_GROUP
    groupId: DEFAULT_GROUP
    data-type: json
    rule-type: gw-flow                                    # ⇒ GatewayFlowRule
```
依赖（`mall-gateway/pom.xml`，版本由根 pom 的 `spring-cloud-alibaba-dependencies:2025.0.0.0` 管）：
`spring-cloud-starter-alibaba-sentinel`、`spring-cloud-alibaba-sentinel-gateway`、`sentinel-datasource-nacos`。
⚠️ **`spring.cloud.sentinel` 段必须挂在 `spring.cloud` 下**（与 `gateway`/`data` 平级）——
落错一级（落到 `spring` 或 `spring.cloud.data` 下）会被**静默忽略**：数据源不建、规则数为 0、**不报错**。
本批自己踩过这一格（判据：`GatewayRuleManager.getRules().size()==0` 且网关环境里搜不到
`spring.cloud.sentinel.datasource.*` 属性）。

**规则文件**（仓内镜像 = `config/gateway/mall-gateway-flow-rules.json`，Nacos dataId 同名）：
```json
[{ "resource": "mall-portal", "resourceMode": 0, "grade": 1,
   "count": 1, "intervalSec": 1, "controlBehavior": 0, "burst": 0, "maxQueueingTimeoutMs": 500 }]
```
🔴 **改阈值只需改 Nacos 这条 dataId**（网关下个拉取周期生效，**不必重启**）—— 这正是接数据源的目的（D17）。

**判据读数**（2026-10-11 20:3x，网关 `:8201` 单跑；portal 未起 ⇒ 放行的请求打到空下游 → 503）：
- 秒杀口 `/mall-portal/seckill/sessions` 8 并发 → **`429 429 429 429 429 429 429 503`**
- 负向对照 `/mall-search/**`（无规则）8 并发 → 全 `503`（未被限流）
- **持久化判据**：网关**重启后**规则仍在（`GatewayRuleManager.getRules().size()==1`）⇒ 从 Nacos 载入，不是内存态
- 429 响应形状：真 **HTTP 429** + `Content-Type: application/json` +
  body `{"code":429,"message":"Blocked by Sentinel: ParamFlowException"}`（Sentinel 网关默认 handler；
  ⛔ 客户端只按 HTTP 状态码判，D18 —— 不解析这条 body）

## 3.5 portal MVC 层规则源接 Nacos（批306 · 2026-10-11 已实测）

**代码/配置改动**：
- `mall-portal/pom.xml`：+`sentinel-datasource-nacos`（starter 只带 datasource 抽象、不带 Nacos 实现）。
  🔴 **必须同时排除 `nacos-logback-adapter-12`** —— 本仓 `spring-cloud-starter-alibaba-nacos-discovery`
  自己就排除了它（其 pom 的 exclusion 原文），而本依赖在 pom 里**比 discovery 更靠前** ⇒ 不排除则 Maven 取这份
  无排除的 `nacos-client`，去找本地仓**不存在**的 `nacos-logback-adapter-12-3.0.3.jar`（只有 pom）⇒ **离线构建直接失败**。
- `mall-portal/src/main/resources/application.yml`：`spring.cloud.sentinel` 下 +`datasource.flow.nacos.*`
  （dataId `mall-portal-flow-rules.json`、`rule-type: flow`）。dashboard 段**保留**（观测面）。
- Nacos dataId `mall-portal-flow-rules.json` @ DEFAULT_GROUP（仓内镜像 `config/portal/mall-portal-flow-rules.json`）。

**规则形状**（标准 `FlowRule`，MVC 资源名 = 请求路径）：
```json
[{ "resource": "/seckill/sessions", "limitApp": "default", "grade": 1,
   "count": 1, "strategy": 0, "controlBehavior": 0, "clusterMode": false }]
```

**判据读数**（2026-10-11 20:3x，portal 直连 `:8085`，绕过网关以隔离两层）：
- 串行 6 发 `/seckill/sessions` → **`200 429 429 429 429 429`**（真 HTTP 429 + `Blocked by Sentinel (flow limiting)`）
- 负向对照 `/seckill/session/1/goods`（无规则）串行 6 发 → 全 `200`
- 服务端 `~/logs/csp/sentinel-block.log` 出现 `2026-10-11 20:38:16|1|/seckill/sessions,FlowException,default,,|5,0`
- **持久化判据**：portal **重启后**规则仍在（同一串行 6 发再现 `200 + 5×429`）⇒ 从 Nacos 载入，不是内存态
- ⚠️ **瞬时并发下 QPS 规则是近似的**（多线程读到同一份 pass 快照，本仓 `docs/backend/observability.md` §3 早有实测记录）：
  本批 8 并发一度读到 `8×200`，改**串行**取准 ⇒ 要「N 路恰好 M」这种断言得用 `grade=0`（线程数）或 DB/Redis 守卫。
- 门禁 **449 / BUILD SUCCESS / 25.182 s**，零失败（改动只在 portal 依赖与配置，单测档不变）。

## 3.6 生产阈值定稿（批307 · 2026-10-11）

**取值原则**：阈值是**容量推导**的工程量，不是业务拍脑袋值 —— 无压测数据时按「单实例容量 × 业务规模」给保守初值，并**标明待压测校准**（企业级的正确姿势：先有可复现的取值依据，再被压测反推修正，⛔ 不留演示值）。

| 层 / 资源 | `count`（QPS） | 依据 |
|---|---|---|
| 网关 `mall-portal`（路由级） | **600** | **端到端实测**峰值 **855 rps**（并发 8，经网关）⇒ 取 ~70% 留头寸（原估 800 已达峰值 94%，太贴） |
| portal `/seckill/sessions` | **800** | **直连实测**峰值 **1229 rps**（并发 8）⇒ 取 ~65% |
| portal `/seckill/pass` | **500** | **直连实测**峰值 **761 rps**（并发 8）⇒ 取 ~66% |
| portal `/seckill/grab` | **50** | 🔴 **写路径实测**饱和 ≈**71 rps**（c=32）；单次抓单 **≈31 ms @c=1**（≈读路径 3.8 ms 的 **8 倍**）⇒ 取 ~70% |

⛔ **不设规则的**：`/seckill/session/{sessionId}/goods` 这类**含路径变量**的端点 —— MVC 资源名会把路径变量展平成「每个 id 一个资源」，规则锚不住。

**容量实测（批308 · 2026-10-11，本机 dev 实例；有界异步压测器 `.qoder-tmp/b308/loadgen.py`，5 s/档）**：

| 并发 | 直连 portal rps | 直连 p50/p95 | 经网关 rps | 经网关 p50/p95 |
|---|---|---|---|---|
| 1 | 243 | 3.8 / 6.4 ms | — | — |
| 2 | 512 | 3.8 / 4.9 ms | 318 | 5.9 / 9.3 ms |
| 4 | 818 | 4.5 / 7.5 ms | 620 | 6.2 / 8.2 ms |
| **8** | **1229** ← 峰 | 5.6 / 12.0 ms | **855** ← 峰 | 8.5 / 16.0 ms |
| 16 | 856 ↓ | 8.2 / 70.1 ms | 697 ↓ | 12.9 / 71.5 ms |
| 32 | 676 | 24.7 / 155 ms | 497 | 30.6 / 217 ms |
| 64 | 719 | 59.4 / 270 ms | — | — |

⇒ **拐点在并发 8**，再往上吞吐反降、延迟爆炸（典型过饱和）。经网关比直连低约 30%（多一跳）。

**写路径实测（批309 · 2026-10-11，本机 dev 实例；`/seckill/grab` 每会员每场只能成功一单 ⇒ 用 191 个临时测试会员一次性并发打）**：

| 并发 | `/seckill/grab` 达成 rps | p50 / max (ms) |
|---|---|---|
| 1 | 20 | 31 / 31 |
| 2 | 37 | 45 / 45 |
| 4 | 50 | 52 / 65 |
| 8 | 60 | 75 / 115 |
| 16 | 65 | 118 / 217 |
| 32 | **71**（饱和） | 224 / 391 |

⇒ **写路径饱和 ≈71 rps**（读路径的 ~1/17），拐点约在 c=8~16（p50 在 c=16 破 100 ms）。
`/seckill/pass` 同法实测**峰值 761 rps @c=8**（只写 Redis，比写路径轻一个量级）。

**两条结构性事实（做写口压测前必须知道）**：
1. 🔴 **每个会员每场只能抓一单** —— `oms_seckill_purchase` 的唯一约束 + `SeckillTradeService:153` 的**先查后判**，与该场 `flash_promotion_limit` 无关（实测：把 limit 抬到 100000 仍 `LIMITED/-3`）。⇒ 写口压测**只能造 N 个真实测试会员**（一批一次性用户），不能靠"一个用户狂点"。
2. 🔴 **MQ 不在位会污染读数**：`sendDelayCancel` 在请求线程上，RabbitMQ 缺位时每单都走失败分支（实测 128 次 `秒杀延迟取消消息发送失败`）⇒ 压测前**必须把 MQ 起起来**。

⚠️ **口径边界（别把它当生产容量）**：① 压测器与目标进程**同机争 CPU** ⇒ 读到的是容量**下界**；② 本机是 16 GB dev 机、与 Docker 等共享 ⇒ **生产校准必须在专用环境做**；③ ~~只压了**读路径** `/seckill/sessions`；`/seckill/grab`…、`/seckill/pass`…均未压测，那两个值是估值（已在表里标红）~~ 🔴 **2026-10-12 批327 更正（本句写于批307、错在没随 308/309 更新）**：读/写路径**均已压测** —— `/seckill/grab` 饱和 **71 rps**、`/seckill/pass` 峰值 **761 rps**（见上两表）；仍然真的两条边界：压测器与目标**同机**（读到的是下界）、**生产校准须专用环境**（一键替换程序见 `docs/operations/production-capacity-calibration.md`）。

**已验证的口径**（2026-10-11 批307/308）：
- 两侧规则**从 Nacos 载入**：portal `:8719/getRules?type=flow` 直读进程内真值 = `grab200 / pass300 / sessions800`。
- **阈值真驱动行为、且改 Nacos 即生效（不必重启）**：把 `/seckill/sessions` 临时降到 `count=2` ⇒ 串行 6 发 `200 200 429 429 429 429`；网关侧同法（`mall-portal` 降 `count=2` ⇒ 出现 429）⇒ 各自恢复生产值后轻流量全通过。
- **压测时须先摘限流**（把 `count` 临时拉到极大），否则测到的是限流器不是容量 —— 本批就是这么做的。
- 最终态：Nacos 两枚 dataId 读回 = 上表值（仓内镜像 `config/gateway|portal/*-flow-rules.json` 与之一致）。

⚠️ **`transport.port: 8719` 写死**：两个 JVM 跑在同一宿主会**撞口**（本批验证时 portal 与网关只能先后停起、各自才读到自己的规则）。容器化部署各占独立 IP 不撞；**单宿主多 JVM 的开发场景**要给其中一方改端口（`-Dcsp.sentinel.api.port=<port>`）。


## 3.7 `mall-admin` / `mall-search` 接入 Sentinel（批310 · 2026-10-11 已实测）

> 🔴 **2026-10-12 批317 更新（RL3 第一层）**：`/admin/login` 的规则从「全局 20/s（`limitApp=default`）」改为「**每来源 20/s（`limitApp=other`）**」，并新增来源解析器 Bean（`AdminRequestOriginParser`，来源 = TCP 对端地址，🔴 刻意不读 XFF —— D27）。运行期回读 + 双源判据 + 两发变异见 `docs/testing.md` §125 与 `plan/08` 卡·RL3 注记。⚠️ 经网关转发时 origin = 网关地址（单桶）⇒ 按客户端分桶属第二层；多源攻击者按 IP 数线性放大配额上限。

**改动**（形制照 `mall-portal`）：
- `mall-admin/pom.xml`、`mall-search/pom.xml`：+`spring-cloud-starter-alibaba-sentinel` + `sentinel-datasource-nacos`
  （均带 `nacos-logback-adapter-12` 排除，理由同 §3.5）。
- 两个 `application.yml`：`spring.cloud.sentinel`（`eager` + `transport.dashboard` + `datasource.flow.nacos`），
  dataId 分别 `mall-admin-flow-rules.json` / `mall-search-flow-rules.json`。
- 规则仓内镜像：`config/admin/mall-admin-flow-rules.json`、`config/search/mall-search-flow-rules.json`。

🔴 **`transport.port` 四服务错开**（批307 记过"单宿主多 JVM 撞口"）：`portal`/`gateway` = **8719**、
`admin` = **8720**、`search` = **8721**。

**判据读数**（2026-10-11 21:1x）：
| 服务 | 资源 | 规则的 Nacos 载入 | 行为（真 429） |
|---|---|---|---|
| `mall-admin` | `/admin/login`（count=20） | `:8720/getRules?type=flow` 回读 ✓ | 串行 25 发 → 出现 `429`（其余 `415`：登录口要 JSON，我发的 form） |
| `mall-search` | `/esProduct/search`（count=300） | `:8721/getRules?type=flow` 回读 ✓ | c=8 打 1.5 s → **474×200 + 121×429** |

**阈值已校准（RL2 · 2026-10-12 实测）**：

| 资源 | 实测峰值 | 定值 | 依据 |
|---|---|---|---|
| `/esProduct/search` | **597 rps**（c=16；c=1/2/4/8 = 69/178/374/566） | **420** | 峰 ×70%（原 300 是拍的值） |
| `/admin/login` | **≈145 rps**（c=32/64 = 137/145 平台；**BCrypt 是瓶颈**，c=1 时 73 ms/次） | **20（保留）** | 实测容量是 20 的 7 倍 ⇒ 20 **不是**容量值而是**防爆破取向**的保守值，保留；真正的按来源限流归 **RL3** |

🔴 **测 `/admin/login` 必须用「真实账号 + 错口令」**：用**不存在的账号**会停在「找不到该用户」——**BCrypt 根本没跑**，量出来是 1330 rps 的假快路径；换成 `admin` + 错口令后掉到 145 rps（差 9 倍）。⚠️ 用错口令本身**零副作用**（`Asserts.fail` 在 `insertLoginLog` **之前**，不写库、无锁号）⇒ 这一格不需要 D92 备份。

🔴 **`transport.port` 会被"抢占后自动 +1"**（RL2 现证）：配置写 `admin=8720 / search=8721`，但本机 8720 被另一个 java 进程先占 ⇒ **admin 实际绑 8721、search 实际绑 8722**（`netstat -ano` 现证）。⇒ **判据别只认固定端口**：要么先反查端口归属，要么按「该 JVM 的 PID 实际 LISTEN 的那个 87xx」读。

## 3.8 登录口「来源轴」的两层（RL3）—— 第一层已落，第二层「甲」被实测否决（批325 · D101）

**第一层（批317 已交）**：`/admin/login` 的 Sentinel 规则 `limitApp=default → other` + `AdminRequestOriginParser`（来源=`getRemoteAddr()`）
⇒ 已配置来源之间彼此隔离（直连两源各 20/s；经网关时 origin=网关地址，单桶）。

**第二层「甲（可信代理）」= 实测否决（批325）**：原计划"网关键 + admin 取 XFF 末跳"被四条现场测量推翻 ——
SCG 4.3.4 的 `trusted-proxies` 只在客户端**没带** XFF 时填入真实对端，**带了的一概原样透传**；
若 admin 据此采信末跳，伪造值即成桶键（E1 复现：`peer=192.168.100.1 xff=8.8.8.8 ⇒ 8.8.8.8`）。
⇒ 解析器机制已升级并判过（可信集+全量头行末跳+IP 守卫，判据 9 条），但 `mall.security.trusted-proxies`
**默认留空**（行为与批317 逐字相同）；分桶改进要等"真 LB 代洗 / 网关自建 sanitizing filter"两条启用路径之一被拍板。
**完整测量表 / 爆炸半径表 / 乙（Redis 多维）设计** = `docs/decisions.md` **D101**；读数 `docs/testing.md` §131。

🔴 **2026-10-12 批329 更新：启用路径 b 已落地（D101 执行）** —— `mall-gateway` 新增 `ForwardedHeadersSanitizer`：客户端携带的 `X-Forwarded-For` 一律**丢弃并改写为本跳对端**（order 压在内置过滤器之后）；admin 侧 trusted 值（本机 dev `192.168.100.1`）只活在 Nacos。活体四判据全过：经网关两源各自真值 / 经网关伪造行 **0 条** / 直连伪造仍被忽略 / **A(.2)30 并发 21×200+9×429 且同窗 B(.3) 全 200**（「打满只挡自己」经网关复现）。⚠️ ~~`mall-search` 热搜去重仍 `getRemoteAddr()`（D27），翻它属独立件。~~ ⇒ 🔴 **2026-10-13 批332 已翻**（那件"独立件"已做完）：`mall-search` 新增 `config/SearchClientIpResolver`，口径与 admin 的 `AdminRequestOriginParser` **逐条同形**（对端 ∈ `mall.security.trusted-proxies` 才取 XFF **末跳**；不可信/无头/非 IP 字面量 ⇒ 退回对端；缺省空集 ⇒ 恒取对端 = 与翻面前逐字相同）⇒ 热搜去重标识恢复**每客户端粒度**。活体：可信集空时两源经网关共用一枚 `quota:192.168.100.1`，填上网关地址后变成 `quota:127.0.0.2` / `quota:127.0.0.3` 两枚；直连伪造 `8.8.8.8` 进桶键**命中 0**。dev 真值同样**只活在 Nacos**（`mall-search-dev.yaml`，577→743 B）。单测 11 条 + 变异两发（M1 摘可信集 ⇒ 红 2 / M2 末跳改首跳 ⇒ 红 3），门禁 **474 → 485**。读数见 `docs/api/search.md` §6.6 与 D27/D101 的批332 注记。⛔ ~~**仍属另一格、本批未动**：日志面旋钮 `mall.log.trust-forwarded-for` 三个服务都还是 `false`（`WebLogAspect.java:61` 取的是 XFF **第一跳**，与来源轴的末跳口径不同 ⇒ 打开前要单独裁）。~~ ⇒ 🔴 **2026-10-13 批334 已裁并落地**：日志面并进同一口径（对端 ∈ `mall.security.trusted-proxies` 才取 XFF **末跳**，否则退回对端），三服务 `trust-forwarded-for` 翻 `true`；活体经网关两行记 `ip=127.0.0.2/127.0.0.3`（对照同屏 `peer=192.168.100.1`）、直连伪造记对端；门禁 498。见 **D101 批334 块**。

## 4. actuator / health 的两个实测坑

- **`mall-mongo` 停着时 `GET :8085/actuator/health` 首查会挂 30s 以上**（mongo 组件走 server selection timeout，而不是快速失败）。用 `curl -m 10` 探它会拿到 `http=000`，**看起来像服务挂了，其实是环境** → 判据要么 `-m 45`，要么先把 `mall-mongo` 起起来。起容器后组件全 UP（含 `sentinel`）。
- **`/mall-portal/actuator/**` 在网关上是 401**（白名单不覆盖被路由的服务，见 `docs/architecture.md` 配置生效链）→ Prometheus 之类必须按服务端口直连抓，或先补网关白名单。

## 5. 明确没做

| 项 | 状态 |
|---|---|
| 网关层 Sentinel（`sentinel-spring-cloud-gateway-v6x-adapter` + `GatewayFlowRule`） | ✅ **2026-10-11 批305 已做并实测**（路由粒度真 429 + 正负对照 + 跨重启持久化），见 §3.4。⚠️ 只到**路由粒度**，路径级 `/seckill/**` 归 portal MVC 层 |
| `mall-admin`/`mall-search` 模块接入 | ✅ **2026-10-11 批310 已接入并实测**（两者 MVC 层挂 Sentinel + Nacos 规则源，见 §3.7）。⚠️ 阈值是**未校准占位值**，须按 §3.6 的方法实测后定 |
| Nacos 持久规则源 | ✅ **双侧已接（D17 收口）**：网关侧 = 批305（dataId `mall-gateway-flow-rules.json`，`rule-type: gw-flow`，见 §3.4）；portal MVC 侧 = 批306（dataId `mall-portal-flow-rules.json`，`rule-type: flow`，见 §3.5）。两侧都是「改 Nacos 即生效、重启不丢」 |
| Prometheus / Grafana | 未装（无面板需求，actuator + Spring Boot Admin 已覆盖，见 D10） |
| 生产阈值取值（`count` 该给多少） | 未定，属业务口径，与秒杀价/库存/限购数值同一批待用户拍板 |

## 6. 结构化请求日志（`WebLogAspect`）与凭据脱敏 —— ✅ 2026-09-22 00:0x 统一步验 Ⓒ 已实测（`T-38`/`T-37`/`T-39` 与搜索侧四条成立；`T-40附带` 不通过 ⇒ `T-43` 🔴 **该缺口已于同日 03:5x 修并实测，别再按「不通过」读这一节**：`GlobalExceptionHandler.java:50-51` 收 `DataAccessResourceFailureException`/`TransientDataAccessResourceException`/`RedisConnectionFailureException`/`ResourceAccessException` 一族回 `HTTP 200 + code:500 + 固定文案`，取证见 `docs/decisions.md:265`；覆盖面缺口 ⇒ `T-44`）

> ✅ **2026-09-22 03:5x 收口 `T-44`**：新增配置 `mall.log.mask-data-result-uris`（默认 `/sso/getAuthCode`）——命中该 URI 时把响应体的 `data` 也当敏感键遮成 `******`，**不改默认敏感键表**（否则所有接口的 `data` 都会被遮）。纯函数侧两条单测在 `WebLogSanitizerTest`，行为侧实测见上面 §9 的对应行。

> ✅ **2026-09-23 批17（拍板 #8/#9「日志两件」）**：① `mall-search` 请求日志**只 controller 层**——`MallSearchApplication` 已挂 `@Import(WebLogAspect.class)`（D39），切点（见下）只收三层 controller 包 + `*Controller` 后缀，同包的 `@RabbitListener`/`@Scheduled` 类靠「`RequestContextHolder` 为 null 时放行」拦住；**不进 logstash**——Nacos dataId `mall-search-dev.yaml` 的 `logstash.enableInnerLog: false` ⇒ 不建 logstash appender，只落本地文件。② `logs/java/` **保留策略**：`SizeAndTimeBasedRollingPolicy` **按大小滚动**（`LOG_FILE_MAX_SIZE`，默认 10MB）+ `maxHistory` **留 7 天**（`LOG_FILE_MAX_HISTORY` 默认值 **30 → 7**，改的是 `mall-common/logback-spring.xml` 两处 `FILE_DEBUG`/`FILE_ERROR`）。🔴 `maxHistory` 是 **logback 自身属性**（读配置时解析），Nacos 下发不了 ⇒ 本批**没有 Nacos 发布动作**，不适用 D22 四条硬条件。判据 `LogbackRetentionConfigTest`（common，2 条）用 Boot 的 `LogbackLoggingSystem` 加载真实 `logback-spring.xml` 读回生效值，变异证明：改回 30 / 放宽切点各咬一条，还原后 2/2 绿。

**谁在记**：`mall-common/log/WebLogAspect`（`@Order(1)`）以 `@Around` 包住控制器方法，把 `WebLog`（url/uri/method/**ip**/耗时/入参/返回值/`@Operation.summary`）以 INFO 级写出，并用 `Markers.appendEntries` 把同名字段带进 logstash 结构化字段。
**切点形状**（决定"哪些接口有日志"，非显而易见）：

```
execution(public * com.dev.mall.controller.*.*(..))            // mall-admin
|| execution(public * com.dev.mall.*.controller.*.*(..))        // mall-portal / mall-search 的 controller 包
|| execution(public * com.dev.mall.portal.seckill.*Controller.*(..))   // B6 补：秒杀没有 .controller. 这一段
```

| 事实 | 说明 |
|---|---|
| 落盘点 | `logback-spring.xml` 的 `FILE_DEBUG`（`:20-40`）与 `FILE_ERROR`（`:42-62`）滚动到 `${LOG_FILE_PATH}/{debug,error}/<app>-<date>-<i>.log`；root level 已降 **INFO**（`:190`、`:211`），显式保留 `com.dev.mall=DEBUG`（同下面「级别」行）。所以「入日志」= 真的写进磁盘，不是只进 stdout |
| 保留与滚动 | 同上两处 `rollingPolicy` 是 `SizeAndTimeBasedRollingPolicy`：**按大小滚动** `maxFileSize=${LOG_FILE_MAX_SIZE:-10MB}` + **留 7 天** `maxHistory=${LOG_FILE_MAX_HISTORY:-7}`（2026-09-23 批17 拍板 #9，改前默认 30）。这两个是 logback 属性，只认系统属性/环境变量，**不能从 Nacos 下发**（要改默认值就改 `logback-spring.xml`） |
| `ip` 字段改前恒空 | 改前取 `request.getRemoteUser()`（容器级认证主体名，本仓是 Sa-Token 应用态鉴权，容器层没有 Principal）→ 现改 `resolveClientIp()`：**默认只信 `getRemoteAddr()`**；`X-Forwarded-For` 只在 `mall.log.trust-forwarded-for=true` 时取第一跳（与 D27 同一条教训：网关没配 `trusted-proxies` 时客户端头原样透传） |
| 凭据脱敏 | `WebLogSanitizer.mask()` 递归入参与响应，命中敏感键写 `******`；判定 = **精确表 + 子串表**双闸（`password`/`authcode`/`token`/`tokenhead`/`secret*`/`accesskey*`/`sign(ature)`/`credential`… + `userPassword`/`refreshToken` 这类派生命名）**+ 字段级注解**三闸（🔴 2026-09-24 批19 剩余半边，提交 `007cc2b`：`WebLogSanitizer.java:114-211` 的 `annotatedSensitiveKeys()` 从本次请求的**实参**与**响应**对象图里收集被 `@SensitiveField` 标注的字段名并进敏感键集合，由 `WebLogAspect.java:157-161` 挂上；深度/节点上限 `MAX_ANNOTATED_DEPTH=6`/`MAX_ANNOTATED_NODES=500`）。🔴 **注解与名字表并存、不是替代**（`SensitiveField.java:18-23` 的理由：`/sso/login` 入参是 `@RequestParam`、响应是 `Map<String,String>`，两端无可标注字段），运维侧补表口 `mall.log.sensitive-keys` 照旧（`WebLogAspect.java:68-69`）。判据 = `WebLogSanitizerTest` 三条新断言（`:185` 标注字段无表名也遮 / `:207` 未标注的兄弟字段保持明文 = 阳性对照 / `:218` 注解不替代 Map 载荷的内置表）；09-24 09:0x 复跑该类 **11/11 绿**、门禁 106。**返回新树**，就地改写会把 token 从响应里抹掉变成业务故障 |
| 截断 | 字符串值统一截到 `mall.log.max-value-chars`（默认 2000），尾部标 `...(truncated,N)`，防大响应（搜索结果页）撑爆文件。**注意**：它只截"写出去的字符串"，**不省序列化的开销** ⇒ 大响应域该关的是下面这条 |
| 响应体开关 | `mall.log.log-result`（portal/admin 默认 `true`；**mall-search 置 `false`**）⇒ 只记入参与耗时。搜索返回整页文档，`toJsonLike` 要把整棵对象树转出来才谈得上截断，开着不值当（D39） |
| 非 HTTP 线程守卫 | `RequestContextHolder` 为 null 时直接放行不记（放宽切点后必需：同包还有 `@RabbitListener` 与 `@Scheduled` 类） |
| `mall-search` 现在**有**请求日志 | 2026-09-21 D39 起：`MallSearchApplication` 用 `@Import({RequestParamGuardConfig.class, WebLogAspect.class})` 接上（它只扫 `com.dev.mall.search`，不 import 就拿不到 mall-common 的 Bean） |
| 级别 | `logback-spring.xml` 两处 `<root>`（`:190` logstash 分支、`:211` 本地分支）**已降到 INFO**，但显式保留 `<logger name="com.dev.mall" level="DEBUG"/>` —— 🔴 **MyBatis 的 SQL 日志走 mapper 接口所在包的 logger（`com.dev.mall.mapper.*`）**，只降 root 会连 SQL 一起干掉，那正是排障最需要的东西。临时提级不必重启：`/actuator/loggers/com.dev.mall` POST 改级别（该端点在暴露清单里；它的匿名写权限收掉与否属 B2 移交件） |

**异常兜底现状（T-40 只补了一半，故意的）**：`NotLoginException`→`code:401`、`NotPermissionException`→`code:403` 落在 `mall-portal/config/PortalSaTokenExceptionHandler` 与 `mall-admin/config/AdminSaTokenExceptionHandler`（各 `@Order(0)`，因为 mall-common 的 `GlobalExceptionHandler` 无 `@Order` = LOWEST_PRECEDENCE；sa-token 不在 mall-common 的依赖里，公共 advice 写不了这两个 handler）。
🔴 **没有给 `Exception` 加 catch-all**：那会把 `NoResourceFoundException`/`HttpRequestMethodNotSupportedException` 一并接成 `HTTP 200 + code:500`，直接推翻 B1 已实测的「dev 端点关闭时 `paySuccess` 返回 HTTP 404」，并让 405/400 失去语义 ⇒ 逐类登记属对外契约决定，已交用户。


## 7. mall-ai 侧车的 trace 上报（Langfuse）—— 批132（乙）已落机制，观测面**默认关闭**

Java 侧那套是 Micrometer→Zipkin（§1~§2）；Python 侧车这一侧走 **Langfuse**（D68 第 2 条把它排到最后）。
批132 落的是**机制**（不依赖任何服务、离线可验），真起栈与 UI 读数属甲（见 `plan/09` §2.1 第 7 行）。

| 面 | 现在接在哪 | 没配会怎样 |
|---|---|---|
| 装配 | `main.lifespan` → `app.state.langfuse = build_client(settings)` | 🔴 三键缺任一 ⇒ `build_client` 回 **None** ⇒ 观测面整格关闭，**对话链路照常**（⛔ 不是启动失败：那三键刻意不进 `REQUIRED_KEYS`，否则批66 现证的「配齐五键起得来」会回归） |
| 调用点 | `main.py` 的 `/chat/stream` 两处收尾（`event_stream` 的 `finally` + 零生成的 `plain_stream`），全仓唯一出口 | 摘掉调用点 ⇒ 判据⑦ 当场红（M5 实测） |
| 桥接件 | `mall-ai/app/langfuse_report.py`（`TRACE_ID_SHAPE` / `build_client` / `report_turn`） | `report_turn` **永不抛出**；未配 ⇒ 零发 |
| 配置键 | Nacos `mall-ai-dev.yaml`：`mall.ai.langfuse.{host,public-key,secret-key}`（在 `config.py` 的 `OPTIONAL_KEYS`） | 🔴 **2026-10-12 批324：已配**（host/public 走 Nacos → **mall-dev 独立 project**；secret 走 env）；旧记留痕 —— **曾**「dev 现在没配：三件要等甲建独立 project」；⛔ 不进仓库、不进日志（`fingerprint()` 只报 host 与「齐不齐」） |

### 7.1 探针③ 的读数（2026-10-03 21:0x 实测，`langfuse==4.15.4`，本机 venv）

卡·批69 那句「A1 探针③ = `Langfuse 4.15.4` 的 `@observe` 导入路径」从 09-28 推迟到今天才有读数：

- ❌ `from langfuse.decorators import observe` ⇒ **`ModuleNotFoundError`**（v2 那条路在 4.x 里已经不存在）
- ✅ `from langfuse import observe` ⇒ 可用
- `langfuse.create_trace_id` **顶层没有**；`Langfuse.create_trace_id(*, seed=None)` 在**类上**，同 seed 出同 id（确定性）
- 🔴 `Langfuse` 类上**没有** `start_span` / `start_as_current_span` / `update_current_trace` —— v4 的入口叫 **`start_observation`**，
  返回的 observation 才有 `.update()` / `.end()` / `.trace_id`。⇒ ⛔ 别照 v2/v3 的教程抄，v4 内部也动过面。

**trace id 的形状是硬约束**（这条决定了 D68 第 3 条能不能成立）：必须是 **32 位小写十六进制**。两发对拍实测：

| 送进去的 id | SDK 行为 | 后果 |
|---|---|---|
| `uuid4().hex`（32 hex，= 现在 `done.traceId` 的形状） | `observation.trace_id` **逐字等于**传入值 | ✅ 关联键成立，⛔ **不需要改 traceId 的生成方式**，契约字段一个字符没动 |
| `str(uuid4())`（36 位带连字符） | WARN `not a valid 32 lowercase hex … **Ignoring trace ID**`（关 tracing 的那条路径上直接 `ValueError`） | 🔴 **静默另起一条 trace** ⇒ 日志里那个 trace_id 与 UI 里那条再也对不上，而且**不报错** |

⇒ 所以守门必须写在**递出去之前**（`TRACE_ID_SHAPE`），⛔ 不能指望 SDK 拒 —— 它"拒"的方式是当作没这回事。

### 7.2 副作用的分寸（为什么落点在 `finally`、为什么永不抛出）

- 🔴 `report_turn` 里那圈 `try/except` 不是装饰：M2 把 `except Exception` 收窄成 `except ValueError` 之后，
  替身客户端抛的 `RuntimeError` 就**外抛到请求路径上**了（判据⑤ 当场红）。与批79「入账不许打断主流程」同族 ——
  观测面挂了就是挂了，对话该成的还得成。
- 落点在 `finally`：探针⑥ 现证客户端 RST 走的是**任务取消**那条通道（`CancelledError`，`is_disconnected()` 轮询不触发），
  `done` 帧发不出去也要留这一笔，否则"用户走了"与"模型断了"两种形状在 trace 里分不开。
- ⚠️ **零生成那一支刻意不报 `usage`**：`state.llm.last_usage` 是**应用级可变量**，而那一轮压根没打模型 ⇒
  读它会把**上一轮**的 token 记到这一轮头上。宁可缺这一格，也不要一条假的成本读数。
- ⚠️ **本批只落 turn 级节点**（输入 + 帧数/时延/usage/降级位），⛔ 没有回复全文：聊天那条流是逐块 yield 的、
  仓里没有累计全文的变量，为造 trace 去热路径上加 accumulator 属于反向发明。生成级子 span 与
  「`usage` 含 thinking 内部迭代」那一格属甲 —— 要有真 UI 反馈才定得出形状。

判据 7 条与变异 5 发的对应关系见 `docs/testing.md` §37。取证 `logs/2026-10-03-批132-乙-langfuse关联键.md`。

### 7.3 批205~206 的形状升级（2026-10-06，离线可验半边）

| 面 | 批132（乙） | 批206 现在 |
|---|---|---|
| 生命周期 | turn 结束（finally）一次性建+收 | root 开在**轮次起点**（ticket/scope 两门后），出口 `recorder.end()` 收 |
| 子 span | 无 | `cs-graph`（chain：intent/rule/agentPath/finishReason）+ `llm-chat`（generation：usage_details/model/首字时延），`parent_span_id` == root id（判据⑧⑦） |
| 降级可见位 | metadata `aiFallback` | 同左 + 自动补一枚 `degraded` **BOOLEAN 分**（`create_score`，UI 一等筛选入口；判据⑨） |
| 接口 | `report_turn`（单发口） | `start_turn` → `TurnRecorder`（`child/score/end`，全程永不抛、end 幂等）；⛔ `report_turn` 已删除（防死代码，判据全部迁到 recorder 形状） |
| session 归组 | — | 未接：v4 要走 `propagate_attributes()`（contextvar 形状，与手动 `TraceContext` 不同路），**归甲**；本批靠 metadata `threadId` + score 兜 |
| 新增留痕 | — | 零生成分支断连也报（`plain_stream` try/finally，判据 = `test_graph_fallback` 判据④）；模型零内容记 WARNING |

🔴 批207 起失败轮另有**问题账本**一层（`app/problem_ledger.py` → `data/problems.jsonl`，harvest 消费），
与 trace 是**两份数据两个用途**：trace 给人看链路、账本给 harvest 工具收敛成回归草案 ——
操作规程见 `docs/operations/ai-self-evolution.md`。

### 7.4 批324 甲半收官：真实 Langfuse 落地 + 会话归组 + 三个 UI 判据的读数（2026-10-12）

**落地**：`E:\langfuse` 六容器按 compose 原文起（⛔ 未改端口/数据卷；**仅用 shell env 覆盖**注入 `LANGFUSE_INIT_*`
建 **mall-dev 独立 project** —— 零文件改动，旧 `.env` 是 codeharness 的、没碰）。`host`+`public-key` 走 Nacos
`mall-ai-dev.yaml`（现值 `http://localhost:3000` / `pk-lf-mall-dev-local`；**替换掉了此前误指向 codeharness 的公开键**），
`secret-key` 走 env（b236 通道，已换新）。密钥双向对照：正确 pk/sk ⇒ `GET /api/public/projects` **200** 且列出 mall-dev；错 sk ⇒ **401**。

**判据读数（真 UI + API 回读双取）**：

| 判据 | 读数 |
|---|---|
| a. 完整会话可见 | trace `35d9be434b2e4225bdf5cbce58d3358e`：`chat-turn`(SPAN) → `cs-graph`(CHAIN) → `llm-chat`(GENERATION)；Traces 列表 / Sessions 列表 / trace 树 三页截图（见批324 日志引用） |
| b. usage 形状（真 UI 定形） | UI：`llm-chat 2.66s 257 → 269 (∑ 526)`；root metadata：`{"completion_tokens":269,"prompt_tokens":257,"total_tokens":526,"prompt_tokens_details":{...,"cached_tokens":0}}`。🔴 **上游有 `completion_tokens_details.reasoning_tokens`（直连探针现证字段存在），但 `llm.py:_as_dict` 显式丢弃它** ⇒ 「thinking 独立栏位」在本链路**不存在**（thinking 计在 completion 里）—— 要不要带进 trace 属**另立卡**（它同时喂成本账本） |
| c. 降级路径可见 | root metadata chip `degraded: True`（trace 树截图）+ BOOLEAN 分 `degraded=1`（`scores` 表现读） |
| d. 同 traceId 同链 | 日志三行 `trace_id=35d9be…`（开始流式 / 图行 / `prompt 257 + completion 269`）↔ UI 标题同串 |
| 会话归组（§7.3 归甲的欠账） | ✅ 已落码：`_attr_ctx` = `propagate_attributes(session_id=…)` **每次观测同步短进出**（`start_observation` 签名里没有 session_id —— 4.15.4 实测）；main.py 传 `grant.session_id`；UI Sessions 页 4 会话、`b324-normal-3` 挂 2 轮（多轮归组现证）；离线判据 +3 |
| 断连侧 / 票过期重换 | **批132 离线判据已覆盖**（`test_chat_stream` 断连侧 + `expired ⇒ 40101`）⇒ 标「已覆盖」，不在真栈重测 |

**本批花费**：真 LLM 一发（`intent=PRODUCT/rule=product-buy/source=shop/finish=recommend/degraded=True`、18 帧、526 tokens）
+ 上游 micro 探针一发（64 tokens）⇒ 量级 ¥0.001（UI 成本列 `$0.00` = 未配定价模型，非免费）。
**⚠️ v4 events_only 的 API 边界**：本部署 `GET /api/public/traces*` 一律 **404**（body 明说 "not available on deployments running in Langfuse v4 events_only mode"）⇒ 程序化读数走 **ClickHouse `events_full`**；人读走 UI。
**起停**：本批起 langfuse 六件 + `cm-es`/`cm-nacos` + 原生 `ollama` + mall-ai uvicorn；**收口全停**（数据在命名卷；
重启 = `cd E:\langfuse && docker compose up -d` ＋ mall-ai 带 `.qoder-tmp/b236/ai-env.sh` 起）。

---

## 8. 指标快照（C-P2 · 2026-12-07 已实测；R-P8 2026-12-15 加 Redis 内存）

**接口**：`GET /internal/ops/metrics-snapshot`（mall-admin；`/internal/**` 由 `InternalAuthConfig` 统一要求 `X-Mall-Internal-Token`，匿名 401）。

**形状**：`CommonResult.data` = `{observed_at, window:"process_lifetime", completeness, http:{total, server_errors, server_error_rate, histogram_samples, p95_ms, p99_ms}, datasource:{kind,active,pooling,max,waiting,completeness}, gc:{collections,collection_time_ms,collectors[]}, executors:[{name,active,pool_size,queue_size,queue_capacity}], redis:{completeness,used_memory,maxmemory,utilization}, mq:{completeness:"missing",reason}, missing:[...]}`。

- `window=since_start`：Micrometer 计数是累计值，v0 不造滚动窗口；C-P3 用两次快照的差分做"最近周期"。
- `p95/p99` 来自 **SLO 桶**（`management.metrics.distribution.slo.http.server.requests=1ms,5ms,…,10s`）。
  🔴 **分母用 `histogram_samples`（真的进了桶的样本数），不是 `total`**：2026-12-07 真栈现证，个别 timer 没进桶时
  目标分位永远达不到、落到 `lastKey=10s` ⇒ p95 假报 10000ms；覆盖不全时 `missing` 会出现 `http.percentile_partial`。
- `mq` 固定 missing：admin 没有 amqp 依赖；队列深度由 `jobs/ops_observe.py` 的 rabbitmq 观察器写 `source=rabbitmq` 行。
- 连接池兼容 Druid（本项目现用）与 Hikari；两种都不是就报 missing，⛔ 不猜。
- `redis`（R-P8）：从 Redis 读 `INFO memory` 的 `used_memory` 与 `CONFIG GET maxmemory` 的 `maxmemory`（都是字节），
  `utilization = used_memory / maxmemory` 保留 4 位；上限未设（`maxmemory=0`）时 `utilization=null` 并在 `missing` 加 `redis.utilization`。
  连不上或字段缺失时整段 `completeness=missing`、`missing` 加 `redis`，⛔ 不冒充 0；检测线 `M4`（`REDIS_MEMORY_HIGH`）按 `utilization > 0.7` 命中。
  2026-12-15 原生 Redis 只读探针：`used_memory=1241076`、`maxmemory=268435456`（约 0.46%）、`maxmemory_policy=volatile-lru`。

**采集作业**：`mall-ai/jobs/ops_metrics_snapshot.py`

```bash
python -m jobs.ops_metrics_snapshot --once --write          # 跑一轮并落库
python -m jobs.ops_metrics_snapshot --loop --interval 60 --write
```

只读 admin 接口 + 只写 `ops_observation_snapshot`（`source=jvm`、`object_id=mall-admin`、`collector_version=jvm-metrics-v1`）；
`observed_at` 会从 Java 的 Instant 转成 `DATETIME(3)` 认的 `YYYY-MM-DD HH:MM:SS.fff`（9 位纳秒直接写会被 MySQL 1292 拒绝，真栈现证）。
取不到时写 `completeness=unavailable` + 稳定错误码（TIMEOUT / HTTP_500 / BUSINESS_403 …），不抛异常退出循环。

**2026-12-07 真栈读数**：匿名 401；带令牌 200 / 3.8 ms；`http.total=31 / histogram_samples=31 / p95=100 ms / p99=100 ms`；
Druid `active=0 pooling=5 max=20`；GC G1 Young 32 次 / 168 ms；`executors=[applicationTaskExecutor]`；`missing=["mq"]`；
`completeness=complete`；采集 `--once --write` 700 ms，写 1 行可回读。

## 运维业务层的 logger 名（2026-12-14 F-P3-FIX-3a）

`com.dev.mall.ops` 下的 5 个业务类（可观测 / 总览 / 诊断 / 事件 / 修复计划）的 logger 名**沿用旧接口类全名**：
`com.dev.mall.controller.OpsObservabilityController`、`OpsDashboardController`、`OpsDiagnosisController`、
`OpsIncidentController`、`OpsRepairPlanController`。它们没有改用自己的类名。

原因：拆三层后日志类别名若跟着改成业务类，现网按旧类名过滤/告警的配置会漏。`OpsLoggerNameTest` 用反射读回
logger 名并逐条钉住；以后新增业务类要么沿用旧接口类名，要么同步改过滤配置，⛔ 不许默默改名。
