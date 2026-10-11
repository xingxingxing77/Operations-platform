# 批310 — `mall-admin` / `mall-search` 接入 Sentinel

> 用户令（2026-10-11 22:1x）「按顺序全部做完，再汇报给我」的第二项。
> 起：2026-10-11T22:5x（接在批309 后）｜收：2026-10-11T23:0x。

## 现象

`docs/backend/observability.md` §5「明确没做」表里那行：**「`mall-admin`/`mall-search` 等模块接入 | 未做」**（D11：本期只做 portal 单层）。

## 排查过程

1. 侦察：两个模块都**没有** Sentinel，都已有 `nacos-config`（所以 `spring.cloud` 段可加）。
2. 按 §3.5 的形制接入：两个 pom 加 `spring-cloud-starter-alibaba-sentinel` + `sentinel-datasource-nacos`
   （**都带 `nacos-logback-adapter-12` 排除** —— 批306 那个坑的同一份理由）；
   两个 `application.yml` 加 `spring.cloud.sentinel`（`eager` + `transport` + `datasource.flow.nacos`）。
3. 🔴 **`transport.port` 四服务错开**：portal/gateway 是 8719 ⇒ **admin 用 8720、search 用 8721**
   （批307 记过"单宿主多 JVM 共用 8719 会撞口"；这次直接按那个结论办，不给它发生的机会）。
4. 发布两枚 Nacos dataId；起 `cm-es` 供 search；两个服务各自起、各自读回规则 + 打行为判据。

## 交付物

| 文件 | 改动 |
|---|---|
| `mall-admin/pom.xml`、`mall-search/pom.xml` | +2 依赖（sentinel starter / nacos datasource，带 logback 排除） |
| `mall-admin/src/main/resources/application.yml` | +`spring.cloud.sentinel`（端口 8720、dataId `mall-admin-flow-rules.json`） |
| `mall-search/src/main/resources/application.yml` | +`spring.cloud.sentinel`（端口 8721、dataId `mall-search-flow-rules.json`） |
| `config/admin/mall-admin-flow-rules.json`、`config/search/mall-search-flow-rules.json` | 新增（规则镜像） |
| Nacos 两枚 dataId | 发布 |
| `docs/backend/observability.md` | +§3.7；§5 那行改 ✅ |

## 一手读数（2026-10-11 21:1x）

- **admin**：`:8720/getRules?type=flow` 回读 = `/admin/login count=20`；
  对 `POST :8080/admin/login` 串行 25 发 → **出现 `429`**（其余 `415`：该口要 JSON，我发的是 form；限流在控制器之前生效，故 415 不影响判据）。
- **search**：`:8721/getRules?type=flow` 回读 = `/esProduct/search count=300`；
  c=8 打 1.5 s → **`{200: 474, 429: 121}`**、rps 396、p50 19.6 ms（ES 在位、真返回结果）。
- **编译/配置**：两模块 `mvn -o compile` BUILD SUCCESS；`application.yml` 解析出 `spring.cloud.sentinel.datasource.flow.nacos` ✓。

## 三分法

- ✅ **已实测**：两个服务的规则**从 Nacos 载入**、**真 429**（admin 1 发、search 121 发）、离线可编译。
- 🟡 **未校准**：两处阈值（`/admin/login` 20、`/esProduct/search` 300）**没做容量实测** —— `/admin/login` 的 20 是「防爆破」取向的保护值（不依赖容量，语义上就低），`300` 是照 portal 读口拍的。⛔ 当生产值用之前必须按 §3.6 的方法实测。
- ⚪ **非代码问题**：admin 的 415 是我发的 form 体不对（该口要 JSON），不是缺陷。
- 🟠 **口径提醒**：`/admin/login` 的限流是**全局**的（Sentinel 流控无 IP 维度），要按 IP 限得用热点参数（`grade=2` + `paramItem`）—— 那是另一条待办。

## 环境

- 起：`cm-nacos`/`cm-redis`/`cm-rabbitmq`（批309 遗留）+ `cm-es`（search 必需）+ admin JVM + search JVM。
- 收口：两个 JVM 与自起容器停净；`cm-mysql` 是用户的，未动。
