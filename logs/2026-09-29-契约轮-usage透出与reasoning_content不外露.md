# 现象 · 按推荐落两条契约：`usage` 透出进日志（M7 原料）、`reasoning_content` 明确不外露

**时间**：2026-09-29 **18:1x~18:3x**（🔴 原文写 19:1x~19:3x 是**按推算写的**，比真时钟快约 70 分钟；19:00 对账时以 `date` + `.qoder-tmp/usage-mutate.py` 的 mtime 18:26 为准改正。原文其余内容不动）（手工会话 · mall-ai 侧零 JVM、零服务）
**指令**：用户「按推荐的做」⇒ 上一轮我给的两条推荐照做：① `stream_text` 把 `usage` 透出（M7 成本分账的前置）；② `reasoning_content` **不透给 C 端**，改为在契约里写死并钉成判据。

## 1. 排查过程

1. 读调用方再动手：`main.py:186` 只把 `stream_text(messages)` 当 token 流用、`conftest.py:69` 直接 monkeypatch 掉它 ⇒ **不能改签名**，否则 H5 端到端那几条既有判据会被我的改动污染。⇒ `usage` 走**实例属性** `LlmStream.last_usage`，SSE 帧一类不动。
2. 🔴 **不引 `stream_options={"include_usage": true}`**：p10 现证 StepFun **默认就在末块回 usage**（探针里 `usage={17,164,181}` 是没加任何 option 抓到的）。按"没实测过的请求字段不塞"的规矩，只接不催。
3. `reasoning_content` 这一档：前端解析器 `mall-app-web/src/utils/ai-sse.ts` 的 `default` 分支会**丢弃四类之外的帧**，且那是另一个仓 ⇒ 加"思考中"帧 = 跨仓两端同批改，本轮内存档也起不动端到端验证。⇒ 选**明确不外露**：代码只取 `content`，契约文档写死理由，并补一条判据钉住它（以后有人误接会当场红）。
4. 落日志的位置：`main.py` 的 `finally` 那行本来就是每请求一行的收尾账（`trace_id/frames/first_token_ms/total_ms/disconnect`），usage 三个数并进同一行，不开新 logger、不加新行。

## 2. 交付物

| 文件 | 内容 |
|---|---|
| `mall-ai/app/llm.py` | `stream_text` 每发**先置空** `last_usage`、末块接住 `usage`；docstring 写死「只 yield content」的两条理由（契约不外露 + 闸设太小会静默空 content） |
| `mall-ai/app/main.py` | `finally` 那行日志并进去向 token 三个数（缺失打 `-`，不打 0 冒充） |
| `mall-ai/tests/test_llm_usage.py` | 6 条新判据：usage 接住 / **同实例不残留**（阴性对照）/ 无 usage 时保持 None / reasoning 不外露 / `max_tokens` 只在给了才发 / 消费者弃流时上游流必须 close |
| `mall-ai/probes/p9_llm_one_shot.py` | 闸的计数口径修对（数**请求**不数 chunk）+ 打印生产路径接住的 usage |
| `docs/api/ai.md` §2 | 三段：思考内容不外露（带实测字数比）、`max_tokens` 太小的静默形状、usage 落日志而**不进帧** |

## 3. 一手读数

- **套件**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` ⇒ **87 passed / 2.07 s**（上一档 81 ⇒ +6）。
- **变异四发**（`.qoder-tmp/usage-mutate.py`，逐发落盘、sha256 证逐字节还原，四发 `2047cec64ac1 -> 2047cec64ac1 OK`）：
  | 刀 | 摘掉什么 | 读数 |
  |---|---|---|
  | MA | `last_usage` 置空那一行 | **1 failed** = `test_usage_does_not_bleed_into_next_request` |
  | MB | usage 接取 | **2 failed** = 上面那条 + `test_usage_from_last_chunk_is_captured` |
  | MC | 把 `reasoning_content` 也 yield | **1 failed** = `test_reasoning_content_is_never_yielded` |
  | MD | 上游流 `close()` | **1 failed** = `test_upstream_stream_closed_when_consumer_abandons` |
- **真调用（生产路径、带闸、一发）** `.qoder-tmp/p9-usage-run.log`：
  `base_url=https://api.stepfun.com/v1`、`apiKeyLength=65`、`闸：发数上限=1 单发 max_tokens=240 发后实测发数=1`、`超闸了吗 = False`、
  首字延迟 **1.11 s**、内容 `还可以`（3 字），**`usage = {completion_tokens: 61, prompt_tokens: 19, total_tokens: 80, prompt_tokens_details:{cached_tokens:0,…}}`** ⇒ StepFun 真的在末块回、我方真的接住了。
- 🔴 **本轮又抓到一处自己的工装错（假客户端造成的恒真）**：第一版 `_FakeCompletions.create` 写的是 `_FakeStream(list(self.chunks))` —— **每次调用复制一份块** ⇒ "第二发服务端没回 usage" 那一档拿到的还是带 usage 的同一份，`test_usage_does_not_bleed_into_next_request` 因此**恒真**。改成耗竭式（两次调用共用同一个 list）后它才第一次真的红过，再据此确认生产代码那行置空是有必要的。⇒ 这条正是 §6 第 2 条的反面教材：**变异/阴性对照本身也要验它有没有牙**。
- 发数账：本轮新增 **1 次**请求（p9），全程累计 5 次；唯一未计费的是那发 400。

## 4. 归属与不做的部分

- 这两条**只到 mall-ai 侧**：`/chat/stream` 真请求下的日志行（含 usage）没跑过 —— 那要起服务，本轮 avail 1.43 GiB；`reasoning_content` 要不要给后台/A6.2 看，也还没做（那是"透给谁"的产品决定，不是本轮契约）。
- ⛔ 没动 SSE 四类帧的白名单、没动 `frames.py`、没动前端仓一行。
- 🟠 M7（成本分账）的前置原料现在齐了（每请求一行带 token 三数），但聚合/告警没做 —— 那是批78。

## 5. 三分法

- ✅ **已实测**：87 条套件；四发变异各有牙且逐字节还原；真调用接住 usage（19/61/80）；`last_usage` 置空与 usage 接取两行都有判据咬住。
- 🟡 **已修未实测**：`main.py` 那行日志的 usage 字段（真服务进程里没打印过）；`_as_dict` 对 `prompt_tokens_details` 的裁剪形状（真值见过、断言只覆盖 model_dump 那条路径）。
- ⚪ **非代码问题**：StepFun 末块带 usage 是服务端行为，本轮只是接住，没有改变任何请求形状。
- **环境**：零 JVM、零容器；`ssh -fN mallcloud` 隧道留跑；本地无凭据文件（上一轮已删，值只在 Nacos）。
- **恢复后第一条命令**：`cd mall-ai && PYTHONPATH=. .venv/Scripts/python.exe -m pytest -q`（期望 **87**）；要再验真 usage 就 `PYTHONPATH=. .venv/Scripts/python.exe probes/p9_llm_one_shot.py`（一发带闸，退出码即结论）。
