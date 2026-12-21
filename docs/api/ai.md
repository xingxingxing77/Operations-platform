# AI 通道：换票 / 对话流 / 内部校验（M4 最小通路 · 批66）

> 状态：**代码已落**（本仓 `98e3d85`，2026-09-28 半成品移交 + 同晚 TraeWork 收口轮）。后端三条判据已实测（§6）；
> 🟢 **2026-09-29 00:28~00:54 验证轮已跑**：除「模型侧四格」外全绿（AiTicketIT **5/5**、pytest **19**、判据⑦ fail-loud、门禁 **205 不变**、H5 **W3 商品上下文 ✅**）。
> 🔴 **V0 判别证伪裁定 B**：现 key 对 `step_plan/v1` 与 `/v1` 两个基址都回 **与「假 key」逐字节相同的 401**（75 B；bogus path 是真 404）⇒ **值本身无效、非基址错** ⇒ **等用户重发 key**；重发后照 `logs/2026-09-29-批66-M4最小通路半成品与三处待修收口.md` §8（V0′ 双基址判别 → 哪边 200 用哪边发布 → ★ 三格 + W4）。
> 契约原文在 `原 AI 能力设计 04` §6 冻结表（§6.8.2 带 09-29 裁定与证伪记录）；前端消费方 `mall-app-web/src/apis/ai.ts`、`src/utils/ai-sse.ts`（两仓同批口径）。

## 1. 端点一览（经网关 `:8201`）

| # | 路径 | 鉴权 | 入参 → 出参 |
|---|---|---|---|
| 1 | `POST /mall-portal/member/ai/ticket` | 会员登录态 | **无入参**。`data{ticket, expiresIn:300, sessionId, scope:["search"]}`（🔴 2026-11-08 D114 剔对话链后 `chat` 档收窄，签发现只发 `search`；逐位断言在 `AiTicketIT` J2；数组形态本身是 FA0 冻结的） |
| 2 | `POST /mall-portal/internal/ai/ticket/verify` | `X-Mall-Internal-Token`（D41） | `{ticket}` → `data{valid, expired, memberId, sessionId, scope, expiresIn}` |
| 3 | `POST /mall-ai/chat/stream` | `X-AI-Ticket`（mall-ai 侧：内存记账 + 回源校验） | `{sessionId?, content(1..500), resume?}` → SSE（§2） |
| 4 | `POST /mall-ai/retrieval/search` | `X-AI-Ticket`（**scope 要 `search`**） | `{query(1..200), corpus}` → `{hits[], rrfK, numCandidates, cacheKey, cacheHit, …}`；下游不可用 ⇒ 200 + `X-AI-Fallback`（§8） |
| 5 | `POST /mall-ai/retrieval/insight` | `X-AI-Ticket`（**scope 要 `search`**） | `{query(1..200), corpus, hits[{name, price?}] ≤10}` → `{text, generated, reason, traceId, corpus, hitsUsed}`（§9） |
| 6 | `POST /mall-admin/internal/ai/query` | `X-Mall-Internal-Token`（D41） | 🔴 **A6.1 四道闸门的执行口**。入参是**结构化查询对象**（⛔ 不是 SQL 文本）：`{view, columns[], filters[{col,op,value}], orderBy[{col,dir}], limit}`；`op` ∈ `eq\|ne\|lt\|le\|gt\|ge\|like\|in`（封闭枚举）。出参 `data{rows[], rowCount}`；**被任一道闸门拒** ⇒ `code:500` + `data{rejectedGate: 1\|2\|3\|4, reason}` 并写一条 `ums_risk_event`（`event_type='ai_text2sql'`）。⛔ 不进网关白名单，只给 mall-ai 服务间调 |
| 7 | `POST /mall-ai/text2sql/query` | `X-Mall-Internal-Token`（D41） | `{question(1..200)}` → `data{ok, stage, sentToJava, rows?, rowCount?, rejectedGate?, reason?, query}` + `X-Trace-Id`。**三种失败分得开**：`stage=shape`（模型产的对象不合形状 ⇒ `sentToJava=false`，**根本没发往 Java**，重试无用；🔴 批309 起先**回灌校验消息（逐字段那句）+ 上一次的原输出自动修一发**，上限 1 发 = `MAX_SHAPE_REPAIRS`，两发都不合格才落这一档）／`stage=gate`（Java 闸门拒，带 `rejectedGate`）／`stage=channel|planner`（通道或模型不可用 ⇒ 200 + `X-AI-Fallback: true`；🔴 批314·TB3 起模型侧故障先**分流再试**：长度截断 ⇒ 加预算重发（≤16000）、空正文 ⇒ 原样重发、429/超时/网络 ⇒ 有上限退避（≤2 次补发），401/403 族**不重试**直接落这一档；分流档 `retry_reason` 写日志与异常属性，⛔ 不进响应体）｜

| 8 | `GET /mall-admin/risk/event/list` | **后台登录态**（⛔ 不是 `/internal/**`） | 🔴 **A6.1 下游的读面**（FA4「SQL 拒绝态 / 审计留痕」两面板的输入）。入参 `eventType?`/`pageNum`/`pageSize` → `CommonPage<RiskEvent>`（11 列）。`eventType` 缺省 = **不限**（两面板共用这一条口，各传自己的：`ai_text2sql` / 不传）。⚠️ **读写两面的鉴权不同**：写面在 `/internal/**`（要内部凭据，服务间），读面在登录态下（给运营看）；内部凭据**进不了浏览器产物** |
| 9 | `POST /mall-ai/ops/diagnose` | `X-Mall-Internal-Token`（D41，缺/错 ⇒ 真 401 `code:40101`） | 🔴 **04 §C0/§D 的服务间触发口**（MO-M7c）：`{run_id}` → **202** `data{run_id, dispatch}`；派发挂点未装配 ⇒ P2 降级 `dispatch:"cli-p2-degrade"`（由 CLI `jobs/ops_diagnose.py --run-id N` 承担）。⛔ 不进网关白名单（只给 mall-admin 服务间调） |
| 10 | `GET /mall-ai/ops/diagnosis/{runId}/events` | **一次性票据 `ticket`**（URL 查询参数；A3 签发、**复用 AI 票形制** `resolve_ticket`） | 🔴 **04 §C1 SSE**（MO-M7c）：见 §28。事件源 = `ops_diagnosis_event`，`Last-Event-ID`=seq 重放、`id:{seq}` 帧、终态关流；票通道不可用 ⇒ 503 `code:50300` |
| 11 | `POST /mall-ai/ops/workflows` | `X-AI-Ticket`（一次性票 = 运营会话；缺/坏 ⇒ 401 `code:40101`） | 🔴 **M12 工作流建 run**（MO-M12wf-7，见 §29）：`{incident_id, order_id, scenario?, step_params?}` → **202** + `Location: /ops/workflows/{id}`，`data{run_id, run_no, scenario, total_steps, actor}`。⛔ actor 只从会话取（请求体自报一律忽略） |
| 12 | `GET /mall-ai/ops/workflows` · `GET /mall-ai/ops/workflows/{id}` | 同 11 | 🔴 列 run / 详情（run + steps，只读；见 §29）。run 不存在 ⇒ 404 `code:40400` |
| 13 | `POST /mall-ai/ops/workflows/{id}/tick` | 同 11 | 🔴 推进一步（复用 `ops_workflow_runner.tick`，⛔ 不新增执行语义；见 §29）。`{step_params?}` → `data{run_id, kind, step_no, detail, actor}` |
| 14 | `GET /mall-ai/ops/assistant/options` · `POST /mall-ai/ops/assistant/chat` | `X-Mall-Internal-Token`（只给 admin 代理，浏览器不直连；见 §32） | 🔴 **X-P2 只读运维助手**：选项回读配置（缺模型 ⇒ available=false, models=[]）；问答入参 `{message(1..2000), context, agent, model, allowed_actions}`，只读无写口、不保存提示词/回复原文；不可用/超时 ⇒ 503 固定降级体 |

**A6.1 四道闸门**（批76；白名单真源在 Java 的 `AiQueryGate`）：① `v_ai_*` 视图/列白名单（两片视图合计 14 列）② 只读账号（缺配置 ⇒ 拒，⛔ 不回落主账号）③ `limit ≤ 200`（超上界**拒**而非截断）+ 语句超时 5s ④ 脱敏黑名单（列名含 `member/phone/nick/password/icon/ip/content` 即拒）。P99 增耗口径 = **四道闸门的纯开销**（用户 2026-09-30 裁定），实测 **0.0026 ms**。

三条硬口径（与契约逐字对齐）：

- 🔴 `memberId` **永不出现在前端请求里**：换票口连参数位都没有（`AiTicketController` 无入参），身份只从会话取；IT 里塞假 `memberId` 也只会解出登录那位（`AiTicketIT` J2）。
- 🔴 票**只存 mall-portal 进程内存**（`AiTicketService` 的 `ConcurrentHashMap`，TTL 默认 300 s，重启即清）。⚠️ 已知局限：多实例部署时回源校验会打不到发票的那一枚（批66 只覆盖单实例 dev）。
- 🔴 `sessionId` 服务端权威：换票时生成并记账；`chat/stream` 的 `thread_id = {memberId}:{票里 sessionId}`，body 里那位只用于对账（不一致按票为准并留一行日志）。前端只持久化 `lastSessionId`。🔴 **批344（D102，2026-10-13）**：`sessionId` 改为**绑会员登录会话** —— 同一登录态内换票**恒等**（不再一票一会话），重新登录才换新；形状仍是 UUID（指纹生成、token 不落账）；空档期（前端存着旧值、票面已换指纹）「不一致按票为准」那条照旧。
- `mall.ai.ticket-ttl-seconds: 300`（`mall-portal/src/main/resources/application.yml`）：改它=改契约（`expiresIn` 是前端判过期的依据），要两端同批。

## 2. SSE 帧（B-F9：每帧只有 `event:` 与单行紧凑 `data:` 两行，缺一条前端静默丢帧）

| event | 字段 | 说明 |
|---|---|---|
| `delta` | `{text}` | 增量文本 |
🔴 **A4 在「库里没有对得上的商品」时不出卡**（批80-7）：召回候选与 query **词面零重叠** ⇒ 判 `no-evidence`，
回**一条固定话术**（「店里没有找到符合这个条件的商品…」）且 `done.finishReason=shop-not-found`，
⚠️ **不带 `X-AI-Fallback`**（那是正常结果，⛔ 不是降级）。口径与 FA3 洞察同族（D75 丙：词面重叠不足 ⇒ 不编）。
| `card` | `{kind, items[], note?, preferenceHint?}` | `kind` 不在前端白名单（现值 `['product']`）⇒ 前端降级成 `note` 文本，不猜结构；`items[].pic` 必须绝对地址（B-F3）。🔴 A6.2 片1（批77-1）起 mall-ai 还能发 `marketing`（§13）⇒ 白名单要**两端同批**加 |
| `ask` | `{question, collected?, options?, retryCount?}` | 追问；前端有「待回答的追问」时，下一条输入走 `resume` 通道 |
| `done` | `{finishReason, aiFallback, traceId}` | 末帧；`traceId` 由 mall-ai 自生成（D68 第 3 条）。🔴 **批132（乙）已把它做成 Langfuse 的关联键**：`uuid4().hex` 原样就是合法的 32-hex trace id ⇒ **字段与生成方式都没动**（`docs/backend/observability.md` §7.1）；UI 侧读数待甲。未配三键时观测面关闭、对话照常 |

⚠️ 批66 的骨架**只发 `delta`/`done`**：`card`/`ask` 属 A3/A4（批73/74）⇒ H5 的 chips 链（W2）在真服务上此阶段不可达（按设计，不是缺陷）。

🔴 **思考内容不外露（2026-09-29 现证后定）**：`step-3.5-flash` 是思考型模型，流式响应里推理文本走 **`delta.reasoning_content`**、回答走 **`delta.content`** —— 同一条流实测 `reasoning 232 字 / content 55 字`（探针 `mall-ai/probes/p10_stream_shape.py`）。
`app/llm.py` 的 `stream_text` **只取 `content`**，所以 `delta` 帧里永远不会出现推理文本；这是契约不是遗漏（要改成"思考中"单独一帧，得连前端 `ai-sse.ts` 的 `default` 丢帧分支一起改，属跨仓两端同批）。
⚠️ 由此引出的 operational 事实：**`max_tokens` 对这类模型设太小会静默回空 `content`**（推理把预算吃光，HTTP 仍是 200、没有报错）—— 48 那一发就是这么"空"的，不是后端坏了。

**成本分账的原料（M7 验收项）**：`stream_text` 会把末块的 `usage` 接进 `LlmStream.last_usage`，`/chat/stream` 在收尾那行日志里落
`prompt_tokens=… completion_tokens=… total_tokens=…`（真读数一例：`19 / 61 / 80`）。🔴 **usage 不进 SSE 帧**（前端契约四类之外不收，见上面的 `EVENTS` 白名单）；按能力/按 Agent 聚合属 M7。
🔴 **它按任务隔离**（批116：每实例一枚 `ContextVar`，不是普通实例字段）：同一枚客户端并发服务多条流时，各自读到自己那一发的数 —— ⛔ 不会把别人的账记到自己头上（普通字段下会串账）。


🔴 **票过期时序（批80-9 三态真读数）**：TTL **300 s 是契约冻结值**（`mall-portal/application.yml:162`，改它要两端同批 ⇒ ⛔ 不做"调低再忘了还原"的事）——
新票立用 **200**；同一张票 315 s 后 **401 + `code:40101`「AI 票不可用，请重新换票」**；换一张新票立刻 **200**（阳性对照）。
⇒ 过期与"没发过"在 portal 侧可分辨，但对外**只有一种翻译**（都要重换票）。

## 3. 错误判别（前端契约）

| 形状 | 含义 | 前端动作 |
|---|---|---|
| 真 HTTP 401 + `code:40101` | 票缺失 / 过期 / 不认识 | 重换票重发一次，**不登出**（B-F2：本条通道的 401 不表达别的语义） |
| 真 429 + `code:42901` | 限流。**两个来源同形状**：网关侧 Sentinel（原档），以及 🔴 **批255 起 mall-ai 自己的会员级请求闸**（`app/rate_limit.py`，按 `member_id` 每分钟计数，带 `Retry-After`） | 只看 HTTP status，不解析 body、不重试 |
| HTTP 200 + `code!=200` | 业务失败 | 轻提示 |
| HTTP 200 + `done.aiFallback=true`（响应头 `X-AI-Fallback: true`） | **这一轮交不出内容** ⇒ 降级话术（模型首 token 失败 / Java 票根问不到 / **模型零内容返回**（批224 起，0 delta 不再回空白帧），三条同形） | 正常气泡 + 降级标识（B-F6：三处同义） |

🔴 **2026-09-29 批70 更正：原「真 HTTP 503 + `code:50300`（部署断）」一档已撤**（改前/改后两读数见 `logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`）：Java 通道不可用（`POST /internal/ai/ticket/verify` 问不到）改成**降级**——改前真调是 `503 + code:50300`（前端只渲染一句通用「AI 服务异常（503）」，`mall-app-web/src/apis/ai.ts` 现证），改后是 `200 + X-AI-Fallback: true + delta + done(finishReason=fallback)`。两条理由：① FA0 冻结契约（`原 AI 能力设计 04` §6 错误判别行）里没有 50300 这一档，而 200+fallback 是 B-F6 的一等公民；② A1 验收原文就是「下游不可用 ⇒ HTTP 200，不是 500」。原义「**不许**把部署断伪装成票过期（401）」不变；运维面靠 mall-ai 侧一条带 traceId 的 WARNING 留痕。

🔴 换票口未登录是**另一档**：经网关与直连都回 **HTTP 200 + body `code:401`**「暂未登录或token已经过期」——全站会员口同形（T-40；`docs/security-review.md:282` 现证「网关侧与业务侧同形」）。**不是**真 HTTP 401；真 401 只出现在 `/mall-ai/**`（B-F2）与 `/internal/**`（D41）。

🔴 **2026-10-06 批205 补：图内未捕异常不再是 500**。`/chat/stream` 的 `cs_graph.ainvoke` 与计划消化段整体兜成
既有降级形状（200 + `X-AI-Fallback: true` + `delta(话术)` + `done(finishReason=fallback)`）——对前端是**零新增形状**
（fallback 一等公民），运维面靠 ERROR 日志 + trace metadata `finishReason=graph-error` 分辨"图坏了"与"通道断了"。
⛔ 未接全局 catch-all：404/405/400 语义仍归框架（与 Java 侧 `GlobalExceptionHandler` 同一条裁决）。判据 `tests/test_graph_fallback.py`。

## 4. 网关路由与白名单（`原 AI 前端设计 04a` §8.1 [待验 4] 的读数，批66 已取）

- 路由：`id: mall-ai`、静态 `uri: http://127.0.0.1:8000`、`Path=/mall-ai/**`、`StripPrefix=1`、`metadata.response-timeout: 60000`（B-F4 / B-F5）。🔴 必须是静态 uri——nacos-sdk-python 只读配置、不注册服务（D43），`lb://mall-ai` 永远解析不到实例。
- 白名单 `secure.ignore.urls` **不含** `/mall-ai/**`，而 `SaTokenConfig.setAuth` 也只对 `/mall-portal/**`、`/mall-admin/**`、`/mall-search|mall-demo/**` 显式校验 ⇒ 实测（批66）：**只带 `X-AI-Ticket` 经网关 = 放行**（答话方是 mall-ai 不是网关；`.qoder-tmp/b66-e2e2.out` 的 J4 格）。
- ⇒ 双头同发里**承重头是 `X-AI-Ticket`**；`Authorization` 只在换票那一步（`/mall-portal/**` 白名单外、走网关鉴权）承重。

## 5. 配置与运行

- Nacos dataId `mall-ai-dev.yaml`（DEFAULT_GROUP）五键：`mall.ai.llm.{base-url,model,api-key}`、`mall.ai.internal.token`（与 portal/admin 同值，D41）、`mall.ai.portal.base-url`（**LLM 基址按 2026-12-11 用户令 = `https://opencode.ai/zen/go/v1` / `deepseek-v4.1-flash`（OpenCode Go Chat）；旧 StepFun/ARK 作废**，见文首）。缺任一键 ⇒ fail-loud 起不来（`app/config.py` 的 `REQUIRED_KEYS`，刻意不给默认值）；仓库脱敏副本在 `config/ai/mall-ai-dev.yaml`。
- 🔴 **批236 · T-46（2026-10-08）把上面那条的来源切成两半**：`mall.ai.llm.api-key`、`mall.ai.internal.token`、`mall.ai.langfuse.secret-key` 三键的值**不再进 dataId**，改环境变量注入 —— `MALL_AI_LLM_API_KEY` / `MALL_AI_INTERNAL_TOKEN` / `MALL_AI_LANGFUSE_SECRET_KEY`（`app/config.py` 的 `ENV_KEY_SOURCE`；Python 侧不吃 Jasypt ⇒ 甲案的 Python 半支就是这一条：⛔ 不引 `python-jasypt` 之类非标库、⛔ 不给默认值）。前两把仍必填（缺 ⇒ 起不来）；`MALL_AI_LANGFUSE_SECRET_KEY` 缺 ⇒ **只关观测面**（批132 乙案「三键不齐服务照常」那一格不许回归）。反向守卫：这三键在 dataId 里**再出现即拒绝启动**（防有人把明文发回去）。现值读数逐项不变：`apiKeyLength=65`、`internalTokenLength=64`、`langfuseKeysSet=Y`、`ticketSecretSet=Y`（2026-10-08 01:3x 实跑 `GET :8000/health`；该 dataId md5 `fafb7a97`→`4f010d04`，发布后延迟 30 s 回读逐字节相等）。🔴 **续推轮（同一天 02:0x）把第四把也收了进来**：`mall.ai.ticket.secret` ⇒ 环境变量 `MALL_AI_TICKET_SECRET`（dataId 784→693 字节，现读 `ticket`/`secret` 零命中）。它**仍是可选**（缺 ⇒ `ticketSecretSet=N`、票回源问 Java、服务照常起 —— 批70 那条降级路不许被改成启动失败），换的只是通道；两向判据 = `test_ticket_secret_channel_changed_but_not_its_nature`，反向守卫的第四发 = 参数化那组。⇒ 现在 dataId 里剩的敏感形态只有 `langfuse.host/public-key`（host 与关联 id，非机密）。
- 🆕 **2026-11-02 代码侧收尾新增两个可选键**（同样只进 `OPTIONAL_KEYS`，缺省不影响启动）：`mall.ai.llm.temperature`（缺省 `None` = 不下发采样温度；评测复现时配 `0`）与 `mall.ops.diagnosis.deterministic-dispatch`（缺省 `true`；场景已解析时按“必派域 + strict 假设必需证据所在域”确定性派单，省掉协调器的一次模型调用；补查轮仍走模型请求）。另：诊断 `load_incident` 会从 detector 证据快照映射 `seckill_goods_id`/`apply_id`/`sku_id`（`ops_incident` 表没有这三列），`apply_id`/`sku_id` 已进调查员提示词的 incident 白名单；`points_history` 改读 `ums_integration_change_history`（不再复制快照查询）。
- 🆕 **2026-11-08 新增可选键 `mall.ai.llm.protocol`（`openai`｜`anthropic`，缺省 `openai` 存量零改动）**：选 `anthropic` 时 `app/llm.py` 走 Anthropic 兼容端点的 `POST {base}/v1/messages` 流式形（Volcano Ark `…/api/coding` 等；该端点对 `chat/completions` 形回 404，只说 Anthropic 协议）。三处协议形状差异在 `_stream_anthropic` 内抹平、调用方无感：系统提示词挪顶层 `system` 字段；usage 映射回 `prompt/completion/total_tokens` 三键（🔴 真端点探针现证：Ark 的 `message_start` 里 `input_tokens` 是占位 0、真值随 `message_delta.usage` 到，非零时覆盖，否则成本记账漏算整个输入侧）；截断原因映射回 `finish_reason`（`max_tokens`→`length`）。该通路无 SDK 自动重试（429/5xx 直接走调用方降级路径，同 `max_retries=0` 档理由）。真端点冒烟：正文 `'通了'`、`finish_reason=stop`（2026-11-08，探针 `.qoder-tmp/ark_smoke.py`）；⚠️ 思考型输出吃 `max_tokens` 预算与 step-3.5-flash 同款（32 上限时正文为空、512 时完整）。契约测试 `tests/test_llm_anthropic.py` 9 条 + 存量回归全绿，全量 pytest **1105 passed / 33 skipped**。
- 🔴 **批70 起另有两个「可选键」**（`app/config.py` 的 `OPTIONAL_KEYS`，**刻意不进必填**：批66 已现证「配齐五键 ⇒ 服务起得来」，改成必填会让那格回归）：`mall.ai.search.base-url`（mall-search 基址，缺 ⇒ `java_client` 的两个 ES 只读口走 FULL 降级）与 `mall.ai.ticket.secret`（自签票密钥，缺 ⇒ 票仍走批66 的回源校验）；🆕 A2.1 起另有 `mall.ai.admin.base-url`（faq 面的源口基址，缺 ⇒ **faq 面跳过、商品面照常**）。✅ **2026-09-29 已发布并回读**：`search.base-url = http://127.0.0.1:8081`、`ticket.secret` 64 字节（值零落盘：只在发布进程内存里生成，仓库/日志/快照三处都不留；回读只打长度与 md5 前 6）；五枚旧键逐值不变、延后 18 s 回读 `READBACK MATCH`。
- 🔴 **检索腿的运行时依赖：本机 ollama**（2026-09-30 现证）。A2.1 的混合检索有两路 —— BM25（ES）与 **kNN（要 query 的 embedding）**；
  embedding 打 `mall.ai.es.ollama-base-url`（现值 `127.0.0.1:11434`）的 `/api/embeddings`、模型 `bge-m3:latest`（1024 维）。
  ⛔ **它没起 ⇒ 政策题一律回「帮助中心没找到」**（`/retrieval/search` 回 `{fallback:true, hits:[], reason:"search-unavailable"}`）——
  ✅ **自批80-5 起这两种失败已能分辨**：**通道类**（`no-search` / `search-unavailable`）⇒ 单独话术「帮助中心的检索通道暂时不可用…」
  + `degraded`（对外 `200 + X-AI-Fallback: true`，`finishReason=policy-channel-unavailable`）；
  **确实没有**（`no-hit` / `no-evidence`）⇒ 原「没有找到对应说明」话术、**不标降级**。
  ⚠️ 量这条判据要挑 **cache-miss** 的输入 —— 命中检索 TTL 缓存时通道故障会被**掩盖**。起法见 [runbook §1 ③.5](../operations/runbook.md)。
- 🔴 **政策答案取的是 FAQ 的整行**（批80-6）：faq 向量索引按 **chunk** 存（同一条 FAQ 被切成数片），
  所以检索命中后还要拿 **`GET /internal/help/faq`**（admin 内部只读口）的**整行正文**作答 ——
  否则用户只拿到三分之一（实测那条 161 字被切成 3 片，改前答复 78 字）。`textSource` 会标 `row` / `chunk`（退回片段时是 `chunk` + 一条 WARNING）。
  ⚠️ **Nacos 的 YAML 允许重复键、后者胜、不报错** —— 本批就撞上一次：`admin.base-url` 写了两行，
  第二行指到 `:8011`（一个**非 HTTP** 服务）⇒ 整条取整行的路**静默降级**成片段。改配置后**必须回读并按行核对**，⛔ 别只看发布返回 `true`。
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

## 7. 批70 加出来的面（A1 剩余基础件 · 2026-09-29）

**只读通道 `app/java_client.py` —— 5 个接口（开工先现查路由表，全部已存在且都在网关匿名白名单）**：

| # | 方法 | 路径 | 出处 |
|---|---|---|---|
| 1 | GET | `/product/search`（keyword/brandId/productCategoryId/pageNum/pageSize/sort/minPrice/maxPrice） | `PmsPortalProductController:44` |
| 2 | GET | `/product/categoryTreeList` | 同上 `:60` |
| 3 | GET | `/product/detail/{id}` | 同上 `:68` |
| 4 | GET | `/esProduct/search` | `EsProductController:55` |
| 5 | GET | `/esProduct/recommend/{id}` | 同上 `:92` |

每个出站调用：**显式 `httpx.Timeout(5.0, connect=2.0)`** + **tenacity 3 次指数退避重试**（🔴 批116 起只重试**传输类**错误 —— 4xx 是确定性结论、重打改变不了它；`resp.json()` 的解析失败也收敛成 `PARTIAL(non-json)`，⛔ 不抛给调用方；**业务码非 200 时 `detail` 形如 `code=<码>:<服务端 message>`** —— 批309 起补，旧形状只写 `code=404`，会把「参数被入参守卫拒」与「服务坏了」压成同一个读数（入参守卫的可执行信息全在 message 里，如 `pageSize 必须在 1~100 之间`））；fallback 三档按"谁坏了"分 —— `NONE`（成功）/ `PARTIAL`（单工具重试耗尽 ⇒ 调用方跳过它、整链继续）/ `FULL`（通道级：没配 base-url ⇒ 整链降级，变成 `X-AI-Fallback: true` + `done.finishReason=fallback`）。httpx 客户端由 `app.state` 注入，**请求内不许现建现关**（`tests/test_no_adhoc_http_client.py` 会扫）。

🔴 **A4 卡片不再固定回源第 3 条那条口**（2026-10-01，批84）：`ai_product_vector` 的文档现已带 `price`/`pic`
（源 = `pms` 索引的同名列，`jobs/embedding_job.py` 落进 doc；存量文档由同一趟作业**就地 `_update` 补齐**
—— 只补这两个字段、**不重算向量**，所以不花 embedding 的钱）。A4 用 `search_texts(..., meta_fields=CARD_FIELDS)`
把它们随命中带回，常规路径**零 `/product/detail`**；索引里没有这几列时（存量文档 / 别的语料面）才退回 `/product/detail/{id}`。
真读数（含"零回源"的阳性对照）见 `logs/2026-10-01-批84-A4卡片免回源-向量索引补pic与price.md`。

**安全四件 `app/security/`**：`ai_ticket`（自签短期 JWT，HS256，claims = `sub/sid/scope/iat/exp/jti`；验签失败/过期分别收敛成 `bad-signature`/`expired`）、`auth`（scope 门 + 审计留痕）、`redact`（出站帧脱敏名单 + 泄漏检测器）、`prompt_boundary`（用户输入包 `<user_data>` 并**转义尖括号**）。

**新的错误判别（第 4 条）**：票的 `scope` 不含 `chat` ⇒ **HTTP 403 + `code:40301`**（**不是** 401 —— 401 在这条通道已被 B-F2 锁死成"重换票"，而 scope 不足重换也换不来权限）。

**State 与 checkpoint**：`app/state.py` 是**唯一一套** `MallState`（含交接三字段 `pending_topic`/`hop_count`/`agent_path`，🔴 画像不进 State）；`app/checkpoint.py` 固定 **SQLite**（`AsyncSqliteSaver`），⛔ **禁用 RedisSaver**（与 Sa-Token 同库 ⇒ 一次误 FLUSHDB 双杀）。

🔴 **`configurable` 的落盘边界（批258 实测，别按直觉用）**：运行期 `configurable` 里的**复合值**（`sink` 那个 dict、`scopes` 那个 tuple）实测**不进** checkpoint；但**标量值**（str/int/bool）会被这版 LangGraph 连着 `source/step/parents` 一起写进 **metadata**——blob 里实测到 `{"source": "loop", "step": 1, "parents": {}, "slot_answer": "…"}`。⇒ 「走 configurable 就不落盘」这句话**只对复合值成立**；要传一个不进快照的值，搭 `sink` 那趟车（判据 `test_resume_value_never_reaches_the_snapshot` 钉它，带 SQLite WAL 的阳性对照——只读主文件会假绿）。

**checkpoint 保留期（批256）**：`app/retention.py` 按「该 thread 最新一轮的 ts」判过期，过期就整体删。
缺省 **30 天 / 一天最多真扫一次**（`mall.ai.checkpoint.retention-days`，**0 = 关闭**；`...sweep-interval-seconds` 缺省 86400）。
落点是 `/chat/stream` 流结束的 `finally` + 启动那一声 ⇒ ⛔ 不占用户那一轮的帧序与首字延迟；未到间隔时只是一次浮点比较。
🔴 两条实现形状由一手探针决定（`mall-ai/.qoder-tmp/w2-probe-schema.py`，别照猜改）：这版只有 `checkpoints` + `writes`
**两张**表（`adelete_thread` 一次清两张），且 `checkpoint` 那一列是 **msgpack 二进制不是 JSON**
（`json_extract(...,'$.ts')` 三条 SQL 全 `FAIL malformed JSON`）⇒ ⛔ 不许写 SQL 侧取时间戳，必须走 `aget_tuple()`。
读不出 ts 的 thread **一律不删**、只进报告与日志（把「解析失败」演成「这轮过期」就是无声删数据）。
为什么要这一件：快照里存着 `user_text` 与 `grounding.text`（渲染后的订单事实：单号/实付/收发货时间，`app/state.py:38-40`）
—— 画像不入快照那条红线守住了，订单事实与用户原话没有；本机文件可接受，进共享库就是无界 PII 存储。
**保留期的现网读数与一条语义边界（批260 补，真数据副本上跑的）**：现网那份库 = 2,998,272 B / `checkpoints` 675 行 /
`writes` 2441 行 / **53 个线程**，按「每线程最新一轮的 ts」算龄最老才 10 天 ⇒ `days=30` 今天 **deleted=0**（「已交付」≠「在瘦身」）。
喂 `days=1` 那一档 ⇒ **deleted=53**、抽查被删线程两张表都查不到、`aget_tuple` 回 `None`，复跑幂等 ⇒ 官方
`adelete_thread` 在真 msgpack 上成立（探针 `.qoder-tmp/w260-retention-realpurge.py` 只在副本上跑，原件 sha256 复证未变）。
🔴 **但删行不缩文件**：扫完 `page_count` 仍 732、`freelist_count` 由 0 涨到 727，文件字节数一分不少 ⇒ 保留期买到的是
「PII 留存时间有界」与「文件不再按轮次单调增长（页被复用，尺寸停在历史高水位）」，⛔ **不是**「磁盘占用会降」；
要降得 `VACUUM`，而本仓刻意不做（`app/retention.py` 抬头那条「零 VACUUM」是设计）。
⚪ 顺带一条以前没登记的形状：被删线程里有 `-1:` / `-3:` 前缀 ⇒ **运营票的会话同样落在这份快照里**，从今天起一起受保留期覆盖。
「一天那一次真扫落在某个请求尾巴上」的代价现在有数了（同一份真数据副本、同一条 `maybe_run` 路径）：53 个线程的**纯读扫**（`days=30`，删 0）= **21.7 ms**（0.34 ms/线程）；真删那一档（`days=1`，53 个线程两张表一起清）= **92.7 ms**（1.75 ms/线程）；未到间隔的那一次 = **0.004 ms**（一次浮点比较 ⇒ `skipped=not-due`）。⇒ 线性外推：线程数到 5,000 时纯读扫约 1.7 s、真删约 8.8 s —— 那时 `retention.py` 抬头写的「上万要改扫描方式」就该动手了，⛔ 现在不加"分片扫描"的开关。探针 `.qoder-tmp/w260-sweep-cost.py`（只在副本上跑，原件 sha256 复证未变）。
prod 档（Postgres）仍未做、也仍未被需要：见 `docs/operations/dba-execution-package-ai-checkpoint-postgres.md`（⚪ 未执行）与 D86。

**探针④ 一手读数（langgraph interrupt 的重放行为）**：同一 thread 有未消费 interrupt 时，**不带 `resume` 再 invoke ⇒ 节点被重放、产生一个新的 `interrupt.id`，而 `hop_count` 仍是 0**（节点的 return 在 resume 之后才提交）；只有带 `Command(resume=...)` 才走完。⇒ A4 的追问**不能靠"再调一次"推进**，`ask` 帧的 `retryCount` 也不能指望节点自身累积（interrupt 期间它的状态没落盘）。读数：`A interrupts=1 hop=0` / `B interrupts=1 hop=0 但 interrupt.id 由 6d28f6… 变 d14fab…` / `C interrupts=0 hop=1`。

**判据现状（批70，2026-09-29 终态）**：①②③④ ✅（单测 + 三发变异各有牙）、⑦ ✅（源码扫描 + 阳性对照）、⑧ ✅（SQLite 往返 + RedisSaver grep + 探针④）、**⑤ ✅**（五口真调：`product_search`(华为,total=1) / `categoryTreeList`(6 类) / `product_detail(26)` / `es_search`(小米,total=6) / `es_recommend(26,total=8)，全为 http 200 + body `code:200`；对照：不存在 id 的 `product_detail` ⇒ **HTTP 500**、`es_recommend` ⇒ `code:200 total=0`）、**⑥ ✅**（Java 通道断 ⇒ 200 + `X-AI-Fallback: true` + `done(finishReason=fallback)`；改前 503 + `code:50300`）。详解与读数：`logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`。

🔴 **判据⑤ 真调顺带抓出的三处形状差**（登记，不改变本批三件的范围）：
1. **`/esProduct/search` 的 `pageNum` 是 0 基**（`EsProductController:57` 直传 `PageRequest.of(pageNum,…)`），而 T-29 守卫要求**显式** pageNum ≥ 1 ⇒ 「第一页」只能**不带该参数**发（控制器默认 0）。批70 第一半的 `JavaClient.es_search` 发的是 `pageNum=1`（其实取到第 2 页，真调回 `total=2 / list=[]`）⇒ **本批已修**（1 基收口：1 ⇒ 省参、n≥2 ⇒ 发 n−1）+ 新增单测一条；门禁不涉 Java。
2. 🔴 **H5 关键词搜索第一页当前会被守卫拒**（🟡 合成结论：前端源码 `mall-app-web/src/apis/product.ts:47` 第一页实发 `pageNum = page-1 = 0`，而本批实测显式 0 ⇒ `code:404 pageNum 必须从 1 开始`、省参 ⇒ 6 条；两半都带实例身份，未起 H5 做端到端）。修法要两端同批（把 ES 口收成 1 基 + 前端去掉 −1），已登记队列 hint，**不在批70 范围**。
3. **`/product/detail/{不存在 id}` 是 HTTP 500**（Boot 原生错误体，无 `code` 字段），不是卡/交接件里写的「200 + 业务 code:404」——源码级根因 `PmsPortalProductServiceImpl:107` 对 `product == null` 调 `getBrandId()`；`JavaClient` 侧按 `PARTIAL` 降级不抛（真调读数同上）。

## 8. 检索归一层与客户端 RRF（批71 第二段 · 2026-09-29 17:2x~17:5x 落码）

落点 `mall-ai/app/retrieval/`（三枚文件，纯离线、零网络）：

| 文件 | 职责 | 边界（明文，不是缺陷） |
|---|---|---|
| `normalize.py` | §6.5 ④ 的规则化归一：全半角（NFKC）与大小写折叠、价格表达式抽成 `price_min/price_max`、类目词表 alias→canonical、停用短语与词块首尾语气词剥离 | 价格只解**带方向**的写法（以内/以下/之内/以上/≤/≥/不超过/至少/区间/预算 X），`500 左右` 不解释；中文数字只解规范写法（`三百`、`一千二百`、`5百`、`2万`），口语省略式 `一千二` 会解成 1002；两字词块不剥语气词（`目的` 保住），代价是词中的 `的` 留在 key 里 |
| `fusion.py` | 客户端 RRF：`score = Σ 1/(k+rank)`，rank 从 1 起，**同分按 doc_id 升序裁定** | k 由调用方传（默认 60），真接检索时从配置读并打日志（§6.5 ⑤-2） |
| `cache.py` | 进程内 TTL 缓存，默认 600 s；键**只吃 `NormalizedQuery.cache_key()`** | ⛔ 不引 Redis：检索结果可从 ES 重算，连"表是真相"那条 D43 口径都不涉及；`fill` 抛异常时不写缓存（免得把故障钉住 10 分钟） |

🔴 **缓存键的承重**：`cache_key()` 是 `sha1(canonical)`，`canonical` = `归一后文本 | 类目 | price_min | price_max`。
退回 `sha1(原始 query)` 会让「500 以内的耳机」与「≤五百的耳麦」打不中同一项，归一就白做 —— 变异 M1 现证这一退回会红 4 条判据。

🔴 **别名表（`mall.ai.retrieval.lexicon`）的操作契约**（批72-补5 补记：此前只散在 09-29 的 `logs/` 里，`docs` 这层没有）：
- **只在 Nacos 配**，代码里 ⛔ 不硬编码。`app/config.py` 用 `_lexicon_or` 解析：非 `alias: canonical` 映射（列表 / 含空值）⇒ `ConfigError` 起不来；**缺省 = 空表 = 能力降级**（不是启动失败），⛔ 不进 `REQUIRED_KEYS`。
- **两条取材规矩**：① canonical 必须是**真类目名**（发布前用类目树守卫核，防"编类目"）；② alias 词面必须是**真实写法**（能在 `pms_product.name` 找到影子）。内容性质 = **代定待业务复核** ⇒ 复核不过就整片替换 Nacos 那几行，**代码零改动**。
- 🔴 **两条分工（弄反即把字面召回打掉）**：**字面词**（被抽走的 alias / 类目词面）进 BM25 检索式；**规范词**（canonical）**只**进缓存键。判据：`test_alias_path_pins_surface_to_bm25_and_canonical_to_cache_key`（别名路径 · 批72-补5 补）+ `test_category_with_latin_letters_still_splits_after_case_folding`（类目路径）。
- **现库读数**（2026-10-01 20:4x，只读 Nacos）：dev 的 `mall-ai-dev.yaml` 含 7 条映射 —— `智能手机|移动电话|手机 → 手机通讯`、`笔记本电脑 → 笔记本`、`平板 → 平板电脑`、`短袖T恤|短袖 → T恤`；⛔ 不含「耳机」一族（类目树无该节点、库里无该商品 ⇒ 收了就是编造）。🔴 真值以 Nacos 现值为准，本行只是某时刻的读数。
- **复证读数**（2026-10-10 11:0x，同一条只读 GET）：dev 的 `mall-ai-dev.yaml` 仍是上面那 **7 条**、逐字未变 ⇒ 九天没动过。战役简报里「`lexicon` 近乎空表」这句**形状错、效果侧方向对**：同一份 999 条查询上 7 条表的同义变体族归并率 = **0.0729**（空表 0.0000、补全到 35 行的纸面提案 0.9544）。⚠️ 那 28 行增量词面只在合成语料里有影子 ⇒ 按上一条规矩② 属**基准侧提案**，⛔ 不许直接抄进生产 Nacos；三栏口径与代价栏读数见 `docs/testing.md` §84。
- 🔴 **平局必须是确定的**（批265 · Wave A / A3）：词表按「长度降序」消费重合段，旧写法 `sorted(folded, key=len, reverse=True)` 是**稳定**排序 ⇒ 平局保持 `set(lexicon) | set(categories)` 的插入序，而字符串集合的迭代序随 `PYTHONHASHSEED` 变 ⇒ 同长度的两个重叠词面（别名 `智能手机`↔`手机通讯` 与类目 `手机配件`）谁先吃重合段**随进程翻转**：`智能手机配件 无线` 现证 seed 0/1/2/42 出 `无线 配件|手机通讯||`、seed 3/7/11 出 `无线 智能|手机配件||` ⇒ 缓存键与 BM25 检索式一起随重启漂移。改 = 次级键取折叠串本身 `(-len, k)`，⛔ 不是给某张表选边。判据 `test_overlapping_same_length_terms_do_not_drift_across_processes`（起子进程按 6 个 seed 跑）。

🔴 **为什么融合在客户端**：本仓云机那枚 ES 8.12.0 **没有服务端 `retriever`**（批71 探针⑤：`retriever.rrf` 与只含 `standard` 的形状同报 `Unknown key for a START_OBJECT in [retriever]`，同索引普通 `query` 回 200 作阳性对照）⇒ BM25 与 kNN 各发一次独立请求，融合在这层做。详见 `docs/api/search.md` §3 与 `logs/2026-09-29-批71-第一段-分工翻面落档与探针⑤结案.md`。

**热路径零 LLM 的证据分两半，别混**：本批只交付了**源码级**那一半（`app/retrieval/` 整包 AST 扫描 `httpx`/`openai`/`AsyncClient`/`app.llm` = 0 命中，且同一条扫描器在 `app/` 上有非空命中作阳性对照）；🟡 **运行时那半（热路径零 generation span）要等批69 Langfuse 才量得到**，现在不许称已实测。

**读数**：`mall-ai` pytest **79 passed / 2.21 s**（基线 49 ⇒ +30）；变异 5 发（M1 缓存键退回原始 query ⇒ 红 4、M2 摘价格抽取 ⇒ 红 15、M3 摘两字词保护 ⇒ 红 1、M4 摘同分裁定 ⇒ 红 1、M5 归一层引 httpx ⇒ 红 1），逐字节还原后复跑仍 79。取证 `logs/2026-09-29-批71-第二段-A2.3归一层与客户端RRF.md`。

## 9. AI 洞察 `POST /retrieval/insight`（FA3 · 2026-09-29 落码并实测）

搜索页那句「AI 洞察」的生成口。**独立端点**，⛔ 不并进 `/retrieval/search` —— 检索链路必须零 generation
（判据⑤-1 与 §6.5 ④ 的 D 定稿）：洞察是自己的 span、自己的超时、自己的降级，坏了不影响结果列表。

- **入参**：`{query(1..200), corpus(product|faq|comment), hits:[{name, price?}]}`。`hits` 是**调用方已经渲染的那批结果**
  （条数上限 10、单条名称截 100 字）；这一跳不再检索一次（省一次 embedding + ES，且洞察描述的就是屏幕上那份清单）。
- **出参**：`{text, generated, reason, traceId, corpus, hitsUsed}`。`generated` 是关键位：
  `true` = 模型真生成的；`false` = 固定话术（含「证据不足」与「降级」两档，靠 `reason` 分）。
- `reason` 取值：`no-evidence`（命中 0 条，**或**命中但词面重叠证据不足）/ `ticket-channel-unreachable` / `model-<异常类名>`（例：`model-RateLimitError`）。

三条口径（每条都有机器可验的形状，`mall-ai/tests/test_insight.py` + `test_llm_retry_policy.py`）：

| # | 口径 | 形状 |
|---|---|---|
| 1 | 🔴 **证据不足不编**（判据⑤-6 · **D75 裁决二改判版**） | `hits` 为空（或无一条有名字），**或**查询与任一候选名之间**无 CJK 2-gram 重叠** ⇒ 200 + 固定话术 + `generated=false/reason=no-evidence`，**一次 LLM 都不发**。⚠️ 这一档**不带** `X-AI-Fallback` —— 它不是降级，是「按设计不生成」（前端两种显示就此分开）。⚠️ 查询里**没有中文**时这条规则判不了重叠 ⇒ **不据此拦**（否则纯英文查询会被静默判成"证据不足"） |
| 2 | 🔴 **模型不可用 ⇒ 降级**（D73 那格「云端 429」的落点） | 429 / 超时（默认 8 s）/ 5xx / **空 content** ⇒ 200 + `X-AI-Fallback: true` + 固定话术 + `reason` 带异常类名，⛔ 不是 5xx |
| 3 | **prompt 边界** | 查询与商品名都是调用方给的内容 ⇒ 一律进 `<user_data>`（尖括号已转义）；清单**条数与长度都封顶**（不封顶 = 把 prompt 预算交给调用方） |
| 4 | 🔴 **快失败：429 只往上打 1 发**（D75 裁决一，2026-09-30 执行） | 这一跳用的是 `app.state.llm_no_retry`（`max_retries=0`）⇒ 429 就是 1 发，立刻走第 2 行那条降级。⛔ **chat 流式那一路仍是 SDK 默认重试**（用户盯屏的路径一遇 429 就断比多打两枪更坏）。判据数的是 **transport 上收到几发**（默认 3 / 快失败 1），⛔ 不拿"返回得快"当证据 |

**一手读数（2026-09-29 21:3x~21:4x）**

| 格 | 读数 |
|---|---|
| 真云端一发（`hits`=3 条真商品） | `generated=true`、`text` = 「这批商品均为小米品牌数码消费产品，涵盖手机、电视两类品类。」、`usage` = prompt 225 / completion 140 / total **365** |
| 空清单 | `generated=false/reason=no-evidence` + 固定话术；mall-ai 日志里**只有 1 次** `POST https://api.stepfun.com/v1/chat/completions`（那是上面那一发的）⇒ **这一格真的零上游调用** |
| **真 HTTP 429** over the wire（本地桩回 429 + 真 openai SDK + 真 `LlmStream`） | `InsightUnavailable(RateLimitError)` ⇒ 端点收敛成 200 + `X-AI-Fallback: true` + 固定话术；🔴 **阳性对照**：同一桩切 200 就正常生成 |
| pytest | **125 → 139**（+14）；六发变异逐发有牙、逐字节还原后复跑 14/14 绿 |

⚠️ ****调用方与路由（H5 搜索页，2026-09-29 端到端实测）**：`mall-app-web/src/pages/product/list.vue` 只在
**「有关键词 + 默认排序（综合）+ 拿得到票」**时才走 AI 路径（先 `GET /mall-search/aiSearch`，成功且非回落才接着 `POST /retrieval/insight`）；
其余情况（匿名 / 显式选了销量·价格排序 / 纯分类浏览）仍走原路，**AI 元素一个都不出现**。三条理由都是实测逼出来的：
① `/aiSearch` **不支持 `sort`**（拿它会让排序按钮失灵）；② 匿名时 `/aiSearch` 只回 BM25 回落且**不带 `highlightName`** ⇒ 白丢高亮；
③ 换票口未登录会回 `code:401`，而 `utils/http.ts` 的 401 分支是 `memberLogout()+跳登录页` ⇒ 搜索页必须先看本地 token 再决定换不换票。

| 端到端格（真浏览器 + 真四件：:5174/:8201/:8081/:8000） | 读数 |
|---|---|
| 会员 + mall-ai 在 | `/member/ai/ticket` 200 → `/aiSearch` 200（`fallback=false`，5 条）→ `/retrieval/insight` 200 ⇒ 页面画出「AI 洞察 这批均为小米品牌旗下的消费类数码产品，涵盖电视、手机、笔记本电脑等品类。」 |
| **停掉 mall-ai** | `/aiSearch` 回落 ⇒ 页面显示「AI 检索暂不可用，已按普通搜索展示」（降级样式），**商品列表照常 6 件**（判据⑥：上/洞察坏了不拖累列表） |
| 匿名（清掉 token） | **不换票、不调 `/aiSearch`**、无 `.ai-insight` 元素，走 `/esProduct/search` 且列表照常（对照格） |
| 洞察生成失败那一次（真出现） | 页面显示固定话术「AI 洞察现在不可用，先看下面的搜索结果。」+ 降级样式 |

⚠️ **两条要记住的实况**：
0. 🔴 **`max-tokens` 默认值是端到端现证改的：200 → 800**。200 那一档在**真商品清单**上被 `step-3.5-flash` 的推理吃光
   ⇒ 静默回空 `content` ⇒ 判降级（页面因此显示「AI 洞察现在不可用」）。同族读数：一次 `completion=140` 够、另一次不够。
   ⚠️ 它是**上限**不是花销（只对真生成的 token 计费），调大只是把「静默回空」换成「说得长一点」。
   另外把 `AiSearchService` 的降级日志从「只记最外层类名」改成「最外层 + 根因类名 + 一行消息」——
   改前只印 `RestClientException`，一线现场分不出「连不上/读超时/连接被重置」；改后同一格打出
   `ResourceAccessException/ConnectException: Connection refused: getsockopt`。
0. 🔴 **`max-tokens` 默认值由端到端现证改掉：200 → 800**。200 那一档在**真商品清单**上被 `step-3.5-flash` 的推理吃光 ⇒ 静默回空 `content` ⇒ 判降级（页面因此显示「AI 洞察现在不可用」）。同族读数：一次 `completion=140` 够、另一次不够。⚠️ 它是**上限**不是花销（只对真生成的 token 计费）。另外把 `AiSearchService` 的降级日志从「只记最外层类名」改成「最外层 + 根因类名 + 一行消息」——改前只印 `RestClientException`，一线现场分不出「连不上/读超时/连接被重置」；改后同一格打出 `ResourceAccessException/ConnectException: Connection refused: getsockopt`。
1. 🔴 **openai SDK 对 429 默认自动重试 ⇒ 上游看到 3 次请求**（探针实测：一次 `write()` 触发 3 次 `POST /v1/chat/completions`）。
   即「一次用户可见的 429」在账单与对方限流计数上算 **3 次**；要 fail-fast 得把客户端的 `max_retries` 调 0（**未改**：
   它是 chat 与 insight 共用的客户端，改它同时改变对话通道的语义 ⇒ 属单独决策）。
2. 🟠 **判据⑤-6 的「top-1 分数低于阈值」这一半没有承载体**：`hits` 里的 `score` 是 **RRF 融合分**（`Σ 1/(k+rank)`，名次导出来的量），
   **不是相似度**，拿它当阈值没有语义；真要做需要检索层把 kNN/BM25 的原始分带出来，且得先有**可标定**的语料
   （现库已上架商品 20 条，任何阈值都是拍的）⇒ 本轮只做「命中 0 条」这一半，阈值那半登记为**卡与实况冲突**，见 `原任务卡 08` FA3 卡。


## 10. 评价智能分析 `POST /analysis/comment`（A5 · 2026-09-29 22:4x 落码并实测 · 第一片）

把一条评价正文交给模型，产出**结构化且有界**的结论。调用方是 mall-portal 的提交触发器（服务间），⛔ 不是浏览器。

- **鉴权**：`X-Mall-Internal-Token`（D41 同一枚）。🔴 这是 mall-ai **第一个入站内部口**（此前内部凭据只用于它**出向**回源问票）——
  评价分析会花钱，不能由会员直接驱动 ⇒ 缺/错凭据一律 **真 HTTP 401**（`{"code":401,"message":"缺少内部凭据"}`，不回显凭据值）。🔴 **批342 起**四处内部口 + rerank 侧车的比对统一为恒时 `hmac.compare_digest`（fail-closed；见 `docs/decisions.md` D41 批342 注记）。
- **入参**：`{commentId(>0), productId?, productName?(≤200), content(1..500), star?(1..5)}`
- **出参**：`{analyzed, sentiment, quality, aspects[{aspect,polarity}], keywords[], model, reason, commentId, traceId}`
- 🔴 **三条口径**（每条都有机器可验的形状，`mall-ai/tests/test_comment_analysis.py` 14 条）：

| # | 口径 | 形状 |
|---|---|---|
| 1 | **不编** | `keywords` 每一项必须**在原文里逐字出现**（否则丢弃）；`aspect` 必须落在**白名单**（`ASPECTS`，10 项，代定待业务复核 —— 聚合表按 aspect 分组，自由抽取会把聚合面撑爆）；`sentiment` 必须是三值之一 |
| 2 | **没分析成 ≠ 中性** | 解析不出合规结构（无 JSON / 非对象 / sentiment 不在取值面 / quality 非数）一律 200 + `analyzed=false` + `reason`，⛔ 不拿默认值顶 |
| 3 | **一次调用 + 两个闸** | 单发 `max-tokens` 缺省 **1200**、单次等待缺省 12 s；模型不可用（429/超时/空 content）⇒ 200 + `X-AI-Fallback: true` + `analyzed=false`。🔴 **429 只往上打 1 发**（D75 裁决一，2026-09-30 执行）：这一跳用 `app.state.llm_no_retry`（`max_retries=0`），与洞察、L2 精排**同一枚**；⛔ chat 流式那一路仍是 SDK 默认 |

- `ai_quality` 语义：模型判的「这条评价有多少信息量」1~5（超界夹取）—— **代定**，与 aspect 白名单同一份「待业务复核」清单。

**一手读数（2026-09-29 22:49）**

| 格 | 读数 |
|---|---|
| 阳性对照：不带内部凭据 | **HTTP 401**、`{"code":401,"message":"缺少内部凭据"}`（零花费） |
| 真分析一条**活库评价**（id=6「端到端验收：做工与物流都符合描述」） | HTTP 200 / **6.0 s** / `analyzed=true`、`sentiment=positive`、`quality=4`、`aspects=[质量:positive, 物流:positive]`（全在白名单）、`keywords=[做工, 物流, 符合描述]` ⇒ **三个都在原文里逐字命中**、`model=step-3.5-flash` |
| 用量 | `prompt 229 / completion 521 / total 750` ⇒ 单发上限由 800 抬到 **1200**（结构化 JSON 比一句洞察长得多，800 只剩 279 余量、稍长的评价会撞上限 ⇒ 静默回空） |

### 10.1 第二片：提交后触发 + 回写六列 + 聚合（2026-09-29 23:3x 实测）

调用方是 **mall-portal 的 afterCommit 触发器**（`CommentAiService`，有界线程池）：评价提交照常返回，分析在提交之后跑。
🔴 本片按 **D53/D54 那条「afterCommit + 异步 HTTP」**落地，**不是**卡面写的 MQ（冲突已登记）。

| 格 | 读数 |
|---|---|
| 提交耗时（判据⑥） | **0.12 s / 0.08 s** ⇒ 不被分析拖住 |
| 回写（判据①） | 两条同商品评价都在 **40.2 s** 内写齐；`ai_sentiment` / `ai_aspects`（白名单内 JSON）/ `ai_keywords`（逐字来自原文）/ `ai_quality` / `ai_model=step-3.5-flash` / `ai_analyze_time` 全部有值 |
| 聚合（判据⑤） | `价格 1/1/2`、`包装 1/0/1`、`物流 1/1/2` ⇒ 每条评价各算一票（**采样数 2 不是 3/4** = 重算没退化成累加） |
| 降级（判据③） | 本批三次失败（422 / MyBatis / empty-generation）**都只记日志、六列保持 NULL**，没写脏数据 |
| 还原 | `pms_comment` 回 4 条、`pms_comment_ai_aspect` 回 **0 行**、六列非空 **0 行** |

⚠️ **四个当批修掉的缺陷**（都先红后修）：① `selectForAnalysis` 没起别名而 portal **不开**下划线转驼峰 ⇒ `productName=null` ⇒ mall-ai 入参是 `str` ⇒ **422**；
② DAO 的 `@Param("aspects")` 与 XML 的 `#{aspectsJson}` **名字不一致** ⇒ `MyBatisSystemException`（旧日志只记类名，白瞎一轮；现已改成记根因类名+消息）；
③ 分析**半数回空**：直接量原始流现证这个 prompt 让思考型模型推理 **3626~3807 字（≈2000 tokens）**、答案只要 ~200 字 ⇒ 单发上限 2000 → **4000**；
④ 并发两发被内层 12 s 判 `model-timeout` ⇒ 内层 30 → **45 s**、Java 读超时 20 → **50 s**（外层必须大于内层）。

⚠️ **（批75 当时口径，10-03 已全部翻面 —— 逐条见下面两段）**：~~判据④（重复分析同一条 = 覆盖不翻倍）只有按构造幂等，**要一个「重分析」口**才测得到；聚合的并发边界（同商品两条并发 ⇒ 期间可能偏小）；`pms_comment_ai_aspect` 还没有读口（FA4 面板要用）~~ ⇒ ✅ 三件分别由 **09-29 23:5x**（重分析口 + 读口）与 **10-03 批133**（并发边界，且原话「期间偏小、下次自动纠」被证否 = 永久偏低，见本节末结案段）交付。

🔴 **2026-09-29 23:5x 更新**：前两项与第三项中的「读口」**已交付**，见 §10.2；剩下的是聚合的**并发边界**（要按 `product_id` 串行化才彻底消掉，属设计取舍）。

✅ **2026-10-03 批133 结案：并发边界已修，而且它不是"设计取舍"，是缺陷**。原话「期间读到的计数可能偏小；下一次任意一条该商品评价被分析时会自动纠正」的**后半句是错的**：
`recomputeAspects` 是「读全量 → 逐条 upsert → 删多余」三段、整段原来无事务也无串行 ⇒ 后写者可拿着前者提交**之前**的旧读视图收尾，
最后那句 `deleteAspectsNotIn` 会把刚补上的 aspect **删掉** ⇒ 聚合是**永久偏低**，而"再来一条才会纠"在 dev 里很可能永远不来。
触发面也不止线程池（core=1/**max=2**）：`reanalyze()` 走的是 **HTTP 请求线程**（`InternalCommentController`），运维点一次"重分析"就能撞上提交那一条。
🔴 修法 = **按 `product_id` 的条带锁（固定 64 枚）**，临界区覆盖整段读→写→删；⛔ 不是"每商品一把放 Map"（无界增长），也⛔ 不是全局锁
（那把整台机器的评价分析串成一条队 —— 判据② 专门钉这一格，M2 变异换全局锁当场红）。
⚠️ **边界照实说**：条带锁覆盖的是**本机单进程**内的全部真实并发；跨实例要换 DB 侧（`SELECT … FOR UPDATE` 或把重算包进事务），那是另一批、另一套判据。
判据 `CommentAiAspectSerializationTest` 两条（① 同商品临界区在飞并发恒为 1 ② 不同商品必须照样并行 == 2）+ 变异两发各红一条；
M1 摘锁后的现场日志直接现证了那个竞态：`rec-27|27|select, rec-27|27|select`（同一个商品两次读叠在一起）。

### 10.2 第三片：重分析口 + 商品维度聚合读口（2026-09-29 23:5x 落码并实测）

两条尾巴：判据④ 需要一个**能把链再跑一遍**的入口（提交触发是异步的、跑完不回），FA4 面板需要聚合面的**读口**。

| 端点 | 在哪 | 鉴权 | 形状 |
|---|---|---|---|
| `POST /internal/comment/{id}/reanalyze` | mall-portal（直连 `:8085`） | `X-Mall-Internal-Token`（D41） | 200 + `{commentId, analyzed, reason, productId}`；缺/错凭据 **真 401** |
| `GET /comment/ai-aspect?productId=` | mall-admin（直连 `:8080`） | **后台登录态**（`/comment/**` 不在白名单内） | 200 + `[{aspect, positiveCount, negativeCount, sampleCount, updateTime}]`（按 `sample_count` 降序） |

- 🔴 **重分析口是同步的**：一次调用等一个完整模型往返（当前读超时 50 s），**它本身仍是运维/巡检口**
  （与 ES 失败账重放同性质）—— **用户路径不许直接打它**。🔴 **2026-09-30 批76a 翻面**：后台页面要触发重分析时，
  走的是 **mall-admin 的异步代理** `POST /comment/{id}/ai-reanalyze`（带后台登录态，由服务端转调本口）；
  本条内部口**保持不变**（只给服务端/运维，`X-Mall-Internal-Token` 不出服务器）。详见 §12。
  **它复用提交触发的同一条链**（取数 → 调分析口 → 回写六列 → 重算聚合），
  所以「同一条重复分析 = 覆盖」不是承诺而是结构：聚合是**按商品重算**的，没有累加那一步。
- 🔴 **没配 `mall.ai.base-url` ⇒ `analyzed=false` + `reason=disabled`，且 DAO 一次都不碰**（功能未开不等于会去写）。
- 🔴 **读口只读**：后台没有任何写 `pms_comment_ai_aspect` 的路径，写侧唯一来源是 portal 的 `recomputeAspects`。
  列名显式起别名后走 `resultType=Map`（键名取列标签，不依赖下游的下划线转驼峰配置）。

**一手读数（2026-09-29 23:5x，portal :8090 + mall-ai :8000 + mall-admin :8080，云机 dev 库）**

| 格 | 读数 |
|---|---|
| 判据④（连调两次 reanalyze，同一条已分析的评价） | `HTTP 200 / analyzed=true / reason=None`，**28.3 s / 22.4 s**；两次后聚合表与改前基线**逐格相同**（`价格 0/1/1`、`包装 1/0/1`、`物流 1/0/1`），并与**独立重算**（直接解析 `pms_comment.ai_aspects`）一致 |
| 重分析口**修**一条 `model-empty-generation` 的 | `analyzed=true` ⇒ 聚合与独立重算一致（两条评价各一票 ⇒ 采样数 2） |
| 阳性对照：不带 `X-Mall-Internal-Token` | **HTTP 401** + `{"code":401,"message":"缺少内部凭据"}`（零花费、零写库） |
| 读口阳性对照：不带后台登录态 | **HTTP 401** + `{"code":401,"message":"缺少后台登录态"}` |
| 读口带登录态 | **HTTP 200** + 三行，值与库逐格相同；不存在的 `productId` ⇒ 200 + `data:[]` |
| 提交不被拖住（判据⑥ 复证） | 两发提交 **0.08 s / 0.08 s** |

⚠️ **探针两次自伤（都不是产品问题，记下来省下次）**：① 取内部 token 的正则写成 `token:\s*(\S+)`，
`\s` **跨行** ⇒ 从上一行的空值键 `sa-token:` 一路吃到下一行、拿到 15 字符的错值 ⇒ 前三发 reanalyze 全 401
（形状像"守卫是对的"）⇒ 改行锚定 `(?m)^\s*token:\s*(\S+)\s*$`；② 拿「改前聚合」当基线时，
**异步触发的另一条评价恰好落在两次 reanalyze 之间** ⇒ 第二发读数变大，看着像"翻倍" ⇒
加两道：先轮询到「已分析行数连续 3 次相同」（异步静默）+ 用**独立重算**替代"只看聚合表"。

### 10.3 第四片：失败**自愈补扫**（批166 · 2026-10-05 落码 · ⛔ 零 DDL · 🔴 缺省是关）

治的是「没人再管」：分析链三处失败点（池满 / mall-ai 回非 2xx / 连不上·超时）只 `log + metric`
（`CommentAiService.java:42` 自己写着「失败只落日志与 metric」），那条评价此后没人碰 ⇒ 运维界面上
「分析失败」与「分析完但没抽出维度」**不可区分**（与 `docs/testing.md` §54 同族）。
批165 为这件事出了纸面建表单（`docs/backend/comment-ai-fail-log-change-order.md`），但 `docs/decisions.md` **D77**
早给过一把尺：「**可重算的**失败先不建账，重跑一趟即自愈；账只留给『业务写必须落账』那一类」⇒ 本批按那把尺做补扫：
⛔ 不建表、⛔ 不动 DDL，而且补扫比台账多做一件事 —— **它真的重试**。

**分档用的是已有的两列语义（零新列）**：

| 这一行的状态 | `ai_analyze_time` | 补扫怎么处理 | 钉住它的判据 |
|---|---|---|---|
| 从没试过（提交时池满、mall-ai 当时不可达、进程重启丢在有界队列里） | NULL | **每轮重新排队**（这就是自愈） | 判据③ |
| 试过但失败（非 2xx / 连不上 / `analyzed=false`） | NULL（失败分支刻意不写回，`:227-230`） | 同上 ⇒ **会反复重试**（见下面「缺省是关」） | 判据② + 变异 M2 |
| 终态：取不到可分析的正文（评价行不在 / 正文空白） | 批166 起盖 `markAttempt` | 摘出候选集（正文不会自己长出来，重试是白花一次链路） | 判据① + 变异 M1 |
| 分析成功 | `updateCommentAi` 写 `NOW()` | 摘出候选集 | 批75 已验 |

- 🔴 **盖章只盖时间，两半各有理由**：`UPDATE pms_comment SET ai_analyze_time = NOW() WHERE id = ? AND ai_analyze_time IS NULL`
  （`PortalCommentAiDao.xml:34-39`）—— `AND ai_analyze_time IS NULL` 保证**绝不覆盖真实分析时间**；
  只盖这一列 ⇒ 聚合口要求的 `ai_aspects IS NOT NULL` 不会因此吃到空行。
  对外形状落在 `PmsCommentWithAi.java:16-17` **已定义**的第三态「分析过但没分析成」里 ⇒ FA4 面板不必改口径（只是那一格多了一个来源：正文取不到）。
- 🔴 **盖章这一步自己炸了不许把分析链带崩**（「副作用不许打断主流程」）⇒ 它单独包一层 try（判据⑥ + 变异 M5）。
- **候选口径**（`PortalCommentAiDao.xml:43-52`）：`ai_analyze_time IS NULL AND show_status = 1 AND create_time IS NOT NULL
  AND create_time < now - quiet-period`，按 `id ASC` 取 `batch-size` 条（升序 ⇒ 老账先补，不会被新流量饿死）。
  排队走**既有的** `submit()`（`CommentAiService.java:175-194`）⇒ 复用那枚有界池的背压：池满就是这轮没排上，
  评价仍留在候选集，⛔ 不另造队列。宿主 `CommentAiSweepTask.java:61` 用 `fixedDelay`（上一轮没排完不叠趟），
  调度开关在 `portal/config/SpringTaskConfig.java:10`（`@EnableScheduling`，与订单超时取消同一套）。

**配置**（`mall-portal/src/main/resources/application.yml:172-176`；同一组缺省也写进 `CommentAiSweepTask.java:47-49` 的 `@Value`）：
`enabled: false`｜`interval-ms: 300000`｜`batch-size: 20`｜`quiet-period-ms: 300000`。

🔴 **为什么缺省是「关」而不是「开」**：每一发补扫都是**付费的模型往返**（现读数 单发 6.0 s / 750 tokens，§10.1），
而"没配上"的那批候选（老数据、mall-ai 曾不可达）**每轮都会被重新捞、失败也不盖章** ⇒ 只要没有失败账，
就没有"重试到第几次算完"的依据。所以开与不开归运维拍：`mall.ai.comment-sweep.enabled=true` 才跑，
出事把它关掉是最便宜的止损。**残余（如实登记）**：一条因**确定性原因**失败的评价（内容不合规、模型恒空）
在打开期间会被**每轮重试**，钱与 429 都算在账上 —— 那正是批165 那张失败账要解决的事，两件事各自独立成立。

**判据与读数（✅ 一手，2026-10-05 01:1x，A 档零服务）**：`CommentAiSweepTest` 七条 ——
①终态盖章但不写结论 ②连不上**不**盖章 ③按窗口与上限取候选**且真的排进池** ④没配 base-url ⇒ 零动作连候选都不查
⑤`batch<=0` 止损 ⑥盖章炸了不带崩主流程 ⑦那道开关与兜底。
九发变异 **0 存活**（M1~M9 各红在不同那格；M8「只数候选不排队」与 M9「排队但不计数」专打③，
M8 是靠 ③ 里那句 `submittedCount()` 阳性对照才打得红的——没那句它就是**存活**的，见日志 §4）。
门禁 `mvn -o test` = **360 / BUILD SUCCESS / 34.788 s**（逐模块 `32+0+95+37+186+0+10`；portal 179→186 = 新七条）。

🔴 **批167 把批166 欠的那格补上了**（`CommentAiSweepSqlIT`，真 MySQL + 真 mapper，C 档单类 40.5 s / **7 条全绿**）：
候选 SQL 与盖章 SQL 的**语义本身**现在有判据了 —— ①盖章只作用在没盖过的行（返回 1、时间非空、**五列仍全 NULL**，且重复盖章 = 零作用）
②**已分析过的行绝不被覆盖**（返回 0，`ai_analyze_time` 逐字等于改前那个字面量）③隐藏的不进候选（反向对照：只把 `show_status` 改回 1 就必须出现）
④静默窗口真的在挡（同一行只挪截点：`now−60s` 挡住、推到未来必须放行）⑤`create_time` 为 NULL 的行不进候选
⑥终态盖章确实把行摘出候选集（抹掉章就回来）⑦`LIMIT` 与 `id` 升序都在生效（返回集合必须升序，且 `limit=2` 恰是全量的前两个）。
**变异六发打在 XML 上**：X1 摘 `AND ai_analyze_time IS NULL`→红 2 条｜X2 摘 `show_status=1`→③红｜X3 摘窗口比较→④红｜
X5 排序反成 DESC→⑦红｜X6 `LIMIT` 写死→⑦红｜**X4 摘 `AND create_time IS NOT NULL` → 七条全绿（存活）**
⇒ 那句是**冗余**（`NULL < #{before}` 本身就是 NULL，那种行早被窗口条件挡住），**已删**，判据⑤ 改成钉 NULL 比较语义本身。
⚠️ 这一批还现证一条夹具纪律：判据④ 第一次**假红**，因为"刚提交"那行是用 DB 的 `NOW()` 灌的（容器 UTC）而截点是 JVM 的 `+08:00`
⇒ 时间比较类判据必须两侧同源，详见 `docs/testing.md` §57。

⚪ **仍然没有的一格**：本批是 IT 档，⛔ 没起真链路 ⇒「云机 dev 库里现在有几条候选」「打开开关后每小时花多少钱」仍无读数；
那两格要等运维决定要不要把 `enabled` 打开时一起量（而那个决定的前置答案是批165 的失败账，见 `docs/decisions.md` **D79**）。


🔴 **2026-10-12 批323 更新（①-3 两格落地：唯一兜底 + 重试封顶；补扫开关现值 = 开，D82① 2026-10-05 已翻）**：
① **重试封顶**：新增配置键 `mall.ai.comment-sweep.max-attempts`（缺省 **5**，Nacos 可覆盖）—— PENDING 欠账 `attempts >= K` 的评价**不再被补扫捞**（`selectNeverAttemptedIds` 追加 `<if> NOT EXISTS(...)`；`null` = 不封顶）。依据 = 现账 attempts 已见 5 的实例；再往上 = 确定性失败每轮都付一次模型往返（单发 ~6 s / 750 tok）。
② **未迁移库 fail-open**：`CommentAiService.failLogReady()` 先探 `information_schema`（照 `countDiscountColumn` 先例）—— 失败账表不在 / 探测失败 / 夹具没注入 ⇒ 传 `null`，候选 SQL **退回批166 形状**，⛔ 补扫不会因为"表还没有"整体失败。
③ **唯一兜底（D92 四步已执行于本机 dev）**：`pms_comment_ai_fail_log` 加虚拟列 `pending_key = IF(status='PENDING', comment_id, NULL)` + `uk_pending_comment` ⇒ "先 bump、0 行才 insert"的并发窗口由**数据库**兜住；`insertFailure` 撞 `DuplicateKeyException` ⇒ **降级回 `bumpPending`**（attempts 累加，⛔ 失败读数不静默丢）。本节上引批165 那句"极端情况可能插出两条 PENDING，重放按 DISTINCT 取，无害"**至此作废**。
**判据**：`CommentAiSweepTest` **10 条**（+3：⑧ 封顶值原样传下去 / ⑨ 三路 fail-open / ⑩ 撞键降级 times(2)）；`CommentAiSweepSqlIT` **8 条**（+1：K/K−1 边界 + RESOLVED + 无账 + 两条反向对照）；新 IT `CommentAiFailLogUniqueIT` **3 条**。门禁 **451 → 454**；IT 六类 17/17。读数 `docs/testing.md` §129。

### 10.4 第五片：商品维度**评价摘要**（批169 · 2026-10-05 落码 · ⛔ 零 DDL · pytest 离线判据）

`原 A5 摘要规格（草案·待审）.md` 的落码。一句话：**把某商品在 `pms_comment_ai_aspect` 里的聚合维度，写成一句人读的摘要**，
⛔ 不是再逐条分析评价（那是 §10 的第一片），⛔ 不进搜索热路径。

| 口 | 鉴权 | 形状 |
|---|---|---|
| `POST /analysis/summary` | `X-Mall-Internal-Token`（D41，缺/错 ⇒ **真 401**） | 入参 `{productId>0, productName?, analyzedCount>=0, aspects:[{aspect, positiveCount, negativeCount}]}`；出参 `data:{productId, summary, pros[], cons[], sentiment, basedOn, facetSource, cached}` 或 `data:null + reason` |
| `POST /analysis/summary/invalidate` | 同上 | `{productId}` ⇒ `{invalidated:true}`；⛔ 不发 LLM、不碰库 |

- 🔴 **三条红线，每条都有机器可验的形状**（`mall-ai/tests/test_summary.py` 13 条、变异七发 0 存活）：
  ① **条数不够就不编**：`analyzedCount < N`（N=3）⇒ `data:null` + `reason=insufficient-evidence`，且**一次 LLM 都不发**
     （判据断的是 `llm.calls == []`，⛔ 不是断文案 —— 文案对但钱已花出去是一种真实存在的错法）；聚合行为空同理（`no-aspects`）。
  ② **`basedOn` 是回显**：调用方说几条就回几条，⛔ mall-ai 不自己另算一套（否则同一个"依据条数"出现两个口径，对账必然打架）。
  ③ **pros/cons/sentiment 是算出来的，不是模型说的**：模型只负责那一句话 ⇒ 「有据」是**结构性**的，
     模型再怎么飘也带不出聚合表里没有的维度。
- 🔴 **脱敏不靠纪律，靠结构**：请求体里**没有**装评价原文/昵称/手机号的字段，且 `extra="ignore"` ⇒ 调用方多塞的键直接丢掉。
  判据⑤ 用一个「行里塞了 `commentContent` + 手机号」的调用去咬：prompt 里连 `commentContent` 这个**键名**都不许出现
  （变异 S4「顺手把整行序列化进 prompt」当场被打红 —— 那就是这条红线唯一现实存在的漏法）。
- **缓存**：命中 ⇒ `cached:true` 且**成本账 `summary.calls` 不增**（判据用 `LEDGER.snapshot()` 断，⛔ 不靠"看着快一点"）；
  `invalidate` 后下一次重新生成（`cached:false` + 账上 +1）。
- 🟠 **两处与草案的刻意偏差**（写在 `mall-ai/app/summary.py` 模块头注，⛔ 不假装按草案做了）：
  ① 草案 §4 说缓存落 Redis —— **mall-ai 没有 Redis 客户端**（`.venv` 里 `redis` 包 0 命中；既有同类件
     `app/retrieval/cache.py` 是进程内 TTL，其模块注释明写「⛔ 不引 Redis 依赖：D43 的口径是表是真相、缓存可丢」）
     ⇒ 用既有 `QueryCache`，TTL 1 h（`mall.ai.summary.cache-ttl-seconds`）。（🔴 **批342 起** `QueryCache` 带上限 —— 默认 1024 条，超容先清过期再按插入序淘汰；`app/retrieval/cache.py`）
  ② 草案 §3 建议 `GET /ai/summary/{productId}` —— 本批定 **`POST /analysis/summary`**（与 `/analysis/comment` 同形：
     聚合结果在请求体里，GET 塞不下；调用方是服务端，⛔ 不给 C 端直挂）。
- ✅ **失效接线已由批170 补上**：portal 在**分析成功回写之后**调 `POST /analysis/summary/invalidate`（`CommentAiService.invalidateSummary`）。
  🔴 那一跳是**旁账**：整段包 try，作废失败只落一行 warn，⛔ 不许把已经成功的分析带回失败 —— 最坏结果是摘要等 TTL（1 h）自然过期。
  调用点必须在「回写 + 计数 + 聚合重算」**全部之后**（顺序判据把三处相关动作都取 max 当锚点，只钉开头那行会被"挪后半段"的变异存活）。
  判据 `CommentAiSummaryInvalidateTest` 三条 + 变异三发（M1 收窄 catch、M2 把作废提前、M3 把守卫挪进 try）各有牙。

**读数（✅ 一手，2026-10-05 02:3x）**：`tests/test_summary.py` **13 passed / 0.26 s**；全量 `pytest -q` = **427 passed / 7.98 s**（上一档 414 ⇒ **+13 全部来自新文件**）；
变异七发 S1~S7 **全部被打红、存活 0、坏刀无**，两枚被变异文件 `还原核 md5==True`。零 DDL、零真模型调用（判据走假 LLM 桩）。

## 11. A2.2 **L2 云端 listwise 精排**（批72 欠段 · 2026-09-30 01:3x~02:0x 落码并实测）

🔴 **它不是一条新端点**：L2 是 **A4 购物助手最终推荐**那一步里的一个**进程内环节**
（`app/retrieval/rerank_l2.py::CloudListwiseReranker`），**只**被 `agents/shopping_guide.py::recommend()` 调用一处。
搜索面（`/retrieval/search`、网关 `/aiSearch`）**一次云端生成都不发** —— 这条是结构事实：
`app/retrieval/service.py` 对 `rerank_l2` 零引用，且真发一发 `/retrieval/search` 时 `l2.stats.calls == 0`。

**两层的分工**（卡面原文的落点）：**L1** = 本地 cross-encoder（`rerank_server/` sidecar）在**检索热路径**里改序；
**L2** = 云端 `step-3.5-flash` listwise 只服务 **A4 最终推荐**（卡面还写了 A5 摘要 —— 那片**尚未建**，故今天无处可接）。

**模型与端点**：`deepseek-v4.1-flash` @ `https://opencode.ai/zen/go/v1`（OpenCode Go Chat，2026-12-11 用户令切换），**复用 `app.state.llm` 那一枚客户端**
（与对话流 / 洞察 / 评价分析同一枚；⛔ 没有第二枚客户端）。🔴 该网关要求每个请求带 `x-opencode-session`（缺了回 400 `MissingSessionID`），
`app/llm.py` 在目标含 `opencode.ai` 时自动生成 `mall-ai-<uuid>`，也可用 `MALL_AI_LLM_SESSION_ID` 固定会话号；其它通道不加这个头。
⚠️ 该实例目前**仍吃 SDK 默认重试**
（D75 裁决的 `max_retries=0` 执行**不在本批**，见 `docs/decisions.md` D75 的勾账行）。

### 11.1 五道闸（全部可选键，缺省走代码默认值 —— 闸不是密钥，⛔ 不因此起不来）

| 键 | 默认 | 含义 |
|---|---|---|
| `mall.ai.rerank.l2.max-concurrency` | 5 | **在途并发上限**；超了**不发请求**，直接回落（理由 `concurrency-limited`） |
| `mall.ai.rerank.l2.max-calls-per-day` | 200 | 日发数上限 |
| `mall.ai.rerank.l2.max-tokens-per-day` | 300000 | 日 token 上限（**每发之后再判累计** —— 发前判拦不住单发） |
| `mall.ai.rerank.l2.max-tokens` | 2000 | **单发** `max_tokens`（上限不是花销） |
| `mall.ai.rerank.l2.timeout-seconds` | 12 | 单次等待上限 |
| 🔴 `mall.ai.rate-limit.member.requests-per-minute` | **20** | 批255 会员级请求闸：每会员每分钟放过的请求数。缺省**不是 0**（花钱路径上没配也得有一道天花板，同 `insight.max-tokens` 那条口径）；显式配 0 = 关闭这一档 |
| 🔴 `mall.ai.rate-limit.window-seconds` | 60 | 窗口秒数。🔴 固定窗口 ⇒ 跨边界那一分钟理论上能过 `2×` 上限（与上面那枚"日发数上限"同性质，刻意接受） |
| 🔴 `mall.ai.checkpoint.retention-days` | 30 | 批256 快照保留天数。**0 = 关闭** —— 与批255 那两枚「缺省刻意不是 0」相反：删除用户数据这件事宁可给一个明确默认档，「不删」才是无声的无界堆积 |
| 🔴 `mall.ai.checkpoint.sweep-interval-seconds` | 86400 | 两次真扫的最小间隔；未到就回 `skipped=not-due`（变异 MR3 摘掉这道门 ⇒ 每个请求全表扫一遍） |

`/health` 的 `data` 里报**实际生效值**（`l2MaxConcurrency` / `l2MaxCallsPerDay` / `l2MaxTokensPerDay` / `l2MaxTokens`），批255 起再加 `memberRpm` / `rateLimitWindowSeconds`（🔴 只报配置读数，⛔ 不报运行期的桶数与被拦次数 —— 那台是"配置形状"的读数，塞进会变的计数就读不出来了）。

🔴 **批255 那两枚闸的生效半径 = 每 worker**（`app/rate_limit.py` 抬头那条边界）：今天 uvicorn 单进程、无 `--workers` ⇒ 等价于全局；一旦加 worker 或加副本，生效值静默变成 `N × requests_per_minute`，**没有报错，只是更松**。桶键是 `member_id`（⛔ 不是 `session_id`/`thread_id`：`AiTicketService.java:74` 每次发票都换新 UUID ⇒ 按会话限等于让人调一次 `POST /member/ai/ticket` 重置配额）。被拦的那一发一次模型都不调、不进成本账、**不进 PROBLEMS 台账**（策略结果，与 scope 被拒同族），也不进 Langfuse（`start_turn` 还没发生）。

### 11.2 降级（B-F6 语义，⛔ 不是错误）

L2 不可用（429 / 超时 / 5xx / 形状不对 / 闸拦住）⇒ **回落成上游（L1/RRF）顺序**、卡片照常出，
这一轮由 `chat_stream` 翻成 **HTTP 200 + `X-AI-Fallback: true`**（与"画像读超时降级"同一个位）。
掉到 L2 的候选上限 `MAX_CANDIDATES = 10`；⛔ 只改顺序、⛔ 不引入新文档、⛔ 不改条数。

🔴 **端到端读数（批80-8，2026-10-01，四件活体栈 + 经网关 6 并发）**：降级**确实**是 `200 + X-AI-Fallback: true` + **卡片照常出**，
且卡片 `note` 会写出 L2 给的原因。**实测到的 reason 串（⛔ 别自己造第三个）**：
- `rerank-concurrency-limited` —— **L2 内部并发闸**（并发在途 >5 ⇒ **不发请求**）；
- `rerank-timeout` —— L2 单次等待超时（12 s）；
- 另：**chat 首 token 失败**那条腿（上游 429）在 `done.finishReason=fallback`，与 L2 那条腿（`stop` + `degraded`）**形状不同**，别混。
读法：同一发并发里两种都出现过；归属看 **card.note**（L2 侧）与 **done.finishReason**（流侧），⛔ 不要只看有没有降级头。

### 11.3 一手读数（2026-09-30 02:0x）

| 格 | 读数 |
|---|---|
| 一发真 listwise（`applied`） | `ids` 由上游 `[101,102,103]` 变 **`[101,103,102]`**；4.07 s；`total_tokens=579` |
| 12 并发压限流 | **7 发真 `http-429`** / 5 发成功；9.38 s；收尾 `circuit_open=true` |
| 本批花费（总闸内） | **13 发 / 4096 tokens**（闸 = 发数 16 + 单发 1200 + 日 60000） |
| 不在热路径（两侧读数） | `/retrieval/search` ⇒ `HTTP 200`、`hits=2`、`fallback≠true`；同刻 `l2.stats.calls == 0` |
| 回落那一格 | `HTTP 200` + **`x-ai-fallback: true`** + 卡片仍 2 条（顺序 = 上游） |
| 阳性对照（L2 生效） | `HTTP 200`、**无** `x-ai-fallback` 头、卡片顺序 = L2 给的 `[2,1]` |

⚠️ 末两格走的是**真的 `main.chat_stream` handler + 真的对话图**（ASGI 内进程，票/portal 走 `MockTransport`），
**不是**四进程活体栈。取证：`logs/2026-09-30-批72-L2云端listwise精排.md`。

## 12. FA4 跨仓前置（批76a · 2026-09-30）：评价列表带 `ai_*` 六列 + 后台**异步**重分析代理
⚠️ 「六列」是批76a 当时的形状：第七列 `ai_suspicion` 由**批257 写入**、由**批259 露出读面** ⇒ 现况是七列（§12.1）；第二条同步代理口（回复建议）在 §17。

D74 裁「FA4 本轮只做**评价 AI 分析**面板」，而那面板在 admin 仓落地时卡在两处**跨仓前置**上（都在 mall-dev 侧）。
本批把这两件补齐；面板本身的执行单位仍在 admin 仓 `plan/phases/P5-cross-repo-ai-pages.md`（其 §5.1 的熔断已按本批解除）。

### 12.1 评价列表现在带 A5 的七列（批76a 交付时是六列）

`GET /comment/list?productId=&showStatus=&pageSize=&pageNum=`（mall-admin，后台登录态）的结果类从
`PmsComment` 换成 **`PmsCommentWithAi`**（`PmsCommentWithAi extends PmsComment`）。

- **只多带列**：原有字段（`productName`/`content`/`star`/`showStatus`/`createTime`…）一个不少、名字不变；
  过滤与排序也**逐字不变**（`product_id` / `show_status` / `create_time desc`）。
- 新增六个：`aiSentiment` / `aiAspects` / `aiKeywords` / `aiQuality` / `aiModel` / `aiAnalyzeTime`。
- 🔴 **批259 起再多一个：`aiSuspicion`**（写面 = 批257 的第七列，读面 = `PmsCommentWithAi` + `dao/PmsCommentAiListDao.xml` 的列清单）。值域六档见 D87；⛔ **`null` 是「没判定」，不是「正常」** —— 前端 `aiSuspicionText` 把 null 渲染成「未判定」，这条与上面「不许把中间那态渲染成中性」是同一条红线的两半。
- 🔴 **null 有两种语义，前端据此分三态**：
  | 形态 | 含义 |
  |---|---|
  | `aiAnalyzeTime == null` | **还没分析过** |
  | `aiAnalyzeTime != null` 且 `aiSentiment == null` | **分析过但没分析成**（429/超时/内容不合规，回写只落了时间）|
  | 两者都有值 | 分析正常 |
  ⛔ 不许把中间那态渲染成"中性"（那是 A5 判据挡的那件事）。
- 🔴 **时间列的 JSON 形状（一手读数，2026-09-30 IT 现证）**：`aiAnalyzeTime` / `createTime` 都序列化成
  **ISO-8601 UTC 带偏移**，例：库里 `2026-09-30 01:02:03`（本地 GMT+8）⇒ JSON 里是 `"2026-09-29T17:02:03.000+00:00"`。
  **不是**本地时间串、也不是 epoch 数字 ⇒ 前端要显示本地时间必须自己转（⛔ 别把这串直接当"北京时间"渲染）。
  ⚠️ 这是本仓既有行为（`createTime` 一直如此），不是本批引入的。
- 为什么不用 MBG 的 `selectByExampleWithBLOBs`：MBG 的 `PmsComment` **没有 T-54 那六列**（生成物，不许手改）
  ⇒ 手写 DAO `PmsCommentAiListDao`（列名逐个起别名，因为 mall-admin **没开** `map-underscore-to-camel-case`）。

### 12.2 重分析代理（用户路径走这枚，内部口不变）

| 端点 | 鉴权 | 形状 |
|---|---|---|
| `POST /comment/{id}/ai-reanalyze` | **后台登录态**（`AdminAuthWebConfig` 的 `/**`；白名单三条不含它） | 200 + `{commentId, accepted:true, status:"submitted"}`；队列满 ⇒ 200 + `code:500` + `重分析队列已满，请稍后重试`（`accepted` 那一格**如实反映"没排上"**） |

- 🔴 **异步**：控制器只把任务丢进服务端单线程 + 有界队列（容量 32，daemon 线程），**提交即返回**；
  真正的 28~50 s 在后台跑，结果落在列表那六列上 ⇒ 前端靠**轮询列表**看它翻没翻。
- 🔴 **凭据不出服务器**：浏览器打的是 mall-admin；转调 portal `/internal/comment/{id}/reanalyze` 由
  `PortalCommentAiClient`（Feign）在服务端完成，`X-Mall-Internal-Token` 由 `PortalRefundFeignConfig` 注入。
  ⛔ 浏览器侧产物里**没有**这个头（§12.3 有读数）。
- ⛔ 它**不进** `/internal/**`、⛔ **不进**网关白名单；`/internal/comment/{id}/reanalyze` 那条口**一个字没改**（仍是运维/服务端口）。

### 12.3 一手读数（2026-09-30）

| 格 | 读数 |
|---|---|
| 浏览器侧产物 grep `Mall-Internal-Token` | admin 仓 `src/` **1 命中，且是注释**（`src/apis/returnApply.ts:47` 说明"前端不需要也不可能知道"）；构建产物 `dist/` **0 命中** |
| 阳性对照：后端侧确实带得上 | `PortalRefundFeignConfig` 的拦截器被单测直接调用 ⇒ 模板上真出现 `X-Mall-Internal-Token` 头（`PortalCommentAiClientWiringTest`）|

## 13. A6.2 **营销建议**（批77-1 · 2026-09-30 22:0x 落码并实测 · **全链已交付并实测** —— † 原标题写「mall-ai 半边，整批未完」，那是批77-1 当时的快照，已由批77-2/-3/-4/-7 补完）

- **通道不变、零新入口**：营销建议走**既有的** `POST /chat/stream` —— 顶层图里多一个 `marketing` 节点，⛔ 不是新端点（用户 2026-09-30 裁「做，走唯一对话入口」）。
- **新意图 `MARKETING`**（`app/agents/cs.py`）：词表只收**运营口吻**（发券/券策略/营销活动/促销方案…）。⛔ **不吞会员的「有没有优惠券」** —— 那句是查自己的券，归 `PRODUCT`（吞了会让会员被无端拒）。
- **新 scope `ai:operations`**（`app/security/auth.py`），与 `chat` 分开：**能聊天 ≠ 能发起营销动作**。🔴 权限门在**节点里**（顶层入口那时还没分类，判不出这一轮要不要），scope 走**运行期 `configurable`**（同 `sink` 的理由：不进快照/checkpoint）。被拒 ⇒ **零 LLM 调用、零数据访问** + 固定话术（说清缺哪个权限），且**不标降级**（策略结果，同 policy 的「查不到」）。
- **出参有界且可机检**（`app/chains/marketing.py`，单次流水线；⛔ 归 `chains/` 不归 `agents/` —— 它没有多轮对话状态）：`{name, discountKind, amount|percent, minPoint, days(1~365), scopeProductId, rationale}`；每个字段过范围，**不合规整条作废**（⛔ 不取「能用的那半」：运营看到的话术与落库的数必须是同一组）；用 `days` 而不是绝对日期（⛔ 别让模型编日期），时间窗由 Java 侧按「现在」算；`rationale` 只做展示。
- **卡片**：`card.kind="marketing"` + `card.note`（= `MARKETING_HINT`「以上是建议，我没有改动任何数据…」）。🔴 `note` **不走 `llm` 帧** —— 那句安全说明不许被模型改写。载荷里**不含任何落库字段**（时间窗、库表列名）。
- **一手读数（2026-09-30 22:0x）**：pytest **264→286**（+22 = `tests/test_marketing.py`；本会话 22:2x 复跑同值 `286 passed / 5.09 s`）；变异「摘掉权限门」⇒ **红 1** 后逐字节还原（`grep MUTANT` 零命中）；**十三个违规形状**逐条整条作废；券名 `<script>` 类字符被削且 ≤32；权限门两侧（给 ⇒ 帧里出券名与「确认」；不给 ⇒ 出「缺哪个权限」且**券名一个字节都不出现**）；降级 ⇒ 固定话术 + `X-AI-Fallback: true`（**权限拒绝那一发不带这个头**）。
- **运营票（批77-2，(a2) 裁决）**：运营是 `ums_admin`，登录态不在会员体系里 ⇒ 走 **mall-admin 的换票口**，
  由它验后台登录态与 `ai:operations` 权限后**转调** `POST /internal/ai/ticket/operator`（带 `X-Mall-Internal-Token`）。
  ⇒ **签票端仍然只有 mall-portal 一处**（密钥面不扩散）。
  - 🔴 **票语义（冻结）**：运营身份 = `sub` 落在**保留负段** `-adminId`（会员 id 自增恒正 ⇒ 撞不上；
    失败方向安全 —— 漏守卫时拿 `-3` 查会员只会查到空）。判定唯一处 = `app/security/auth.py:is_operator_id`。
    运营票 scope = `[chat, ai:operations]`（`chat` 才能进 `/chat/stream`；⛔ **不给 `search`**）。
  - 🔴 **运营票只能走营销**：会员域那几个节点（订单/政策/导购）都按 `member_id` 取数 ⇒
    `route_after_classify` 对运营票只放 `MARKETING`，其余送 `operator` 节点回固定话术且**零数据访问**。
    ⛔ 不靠「拿负号去查会员、查到空」自然拒 —— 运营会把「这不是给你看的」读成「确实没有」。
  - ⛔ **入参不许为负**：`-(-3) = 3` 会签出一张「**带 `ai:operations` 的会员票**」（越权形状），
    `AiTicketService.issueForOperator` 显式拒 `adminId <= 0`。
  - 🔴 **TTL 只许收窄（MO-D104-WO-2.5）**：内部口入参新增可选 `ttlSeconds`（1 ~ `mall.ai.ticket-ttl-seconds`，
    缺省/null = 300 s）；越界与负 `adminId` 一并回结构化失败（⛔ 静默夹到上限）。
    用途 = 04 §A3:66 的 SSE 一次性票（mall-admin `POST /ops/diagnosis-tickets/{runId}` 固定请求 **60 s**）；
    营销换票口 `POST /ai/ticket` 不传该字段 ⇒ 行为逐字不变。
  - 一手读数：pytest **286→290**、门禁 **265→269**；两发变异各有牙；两条阳性对照（会员票行为逐字不变）。
- **换票口已交（批77-3）**：`POST /mall-admin/ai/ticket` —— **后台登录态**（⛔ 不在 `/internal/**`、⛔ 不在网关白名单），
  由 mall-admin 转调上面的内部口（内部凭据只在服务端）。
  🔴 **门挂在已有的营销资源上**：admin 的权限串是 `id:菜单名`（形如 `13:优惠券管理`，`UmsAdminServiceImpl:109`），
  **和 scope 串形状不同** ⇒ 由 mall-admin 把资源名**映射**成 scope（种子里营销模块已有 id 13「优惠券管理」/ id 15「限时购活动管理」，
  ⇒ ⛔ 不新增 `ums_resource` 行）。口径 = **手上能建券/建活动，才允许让 AI 出建议**。
  失败关闭三段（无会话 / 权限列表空 / 无命中）⇒ 拒且**零转调**；⚠️ 权限串是**登录时**写进会话的 ⇒ 改绑角色后要重新登录。
- **落库口已交（批77-4，片2）**：`POST /mall-admin/ai/marketing/confirm` —— 后台登录态 + 同一个 `AiOperationsPermission` 门，
  然后由 `MarketingCouponBuilder` **服务端重建** `SmsCouponParam`（请求体逐字段重校验，⛔ 不信浏览器），
  最后经**守卫式写口** `AiMarketingCouponWriter` 落库（内部才调**现有**的 `SmsCouponService.create`；
  ⚠️ 那个方法不写关系表会 NPE，所以 `useType` 必须显式给；本类给 0=全场通用）。
  🔴 **支持「满减 / 折扣 + 全场通用」两档（🔴 2026-10-04 批153 更正：`discountKind=1` 起支持）**：
  `kind=0` 写 `amount`；`kind=1` 写 `discount`（单位「折」：`8.50` = 八五折，界 `1.00~9.90` 双侧校），
  **另一列必须 NULL**。仍**明确拒**的只有 `scopeProductId`（限定商品 —— 要写关系表，本版不做）。
  ⚠️ 一条**没变**的事实：`sms_coupon.type` 是**券的种类**（0 全场赠券/1 会员赠券/2 购物赠券/3 注册赠券，
  `document/sql/mall.sql:1781`），**不是满减/折扣** ⇒ ⛔ 把"折扣"写成 `type=1` 会**静默建出一张会员赠券**。
  🔴 **落库要过守卫**：`sms_coupon.discount` 不是所有库都有（变更单 §2 的 DDL 只在云机 dev 库执行过）⇒
  折扣券**先探列**（`information_schema`，不引用该列），列不在 ⇒ **在建券之前**拒、文案指到该执行哪份件；
  未迁移库上券表**零新增**（⛔ 不留 `amount=NULL, discount=NULL` 的空壳券）。判据 `AiMarketingDiscountWriteIT` **2/2**
  （两半：未迁移拒 + 迁移后折扣真落库、满减照旧）。
  🔴 **批156 起这道守卫下沉到了 `SmsCouponServiceImpl.create/update`**（`SmsCouponDiscountWriter`）——
  后台表单建券（`SmsCouponController`）与 AI 落库**走的是同一个方法** ⇒ 一处修两条链，且**后台手工也能建折扣券了**
  （判据：单测 `SmsCouponDiscountWriteGuardTest` 4 条 + IT 里"后台链"那两格）。⚠️ **边界**：本批不做"把折扣券改回满减"（清空折扣）那一支 —— 要表单先有显式语义。
  ⚠️ 另：`publishCount` 与 `enableTime` 必须**显式**填（漏填会静默落 NULL，本仓踩过）；
  `enable_time = now` 的语义是"立刻可领"（`PortalCouponDao.xml:12`）。
- 🔴 **未收口（只剩一片）**：**片3**（admin 确认 UI）**在 admin 前端仓**。
  ✅ **端到端两段已实测（批77-7，真 HTTP，2 枚 JVM）**：① 换票链 —— 匿名打 `/ai/ticket` ⇒ **真 401**；
  超管登录后换票 ⇒ 200 + `scope:["chat","ai:operations"]`（**无 `search`**）；portal 回源校验 ⇒ `valid:true` / **`memberId:-1`**
  （admin id=1 的保留负段）/ `expiresIn:299`；两条对照（不存在的票 / 不带内部凭据 ⇒ 401）。② 落库口 —— 匿名 ⇒ 真 401；
  `confirm` ⇒ `couponId` 且读回行逐字段对（`type=0`/`use_type=0`/`per_limit=1`/`publish_count=5`/**`enable_time` 非 NULL**/
  时间窗 = now→now+3 天/`note` 写死）。⚠️ 那一段里「折扣券 ⇒ `code:500`『没有折扣语义』且零新增行」是**批77-7 当时的读数**，
  批153 起**已翻面**（kind=1 支持）—— 今天同样的请求会**落库**（前提是那个库有 `discount` 列，否则被守卫拒、仍是零新增）。
  🟡 **仍未跑的是"AI 那条腿"**（`/chat/stream` 出 `card.kind=marketing` → 运营看图点确认）：要**片3 的确认 UI**
  ＋真模型调用（还压着 `401 invalid_api_key` 那条外部件）⇒ ⛔ 不许写成"整条产品链通了"。
  ⚠️ **网关白名单**那半仍只有**现证**（`secure.ignore.urls` 不含 `/ai/**`）；而"落后台登录态、⛔ 不在 `/internal/**`"
  这半**已由断言钉住**（批77-5：`AiEndpointsShapeTest`）。
  ✅ **现库前置已结清（批77-6，只读探针）**：资源 13「优惠券管理」/ 15「限时购活动管理」都在，
  且**都只绑给角色 5「超级管理员」**（商品/订单管理员没有）⇒ 换票/落库**今天就行**，但只对超管账号
  （`test`/`admin`/`macro`/`devadmin`）。⚪ 库里**没有专门的营销运营角色** ⇒ 要单独一个营销角色的话，
  得由用户/DBA 新建角色并绑 13/15（数据面，⛔ 我方不插种子数据）。
  🔴 **缺口待裁 ⇒ 已裁、且写到第 2 项（2026-10-04 批152/153 更正；上文那两句"没有落库位/归用户-DBA"已过期）**：
  用户 19:1x 授权执行了变更单 §2 的 DDL（`sms_coupon.discount decimal(4,2)`，云机 dev 库已回读类型/可空/注释），
  纸面 = `docs/backend/ai-marketing-discount-change-order.md`；**批152 落 §4 第 1 项**（`mall-mbg` 生成件：
  `SmsCoupon.discount` 字段 + `SmsCouponExample` criteria + `SmsCouponMapper.xml` 的**两个条件式分支**；
  判据 `SmsCouponDiscountGeneratedShapeTest` **4 条** + 五发变异各咬一条）；**批153 落 §4 第 2 项**
  （builder 放开 `kind=1` + 双侧界 + 新 `SmsCouponDiscountDao`/`AiMarketingCouponWriter` 的守卫式写口；
  单测 21 条 + IT 2/2 + 四发变异各红；门禁 328→**334**）。
  ⇒ **今天的真实现状（2026-10-05 批154 再更正）**：折扣券**已经能落库、C 端结算也认它了** ——
  `calcPerCouponAmount` 按「有没有折扣位」分岔（满减 = `amount` 逐字不变；折扣 = `总价 × (1 − discount/10)`，
  定标 2 位 HALF_EVEN），读侧走**守卫式**取列（`SmsCouponDiscountDao` 先探 `information_schema`）；
  判据 `OrderDiscountCouponIT` **2/2**（未迁移库：满减券逐字不变 + 响应不出现 `discount`；迁移后：券额 = 总价×15%、
  **分摊之和 == 券额**、实付 == 总价 − 券额、满减券照旧作阳性对照）。⛔ **仍未做的只剩 §4 第 4 项展示面**
  （券列表/订单详情显示「八五折」而不是 `¥0.00`）—— 那是 **portal / admin 两个前端仓**的活（后端已把 `discount` 带出来）。
  🔴 **前端接之前必读该件 §8.2~§8.4**：`discount` 与 `amount` 是**互斥的两列**（NULL 区分两类券），
  前端 ⛔ 不许只读 `amount` 当"券额"（折扣券的 `amount` 是 NULL ⇒ 会渲染成 `¥0.00`）。
  🔴 **批174 活体读数（2026-10-05，用户已批 DML 造券后真 HTTP）**：往云机 dev 库 INSERT 一张 `discount=8.50`（amount NULL）的券（id 998006）⇒
  `GET /mall-admin/coupon/{id}` **`discount` 键在、值 `8.5`（数字非 null）**、`amount=null`、name 原样；列表口同形 ⇒ 批158/161/162 挂账的「非空 discount 的 HTTP 序列化形状」**结案**；
  DELETE 后表计数 `6/0` 逐字还原（断言 YES）。取证 `logs/2026-10-05-批174-活体读数轮.md`。


## 14. A2.2 **L1 本地精排 sidecar 的 int8 量化档**（批72-补 · 2026-10-01 落码并实测）

🔴 **为什么有这一节**：L1（`rerank_server/`，批72 落码）的延迟一直是卡上那条未达标项
（`原任务卡 08` 批72 卡原文：「N=20 的 3.5 s 对用户可见检索仍偏慢 ⇒ int8/ONNX 量化或 N=10（未实施）」）。
本节把这条**结掉**，并把它的代价一起写明 —— 它是**改分数量级**的一档，不是纯提速。

**怎么装（零新依赖）**：`torch.ao.quantization.quantize_dynamic(model, {torch.nn.Linear}, dtype=torch.qint8)`。
⛔ **没有引 `onnxruntime`/`optimum`**（那要新依赖 + 一次 2.27 GB 模型的导出），torch 已是 sidecar 本来的可选依赖。

| env `MALL_RERANK_QUANTIZE` | 含义 |
|---|---|
| 缺省 / `int8` | 载入后做动态量化（**缺省档 = 当前行为**） |
| `none` | 逐字走原来的 fp32（逃生门 / 对照档） |
| 其它值 | **当场 `ValueError`，sidecar 起不来**（fail-loud，与主服务「缺配置起不来」同口径） |

🔴 **量化失败一律回落 fp32 并打 WARNING**，失败原因从 `/health` 的 `quantizeError` 可见 ——
⛔ 绝不因为一个档位把 sidecar 弄成 500。`torch.ao.quantization` 在 torch 里**已有 deprecation 警告**（迁 `torchao`），
所以这条回落不是防呆，是**防将来那个版本**。

**一手读数（2026-10-01，同一枚 sidecar 代码跑两档、走真 HTTP；真商品语料 20 条；`tookMs` = 服务端计时）**：

| 档 | `/rerank` N=20 P50 | min~max | `/health` | 匿名请求 |
|---|---|---|---|---|
| `int8` | **1738 ms** | 1637~1885 | `quantizeMode=int8` / `quantized=true` | **401** |
| `none`（fp32） | **3598 ms** | 3458~3683 | `quantizeMode=none` / `quantized=false` | **401** |

⇒ **加速 2.07×**。离线 bench（同批语料、不走 HTTP）同向：fp32 **3819 ms** → int8 **1737 ms**（2.20×）；
N=10 int8 **853 ms**、N=5 int8 **380 ms**（帧内 tokenize 只占 1~2 ms ⇒ 时间**全在前向**，不是 max_length/分词的账）。

🔴 **代价（必须一起读，⛔ 不许只抄上面那张表）**：int8 改的是**分数**，不只是速度。同一发（N=20）上
**top-1 相同、top-5 的集合相同**，但**近分项内部会换位**：Spearman **0.976**、最大位移 **3 位**、分数最大差 **0.061**。
这一发里被换位的都是分数极低（0.07~0.17）的近分项 ⇒ **未见相关性层面的退化，但也没有 ground truth，
因此 ⛔ 不许写成「质量不变」**。要逐字复现旧行为：`MALL_RERANK_QUANTIZE=none`。

### 14.1 候选池缺省 **20 → 10**（批72-补4 · 2026-10-01）

🔴 **为什么动它**：N=20 int8 仍是 **1.7 s**，对用户可见检索偏慢。N 与延迟**近似线性**（fp32 一手读数
N=20/50/100 ⇒ 3.5/8.7/17.5 s），所以把候选池对半砍是**最省事**的那一档（零新依赖、一个配置键）。

- **改了哪两处**（⛔ 两处必须是同一个数）：`app/config.py` 的 `Settings.rerank_candidates` 缺省与
  `parse_config` 的 `_int_or(..., "mall.ai.rerank.candidates", 10)`；`app/retrieval/service.py` 的
  `HybridSearch(rerank_pool=10)` 构造缺省（接线 `main.py` 一直是从 config 传的，prod 值以 config 为准）。
- 🔴 **延迟读数（真 HTTP，2026-10-01 批87 补测）**：缺省 int8 档、20 条真商品语料、`tookMs` 服务端计时、各 5 发取中位 ——
  **N=20 中位 1393 ms**（1327~1497）vs **N=10 中位 663 ms**（602~763）⇒ **2.10×**（阳性对照：匿名真 401；首次装载墙钟 ~11.3 s，之后每发才是纯前向）。
  ⚠️ 与批72-补 的离线 bench（int8 N=10 = 853 / N=20 = 1738 ms）同量级、N=20 更低 ⇒ 差异归机器瞬时负载，**两批只支持同一条结论：N 减半 ⇒ 时间约减半**。
  （上一版这里写「本批未重跑、只引离线 853 ms」是当时的实况 —— 当时 `commitAvail` 只有 2.44 GiB，装不下 2.27 GB 权重。）
- 🔴 **代价 = 召回宽度**：启用精排时 `recall = max(k, rerank_pool)` ⇒ 池子从 **20 收到 10**，
  RRF 排 11 名之后的文档**不再进 cross-encoder**。**损失幅度没有量化**（要相关性标注集才能给数）。
- **可逆**：Nacos `mall.ai.rerank.candidates=20` 即回旧宽度（代码缺省只在没配该键时生效）。
- 🔴 **2026-10-11 批312 起这条键在本机 dev 的 Nacos 里被显式钉住**（`mall.ai.rerank.candidates: 20`，写后**读回逐字相等**，
  装载器现读 `fingerprint().rerankCandidates = 20`）。动机 = 这条值**有代价**（延迟 ×2.10，见上），显式钉住让"谁改的、改成几"可追溯。
  ⚠️ **副作用如实记**：本机自此**以 Nacos 为准** ⇒ 单独改 `Settings.rerank_candidates` 的代码缺省**在这台机上不再生效**
  （要改就得同时改 Nacos，或删掉该键回到代码缺省）。

⚠️ **残留（别把本节读成"延迟达标"）**：N=10 int8 约 **0.85 s**，仍不是即时。剩下的唯一杠杆是
**ONNX Runtime**（要引 `onnxruntime`/`optimum` 并做一次导出，属**另立一步**）；再往下就是继续砍 N（召回收更多）。

**基线**：`baseline_mallai_pytest` **348 → 353**（批72-补：`tests/test_rerank_server_config.py` +5）→ **357**
（批72-补4：+4 = 候选池缺省 10 的两条契约判据 + 构造缺省 + 召回宽度真读数；四发变异逐条归位）。
⛔ **Java 侧零改动** ⇒ 门禁与 IT 合跑未复跑。取证：`logs/2026-10-01-批72补-L1精排int8量化.md`、
`logs/2026-10-01-批72补4-降N候选池.md`。

### 14.2 候选池缺省 **10 → 20**（批271 · 2026-10-10）

🔴 **为什么动它**：§14.1 自己写着「代价 = 召回宽度，**损失幅度没有量化**（要相关性标注集才能给数）」——
批271 用 999 条标注集把这个数补上了（口径与逐档表进 `docs/testing.md` §90）：

- 同一份 999 条 × 同一枚 `ai_bench_product_vector`，以「不装精排」为基准（base 档与批270 落码存档逐格 IDENTICAL）：
  - `pool=10`：`longtail` nDCG 0.339281 → 0.482118（相对 **+42.10%**）、`precision@10` 0.6134 **逐字不动**（池 = 融合 top-10 ⇒ 只换序、不换成员）；
  - `pool=20`：`longtail` → **0.562460（+65.78%）**、`precision@10` 0.6134 → 0.6274（+2.28%）、`typo` +17.7%、`exact` +5.9%、`price` +4.3%；
  - 护栏：最差切片 `crosslingual` **-0.21%**（allowance 2%）⇒ 门槛① 过（目标切片 = `longtail`，跑前声明）。
- **改了哪三处**（⛔ 三处必须是同一个数）：`Settings.rerank_candidates` 缺省、`parse_config` 的
  `_int_or(..., "mall.ai.rerank.candidates", …)` 兜底、`HybridSearch(rerank_pool=…)` 构造缺省。
- 🔴 **延迟代价（本机 int8 短文本侧车实测，批271）**：N=10 `tookMs` 256 / N=20 500。
  ⚠️ **生产长文本档没有新读数**（§14.1 的批87 真 HTTP：N=20 中位 1393 ms 是 20 条真商品语料）⇒
  若生产检索延迟敏感，Nacos `mall.ai.rerank.candidates=10` 即回旧宽度（代码缺省只在没配该键时生效）。
- ⚠️ **池再往上是容量档不是质量档**：pool=30 在评测并发 4 下 `ReadTimeout` / `circuit-open` 高发（批271 现证，见 §90.3）。
- **基线**：`baseline_mallai_pytest` 715 → **734**（+19：新量具判据 18 + 落码值 1）；Java 侧零改动 ⇒ 门禁 434 / IT 279 照引。

---

## 15. 会员 AI 跨会话偏好（FA5 · T-53 表）—— 端点契约（🔴 文档欠账由批142 补，判据同批进网）

⚠️ **先记一条流程账**：这四条端点与那张表早在批74（09-30）就交付了，但**在 `docs/` 里零命中**
（10-04 批142 现证：`grep -rn "ai/preference" docs/` = **0**）⇒ 交付时只落了代码与桩测，没同步行为面文档，
违反 `AGENTS.md` §6 收口六件套第 ④ 条。**本节是补写的**，⛔ 不做追溯修饰。（同族第二例：`/sso/member/cancel` 由批135 补 §11。）

### 15.1 四条端点与各自的边界

| 端点 | 鉴权 | `memberId` 从哪来 | 语义 |
|---|---|---|---|
| `GET /member/ai/preference` | 会员登录态（挂 `/member/**`，网关免登录名单里没有它） | 🔴 **请求里根本没有 memberId 字段**，只从会话 `getCurrentMember().getId()` 取 | 读当前会员的偏好；**没有行 / 已清除 / 库里不是合法 JSON** 三种都回**空对象** |
| `POST /member/ai/preference/clear` | 同上 | 同上 | 会员自助清除 ⇒ **软删 + 置空**，回 `data = {"cleared": <行数>}`；⛔ 不物理删（D43 要「清除这件事本身留痕」） |
| `GET /internal/ai/preference?memberId=` | `X-Mall-Internal-Token`（`InternalAuthConfig`，D41） | 🔴 **参数**，但唯一正确用法是 mall-ai **从票里解出 memberId 再传** | 同上 |
| `POST /internal/ai/preference` | 同上 | 同上（body 里 `memberId` 必填，缺 ⇒ `code:500 memberId 不能为空`） | 写偏好（白名单外的键被丢弃） |

🔴 **两条半边是同一条边界**：会员侧「不给 memberId 这个字段」与内部侧「memberId 必须由票解出」——
后者没有登录态可依赖，所以靠**调用方纪律 + 内部凭据**兜；⛔ 绝不许把用户请求里的 member_id 直传进内部口
（这条越权对照在批74 的桩测判据④ 里，落点 `InternalAiPreferenceController` 的类注释）。

### 15.2 三条服务口径（`MemberAiPreferenceServiceImpl` 类注释，逐条有判据）

1. **白名单只有三枚**：`budget`（正整数）、`scene`（≤32 字文本）、`category`（≤32 字文本）。
   其余键**丢弃并打一行日志** —— 这个 JSON 是**模型抽出来的**，不设白名单就是让模型往持久化存储写自由文本。
2. **空值 = 去掉这个键**（传 `{"scene": null}` 不是存一个 null），否则「用户改了口径」与「这一项没抽到」在读侧分不开。
3. **读侧不区分「没有行」与「已清除」**，都回空 Map —— 对调用方语义一样，⛔ 别让上层去猜。

⚠️ 另有一条容易忽略的写侧规则：**这次一个键都没留下 ⇒ 不写库**（服务里 `kept.isEmpty()` 提前返回）。
🔴 它是「全被拒的那次写不许把已有偏好覆盖成空」的唯一防线 —— 摘掉它，模型一次乱抽就会把会员的真实偏好清空。

### 15.3 存储形状（零 DDL 变更；表由 T-53 建，见 `docs/database/schema-changes.md` 第 9 行）

`ums_member_ai_preference`：`member_id` 上有 **`UNIQUE KEY uk_member_id`（一人一行靠的是这条索引，不是 Java 里的 if）**，
`preferences` 是 **`json` 列（本仓首例）**，`delete_status` 是软删位。
三条 SQL 的语义：写 = `INSERT … ON DUPLICATE KEY UPDATE preferences = VALUES(preferences), update_time = NOW(), delete_status = 0`
（🔴 覆盖不是合并：第二次没给的键会消失；`delete_status = 0` 那句是「清除后再产生偏好要重新有效」）；
读 = `SELECT preferences … WHERE member_id = ? AND delete_status = 0`；清除 = `UPDATE … SET preferences = NULL, delete_status = 1`。

### 15.4 判据（批142 进网：`MemberAiPreferenceIT` 6 条，真 MySQL）

此前只有两枚 Mockito 桩（`AiPreferenceGuardTest`、`MemberAiPreferenceWhitelistTest`），它们断的是「服务把什么交给 DAO」，
⛔ 上面三件真正会坏的事一件都断不到（索引、两条 SQL 的两端、空写不覆盖）。本批 6 条 + 变异 7 发的逐发读数见（🔴 其中 M1 第一发**存活**，补了脏行夹具才有牙）见
`docs/testing.md` §43 与 `logs/2026-10-04-批142-*.md`：

| # | 判据 | 钉住的是 |
|---|---|---|
| ① | `secondWriteOverwritesTheSameRowRatherThanMergingIntoIt` | 第二次写**行数仍是 1**（`uk_member_id` 真存在）+ 覆盖不是合并 + 库里是合法 JSON + 别人的写不改我的行 |
| ② | `clearKeepsTheRowAndHidesItFromReadWhileTheNextWriteReEnablesIt` | 清除留痕（行在、`delete_status=1`、`preferences IS NULL`）→ 读口回空 → 再写**复位**成有效并读得到 |
| ③ | `aWriteWhereEverythingIsRejectedLeavesTheExistingRowUntouched` | 全被拒那次写**不覆盖**已有偏好，且敏感键一次都没进库 |
| ④ | `onlyWhitelistedKeysEverReachTheRow` | 白名单是唯一入口：三枚正键落库，`phone`/`nickname`/`gender` 连 json 列里都不出现 |
| ⑤ | `oneMembersClearCannotTouchAnotherMembersRow` | 清除按 `member_id` 隔离，B 的行不许被连坐 |
| ⑥ | `dbaPackageAndFixtureAreAPairedCopy` | 🔴 IT 夹具那段建表脚本与 **DBA 包 §2 逐字成对**（改一边就红）—— 否则判据会跑在一张与生产**不同形**的表上 |

### 15.5 IT 夹具那条陷阱（为什么不是把 DBA 包直接挂进清单）

`document/sql/upgrade-member-ai-preference.sql` 是**给人分段执行的作业单**：§1 前置核对 → §2 建表 → §3 验证 →
🔴 **§4 回滚带 `DROP TABLE IF EXISTS`**。而 `MallMysqlContainer` 的表数断言在**灌完全部脚本之后**才数 ⇒
整包挂进去会得到「建 → 80、删 → 79」：**断言照样绿、表却不在**（10-04 批141 现证，记 `原计划件 06` §12）。
⇒ 本批把 §2 的建表段抽成 `document/sql/it-fixture-member-ai-preference.sql`（只给夹具，⛔ 不对任何真实库执行），
`SCHEMA_SCRIPTS` 加它、`EXPECTED_TABLES` **79 → 80**，并由判据⑥ 钉住两处成对。
⚠️ admin 侧那份清单（`AdminItMiddleware`，现读 83）不需要同步 —— 那张表只有 portal 的代码在用。

### 15.6 真 HTTP 端的判据（批143 补；§15.4 那六条只到 service 层）

§15.4 的 `MemberAiPreferenceIT` 是「真 MySQL + 真 DAO + 真 Service」那一档（`@SpringJUnitConfig` 最小上下文里没有 sa-token 会话），
所以 §15.1 那两条鉴权边界与「身份只从会话取」当时**都没进网**。批143 用 `AiTicketIT` 同款真 HTTP 夹具补上 `MemberAiPreferenceHttpIT` 4 条：

| 契约 | 判据读数 | 钉住的是 |
|---|---|---|
| 会员口匿名 ⇒ 本仓口径 `HTTP 200 + body code:401`（T-40） | 判据① `:173` | 会员口真挂登录态守卫（阳性对照：带登录 ⇒ 200） |
| 内部口缺 / 错 `X-Mall-Internal-Token` ⇒ **真 HTTP 401**（D41） | 判据① | `InternalAuthInterceptor` 的 `/internal/**` 守卫覆盖到此路径（阳性对照：带凭据 ⇒ 200） |
| 会员口**只**读/清会话里那位，请求里没有 memberId 位置 | 判据② `:199`、判据③ `:218` | 塞别人的 `memberId` 参数仍读到自己；清除不连坐（修法见 `docs/testing.md` §44） |
| 内部口写受白名单约束（`phone`/`nickname` 不进返回、不进库） | 判据④ `:234` | 白名单在 HTTP 面同样成立（与 §15.2 口径① 同源） |

🔴 边界：内部凭据那一格的守卫在 **mall-common**，批143 未为它单独发变异（改 mall-common 要 `install` + 重启下游），
其牙登记为既有 `AiTicketIT` J5 的**前缀级**证明。逐发读数见 `logs/2026-10-04-批143-AI偏好四条端点真HTTP端到端.md` 与 `docs/testing.md` §44。

## 16. AI 面文档归属与自带文档面处置（T-59 同源口径 · 批243 · 2026-10-08）

**归属裁定（乙）**：AI 面（`mall-ai`）的 OpenAPI 与交互文档**由 FastAPI 自己那套承担，不进 knife4j 聚合**——网关 `knife4j.gateway.strategy=discover` 只按各服务的 `/v3/api-docs` 取，而 FastAPI 没有这个端点（实测见下）。⛔ 不加 knife4j 手工路由、⛔ 不改 `knife4j.gateway.*`。

**自带文档面的处置（批243）：关闭** —— `FastAPI(..., docs_url=None, redoc_url=None, openapi_url=None)`（`app/main.py:227` 一带），`/docs`、`/redoc`、`/openapi.json` 三只口不再挂载。
**为什么选「关掉」而不是「仅 dev 保留」**：① 全仓核查过**零消费**（Java 侧不读它、两个前端仓 `grep openapi` 0 命中、knife4j 不聚合它、测试树不引用它）；② 本服务当前没有 prod/部署形态之分，「仅 dev 保留」要么是空话，要么要新增一个**默认开放**的开关——与本仓「缺配置 fail-loud、不设影子默认」的纪律相抵，还会留「将来部署时忘关」的口子；③ Java 侧乙档给 dev 留 `doc.html` 是因为**有人真在用**（禁区明文），而 mall-ai 这套没有任何干系人在用 ⇒ 直接收敛最干净。
**要读 AI 面 schema 时的替代**：源码路由声明（即 schema 源）+ 本文 §1 端点一览；真需要交互文档时按 T-59 三档**重议**（复议触发点 = 需对外/向前端提供 AI 接口文档，或本服务第一次以非 dev 形态部署——与 `T-51`「第一次对外提供真实服务之前」同型）。

**判据读数（批243 一手）**：
- 改前（匿名直连 `127.0.0.1:8000`）：`/docs` **200**、`/redoc` **200**、`/openapi.json` **200 / 12,226 B / 8 条路由全列**（`/health`、`/chat/stream`、`/retrieval/search`、`/retrieval/insight`、`/text2sql/query`、`/analysis/comment`、`/analysis/summary`、`/analysis/summary/invalidate`）；
- 改后（同法）：`/docs` **404**、`/redoc` **404**、`/openapi.json` **404**；`/health` 仍 200；
- 聚合面（经网关 `:8202`，带后台登录态）：`GET /v3/api-docs/swagger-config` 的 `urls` = **`[mall-admin -> /mall-admin/v3/api-docs]`（非空对照）**，**不含 mall-ai**（+0/+60/+120s 三读稳定）。

## 17. 商家回复建议 `POST /analysis/reply-suggestion`（批259 · 2026-10-10 落码 · 🔴 零写库）

归档 v3.0 计划 `:326/:327` 那两格（`POST /comment/reply-suggestion/{id}` + `pms_comment.suggested_reply` 列）
到今天**代码零命中**（`原 AI 能力设计 04` §8 第 9 行）。本批按「**只回文本、一个字节都不写库**」交：那一列要落库就得加列 = DDL，
而这一格的真实需求是「运营看着别扭、想有句话可改」⇒ 起草完当场复制就够（与 A6.2 营销建议同形：只出建议，落地要人点确认）。

### 17.1 三跳与各自的鉴权（⛔ 浏览器只碰最后一跳）

| 跳 | 路径 | 鉴权 | 入参 → 出参 |
|---|---|---|---|
| mall-ai | `POST /analysis/reply-suggestion` | `X-Mall-Internal-Token`（D41，缺/错 ⇒ **真 401**，不回显凭据） | `{commentId, content(1..2000), productName?}` → `data{ok, suggestedReply, reason, commentId, traceId}` + `X-Trace-Id`；模型不可用 ⇒ **200** + `X-AI-Fallback: true` + `ok=false` |
| mall-portal | `POST /internal/comment-ai/reply-suggestion/{id}` | 同上（`InternalAuthInterceptor`，`/internal/**`） | 读 `pms_comment` 原文后转调上一跳；出参同形状（`data{commentId, ok, suggestedReply, reason}`） |
| mall-admin | `POST /comment/{id}/ai-reply-suggestion` | 🔴 **后台登录态**（⛔ 不是 `/internal/**`，⛔ 不进网关白名单） | Feign `PortalCommentAiClient#replySuggestion` 转调；拿不到响应 ⇒ 造一个 `ok=false + reason=no-response`，**不**回 `ok=true` 空壳 |
| 浏览器（mall-admin-web） | 评价列表操作列「回复建议」 | 后台登录态（`utils/http.ts` 带 token） | 弹窗显示只读文本 + 一句「未保存」；`ok=false` 如实显示 `reason` |

三条硬边界：

- 🔴 **零写库**：三跳没有任何一处 `UPDATE pms_comment`。判据 = `CommentAiSuggestionTest` 与
  `AdminCommentAiReplySuggestionTest` 里的 `Mockito.verifyNoInteractions(dao)` / 无 mapper 桩（§17.4）。
- 🔴 **单用户点一次花一次钱** ⇒ mall-ai 侧 `max_tokens=4000 / 45 s` 沿用 `comment_analysis.py:64-73` 那把**一手读数**，
  portal 侧给这一路另配第二枚 `RestClient`（读超时 60 s，键 `mall.ai.comment-reply-suggestion.read-timeout-ms`）：
  ⛔ 不复用分析那枚 35 s 客户端 —— 那一跳会在模型还在等时被掐断，症状是「偶尔超时」，最难查的那种。
- 🔴 **不编的具体形式**（两条守卫都可账读数）：草稿里**每一串数字**必须能在「商品名 + 评价正文」里逐字找到，
  否则 `reason=invented-number:<那一串>`；禁词表（退款/补偿/保证/一定/好评返…）命中即 `reason=forbidden-promise:<那个词>`。
  产物会被复制进真实客服对话，所以这里是**黑名单守「不能说什么」**，不是提示模型「别编」。

### 17.2 失败面（五种分得开，⛔ 一种都不包装成「成功但平庸」）

| 情形 | `ok` | `reason` | 出处 |
|---|---|---|---|
| 正文为空（评价没内容） | false | `empty-content` | `reply_suggestion.py:73` —— 🔴 **一次模型都不打** |
| portal 取不到行 / 正文空白 | false | `no-content` | `CommentAiService#suggestReply` 早退，同样不打模型 |
| 功能没配 base-url | false | `disabled` | 同上（缺配置=这功能没开，⛔ 不是起不来） |
| 对面出的不合形状 | false | `no-json` / `unbalanced-json` / `bad-json:*` / `json-not-object` / `no-reply-field` / `too-short` / `too-long` | `parse_suggestion` |
| 通道断 / 超时 | false | 异常类型名 / `timeout` | mall-ai 与 portal 两侧各自收敛，⛔ 不抛回业务线程 |
| 后台那一跳没拿到响应 | false | `no-response` | `AdminCommentController#aiReplySuggestion` |
| `ok=true` 但文本是空白 | false | `blank-draft` | 🔴 本批判据抓出的真缺陷（见 §17.4），由 portal 自己起名 |

### 17.3 成本与读面

- `cost.CAPABILITIES` 注册了 **`reply_suggestion`**（`app/cost.py`）：⛔ 不注册就永远不在分账上，
  判据 `test_usage_is_recorded_under_its_own_capability` 专打这一条（变异 HG3 现证它会红）。
- 第七列 `ai_suspicion`（批257 写的）本批补上**读面**：`PmsCommentWithAi` 加 `aiSuspicion`，
  `dao/PmsCommentAiListDao.xml` 的列清单加 `c.ai_suspicion` ⇒ 后台评价列表 popover 多出「可疑」一行。
  🔴 前端 `aiSuspicionText(null)` 回「未判定」，⛔ 不回「正常」（`mall-admin-web/src/utils/commentAi.ts`）。
- ⚠️ §16 那条「`/openapi.json` = 12,226 B / **8 条路由**」是 2026-10-08 批243 的快照，本批加了
  `/analysis/reply-suggestion` ⇒ 复现那个读数要重新数（旧行按 AGENTS §2 不改）。

### 17.4 判据读数（批259 一手）

- `mvn -o test`：**BUILD SUCCESS / 58.58 s**，逐模块 32/0/**130**/37/**225**/0/10 ⇒ 门禁 **427 → 434**
  （+7 = portal `CommentAiSuggestionTest` 3→6、admin 新建 `AdminCommentAiReplySuggestionTest` 4 条）。
  上一档 427 是本轮早先（批257 主代码动过之后）复跑得到的数，见 `原 AI 能力设计 04` §8 与批259 日志。
- `mall-ai` pytest：**606 passed**（`tests/test_reply_suggestion.py` 12 条；本轮起点 594 = 批258）。
- `mall-admin-web`：`npm run type-check` 零错，`vitest run` **26 files / 198 tests 全绿**（`commentAi.spec.ts` 11→15），`eslint` 四个改动文件 0 报错。
- 六发变异逐发有牙（工装 `.qoder-tmp/w4-mutate.py`，逐条恢复后 sha256 相同）：HG1 摘禁词表 ⇒ 1 红；
  HG2 摘数字可核 ⇒ 1 红；HG3 摘记账 ⇒ 1 红；HG4 把 portal 的映射换成「照对面 `ok` 透传」⇒ **2 红**；
  HG5 把后台空壳的 `ok=false` 改成 `true` ⇒ 2 红；HG6 把前端兜底「未判定」改成「正常」⇒ 2 红。
- 🔴 变异轮自己产出一条**真缺陷**（不是判据缺陷）：`ok && !text.isBlank()` 只判了 `ok` 时，
  对面回 `ok=true, suggestedReply="   "` 会把三个空格当草稿递到后台弹窗 ⇒ 现在收成 `ok=false + blank-draft`。
  这条是新增判据 `blankTextUnderOkTrueIsStillRejected` 第一次跑就抓出来的（前四条判据都走早退分支，抓不到响应映射那一格）。

## 18. 意图分类**两层**与 `word-nearest` 这个新命中名（批263 · Wave A / A1 · 2026-10-10 · 零 LLM 花费）

- **契约变化只有一处**：`classify(text)` 现在先跑规则表（`RULES`），**整表落空**才跑第二档
  （`app/agents/intent_nn.py`，词面 TF-IDF 近邻）。返回形状没变 ⇒ 仍是 `(intent, 命中名)`，
  而命中名多了一个取值：**`word-nearest`**（进 `intent_rule`、进 SSE 的 `card`/trace 读数，
  `main.py` 那三处 `cs.get("intent_rule")` 一行没改）。消费侧若把命中名当**枚举**读，要把这一档算进去。
- **意图集没扩**：还是 `ORDER_INQUIRY / POLICY / PRODUCT / MARKETING / CHITCHAT` 五个。
  第二档⛔**不产生新出口** —— 兜不住就照旧 `(CHITCHAT, "default")`，与加这档之前逐字相同；
  锚点表里也**没有闲聊锚点**（判据 `test_nn_nevers_offers_the_chitchat_exit` 跑遍 2409 条自证）。
- 🔴 **全仓仍只有一处意图判定**（判据⑥）：阈值与回落都在 `classify` 里（`cs.NN_MIN_SCORE` / `NN_MIN_MARGIN`），
  `intent_nn` 只出候选排序、⛔ 不 import `cs`。加"第三档"（嵌入近邻、LLM 分类）也只许动 `classify` 这一个函数。
- **零花费的形状**：规则命中即回（现测 2409 条里 481 条走这一路，零第二档开销）；只有盲区句才付词面近邻的开销
  （纯 Python、进程内、无网络；建索引在 import 期，441 条 postings）。⛔ 这一档**不是模型**：
  同义不同字（"寄" vs "发"）它不认 —— 那一格归嵌入档，本战役按 §7.1 的零花费拍板没带进来。
- ⚪ **已知不动的两块**：① `misroute` 那族（「买的东西还没收到」含「买」⇒ 落 PRODUCT）是规则表**顺序 + 单字宽词**的
  结构性代价，第二层按设计碰不到它；要治得动 `RULES`，单独成批。② 光秃秃的名词/槽位值（「耳机」「500 以内的」）
  仍归 `pending_topic` 管，⛔ 不由分类器接（golden set 那三条同族判据钉着）。
- 一手读数与判据口径：`docs/testing.md` §82、`logs/2026-10-10-批263-意图分层与两千条问法集.md`。



## 19. 词面证据闸现在是**两档**（批264 · Wave A / A2 · 2026-10-10 · 零 LLM 花费）

- **契约没变形状，只变判据**：`has_evidence(query, text)` 仍是「任一档词面相交 ⇒ 有据」的布尔值，
  返回体、`reason` 取值（`no-evidence` / `no-hit` / `no-search` / `search-unavailable:*`）、
  以及三处调用面（`faq_tools.search_policy`、`shopping_guide.py:133`、`insight.py`）**一行都没改**
  —— 洞察面自带「判不了就不拦」的守卫，本批刻意没碰它（它现在成了冗余守卫，⛔ 但删掉会让纯 ASCII 查询在洞察面改行为）。
- **多出来的是第二档**：中文 2-gram 之外，再加 **ASCII 词/型号 token**（小写折叠、下限 2 个字符）与
  **`ASCII+汉字` 混排整词**（`T恤` / `4K屏` / `16G`）。补它的理由是旧档有一族查询**两档都出不了形**：
  `恤` 前站着 ASCII `T` ⇒ 汉字段只剩单字 ⇒ 旧档恒判无据 ⇒ 端到端只能答「没找到」
  （现测 999 条标注查询里这类 3 条 + 「599元以内的T恤」那一族 4 条，误杀 0.0100 → **0.0000**）。
- 🔴 **不是「见到英文就放行」**：ASCII token 没出现在文本里 ⇒ 照旧判无据。
  `evals/golden_set.json` 里那条 `evidence-ascii-query-cannot-be-judged` 已**改名**为
  `evidence-ascii-absent-is-no-evidence` —— False 的理由从「规则判不了（语言盲）」变成「词面确实没有」（真无据）。
- ⚠️ **代价是明写的**：同品牌、跨类目、中文段零重叠的一对（`Nike 冰箱` vs `Nike 男款运动鞋`）现在**会**放行 ——
  这是词面闸「任一档重合即有据」的既有语义（中文档同形），新档只是把同一尺度伸到 ASCII。
  现测代价：跨类目干扰档放过率 **0.0681 → 0.0717**；🔴 而 `noanswer` 那 111 条「该说没有」的查询 **0.0036 一字没动**。
  这条代价作为**一条 `is True` 的判据**钉在 `tests/test_evidence_gate_ascii.py`，⛔ 不是只写在本文。
- ⛔ 仍然**不是分数阈值**（§9 那条卡点没动）：新档同样是可解释、可离线判的词面重叠，不是 `score` 的门槛。
- ⚪ **同义词/同义折叠不在这一层**：量具现证折叠进闸是**净负**（`attr` 档 16812 条对题文档杀 15070），
  归处是归一层缓存键（`app/retrieval/service.py:115-117`「规范词进键、字面词进检索式」）= 下一件 A3。
- 一手读数与判据口径：`docs/testing.md` §83、`logs/2026-10-10-批264-词面证据闸ASCII档.md`。

## 20. 预算区间现在是**召回侧的前置闸**（批266 · Wave B / B1 · 2026-10-10 · 零 LLM 花费）

`normalize.py` 早就把 `500元以内 / 300到800 / 500以上` 解成 `price_min/price_max`，但这个数在批266 之前
**只进缓存键、不进请求体**。真正生效的预算闸在 A4 卡片的后筛（`app/agents/shopping_guide.py:174` 丢 `price > budget`）
⇒ 召回交上来的 top10 里混着超预算的位子，后筛把它们丢掉之后**常常凑不满 `limit`**。本批把归一层已解出的区间**下推成 ES filter**。

| 落点 | 改成什么 |
|---|---|
| `app/retrieval/service.py:149,156,158` | `HybridSearch.price_filters(face, normalized)` 造 `{'range': {'price': {'lte' / 'gte'}}}`；🔴 **两路都带** —— BM25 走 `bool.filter`（与 `publish_status/delete_status` 同一个数组 = AND 语义），kNN 走 `knn.filter` |
| `app/retrieval/es_hybrid.py:108` | `knn()` 新增 `filters` 形参；缺省 `None` ⇒ 请求体与改前**逐字相同**。⚠️ 商品面的 `publish/delete` **至今没接进 kNN**，那一格是 B2，⛔ 不在本批顺手做 |
| `app/retrieval/service.py:41`（`Face`） | 新增 `price_field`（商品面 = `price`，faq / comment = 空）：语料面自己声明有没有数值价格列，⛔ 不在调用处写 `if corpus == 'product'` |

四条口径：
1. 🔴 **为什么必须两路**：只筛 BM25 那一路时，超预算文档照样从向量路混进 RRF，而融合层分不出来源 ⇒ 变异 M2（kNN 那半摘掉）现证红 2 条判据。
2. **闸门按语料面**：`range` 打在未映射字段上会把**整面**筛掉（那是"筛没了"不是"筛准了"）。
   现库只读 `_count`（2026-10-10 12:0x）：`ai_product_vector` **20/20**、`ai_bench_product_vector` **10000/10000** 都带 `price` ⇒ 当下无存量缺口。
   ⚠️ 由此产生一条**新的失效模式**：不带 `price` 的文档从"有价格表达式的查询"里再也召不回来，而 ES 不报错 ——
   `importAll` / `jobs/embedding_job.py` 若哪天不写这列，症状是"带预算的问法搜不到东西"而不是异常。
3. **缓存键与请求体一起吃区间**（`canonical` 的第 3、4 段就是 `price_min/price_max`）：两个预算共用一项 = 拿 500 的结果答 300，
   而**指标读数不会暴露它**（命中缓存不产生新请求，ES 侧那道闸再严也量不出来）。判据 `test_different_budgets_do_not_share_a_cache_entry`
   钉"新预算重新问下游 3 发（BM25 + embed + kNN）、同预算再问 0 发"；变异 M6（键退回不吃区间）红 4 条。
4. **边界与后筛同一把尺**：下推发 `lte`（保 `price <= budget`）= `shopping_guide.py:174` 丢 `price > budget` 的同一边界，⛔ 两处不许分叉。

5. 🔴 **生产那一档的形状**（2026-10-10 12:2x，同一条隧道、**生产索引 `ai_product_vector` 20 条**，六条带预算的问法逐条对比，
   `.qoder-tmp/b266-prod-shape.py`）：`hits` 由「一律 10 条」降到 **3~8 条**（`500元以内的电视` 10→6、`300元以内的短袖T恤` 10→3、
   `2000元以内的笔记本电脑` 10→8），kNN 那一路同时从"随手给满 10 条"变成只给预算内的（10→3~7）⇒ **六条里没有一条被筛到 0**，
   但候选池确实变小（A4 卡片要 3 张，最窄那一格刚好 3 条）。⚠️ 这是 20 条语料的形状，⛔ 别当质量读数（质量读数只认一万条基准索引那份，
   `docs/testing.md` §85）；它证明的是「闸在真索引上同样生效，且没把商品面打死」。

⚪ **A4 那条路径本批没变**：`shopping_guide.build_query()`（`:99-103`）只拼 `scene + category`，槽位串里没有钱 ⇒
走 A4 的请求**依旧**只有卡片后筛那一道闸。本批改的是「检索口直接拿到带预算原话」那一类（`POST /retrieval/search`，`app/main.py:361`）与评测器。
⚠️ 反向的新代价：凡是打**商品面**且含「X 到 Y / X 以上」写法的问法，现在会被按**价格**解释并筛进该价位（归一层本就这么解，只是过去不影响召回）。

读数（同一份 999 条 × 同一枚一万条基准索引）：`price` 档 `precision@10` **0.4745 → 0.9145**、`nDCG@10` **0.4756 → 0.9343**、
`MRR` **0.6190 → 1.0000**、零命中查询 **9 → 0**；`colloquial` 档 `precision` **+30.37%**；🔴 其余七档**逐条读数一字未动**，`noanswer` 仍 `0.0`。
机理栏（top10 里超预算文档）**730 条 → 0 条**。口径、判据与变异见 `docs/testing.md` §85。


## 21. kNN 那一路现在也带**在售闸**（批267 · Wave B / B2 · 2026-10-10 · 零 LLM 花费）

`bm25()` 一直带 `publish_status=1 / delete_status=0`，而 `knn()` 到批266 只接到了**价格**闸
⇒ 向量路照旧把下架/已删商品交进 RRF（`原 AI 能力设计 04` §7.2 blast radius 第 4 条登记的那一格）。本批把两路的闸并成**同一份**。

| 落点 | 改成什么 |
|---|---|
| `app/retrieval/service.py:149-151` | `gates = [*face.filters, *price_filters]` —— 🔴 **一份闸门喂两路**（两路各写一遍表达式就允许它们分叉） |
| `app/retrieval/service.py:158,160` | BM25 与 kNN 都传 `filters=gates`（旧：kNN 只传 `price_filters`） |
| `app/retrieval/es_hybrid.py:108` | ⛔ 逻辑一行没动；docstring 里"商品面的 `publish/delete` 至今没接进 kNN"已是过期事实 ⇒ 换成"由调用方传，⛔ 别在这里写第二份默认值" |

四条口径：
1. 🔴 **`knn.filter` 传数组是 AND 语义** —— 这条不是从 `bool.filter` 推的（不是同一个对象），是只读现证：
   往基准索引同传三把**自相矛盾**的闸（`publish_status=0` 且 `publish_status=1` 且 `delete_status=1`）⇒ **0 命中**；
   两把在售闸同传 ⇒ 回读 10 篇全部 `1/0`；再叠 `range lte 300` ⇒ `overBudget=0` 且 `nonLive=0`（`.qoder-tmp/b267-knn-and.log`）。
   ⇒ 所以"补 filter"是真闸，不是"看着像筛了"。
2. **按语料面自动生效，空表就一个字都不发**：faq / comment 面 `face.filters` 为空 ⇒ `gates` 为空 ⇒ kNN 请求体**连 `filter` 这一栏都不出现**
   （与批266 之前逐字相同）。判据 `test_faq_knn_leg_still_gets_no_filter_key_at_all` 带"同一条问法打商品面必带闸"的阳性对照。
   ⚠️ 反面形状也钉住了：变异 M5（`if filters:` → `if filters is not None:` ⇒ 对空数组发 `'filter': []`）**红 1 条**。
3. ⚪ **生产索引上今天量不出位移**：`ai_product_vector` 20 条的只读 census = `publish_status!=1` **0** 命中、`delete_status!=0` **0** 命中、
   `publish_status` 字段缺失 **0** ⇒ 全部在售，这一格是**预防性**的。会真咬人的形态是"ES 里留着下架品"
   （`jobs/embedding_job.py:220-221` 今天把这两列硬编成 `1/0`，且对齐作业"多的删掉" ⇒ 存量要等下架联动改口径才会出现）。
   六条真问法带闸/不带闸都回 **10** 条命中（⛔ 没把商品面打死）。
4. ⚠️ **新增失效模式（与批266 那条同族）**：哪一天 `publish_status/delete_status` 不再被写（字段缺失或值不是 1/0），
   带闸的 kNN 会把那些文档**全部召不回来而 ES 不报错** —— 症状是"向量路搜不到东西"，不是异常。现两面覆盖率 100% ⇒ 当下无缺口。

读数（同一份 999 条 × 同一枚一万条基准索引，全表见 `docs/testing.md` §86）：机理栏 **kNN 腿非在售 352 → 0 / top10 席位 198 → 0 / 受影响查询 181 → 0**；
`precision` 总体 **0.5911 → 0.6021（+1.86%）**、`knnLegPrecision` **0.5856 → 0.6078（+3.79%）**、`bm25LegPrecision` **一字不动**（那一路本来就有闸）；
`exact`/`typo` 两档 nDCG **−0.97% / −0.68%** —— 已证是**筛除的真后果不是近似噪声**（一枚"什么都不排除"的 filter 打在 40 条真嵌入上，与不带 filter **40/40 逐字相同**）；
代价栏 `zeroHitCases` **154 → 154** ⇒ 没有一条查询被筛到空。
🔴 ⛔ 本批**没达到**战役验收门槛① 的"目标切片相对涨 ≥5%"，而且在这份语料上**任何修法都到不了**：非在售总共只占 `198/(999×10) = 1.98%` 的席位，
那就是 precision 的全部可用空间，实测拿到 **56%**（1.10 / 1.98 个百分点）。门槛与靶子的这条不匹配登记在 §86 与 `原 AI 能力设计 04` §7.5，裁量归用户。
## 22. 向量对齐作业现在**批量**嵌入（批268 · Wave B / B3 · 2026-10-10 · 零 LLM 花费）

行为面改了一处、没改两处，运维与调用方要按这个口径读：

- **改了的**：`jobs/embedding_job.py` 的三张面（商品面 + faq/comment 共用的 `align_chunks()`）现在一次问一批向量 ——
  `Embedder.embed_many()` 走 `POST /api/embed`（`input` 传数组），一片 **64** 条（`app/retrieval/embedding.py:18` `EMBED_BATCH_SIZE`，
  取值来自批252 实测最优档：bs=32 57.93 / bs=64 67.02 doc/s）。⛔ 这不是 Nacos 键（D22 授权范围里没有），改它要走批次。
- **没改的**：① 检索热路径 `/retrieval/search` 仍是**一条查询一次** `/api/embeddings`（`app/retrieval/service.py:159`）——
  一条查询没有"批量"这回事，硬套只会多一层分片；② 向量索引的**写入**段仍是逐条 `PUT /_doc/{id}?refresh=true`
  （一批只动一个点；`_bulk` 那一档登记成 B3b 的候选，见下）。
- 🔴 **新的失效模式（读代码时容易漏）**：批量端点回来的 `embeddings` 是**纯位置数组** —— 第 i 条向量归第 i 条文本文本，
  响应里没有任何 id 可以对账。错一位的后果是静默的（文档照样拿到 1024 维向量、`src_hash` 查重照样过、ES 照样 201），
  而它坏掉的是**向量检索本身**。⇒ 两道 fail-loud 闸守在 `embedding.py`：回来的**条数**必须等于送出条数、每条**维度**必须 1024；
  位置对应关系本身不靠断言靠实测（批268 用真 ollama 量：1000 条逐位余弦 min = 1.000000，交叉最大 0.948515，40 条 argmax 身份核对 0 错）。
- **失败形状**：一整趟里批量请求失败 ⇒ 抛，且**一条都不写、一条都不删**（`gone` 那段排在批量之后）。
  这比改动前更保守：原先第 k 条失败时前 k−1 条已经落库了。⛔ 没有"自动退回逐条"这回事 ——
  老版 ollama 没有 `/api/embed` 时作业会明确失败（`404` 那一支有判据钉着），因为静默退回会让"批量已落地"这条读数变假。
- **吞吐读数（落码后实测，不是批252 的探针数）**：真生产链路 `run_tick`（源 = 云机 `pms`，`_count` 现证 20 条根文档）
  嵌入段 **7.1 → 35.37 doc/s**（整趟墙钟 3.84 → 1.45 s）；1000 条同 seed 那一档 **5.78 → 68.73 doc/s（11.9×）**，
  16 片，写临时基准索引 `_count` 对账逐条相等。
- ⚪ 剩下的那堵墙换了位置：后档墙钟里 **61% 在嵌入之外**（0.88 s / 1.45 s），就是逐条 `PUT ?refresh=true`。
  `_bulk` 那一档在 bench 侧早已现证 270~355 doc/s（批261）⇒ 要不要把它接到生产，归用户/下一槽排期。

取证：`logs/2026-10-10-批268-批量嵌入落码-生产链路7.1到35.4doc每秒而位置对应关系实测钉住.md` + `docs/testing.md` §87。

## 23. 向量对齐作业**写入**段换 `_bulk`（批274 · Wave B / B3b · 2026-10-10 · 零 LLM 花费）

接 §22：那一批只动了**嵌入**一侧（§22 明说"写入段仍是逐条 `PUT ?refresh=true`……归用户/下一槽排期"）；
用户 2026-10-10 20:0x「按推荐做」放行后本批把写入段也换了。

- **改了的**：`run_tick`（商品面）与 `align_chunks()`（faq/comment 共用核心）的写入走一次 **`_bulk`** ——
  `need` 的 upsert 与 `gone` 的 delete **合成一批**（NDJSON 混批），分片 `_BULK_CHUNK = 1000`；
  写后**显式 `POST /{index}/_refresh` 一次**。⛔ `_update` 的 payload 就地补齐**没动**（仍逐条，它不在本批的"一个点"里）。
- **读数（真 ES 三档 × 1000 条）**：逐条 `PUT ?refresh=true` **51.9 doc/s** vs `_bulk` **2193 / 2270 doc/s**（**42-44×**）；
  可见性延迟：逐条 10 ms｜`_bulk` 自动 refresh 130 ms｜**`_bulk` + 显式 refresh 16 ms**（与逐条档同量级）
  ⇒ 判据⑤-4「≤60 秒可见」**不受影响**（这条曾是把 B3b 挂"归用户"的理由，现由读数消解）。
  整 tick 对读（真 ES + 假源 + 假 embed，1000 条）：`24.75 s → 0.87 s`（**28.4×**），幂等档两版同为 ~0.5 s。
- 🔴 **失败形状与 §22 不同（⛔ 别混着引）**：`_bulk` 是**部分成功** —— `errors=true` 时前几条可能已写入 ⇒
  fail-loud 抛（带失败条目）、已写的**不回滚**、失败的那些因 `src_hash` 未对上在**下个 tick** 重刷（自愈，判据带阳性对照）。
  §22 的"一条不写一条不删"仍然只属于**嵌入失败**那一支（写段压根不到）。
- 判据 740 → 744、变异 4 发逐发有牙：见 `docs/testing.md` §93。
  取证：`logs/2026-10-10-批274-B3b-写入段换bulk-三档实测42倍且可见性16ms.md`。

## 24. A4 的检索式现在可以被**上一轮的改写**替掉（批288 · Wave B / B6 案 A + 案 C · 零新增 LLM 调用）

**对外形状没有新增任何东西**：还是 `delta×N + done`，还是 `card`/`ask` 那些帧。变的是**发给检索的那一句**，以及多了一条用户看不见的协议行。

- **协议行**：A4 导购轮（图里走过 `shop` 节点、且这一发本来就要调 LLM 的那一支）的 system prompt 尾部多一段指令，
  要求模型在正文前单独输出一行 `<rewrite>一句脱离上下文也能独立检索的中文问法</rewrite>`。
  这一行**由应用层截获**（`app/agents/query_rewrite.py:HeadStripper`），⛔ 不进用户可见流、⛔ 不进卡片。
- **生效时机**：**下一轮**（案 A 的定义）。存的是 `thread_id → (话题指纹, 改写式)`，**一轮有效**（取走即摘），
  话题指纹**只看 `category/scene`**（budget 变不算换题 —— 「那有便宜点的吗」正是最常发生的一轮）。换题即当噪声丢掉。
- **出口唯一**：改写式只从 `shopping_guide.recommend(query_override=…)` 这一个口子进（`cs.py` 里 `recommend(` 仍只有一处）。
  下游**一字不破**：`has_evidence` 词面闸照拦（改写把词面改没了就会被拦，这是特性）、归一与缓存键照常走 `normalize_query`。
- **降级三档**（⛔ 任何一档都不许把这一轮变成 500，也不许吞正文）：
  ① 模型不按协议（没吐这行）⇒ 缓冲到上限即**原样放行**，本轮无改写，检索式逐字等于今天的行为（`build_query`）；
  ② **首选案 C（零 LLM 补全）**：画像里有话题就按它补 —— 批291 四档实测同一张 bench 索引：
     `raw` nDCG@10 = 0.0000（59/59 全零）/ `c` = 0.0950 / `a` = 0.0582 / `gold` = 0.0950 ⇒ **C 与锚点逐值相同、A 总体 -38.7%**，
     所以 `shop_node` 的取值顺序是 **C 先、A 后**（`docs/testing.md` §97）。案 A 只在 **C 补不出来**时才被采用
     （画像为空，或本轮判为换题）—— 它的定位缩到「画像里没有可补的东西」那一档，⛔ 不作首选但不删（零新增调用）。
     认两种形状：话里有指代/省略词（「这个多少钱」「那有便宜点的吗」）=> 用画像的**类目+场景**补；
     「通勤的呢」这种**场景省略** => 类目取画像、场景取这句话里那个词（⛔ 不用画像里的旧场景）。
     🔴 **换题守卫**：本轮话术里抽得出的类目与画像类目不一致 ⇒ 判换题、**回空**（批289 现证：没这道守卫时
     多轮集 12 条换题负类里有 3 条被旧话题污染）；画像里没类目也回空（⛔ 不编品类）。
  ③ 模型只吐协议行、正文 0 字 ⇒ 复用批224 那条**降级话术**形状（`delta(FALLBACK_TEXT)` + `done(fallback, aiFallback=true)`），⛔ 不出空气泡。
- **零新增调用**是这一案的成立前提：`app/main.py` 的 `stream_text(` 处数仍为 **1**（判据把它钉死，见 `docs/testing.md` §94），
  且 `query_rewrite` 模块内 ⛔ 没有任何 LLM/HTTP 客户端 —— 它只解析文本与缓存。
- **A2 搜索热路径不受影响**：`rewrite_expected` 门只认 A4 的 `agent_path`，闲聊/政策/工单/营销轮的 prompt 一字不变。
- **日志红线**：只记 `len` 与 `sha8`，⛔ 不记改写全文与用户原话（与 §3.4 画像不进快照同族）。

**效果那一层仍未证**（纸面方案 §5 第二层）：999 条标注集批量改写（≈60 万 token）→ 用 `jobs/bench_eval.py` 比"改写集 vs 原话集"，
目标切片 `paraphrase` / `colloquial`，门槛照 §7.3 门槛①。那一枪要花钱，**仍冻结等用户拍**（含日闸值给谁定）。

## 25. A4 那一跳现在能报「慢在哪一段」（批293 · 战役 C1 · 观测位）

**行为事实**：检索链六段（归一 / BM25 / 嵌入 / kNN / RRF / L1 精排）的分段延迟有了**可复跑的取法**与**一份落盘档案**，⛔ 不再是"感觉精排慢"。

- **量具**：`mall-ai/probes/p13_stage_latency.py`（独立进程，按 `app/retrieval/service.py:154-207` 的**同一段划分与同一执行顺序**各跑一次并各自计时）。
- **档案**：`mall-ai/bench/out/stage_latency.json`（逐档 P50/P95/P99 + `recall`/`numCandidates` + 环境三件版本 + 冷启动单列 + `caseTypes` 抽样构成）。
- **口径与逐格读数**：`docs/operations/ai-stage-latency.md`（§1 四条口径、§3 表、§4 四句结论、§6 复跑命令）。
- 🔴 **观测面边界（写进契约，免得下一个人拿它当用户延迟）**：
  ① 只量**本机三件**（ES 9200 / ollama 11434 / L1 sidecar 8011），⛔ 不含网关、Java 会话、公网与 SSE 首字节（那一路的观测位在 `app/main.py:994` 的 `first_token_ms`）；
  ② 探针**绕过 `QueryCache`**（`service.py:183-188`）⇒ 报的是未命中路径，线上同会话重复提问比这便宜；
  ③ 装精排与否**改变候选宽度**（`service.py:166`）⇒ 跨档比数之前先比 `recall` 与 `numCandidates`；
  ④ `rerank_off_wide` 那档是**生产不存在的组合**（不装精排却拉宽池子），它的用途只有一个：把"池宽"从"精排本身"里剥出来，⛔ 不许当生产读数引用。
- ⚪ 本批**零生产代码改动**（`app/` 一行没动）⇒ 线上请求体与响应帧逐字不变；判据 ⑧ 用源码守卫钉住这条（`tests/test_stage_latency_probe.py::test_probe_touches_nothing_on_the_hot_path`）。

## 26. 成本账的可观测口径（批294 · 战役 C2 顺带入册）

**这一格说的是"钱怎么记、怎么读"**，⛔ 不是新能力。落点 `mall-ai/app/cost.py`（`LEDGER` 单例）+ 六处 `record_usage` 调用点。

1. **档位是封闭的 8 + 2**：`chat / insight / comment_analysis / text2sql / marketing / rerank_l2 / summary / reply_suggestion`（`app/cost.py:24` 的 `CAPABILITIES`），另加 `judge`（nightly 的 LLM-as-Judge 裁判那一发，**评估侧自己的开销**，⛔ 不并进被评能力）与 `unknown`（未注册的标签落这一档并 WARNING，⛔ 不吞、也不并进已登记能力 —— "看起来没用过"是最坏的读法）。
   🔴 新能力必须**同批注册进这个元组**：`reply_suggestion` 那格的注释写的就是这件事（只回文本、零写库，但照样花钱）。
2. **`无usage` 单列**（`calls_without_usage`）：一发请求停在首 token 之前 ⇒ `usage` 不回填，**账上 0 ≠ 没花钱**。每一档打印都带 `(无usage=N)`，⛔ 不许有人把 N>0 的那档当"这档免费"。
3. **⛔ 不发明单价**：没配单价时逐档打「未配单价 ⇒ 不折算」，判据钉死（`tests/test_cost_ledger.py:99`）。要换算必须由用户给数（本仓在册的只有 StepFun 那一档 in 0.7 / out 2.1 元每 1M，来源是 `jobs/query_rewrite_batch.py` 的闸），且报告要写明"这不是账本给的数"。
4. **打印必须取新鲜账**：`jobs/nightly_eval.py:711` 现取 `LEDGER.summary_text()`，且**源码位置必须晚于**结构化段（`await run_structured(`）的最后一处。判据 `tests/test_nightly_eval.py::test_22_...` 钉这条顺序（变异 M6 打快照 / M7 挪位置 ⇒ 各 1 红）。
   历史代价：批249 那枪「日志 17 发 vs 打印 12 发」，缺的 5 发就是快照外的结构化段（t2s 2 + ca 2 + rerank_l2 1）。
5. **本批的活体对账**（口径③ 与 ④ 的同一次现证，`docs/testing.md` §99）：枪日志 completion 2xx **19 发** == 打印面逐档相加 **19**（`chat 2 / insight 2 / text2sql 2 / comment_analysis 2 / marketing 2 / rerank_l2 1 / judge 8`），每档 `无usage=0`；`prompt 4,552 / completion 16,275 / total 20,827`，其中 `judge` 占 51%。
6. **日/轮闸**：`NightlyBudget`（每晚 1 轮 + 单轮上限）+ `mall-ai/.nightly_runs.json` 的当日 marker 由 `main()` 自己加，⛔ 人或 agent 都不许改这个文件凑数（读了它只能得出"今天还没跑/已跑过"）。L2 那一侧另有五道闸（并发 / 日发数 / 日 token / 单发 / 单次等待，`app/config.py:74` 那一段），装配日志会打出现值（本枪现证 `并发≤5 日发数≤200 日token≤300000 单发≤2000 超时=12.0s`）。
7. **钱闸的停因必须穿得出去**（批311）：`LEDGER.record()` 越线时抛 `BudgetExceeded`（口径是**只 raise 不 exit**，调用方要把已花的钱如实报出来）—— 但这个前提是**它到得了调用方**。原先 **7 处"模型持有人"**（`text2sql` / `insight` / `summary` / `comment_analysis` / `marketing` / `reply_suggestion` / `rerank_l2`）都用 `except Exception` 收敛成各自的 `XxxUnavailable` ⇒ 真越线时停因被读成「模型不可用」（正是本仓最忌的错归因，同族：`无usage` 那格、"环境失败不许当 0 分"）。现在 7 处都在宽 except **之前**加了 `except BudgetExceeded: raise`；守门判据 `tests/test_budget_gate_survives_holders.py` **从源码现读**"会记账的模块"逐个断言（阳性对照 ≥7），⇒ 新增第八枚持有人会被当场拦下（批303 的教训：第七枚 `text2sql` 是 grep 才找齐的）。⚠️ `app/main.py` **不在名单内**且理由入判据：它是端点边界，`except Exception ⇒ 200 + 降级` 是显式契约（`:877/918/999` 的注释），且钱闸缺省关闭（`_max_cny=0`）⇒ 生产路径永不触发。


## 27. 零结果率 / 降级率的观测位（批295 · 战役 C3）

**这一格说的是「降级和零结果怎么按原因读出来」**，⛔ 不是新能力。分类名全部来自现有码（⛔ 一个都没新造）：
账本六档 `app/problem_ledger.py:33` 的 `KINDS` + 每轮日志的 `finish=` + 检索行的 `rerankApplied=/rerankReason=`。

1. **取法 = 一条命令**：`mall-ai/jobs/problem_stats.py`（只读；`--ledger` / `--log`（可重复）/ `--since` / `--json`）。
   口径与逐档读数在 **`docs/operations/ai-fallback-observability.md`**，判据口径在 `docs/testing.md` §100。
2. 🔴 **两个来源不是可选项**：账本只装「没按设计走」的轮（⛔ 限流、scope 被拒、`*-not-found` 都刻意不进账，
   理由写在 `app/main.py:290` 与 `app/agents/cs.py:242`）⇒ **零结果率压根不在账本里**，只在每轮日志行
   （`app/main.py:928`）里。而账本里某档的 `0`，只在该窗口内**有别的档被记下来**时才可读成「没发生过」，
   否则一律读成「没量到」—— 报表会把这行区别直接打出来（`🔴 阳性对照…`）。
3. **`X-AI-Fallback` 与 `done.aiFallback` 同义，但有边界**（B-F6 原口径的精确化，本批活体现证）：
   头还发得出去的四档（`channel-degraded` / `first-token-fail` / `policy-channel-unavailable` /
   `shop-not-found`）两边**同真**；`llm-empty-reply` 与 `mid-stream-error` 那一档**头随首帧已发出、补不了**
   ⇒ 头缺席而帧 `aiFallback=true`（`app/main.py:1089` 那句）。⛔ 率按帧算、告警按头算，两边都不许单看。
4. ⚠️ **精排未配时每个 A4 导购轮都标 `turn-degraded`**（`app/agents/cs.py:377` 的 `reranked is False`）⇒
   这一档里「能力没装」与「通道坏了」混在一起，而账本行**没有** `rerankReason` 字段可分。
   要合上得给 `PROBLEMS.record("turn-degraded", …)` 补一个现有码的字段 ⇒ ⛔ 不在本批塞，单独成批。
5. ⚪ **`rerankApplied=false` 本身不是降级**：本批 P1 那一枪头与帧都假、检索照常回 5 条 `hits` ⇒
   它是能力档位（现值：dev 配置里 `mall.ai.rerank.base-url` **未配** ⇒ `rerankReason=None` 读作「没装」，
   ⛔ 不是「装了但坏了」）。⛔ 不许把它并进降级率的分子。

## 28. MallOps 网关入口 `POST /ops/diagnose` + SSE `GET /ops/diagnosis/{runId}/events`（MO-M7c · 2026-10-16 落码）

**这一格是 04 §C0 与 §C1 在 mall-ai 侧的落点**（卡 M7 白名单：新建 `app/routes_ops.py` + `main.py` 追加一行 `include_router`）。两跳形制：

| 跳 | 路径（直连 `:8000`） | 鉴权 | 入参 → 出参 |
|---|---|---|---|
| mall-ai 内部 | `POST /ops/diagnose` | `X-Mall-Internal-Token`（D41，缺/错 ⇒ **真 401** `code:40101`，形制照 `main._internal_token_matches`：`hmac.compare_digest` + 缺配置 fail-closed） | `{run_id}` → **202** `data{run_id, dispatch}`。**P2 降级**：派发挂点 `app.state.ops_diagnose_dispatch` 未装配 ⇒ `dispatch:"cli-p2-degrade"`（由 CLI `jobs/ops_diagnose.py --run-id N` 承担，04 §C0 明文允许） |
| 前端（经网关 `/mall-ai/**`） | `GET /ops/diagnosis/{runId}/events?ticket=` | **一次性票据 `ticket`**（URL 查询参数；A3 签发，**复用 AI 票形制** `resolve_ticket`） | **SSE**（04 §C1 词表 v1.2，17 类；帧形制见 §2）。帧带 `id:{seq}`、`Last-Event-ID`=seq 重放、`event_class=1` 过滤；终态关流；票通道不可用 ⇒ **503** `code:50300` |

六条硬口径：

- 🔴 **先落库再推流**：事件真源 = `ops_diagnosis_event`（append-only，`UNIQUE(run_id,seq)`）⇒ 流的每一帧都是**读库重放**（`SELECT … , create_time WHERE run_id=%s AND seq>%s AND event_class=1 ORDER BY seq`），⛔ 不订阅进程内缓冲；断线/重启后从事件表重放（04 §C1 v1.4）。
- 🔴 **`Last-Event-ID` = `seq`**：帧带 `id:{seq}` ⇒ 浏览器断线自动回传游标续传；游标早于最小 seq 从 1 重放、靠 `id` 去重。
- 🔴 **重放帧 `ts` 来自事件 `create_time`**：`_frame` 取事件行的 `create_time`（本地时间 ISO 字符串）填 `data.ts`，⛔ 用读取时刻冒充原始发生时间；缺 `create_time` 时才回退读取时刻。实时帧 `data.setdefault` 语义不变——payload 已带写入时 `ts` 时不被覆盖。
- 🔴 **只发普通诊断事件**：`event_class=1`；⛔ 预算账务事件（`event_class=2`）**不进 SSE**（成本账走 CLI/账本，别混进前端流）。
- 🔴 **`tool.completed` 载荷补来源与状态**：保留旧键 `agentId / tool / digest / ms`（外加 `runId` 外壳），新增可选键 `dependency / ok / attempts / round / phase / evidence_id`；发射处从 `result["tool_results"]` 行取值，缺 `dependency` 时按 `ops_tools._dependency_of(tool)` 补齐；`round=0` ⇒ `phase="initial"`、其余 `"followup"`（与终态 `step_trace` 同口径）；失败工具 `ok=false`、重试 `attempts>1` 如实下发，无证据时 `evidence_id=null`；终态 `step_trace` 形状不变。
- 🔴 **`llm.completed` 模型调用级事件（W-P4）**：每次实际发出的模型调用一条（含协调器/分析师回喂重试与 length 重试；预算预留被拒或取消未发出调用时不发）。载荷键 `agentId / role / stage / model / promptTokens / completionTokens / totalTokens / latencyMs / finishReason`，可选 `costCny / pricingVersion / pricingReason / promptDigest / responseDigest`；角色 `COORDINATOR / INVESTIGATOR / ANALYST / PLANNER`，阶段 `coordinate / analyze / plan_draft / investigate / followup`。无 usage 时三个 token 字段为 `null`（⛔ 0），异常/取消路径 `finishReason="error"`、耗时照记、token 记 null；费用按运行时单价折算，无单价时 `costCny/pricingVersion=null` 且 `pricingReason="unpriced"`（⛔ 造数）；⛔ 不保存提示词或响应原文，只存 sha256 前 12 位 digest。`/agents` 的 `tokens` 按 `agentId` 累加 `totalTokens`（无事件或无 usage 保持 null）。
- 🔴 **终态关流**：`diagnosis_completed` / `run_failed` / `run_cancelled` 一出现即 `return`（⛔ 不再空轮询）。票通道不可用（`PortalUnreachable`）⇒ **503** `code:50300`（本通道无内容可降级，与 `/chat/stream` 的降级路不同）。

⚠️ 事件类型不在 §C1 词表 ⇒ 仍按原样推（⛔ 不丢帧），只落一条 WARNING（词表是前端消费契约，服务端不擅自改词）。

🟡 **本批零服务**：判据全在 `mall-ai/tests/test_ops_routes.py`（**22 条**，ASGI + 注入事件源，⛔ 不起真定时器/真库）⇒ **live SSE 真流读数**（真票 + 真库 + 断线续传）与「票据一次性/60s/二次连接拒绝」归前端 `ops-sse.spec.ts`（卡 M7 步骤 4），留部署面。

## 29. M12 跨域工作流三口 `POST/GET /ops/workflows`（MO-M12wf-7 · 2026-10-19 落码）

**这一格是 M12 跨域工作流在 mall-ai 侧的运营入口**（卡 M12 / 03 §3.11/§3.12 两表 + 状态机/落库层/编排循环
MO-M12wf-3~6 已全绿，本批只做 HTTP 接线）。**三 path 四操作**：

| 操作 | 路径（直连 `:8000`） | 鉴权 | 入参 → 出参与守卫 |
|---|---|---|---|
| 建 run | `POST /ops/workflows` | `X-AI-Ticket`（缺/坏 ⇒ **401** `code:40101`） | `{incident_id, order_id, scenario?, step_params?}` → **202** + `Location: /ops/workflows/{id}`；`data{run_id, run_no, scenario, total_steps, actor}`。守卫：场景未登记 ⇒ 400 `code:40001`；`step_params` 形状错 ⇒ 400（本口**只验形状不落库**，权威载体是 tick 口）；incident 不存在 ⇒ **404** `code:40400`；同一 incident 已有活动 run ⇒ **409** `code:40900`（03 §3.11 查询兜）；DB 不可用 ⇒ **503** `code:50301` |
| 列 run | `GET /ops/workflows` | 同左 | `data{runs:[…]}`（id 倒序；投影列 = id/run_no/incident_id/order_id/scenario/status/current_step/total_steps/outcome_code/create_time/finished_at；恢复三件套⛔不进运营面；DATETIME 出 ISO 串） |
| 详情 | `GET /ops/workflows/{id}` | 同左 | `data{run, steps}`（steps 按 step_no 升序，含 plan_id/execution_id/idempotency_key/verify_result）；run 不存在 ⇒ 404 `code:40400` |
| 推进 | `POST /ops/workflows/{id}/tick` | 同左 | `{step_params?}` → `data{run_id, kind, step_no, detail, actor}`；kind 词表 = CREATED_PLAN / WAITED_APPROVAL / WAIT_VERIFY / STEP_SETTLED / RUN_DONE / RUN_BLOCKED / TERMINAL / PARAMS_MISSING / PLAN_COLLISION / ACTION_DISABLED（冻结，⛔ 自造） |

五条硬口径：

- 🔴 **actor 只从会话取**：票的 `sessionId` 进日志与回显；请求体自报 `actor`/`created_by` 一律被 `extra="ignore"` 丢弃（判据钉死：塞 `self-reported` 回显仍是票会话）。mall-ai 无 Sa-Token，**票就是登录态**（Java 侧叫 Sa-Token 会话的那条链的下游等价物）。
- 🔴 **tick 不新增任何执行语义**：就是 `ops_workflow_runner.tick` 的 HTTP 包装 —— 仍**一步一计划**、每步仍走各自审批、**从不调网关执行口**、从不跳过审批；未启用动作 fail-closed ⇒ `ACTION_DISABLED`（该步停住等人，⛔ 编排层代起计划）。
- 🔴 **读写分账号**：读走 `ops_reader`（G-01/G-88/G-89）、写走 `ops_writer`（G-90~G-93）；DSN 走 `MALL_OPS_*` 环境变量、口令 fail-loud（形制照 §28 的事件源）。
- 🔴 **一 incident 一活动 run**：建 run 前用 ops_reader 查 incident 存在 + 无 `status IN (1,2)` 的活动 run（03 §3.11「由编排层在读时判」的**人工入口落点**；CLI `jobs/ops_workflow.py create` 是低层过程入口、不做这道门）。
- ⚠️ **形状注记**：鉴权在处理器内（与 `POST /ops/diagnose` 同形）⇒ 匿名 + **合法体** ⇒ 401；匿名 + 畸形体 ⇒ 422（pydantic 先跑）。本面是内网口，端点存在性非秘密，按此形制。

🟢 **判据**：`mall-ai/tests/test_ops_workflow_routes.py` —— 零服务档 **21 格**（契约形状 / 四口缺票 401 / 坏票 401 / 404 / 场景 400 / 参数形状 400 / 身份只从会话取 / DB 不可用 503 / **双轨 3 格：服务轨（内网令牌+可信 actor 头，MO-M12wf-9）/ 缺 actor 回退 svc:admin-proxy / 错令牌不回退票通道**）+ 真库档 **3 格**（`MALL_OPS_TEST_MYSQL` 指向一次性容器；incident 不存在 404 / 建后步全 PENDING 双对账 / tick 后 ACTION_DISABLED 且零 plan 行 / 反复 tick 幂等）。**四刀变异各恰红**（未登录门 / incident 门 / Location / actor），字节还原后复绿。

🔴 **契约面落点说明（与交班说明的一处偏差，如实记）**：交班说明要求把三 path 加进 `docs/api/ops-api.yaml`，但该文件被**活门禁** `OpsApiProjectionGateTest.yamlPathsMatchControllerMappings`（mall-admin，跑在默认 `mvn -o test` 里）与 **mall-admin 控制器映射双向钉死** —— 无控制器的 path 加进去即破门禁（实测：加完门禁 650 → 1 红）。三 path 由 **mall-ai 承载**（`app/routes_ops.py`），按本仓既有形制（§28 的 `/ops/diagnose`、SSE 两口同样只在 ai.md 记、不进 ops-api.yaml）改记本文件 §1 表 + 本节。若将来要 admin 侧代理口（Sa-Token + Feign 转调），那是**另一批**（带 `OpsWorkflowController` + 控制器映射自然进 ops-api.yaml + 守卫重生成快照）。

## 30. 人工建计划起草口 `POST /ops/repair-plans/draft`（P1-1 · 2026-11-20 落码）

**这一格是 P1-1 人工建计划在 mall-ai 侧的落点**：admin 的 `POST /ops/incidents/{incidentNo}/repair-plans` 只做代理，真正的计划写入仍由本口用 `ops_writer` 的 9 列 INSERT 完成；admin 对 `ops_repair_plan` 仍无 INSERT/UPDATE。

| 项 | 值 |
|---|---|
| 路径 | `POST /ops/repair-plans/draft`（直连 `:8000`） |
| 鉴权 | **只认内网令牌** `X-Mall-Internal-Token`（缺/错 ⇒ 401 `code:40101`）；`X-Mall-Actor` 仅令牌有效时采信；浏览器票不适用（admin 代理是唯一入口） |
| Header | `Idempotency-Key` 必填（≤96） |
| Body | `{incident_no, action, params?, reason}`；请求体自报 actor/created_by 被 `extra="ignore"` 丢弃 |
| 成功 | 200 `{code:200, data:{plan_id, incident_id, incident_no, version, action, risk_level, status, created_by, replayed, audit_written}}`；`status=1 PLAN_READY` |
| 拒绝 | 400 参数/幂等键/reason；404 事件不存在；409 事件非活动态/动作未启用/只读/已有活动计划/幂等键复用；503 DB 不可用 |
| 边界 | 只起草 PLAN_READY；不审批、不执行、不调 LLM；写入者仍是 mall-ai `ops_writer`；审计 `action=PLAN_CREATE`、`event_key=plan-create:{incidentNo}:{Idempotency-Key}` |

判据：
- `mall-ai/tests/test_ops_manual_plan.py` **20 格**（参数契约 / 活动态 / 未启用 / 只读 / 已有活动计划 / 幂等重放 / 9 条原无入口动作逐条放行 / 路由鉴权与错误映射）；
- `mall-admin` `OpsManualPlanProxyIT` **5/5**（成功透传 + 路径 incidentNo 压过请求体 + actor 取会话 + 幂等键原样带；匿名 401；缺键 400；409 透传；503 降级信封）；
- 两刀变异：Python 摘只读门 ⇒ 恰红；Java 摘幂等键前置 ⇒ 恰红；均按字节还原复绿。

## 31. 工作流人工跳过口 `POST /ops/workflows/{runId}/steps/{stepNo}/skip`（P1-4 · 2026-11-20 落码）

**这一格是 T3 审计化 SKIPPED 的 mall-ai 落点**：admin 的 `POST /ops/workflows/{runId}/steps/{stepNo}/skip` 代理到本口；只允许人工跳过“非可执行动作”的 PENDING 步骤，enabled 可执行动作必须走审批/执行。

| 项 | 值 |
|---|---|
| 路径 | `POST /ops/workflows/{runId}/steps/{stepNo}/skip`（直连 `:8000`） |
| 鉴权 | 只认内网令牌 `X-Mall-Internal-Token`；actor 必须是 `admin:<loginId>`（`svc:*` 403）；浏览器不直连 |
| Header | `Idempotency-Key` 必填（≤96） |
| Body | `{reason}`（trim 非空，≤500） |
| 守卫 | run 必须 RUNNING；步骤必须 PENDING；`ops_workflow.step_is_skippable(action_id)` 只放行未启用/只读动作；enabled 可执行动作 409 |
| 成功 | 200 `{run_id, run_no, step_no, action_id, status:7, outcome_code:SKIPPED, actor, reason, already_skipped, audit_written}`；步骤落 `error_code=L3_SKIPPED` + `error_msg=SKIPPED_BY <actor>: <reason>` |
| 拒绝 | 400 幂等键/reason；401 令牌；403 actor 非 admin；404 run/step；409 非 RUNNING/非 PENDING/可执行动作不允许跳过/并发；503 DB |
| 审计 | `ops_audit_event` `action=SKIP_STEP`、`before_state=1`、`after_state=7`、event_key=`workflow:{run_id}:step:{step_no}:skip:{actor}`；审计失败不回滚签字，`audit_written=false` 如实回显 |

判据：
- `mall-ai/tests/test_ops_workflow_skip.py` **5 格**（令牌 / 人工 actor / 幂等键与 reason / 成功透传 / 404·409·503 映射）；
- `mall-ai/tests/test_ops_workflow.py` 增 **2 格**（只允许非可执行步骤跳过；第 3 步 SKIPPED 后 next_move 继续第 4 步）；
- `OpsWorkflowProxyIT` **6/6**（新增 skip 透传：路径 / actor / 幂等键 / reason）；
- `mall-ai/tests/test_ops_action_readiness.py` **2 格**（enabled 非只读动作 = 执行器 = 验证器，且都有产品入口；只读旗标不进规划）。

⚠️ **未验**：真实 mall-ai + 真库的 `skip → 审计行 → 下一 tick 起第 4 步` 端到端未跑（当前是网关 fake + admin 代理桩；`advance_step(PENDING→SKIPPED)` 的落库行为由既有 `test_ops_workflow_daemon.py` 真库档承底）。归 P6 活体切片。

## 32. X-P2 只读运维助手（`/ops/assistant/options` · `/ops/assistant/chat`）

**admin 侧**由 `OpsAssistantController` 提供登录态下的 `GET /ops/assistant/options` 与 `POST /ops/assistant/chat`（契约在 `docs/api/ops-api.yaml`）；**mall-ai 侧**由 `routes_ops.py` 提供同名内部端点，只认 `X-Mall-Internal-Token`。

| 项 | 值 |
|---|---|
| 选项 | `GET /ops/assistant/options` → `available/reason/agents/models/default_agent/default_model`；配置键 = `llm_model` + `llm_base_url` + `llm_api_key`，缺一即 `available:false, reason:"LLM_NOT_CONFIGURED", models:[]`；admin 代理不可达回 `available:false, reason:"ASSISTANT_UNAVAILABLE"`（不编造模型） |
| 问答 | `POST /ops/assistant/chat`：admin 校验登录态、`message` 1~2000、`context` 仅认 `plan_id/incident_no/run_id/order_sn` 四键并调用现有读口校验存在与归属（不存在 404 `ASSISTANT_CONTEXT_NOT_FOUND`；计划与事件不关联/订单号歧义 409 `ASSISTANT_CONTEXT_MISMATCH`；类型不对 400 `ASSISTANT_CONTEXT_INVALID`）；上下文裁剪脱敏后转发 |
| 输出 | 成功 `data{reply, reply_truncated, context, evidence[], suggested_steps[], agent, model, degraded:false, error_code:null}`；`evidence` 由 admin 基于已校验对象构造（plan/incident/diagnosis/audit/order + 页面路径）；`suggested_steps[].action` 必须命中 `ActionRegistry` 注册表，未注册动作在 admin 与 mall-ai 两侧过滤，步骤恒 `read_only:true` |
| 只读边界 | `mall-ai/app/ops_assistant.py` 固定只读系统提示与只读工具白名单（16 个只读查询/检索名），无审批/执行/建计划/工作流写入口；不写库、不落审计/业务表、不保存提示词或回复原文；日志只记 trace_id、长度、上下文键名与状态码 |
| 降级 | 上游异常/超时/模型未配置/限流 → `503 ASSISTANT_UNAVAILABLE`（限流 429 `ASSISTANT_RATE_LIMITED`），`data{reply:null, suggested_steps:[], degraded:true, error_code}`，不返回假回答；上下文证据仍随降级体返回，⛔ 泄漏上游异常原文 |

判据：
- `mall-ai/tests/test_ops_assistant.py` **22 格**（选项/缺配置、上下文脱敏裁剪、只读工具白名单、输出解析与动作过滤、超时/限流/异常、HTTP 鉴权与参数/降级、日志不含原文）；
- `mall-admin` `OpsAssistantControllerTest` **7 格** + `OpsAssistantProxyIT` **5/5**（真实运维库夹具：上下文校验/归属、证据与动作过滤、选项缺配置降级、上游异常/限流降级、问答不写审计表）。
