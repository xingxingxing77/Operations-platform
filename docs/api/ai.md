# AI 通道：换票 / 对话流 / 内部校验（M4 最小通路 · 批66）

> 状态：**代码已落**（本仓 `98e3d85`，2026-09-28 半成品移交 + 同晚 TraeWork 收口轮）。后端三条判据已实测（§6）；
> 🟢 **2026-09-29 00:28~00:54 验证轮已跑**：除「模型侧四格」外全绿（AiTicketIT **5/5**、pytest **19**、判据⑦ fail-loud、门禁 **205 不变**、H5 **W3 商品上下文 ✅**）。
> 🔴 **V0 判别证伪裁定 B**：现 key 对 `step_plan/v1` 与 `/v1` 两个基址都回 **与「假 key」逐字节相同的 401**（75 B；bogus path 是真 404）⇒ **值本身无效、非基址错** ⇒ **等用户重发 key**；重发后照 `logs/2026-09-29-批66-M4最小通路半成品与三处待修收口.md` §8（V0′ 双基址判别 → 哪边 200 用哪边发布 → ★ 三格 + W4）。
> 契约原文在 `plan/04` §6 冻结表（§6.8.2 带 09-29 裁定与证伪记录）；前端消费方 `mall-app-web/src/apis/ai.ts`、`src/utils/ai-sse.ts`（两仓同批口径）。

## 1. 端点一览（经网关 `:8201`）

| # | 路径 | 鉴权 | 入参 → 出参 |
|---|---|---|---|
| 1 | `POST /mall-portal/member/ai/ticket` | 会员登录态 | **无入参**。`data{ticket, expiresIn:300, sessionId, scope:["chat"]}` |
| 2 | `POST /mall-portal/internal/ai/ticket/verify` | `X-Mall-Internal-Token`（D41） | `{ticket}` → `data{valid, expired, memberId, sessionId, scope, expiresIn}` |
| 3 | `POST /mall-ai/chat/stream` | `X-AI-Ticket`（mall-ai 侧：内存记账 + 回源校验） | `{sessionId?, content(1..500), resume?}` → SSE（§2） |

三条硬口径（与契约逐字对齐）：

- 🔴 `memberId` **永不出现在前端请求里**：换票口连参数位都没有（`AiTicketController` 无入参），身份只从会话取；IT 里塞假 `memberId` 也只会解出登录那位（`AiTicketIT` J2）。
- 🔴 票**只存 mall-portal 进程内存**（`AiTicketService` 的 `ConcurrentHashMap`，TTL 默认 300 s，重启即清）。⚠️ 已知局限：多实例部署时回源校验会打不到发票的那一枚（批66 只覆盖单实例 dev）。
- 🔴 `sessionId` 服务端权威：换票时生成并记账；`chat/stream` 的 `thread_id = {memberId}:{票里 sessionId}`，body 里那位只用于对账（不一致按票为准并留一行日志）。前端只持久化 `lastSessionId`。
- `mall.ai.ticket-ttl-seconds: 300`（`mall-portal/src/main/resources/application.yml`）：改它=改契约（`expiresIn` 是前端判过期的依据），要两端同批。

## 2. SSE 帧（B-F9：每帧只有 `event:` 与单行紧凑 `data:` 两行，缺一条前端静默丢帧）

| event | 字段 | 说明 |
|---|---|---|
| `delta` | `{text}` | 增量文本 |
| `card` | `{kind, items[], note?, preferenceHint?}` | `kind` 不在前端白名单（现值 `['product']`）⇒ 前端降级成 `note` 文本，不猜结构；`items[].pic` 必须绝对地址（B-F3） |
| `ask` | `{question, collected?, options?, retryCount?}` | 追问；前端有「待回答的追问」时，下一条输入走 `resume` 通道 |
| `done` | `{finishReason, aiFallback, traceId}` | 末帧；`traceId` 由 mall-ai 自生成（D68 第 3 条；批69 换成 Langfuse 关联键，字段不动） |

⚠️ 批66 的骨架**只发 `delta`/`done`**：`card`/`ask` 属 A3/A4（批73/74）⇒ H5 的 chips 链（W2）在真服务上此阶段不可达（按设计，不是缺陷）。

## 3. 错误判别（前端契约）

| 形状 | 含义 | 前端动作 |
|---|---|---|
| 真 HTTP 401 + `code:40101` | 票缺失 / 过期 / 不认识 | 重换票重发一次，**不登出**（B-F2：本条通道的 401 不表达别的语义） |
| 真 HTTP 503 + `code:50300` | mall-ai 回源问不到 mall-portal（部署断） | 提示稍后重试；**不许当票过期**（否则无限重换） |
| 真 429 | Sentinel 限流 | 只看 HTTP status，不解析 body、不重试 |
| HTTP 200 + `code!=200` | 业务失败 | 轻提示 |
| HTTP 200 + `done.aiFallback=true`（响应头 `X-AI-Fallback: true`） | 上游模型不可用 ⇒ 降级话术 | 正常气泡 + 降级标识（B-F6：两处同义） |

🔴 换票口未登录是**另一档**：经网关与直连都回 **HTTP 200 + body `code:401`**「暂未登录或token已经过期」——全站会员口同形（T-40；`docs/security-review.md:282` 现证「网关侧与业务侧同形」）。**不是**真 HTTP 401；真 401 只出现在 `/mall-ai/**`（B-F2）与 `/internal/**`（D41）。

## 4. 网关路由与白名单（`plan/04a` §8.1 [待验 4] 的读数，批66 已取）

- 路由：`id: mall-ai`、静态 `uri: http://127.0.0.1:8000`、`Path=/mall-ai/**`、`StripPrefix=1`、`metadata.response-timeout: 60000`（B-F4 / B-F5）。🔴 必须是静态 uri——nacos-sdk-python 只读配置、不注册服务（D43），`lb://mall-ai` 永远解析不到实例。
- 白名单 `secure.ignore.urls` **不含** `/mall-ai/**`，而 `SaTokenConfig.setAuth` 也只对 `/mall-portal/**`、`/mall-admin/**`、`/mall-search|mall-demo/**` 显式校验 ⇒ 实测（批66）：**只带 `X-AI-Ticket` 经网关 = 放行**（答话方是 mall-ai 不是网关；`.qoder-tmp/b66-e2e2.out` 的 J4 格）。
- ⇒ 双头同发里**承重头是 `X-AI-Ticket`**；`Authorization` 只在换票那一步（`/mall-portal/**` 白名单外、走网关鉴权）承重。

## 5. 配置与运行

- Nacos dataId `mall-ai-dev.yaml`（DEFAULT_GROUP）五键：`mall.ai.llm.{base-url,model,api-key}`、`mall.ai.internal.token`（与 portal/admin 同值，D41）、`mall.ai.portal.base-url`（**LLM 基址按 09-29 用户裁定 = `https://api.stepfun.com/step_plan/v1`**，见文首）。缺任一键 ⇒ fail-loud 起不来（`app/config.py` 的 `REQUIRED_KEYS`，刻意不给默认值）；仓库脱敏副本在 `config/ai/mall-ai-dev.yaml`。
- 起停：`docs/operations/runbook.md` §1④ / §3.1（Python 侧车，`:8000`；虚拟环境 `mall-ai/.venv`，解释器显式写 `E:\python3.13\python.exe`）。
- 单测面：`mall-ai/tests`（pytest；批66 起 15 条，收口轮 +4 条 `test_config.py`）。跑法：在 `mall-ai/` 目录内 `\.venv\Scripts\python.exe -m pytest`。

## 6. 判据现状（批66）

| 判据 | 状态 | 读数 |
|---|---|---|
| 66-1② 无票/坏票 ⇒ 真 HTTP 401 + `code:40101`（直连 `:8000`） | ✅ | 两发均 `HTTP=401 code=40101`（`.qoder-tmp/b66-e2e2.out`） |
| 66-2③ 契约四字段（`expiresIn`/`sessionId`/`scope`/`ticket`） | ✅ | `expiresIn=300`、`scope=["chat"]`、票 32 位 hex、`sessionId` 是 UUID |
| 66-3④ 白名单格（只带 `X-AI-Ticket` 经网关） | ✅ | 放行且末帧 `done`，答话方 = mall-ai（§4） |
| 66-1① `curl -N` 收完整帧序列且末帧是 `done`（真流式） | 🟡 | 待 key 修复后复跑（现只到降级帧） |
| 66-1③ 断连侧（真服务上） | 🟡 | 机制半已由 `mall-ai/probes/p6_disconnect.py` 在真 uvicorn 上证（Cancellation 通道；`is_disconnected` 轮询不触发）；服务级读数待真流 |
| 66-3⑤ 长连接不被网关掐（真流跑满一次） | 🟡 | 待真流 |
| `AiTicketIT` 五发（J1~J5） | ✅ | **5/5 绿**（09-29 00:32，`Tests run: 5` / 42.82 s / BUILD SUCCESS；含收口轮修正后的 J2；`b66-v5-aiticket.log`） |
| 66-4⑥ 服务只从 Nacos 起得来 | ✅ | 启动日志 `mall-ai 就绪 {apiKeyLength: 54, …}`；dataId 读回 435=435 逐字节相等 |
| 66-4⑦ 三键缺一 ⇒ fail-loud 起不来 | ✅ | `test_config.py` 4 条随 pytest **19 passed** 全绿；真进程变体退出码=1、四键全列（`b66-v7-fail-loud.out`） |

🔴 **2026-09-29 00:28~00:54 验证轮回执**：除上表三行 🟡（模型侧：66-1①/③、66-3⑤）外全绿 —— 门禁 **205 不变**、H5 **W3 ✅**（首轮文本含「商品 耳机」）、断连侧另做 V11/V11b 扫频（10 发 0 命中；阳性对照成立，降级流 ~48 ms 窗口抓不到「中途断」）。**V0 判别证伪裁定 B**：现 key 对 `step_plan/v1` 与 `/v1` 都回与「假 key」逐字节相同的 401 ⇒ 值本身无效、非基址错 ⇒ 等用户重发 key；重发后照批66 日志 §8 跑一轮即结。细节：`logs/2026-09-29-批66-M4最小通路半成品与三处待修收口.md` §7。