# 系统架构与运行态真值

> 最后核对：2026-09-20，`docker ps` + `netstat` + 逐文件实读。凡与 `document/docker/docker-compose-*.yml` 不一致的地方，**以本文件和 Nacos 为准**（compose 属漂移，见 §5）。

## 1. 模块清单（根 `pom.xml:13-23`）

| 模块 | 角色 | Java 文件数 | 端口 |
|------|------|------------|------|
| `mall-gateway` | 唯一对外入口；Sa-Token 拦截 + 路由 | 7 | **8201** |
| `mall-portal` | C 端业务：会员、订单、秒杀、评价、支付 | 117 | 8085 |
| `mall-admin` | 后台业务：商品、营销、评价审核、库存预热 | 160 | 8080 |
| `mall-search` | ES 检索 | 11 | 8081 |
| `mall-ai` | AI 能力线（Python，FastAPI + uvicorn）；**不注册 Nacos**，网关写死地址转发。见 §7 | —（Python） | **8000** |
| `mall-auth` / `mall-monitor` | OAuth 授权 / Spring Boot Admin | 6 / 3 | 8401 / 8101 |
| `mall-common` | 共享常量与工具（含 `SeckillKeyUtil`） | 16 | — |
| `mall-mbg` | MyBatis Generator 生成物（model + mapper） | 230 | — |
| `mall-demo` | 官方示例，**不参与本期功能** | — | — |

⚠️ 三个坑：
- **包名与 groupId 是 `com.dev.mall`，不是 `com.macro.mall`**（`mall-portal/src/main/java/com/dev/mall/portal/...`）。上游 mall-swarm 的路径写法在本仓一律不成立。
- **2026-12-25 目录分类重构**：`mall-admin` 按业务域分包（`com.dev.mall.admin.<域>.{controller,service,dto,dao}`：auth/product/order/aftersale/marketing/member/content/comment/file/risk/ai/inventory/merchant.{account,product,order,aftersale,settlement}/ops.{incident,diagnosis,repair,observability,assistant,quality,workflow,runbook,common}/shared.{config,client,observability,security,validation}）；`mall-portal` 按 `com.dev.mall.portal.<域>.{controller,service,dto,dao,channel}` 分包。`mall-common`/`mall-mbg`/`mall-search`/`mall-gateway`/`mall-auth` 小模块未改。MyBatis mapper XML 仍在 `src/main/resources/dao/*.xml`，namespace 已随接口包名更新；`@MapperScan` 改为显式列出各域 `dao` 包。
- 根 pom 的 `<skipTests>true</skipTests>` 已删除，改为 surefire `excludedGroups=integration`（提交 `70b16ea`）。`mvn -o test` 现在**真跑**纯单测。
- 改 `mall-common`/`mall-mbg` 并 `install` 后必须重启所有下游服务，否则网关会报 `Could not resolve type id 'com.dev.mall.common.dto.UserDto'`，表现为所有带后台 token 的请求 `code:500`。

## 2. 请求链路与鉴权

```
浏览器/H5 ──▶ gateway:8201 ──StripPrefix=1──▶ portal:8085 / admin:8080 / search:8081
                 │
                 └─ SaReactorFilter：命中白名单直接放行；否则按前缀要求 会员态 或 后台态
```

- 路由是**逐服务硬编码**（`mall-gateway/src/main/resources/application.yml`，`spring.cloud.gateway.routes`，每条都带 `StripPrefix=1`）。→ 新增一个服务必须改这份配置，且生效副本在 Nacos。
- 会员鉴权用 `StpMemberUtil`（loginType=`memberLogin`，JWT simple 模式）；`StpUtil` 读的是**管理员**态，业务代码里用错会拿到后台身份。
- token 头实测：`sa-token.token-name=Authorization` + `token-prefix=Bearer`（`mall-portal/src/main/resources/application.yml`）→ 必须 `-H "Authorization: Bearer <token>"`。
- 🔴 **网关错误响应的字节编码依赖 JVM 默认字符集**：Sa-Token 1.42.0 的 `SaReactorOperateUtil.writeResult` 调的是不带字符集的 `String.getBytes()`（javap 实测），而 `file.encoding` 在本机（Java 17 + 中文 Windows）是 **GBK** → 实测 `Content-Type: application/json; charset=utf-8` 配 GBK 字节，严格 UTF-8 客户端解不出来。**启动 gateway 必须带 `-Dfile.encoding=UTF-8`**（Linux 容器下默认即 UTF-8，所以这是本机/任何 GBK 环境才会现形的问题）。见 runbook §1。
- **CORS 与权限收紧开关已配置化**（B2）：`mall.cors.allowed-origin-patterns`（默认 `http://localhost:*,http://127.0.0.1:*`，改前是 `*` + `allowCredentials(true)` = 任意站点可带凭证读接口）、`mall.auth.deny-admin-path-without-rule`（默认 false，见 `decisions.md` D31）。两者都在 `mall-gateway/src/main/resources/application.yml`，Nacos 可覆盖。
- **分页与批量入参有一道 MVC 拦截器**（B4 建，B5 起覆盖三个服务）：`mall-common/web/RequestParamGuardInterceptor` + `RequestParamGuardConfig`，阈值键 `mall.web.max-page-size`（默认 100）、`mall.web.max-batch-ids`（默认 200）。⚠️ **生效范围由包扫描决定，不由依赖决定**：`mall-admin`（启动类在 `com.dev.mall`）与 `mall-portal`（`scanBasePackages="com.dev.mall"`）两个服务吃到，`mall-search` 只扫 `com.dev.mall.search` ⇒ **靠 `MallSearchApplication` 上的 `@Import(RequestParamGuardConfig.class)` 才生效**（2026-09-21 BUG-B5 补，此前该服务的 `pageSize`/`ids` 无上界）。它只读 query/form 参数（`pageSize`/`pageNum`/`ids` 三种名字），JSON body 里的分页字段不在其管辖内。见 `decisions.md` **D33**。
- **ES 索引写侧与 portal 的内部退款共用同一道内部凭据守卫**（2026-09-22 第②步）：`mall-common/security/InternalAuthInterceptor` 只护 `PATH_PATTERN = "/internal/**"`，注册点 `InternalAuthConfig` 同样是 servlet 条件 bean ⇒ **生效范围仍由包扫描决定**：admin/portal 靠扫到 `com.dev.mall` 吃到，mall-search 靠 `MallSearchApplication` 上的 `@Import(..., InternalAuthConfig.class)` 吃到。因此该服务**会改索引的端点必须挂在 `/internal/` 下**：四个写端点已从 `/esProduct/*` 挪进新的 `EsProductInternalController`（类级 `/internal/esProduct`），读端点前缀不变、仍匿名可达。真值键 `mall.internal.token`（无默认值）。见 `decisions.md` **D41** 与 `docs/api/search.md` §1。
- **会员验证码有 Redis 配额键**（B4）：`mall.member.auth-code-send-interval-seconds`（60）、`auth-code-daily-limit`（10，**滚动 24h 不是自然日**）、`auth-code-max-verify-fail`（5 次即作废），键形态 `mall-dev:ums:authCode:{sendInterval|sendDaily|verifyFail}:<telephone>`。三个键都有 `@Value` 默认值 ⇒ **不发 Nacos 也按默认跑**。见 `decisions.md` D34、`docs/api/member-order.md`。**统一步验实测补充（2026-09-21 21:4x）**：`sendInterval` 的 TTL 实测恰为 **60**、`sendDaily` 播种到 10 后真发即 `>10` 被拒（键名/形态与上面写的完全一致，Redis 无 `satoken` 前缀干扰）；⚠️ 但 **`verifyFail` 键在"错满 5 次即作废"的同一路径上会被 `delAuthCodeCounter` 删掉** ⇒ 拿 `keys *verifyFail*` 当判据**永远读到空**，正确的证据是 portal 日志的 `验证码连续校验失败 5 次，已作废该验证码 telephone:<phone>`（同族教训：判据要写"可观测的面"，别写"猜的键名"）。
- **未登录返回 HTTP 200 + body `{"code":401}`**（`ResultCode.java:7-11`：SUCCESS=200）。所有验收判据用 `jq .code`，`curl -i` 看状态码在本仓没有意义。唯一例外是 Sentinel 拦截，返回真 HTTP 429。

### 白名单现状（`mall-gateway/.../application.yml` 的 `secure.ignore.urls`，实测全文）

```
/doc.html  /v3/api-docs/swagger-config  /*/v3/api-docs[/default]  /*/swagger-ui/**  /webjars/**  /favicon.ico
/actuator/**                        # Boot Admin 匿名采集；🔴 2026-09-21 B2 起各服务的 management.endpoints.web.exposure.include 已从 '*' 收成 health,info,metrics,loggers,threaddump（实测改前 env/configprops/mappings/beans 全部匿名 200）
/mall-auth/**
/mall-search/esProduct/search/**    # 只放行只读检索，importAll/create/delete 需登录
/mall-search/esProduct/recommend/**
/mall-portal/sso/login|register|getAuthCode
/mall-portal/home/**
/mall-portal/seckill/session/**     # 只放行只读会场数据；pass/grab/mine 需会员登录
/mall-portal/seckill/sessions
/mall-portal/comment/list/**        # 商详页匿名展示评价；/comment/create 需会员登录
/mall-portal/product/**  /mall-portal/brand/**  /mall-portal/alipay/**
/mall-admin/admin/login|register|minio/upload
```

> 注意：`/mall-search/**` **不是**整段放行（早期计划文档写的是整段，已纠正）。写白名单时的语义是「只放行只读」。

## 3. 配置生效链（最容易误判的一件事）

```
仓库 config/<svc>/<svc>-dev.yaml   ← 可读版镜像，已脱敏成 CHANGE_ME
        │  人工发布（删注释）
        ▼
Nacos :8848                        ← ★ 运行时唯一真值
        │  spring.config.import: nacos:mall-portal-dev.yaml?refreshEnabled=true（写在 application-dev.yml）
        ▼
JVM 进程
```

- **绝不能**把仓库 yaml 导入覆盖 Nacos（脱敏值会打断环境）。
- 发布到 Nacos 的内容必须**纯 ASCII 无注释**：`spring.cloud.nacos.config.encode` 未设时回落 JVM 默认字符集（本机 GBK），UTF-8 中文会抛 `MalformedInputException` 并让热刷新线程无限刷错，服务用内存旧配置应答 → **表面正常，重启即炸**。发布后判据：`grep -c MalformedInputException` 增量为 0 且日志出现 `Refresh keys changed: [...]`。
- 本期新增的 `seckill.*`、`alipay.guard.*`、`alipay.refund.enabled`、`management.tracing/zipkin`、`logging.pattern.level`、`spring.cloud.sentinel.*`、rabbitmq listener retry，以及 **Q3b 给 mall-search 加的 `spring.data.redis.*` + `redis.database` + `search.hotword.*`** **目前只在本地 `application.yml`，未发 Nacos**。热搜这三组有意留在本地：`mall-search-dev.yaml` 不在本计划已授权的 7 组 Nacos 写入范围内，且端口 6380 是本机宿主映射、不属跨环境通用真值。
- Nacos v3.0.3 已移除 console 健康端点（`/nacos/v1/console/health/readiness` → 410）。探活用：`curl "localhost:8848/nacos/v1/cs/configs?dataId=mall-portal-dev.yaml&group=DEFAULT_GROUP"`。
- 🔴 **但这条探活不能当"发布是否生效"的判据**（2026-09-21 实测）：发布成功后立刻 `GET /nacos/v1/cs/configs` 读回**是旧内容**（md5 与改前逐字节相同、新键行数 0），而三个服务的日志同一时刻已打 `Refresh keys changed: [<键>]`、容器内 `/home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/<dataId>` 的字节数已变。⇒ **发布判据 = 服务端日志 `Refresh keys changed` + 容器内文件**，不要用 v1 GET 读回。`history` 类 API 一律拿不到：`v1/cs/history` → 410、`v3/console/*` → 404、`v3/admin/*` → 403（`NACOS_AUTH_ENABLE=false` 时也没有 console 用户），所以 D22「记下可回退的历史版本号」在本机只能用「发布前本机快照 + md5 + 重发快照即回退」替代。
- 🔴 **`sa-token.jwt-secret-key` 的真值只在 Nacos**（2026-09-21 ③ 落地）：三个 dataId `mall-gateway-dev.yaml` / `mall-admin-dev.yaml` / `mall-portal-dev.yaml` 各追加同一段（纯 ASCII、无注释），仓库侧 `mall-admin/application.yml`、`mall-portal/application.yml` 只留 `jwt-secret-key: ${SA_TOKEN_JWT_SECRET}` **不给默认值**（Nacos 缺失即启动失败，宁可 fail-loud）。**不要在仓库或日志里找明文**。实测口径两条：① Simple 模式下 token 串实质是 Redis 会话的键（键名 `Authorization:memberLogin:token:<jwt>` / `Authorization:login:token:<jwt>`，无 `satoken` 前缀），签名不参与登录判定 ⇒ **换密钥不会让旧 token 失效，只有清 Redis 会话才会**；② 网关在轮换前**根本没配这个键**而经网关的会员/后台路由全通 ⇒ 「三处不同步=全站 401」这个风险描述不成立，同步仍做（语义一致 + 为将来换 Stateless 模式铺路）。见 `docs/operations/runbook.md` §6 与 `docs/backend/auth-satoken.md`。

## 4. 中间件实跑清单（2026-09-20 `docker ps`）

**2026-11-24 翻面：下表是迁移前的 Docker 历史快照，不再代表当前主库。现行原生主库端口与 Docker 备份端口见 `docs/operations/native-primary-docker-backup.md`。**

| 容器 | 宿主端口 | 版本 | 备注 |
|------|----------|------|------|
| `mall-mysql` | **3307** | 8.0 | root/1234，库 `mall` |
| `mall-redis` | **6380** | 7 | 容器内仍 6379（`redis-cli` 走 `docker exec … -p 6379`）；键前缀 = 配置 `redis.database`，**真实值是 `mall-dev`**（不是 db index；旧文档多处误写 `mall-swarm` 已订正）。证据：`mall-portal/…/application.yml:82`、`mall-admin/…/application.yml:54` 均 `mall-dev`；实测键形如 `mall-dev:seckill:stock:5:44`、`mall-dev:ums:member:1`、`mall-dev:search:hotwords`。**接入方现有三个**：portal、admin、以及 **Q3b 起的 mall-search**（热搜 ZSET）。⚠️ mall-search 的连接信息只能写在**它自己的** `application.yml:28-33` 且端口必须是宿主 **6380** —— `mall-search-dev.yaml` 这个 dataId 里没有任何 redis 键；portal 本地写 `port: 6379` 能用，只是因为 Nacos 的 `mall-portal-dev.yaml` 把它覆盖成了 6380 |
| `mall-rabbitmq` | **5673**（管理台 15673） | 3.9.11 | vhost `/mall`，账号 mall/mall；延迟靠 **TTL + DLX**，非 RocketMQ |
| `mall-nacos` | 8848 | **v3.0.3** | 配置真值源 |
| `mall-es` | 9200 | 8.12.0 + analysis-ik | **Q3 本轮已起**（`mall-es-ik:8.12.0` 本地镜像，未拉新）；`pms` 检索+高亮实测通过（`docs/api/search.md`）。⚠️ Java 侧 `elasticsearch-java` **全仓 pom 无显式声明**，版本由 BOM/`spring-boot-starter-data-elasticsearch` 传递决定，本地仓库只有 `8.18.8` 一份 → 生效 8.18.8，与 8.12.0 服务端同 major（实测兼容，见 `docs/api/search.md` §5） |
| `mall-mongo` / `mall-minio` | — | — | mongo **本轮已起**（14:12 左右，为拿 `health=UP` 判据）；minio 仍停。mongo 停着时 portal `/actuator/health` 的 mongo 组件会走 30s server-selection 超时才 DOWN，`curl -m 10` 探它拿到 `http=000` —— 是环境不是回归 |
| `zipkin` | 9411 | 3 | 内存存储，重启即空（阶段四引入） |
| `sentinel-dashboard` | 8858 | 1.8.9 | 已纳入编排（提交 `8d7a66e`），纠正了「拿不到」的旧结论。⚠️ 接入后**客户端**会在宿主监听 **8719**（`netstat` 实测由 mall-portal 持有），那是**无鉴权**的 HTTP 命令接口（下发规则/查指标都能调）；容器化或跨网段部署前必须限制其可达范围 |

**宿主 JVM 真值（2026-09-20 17:0x，Q3 本轮）**：`mall-gateway`:8201、`mall-portal`:8085（+ 8719 命令端口）、**`mall-search`:8081** 在跑；`mall-admin`:8080 **未起**。三者都由 `mvn -o -pl <模块> spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"` 拉起（进程特征：`java -XX:TieredStopAtLevel=1 -cp @...spring-boot-*.argfile com.dev.mall.<模块>.Mall<模块>Application`）。
⚠️ **本轮的显式取舍**：为给 ES(~0.9GB)+mall-search 腾内存，`docker stop zipkin sentinel-dashboard` 是**故意的**，不是容器被回收；17:0x 实测可用内存已从 3690MB 降到约 2GB，所以**没有**按队列提示复活 zipkin（复活会挤掉搜索链路的前置）。要复现 Q1 的 Sentinel 四条判据时执行：`docker start zipkin sentinel-dashboard && docker stop mall-es`。

**内存约束**：本机 16GB，3 个 JVM + 一次前端打包必 OOM；内存紧张时 **Docker 会静默回收容器**（`mall-redis` 曾被回收成 `Exited(255)`，Sa-Token 会话随之消失）。每起/停一个容器都要回头核对 `docker ps` 全清单。

## 5. compose 漂移（改代码时不要照抄）

`document/docker/docker-compose-env.yml` 写的是 mysql:5.7/3306、redis/6379、rabbitmq/5672、es:7.17.3、nacos:v2.1.0 —— **与实际运行的全部不符**（实跑见 §4）。观测栈单独放在 `document/docker/docker-compose-observability.yml`，不改 env 那份的服务清单。

## 6. 镜像与网络边界

- Maven 仓库**可达**：补 jar 依赖可行（`mvn dependency:get`），真实本地仓库是 `E:\apache-maven-3.9.9\repo`（settings.xml 指定；`~/.m2` 是无关副本，别拿它取证）。
- Docker Hub **直连不通**，但镜像站前缀可用：`docker.1ms.run/<org>/<image>:<tag>`，拉完 `docker tag` 回短名。
- 判镜像存在性**不要**用 `docker manifest inspect`（对镜像站不可靠，zipkin 与 sentinel 都是它超时而 pull 实际成功）；直接 `docker pull` 并给足 600s，`exit=124` 往往只是超时打断解压。

## 7. mall-ai：Python 想、Java 做（2026-12-12 补）

mall-ai 是用 Python 写的旁挂服务：**只出结论，不碰业务数据**。审批、执行、验证、写库都在 Java 这边。

```
浏览器/后台 ──▶ gateway:8201 ──/mall-ai/**（写死地址，两条路由）──▶ mall-ai:8000（Python）
                 │                                                    │
                 └─▶ admin:8080 ──MallAiOpsClient（熔断 3 次 / 30 秒）─▶ │  出结论：检索结果、诊断、修复计划草稿
                                                                      ▼
        Java 执行：审批 → 受控执行 → 独立验证 → 写业务库   ◀── portal / admin 的注册动作
```

四条边界：

- **拿数据**：业务事实优先走 Java 的内部只读接口；直连数据库只用于"Java 没有接口的跨表对账"，每张表、每条 SQL 都要登记在 `mall-ai/app/data_paths.py`，有审计测试守着（`docs/decisions.md` D116，`docs/backend/ops-data-paths.md`）。
- **写数据**：mall-ai 的数据库账号只能写运维自己的 `ops_*` 表；要改业务状态，只能调 Java 那边登记过的业务接口，由 Java 校验、落库、留审计。
- **接口形状**：两边的接口清单共用一份契约 `docs/api/ops-api.yaml`，Java 和 Python 各自的实际路由都要和它逐条对上，多一条少一条测试就红（`docs/decisions.md` D115）。
- **坏了不拖累人**：mall-ai 连不上或超时，网关统一回 503 加 `code:50301`，后台侧另有熔断；不把 502 或 HTML 错误页透给前端。

怎么起停、怎么看健康、怎么排障：`docs/operations/mall-ai-service.md`。
