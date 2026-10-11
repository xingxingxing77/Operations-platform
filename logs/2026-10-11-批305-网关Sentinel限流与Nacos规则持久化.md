# 批305 — 网关层 Sentinel 限流 + Nacos 规则持久化

> 用户令（2026-10-11 20:1x）：「现在只做①吧，开始制定流程做」→「发 Nacos，细到 /seckill/**，剩下的按推荐做」。
> ①=「Sentinel 网关层 + Nacos 持久化」。本批**新开**，⛔ 不属 12 批链（那链已于批304 置 `mode: complete`）。
> 起：2026-10-11T20:12:15（落锁）｜收：2026-10-11T20:3x。

## 现象

`docs/backend/observability.md` §3 记着：Sentinel **只在 `mall-portal` 的 MVC 层**跑，规则走 dashboard 内存态、**重启即丢**（D17）；§5「明确没做」表里两行明写「网关层 Sentinel 未做」「Nacos 持久规则源未做（已授权、未排期）」。用户要求把这两行落成真东西。

## 排查过程

1. **前置侦察**：网关零 Sentinel 依赖；`sentinel-spring-cloud-gateway-v6x-adapter`、`sentinel-datasource-nacos`、`sentinel-datasource-extension` 三个 jar **本地仓都有**（不用联网）；根 pom 已管 `spring-cloud-alibaba-dependencies:2025.0.0.0`。
2. **接入**：`mall-gateway/pom.xml` 加 3 个依赖（版本不写，走 BOM）。
3. **🔴 踩坑一 —— 缩进错一级被静默忽略**：`spring.cloud.sentinel` 段第一版写成 `application.yml` 里 `spring.data` 的子键（应挂 `spring.cloud` 下，与 `gateway`/`data` 平级）。现象 = 数据源不建、`GatewayRuleManager.getRules()` 恒 **0 条**、**启动不报任何错**。定位靠「把进程内绑定值 dump 到文件」的临时诊断（HTTP 诊断端点被网关自身过滤器链挡住、Redis 不在位时直接 500，改走文件）。修正后 `spring.cloud.sentinel` 正确绑上。
4. **🔴 踩坑二 —— 网关只能到路由粒度**：规则锚 `seckill_api`（API 分组 `/seckill/**`）+ `resourceMode=CUSTOM_API_NAME` 时**不生效**。逐层现证：API 分组已注册、`scgApiMatcherMap` 里也确实有 `seckill_api`、`GatewayRuleManager` 也有那条规则 —— 全都在，就是不拦。真因 = SCG 过滤器的资源名取自 `GATEWAY_ROUTE_ATTR.get().getId()`（`SentinelGatewayFilter` 字节码现证），**是 routeId 不是路径**；网关指标里资源名始终 `mall-portal`。⇒ 路径级 `/seckill/**` 在网关这条路走不通，改锚 routeId。
5. **定稿**：规则 `{resource: mall-portal, resourceMode: 0, count: 1}` 存 Nacos；删掉临时脚手架（API 分组注册类 + dump 类）。

## 交付物

| 文件 | 改动 |
|---|---|
| `mall-gateway/pom.xml` | +`spring-cloud-starter-alibaba-sentinel`、+`spring-cloud-alibaba-sentinel-gateway`、+`sentinel-datasource-nacos` |
| `mall-gateway/src/main/resources/application.yml` | +`spring.cloud.sentinel`（`eager`/`transport`/`datasource.flow.nacos`），含两条踩坑注释 |
| `config/gateway/mall-gateway-flow-rules.json` | 新增（规则镜像，与 Nacos dataId 同名） |
| Nacos dataId `mall-gateway-flow-rules.json` @ DEFAULT_GROUP | 发布（纯 ASCII、无注释；内容 = 上面的镜像） |
| `docs/backend/observability.md` | +§3.4 网关段与分层分工表；§5 两行「未做」改 ✅ |

## 一手读数（2026-10-11 20:2x~20:3x）

- **依赖本地在仓**：`sentinel-spring-cloud-gateway-v6x-adapter-1.8.9.jar`、`sentinel-datasource-nacos-1.8.9.jar`（`E:\apache-maven-3.9.9\repo`）。
- **规则从 Nacos 载入**（诊断 dump，进程内真值）：`gwFlowRuleCount=1`、`[{"resource":"mall-portal","resourceMode":0,"grade":1,"count":1.0,"intervalSec":1,...}]`；API 分组 `seckill_api -> /seckill/**` 也在 matcher map 里（但见「路由粒度」结论）。
- **真 429 判据**（网关 `:8201` 单跑，portal 未起 ⇒ 放行的请求打到空下游 → 503）：
  - 秒杀口 `/mall-portal/seckill/sessions` 8 并发 → **`429 429 429 429 429 429 429 503`**
  - 负向对照 `/mall-search/**`（无规则）8 并发 → 全 `503`（未被限流）
  - 429 形状：`HTTP/1.1 429 Too Many Requests` + `Content-Type: application/json` + `{"code":429,"message":"Blocked by Sentinel: ParamFlowException"}`
- **持久化判据**：网关**重启后**规则仍在（`getRules().size()==1`）⇒ 从 Nacos 载入，不是内存态。
- **门禁**：`mvn -o test` **BUILD SUCCESS / 25.493 s**，零失败（portal 237 + gateway 10 + search 16 + admin 22 + common 32）。

## 三分法

- ✅ **已实测**：网关侧真 429（正负对照齐）、规则跨重启从 Nacos 载入、门禁不回退、依赖离线可解析。
- 🟡 **已达成但未做**：
  - **portal MVC 层的规则源仍是 dashboard 内存态**（D17 只收口了网关侧这一半）⇒ 细口径那半接 Nacos 是**独立待办**。
  - **阈值是演示值 `count=1`**（与 portal spike 同口径）；生产值属业务口径，未定。
  - 本批**未跑 IT 合跑**（改动只在网关，默认门禁已覆盖 gateway 单测；IT 合跑基线未动）。
- ⚪ **非代码问题**：网关单跑时 portal 未起 ⇒ 未被限流的请求落 503（空下游），这是环境不是缺陷。
- 🟠 **口径更正（对自己）**：一开始按用户「细到 /seckill/**」去实现路径级限流，**做不动**（见踩坑二），改为路由粒度并把路径粒度归 portal MVC 层 —— 这是**能力边界不是取舍**，已在 `docs/backend/observability.md` §3.4 写死。

## 环境

- 起：`cm-nacos`（`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d nacos`）。
- 起/停：网关 JVM（`mvn -o -pl mall-gateway spring-boot:run`，需 `JASYPT_ENCRYPTOR_PASSWORD`）。
- 收口：网关 JVM 已停；`cm-nacos` **留停**（下次要用再按 §3.9 最小集起）。用户的 `cm-mysql` 未动。
- 重启方式见 `AGENTS.md` §3.9。
