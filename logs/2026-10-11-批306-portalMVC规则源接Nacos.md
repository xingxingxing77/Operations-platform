# 批306 — portal MVC 层 Sentinel 规则源接 Nacos（D17 双侧收口）

> 用户令（2026-10-11 20:4x）：「继续」。批305 只收口了 **D17 的网关侧半幅**（网关规则进 Nacos）；
> 本批把 **`mall-portal` MVC 层的规则**也从 dashboard 内存态改为 Nacos 数据源 —— 即 D17 的另一半。
> 起：2026-10-11T20:45（落锁）｜收：2026-10-11T20:5x。

## 现象

`docs/backend/observability.md` §3 记着 portal 的 Sentinel 规则走 **dashboard 内存态、重启即丢**（D17）；
批305 把网关侧接了 Nacos 后，§5 表里仍写着「portal MVC 层仍用 dashboard 内存态 ⇒ 细口径那一层接数据源是另一条待办」。

## 排查过程

1. **侦察**：portal 有 `spring-cloud-starter-alibaba-sentinel`，**没有** `sentinel-datasource-nacos`；sentinel 配置只有 `eager` + `transport`。
2. **加依赖 + 配置**：加 `sentinel-datasource-nacos`；`application.yml` 的 `spring.cloud.sentinel` 下加 `datasource.flow.nacos.*`（dataId `mall-portal-flow-rules.json`、`rule-type: flow`）。
3. **🔴 踩坑 —— 离线构建失败**：`mvn -o -pl mall-portal compile` 报
   `Cannot access central in offline mode ... nacos-logback-adapter-12:jar:3.0.3 has not been downloaded`。
   逐层定位：`sentinel-datasource-nacos` → `nacos-client:3.0.3` → 硬依赖 `nacos-logback-adapter-12:3.0.3`，
   **本地仓只有该件的 `.pom`、没有 `.jar`**；而 `dependency:tree` 显示**网关那侧的同一份 nacos-client 里根本没有这一枚**
   —— 真因 = 本仓 `spring-cloud-starter-alibaba-nacos-discovery` 的 pom **自己排除了** `nacos-logback-adapter-12`；
   我新加的依赖在 pom 里**比 discovery 更靠前**，Maven 就近取了这份**无排除**的 nacos-client。
   ⇒ 照 discovery 的做法，给 `sentinel-datasource-nacos` 加**同样的 exclusion**；`dependency:tree` 复核该件已消失，离线编译通过。
4. **发布规则 + 验证**：规则存 Nacos（标准 `FlowRule`，MVC 资源名 = 请求路径 `/seckill/sessions`）；起 `cm-nacos`+`cm-redis`+portal JVM。

## 交付物

| 文件 | 改动 |
|---|---|
| `mall-portal/pom.xml` | +`sentinel-datasource-nacos`（含 `nacos-logback-adapter-12` 排除，理由见注释） |
| `mall-portal/src/main/resources/application.yml` | `spring.cloud.sentinel` 下 +`datasource.flow.nacos.*`（dataId `mall-portal-flow-rules.json`） |
| `config/portal/mall-portal-flow-rules.json` | 新增（规则镜像） |
| Nacos dataId `mall-portal-flow-rules.json` @ DEFAULT_GROUP | 发布（纯 ASCII、无注释；读回一致） |
| `docs/backend/observability.md` | §3.4 分层表 portal 行改 Nacos；+§3.5（本批）；§5「Nacos 持久规则源」改**双侧已接** |

## 一手读数（2026-10-11 20:3x~20:5x）

- **依赖排除前后**：`dependency:tree` 从「含 `nacos-logback-adapter-12:3.0.3:compile`」→「已消失」；`mvn -o -pl mall-portal compile` 由 `BUILD FAILURE` → `BUILD SUCCESS`。
- **MVC 层真 429**（直连 `:8085`，绕过网关以隔离两层）：
  - 串行 6 发 `/seckill/sessions` → **`200 429 429 429 429 429`**
  - 负向对照 `/seckill/session/1/goods`（无规则）串行 6 发 → 全 `200`
  - HTTP 429 + `Blocked by Sentinel (flow limiting)`
  - `~/logs/csp/sentinel-block.log`：`2026-10-11 20:38:16|1|/seckill/sessions,FlowException,default,,|5,0`
- **持久化判据**：portal **重启后**同一串行 6 发再现 `200 + 5×429` ⇒ 从 Nacos 载入，不是内存态。
- **门禁**：`mvn -o test` **BUILD SUCCESS / 25.182 s**，零失败（common 32 + admin 133 + search 37 + portal 237 + gateway 10 = **449**，与基线一致）。

## 三分法

- ✅ **已实测**：portal MVC 层真 429（串行）+ 负向对照、**重启后规则仍在**（Nacos 载入）、门禁 449 不回退、依赖排除后离线可构建。
- 🟡 **未做**：生产阈值仍属业务口径（现为演示值 `count=1`）；未跑 IT 合跑（改动只在依赖与配置，默认门禁已覆盖）。
- ⚪ **非代码问题**：① 本地仓 `nacos-logback-adapter-12-3.0.3.jar` 缺失是**仓的缓存缺口**（只有 pom），不是代码缺陷 —— 处理方式是照 discovery 加排除，与网关侧行为一致；② 8 并发一度读到 `8×200` 是 **Sentinel QPS 规则在瞬时并发下的已知近似**（本仓 §3 早有实测记录），取准须用串行。
- 🟠 **归因边界**：本批只证明「MVC 层规则由 Nacos 载入且生效」，**不主张**路径级限流的整体效果 —— 与网关的路由级规则是两层，分工见 `docs/backend/observability.md` §3.4。

## 环境

- 起：`cm-nacos` + `cm-redis`（`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d nacos redis`；`cm-mysql` 用户本来就在跑）。
- 起/停：portal JVM（`mvn -o -pl mall-portal spring-boot:run`，需 `JASYPT_ENCRYPTOR_PASSWORD`）。
- 收口：portal JVM 已停；`cm-nacos`/`cm-redis` **留停**。用户的 `cm-mysql` 未动。
- 重启方式见 `AGENTS.md` §3.9。
