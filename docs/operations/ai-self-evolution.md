# AI 线自进化闭环 —— 操作规程（批207）
> 🔴 **2026-11-08 剔除对话链（见 `docs/decisions.md` D114）**：闭环上游（对话问题的写入与收编：`harvest_cases.py`/`problem_stats.py`）已随链剔除，闭环自此无新案例进入；本文规程历史保留。

> 本文回答一个问题：**mall-ai 的 agent 出了问题之后，问题怎么变成改进**。
> 全链路五段，前四段机器自动、最后一段必须人审。各段的代码与判据都列在文末。

## 1. 闭环全景

```
[1] 出问题     失败轮自动进问题账本 mall-ai/data/problems.jsonl（按 kind 分类，脱敏、截断）
[2] 看得见     同一轮在 Langfuse 里有 trace（root+子span），降级轮自动带 degraded 布尔分；
               日志 trace_id == Langfuse trace id == done 帧里的 traceId —— 三处同指一条链
[3] 收敛       jobs/harvest_cases.py 把账本收敛成草案（缺省落账本同目录 data/harvested_draft.json，expect=null）
[4] 人审       把草案条目的期望值补写出来 → 挪进 mall-ai/evals/golden_set.json（带 note 说明缺口）
[5] 守住       pytest（规则面/离线）+ jobs/nightly_eval.py（预算内的 LLM-as-Judge）跑回归；
               改完 prompt/路由/检索参数后，对比改动前后的夜评分与 Langfuse 分数
```

## 2. 每段怎么跑

### [1][2] 出问题与看得见（自动，无需操作）

失败轮的 kind 全集（`app/problem_ledger.py::KINDS`）：

| kind | 含义 | 对外形状 |
|---|---|---|
| `graph-error` | 对话图/计划消化未捕异常（批205 守卫） | 200 + `X-AI-Fallback` + `done(fallback)`，metadata `finishReason=graph-error` |
| `first-token-fail` | 首 token 失败（模型 429/超时/断连） | 同上（`finishReason=fallback`） |
| `mid-stream-error` | 流中途异常 | `done(finishReason=error)`（头已发出，补不了降级头） |
| `llm-empty-reply` | 模型零内容（`llm.py` 现证的 max_tokens 静默回空） | `done(stop)` 形状不变，只记 WARNING + 账 |
| `channel-degraded` | Java 通道断（票根问不到） | 200 + `X-AI-Fallback` |
| `turn-degraded` | 图自己标的降级（如 `policy-channel-unavailable`） | 200 + `X-AI-Fallback` |

读数口：`PROBLEMS.snapshot()`（进程内计数）；`Langfuse` UI 按 `degraded` 分筛坏轮次。
🔴 账本默认路径 `mall-ai/data/problems.jsonl`，5 MB 轮转 `.1`；**落盘失败只留内存环，绝不影响对话**。

### [3] 收敛（手动触发，机器执行）

```bash
cd mall-ai
.venv/Scripts/python.exe -m jobs.harvest_cases                 # 账本 → 草案（缺省落**账本同目录** data/harvested_draft.json）
.venv/Scripts/python.exe -m jobs.harvest_cases --min-times 2   # 只立出现≥2次的案（滤抖动）
.venv/Scripts/python.exe -m jobs.harvest_cases --dry-run       # 只看草案，不回写账本
```

🔴 **草案落点（批211 活体现证，此前本文件两处写的是 `evals/harvested_draft.json`，与代码不符已更正）**：
`jobs/harvest_cases.py:111` 的缺省是 `PROBLEMS.path.parent / "harvested_draft.json"` ⇒ 默认在 **`mall-ai/data/`** 下（`data/` 已 gitignore）。
要落进 `evals/` 必须显式 `--out evals/harvested_draft.json`。
🔴 **草案是"合并"不是"覆盖"（批212 修的正是这一格）**：旧版每轮 `write_text(cases)` 整份重写 ⇒ 上一轮立案、
**还没人审**的条目会在下一次 harvest 时被抹掉（批211 一手读数：账本 2 行时 #1 `cases=1`、紧接着 #2 `cases=0`）。
现在的口径（`jobs/harvest_cases.py`，`version` 升到 2）：
① 读旧草案 ⇒ **按 `sig`（`kind|rule|首条 traceId`）去重**，已存在的条目**逐字保留**（⛔ 人已补写的 `expect` 不许被改回 `null`）；
② 新案**续号追加**（接着今天已有最大序号往后编 ⇒ id 不撞号）；
③ 🔴 **旧草案读不出（坏 JSON / 缺 `cases` 数组）⇒ 中止并回 2**，⛔ 不许把"人审文件坏了"当成"没有草案"再整份盖掉，账本一个字不回写。
判据 = `tests/test_harvest.py` 的 ⑥⑦（变异 M9 把合并改回覆盖 ⇒ ④⑥红；M8 关掉"读旧草案" ⇒ ④⑥⑦全红）。

规则：已收过的行带 `harvested` 位不再重复立案；同桶 `(kind, rule)` 限量 3 条样例带源 traceId。
建议节奏：随 nightly 开窗一起跑（同一条 SSH/服务窗口），**正常轮零记录** ⇒ 账空 = 没立案 = 正常。

### [4] 人审（⛔ 不可自动化的一格）

草案里每条 `expect` 都是 `null` —— 「这句话**该**路由到哪、**该**答什么」是口径决定，
不是工具猜的（`evals/golden_set.json` 的 note 里那条「⛔ 不许把缺口当期望读」同一纪律）。
人审动作：补 `expect`、决定进 `golden_set.json` 还是记 `knownGap`、把草案 id 写进 note 的出处。

### [5] 守住（每批收口必跑）

```bash
cd mall-ai && .venv/Scripts/python.exe -m pytest -q           # 离线门（基线只涨不跌，见队列 baseline_mallai_pytest）
.venv/Scripts/python.exe -m jobs.nightly_eval --help          # 夜评：预算闸内的 LLM-as-Judge（真模型，开窗跑）
```

改 prompt / 路由 / RRF 参数的对比口径：夜评 `judge_mean` + `below_floor` 条数，
配合 Langfuse 里同 dataset 的前后两次 experiment 分数（dataset 导入归甲批）。

## 3. 边界（哪些是刻意不做的）

- **账本不进 MySQL**：跨进程聚合要落表 = 新 DDL，归用户/DBA（§2 禁令）。
- **harvest 不自动改 golden_set.json**：只有人审能把草案变成判据。
- **`llm-empty-reply` 只记账不改对外形状**：空内容轮改说降级话术是产品行为变更，另立批带判据。
- **trace 级 `session_id` 归组未接**：v4 要走 `propagate_attributes()`（contextvar 形状），
  与手动 `TraceContext` 接法不同路，须真 Langfuse 起来后实测（甲批，`原收尾清单 09` §2.1 第 7 行那两条
  用户待拍板项不变：宿主 9000 双订 + 内存）。
- **回复全文不上 trace**：仓里没有累计全文变量，且 PII 口径未定（root input 的用户原文是批132 既有口径）。

## 4. 判据与代码索引

| 件 | 位置 | 判据 |
|---|---|---|
| 图级兜底（不是 500） | `app/main.py` chat_stream 两段 try | `tests/test_graph_fallback.py` 7 条（变异 M1/M2） |
| Langfuse recorder | `app/langfuse_report.py` | `tests/test_langfuse_report.py` 11 条（变异 M3/M4） |
| 问题账本 | `app/problem_ledger.py` | `tests/test_problem_ledger.py` 9 条（变异 M6） |
| harvest 工具 | `jobs/harvest_cases.py` | `tests/test_harvest.py` **7 条**（批207 的 5 条 + 🔴 批212 判据⑥⑦：草案**合并**不覆盖、人已补的 `expect` 逐字留着、坏草案 ⇒ rc=2 且不回写账本；变异 M9 改回覆盖 ⇒ ④⑥红，M8 关掉读旧草案 ⇒ ④⑥⑦红） |
| 检索指标 + 评估器 | `evals/retrieval_metrics.py` / `jobs/retrieval_eval.py` | `tests/test_retrieval_eval.py` 8 条（批211 加判据⑧：真 ES 回来的是 int id、标注是 str ⇒ 指标两侧必须 `str()` 归一；变异 M5 摘归一 ⇒ 红） |
| 🔴 账本的**测试隔离** | `tests/conftest.py::ledger_never_writes_the_operator_file` | `tests/test_problem_ledger.py::test_10`（批211 判据⑩：跑判据⛔ 不许写 `data/problems.jsonl`；变异 M6 去 autouse ⇒ 红**且真文件当场被写出**） |
| 批132 乙（关联键） | `docs/backend/observability.md` §7 | `docs/testing.md` §37 |
