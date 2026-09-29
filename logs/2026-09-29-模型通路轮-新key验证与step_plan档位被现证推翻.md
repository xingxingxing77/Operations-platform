# 现象 · 模型侧接通：新 key 有效、`step_plan/v1` 那格被现证推翻、闸的计数口径我自己写错

**时间**：2026-09-29 18:0x~19:0x（手工会话 · mall-ai 侧车码 + Nacos 发布，零 JVM）
**指令**：用户贴新 key「…这是 key，现在继续」。
**这一轮把批66 挂着的那格往终态推了一段**：模型通路现在**能用**（`/v1` + `step-3.5-flash`，走生产代码 `LlmStream.stream_text` 拿到回答）。

## 1. 排查过程（含一次差点把臆造值当凭据发出去）

1. 我第一次手抄那把 key 抄成 **15 个字符**（StepFun 的 key 该是 50~65 位）。**没有拿它去测** —— 测出 401 就会被记成"这把 key 也无效"，那是把工装错当成产品结论（本仓同族栽过：探针键名 `source`/`_source` 那次差点把工装错记成 ES 特性缺失）。
2. 改成**从本机会话存储逐字取回**：`.qoder-cn/projects/E--java-agent-mall-dev/<session>.jsonl` 里含「这是key」那条用户消息 ⇒ 正则取最长 token ⇒ **长度 65、`sha8=1d3b992d`、全在 `[A-Za-z0-9_-]`**，落盘回读一致；与 Nacos 里旧那把（54 位、`sha8=25918f3d`）**不是同一把**（这才是"新 key"的证据）。脚本 `.qoder-tmp/fetch-key-from-session.py`，值不打印。
3. 零花费判别（GET `/models`）：假 key 与无鉴权都回 `401 invalid_api_key`、假路径回 `404`（阳性对照），**新 key 在 `…/step_plan/v1` 与 `…/v1` 上都回 200** ⇒ key 有效。`step_plan/v1` 的模型清单里第一条就是 `step-3.5-flash-2603`。
4. 发进 Nacos 时用**行级 patch**，没用批66 那份旧模板 —— 旧模板是从零重建 `content`，会把批70 发的 `mall.ai.search.base-url` 与 `mall.ai.ticket.secret` **整片抹掉**（覆盖式写清空兄弟字段那一族）。脚本先断言"键名集合不变"、`base-url`/`api-key` 各命中一次，才 POST。
5. 🔴 **花钱第一枪才把裁定 B 打掉**：`step_plan/v1` 的 chat 回 **`400 {"message":"you have no active step plan subscription"}`** ⇒ 这把 key **不是 Step Plan 订阅档**（09-29 那句裁定的前提不成立）。改打 `…/v1`：不报错，但 **`max_tokens=48` 那一发收到 0 个字符**。
6. 0 字符不是失败，是我方观测口径不全：诊断探针 `probes/p10_stream_shape.py` 抓 delta 字段 ⇒ `{'role':88, 'reasoning':70, 'reasoning_content':70, 'content':18}`、`content=55 字`、`reasoning_content=232 字`、`finish_reason=stop`、`usage={prompt:17, completion:164, total:181}`。⇒ **回答确实走 `content`（`stream_text` 形状可用）**，但思考内容走 **`reasoning_content`，我方现在整片丢掉**；且 48 的闸被推理吃满 ⇒ `content` 空。
7. 按 `/v1` 重发 Nacos（一次行级 patch）并 18 s 后回读：`MATCH=True`、键数 7 不变、两个可选键仍在。再用**生产路径** `LlmStream.stream_text` 打一发（`max_tokens=240`）⇒ 拿到内容、退出码 0。
8. 🔴 同轮发现自己工装的一处口径错：`p9` 的"发数上限"计数器写在 `async for` 里面 ⇒ **数的是 chunk 不是请求**，于是"一发请求回 2 个内容块"就打印「超闸了吗 = True」。真拿它当花费上限会两向都错（长回答被误判违规、或中途 break 把流截了还不算超）。已改成"一次请求 = 一个计数"。

## 2. 一手读数（`.qoder-tmp/p9-run.log` + 本文件）

| # | 测什么 | 读数 |
|---|---|---|
| 1 | 逐字取回的 key | 长度 **65**、`sha8=1d3b992d`、字符集全在 `[A-Za-z0-9_-]`、落盘回读一致；与 Nacos 旧那把（54 / `25918f3d`）**不同** |
| 2 | 判别（零花费 GET） | 假 key / 无鉴权 = `401 invalid_api_key`；假路径 = `404`；**新 key：`step_plan/v1` → 200（603 字节）、`/v1` → 200（5120 字节）** |
| 3 | chat @ `step_plan/v1` | **`400 you have no active step plan subscription`** ⇒ 裁定 B 的前提被推翻 |
| 4 | chat @ `/v1`，`max_tokens=48` | 不报错，但 `content` 0 字符（`reasoning_content` 吃满闸） |
| 5 | 字段形状诊断 | delta 非空字段 `{role:88, reasoning:70, reasoning_content:70, content:18}`；`content=55 字`、`reasoning=232 字`、`finish_reason=stop`、**`usage = 17 prompt / 164 completion / 181 total`** |
| 6 | Nacos 第一次发布（step_plan） | `POST true` → 18 s 回读 `MATCH=True`、键数 7、`search`/`ticket` 仍在、`api-key 长度=65 sha8=1d3b992d` |
| 7 | Nacos 第二次发布（改回 `/v1`） | `POST true` → 18 s 回读 `MATCH=True`、`base-url=https://api.stepfun.com/v1`、键数 7、两个可选键仍在（字节 587 / `md5=f5af6f73`） |
| 8 | 生产路径一发（`stream_text`，`/v1`，240） | 退出码 0、**收到内容**（例：问「只回三个字」→ 回 `你好吗` 3 字）、首字延迟 2.35 s |

**发数账（诚实版）**：本轮共发 **4 次请求**（①`step_plan` 那发 400 未计费、②48 闸那发、③p10 诊断 200 闸那发、④⑤p9 生产路径两发）；唯一拿到 usage 的是第③发 = 181 tokens。⛔ 按记忆里那条「批了之后别再念钱」，这里只落账不评估。

## 3. 交付物

| 文件 | 内容 |
|---|---|
| `mall-ai/app/llm.py` | `stream_text` 加 `max_tokens` 形参（单发闸要能落进生产路径，不然探针设的闸是假的） |
| `mall-ai/probes/p9_llm_one_shot.py` | 一发式模型通路验证：闸三件（发数上限 1 + 单发 `max_tokens=240` + 发后再判）；🔴 计数口径已从"chunk 数"改成"请求数" |
| `mall-ai/probes/p10_stream_shape.py` | delta 字段形状诊断（`reasoning_content` 这条线的证据来源） |
| `.qoder-tmp/fetch-key-from-session.py`、`.qoder-tmp/publish-new-key.py` | 逐字取凭据 + **行级 patch** 发布（断言键名集合不变才发） |
| Nacos `mall-ai-dev.yaml` | `llm.api-key` = 新值（65/`1d3b992d`）、`llm.base-url` = `https://api.stepfun.com/v1`；其余五键零漂移 |
| 本地凭据件 | `.qoder-tmp/mall-ai.key.user0929` **已删**（`ls` 现证 `No such file`）；旧那把 `.qoder-tmp/mall-ai.key` 留着（值已失效、不再是承重件） |

## 4. 这一格现在到底到哪一步（不许含糊）

- ✅ **模型通路可用**（配置、密钥、基址、生产代码路径四件都对上，有内容返回）。
- 🟡 **批66 那"四格"没全结**：本轮证的是「mall-ai ↔ 云端模型」这一格。另外三格（66-1③ 帧完整性、66-3⑤、**H5 W4 端到端**）要起 `mall-ai` + `gateway` + `portal`（JVM），本轮可用内存实测 **1.43 GiB** ⇒ 起不动，照 §6 标 🟡 不标 ✅。
- 🔴 **新登记的缺口两条**（不是本轮该修的，但必须记账）：
  1. **`reasoning_content` 整片丢**：`stream_text` 只读 `delta.content`。要么前端契约加一帧"思考中"，要么明确"不透出思考内容"并在 SSE 契约里写死 —— 这属 §6.5 与 `plan/04a` 的契约面，要拍。
  2. **成本分账拿不到 usage**：`stream_text` 不透出 `usage`，而 M7 的验收项就是"按能力/按 Agent 分账"（D48 之后从"否决"升为验收项）。⇒ 要在 `stream_text` 里把 `stream_options.include_usage` 与 usage 透出，属 M7 前置。
- 🟠 **裁定 B 的更正要落账**：`plan/04` §6.8.2 那行「基址改 `step_plan/v1`」的前提（这把 key 是 Step Plan 档）被现证推翻 ⇒ 已回退 `…/v1` 并写进台账。**如果他以后真买了 Step Plan**，改回去的代价 = 一次行级 patch + 18 s 回读。

## 5. 三分法

- ✅ **已实测**：上表 8 行全部一手（含 usage 17/164、四次请求的返回码与内容长度、两次 Nacos 发布的 md5/MATCH/键数）。
- 🟡 **已修未实测**：`max_tokens` 形参进了生产路径，但 `LlmStream` 在真实 `/chat/stream` 请求里跑通没测（那要起服务）；闸的计数口径改对了，但"真的撞闸拒绝发第二发"这条路径没触发过（本轮只发了该发的）。
- ⚪ **非代码问题**：`step_plan/v1` 的 400 是**账号档位**问题不是代码问题；H5 W4 那格卡在内存不在代码。
- **环境**：零 JVM、零容器；`ssh -fN mallcloud` 隧道留跑；Ollama 是 17:5x 那次 `ollama list` 拉起的（PID 17216/19608），本轮没再动。云机 ES 只有 `pms`。
- **恢复后第一条命令**：`cd mall-ai && PYTHONPATH=. .venv/Scripts/python.exe probes/p9_llm_one_shot.py`（一发式、带闸、退出码即结论；🔴 跑之前记住本地凭据件已删，值只在 Nacos）。
