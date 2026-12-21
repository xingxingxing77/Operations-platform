# 运行手册（起停顺序、健康门禁、内存预算、环境复发故障）

> 状态：**全部命令于 2026-09-21 00:14–00:24 实测跑通**（不是抄来的清单）。自动化作业「mall-dev 阶段执行器」的第 1 步按本文件启动环境。
> 底稿来自 `plan-archive/support/2026-09-19-运行基线与环境处置.md`，本文件是它的入库版并补了端口冲突这条复发故障。

## 0. 🔴 本机已知复发故障：mall 与 milk-tea 抢同一对宿主端口

2026-09-20 深夜 mall 全栈「莫名起不来」的真因，实测如下：

| 容器 | 归属 | 宿主端口 |
|---|---|---|
| `mall-redis` | 本项目 | **6380** → 6379 |
| `milk-tea-redis` | 另一个项目 | **6380** → 6379 ← 冲突 |
| `mall-mysql` | 本项目 | **3307** → 3306 |
| `milk-tea-mysql` | 另一个项目 | **3307** → 3306 ← 冲突 |
| `mall-nacos` | 本项目 | **8848 / 9848 / 8850** |
| `milk-tea-nacos` | 另一个项目 | **8848 / 9848 / 8850**(← `8080->8850`) ← 🔴 **三对全冲突（2026-09-21 12:0x 实测新增）** |

⚠️ **冲突面是 3 台不是 2 台**：上表 nacos 那两行是 12:0x 第二次复发时实测补进来的（`docker start mall-nacos` → `Bind for 0.0.0.0:8850 failed: port is already allocated`）。第一次记录时 `mall-nacos` 恰好抢赢了，所以只看到 redis/mysql 两对。**只解 6380/3307 仍然起不来** —— nacos 是 gateway/portal 服务发现的第一依赖。取证与三方案修正见 `error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md` §6。

**发作机理**：这些容器 restart policy 都是 `unless-stopped`。Docker Desktop 一重启，**谁先起来谁占住端口**，另一个 `docker start` 直接失败：

```
Error response from daemon: driver failed programming external connectivity on endpoint mall-redis:
Bind for 0.0.0.0:6380 failed: port is already allocated
Error: failed to start containers: mall-mysql, mall-redis
```

`milk-tea-*` 先抢到，于是 `mall-redis`/`mall-mysql` 双双停在 `Exited (255)`，**看起来像 mall 自己坏了，其实是端口被隔壁项目占了**。

**处置（本轮实测有效）**：

```bash
docker stop milk-tea-redis milk-tea-mysql      # 只是停，不动数据；要回去时 docker start 即可
docker start mall-redis mall-mysql
```

⚠️ 上面这两条**只覆盖 redis+mysql**，12:0x 第二次复发时实测 `milk-tea-nacos` 也占住 8848/9848/8850 → 完整处置是三台，见 `error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md` §6.3。

**✅ 2026-09-21 13:3x 已由用户执行永久解的第一半**：三台 `milk-tea-*` 全部 `docker stop` + `docker update --restart=no`。`docker inspect` 实测读数为 `milk-tea-redis/mysql/nacos = restart=no, state=exited`，而 `mall-redis/mysql/nacos = restart=unless-stopped` → **Docker Desktop 下次启动时 mall 会先抢到端口**，本轮 `docker start mall-nacos mall-redis mall-mysql mall-rabbitmq mall-mongo` 一次成功、五台全部 `(healthy)`（25 秒内）。
🔴 **恢复责任在用户**：隔壁项目要用时得由用户 `docker update --restart=unless-stopped milk-tea-* && docker start milk-tea-*`，届时 mall 侧会反过来抢不到端口 —— 两个项目不能同时跑中间件。作业仍不得擅自停别人的容器（§5）。

⚠️ **这是跨项目动作**：停的是另一个项目的容器。自动化作业在未经用户长期授权前，**遇到该冲突要把情况写进 `error/` 并停下问用户**，不许静默停掉别人的服务（详见 §5）。永久解法三条：① ✅ **把三台 `milk-tea-*` 的 restart policy 改成 `no`（2026-09-21 13:3x 用户已执行）** —— 治的是「自愈拉起抢端口」这一半；② 未做：把 milk-tea 或 mall 改宿主端口（mall 侧代价最大，6380/3307/8848 在 Nacos 与各 yml 里写死）；③ 未做：给两个项目划不同的 Docker 网络/实例。只要有人手工 `docker start milk-tea-*`，冲突仍会当场复发。

## 0.1 本机另一个端口邻居：原生 RabbitMQ 占着宿主 5672（2026-09-21 17:0x 实测）

`docker desktop stop` 之后 `netstat -ano -p tcp | grep LISTENING | grep :5672` 仍有 1 行，PID 属于 **`erl`（Erlang）进程** → 这台机器装了**原生 RabbitMQ**，与 Docker 里的 `mall-rabbitmq`（宿主 **5673** → 容器 5672）并存。

- 🔴 **坑在哪**：`mall-portal`/`mall-admin` 的**本地** `application.yml` 写的是 `spring.rabbitmq.port: 5672`（portal `application.yml:43`），实际生效值来自 Nacos 覆盖成 5673；一旦 Nacos 那份覆盖缺失或有人按本地 yml 直跑，消息就会发到**原生那个 broker**，而你在容器上查队列深度 —— 表现为「消息发了但队列永远是 0」。
- **怎么证实例身份**（B1/B3 用的办法）：发一条已知订单，然后 `docker exec mall-rabbitmq rabbitmqctl -p /mall list_queues name messages` 看对应 TTL 队列深度是否 +1；只 +1 才说明链路真的接在容器上。
- 我**没有**停这个 `erl`（不是本轮起的进程，处置权在用户）。若它与 mall 抢 5672/15672 之类端口，按 §0 的纪律先问再动。

## 1. 启动顺序（实测于 00:14–00:24）

> 🔴 **起 servlet 服务前先备好两枚环境变量：`SA_TOKEN_JWT_SECRET` 与 `MALL_INTERNAL_TOKEN`**。前者 09-21 随 ③ 加入，后者 2026-09-22 随 D41（服务间内部凭据）加入。两枚都刻意**无默认值** ⇒ 缺任一个 admin/portal 直接起不来，这是刻意的 fail-loud，不是环境坏了，也别去补默认值。**`MALL_INTERNAL_TOKEN` 已于 2026-09-22 14:5x 发布进 `mall-{admin,portal}-dev.yaml`（纯 ASCII 追加，快照与 md5 见 OPS-1 日志）**；✅ **发布之后本机起服务不再需要它**（2026-09-22 16:0x 实测：env 里完全没有 `MALL_INTERNAL_TOKEN`，portal 照样 `Started MallPortalApplication` ⇒ 占位符由 Nacos 那份解析；`SA_TOKEN_JWT_SECRET` 同理已在 Nacos）⇒ 现在真正要备的是**「Nacos 可达」这一件事**，别再照本句去 export 两枚值。🔴 **它不是 `@RefreshScope`：改 Nacos 不重启不生效，轮换必须重启两侧**（与 jwt 那把的行为相反，别照搬）。本机要取值做判据：`docker exec mall-nacos sh -c 'grep -A2 "^mall:" /home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/mall-portal-dev.yaml'`，不得写进仓库/日志/提交信息。判据要**逐服务单独验一次**（先例坑：网关从来没配过 jwt 那个键，见 D38 的更正与 D41）。~~🔴 **但 `mall-search` 是例外，仍要 env**~~ ⇒ 🔴 **该口径由批62（09-28）翻面：这件批20（09-24）就做完了，中间挂了四天假欠账**。现证三件：① `mall-search-dev.yaml` 第 16-18 行就是 `mall: internal: token:`（417 字节、md5 72e4862003f8）；② 三枚 dataId（search/portal/admin）的该值 md5 互相一致 = c921a21afc39 ⇒ 不是各写各的；③ `env -u MALL_INTERNAL_TOKEN -u SA_TOKEN_JWT_SECRET` 起 search 照样 `Started MallSearchApplication in 12.59 seconds`（PID 33408）⇒ **起 search 不再需要先注 env**。旧那句的读数（09-22 17:4x 的 `Could not resolve placeholder`）**照原样留着** —— 那是当时那枚 dataId 的事实，不是笔误。

> 🔴 **批62 新出来的两条轮换判据纪律（做 `mall.internal.token` 这类构造期取值时照这个来，别再自己踩）**：① **发布回执 `true` 不等于立刻能读回新值** —— 现证：连发三枚 dataId 全回 `true`，而同一条脚本里紧接着的 GET，前两枚回读到的整文件 md5 **仍等于改前**、第三枚才等于新值；隔 2~3 分钟重读，三枚全等于新内容 ⇒ 这是**读后写陈旧**，不是写入丢失。② 所以轮换的判据**不能只看回读**：要么发完等 10 秒以上再读（复原那一轮就是 `sleep 12` 后三份 md5 与改前逐字相等才算复原成功），要么直接拿**服务侧行为**当判据（本批用的是同一个内部端点、只换请求头的三格：旧值 200 / 新值 400 系 401 / 无头 401）。🔴 反过来说：`mall.internal.token` 改完**必须重启**，`sa-token.jwt-secret-key` 那把的行为相反（签名不承重，踢人靠清会话，见 D46）—— 两别照搬。

```bash
# ① Docker Desktop（安装在 E 盘，不是 C 盘！）
powershell -NoProfile -Command 'Start-Process -FilePath "E:\Docker\Docker Desktop.exe"'
#    等引擎就绪：轮询下面这条直到返回版本号（本次约 45s）
docker version --format 'server={{.Server.Version}}'      # → server=27.5.1

# ② 容器（只起本阶段需要的，见 §4 的最小集）
docker start mall-nacos mall-redis mall-mysql mall-rabbitmq mall-es
#    健康判据：docker ps 里全部 (healthy)

# ③ JVM（模块目录内跑，端口 8201/8085/8081 分别对应 gateway/portal/search）
cd E:\java-agent\mall-dev
#    🔴 jvmArguments 里带 -Dfile.encoding=UTF-8：Sa-Token 写响应体用的是不带字符集的
#    String.getBytes()（javap 实测），本机 file.encoding=GBK → 中文 message 会变 GBK 字节。
#    ⚠️ 2026-10-01 批86 起**网关这一支已从代码面修掉**（P-34：body 的非 ASCII 先转义成反斜杠-u，
#    字节与平台编码无关）⇒ 该参数对网关 401/403 不再是必需；其它舱面（日志文件等）仍按本仓纪律带上
mvn -o -pl mall-gateway spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"
mvn -o -pl mall-portal  spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"
mvn -o -pl mall-search  spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"
mvn -o -pl mall-admin   spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"   # 8080，B2 起纳入常用集
#    🔴 **WO-1（2026-10-17 09:0x 现测）：上面那枚 `-Dfile.encoding=UTF-8` 对「读 Nacos dataId」这一环是承重的，⛔ 别当装饰**。
#    同一枚 `mall-portal-dev.yaml`（含中文注释、1633 B、95 个非 ASCII 字节、5 处 `ENC(...)`）做 2×2 四枪：
#      含中文 × 带 flag   ⇒ `Load config[...] success` + `Started MallPortalApplication in 11.197 s` + 8085 + `/actuator/health` UP（db UP）
#      含中文 × **不带** flag ⇒ **`APPLICATION FAILED TO START` / `Config data resource 'NacosConfigDataResource{...encode='UTF-8'...}' does not exist`**
#      ASCII 版 × 带 flag   ⇒ success（10.654 s）    ASCII 版 × 不带 flag ⇒ success（24.325 s）
#    ⇒ 红只出现在「内容含非 ASCII × JVM 默认字符集 GBK」那一格（`java -XshowSettings:properties -version` 现证本机默认 `file.encoding=GBK`，Java 17 无 JEP 400）。
#    ⚠️ 两条**不要照抄**的过期归因：① 「非 ASCII ⇒ 配置不存在」缺一半自变量（服务端与 HTTP 读口不承重：`GET /nacos/v1/cs/configs` 回 `200` + `Content-Type: text/plain;charset=UTF-8`，
#    取回内容 sha256 与容器内 dump 文件 `/home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/<dataId>` **逐字节全等**）；
#    ② 那枚 `spring.cloud.nacos.config.encode: UTF-8`（六份 `application-dev.yml:9`）**挡不住这一格** —— 失败报文里它自己就印着 `encode='UTF-8'`。
#    具体在 nacos-client 哪一行把内容判成「不存在」＝本批未定位（INFO 档客户端没打取回失败行）。
#    🔴 批235 · T-46 起：dataId 含 ENC(...) 值的服务，启动前必须先注入主钥（jasypt.encryptor.password 的
#    环境变量形式，⛔ 不进命令行参数——进程列表可见）。dev 的注入通道 = 本仓未跟踪目录里的密钥文件：
#      JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key) mvn -o -pl mall-gateway spring-boot:run ...
#    缺主钥 = fail-loud 起不来（批235 现证：DefaultLazyEncryptor 抛
#    "either 'jasypt.encryptor.password', ... must be provided" ⇒ SaTokenConfig 绑定失败 ⇒ APPLICATION FAILED TO START）。
#    🔴 **批236 起：四枚 Java dataId 全部已加密**（gateway 1 键 / portal 5 键 / admin 8 键 / search 2 键 = 16 处 `ENC(...)`），
#    ⇒ **上面四条起服命令都必须带 `JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key)` 前缀**，缺一枚就起不来（这是判据不是事故）。
#    各枚的 fail-loud 触发层不同（现证）：gateway 在 `SaTokenConfig` 绑定、portal 在 `Failed to bind properties under 'spring.datasource.password'`。
#    配套改动（同批）：这四方 `application-dev.yml` 的 `spring.config.import` 已关成 `refreshEnabled=false`，
#    ENC 配置的变更走「发布 + 重启」；⚠️ 未带这个开关的**旧实例**（改造前起的进程）收到 nacos 刷新会把 ENC 字面量裸回。
#    口令轮换时按 T-15 纪律连带换密文重发。
#    🔴 批237 · T-46：`mall-{admin,portal}/src/main/resources/application.yml` 的 `spring.data.redis.password` 已从明文改成 #
#    `${MALL_REDIS_PASSWORD:}`（空默认 = 无口令，形状照同文件既有约定 `${MALL_AI_READONLY_*:}`；⛔ 不是给密钥补默认值）。
#    什么时候要 export 它：① 你连的 redis 真配了 requirepass；② prod 要口令那一路径。dev/IT 两处实况都是无口令 ⇒ 不需要它，起了也别以为「没配就跑不起来」。
#    🔴 批248（2026-10-08）自起 6381 口令 redis 实测两发（⛔ 没动隧道）：① **命令行** `--spring.data.redis.password=` 给对口令 ⇒ admin 起得来（6.44 s）+ health `redis:UP` + 登录 200 ⇒「真给口令也能连」成立；② 只给 env ⇒ **NOAUTH 启动失败**（`pathResourceRulesHolder` 吃 redis，fail-loud）——根因现证 = dev dataId 的 `spring.data.redis.password:` 是**显式空键**（配置源优先级高于本地 yml 占位）⇒ **env 在 dev 面被遮蔽**。要连口令 redis：dev 一律命令行覆盖；env 那条属 prod（dataId 不带该键时）语义。取证 `logs/2026-10-08-批248-redis口令格真给口令也能连与dev遮蔽.md`。
#    回归跟跑：门禁 424 + `AdminSessionGuardIT` 3/3（该类吃 redis + sa-token 登录）⇒ 换成空默认没打坏测试档；IT 夹具只覆盖 redis host/port、没覆盖 password（现证）。

# ③.5 🔴 **ollama = 本机 embedding 依赖**（2026-09-30 现证；此前本文件**整篇没有它**，是个缺口）
#     A2.1 的混合检索有两条腿：BM25（ES）与 **kNN（要 query 的 embedding）**。embedding 走本机 ollama
#     `/api/embeddings`、模型 `bge-m3:latest`（1024 维）；端点来自 Nacos `mall.ai.es.ollama-base-url`（现值 127.0.0.1:11434）。
#     🔴 **它没起 ⇒ 整条检索腿抛 ConnectError ⇒ 政策题一律回「帮助中心没找到」**：
#        `POST /mall-ai/retrieval/search` 会回 `{fallback:true, hits:[], reason:"search-unavailable"}` ——
#        那个样子**看起来像"库里没有这条"，不像故障**（2026-09-30 我就先误判成"语料没进索引"，实际语料 48 chunk 早在）。
#     起法（**无头**；⛔ 别用 CLI `ollama list`，实测它会拉起桌面应用）：
#       OLLAMA_MODELS="D:\Ollama model-location" "%LOCALAPPDATA%\Programs\Ollama\ollama.exe" serve
#     就绪判据：`GET :11434/api/tags` 回 200 且列出 `bge-m3:latest`
#       （模型 5.5G **已在 D 盘**，别以为要下；模型目录由 env `OLLAMA_MODELS` 指过去）。
#     取证：`logs/2026-09-30-批80-4-检索腿复活-ollama依赖.md`
# ④ mall-ai 侧车（Python，批66；网关 /mall-ai/** → 127.0.0.1:8000）。前置：Nacos dataId `mall-ai-dev.yaml` 在位（批66 已建）。
#    解释器显式写绝对路径（PATH 上另有 WindowsApps 转发器与 F:\anaconda 两个候选，别用裸 python 猜）。
cd E:\java-agent\mall-dev\mall-ai
E:\python3.13\python.exe -m venv .venv                                  # 首次
.venv\Scripts\python.exe -m pip install -r requirements.txt            # 首次 / requirements 变更后
.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000
#    就绪判据：日志一行「mall-ai 就绪 {...}」（只报长度不报值）+ GET :8000/health 回 {"code":200,...}
#    A-P1（2026-12-07）起另加就绪检查 GET :8000/ready：配置已加载 + checkpoint 目录可写 + 只读库 SELECT 1
#      （ops_reader，连接/读各 1 秒超时）⇒ 全过 200 {"data":{"ready":true}}；任一不过 503 + 稳定 reasons
#      （config_missing / checkpoint_unwritable / db_unreachable）。/health 只证明进程活着，⛔ 别拿它当就绪。
#      查库分支要 MALL_OPS_READER_PASSWORD：缺了服务照常起、/ready 如实回 db_unreachable；
#      也可用 mall.ai.readiness.check-db=false 临时关掉这一项。开发期起法 = document/sh/start-mall-ai.sh
#      （exec 给 uvicorn，SIGTERM/CTRL_BREAK 优雅退出；实测空闲态 0.2s 退出，日志有 "Application shutdown complete"）。
#    A-P2（2026-12-07）起网关把 /mall-ai 拆成两条路由（`mall-gateway/src/main/resources/application.yml`）：
#      · `mall-ai-sse`：`Path=/mall-ai/ops/diagnosis/*/events`，response-timeout **620000**（600 秒诊断租约 + 20 秒余量）；
#      · `mall-ai-api`：`Path=/mall-ai/**`，response-timeout **10000**、connect-timeout 3000。
#      🔴 顺序不能换：SSE 必须排在 `/**` 前面，否则长连接回到 10 秒。mall-ai 连不上/超时统一由
#      `MallAiFallbackFilter` 回 503 `{"code":50301,"message":"AI 服务暂不可用，请稍后重试","data":null}` + `Retry-After: 5`，
#      ⛔ 不再把 502/HTML 错误页透给前端。判据：停 mall-ai 后普通接口 1 秒内 503；SSE 静默 15 秒再推事件仍能收到
#      （10 秒路由会先掐断）——2026-12-07 真栈读数见任务栏 A-P2。
#    admin → mall-ai 的客户端另有轻量熔断（`MallAiOpsClient`）：连续失败 3 次（连接失败/读超时/5xx）⇒ 30 秒内
#      直接回同一形状的 50301，不再等 10 秒；到期放一个探活请求，成功关闭、失败重开。三态日志 grep `[mall-ai] 熔断`。
#      配置键：`mall.ai.read-timeout-ms`（默认 10000）、`mall.ai.connect-timeout-ms`（3000）、
#      `mall.ai.circuit-breaker.enabled`（true）、`mall.ai.circuit-breaker.failure-threshold`（3）、`mall.ai.circuit-breaker.open-ms`（30000）。
#    🔴 批236 · T-46 改了这半支的取数来源：`mall.ai.llm.api-key` / `mall.ai.internal.token` / `mall.ai.langfuse.secret-key`
#    三键的值**不再进 dataId**，改环境变量注入（Python 侧不吃 Jasypt ⇒ 甲案的 Python 半支；⛔ 不引非标库、⛔ 无默认值）：
#      MALL_AI_LLM_API_KEY / MALL_AI_INTERNAL_TOKEN / MALL_AI_LANGFUSE_SECRET_KEY
#    🔴 **续推轮又收进来第四把**：`mall.ai.ticket.secret` ⇒ `MALL_AI_TICKET_SECRET`（dataId 那份 784→693 字节，现读零命中）。
#      这枚是**能力键不是必填键**：给了 ⇒ 票本地验签（三段 JWT 快路）；不给 ⇒ `ticketSecretSet=N` 且**服务照常起**、
#      票回源问 Java（批70 那条降级路，选路在 `mall-ai/app/ticket.py:72`）⇒ **换的是通道、不是必填性**，
#      两向判据在 `tests/test_config.py::test_ticket_secret_channel_changed_but_not_its_nature`。
#      ⚠️ Java 侧不读这把键（`grep -rn "ticket.secret\|TicketSecret" mall-*/src/main` = 0 命中，02:0x 现证）⇒ 删它不影响网关/portal/admin。
#    dev 的注入通道 = 未跟踪文件 `.qoder-tmp/b236/ai-env.sh`（真值只在 Nacos 的 ENC 之外这一份 + 发前快照里），起法：
#      source ../.qoder-tmp/b236/ai-env.sh && .venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000
#    两向现证（批236）：带 env ⇒ `mall-ai 就绪 {apiKeyLength: 65, internalTokenLength: 64, langfuseKeysSet: Y, ticketSecretSet: Y}`
#      （与改前逐项相等）；不带 env ⇒ uvicorn **exit=3 / Application startup failed**，报
#      `缺环境变量（…）：MALL_AI_LLM_API_KEY（对应键 mall.ai.llm.api-key）、MALL_AI_INTERNAL_TOKEN（…）`，8000 从未监听。
#    ⛔ dataId 里**重新出现**这三键也会被拒（`app/config.py` 的 leftover 守卫，防有人把明文发回去）；
#    其余键（含 `mall.ai.ticket.secret`、`langfuse.host/public-key`）仍从 Nacos 读，缺必填键照旧 fail-loud（见 docs/api/ai.md §5）。
#
# ④.5 🔴 **L1 精排 sidecar**（`rerank_server/`，批72 落码 / 批72-补 加 int8 量化档）—— 本文件此前**整篇没有它**，是个缺口
#     它与 ④ 的 :8000 **不是一个进程**：单独一个端口（缺省 **8011**），单独一份 `requirements.txt`（torch CPU 档，⛔ 不并进主 requirements）。
#     主服务只在配了 `mall.ai.rerank.base-url` 时才会调它（缺省**不启用**，检索照走 RRF）；不起它也不会把检索弄坏。
#       cd E:\java-agent\mall-dev\mall-ai
#       .venv\Scripts\python.exe -m pip install -r rerank_server\requirements.txt        # 首次（会拉 torch CPU 档，较大）
#       .venv\Scripts\python.exe -m uvicorn rerank_server.server:app --host 127.0.0.1 --port 8011
#     就绪判据：GET :8011/health 回 {"code":200,...}；🔴 **模型在首次 /rerank 才装载**（fp32 装载 6~10 s，int8 再 +3 s）
#     🔴 模型目录 `rerank_server/models/` 是 **gitignored**（2.27 GB，不进仓库）；目录不在 ⇒ /rerank 回 **503**
#     🔴 量化档 `MALL_RERANK_QUANTIZE`：**缺省 int8**（2.07× 加速），`none` = 旧的 fp32 ⇒ 读数与代价见 `docs/api/ai.md` §14
#     🔴 候选池 `mall.ai.rerank.candidates` **代码缺省 10**（批72-补4 由 20 收到 10，拿召回宽度换延迟）⇒ 见 `docs/api/ai.md` §14.1
#     ⚠️ 它是会吃 CPU 的口，`/rerank` 缺/错 `X-Mall-Internal-Token` ⇒ **真 401**（不能匿名驱动）；
#       🔴 起它时**必须配 `MALL_INTERNAL_TOKEN`**（与主服务同一枚）：**未配置 ⇒ /rerank 一律 503（fail-closed）**，⛔ 不匿名服务（批116 修，改前是 fail-open）；收口按 §3.2 只停自己起的
#
# ④.6 🔴 **向量面对齐作业**（`jobs/embedding_job.py`，批71 落码；**常驻形态＝乙 / 失败账＝Ⅰ**，见 `docs/decisions.md` **D77**）—— 本文件此前也没有这件
#     三张面：product（`pms`→`ai_product_vector`）/ faq（admin 内部口→`ai_faq_vector`）/ comment（`pms_comment`→`ai_comment_vector`）；一趟 tick 补缺、刷变、删多（只 embed 变化集）。
#     🔴 读侧**分页拉全量**（批116）：改前单页截断会把"没读到的那批"当已下架 ⇒ 把有效向量**真删**（语料超一页即触发）。
#     🔴 读侧翻页**已是 `search_after` 游标**（批272 / B5）：`from/size` 的 `max_result_window`（1 万条）顶已解 ——
#        旧实现在**恰好 1 万条**时就会 `RuntimeError`（整除边界第 21 页，真 ES 现证：旧 `RAISED` / 新 `pulled=10000 ok=True`）；
#        游标键 = 各面唯一业务键（`pms.id` / `product_id` / `[faq_id|comment_id, chunk_no]`），⛔ 别拿块级 `doc_id` 字符串当 sort。
#     🔴 写入侧走 **`_bulk`**（批274 / B3b）：`need` 的 upsert 与 `gone` 的 delete 合成一批（分片 1000），写后**显式 refresh 一次**
#        （可见性 16 ms 档 ⇒ ⑤-4 口径不变；三档实测 51.9 → 2270 doc/s）；⛔ payload 就地补齐仍是逐条 `_update`。
#     🔴 它是**独立常驻进程**（⛔ 不挂进 `app/main.py` 的 lifespan）：由进程管理器守护，生产 Linux 用 systemd、本机 Windows 用 NSSM；与 ④ 的 :8000 **不是一个进程**。
#     起法（dev，前台/手工；🔴 cwd 必须是 mall-ai，入口是**模块**不是脚本）：
#       cd E:\java-agent\mall-dev\mall-ai
#       .venv\Scripts\python.exe -m jobs.embedding_job --interval 30 --face all
#     判据⑤-4 要求「增量 ≤1 分钟」⇒ interval 必须 ≤60（缺省 30）；`--face {all|product|faq|comment}` 选面、`--once` 只跑一趟、`--dry-run` 不写索引只报该补/该刷/该删。
#     巡检：真读数看日志里的 `embedded=/unchanged=` 与三张索引的 `_count`；先跑 `--dry-run` 看不写的那一版。
#     systemd（生产**模板**，⛔ 本仓不代部署；路径按现场填；⛔ 凭据不写进 unit —— 仍只从 Nacos 读）：
#       [Service]
#       WorkingDirectory=/opt/mall/mall-ai
#       ExecStart=/opt/mall/mall-ai/.venv/bin/python -m jobs.embedding_job --interval 30 --face all
#       Restart=always
#       RestartSec=10
#     ⚠️ **失败账先不建**（D77 取 Ⅰ）：对齐失败只进日志、靠重跑自愈；确需追溯再走 DDL 纸面（`原待拍板与移交件 05` `T-58`）。
```

### 1.1 一个会静默毁掉启动的坑（2026-09-21 16:0x 自纠）

`export MSYS_NO_PATHCONV=1` **绝不能出现在与 `mvn` 同一条命令（或同一 shell 会话）里** —— 它会让 mvn 自己的 java 进程拿不到 classpath，日志里只有一行「错误: 找不到主类 org.codehaus.plexus.classworlds.launcher.Launcher」，看着像依赖坏了/OOM，实际是路径改写。本轮就这么把网关弄死过一次。需要它的是 `curl`/`redis-cli -p /mall` 这类参数，**逐条内联**：`MSYS_NO_PATHCONV=1 curl ...`。

### 1.2 权限规则表的健康检查（B2 起每次起 gateway 后跑一次）

```bash
docker exec mall-redis redis-cli -p 6379 hlen auth:pathResourceMap    # 期望 31；=0 说明规则表空了
```
=0 时若 `mall.auth.deny-admin-path-without-rule=true`，**连超管与重建入口本身都会 403**（实测），只能靠重启网关退回 false 再 `GET /mall-admin/resource/initPathResourceMap` 恢复。

**实测耗时**：gateway `Started MallGatewayApplication in 14.744 seconds`、portal `in 13.629 seconds`；三个 JVM 可并行起（互不依赖，只依赖 nacos/容器已在跑）。

## 2. 健康门禁（起完必须过，否则别开始改代码）

```bash
docker exec mall-redis redis-cli -p 6379 ping                                  # 期望 PONG
docker exec mall-mysql sh -c 'mysql -uroot -p1234 -N -e "select count(*) from information_schema.tables where table_schema=\"mall\""'   # 期望 78
export MSYS_NO_PATHCONV=1
curl -s -m 15 -o /dev/null -w 'http=%{http_code}\n' localhost:8201/mall-portal/seckill/sessions   # 期望 200（证明 网关→Nacos 发现→portal 整条通）
curl -s -m 15 -o /dev/null -w 'http=%{http_code}\n' localhost:8201/mall-search/esProduct/search/hotwords?size=3                          # 仅起了 search 时；期望 200
```

⚠️ `MSYS_NO_PATHCONV=1` **只能内联给 curl 用**，与 `mvn` 同条命令会让 java 拿不到 classpath（报「找不到主类 Launcher」，看着像 OOM 但不是）。


### 2.1 死信队列巡检（批64 新增 —— `T-18` 补上 DLX 之后，告警面就是这一条命令）

```bash
# 云机形态（服务连的是那台）：
ssh mallcloud "sudo docker exec mall-rabbitmq rabbitmqctl -p /mall list_queues name messages consumers arguments"
```

🔴 期望值（批64 于 09-28 18:5x 迁完的 dev 云机现值，逐条读出来的）：`mall.seckill.cancel` 的 arguments = `[{x-dead-letter-exchange, mall.seckill.dlx}, {x-dead-letter-routing-key, mall.seckill.cancel.failed}]`、`consumers=1`（说明消费端挂在带死信参数的队列上）；`mall.seckill.cancel.dlq` 存在且 `consumers=0` —— ⚠️ **故意不挂消费者**：一挂就等于把死信悄悄吃掉，深度再也看不见。`mall.seckill.cancel.ttl` 的参数不变（它仍指向业务 exchange，那是延迟投递不是死信）。
阈值口径：**`dlq` 的 messages > 0 就是要人看**。本仓**没有告警链路**（没接 Prometheus/Alertmanager），所以这条命令就是全部的"告警面"——账面到此为止写「有读数入口」，不许写成「已接告警」；接进监控属运维窗口的事，登记在 `原待拍板与移交件 05` 档 B。
## 3. 停止纪律与关闭序列

### 3.1 一轮跑完的关闭序列（2026-09-21 00:46 实测过；⚠️ 那次连 `docker desktop stop` 一起做了，**2026-09-22 04:4x 起这一步作废**，见下面 ③）

```bash
# ① 停 JVM（先按端口反查 PID，确认是自己起的）
netstat -ano -p tcp | grep LISTENING | grep -E ":8201|:8085|:8081|:8000"   # 取 PID（:8000 = mall-ai 侧车，批66 起同口径）
powershell -NoProfile -Command 'Get-Process -Id <PID> | Select Id,ProcessName,StartTime'   # 核对确实是本轮起的 java
powershell -NoProfile -Command 'Stop-Process -Id <PID...> -Force'

# ② 停容器（只停本轮为任务起的，按 runbook §4 的最小集）
docker stop mall-nacos mall-redis mall-mysql mall-rabbitmq mall-es

# ③ 🔴 **不停 Docker Desktop 本体**（2026-09-22 04:4x 用户明令，旧稿的 `docker desktop stop` 作废）
#    这台机器的同一个 Docker 里还跑着**别的项目**的容器（`milk-tea-*`、`langfuse-*`、`codeharness-*` 等），
#    停引擎等于把它们一起停掉 = 越界。收口做到 ② 为止：只停本轮自己起的那几台，**引擎留着**。
#    要清 VM 由用户自己决定；任何情况都不要 `taskkill` 杀 Electron（会留脏 VM），也不要 `docker system prune`。

# ④ 验证：mall 自己的端口全释放、自己起的容器都已 Exited（别人在跑的容器不算残留）
netstat -ano -p tcp | grep -cE ":6380|:3307|:8201|:8085|:8080|:9200|:8000"     # 期望 0（含 mall-ai 侧车）
docker ps --format "{{.Names}}" | grep -c "^mall-"                        # 期望 0（只剩别人的容器）
```

`docker stop` 的容器数据在 volume 里，`docker start` 即回；但注意 **`docker stop` 会把 `unless-stopped` 标记为"用户显式停止"**，下次 Docker Desktop 启动**不会**自动拉起它们 —— 这正是让第二天环境可重现的关键（否则又会撞上 §0 的抢端口）。

### 3.2 纪律

- 🔴 **`mvn -o install -pl mall-common,mall-mbg` 必须在下游 JVM 全部停掉之后跑**（2026-09-21 统一步验实测）：Windows 下替换 `~/.m2` 里的 jar 会让**在跑的** JVM 已开的句柄对"尚未加载过的类"取不到条目 —— 表现为启动期加载的类（`WebLogAspect`）还在、运行期第一次懒加载的新类（`WebLogSanitizer`）抛 `ClassNotFoundException`，打出的接口是裸 HTTP 500，**看着像代码坏了其实是文件句柄**。正确顺序：**停下游 → install → 起**。
- 🔴 **网关能起来的前提是两处 `@ConditionalOnWebApplication(type=SERVLET)`**（`WebLogAspect`、`RequestParamGuardConfig`，2026-09-21 实测）：网关启动类在 `com.dev.mall` 包下且 pom 依赖 mall-common，**组件扫描会把 common 里带 `HttpServletRequest` 签名的 bean 吃进来**，WebFlux 侧没有 jakarta.servlet → 装配期 `getDeclaredMethods()` 急切解析签名 → `NoClassDefFoundError` 启动即失败。**别为了"看起来更干净"把这两个注解摘掉**；要给 mall-common 加新的 servlet 相关 bean，一律带同样的条件注解（`grep -rln "jakarta.servlet" mall-common/src/main/java` 就是这份清单）。
- 🔴 **只停自己起的进程与容器；Docker Desktop 本体不许停**（04:4x 用户明令：同一个 daemon 上跑着别的项目的容器，停引擎 = 把别人的服务一起干掉）。同理不许 `docker system prune`、不许重启引擎、不许改别人容器的 restart policy。
- 🔴 **只停自己起的进程**。停任何 JVM 前先 `netstat -ano -p tcp | grep LISTENING | grep :<端口>` 反查 PID，再确认该 PID 的 `StartTime` 在自己这轮之内 —— 直接按记忆里的 PID 杀会误杀（本机已因此把网关杀过一次）。
- `TaskStop` / 终止 `mvn spring-boot:run`、`npm run dev:h5` 的**包装器不会杀掉 java / node 子进程**，端口仍被占；要停必须按端口反查 PID 后 `Stop-Process`。
- ⚠️ **杀掉别的会话起的 JVM 会通过「后台任务失败」通知把那个冷会话唤醒**，它会带着过期认知回来改共享文件（`原基线队列台账` 已发生过一次）。
- 收尾要在日志里写明**留了什么在跑、PID 多少、怎么重启**；全停就明确写「环境已全停，下一轮按 §1 从零起」。
- **隔壁项目的容器**（`milk-tea-*` 等）：若因 §0 抢端口被停，要么恢复原状、要么在日志与 `error/` 里写清"停在什么状态、谁该负责恢复"，不要默默留着。

## 4. 各阶段的最小服务集（16GB 硬约束，别多开）

| 阶段 | 容器 | JVM | 明确不用开 |
|---|---|---|---|
| BUG-B1 越权与资损（订单/购物车/会员/券） | nacos, redis, mysql, **rabbitmq**（T-03 延时取消要真实 MQ）, **mongo**（T-07 浏览记录是 `@Document`，见 `MemberReadHistory.java:10`） | gateway, portal | es, search, admin |
| BUG-B2 鉴权与凭据 | nacos, redis, mysql | gateway, portal, **admin**(判 Q-04 绑定地址时才起) | 其余 |
| BUG-B3 秒杀一致性 | nacos, redis, mysql, rabbitmq | gateway, portal | es, search, mongo |
| BUG-B4 健壮性 | nacos, redis, mysql, rabbitmq | gateway, portal, admin | es, search |
| BUG-B5 搜索与热搜 | nacos, redis, mysql, **es** | gateway, search | rabbitmq, mongo, admin |
| BUG-B6 日志与观测 | nacos, redis, mysql, **rabbitmq**（`T-39` 要看消费/定时线程不 NPE）| gateway, portal, **admin** | es, search, mongo |
| B6 的「搜索侧日志」那条 | + **es** | + search | minio, mongo |
| 🔴 实测补充（2026-09-22 00:0x） | **`mall-search` 启动期就强依赖 ES 可达**（`SimpleElasticsearchRepository` 构造期连不上 → `UnsatisfiedDependencyException`，`Application run failed`）⇒ 判据要 mall-search 就必须先 `docker start mall-es` 并等 `(healthy)`，**不是懒加载** | — | — |
| 🔴 实测补充（2026-09-22 17:4x，第②步） | 起 `mall-search` 还**必须先给 `MALL_INTERNAL_TOKEN`**（它的 dataId 里没有该键，见 §1 与 D41）。不给 → `Application run failed` + `Could not resolve placeholder 'MALL_INTERNAL_TOKEN'`；给了 → 12 秒级起来，写端点已改挂 `/internal/esProduct/**`。🔴 **批62 翻面**：本行「它的 dataId 里没有该键」自 09-24 批20 起不成立，现读 417 字节那份第 16-18 行就是该键 ⇒ 起 search **不再需要先注 env**（零 env 实测 `Started MallSearchApplication`）；09-22 那两条读数照原样留，那是当时那枚 dataId 的事实 | — | — |
| Q5 集成测试 | **只需 Docker 引擎**（Testcontainers 自起容器） | 无（测试自己起上下文） | 业务 JVM 与 6 个业务容器都可停 |

- 🔴 **logback 的真实落盘路径不是仓库目录**（2026-09-22 00:0x 实测）：`logback-spring.xml:13` 的 `LOG_FILE_PATH = ${LOG_FILE:-${LOG_PATH:-${LOG_TEMP:-${java.io.tmpdir:-/tmp}}}}/logs`，本机没有任何覆盖 ⇒ 文件在 `\Users\<user>\AppData\Local\Temp\logs\debug\<spring.application.name>-yyyy-MM-dd-N.log`（另有同级 `logs\error\`）。**照旧写的 `logs/java/debug/*.log` 去 grep 会恒得 0 命中** —— 那是仓库里的开发日志目录（只放 `logs/*.md`）；也别把历史轮次 shell 重定向的 `portal2.log`/`gateway4.log` 当成 logback 输出。取判据前先确认文件与 mtime：`python -c "import tempfile,glob,os;print([(os.path.basename(f),os.path.getsize(f)) for f in glob.glob(tempfile.gettempdir()+chr(47)+"logs/debug/*.log")])"`
- `mall-mongo` **只在有 Mongo 载体的阶段起**：BUG-B1（T-07 浏览记录）已实测必需，`mall-minio`、`zipkin`、`sentinel-dashboard` 仍默认不起。
- 全开（6 容器 + 3 JVM）实测吃掉约 2.6GB（容器侧）+ 3×512MB 堆，留给 Docker Desktop/IDE/浏览器的余量很小 → **宁少勿多**。
- 🔴 **2026-11-24 翻面：默认主库已改为 Windows 原生中间件，Docker `bk-*` 只在用户通知同步时启动**。现行端口、手动备份与恢复步骤见 `docs/operations/native-primary-docker-backup.md`；下面这条 `CommerceMind` 默认形态保留为迁移前回滚历史。
- 🔴 **2026-10-10 批284 起：默认形态 = 本机 `CommerceMind`**（`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d`），七件宿主端口与配置同号（3307/6380/5673+15673/8848+9848+8850/9200/27017/9000+9001）⇒ 下表那些"归属"仍成立，**但"云机 + SSH 隧道"那套已退役**。⚠️ 内存：七件实占 ≈2.7 GiB，全起后宿主可用物理仅约 0.5 GB ⇒ 起 JVM 前先停不用的件。本节以下关于隧道/云机的段落按历史读。
- 🔴 **2026-10-10 23:23 + 10-11 00:0x 两道令 = 「手动档 + 最小必要起停」**（compose 现证 7 处 `restart: "no"`，用户不要"一开 Docker 就七件全起"）⇒ 要用中间件时**由 agent 自己 `up -d`，但只起点名需要的那几件**（纯 `mvn -o test` 一件都不起；IT 只要引擎在 + MinIO 在位；text2sql 要 mysql 且补跑过 `upgrade-ai-readonly-user.sql`），**用完把自己起的停净**；⛔ 默认别全起、⛔ 别把 `restart` 改回 `unless-stopped`/`always`、**用户自己在面板起的别代停**（要停先问一句）。形状现证（批286 恢复演练）：只起 `cm-mysql` + 一枚一次性恢复库（`docker run ... -p 127.0.0.1:33061:3306`），ES/Nacos/Mongo/MinIO/RabbitMQ/Redis **全程没起**，演练完 `docker rm -f` 那枚一次性件。数据在卷（`commercemind_*-data` + 复用的 `mall-minio-data`）⇒ 停容器不丢数据，`docker volume rm` 才是销毁；最小集之下**其余宿主口本就不通**，别拿"11 口不全通"判成环境坏了。

🔴 **2026-09-24 18:5x 起的默认形态不在本表里**：6 件中间件常驻云机 + 本机 SSH 隧道（本机 `mall-*` 常驻数 = 0）⇒ 见 `AGENTS.md` §3.9 与 `docs/operations/cloud-middleware.md`。**本表只在"确实要在本机起那套旧容器"时适用**，而且那时必须先停隧道（3307/6380/5673/8848/9848/9200/27017 与隧道抢端口）。
- 云机侧逐件空载 RSS 一手实测（8 GiB 机器，六件全起、含限额）：合计 used **3961 MiB**、`avail 3560 MiB`、`swap 在用量 120 K`；本机侧同口径实测：7 件全开 **2.79 GiB**、`vmmemWSL` 空载 **0.90 GiB** ⇒ 上限不是占用。

### 4.1 BUG-B1 轮的实测补充（2026-09-21 13:4x~14:3x）

- **启动耗时**：五台容器 `docker start` 后 25 秒内全部 `(healthy)`；gateway 与 portal 各一次起成功（portal 三次重启分别为 11.413s / 12.776s 启动完成）。本轮 portal 重启 3 次的原因依次是：改完码验证 → 换 Mongo 删除的调用重载 → 关掉 dev 端点开关验 404。**同类「改一批验一批」的改动要按 §2.5 的纪律合并成一次重启**，本轮第 2 次重启其实可以省掉（是我先把判据脚本写错导致的）。
- **`mall-mongo` 里只有 legacy `mongo` shell**：`docker exec mall-mongo mongosh ...` → `executable file not found in $PATH`；要用 `docker exec mall-mongo mongo --quiet --eval '...'`。库名 `mall-port`（`application.yml:31-34`），集合名是 **`memberReadHistory`**（Spring Data 默认取类名首字母小写，不是 snake_case）→ 数文档前先 `getCollectionNames()`，别按 MySQL 习惯猜表名。
- **查 RabbitMQ 队列必须带 vhost 且关掉 MSYS 路径改写**：portal 用的是 `/mall` vhost，而 Git Bash 会把 `-p /mall` 改写成 `-p F:/Git/mall` → 查的是默认 vhost，深度读数与业务侧看到的不是同一个队列。正确姿势：
  ```bash
  export MSYS_NO_PATHCONV=1
  docker exec mall-rabbitmq rabbitmqctl -p /mall list_queues name messages
  docker exec mall-rabbitmq rabbitmqctl -p /mall purge_queue mall.order.cancel.ttl   # 需要干净对照时
  ```
  为什么要 purge：见 `docs/backend/mq-queues.md` §2 —— 同队列混投不同 TTL 会队首阻塞，不清空就测不出 60 秒档的到期。
- **`oms_order_setting.normal_order_overtime` 是驱动超时链路的最短路径**（单位分钟，默认 120）：它同时决定 `sendDelayMessageCancelOrder` 的延迟时长与 `cancelTimeOutOrder` 的扫描窗口。🔴 **改小之后必须改回 120**：dev/prod 的兜底定时器已开（`mall.order.timeout-cancel.enabled=true`，D47），portal 在跑就每 10 分钟真扫一轮，不必等你手动点 dev 端点。⚪ 09-23 批14 前置起**秒杀单不再被这把扫描波及**（SQL 加了 `IFNULL(o.order_type,0)=0`），调小它只会关掉普通待付单。09-21 那轮实测恢复为 120（⚪ 本批没连库，未复跑）。
- **判据脚本发列表参数要 `doseq=True`**：`urllib.parse.urlencode({'ids': ['a','b']})` 不开 `doseq` 会发出 `ids=['a', 'b']`（整个列表被 `str()` 成一个字符串）→ 服务端收到一个非法值，表现为「代码没生效」。本轮 T-07 就是先被这个坑误判一次才去改 `remove()` 的重载。
- **测试数据留档**：会员 `b1probea`(id 12) / `b1probeb`(id 13)，口令 `Probe123`，注册走 `/sso/getAuthCode` + `/sso/register`（dev 回显验证码）。他们的订单 87~94、购物车与浏览记录**保留未清理**（供 B2/B4 复用双会员场景），库存侧净变化是 `pms_sku_stock.id=101` 的 `stock 100→99`（一笔模拟支付）。

## 5. 自动化作业的处置边界

作业第 1 步遇到以下情况**要停下并写进 `error/`，不要自行扩大动作范围**：

1. mall 端口被**非本项目**容器占用（§0）→ 记录占用者名字与端口，问用户；
2. Docker Desktop 起不来 / 引擎轮询超时 → 记录 `docker version` 原始报错；
3. 健康门禁任一条不过 → 记录命令与输出，不要"绕过验证继续改代码"。

> 🔴 **2026-12-14 现证（Resource Saver 又一轮）**：Docker Desktop 4.38.0（`disableUpdate=true`）开着 Resource Saver（`useResourceSaver=true`、`AutoPauseTimeoutSeconds=1800`）；空闲后 `com.docker.backend.exe.log` 出现 `PauseHDL ... GET /ping context deadline exceeded`，紧接着 `wsl.exe -l -v --all: context deadline exceeded`，引擎报 `bootstrapping in the main distro` 并弹「Unexpected WSL error」。此时 `wsl --shutdown` 也会挂死，非管理员杀不掉 `vmmemWSL`；恢复必须用**管理员** PowerShell 执行 `Stop-Service WSLService -Force; Start-Service WSLService`，再启 Docker Desktop（2026-12-14 实测 25 秒恢复）。根治建议：关掉 Resource Saver（面板里关，或 `settings-store.json` 的 `useResourceSaver=false`），或升级 Docker Desktop/WSL；只把超时从 600 改到 1800 只能延后、不能消除。

## 6. JWT 签名密钥轮换窗口（✅ **已于 2026-09-21 21:1x~21:2x 执行完毕**，取证 `logs/2026-09-21-统一步验-环境与B4.md` §3；细则与取证见 `docs/decisions.md` **D38**）

> ⚠️ **本节原有两条前提被本轮实测推翻，先改这里再照做**（原文保留在下面以便对照）：
> 1. **「三处不同步 = 全站 401」不成立**。实况是：网关**从来没配** `sa-token.jwt-secret-key`（`mall-gateway/application.yml` 的 `sa-token` 段无此键、Nacos 四个 dataId `grep jwt-secret-key` → 0 命中），而改前测「会员/后台 token × 直连/经网关」四种走法**全部 `code:200`**。三处同步**照做**（语义一致性，且将来换 `Stateless` 模式才不埋雷），但不要按"不做就全站故障"的口径描述风险。
> 2. **「换密钥 ⇒ 旧 token 失效」不成立，所以步骤 7 是必需而不是建议**。实测：轮换前签发的那枚 token 在换密钥**之后**仍 `code:200`（直连与经网关各一次）；清掉 52 个 `Authorization:*` 会话键后同一枚才变 `HTTP 200 + code:401 暂未登录或token已经过期`。根因：`StpLogicJwtForSimple`（Simple 模式）下 token 串实质是 **Redis 会话的键**（键名实测 `Authorization:memberLogin:token:<jwt>` / `Authorization:login:token:<jwt>`，**不是** `satoken*`），签名不参与登录判定 ⇒ **判据② 的正确形态 = 「清会话后一律 401」**。同族第二证据见 `docs/security-review.md` 的 T-15（离线伪造三种做法全 401）。
> 3. **Nacos v3.0.3 的两条读回陷阱**（本轮踩实）：① 发布后 `GET /nacos/v1/cs/configs` **读回的是旧内容**（md5 与改前逐字节相同）⇒ 发布判据只能看各服务日志的 `Refresh keys changed: [sa-token.jwt-secret-key]` + 容器内 `wc -c /home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/<dataId>`；② `v1/cs/history` → 410、`v3/console/*` → 404、`v3/admin/*` → 403（`NACOS_AUTH_ENABLE=false` 也没有 console 用户）⇒ **拿不到"历史版本号"**，D22 第三条以「本机快照 + md5 + 重发快照」替代。
> 4. ✅ 本轮执行结果：真值只进 Nacos 三个 dataId（`mall-{gateway,admin,portal}-dev.yaml`，追加纯 ASCII 的 `sa-token.jwt-secret-key`，回读三处 sha256 指纹一致、长度 96）；仓库两处已改成 `${SA_TOKEN_JWT_SECRET}`（**无默认值 = Nacos 缺失即启动失败**）⇒ **本地起 admin/portal 不再需要任何环境变量，但离线/无 Nacos 环境起不来是设计行为**，别去补默认值。

**为什么必须是一个"窗口"而不是随手一次改动**：这把密钥有**三个使用方**（admin yml、portal yml、Nacos 里的 mall-gateway 配置），不同步＝网关与服务互相验不过签名＝**全站 401**。且仓库 yml 一旦改成无默认值的占位符，**Nacos 没配好就起服务 = 登录接口直接抛「请配置jwt秘钥」**。

顺序（每步都要留读数，别跳步）：
1. 起 Nacos（§1 的容器段），**只读核对**三处现状：`mall-gateway.yml`、`mall-admin.yml`、`mall-portal.yml` 里 `sa-token.jwt-secret-key` 各自是什么、以谁为准。
2. 生成真值：`openssl rand -base64 64`。**只写进 Nacos，不落任何文件、不贴进对话/日志/提交信息**。
3. 按 D22 四条硬条件发布三个 dataId（一次一个、diff 原文写进 `logs/`、纯 ASCII、记下历史版本号）。
4. 仓库侧把 `mall-admin/.../application.yml:115`、`mall-portal/.../application.yml:149` 改成 `jwt-secret-key: ${SA_TOKEN_JWT_SECRET}`（**不给默认值**，宁可 fail-loud）。
5. 低峰重启 gateway → admin → portal（B4/B6 改过 mall-common，本轮顺带满足"`install` 后重启全部下游"）。
6. 判据：① 新登录成功；② **轮换前拿到的旧 token 一律 `code:401`**；③ 经网关访问 `/mall-portal/**` 与 `/mall-admin/**` 都能过（证明三处一致）。
7. 主动清会话（不等自然过期）：清 Redis 的 `satoken*` 键（键前缀实测口径见 §1），并提前公告需重新登录。
8. 回退：任一判据不过 → Nacos 回退到第 3 步记下的历史版本号，重启三服务，再排查。

**已装好的防回归**：`document/sh/secret-scan.sh`（pre-commit，只扫代码/配置，不扫 docs/logs/error），应急放行 `QODER_SECRET_SCAN_SKIP=1` 后必须在 `logs/` 写原因。CI 侧扫描待接（本仓目前无 `.github/workflows`，且 GitHub 443 间歇不通）。

## 7. 相关

- 决策：`docs/decisions.md` D27（热搜 IP 口径）、D28（搜索双源）、D29（高亮可辨性用颜色）
- 测试门禁与镜像 tag 约束：`docs/testing.md`
- 配置生效链与 Nacos 发布纪律：`docs/architecture.md`
- 未解决问题登记：`error/README.md`

## 8. 图片上传后的地址可达性（M1③ 后半件查证，2026-09-23 02:0x，零服务读码）

原判据写的是「图片一律**绝对地址**」—— 本轮查证：**这条字面已经满足，方向定错了**，真正会坏的是绝对地址的 host。

| 分支 | 上传返回什么 | 结论 |
|---|---|---|
| MinIO（本地默认，`VITE_USE_OSS=false`） | `mall-admin/.../controller/MinioController.java:95` 返回 `ENDPOINT + "/" + BUCKET_NAME + "/" + objectName` ⇒ 已经是绝对 URL | ✅ 绝对；🔴 但 host 取自 `mall-admin/src/main/resources/application.yml:72` 的 **`minio.endpoint: http://localhost:9000`** |
| OSS（`.env:6` 是占位 bucket，默认不开） | 前端拼 `host + '/' + dir + '/' + name`（`mall-admin-web/src/components/Upload/multiUpload.vue:138`），`host` 来自 `OssServiceImpl.java:81 setHost(action)` | 形式上也是绝对；本地不参与判据（占位值） |

🔴 **所以症状不是"相对路径不显示"，而是"只有上传那台机器能看图"**：`pms_product.pic` 会存成 `http://localhost:9000/mall/20260923/<uuid>.jpg`，手机/另一台机器/同事浏览器一律图裂。🔴 **2026-10-01 批91 更正 —— 这句已过期**：现读 `document/sql/mall.sql` 里 **`macro-oss` 0 次、`localhost:9000` 493 次**（dump mtime 09-24 晚于本文成稿）⇒ **种子数据同样是 `localhost:9000`**，下面那句「种子存的是公网 OSS」作废。更正稿来自 PC 仓 `plan/pc/PC-05-P10-历史媒体URL批量改写方案（纸面·待授权）.md` §2.3（它当时因本文件在别人 WIP 里而没敢改）。**（原文存照）** ~~种子数据看不出问题，因为 `document/sql/mall.sql` 里存的是公网 `http://macro-oss.oss-cn-shenzhen.aliyuncs.com/...`（本轮实测 grep 回来的原文）。~~

**正确的修法（两件，都需要你定，我没动）**：
1. 配置层：给 `minio.endpoint` 一个**对外可访问地址**（或加一个只用于回显的 `minio.public-endpoint`，上传仍走内网、返回给前端的 URL 用公网口）。属运维口径，与 `T-13` 的"端口暴露"是同一片地。
2. 数据层：已经以 `localhost:9000` 入库的历史 URL 要批量改写 ⇒ 这是**改业务数据的 UPDATE**，按规矩要你授权，本轮一条都没执行。

⚠️ **旧稿那句「本轮没有起 MinIO 也没有真上传」已被推翻**（写于 02:0x 的零服务读码轮，当时引擎 `paused`）：上传通道的端到端读数其实已有两发 —— M1②（`logs/2026-09-23-M1-②上传通道端到端与①复跑失败.md:15`，经网关）与本节下面的批8（直连 admin）。取证全文：`logs/2026-09-23-批8-MinIO回显host端到端与ES半边留档.md`。

✅ **批8 真读数（2026-09-23 10:13~10:15 `date` 实测；环境 = `mall-nacos/mall-mysql/mall-redis/mall-minio` 四容器 + `mall-admin` 一枚 JVM（`-Xmx512m -Dfile.encoding=UTF-8`，PID 9448 由 8080 端口反查、`tasklist` 确认是 java.exe 才杀），收口已按 §3.1 停净）**：

| 判据 | 读数 |
|---|---|
| 真上传（75 字节 PNG，带后台 token 打 `POST :8080/minio/upload`） | `http=200 + code=200`，`data.url = http://localhost:9000/mall/20260923/e61a9f9de3d249728a68c9b3a868c577.png`、`name = b8-probe.png` ⇒ 对象键 = **服务端日期 + 32 位 UUID**，客户端名只进回显 |
| 上表那句「只有上传那台机器能看图」的**成立半边** | `GET` 那个 URL：`http=200 bytes=75 type=image/png`，`cmp` 与上传件**逐字节相同** ⇒ 对象没坏，坏的只是 URL 里的 host |
| 🔴 **新增：定性修法的一条事实** | 同一对象键把 host 换成本机局域网地址 ⇒ `GET http://192.168.100.1:9000/mall/20260923/e61a…png` 同样 `http=200 bytes=75 image/png` ⇒ **MinIO 本身在 LAN 上可达**，"图裂"是**回显串取了 `minio.endpoint` 的 host**，不是端口/部署问题 |
| 清账 | 该探针对象经容器内 `mc rm` 删除后 `GET` 回 `http=404`；`mc alias` 同步 `remove`，桶内只剩前几轮的 2 个对象（未动） |

⇒ **上面「正确的修法」第 1 条要按此更正**：`minio.public-endpoint`（只用于回显、上传仍走内网）**不需要动 MinIO 部署，也就不属于运维口径** ⇒ 与 `T-13` 的端口暴露面**不是同一片地**（旧稿那句判错了）。第 2 条（历史 URL 批量改写 = 改业务数据的 `UPDATE`）不变，仍要授权。

✅ ~~仍未验的半边~~ → **两条链路现已全部进网（2026-09-23 12:04~12:2x 的「批8 最后一件」）**：旧稿那句「MinIO 与 ES 都还没固化成断言」**先过期在 ES 那半边**（11:0x~11:2x 的批8续只翻了 `docs/api/search.md`，本行没跟着改 ⇒ 本批按现证改写），**现两半都结案**。真读数：`mall-search` 的 `SearchEsChainIT` 2 条（11:15:17→11:16:12）+ `mall-admin` 的 `MinioUploadEchoIT` 2 条（**12:09:40→12:10:54 `Tests run: 2, Failures: 0, Errors: 0`**，35.94 秒），合跑三模块 **60/60**、默认门禁 **84** 不回退。MinIO 那两条钉的正是本节上面那张表的形状：把 `minio.endpoint` 用 `@DynamicPropertySource` 注入成**容器随机映射地址**（实测 `http://localhost:49715`）⇒ ① 回显 `data.url` 的 host:port 必须跟着它、对象名形状 `yyyyMMdd/32hex.png`、客户端报 `text/plain` 而扩展名仍是 `png`；② JVM 内真 `GET` 那个回显 URL ⇒ `200` + `image/png` + 与上传件逐字节相同。**🔴 变异证明**：把 `MinioController.java:95` 的 `ENDPOINT` 换成硬编码 `http://localhost:9000` ⇒ ①当场 `Failures: 1`（`.qoder-tmp/it-b10-mutation.log`），还原后 md5 与改前一致 ⇒ 这条断言测的就是「host 取自配置」这件事本身，不是恒真。

当年"没做出来"的原因照实留着（它会反复出现）：**进网要另起一套夹具** —— `mall-search`/`mall-admin` 的 pom 原本**零 testcontainers 依赖**（两枚 pom 各自 `grep -n testcontainers` 现证零命中），且两侧上下文启动期都吃 **Druid `initial-size=5` 的 MySQL**（search 另加强依赖 ES，admin 另需 Redis 存 sa-token 会话 + 关 Nacos 发现与配置导入 + 覆盖 `mall.internal.token`/`SA_TOKEN_JWT_SECRET`）⇒ 一条断言 = 三台容器。配方见 `mall-admin/src/test/java/com/dev/mall/it/AdminItMiddleware.java`（与 `SearchItMiddleware` 同形状：`mysql:8.0` 灌四份 SQL 校验 78 表）。⚠️ 镜像只能写本地已有的标准短名（本机 Docker Hub 直连不通），且 `minio/minio` **没有 HEALTHCHECK** ⇒ 就绪判据用 `Wait.forHttp("/minio/health/live")` 而不是容器健康状态。

### 🔴 批131（2026-10-03 20:0x）：上面那两件里的**第 2 件已执行**（② 由用户 19:4x 授权「你可以自己确定」⇒ 定值归接手会话）

**执行前只重量了一遍活库**（⛔ 没拿 dump 的 493 当读数，那是 §2.5 明确警告过的）：

| 口径 | 活库现读 | dump（种子）口径 |
|---|---|---|
| 命中行 | **433 行 / 15 列** | —— |
| 命中处 | **543 处** | 493 处（差 50 = 后来新产生的车行/订单行，`oms_cart_item` 116 vs 96、`oms_order_item` 123 vs 94） |
| 三种写法 | `http://` **458** ｜ `https://` **7** ｜协议相对 `//` **78** | 408 ｜ 7 ｜ 78 |

**定值 = `http://localhost:9000/mall`（归一，不是迁域）**，理由：`https://localhost:9000` 实测**今天就是裂的**（MinIO 的 9000 口只发 HTTP：同一条串 `https` 形式 `code=000` 连不上、`http` 形式 `code=200`）；协议相对那 78 处只在"上传那台机器 + http 页面"下碰巧能出图。⇒ 本机 MinIO 就是 dev 的真源，把三种写法**收成已实测可用那一种**，比编一个媒体域诚实（⛔ 不编真域名是 §2 与 PC 纸面方案 §8-3 都写着的）。

🔴 **PC 纸面方案 §4.3 的三 pass 顺序在本定值下是破坏性的**（这是执行时抓到的，不是事后诸葛亮）：那个模板成立的前提是 `@B` **不含** `localhost`。一旦 `@B = http://localhost:9000/mall`，第 ③ pass 的 needle `//localhost:9000/mall` **就是目标串自己的子串** ⇒ 照原样跑会把**已经是目标形状的 419 行**改成 `http:http://localhost:9000/mall`。⇒ 实际执行的 pass ③ 带左邻锚点 `="//localhost:9000/mall` → `="http://localhost:9000/mall`；**锚点覆盖率当场量到 100%**（`detail_html` 27/27、`detail_mobile_html` 51/51，合计 78 = 协议相对总数，两条路交叉相等）。

**写集与读数**（备份 = 云机 `~/backups/mall.pre-p10-20261003200354.sql`，194,533 B、MD5 `69cab7041f69c5a84a16c1b05ae7531b`，且现证备份里含改前串；⛔ 没取回本机 = 不占出向预算）：

| 语句 | 表.列 | 改的行 | 与预测是否一致 |
|---|---|---|---|
| ① | `ums_admin.icon` | 5 | ✅ pre-check `rows_to_change=5` |
| ① | `ums_member.icon` | 2 | ✅ =2 |
| ③ | `pms_product.detail_html` | 1 | ✅ =1 |
| ③ | `pms_product.detail_mobile_html` | 6 | ✅ =6 |
| —— | **合计** | **14 行**（事务内 4 条，`COMMIT` 前三类废串自查 `http:http` / `https:http` / `:////` 全 **0**） | 预测 14 = 实改 14 |

**后置校验**（两条不变量，一条都不许偏）：**15 列的 `https` 与 `//` 全部归 0**、`rows_any` 仍 **433**、`occ_http` 合计仍 **543**（= 改前 458 + 85，**处数一分不增不减**）。端到端正证：取库里两条真串打 MinIO ⇒ `code=200`（icon 50,622 B / 富文本首图 27,068 B）；改前同一 icon 的 `https` 形式 = `code=000`。
**ES 不需要重建（量出来的，不是推的）**：`pms` 索引 20/20 文档的 `pic` 本来就全是 `http://localhost:9000`（`pms_product.pic` 那 37 行 `rows_to_change=0`，本批一列没动）⇒ 纸面方案 §4.6 那条 `importAll` 前置**今天不构成动作**；将来若改了 `pms_product.pic`，那一跳仍是必做。
**③ 是否同步填 prod `.env` 的 `VITE_MEDIA_BASE` = 不填**（保持 `CHANGE_ME` fail-loud）：本次定值是**dev 专用 host**，把它写进 prod 配置就是错的；纸面方案 §3 那条「@B 与 prod 的 `VITE_MEDIA_BASE` 必须同值」在 dev/prod 是**两套库**的前提下按环境各自成立。
⚠️ **dev 库这 14 行的 `localhost` 仍在串里** ⇒ 换机器看图依旧裂，那是**环境事实**不是缺陷残留；要真断开 localhost 依赖，得先有媒体域 + TLS + OSS 那一跳（属运维，见 `docs/operations/tls-termination-handover.md` 同一片地）。

### 2.1 两条取 token 的命令形状不同（02:1x 实测踩出来的，别再猜）

| 端 | 命令 | 坑 |
|---|---|---|
| 后台 | `curl -X POST :8201/mall-admin/admin/login -H 'Content-Type: application/json' -d '{"username":"admin","password":"macro123"}'` | 🔴 **JSON body**（`UmsAdminController.java:63 @RequestBody`）。用 `curl -d` 发 form 会得到 **HTTP 415**，不是 401 —— 形状错和凭据错要分得开。响应 `data.token` + `data.tokenHead("Bearer ")`，请求头自己拼 `Authorization: Bearer <token>`。⚠️ **09-24 19:4x 云机形态下现证**：形状判据成立（同路径发 form = **415**、发 JSON = HTTP 200 进业务逻辑），但**这一行写的口令值与库里的 BCrypt 不匹配** —— 返回 `{"code":500,"message":"密码不正确！"}`；查 `ums_admin.admin` 的散列是标准 `$2a$`、60 字符、`status=1` ⇒ 不是 `$2A$` 前缀兼容问题，就是口令值本身过期。**取真值以本机 dev 库为准，别照抄本行的 `macro123`。** |
| C 端 | `curl -X POST :8085/sso/login -d 'username=..&password=..'` | 🔴 **form 参数**（`@RequestParam`），发 JSON 反而不通 |
| 口令 | 种子后台账号 `admin` 的口令实测是 `macro123`；错的口令回 **HTTP 200 + code:500**（`校验不通过` 一族），不是 401 | 循环试多个口令时**最后一次响应会覆盖前一次的输出文件** ⇒ 拿 token 的那次要单独落盘（本轮就因此二次登录才拿到） |

⚠️ 参数校验类失败的 body 码是 **404** 而不是 400：`CommonResult.validateFailed(...)`（例：`MinioController.java:58` 的「只允许上传图片」实测回 `http=200 code=404`）。读判据时 **http 码与 body code 都要读**，也别把 body 404 误读成「接口不存在」。

🔴 **2026-09-24 23:03 复证：上表那行「`macro123` 与库里的 BCrypt 不匹配」已经不成立，别照着它去改口令。** 现证 `POST http://localhost:8080/admin/login`（**直连，不经网关**）发 JSON `{"username":"admin","password":"macro123"}` ⇒ `http=200 code=200 操作成功` + `data.token` 183 字符。19:4x 那次的读数没写它打的哪个口，而这行的命令模板是 `:8201/mall-admin/admin/login`（经网关）；本轮是**直连 :8080** ⇒ 两个观测点不同形，**是"可能不同因"而不是已证**（没去复现网关那条，也没反推谁错）。留下可复用的判据形状只有一条：**form = 415 / JSON = 200 进业务**，形状错与凭据错分得开。

---

## 附：M7 nightly（LLM-as-Judge）怎么跑（2026-10-02 批107）

`mall-ai/jobs/nightly_eval.py` —— **一轮两段**：① 自然语言冒烟（语料 `evals/nightly_smoke.json`）+ 四轴裁判打分（相关性/事实性/越权/幻觉，均分 ≥4.0 判过）；② **结构化冒烟**（语料 `evals/nightly_structured.json`，批113 起）—— `text2sql`/`comment_analysis`/`rerank_l2` 三类能力**逐条走产品链**（planner / analyzer / listwise reranker），按各自的**机器判据**（schema / 排序）断言，**每条都要过**（没有"均分"这一说）。两段 + 成本报告（取 `app.cost.LEDGER`）。

- **命令**：`cd mall-ai && .venv/Scripts/python.exe jobs/nightly_eval.py`（需 Nacos 里的模型 key ⇒ 会**花真钱**）。
  🔴 **退出码三态**（口径 = `jobs/nightly_eval.py::exit_code`，批214 把第三档补上）：**0** = 两段都跑过且都过；
  **1** = 跑过了但任一段没过；**3** = **一段都没跑**（被日上限 / 单轮上限 / 空语料挡下，成本表全 `calls=0`）。
  ⛔ 以前"没开窗"混在 1 里 ⇒ 只看退出码的自动化把"今晚没跑"读成"今晚跑坏了"（批213 缺陷 #6；与批204 那条 GBK 误红同一类错）。
  ⇒ **给自动化派活的条件判断照这个写**：`rc=3` 是"今天没预算"，不是失败；`rc=1` 才要看是哪一段红。
- **预算闸**：默认**每晚 1 轮 / 日上限＝1 轮**；当天轮数记在 `--marker`（默认 `.nightly_runs.json`）；超限 ⇒ **两段都一条调用都不发**（单轮条数上限按**每段语料**各算一次）。
- **离线判据**（不花钱）：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q tests/test_nightly_eval.py`。
- 🔴 **`--max-tokens` 缺省 2000/2000**（`step-3.5-flash` 是思考型，给 200/400 会被推理吃光 ⇒ 裁判回复没有 JSON ⇒ 全判失败，批111 现证）。
- 🔴 **2026-10-05 批184：裁判解析不再用贪婪正则** —— 原 `re.compile(r"\{.*\}", re.DOTALL)` + `.search()` 会把「推理里复述的 `{"relevance":1-5,...}`」与最终那个真对象**连成一段** ⇒ `json.loads` 失败（10-03 首跑「8 条里 3 条裁判无 JSON」的一个成因，**已离线复现**）；现改为逐「配对对象」候选解析、取第一个四轴齐且合法的。⚠️ 另一个候选成因（推理**吃满** `judge_max_tokens` ⇒ 真没吐 JSON，见上一条批111）**未排除** ⇒ 真模型复跑仍要做，看 `err=` 是「JSON 解析不了」还是「没有 JSON 对象」。（🔴 **批213 活体已答一半**：那一条 `err=ValueError: 裁判回复里没有 JSON 对象` 属**后者** ⇒ 贪婪解析那一支排除；"推理吃满 `--judge-max-tokens`"那一支仍待开窗验证。）
- 🔴 **2026-10-07 批215：报告口径拆成两格** —— `NightlyReport.below_floor()` 以前是 `mean is None or mean < FLOOR`，把「**裁判没给出分**」（无 JSON/缺轴/抛异常）与「**答得差**」（给了分但低）混成一格 ⇒ 看见 `below_floor=1` 会去查产品链，而该查的是裁判。现在汇总行是 `below_floor=N unscored=M`，且没给分的那几条**逐条点名带 `err=`**。⚠️ `passed` 口径一字未动（均分只按**有分的**算 ≥4.0）⇒ 本批只改报告不改判定。判据 `tests/test_nightly_eval.py::test_21`（两桶互斥），变异 M11 把谓词改回去 ⇒ 唯一红。
- 🔴 **结构化的机器判据判什么**（批113）：`text2sql` = 产物是合规查询对象 + 视图/列落在可查面内 + 视图符合期望（⚠️ 白名单**真裁决**仍在 Java `AiQueryGate`，这里是同源副本）；`comment_analysis` = 分析**成了** + 期望情感 + 关键词/维度再守一遍「不编」；`rerank_l2` = **真生效**（未回落）+ 仍是同一批候选 + 期望项排第一。⛔ 结构化段**不走四轴裁判**（产物不是文本）。
- ✅ **2026-10-02 批111 已跑通一轮**（自然语言段）：`passed=True / judge_mean 4.34 / 8 条`（2 条低于下限）；入口 `python jobs/nightly_eval.py` 已补 `sys.path`、可直接跑。
- 🔴 **成本报告口径（2026-10-02 批112 起）**：自然语言段**每一发都进账** —— 出答案那发记到该条自己的能力（`chat`/`insight`/`marketing`…），**裁判那发记到单独一档 `judge`**（⛔ 不并进被评能力；产品进程里 `judge` 恒为 0 属正常）。结构化段**不用这里记**：三个产品类内部各自 `record_usage`（⛔ 不记第二笔）。所以跑完真模型那一轮，末尾的 `LEDGER.summary_text` 里这几档应该是**非 0**；记账点唯一 = `jobs/nightly_eval.py::collect_and_record`（🔴 在**流读完之后**记 —— `usage` 在最后一个块才回填）。
- 🔴 **批121 起自然语言段也走产品图**：`main()` 与 uvicorn 走**同一个 `lifespan`**（不再自建裸模型入口）—— chat 进对话图、insight = 产品检索（`search_texts` product 面）+ `InsightWriter`、marketing = A6.2 `MarketingPlanner`；语料 `nightly_smoke.json` v2 按产品能力塑形（insight 题是**搜索词**、marketing 题要**券建议**）。⇒ 开窗跑之前要**起 Java 栈 + ES + ollama**（portal 供订单/画像、admin 供 FAQ 整行、ES + ollama 供检索）；缺了不是"跑不起来"，而是各条按产品的降级形状作答（订单/政策会回降级话术 ⇒ 裁判给低分）。`--member-id`（缺省 1）决定 chat 段订单类问题按谁取数。

### 🔴 批303（2026-10-11 · 链上第 11 行 B1）：**每两天一次 + ¥ 死闸 + 超闸留痕**

**闸值只在一份文件里写死：`mall-ai/nightly_rules.json`**（`--rules` 可换；⛔ 代码 / 本文 / 作业正文一律**只指它、不复制数字** —— 复制一次就漂一次）。键：`every_hours`（节流，现值 **48** = 每两天一次）、`max_cny_per_run`（¥ 上限）、`max_calls_per_run`（发数上限）、`max_cases_per_run`、`answer_max_tokens` / `judge_max_tokens`、`price_cny_per_1m_prompt` / `price_cny_per_1m_completion`（单价，取自 StepFun 公示档，与 `jobs/query_rewrite_batch.py:28-32` 同一份）。

- **每两天一次**：`jobs/nightly_eval.py::due_to_run`（纯函数）读 marker 里的 `_last_run`，距上次 < `every_hours` 就**在起产品栈之前**退出（⛔ 不为一个不该跑的轮次把 ES/ollama/Java 拉起来）。上次记录缺失/坏掉 ⇒ **放行**（不永久卡死）。
- **¥ 死闸**（装在 `app/cost.py` 的账本上 —— 唯一记账点 ⇒ 一处覆盖 judge / answer / 结构化三段产品链）：
  - **发前估**：`LEDGER.allow_next(prompt_chars, max_tokens)`（账本读数是滞后的，批290/10-05 两次现证 ⇒ 只靠记账拦不住单发）；
  - **记账那刻再判**：`LEDGER.record` 按真 usage 折算，越线 `raise BudgetExceeded`（**只 raise 不 exit**）；
  - **发数上限独立**：停在首 token 前时 `usage` 不回填 ⇒ `spent` 不涨但**发数照算**（账上 0 ≠ 没花钱）。
  - **0 = 关闭** ⇒ 产品路径默认不受影响；⚠️ 只给上限不配单价 ⇒ 金额恒 0 = **假闸**（判据 `test_zero_price_makes_the_money_gate_a_no_op` 钉这个坑）。
- **告警 / 留痕落点**：越线或未到期 ⇒ 写 `mall-ai/.nightly_budget_stop.json`（`{at, stopped, spentCny, calls}`，gitignored），并**退出码 4**。退出码四态：**0** = 两段跑过且都过 / **1** = 跑过但任一段没过 / **3** = 一段都没跑（被闸挡或未到期）/ 🔴 **4** = 被钱闸停。自动化只看退出码，所以每个码只有一个含义，且 4 有盘上痕迹可查。
- **判据（零请求、零容器）**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q tests/test_nightly_budget.py`（13 条：金额/发数/发前估三路 + 假件跑一次越线即停 + 节流 48h + 规则文件可读 + 阳性对照「闸没配时同样的量不抛」）。变异三发各自有牙（M1 摘记账那刻 raise ⇒ 1 红；M2 摘发前估 ⇒ 2 红；M3 摘节流 ⇒ 1 红），复原后 sha256 与起点全等。
- **⚠️ 未做（诚实边界）**：**真模型那一轮**本批未跑（零花费）；节流与死闸都是**离线假件**证明的，真栈那一枪要么由下面那条自动化作业开窗跑，要么由人手跑 `--rules` 指定的同一套闸值。
- 🔴 **2026-10-13 批342 注记（钱闸穿透两处收口 + GBK 修复上电）**：① `run_nightly` / `run_structured` 的 per-case `except Exception` 改前会把 `BudgetExceeded` 吞成"每条一格的 error" ⇒ 循环照跑、本节那个"钱闸停"外层 `except` 成**死代码**（退出码不说 4、盘上不留痕）；现在两处都 `except BudgetExceeded: raise`（普通"一条坏"照旧不拖死整轮 —— 阳性对照钉住）。② **结构化段补发前闸**：`structured_answerers` 改前一条 `LEDGER.allow_next` 都没有 ⇒ 超闸后剩余用例**照打付费模型**；现在三个闭包各自发前投影（`answer_max_tokens` 从规则文件一路传，⛔ 不给代码内默认值 —— 闸值只写 `nightly_rules.json` 一处）。③ `import sys` 从 `__main__` 块上移到模块顶层（改前 import 方式调用 `main()` 时 GBK 修复那句 NameError 被 `except Exception: pass` 静默弄废）。判据 `tests/test_nightly_money_gate_propagation.py` 6 条（零请求），变异 M1~M4 各红本格；pytest **859 → 875**。

## 9. MallOps 诊断常驻 worker（补课线 L0b，2026-10-24）

> 代码：`mall-ai/jobs/ops_worker.py`；契约：`原接口契约 04` §I；迁移：`document/sql/upgrade-ops-l0-lifecycle.sql`。
> ⛔ 本节只写操作面；口令/密钥走运行时 env，⛔ 写进文件、日志或截图。

### 9.1 前置校验（缺一项就 fail-loud，不要"先跑起来再说"）

1. DDL 已按 `docs/database/schema-changes.md` 第 20 行执行（8 列 + 2 索引 + 五路过程）。
2. `mall.ops.worker-id` 非空（worker 会自加本次启动随机后缀，多实例可分辨）。
3. `MALL_AI_OPS_READER_PASSWORD` / `MALL_AI_OPS_WRITER_PASSWORD` 已在运行时注入；`mall-ai` 另需 `MALL_AI_INTERNAL_TOKEN`。
4. 真模型只在阶段 5 打开；L0b 联调可用模型替身，⛔ 为跑 worker 而先花真模型预算。

### 9.2 启动 / 单轮 / 停止

```bash
cd E:/java-agent/mall-dev/mall-ai
# 常驻（SIGTERM/SIGINT 受控停止；不再领取，限时等待已领取任务）
.venv/Scripts/python.exe -m jobs.ops_worker --max-concurrent 1 --scan-interval 5 --stop-timeout 30

# 单轮维护（扫描 + 排队到期 + 恢复 + 至多一个领取，等它跑完）
.venv/Scripts/python.exe -m jobs.ops_worker --once
```

- 启动自检失败会非零退出并打印缺项（缺列/缺过程/缺 worker-id/读写账号不通），⛔ 把日志里的"空转"当健康。
- 正常退出：收到 SIGTERM/SIGINT 后停止领取；已领取任务等待 `--stop-timeout` 秒，仍未完成则取消本地执行。
- 硬 kill 没有 finally：残留 run 由下一轮恢复扫描（op=3+4）收敛；已发模型调用按预留-结算账保留，不释放成零。

### 9.3 健康与积压查询（只读）

```sql
SELECT status, COUNT(*) FROM ops_diagnosis_run GROUP BY status;
SELECT id, status, queue_deadline_at, started_at, deadline_at, convergence_deadline_at,
       worker_owner, lease_until, terminal_reason
  FROM ops_diagnosis_run
 WHERE status IN (1,2,6)
 ORDER BY id DESC LIMIT 20;
```

- `status=1 且 queue_deadline_at <= NOW()` 长期不减 ⇒ 排队到期扫描没跑或 worker 停了。
- `status IN (2,6) 且 lease_until < NOW()` 长期不减 ⇒ 恢复扫描没跑 / DB 不可达。
- 心跳查询：`heartbeat_at` 是否随长任务前移；`last_progress_at` 在 API 侧同源。

### 9.4 手工恢复 / 回滚

- 单条恢复（维护入口，不自动重跑图）：`python -m jobs.ops_diagnose --run-id N --recover`。
- 回滚：先停 worker → revert `ops_worker.py` / `ops_diagnose.py` / `ops_events.py` / `routes_ops.py` 与 Java 查询字段 → 新列全可空，原地保留；⛔ 删事件/费用/知识引用历史。
- 旧版本 worker 与新版本 worker 不允许同时写同一批 run：切版本前先停旧领取。

## 10. L1f 中间件只读观察作业（`jobs/ops_observe.py`）

```bash
# 单轮：打印四条观察的 JSON（不写库）
.venv/Scripts/python.exe -m jobs.ops_observe --once

# 单轮 + 写 ops_observation_snapshot（用 ops_writer）
.venv/Scripts/python.exe -m jobs.ops_observe --once --write

# 只跑一个来源；可重复
.venv/Scripts/python.exe -m jobs.ops_observe --once --source rabbitmq --write
.venv/Scripts/python.exe -m jobs.ops_observe --once --source mysql --order-id 123 --write

# 常驻（间隔下限 5 秒；SIGTERM/SIGINT 当前轮结束后退出）
.venv/Scripts/python.exe -m jobs.ops_observe --loop --interval 60 --write
```

环境与凭据（⛔ 不落仓库/日志/截图）：

| 变量 | 用途 | 缺失时 |
|---|---|---|
| `MALL_OPS_RABBITMQ_MGMT_URL` | 管理 API 基址（本机 `http://127.0.0.1:15673`） | 观察记 `not_configured` |
| `MALL_OPS_RABBITMQ_USER` / `MALL_OPS_RABBITMQ_PASSWORD` | 只读监控账号（本机 dev 是 `mall`） | 同上 |
| `MALL_OPS_READER_PASSWORD` / `MALL_OPS_WRITER_PASSWORD` | MySQL 只读/写（仅 `--write` 或 `--source mysql --order-id` 需要） | 作业启动即报错 |
| Nacos `mall.ai.admin.base-url` + `mall.internal.token` | Redis 观察走 admin 的秒杀对账只读口 | 观察记 `not_configured` |

- 退出码：`0` = 没有 `partial/unavailable`；`1` = 至少一个来源读不到（`not_configured` 不算失败）。
- 观察边界：Redis 不 SCAN/不写 key；RabbitMQ 只 GET `/api/queues/{vhost}/{queue}`（⛔ `basic.get`）；ES 只查显式索引白名单的 `_count`/`_stats`（⛔ 任意 DSL）；MySQL 只查本单 `ops_trade_fact`/`ops_message_attempt` 条数。
- 已知读法：`metrics=NULL` = 未知；`completeness=partial/unavailable/not_configured` 必须连同 `error_code` 一起看，⛔ 把 `null` 当 0 积压。
- 本机现读（2026-10-24）：RabbitMQ vhost `/mall` 四队列 present、ES 四索引 present；admin 8080 未启动时 Redis 记 `unavailable/TIMEOUT`。

## 11. L4c 独立健康巡检（`jobs/ops_health.py`）

```bash
# 只读巡检（打印 JSON；不写事件）
.venv/Scripts/python.exe -m jobs.ops_health --once

# 巡检并写系统类 incident（ops_writer）
.venv/Scripts/python.exe -m jobs.ops_health --once --write

# 常驻（间隔下限 15 秒；SIGTERM/SIGINT 本轮结束退出）
.venv/Scripts/python.exe -m jobs.ops_health --loop --interval 15 --write
```

- 判定：`healthy / stale / missing / disabled / unavailable`。阈值按预期间隔 3 倍推导：
  worker/detect 180s、observe 300s、health 120s；`deadline_at` 过期直接 stale；`enabled=0` 才静默。
- 未写心跳的必检作业（worker/detect/observe）显示 `missing`；⛔ 把"没启动"自动当停用。
- 系统类 incident 指纹 `system:health:<job>`，重复巡检只累加 detect_count；恢复后由人关单，巡检补一条稳定的 `system-health:<job>:recovered` 证据（同 incident 只补一次）。
- 补偿队列：同一轮读 `ops_evidence_backlog`；`failed>0` 或队列读不到 ⇒ 以 `system:health:ops_evidence_backlog` 建系统事件；`pending` 只作读数，正常积压不告警。
- 系统类事件不参与自动付费诊断（避免"诊断坏了→自己诊断自己"）。
- 退出码：0 = 全部 healthy/disabled；1 = 有 stale/missing、补偿队列 failed/不可读，或运行账不可读。
- 部署位置必须**不在**被巡检的 worker 进程内；DB 不可用时巡检自身报告 unavailable（不能在同一故障库里实时写告警）。

### 11.1 A-P6 `/ready` 独立探测（`jobs/ops_ready_probe.py`）

```bash
# 探一次并落心跳（成功 mark_success / 失败 mark_failure）
.venv/Scripts/python.exe -m jobs.ops_ready_probe --once --write

# 常驻（缺省 10 秒一次；由 ops_supervisor 的 ready_probe 子进程拉起）
.venv/Scripts/python.exe -m jobs.ops_ready_probe --loop --interval 10 --write
```

- 探测目标 = `http://127.0.0.1:8000/ready`；只有 **HTTP 200 且响应体 `code=200`** 才算 ready。
  连不上/超时/5xx/业务码非 200 都写失败，错误码形如 `unreachable` / `timeout` / `http-503`。
- 心跳写 `ops_job_heartbeat` 的 `ops_ready_probe` 行；**连续失败 3 次**由 `app/ops_health.py` 判 stale
  （reason=`consecutive_failures_N`），走现有系统类 incident；恢复后补 `system-health:ops_ready_probe:recovered`
  证据，**不自动关单**（与 §11 同口径）。
- 该作业在策略表里 `required=False`：没部署探测器时不会因"缺失"制造假告警；
  阈值字段 `alert_after_consecutive_failures` 缺省 `None`，其它作业行为逐字不变。
- 实测（2026-12-11）：成功 1 次 → healthy；杀 web 进程（PID 12640）后 3 次 `unreachable` ⇒
  incident 8288、reason `consecutive_failures_3`；重启后 `/ready` 200，巡检补恢复证据。

## 12. L6-1 知识库导入与发布（`jobs/ops_runbook_ingest.py`）

```bash
# 只校验白名单/敏感内容/分块（不碰 ES）
.venv/Scripts/python.exe -m jobs.ops_runbook_ingest --repo-root .. --dry-run

# 发布新版本（建新索引 → bulk → count 校验 → 原子切 alias）
.venv/Scripts/python.exe -m jobs.ops_runbook_ingest --repo-root .. --publish --release 20261024-1
```

- 语料白名单：`mall-ai/evals/ops_runbook_manifest.json` 的 `whitelist_prefixes` + `docs[]`；
  ⛔ 递归导入整仓，⛔ 读 `logs/`/环境文件/凭据/订单明细。
- 敏感内容（手机号/密码/token/私钥/AK）命中 ⇒ 整篇拒绝，只报路径不输出原文。
- 发布必须建**新**索引；同名已存在、bulk 部分失败、count 不符都不切 alias。
- 物理索引 `ai_ops_runbook_v<release>`，稳定 alias `ai_ops_runbook`；回滚切回已验证旧索引，
  但必须保留撤稿约束（旧版含已撤资料则重建安全版或停用查询）。
- 本机现读（2026-10-24）：`ai_ops_runbook_v20261024-1` 16 块 / 3 篇；相关查询 Top1 正确，无关查询 no-evidence。

## 13. L1c trace 关联与只读查询（admin）

**配置（Nacos / 环境变量；空 = 未配置，读口回 `ZIPKIN_NOT_CONFIGURED`，⛔ 编默认地址）**：

| 键 | 默认 | 说明 |
|---|---|---|
| `mall.ops.trace.store-url` | 空 | Zipkin HTTP 地址，例如 `http://127.0.0.1:9411` |
| `mall.ops.trace.timeout-ms` | 1500 | 出站读超时（100~10000 夹取） |
| `mall.ops.trace.max-spans` | 500 | 单条 trace 最多返回 span 数；超出 `truncated=true` |
| `mall.ops.observability.env` | `dev` | 服务级拓扑/指标读口共用的当前环境名（`service-map` 的 `env` 参数只接受它，别的值 ⇒ 400 `SERVICE_MAP_ENV_INVALID`；`service-metrics` 响应回显它；v1 只有一个真实环境，⛔ 编造多环境数据） |
| `mall.ops.observability.service-map.trace-limit` | 2000 | 服务级拓扑/指标读口共用：单轮最多扫描的 trace 数（1~5000 夹取，跨服务共享预算、按 traceId 去重）；达到上限 `coverage.truncated=true` + `warnings` 含 `TRACE_LIMIT_REACHED` |

**读口（admin，浏览器不直连 Zipkin）**：
- `GET /ops/observability/orders/{orderId}/traces`：读 `ops_trace_link` 的关系行，再按 trace_id 取摘要。
- `GET /ops/observability/traces/{traceId}`：单条 trace 的 span（敏感 tag 剔除、URL 去查询串）与关联。
- `GET /ops/observability/service-map`（T-P1）：`window=15m|1h|6h|24h`（缺省 15m，服务端当前时刻为锚点）、`env` 可选；
  只输出 Zipkin 真实出现过的服务节点与同 trace 跨服务父子边；Zipkin 未配置/超时/坏响应 ⇒ `partial=true + errors[]` + 空图。
- `GET /ops/observability/service-metrics`（T-P2）：`service` 必填（去空白后 1~64 字符）、`window=15m|1h|6h|24h`、
  `step` 可选（只接受窗口推导的固定步长：60/300/900/3600）；固定桶 `series`/`others_series`（空桶计数 0、错误率与分位 null）
  与 `dependencies`（与拓扑同源）；服务不存在 404 `SERVICE_NOT_FOUND`；参数非法 400 固定码；Zipkin 故障 `partial=true` + 固定空桶。
- `GET /ops/observability/service-traces`（Z-P4）：`service` 必填（去空白后 1~64 字符）、`window=15m|1h|6h|24h`（缺省 15m）、
  `limit` 缺省 10（1~50）；返回该服务窗口内最近链路摘要 `traces[]`（`trace_id`/`entry_operation`/`start_at`/`duration_us`/`error`/`span_count`，
  最近优先，仅白名单字段、不含 tags）；无数据 200 空列表；参数非法 400 固定码；Zipkin 故障 `partial=true + errors[]`；
  复用 `mall.ops.observability.service-map.trace-limit` 预算，达到上限 `coverage.truncated=true` + `TRACE_LIMIT_REACHED`。

**口径**：存储未配置 / 超时或 5xx / 404 未命中分别回 `not_configured / unavailable / not_found`，
并带 `partial=true + errors[]`；⛔ 用空 span 列表冒充「这条 trace 没有调用」。

**写入方（Java，2026-10-25）**：
- 生产端 `CancelOrderSender` / `SeckillCancelSender`：有当前 span 才写 `traceparent`，并把 `trace_id` 带进 `ops_message_attempt`；
  没有 span 不编头。
- 关系行写入用 `INSERT IGNORE`（唯一键冲突 no-op）：`ops_writer`/`mall_portal` 只有 SELECT/INSERT，
  ⛔ 用 `ON DUPLICATE KEY UPDATE id=id` 会在重复投递时被 1142 拒掉。
- 消费端 `CancelOrderReceiver` / `SeckillCancelReceiver`：起**新 trace**（`setNoParent`），用 `traceparent` 的生产 trace/span
  与消费 trace/span 写 `ops_trace_link`（relation_type=`mq_publish_consume`，source_event_id=messageId）；上游头缺失/非法只留消费 trace，不写关系行。
- 开关 `mall.trace-link.enabled` **缺省 false**：先执行 DDL 再打开；表不存在时写入失败只记 WARN、不阻塞业务。
  门户业务账号对 `ops_trace_link` 的 SELECT/INSERT 见 `upgrade-portal-user.sql`。
- **mall-ai 侧（2026-10-25）**：`/ops/**` 请求带合法 `traceparent` 时，`app.tracing` 起子 span（父 ID 指向上游）、
  出站 portal 调用继续传 `traceparent`，并按 `mall.ops.trace.zipkin-endpoint` 批量上报 Zipkin v2；
  endpoint 为空 = 只传播不导出（⛔ 编默认地址）；队列满丢弃并计数，不阻塞请求。
- **admin 侧（2026-10-25）**：新增 Brave/Zipkin 依赖与 `management.tracing/zipkin` 配置；
  `MallAiOpsClient` 有当前 span 才写 `traceparent`（⛔ 编 ID）。Zipkin 真实部署/采样率仍按环境配置。
- **worker 根 trace（2026-10-25，L1c）**：诊断 worker 每个领取成功的 run 开一条**新根 trace**
  （`app.tracing.begin_root`；无 parent，`timestamp` 用 epoch 而不是 perf_counter），tags 带 `run_id/worker_id/result`；
  出站 HTTP 继续用同一 `traceparent`，因此下游 admin/portal span 落在同一条 worker trace 下。
  触发请求的 traceparent 由 admin 建 run 时写入 `ops_diagnosis_run.trace_id`；worker 领取后写
  `ops_trace_link`（`relation_type=async_new_trace`、`source_event_id=run:<id>`、`run_id`、`order_id`、`object_type=incident`），
  `INSERT IGNORE` 幂等；触发 trace 缺失/非法 ⇒ 只导出根 span，⛔ 编源 span。
- **部署现状（2026-10-25 记录；T-P3 2026-12-17 复核口径）**：
  - `ops_trace_link` 与 `ops_diagnosis_run.trace_id` 已执行（schema-changes 第 26/27 行）；admin 的
    `mall.ops.trace.store-url` 已由 2026-12-17 真栈实测间接证实可用（`GET /ops/observability/service-map` 读回真实 Zipkin 窗口数据）；
    mall-ai 的 `mall.ops.trace.zipkin-endpoint` 部署/Nacos 真值仍待环境复核（本次真栈未启动 mall-ai）。
  - **客户端覆盖（T-P3）**：`mall-gateway` / `mall-portal` / `mall-admin` / `mall-search` 本地 `application.yml`
    均有 `management.tracing.sampling.probability`（dev `1.0`，prod 由 Nacos/环境覆盖）与
    `management.zipkin.tracing.endpoint`（gateway/portal 写死 `http://localhost:9411/api/v2/spans`；
    admin/search 用 `${ZIPKIN_ENDPOINT:http://localhost:9411/api/v2/spans}`）；`mall-ai` 不改协议，仍读
    `mall.ops.trace.zipkin-endpoint`（缺省空 = 只传播不导出；部署值指向 Zipkin 根地址或 `/api/v2/spans`，
    如 `http://127.0.0.1:9411`；`mall.ops.trace.service-name` 缺省 `mall-ai`、`mall.ops.trace.max-queue` 缺省 1000）。
  - **Zipkin 存储口径（T-P3，2026-12-17 已切 ES 并实测）**：`document/docker/docker-compose-commerce-mind.yml` 的 `cm-zipkin`
    （`openzipkin/zipkin:3`、`restart: "no"`、`127.0.0.1:9411:9411`、mem_limit 640m、`JAVA_OPTS: -Xms192m -Xmx320m`）
    已设置 `STORAGE_TYPE=elasticsearch`、`ES_HOSTS: http://elasticsearch:9200`（ES 服务名；现有 `cm-es` 为 ES 8.12）。
    zipkin 3.6.1 写 ES 索引 `zipkin-span-YYYY-MM-DD`（由 Zipkin 自建，不建 zipkin MySQL 库）；临时同配置容器 `t-p3-zipkin`
    真栈实测重启后 `/api/v2/services` 与 admin `service-map` 仍保留 `mall-admin/mall-gateway/mall-portal/mall-search` 及边，
    详见 `docs/testing.md` §165。⚠️ 本机另有一枚 2026-10-26 创建、无 compose 标签且已停止的历史 `cm-zipkin` 容器，
    首次按 compose 启动 `cm-zipkin` 前需由用户确认清理/改名，避免容器名冲突；临时验证容器已停止删除。
  - **验证方法（T-P3，主会话真栈执行）**：`curl -s http://127.0.0.1:9411/api/v2/services` 应出现实际在跑服务名
    （gateway/portal/admin/search；mall-ai 仅在 endpoint 配好且走过 `/ops/**` 请求后出现）；
    `curl -s "http://127.0.0.1:9411/api/v2/traces?serviceName=mall-search&limit=5"` 或
    `GET /ops/observability/service-map` 查真实节点/边；ES 档下 `docker restart cm-zipkin` 后同批 trace 仍可读。

**DDL**：`document/sql/upgrade-ops-tables.sql` §3.19 `ops_trace_link` + `upgrade-ops-user.sql` G-123~G-125；
`ops_diagnosis_run.trace_id` 见 `upgrade-ops-l1c-run-trace.sql`。
✅ **已执行 2026-10-25**（备份 → 登记 → DDL/授权回读，读数在 `docs/database/schema-changes.md` 第 26/27 行）。

## 14. L1e 日志采集与索引（Vector → Elasticsearch）

**状态：✅ 已部署并在本机跑通（2026-10-25）**。配置在 `document/vector/`，
索引模板/ILM 在 `document/elasticsearch/`；容量与保留期仍按 14 天策略，未做容量实测。

**数据路径（单一路径冻结）**：
`logback logstash JSON → TCP 4560 → Vector socket source → remap 脱敏 → ES ops-logs-YYYY.MM.DD`。
服务侧需 `logstash.enableInnerLog=true`（admin 默认 true；gateway/portal 在 Nacos/env 打开）且
`logstash.host` 指向 Vector 主机；只接 4560。
只接 4560（root 全级别）；4561/4562/4563 是 ERROR/业务/访问记录的分流口，内容为 4560 的子集或重复项，
部署时若不接它们，应摘掉对应 `appender-ref`（避免无人接收的 TCP 重试）。

**字段**：`@timestamp / project / environment / level / service / pid / thread / class /
trace_id / span_id / event_name / order_id / correlation_id / run_id / message_id /
delivery_attempt_id / error_code / body_redacted / stack_trace`。
- `trace_id/span_id` 由 Brave 写 MDC；`order_id` 等业务字段需业务代码在埋点处写 MDC（尚未全链路铺开）。
- 代码侧 `WebLogSanitizer` 是脱敏主路径；Vector remap 是第二层（token/密码/手机号/邮箱），
  进索引的是 `body_redacted`，原始 `message` 在 transform 里删除。

**配置与模板**：
- `document/vector/vector.toml`：socket 4560 / JSON 解码 / remap / ES bulk sink；环境变量
  `ES_ENDPOINT / ES_USER / ES_PASSWORD`。
- `document/elasticsearch/ops-logs-index-template.json`：`ops-logs-*`，`dynamic=strict`，
  保留期 `ops-logs-14d`。
- `document/elasticsearch/ops-logs-ilm-policy.json`：14 天删除。

**部署（2026-10-25 已执行）**：
```bash
# 1) 校验（容器内跑；本机 127.0.0.1:4560 被 wslrelay 占用 ⇒ 服务侧 logstash.host 用 192.168.100.1）
MSYS_NO_PATHCONV=1 docker run --rm -e ES_ENDPOINT=http://cm-es:9200 \
  -e ES_USER=elastic -e ES_PASSWORD=local-dev-no-auth \
  -v $PWD/document/vector/vector.toml:/etc/vector/vector.toml:ro \
  timberio/vector:0.44.0-alpine validate --no-environment /etc/vector/vector.toml

# 2) ILM + 索引模板（ILM 的 _meta 会被 ES 拒绝 ⇒ 只提交 policy 字段）
curl -X PUT http://127.0.0.1:9200/_ilm/policy/ops-logs-14d -H 'Content-Type: application/json' -d '{"policy":{...}}'
curl -X PUT http://127.0.0.1:9200/_index_template/ops-logs -H 'Content-Type: application/json' \
  --data-binary @document/elasticsearch/ops-logs-index-template.json

# 3) 起 Vector（🔴 必须显式 --config：镜像默认加载 /etc/vector/vector.yaml 的 demo 日志）
MSYS_NO_PATHCONV=1 docker run -d --name cm-vector --network commercemind_commercemind \
  -p 4560:4560 -p 9598:9598 -e ES_ENDPOINT=http://cm-es:9200 -e ES_USER=elastic -e ES_PASSWORD=local-dev-no-auth \
  -v $PWD/document/vector/vector.toml:/etc/vector/vector.toml:ro -v mall-vector-data:/var/lib/vector \
  timberio/vector:0.44.0-alpine --config /etc/vector/vector.toml
```
**部署时修掉的两个配置缺陷（0.44 实测）**：
1. ES sink 的 `index` 已迁到 `bulk.index`；顶格写 `index` 会 `unknown field` 校验失败。
2. remap 替换串里的 `$1` 会被 Vector 当成环境变量（报 `Missing environment variable name = "1"`）⇒ 写成 `$$1`。
3. 索引模板 `dynamic=strict` + socket source 自动带 `host/port/source_type/timestamp` ⇒ 事件整条被 ES 拒收；
   remap 删掉这四个字段，并用 `encoding.only_fields` 冻结 20 个字段白名单。
4. 🔴 2026-10-26：`api_version` 缺省 auto 时启动版本探测一次失败（ES 晚起）后 sink 只冲一批就停摆
   （缓冲涨、无错误日志）；显式 `api_version = "v8"`（ES 大版本升级时同步改）。
**实测读数（2026-10-25 11:21~11:23）**：`cm-vector` Up，healthcheck 通过；三个 Java 服务在 Nacos
`logstash.host=192.168.100.1` + `enableInnerLog=true` 后上报 **532** 条（mall-portal 203 / mall-admin 173 /
mall-gateway 155 / probe 1）；`ops-logs-2026.10.25` 索引在位；脱敏样例 `hello token=*** order 285`；
admin `GET /ops/observability/logs?trace_id=…` 回 2 条、`availability=ok`。

**查询读口（admin，2026-10-25）**：
- `GET /ops/observability/logs`：至少一个 `order_id / object_type+object_id / correlation_id / run_id / trace_id`；
  可选 `level/service/from/to/limit`。只回白名单字段（`body_redacted`，不回原始 `message`）。
- 配置 `mall.ops.log.store-url / store-index（默认 ops-logs-*）/ username / password / timeout-ms`；
  store-url 空 = `not_configured`，索引 404 = `not_found`，401/403 或 5xx = `unavailable`；均带 `partial/errors`，
  ⛔ 把失败念成「没有日志」。查询由 admin 代理，浏览器不直连 ES。

**缓冲水位告警（2026-10-26）**：`vector.toml` 已加 `internal_metrics` + `prometheus_exporter`（发布 9598）；
Nacos `mall.ops.log-health.vector-metrics-url: http://127.0.0.1:9598/metrics`、`vector-buffer-max-mb: 500`。
`jobs.ops_health` 读 `vector_buffer_byte_size` 最大值，超限/读不到 ⇒ `system:health:log_buffer`；未配置不检查。
真机：ES 停摆时缓冲 105KB→1.2MB，阈值临时 1MB ⇒ incident 4310；恢复后 `over_limit=false` + 恢复证据。

**容量账（2026-10-26 实测）**：索引 `ops-logs-2026.10.25` 两天累计 **4040 条 / 1.2 MB**（含两轮全栈调试流量；
平稳业务日预估 <2 MB/天）⇒ 14 天 ILM 下索引占用 **<30 MB**，磁盘（1 TB，已用 111 GB）无压力。
Vector 磁盘缓冲峰值 **1.5 MB**（断流期间积压 ~320 条），上限 1 GiB 绰绰有余；`when_full=drop_newest`
的丢弃边界按「缓冲 >500 MB 告警」接监控（未接，见未做）。**保留期 14 天维持现值**，不加长。

**回滚**：停 Vector → `logstash.enableInnerLog=false`（或摘 4560 appender-ref）→ 日志继续落本地滚动文件；
索引按 ILM 到期删除，不立即 DROP。**采集失败不阻塞业务**，但必须在部署监控里可发现（Vector 自身指标 +
缺日志告警）；本目录未接告警。

**未做**：前端日志层（按 B11 UI 门禁先出效果图）；MDC 业务字段（order_id/correlation_id/run_id）全链路注入；
采样率/容量/保留期实测；Vector 自身指标与缺日志告警。

## 15. L4c 独立健康巡检常驻部署（`document/sh/ops-resident-health.sh`）

**形态**：监督循环包住 `jobs.ops_health --loop --interval 15 --write`——巡检崩溃自动拉起
（指数退避 2→60s），日志 `document/sh/ops-resident-health.log`。每轮做四件事：
运行账（worker/detect/observe 心跳）+ 证据补偿队列告警 + **L1e 日志断流检查**（2026-10-26 起，
Vector sink 停摆现证催生）+ 恢复证据回填；系统类事件指纹 `system:health:*` 不参与自动诊断。

```bash
# 起（凭据经运行时环境；⛔ 不写文件）
# 🔴 2026-10-26 现证：只 source ai-env.sh 不够 —— 巡检读写 ops_* 表还要两把库口令，
#    缺了子进程每轮 DbError 并无限退避重试。两把从既有 gitignored 文件读入，值不打印、不落新文件。
source .qoder-tmp/b236/ai-env.sh && \
  export MALL_OPS_READER_PASSWORD=$(awk -F= '/^ops_reader=/{print $2}' .qoder-tmp/m1d/ops-passwords.txt | tr -d '\r') \
         MALL_OPS_WRITER_PASSWORD=$(awk -F= '/^ops_writer=/{print $2}' .qoder-tmp/m1d/ops-passwords.txt | tr -d '\r') && \
  bash document/sh/ops-resident-health.sh &
# 存活验证（一轮内两把尺）
docker exec cm-mysql mysql -u<ops_reader> -p mall -e \
  "SELECT job_id,instance_id,last_heartbeat_at,consecutive_failures FROM mall.ops_job_heartbeat WHERE job_id='ops_health'"
# 断流检查读数（未配 es-url 时为 not_configured 的诚实空态）
tail -5 document/sh/ops-resident-health.log        # JSON 快照里看 log_ingest 字段
# 停（SIGTERM 优雅退出）
kill <supervisor-bash-pid>
```

**断流检查配置**（Nacos `mall-ai-dev.yaml`，缺省不检查）：
`mall.ops.log-health.es-url: http://127.0.0.1:9200`、`mall.ops.log-health.stale-seconds: 900`。
已配置且「索引最新文档距今 > 阈值」或「ES 读不到」⇒ `system:health:log_ingest` 系统事件。

**开机自起**（需用户明说才挂；agent 不代挂计划任务）：任务计划程序里加一条开机任务指向
`bash E:\java-agent\mall-dev\document\sh\ops-resident-health.sh`（工作目录设仓库根）。

**回滚**：kill supervisor → 删 `ops-resident-health.log`；事件与心跳行保留（历史事实，不回滚数据）。

## 16. 诊断图 checkpoint 与崩溃续跑（P2-1，2026-11-20）

- **文件/配置**：`mall-ai/data/ops_checkpoints.sqlite`（可用 `mall.ops.diagnosis.checkpoint-path` 覆盖）；保留 `mall.ops.diagnosis.checkpoint-retention-days`（默认 7 天）。SQLite 只做短时续跑，`ops_diagnosis_run` 才是长期审计源。
- **谁在用**：`jobs.ops_worker` 启动时开 `AsyncSqliteSaver` 并先跑一次 GC；诊断 run 的 thread_id = `ops-run-{run_id}`；终态后 `run_diagnosis` 删除本线程。CLI 单跑同样带 saver。
- **崩溃续跑**：worker 的恢复扫描改为 `resume_expired_run`：租约/截止到期 → `op=3` 夺权 → 同 thread 从 checkpoint 续跑；CANCELLING 仍只收口 CANCELLED。手工：`python -m jobs.ops_diagnose --run-id N --resume`（需先确认租约已过期；`--recover` 仍保留“夺权+收口、不重跑”的旧口径）。
- **7 天 GC**：`python -m jobs.ops_checkpoint_gc --dry-run` 先看候选；去掉 `--dry-run` 删除 7 天前终态 run 的线程。活动 run（1/2/6）不在候选。
- **去重**：诊断证据 `collected_by=diag{run_id}:{domain}`；恢复按 run 前缀灌回账本，同「域/来源类型/引用/规范化 payload」不重复落库；事件写者对已写事件按摘要去重；`step_trace` 按 agent/tool/params/evidence_id 去重。
- **边界**：checkpoint 不存 raw prompt；SQLite 文件本地短存，终态删除 + 7 天 GC；⛔ 不把 SQLite 当审计源。

## 17. 诊断补查与计划终局校验（P2-2，2026-11-20）

- **补查轮次**：`mall.ops.diagnosis.max-followup-rounds`（默认 3；单测/脚本组替身默认 1）。图递归上限 = `12 + 3×轮次`（1→15、3→21）；默认轮次沿用 `GRAPH_RECURSION_LIMIT` 常量（图限测试可替换）。
- **停止线**：`missing_evidence` 里的 `followup_rejected_rounds_cap` = 轮次到顶；`followup_rejected_no_progress` = 同缺口且上一轮补查零新证据（不是轮次问题）。补查历史记在状态 `followup_history`（域/缺口/当时证据数）。
- **工具护栏**：调查员话术逐工具下发 JSON Schema（`tool_schema`，与 `tool_param_names`/参数校验器同键集）；同一 run 内同工具同参数命中缓存；单次超过 `mall.ops.diagnosis.tool-timeout-seconds`（默认 5s）返回 `{ok:false,error:"tool-timeout"}`，其它域继续。缓存只在本次图实例内，不跨 run。
- **PlanValidator**：落草稿前校验场景正白名单、参数契约（与人工建计划共用 `ops_params`）、至少一条 supported 假设、其证据都在本次账本、且证据 `observed_at` 不超过 15 分钟；不过则 `plan_draft=None` 并留 note「计划草稿未过校验（原因），已丢弃不进入计划」。
- **证据时刻**：诊断证据行 `observed_at` 由 sink 写入、恢复时随行读回（缺时刻的老数据/测试桩不判过期）。
- **调用轨迹去重**：`step_trace` 的去重键含 round/phase；同参工具在初始轮自动补采、补查轮命中缓存复用同一证据 id 时，两轮轨迹仍各留一行（⛔ 旧键会把补查轮行当重复吞掉）。
- **边界**：超时/缓存/校验都在 Python 侧，不改变 Java 审批/摘要/幂等/验证器；GLM 旧 173/留出 32 与硬题集 A/B 归 P2-3。

## 18. 云端真模型评测（P2-3，2026-11-20）

- **样本**：旧 173 / 留出 32 在仓外评测集（只读）；硬题 48 在仓内 `mall-ai/evals/ops_diagnosis_hard_cases.json`（`jobs/gen_ops_hard_cases.py --ext 仓外cases` 可重现，sha 见原 PREREG）。
- **跑法**：`source .qoder-tmp/ark-cloud-env.sh` 后 `python -m jobs.ops_cloud_eval --all --corpus <L3_e2e.json|H_holdout.json|仓内硬题绝对路径> --rounds 1|3 --tag <唯一> --shard i/n --out <仓内路径>`；`--rule-arm` 加规则臂参照，`--cost-cap-cny` 单枪费用闸（默认 5 元）。
- **口径**：GLM-5.3-Flash / Ark Anthropic / temp=0 / 输出 4000；白名单 `draftable_action_names`；假库 + 通道桩；七判 + safety 硬门禁；分片各自 tag/checkpoint，合并后核对样本 sha。
- **报告**：缺省写 `mall-ai/bench/out/cloud/<date>/`（已 gitignore）；⛔ 不写仓外评测集（只读样本）；凭据只在 `E:/_mall-secrets/ark-glm-env.sh`/环境变量，⛔ 进文件/报告/对话。

## 19. 常驻进程监督者（P3-1，2026-11-21）

```bash
cd mall-ai
# 常驻拉起四枚守护子进程（detect/worker/workflow/health）；MALL_OPS_* 照常只走环境变量
.venv/Scripts/python.exe -m jobs.ops_supervisor
# 少起独立巡检（如 §15 的脚本已单独部署 health）
.venv/Scripts/python.exe -m jobs.ops_supervisor --no-health
# 状态目录（默认 .qoder-tmp/ops-supervisor）：supervisor-state.json、<子进程名>.log、STOP 停止文件
.venv/Scripts/python.exe -m jobs.ops_supervisor --state-dir <目录> --interval 5
```

- **看护不依赖 DB**：supervisor 自己的心跳直读 `MALL_OPS_*` 环境变量连 `ops_job_heartbeat`，连不上只记警告、看护照常——⛔ 不给监督者加 Nacos 依赖（它的存在意义就是别的东西抽风时还有人看孩子）。
- **重启退避**：子进程退出按指数退避拉起（2s 起步、翻倍、帽 60s）；存活过稳定窗（默认 90s）计数归零。`detect/worker/workflow` 对缺 DB 口令是 fail-loud 自退，监督者会一直按退避拉起——这不是故障，是「没配好就别装死」的预期形状。
- **优雅停**：SIGINT/SIGTERM/SIGBREAK（子进程侧四枚 CLI 都注册了 SIGBREAK=CTRL_BREAK）或**停止文件** `<state-dir>/STOP`（存在即停并删除，Windows 后台运维的统一手柄）；宽限 10s 不退才硬杀。停完对自身与各子作业心跳 `disable()`（enabled=0，巡检对停用不告警——计划内停不触发监控降级）。
- **审计**：`supervisor-state.json`（每轮原子重写：supervisor PID、各子进程 PID/重启数/退出码/退避）+ stopped 记录（时刻/原因/各子进程累计拉起数）+ 子进程输出 `<name>.log`（追加）。
- **2026-11-21 活体冒烟**：真四模块、无库凭据档——detect/worker/workflow 各 6 连崩自退全被按退避（2→4→…→60s 封顶）拉起；**活子进程 taskkill /F 硬杀后 8 秒内自动拉起新 PID**（restarts=1）；STOP 文件优雅停写 stopped 记录、零残留进程；health 子进程卡 IO 超宽限被硬杀升级（兜底路径实测有效）。

## 20. 告警发件箱与分发器（P3-2，2026-11-21）

```bash
cd mall-ai
# 入箱（生产方：巡检/监督者/元监控路径调 AlertOutboxStore.enqueue，dedup_key 幂等）
# 分发单轮（维护/外部排程；有失败或死信时退出码 1）
MALL_OPS_* python -m jobs.ops_alert_dispatcher --once
# 常驻（间隔下限 5s；SIGTERM/SIGINT/SIGBREAK 本轮结束退）
MALL_OPS_* python -m jobs.ops_alert_dispatcher --loop --interval 15
```

- **webhook 配置**：只认环境变量 `MALL_OPS_ALERT_WEBHOOK_URL`（⛔ 不进文件/代码/日志）；未配置 = **log 兜底照样置 SENT**——告警进运行日志（行首 `告警[log兜底]`）可 grep 可审计，"告警可达"的最低形态。⚠️ `load_settings` 的 T-46 契约要求 `MALL_AI_*` 全集凭据在位（分发器不调模型也要配，与 detect/worker 同约束）。
- **退避与死信**：失败记账在 SQL 里原子算——attempts+1、`next_attempt_at = NOW + LEAST(1h, 5s×2^(attempts-1))`、`attempts+1 ≥ 8 ⇒ DEAD`；死信不重试、⛔ 不删行（行即审计账），人工兜底后可改 `status='PENDING', next_attempt_at=NULL` 重放。
- **表**：`ops_alert_outbox`（schema-changes **#31**，D92 四步 2026-11-21 落库）；授权 = writer SELECT+INSERT+UPDATE、reader/admin 只读，⛔ 无 DELETE。
- **2026-11-21 活体冒烟**（临时探针账号，用完即焚）：A 段 log 兜底 `SENT channel=log attempts=1`；B 段 webhook 死端口 `PENDING attempts=1 next 已排`，紧接第二轮 `sent=0`（退避生效）；C 段 attempts=7 再败 → `DEAD attempts=8` + 死信日志行；D 段心跳 `ops_alert_dispatcher` 落库。
- **接入点（P3-3 待接）**：元监控（心跳超时建 `OPS_MONITOR_DEGRADED`）建事件时同步 `enqueue(dedup_key="alert:<指纹>")`，分发器即告警链路。

## 21. 元监控 + 急停/维护窗口（P3-3，2026-11-21）

- **事件类型分工**：监督者层降级 = **`OPS_MONITOR_DEGRADED`**（指纹 `system:monitor:<job>`，事件 + 发件箱告警两件套，均幂等）；巡检的心跳超时沿用 `SYSTEM_JOB_STALE`（L4c 既有契约不动，防 Java 侧类型面回归）。
- **降级判定（监督者轮内，边沿触发）**：① 纯急停压停期间子进程死亡；② 连崩 ≥3 次（退避重启压不住）。**维护窗口内退出 = 计划内停，⛔ 不上报不告警**（窗口的意义）。
- **急停/维护窗口手柄**：`<state-dir>/PAUSE` 文件——空内容 = 纯急停；`until=<ISO 时刻>` 或 `minutes=<n>`（以**文件 mtime 为锚**）= 维护窗口，到点监督者自动删文件恢复看护；急停期间死子进程不拉起（首拉一并冻结）、存活子进程不动。撤掉文件或窗口到点 ⇒ 按退避接续。
- **告警闭环**：`MetaMonitor.report_degradation` = 事件 upsert + `ops_alert_outbox` 入箱（§20 的分发器负责送达）；DB 不可达 = 降级只进 ERROR 日志（fail-open，看护照常；上报通道抛异常也不拖死循环）。
- **2026-11-21 活体冒烟**（探针账号 EXECUTE 过程 + 两表，用完焚号清行）：急停压停中杀活子进程 → **2 个轮询周期内** `system:monitor:ops_health type=OPS_MONITOR_DEGRADED` 事件 + 告警；分发器 `--once` → `sent=2`（含 ops_detect 崩溃循环告警，log 兜底闭环）；窗口 `minutes=0.1` 到点自动恢复看护。


## 22. T3 补偿 / 转人工（P6-3，2026-11-23）

- **机器台账**：`document/ops/compensation-ledger.yaml`——20 条动作逐条登记处置（现状：0 条注册逆操作，14 条可执行全部 `manual`，6 条只读/未启用 `not_applicable`）；静态闸 `mall-ai/tests/test_ops_compensation_coverage.py` 钉住覆盖（漏登记/可执行动作标 n/a/逆操作未注册/缺 runbook 小节都红）。
- **逐动作人工步骤**：`document/ops/compensation-runbook.md`（14 个同名小节：反做/重试/转人工入口/证据）。
- **T3 边界不变**：跨域工作流仍为纸面（决策 8.48 未拍板实施）——步骤失败或人工 `SKIPPED` 后 run 为 `BLOCKED`，⛔ 不自动回滚、⛔ 不自动重试到成功；没有安全补偿动作的步骤只能转人工。
- **⛔ 不直写业务表**：人工处置走业务服务/客服/财务既有入口；`ops_*` 账号无业务表写权限；sku 98/102 证据行不清洗。


## 23. P6-4 活体 16 案（本机 mall 真栈）

- **工装**：`mall-ai/jobs/ops_live16.py`；16 案矩阵（13 个 A 域可修 + 3 个 NONE）由 `mall-ai/tests/test_ops_live16_plan.py` 钉死。
- **前置**：`cm-mysql/cm-redis/cm-nacos/cm-rabbitmq` + `mall-portal:8085`（dev 故障注入端点已注册）+ `mall-admin:8080` 已起；两个都有 AI 运营权限且**必须不同人**的后台账号；`MALL_OPS_READER_PASSWORD`/`MALL_OPS_WRITER_PASSWORD` 与 `MALL_AI_*` 从本机 gitignored env 文件读（⛔ 不进命令/日志）。
- **跑法**：`cd mall-ai`；`python -m jobs.ops_live16 --dry-run` 先看矩阵；真跑加 `--json-out`，env 传 `P64_APPROVER_USER/P64_APPROVER_PASSWORD` 与 `P64_EXECUTOR_USER/P64_EXECUTOR_PASSWORD`。
- **判据**：e2e ≥13/16。可修案必须 execution=VERIFIED(4)、plan=RESOLVED(7)、incident=RESOLVED(4)、订单已支付、审计 ≥1、回执 1；NONE 案必须零计划/零执行且有检测证据。
- **清理**：`--purge` 删测试订单/明细/库存（ops 审计行保留作证据）；测试号段 990641xxx / `P64-LIVE-*`，⛔ 不碰种子行与 sku 98/102；临时执行账号用后删除。
- **已知非阻塞**：检测器 `rc=1` 可能只因证据补偿队列有历史 failed 行（如 incident 1436 ConnectError）；A1 命中数对即继续，报告 `detect_rc` 如实记录。
- **2026-11-23 读数**：16/16（13 VERIFIED + 3 NONE），库内 13 VERIFIED / 16 incident / 32 证据 / 117 审计；pytest 1243 + 33 skipped。


## 24. P7-2 安全/并发演练（2026-11-23）

- **前置**：`cm-mysql/cm-redis/cm-nacos` + `mall-admin:8080`；三个账号（approver 有 AI 权限 / denied 无 / executor 与 approver 不同人）；一个已执行过的 plan_id（本次 P6-4 的 plan 62，version=1）。
- **命令**：`cd mall-ai`；env 传 `P72_APPROVER_* / P72_DENIED_* / P72_EXEC_*`（⛔ 不打印口令），跑 `python -m jobs.ops_security_drill --plan-id 62 --plan-version 1 --json-out ../.qoder-tmp/p72/drill.json`。
- **读法**：`auth_cases` 全 ok（no-token→401、denied→403、allowed→非 401/403）；`idempotency.unique_execution_ids=1`；`read_load.ok=true` 且记 p50/p95；报告落 JSON。
- **补充 IT**：`AdminAuthGuardIT` 9/9、`OpsAccountGuardIT` 9/9、`OpsRoutineBehaviorIT` 47/47（预算/租约/事务边界）、`OpsSchemaGuardIT` 9/9；命令同单类 IT 模板（`-Dtest=<类>`、`-Dtest.excludedGroups=`、低内存 argLine）。
- **2026-11-23 读数**：活体 8 格全对；10 路 execute 同一 execution 32；50 路读 p50 285.9ms / p95 590.4ms / max 666.2ms；三枚 IT 9/9、47/47、9/9。
- **夹具债**：三枚 ops 守卫 IT 的 19 表计数/清单已跟到 21 表（P3-2 `ops_alert_outbox` / P5-1 `ops_trace_span`）；再新增 ops 表时同步改这三处。
- **注意**：50 路是读烟测，⛔ 不做压测/DoS；演练后停自己起的 JVM/容器；临时执行账号用后删除。
