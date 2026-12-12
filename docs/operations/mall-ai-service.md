# mall-ai 服务手册（当前本机形态：venv + uvicorn）

> **适用范围**：只写现在真实在跑的形态——Python 写的旁挂服务 mall-ai，用虚拟环境（venv）加 uvicorn 跑在本机 `127.0.0.1:8000`。
> **不含**：容器化那一档（2026-12-08 用户决定先不做，恢复时再补）、生产部署。
> **最后核对**：2026-12-12，逐文件读代码加任务栏里 2026-12-07 ~ 12-11 的实测读数。行号漂移时按符号搜。
> **凭据纪律**：本文件不含任何口令或密钥。真实值只在 Nacos 和环境变量里。

---

## 1. 它是什么，有几个进程

"旁挂"的意思：mall-ai 不在 Spring Cloud 的服务注册表里，网关写死地址转发给它。

| 进程 | 端口 | 干什么 | 谁看着它 |
|---|---|---|---|
| web 服务（`uvicorn app.main:app`） | `127.0.0.1:8000` | 对外提供检索、洞察、运维诊断、text2sql 等接口 | **没人看护。崩了不会自动拉起**，靠下面的探测告警，人来了再重启 |
| 后台作业：`detect` / `worker` / `workflow` / `health` / `ready_probe` | 无 | 巡检、跑诊断、跑工作流、健康巡检、就绪探测 | `jobs/ops_supervisor.py` 看护，崩了按 2 秒起、翻倍到 60 秒的间隔拉起 |
| L1 精排小服务（可选） | `127.0.0.1:8011` | 检索结果的二次排序 | 不起也不影响检索 |

依据：`mall-ai/jobs/ops_supervisor.py:124-133`（五个子进程）、`docs/operations/runbook.md:157-168`（精排小服务）、`:787`（重启间隔）。

网关给 mall-ai 配了两条路由（`mall-gateway/src/main/resources/application.yml:62-79`）：

| 路由 | 匹配 | 响应超时 | 用途 |
|---|---|---|---|
| `mall-ai-sse` | `/mall-ai/ops/diagnosis/*/events` | 620 秒 | 诊断过程的实时推流（SSE，服务器单向持续推事件） |
| `mall-ai-api` | `/mall-ai/**` | 10 秒 | 其余普通接口 |

连接超时都是 3 秒。⛔ 两条的先后不能换：推流那条必须排在 `/mall-ai/**` 前面，否则长连接又回到 10 秒被掐断（`application.yml:60`）。

---

## 2. 启动前要备齐什么

| 东西 | 必需吗 | 放哪 | 缺了会怎样 |
|---|---|---|---|
| `mall.ai.llm.base-url`、`mall.ai.llm.model`、`mall.ai.portal.base-url` | 必需 | Nacos 的 `mall-ai-dev.yaml` | 起不来。日志报 `mall-ai-dev.yaml 缺键` |
| `MALL_AI_LLM_API_KEY`、`MALL_AI_INTERNAL_TOKEN` | 必需 | 环境变量 | 起不来。日志报 `缺环境变量`，进程退出码 3，8000 端口不会监听 |
| `MALL_AI_TICKET_SECRET` | 可选 | 环境变量 | 服务照常起；短期票改走 Java 那边校验 |
| `MALL_OPS_READER_PASSWORD` | 就绪检查查库要用 | 环境变量 | 服务照常起；`/ready` 如实回 `db_unreachable` |
| `mall.ai.log-ship.*` | 可选 | Nacos | 日志不往外发，其它不受影响 |

依据：`mall-ai/app/config.py:26-41、:320-336`，`docs/operations/runbook.md:141-155`。

两条硬规矩：

- ⛔ 前两把凭据的值**不许**写回 Nacos 那份配置。写回去了服务会拒绝启动（`config.py:324-327`）。
- ⛔ 凭据不写进仓库、日志、命令参数。开发期的注入通道是未跟踪文件 `.qoder-tmp/b236/ai-env.sh`，仓外备份在 `E:\_mall-secrets\`（`document/sh/start-mall-ai.sh:7-8`）。

---

## 3. 启动、停止、重启

第一次要建虚拟环境、装依赖（`docs/operations/runbook.md:119-121`）：

```bash
cd E:\java-agent\mall-dev\mall-ai
E:\python3.13\python.exe -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
```

起服务（在仓库根执行）：

```bash
cd E:\java-agent\mall-dev
source .qoder-tmp/b236/ai-env.sh          # 四把凭据从环境注入
# /ready 要查库时，还需要 MALL_OPS_READER_PASSWORD，取法照 runbook 第 15 节（值不打印）
bash document/sh/start-mall-ai.sh &        # 日志追加到 .qoder-tmp/mall-ai/uvicorn.log；$! 就是 uvicorn 的进程号
curl -s http://127.0.0.1:8000/ready        # 期望 {"code":200,"message":"success","data":{"ready":true}}
```

脚本做的事：找到虚拟环境里的解释器，以 `--app-dir mall-ai` 起 uvicorn，最多等 15 秒把在途请求跑完（`document/sh/start-mall-ai.sh:17-30`）。

停服务：

```bash
kill <uvicorn 的进程号>          # 收到信号后关 HTTP 客户端，最多等 15 秒；日志出现 "Application shutdown complete"
```

重启 = 上两步连着做。web 进程没有自动拉起，**重启只能手工**。

就绪探测和后台看护（都是可单独起停的进程）：

```bash
cd E:\java-agent\mall-dev\mall-ai
.venv/Scripts/python.exe -m jobs.ops_ready_probe --loop --interval 10 --write   # 10 秒探一次 /ready，结果写心跳
.venv/Scripts/python.exe -m jobs.ops_supervisor                                # 看护五个后台作业；状态目录 .qoder-tmp/ops-supervisor
touch .qoder-tmp/ops-supervisor/STOP                                           # 优雅停看护，宽限 10 秒
```

写心跳要库口令，照 runbook 第 15、19 节从本机未跟踪文件读入环境变量。依据：`mall-ai/jobs/ops_ready_probe.py:29-32、:127-134`，`docs/operations/runbook.md:782-789`。

---

## 4. 健康检查：`/health` 和 `/ready` 不是一回事

| 接口 | 回答什么 | 通过时 | 不通过时 |
|---|---|---|---|
| `GET /health` | 进程还活着吗 | 200 `{"code":200,…}` | 连不上 |
| `GET /ready` | 现在能不能干活 | 200 `{"code":200,"message":"success","data":{"ready":true}}` | 503 `{"code":50301,"message":"not ready","data":{"reasons":[…]}}` |

`/ready` 查三项，每项 1 秒超时（`mall.ai.readiness.timeout-seconds`，默认 1）：配置已加载、断点存档目录可写、只读库能执行 `SELECT 1`。只查"能不能开始干活"的最小集，**不查 Nacos、ES、Redis**——中间件抖一下不该把整个服务判死（`mall-ai/app/main.py:293-312`，`mall-ai/app/config.py:230`）。

⛔ 别拿 `/health` 当就绪。它只证明进程在，不证明能用。

`reasons` 里会出现的值和排查：

| 原因码 | 意思 | 先看什么 |
|---|---|---|
| `config_missing` | 配置没加载全 | 启动日志里的 `缺键` / `缺环境变量` |
| `checkpoint_unwritable` | 断点存档目录写不进去 | `mall.ops.diagnosis.checkpoint-path` 指的目录（默认 `mall-ai/data/`）在不在、可不可写 |
| `db_unreachable` | 只读库连不上，或者没给 `MALL_OPS_READER_PASSWORD` | MySQL 在不在；环境变量有没有；可用 `mall.ai.readiness.check-db=false` 临时关掉这一项 |

依据：`mall-ai/app/main.py:303-308`，`mall-ai/app/config.py:111-112、:427-431`，`docs/operations/runbook.md:124-128、:750`。

---

## 5. 看护与告警

web 进程崩了没人拉，所以另起一个探测进程替它报警：

1. `jobs/ops_ready_probe.py` 每 10 秒打一次 `/ready`。只有 HTTP 200 且响应体 `code=200` 才算就绪；连不上、超时、5xx 都记失败，错误码形如 `unreachable` / `timeout` / `http-503`。
2. 结果写进数据库 `ops_job_heartbeat` 表的 `ops_ready_probe` 行（心跳，也就是"我活着"的定期记录）。
3. **连续 3 次失败**，巡检判定它不行了，建一条系统类事件（指纹 `system:health:ops_ready_probe`）。
4. 恢复以后巡检只补一条恢复证据，**不自动关单**，关单由人做。

依据：`mall-ai/app/ops_health.py:62-63、:200-205、:488-498`，`docs/operations/runbook.md:561-569`。

五个后台作业由 `jobs/ops_supervisor.py` 看护：崩了按 2 秒起、翻倍、封顶 60 秒的间隔拉起；停用 `<状态目录>/STOP` 文件，暂停用 `PAUSE` 文件（急停或维护窗口）。依据：`docs/operations/runbook.md:786-789、:811-813`。

---

## 6. 降级：mall-ai 不可用时，外面看到什么

| 谁在调 mall-ai | mall-ai 连不上或超时的时候 |
|---|---|
| 前端经网关（`/mall-ai/**`） | 网关统一回 HTTP 503，响应体 `{"code":50301,"message":"AI 服务暂不可用，请稍后重试","data":null}`，带 `Retry-After: 5`。⛔ 不再把 502 或 HTML 错误页透给前端。推流连接同样快速关掉 |
| 后台服务调它（`MallAiOpsClient`） | 连续失败 3 次（连接失败、读超时、5xx）后熔断 30 秒：期间直接回同形状的 50301，不再干等；到期放一个探活请求，成功就关、失败再开。4xx 是业务裁决，不计入 |
| 会员的检索接口 | 下游不可用时回 200 并带 `X-AI-Fallback: true`，是"能力降级"而不是报错 |

依据：`mall-gateway/src/main/java/com/dev/mall/component/MallAiFallbackFilter.java:36-40、:49、:63`，`mall-admin/src/main/java/com/dev/mall/component/MallAiOpsClient.java:75-81、:166、:186`，`mall-ai/app/main.py:394、:425`。

后台那边的可调参数（都在 Nacos 的 admin 配置里）：`mall.ai.read-timeout-ms`（10000）、`mall.ai.connect-timeout-ms`（3000）、`mall.ai.circuit-breaker.enabled`（true）、`mall.ai.circuit-breaker.failure-threshold`（3）、`mall.ai.circuit-breaker.open-ms`（30000）。熔断三个状态的日志搜 `[mall-ai] 熔断`。

---

## 7. 排障速查

| 现象 | 先看 | 多半是 | 怎么办 |
|---|---|---|---|
| 起不来，退出码 3 | `.qoder-tmp/mall-ai/uvicorn.log` 末尾 | 缺必填配置键或缺必填环境变量 | 照第 2 节补齐；确认有没有先 `source` 那个环境文件 |
| 起不来，报 `dataId 里仍带敏感键` | 日志里列出的键名 | 凭据的值被写回了 Nacos 配置 | 从 Nacos 那份配置里删掉那几个键，只用环境变量（`mall-ai/app/config.py:323-327`） |
| `/health` 通，`/ready` 回 503 | `data.reasons` | 见第 4 节的三种原因码 | 对症处理 |
| 网关回 503、`code:50301` | 8000 端口有没有在听 | mall-ai 没起或刚崩 | 按第 3 节重启 |
| 前端推流 10 秒就断 | 网关配置里两条路由的先后 | 推流路由排到了 `/mall-ai/**` 后面 | 把 `mall-ai-sse` 挪到前面 |
| 后台运维页面一直"稍后重试" | admin 日志搜 `[mall-ai] 熔断` | 熔断打开了 | 先把 mall-ai 恢复；熔断到期会自己探活 |
| 出了 `system:health:ops_ready_probe` 事件但服务是好的 | `curl :8000/ready` | 探测进程和 web 进程看到的库或配置不一样 | 核对两边环境变量，特别是 `MALL_OPS_READER_PASSWORD` |
| 事件一直没关 | — | 设计如此，恢复后由人关单 | 确认 `/ready` 回 200 后手工关 |

---

## 8. 日志、链路、诊断数据落在哪

| 东西 | 在哪 |
|---|---|
| web 服务日志 | `.qoder-tmp/mall-ai/uvicorn.log`（追加写，`document/sh/start-mall-ai.sh:11`） |
| 后台作业的状态和日志 | `.qoder-tmp/ops-supervisor/`：`supervisor-state.json`、`<作业名>.log` |
| 集中日志 | 打开 `mall.ai.log-ship.enabled` 后，日志经 Vector 发到搜索库的 `ops-logs-*` 索引，和 Java 服务同一条通路（`mall-ai/app/log_shipping.py:1-5`，`mall-ai/app/config.py:234-239`） |
| 一次请求的追踪号 | mall-ai 的响应都带 `X-Trace-Id`；`/ops/**` 认请求里的 `traceparent` 头（`mall-ai/app/main.py:200、:324`） |
| 诊断的断点存档 | `mall-ai/data/ops_checkpoints.sqlite`，只做崩溃后续跑，保留 7 天；长期审计看数据库的 `ops_diagnosis_run` |

⚠️ `.qoder-tmp/` 不进 git。要长期留的读数抄进 `docs/` 或 `方案/02-已完成项证据归档.md`。

---

## 9. 分工边界：Python 想，Java 做

mall-ai 只出结论：检索结果、诊断结论、修复计划草稿。审批、受控执行、独立验证、写业务库，全在 Java 那边。详细说明见 `docs/architecture.md` 第 7 节，决策见 `docs/decisions.md` 的 D115、D116、D118。

---

## 10. 实测读数（2026-12-07 ~ 12-11）

| 场景 | 读数 |
|---|---|
| 空载时停服务 | 0.225 秒退出 |
| 停掉 MySQL | `/ready` 回 503 `db_unreachable`（1.025 秒）；起回后 200（0.049 秒） |
| 断点存档目录只读 | `/ready` 回 503 `checkpoint_unwritable` |
| 停掉 mall-ai | 经网关的普通接口 503 / 22 毫秒；推流 503 / 28 毫秒关流 |
| 推流中途沉默 15 秒 | 连接不断，之后的事件照样收到；最长一枪 185.114 秒全程 200 |
| mall-ai 起回来 | 不重启网关，11 毫秒回 200 |
| 杀掉 web 进程（2026-12-11） | 探测 3 次 `unreachable` 后建事件 8288；重启后 `/ready` 200，巡检补恢复证据，事件不自动关 |
| 真实诊断两次 | 38 秒 / 58 个事件连续；22 秒 / 32 个事件连续 |
| 推流断线重连 | 带 `Last-Event-ID: 50` 重新接上，补发第 51 到 58 个事件，无丢失 |
| 同一连接保持 | 190 秒 / 183 帧不断（诊断结束后靠保活帧保持） |

**没有做的**：真实前端页面的断线重连（用脚本带着断线编号重新接上，代替真实页面）；真实管理员登录触发诊断（建行用受控插入复刻）。验收第 1 条"持续 3 分钟"按用户 2026-12-12 的意见改成"连接持续 3 分钟不断，诊断时长如实记录"。

---

## 11. 变更记录

| 日期 | 变更 |
|---|---|
| 2026-12-12 | 新建（A-P7）。只写当前本机形态；细到各条命令的取舍理由仍在 `docs/operations/runbook.md` |
