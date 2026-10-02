# 批112 · M7 尾巴①：nightly 真模型调用进 app 成本账（裁判单独 `judge` 档）

> 开工 `2026-10-02 17:55`（锁 `taken` 真值）~ 收口 `2026-10-02 18:0x`（真实 `date`）。**A 档零服务**（纯 Python；无 Docker 用途、无 JVM、无 node、**零真模型零真钱**）。
> 来源 = 交接 `plan-archive/handoff/2026-10-02-会话交接-批104~111与未完项.md` §2.1 尾巴① —— 批111 真模型首跑时现证「成本账在 app ledger 里仍是 0」。

## 1 · 现象（这批要证什么）

- 批107 落了 nightly 框架、批111 跑了真模型首轮，但 `jobs/nightly_eval.py::main()` 的模型调用**不过 app 的记账点**（`app.cost.record_usage` 只挂在产品六个调用点）⇒ 跑完一轮，`LEDGER.summary_text` 那 6 行仍全是 `calls=0`（批111 日志 §5 第 2 条）。
- 本批：把 nightly 的**每一发**都接进账 —— 出答案那发按**该条自己的能力**记（chat/insight/marketing…）、裁判那发记**单独一档 `judge`**（归属口径本批定：⛔ 不并进被评能力）。

## 2 · 排查过程（含一处设计取舍）

1. **记账点的位置**：必须是「流读完之后」—— `usage` 在**最后一个块**才回填（`app/llm.py:43-45` 与 `:57` 的 `last_usage = None` 重置），调在中间会记成 `calls_without_usage`（那一格是给真断流留的，⛔ 别自己制造）。
2. **归属取舍**（交接 §2.1 留了「新加 `judge` 或并进该能力」二选一）：**选新加 `judge`** —— 并进被评能力的话，那个能力的账里"产品调用数"与"评估调用数"混成一行，读不出评估本身花了多少。代价：产品进程里 `judge` 行恒为 0（正常，与「纯 chat 进程里 text2sql 恒 0」同形）。
3. **为什么封成独立函数 `collect_and_record`**：`main()` 不可离线跑（要 Nacos key + 真钱）⇒ 把「收流 + 记账」抽成**可注入替身**的接缝，记账正确性才有离线判据（承批107「能离线判就离线判」口径）。
4. **模块顶层不 import app**（`jobs/` 直跑时仓根未必在 `sys.path`，批111 现证过 `No module named 'app'`）⇒ 函数内 import `record_usage`（与文件尾 `sys.path` bootstrap 同一原因）。

## 3 · 交付物

- `mall-ai/app/cost.py`：`CAPABILITIES` 增 `judge`（注释写清：评估侧开销 / ⛔ 不并进被评能力 / 调用点唯一）。
- `mall-ai/jobs/nightly_eval.py`：新常量 `JUDGE_CAPABILITY`；新函数 `collect_and_record`（**唯一记账点**）；`main()` 的 `answer_fn` / `judge_fn` 都改走它（删掉原来的 `_collect`）；文件头补记账口径。
- `mall-ai/tests/test_nightly_eval.py`：**+4 条判据** —— 行为三条（按能力各记各的且裁判单独档 / 无 usage 缺口单独记 / 预算拦下账一条不动）+ 结构一条（`judge` 必须在 `CAPABILITIES` 里，漏了每发裁判走 unknown 桶）。
- 台账/文档同步：`plan/04` M7 行、`plan/08` 卡·批80「尾巴①」段、`plan/09` §2.1 第 6 行、`docs/operations/runbook.md` §附、队列状态头 + 归档链。

## 4 · 一手读数

命令与输出（`mall-ai` 内，`PYTHONIOENCODING=utf-8`）：

- `pytest -q tests/test_nightly_eval.py tests/test_cost_ledger.py` = **27 passed / 0.33 s**（nightly 18 = 原 14 + 新 4；cost 9）。
- 全量 `pytest -q` = **376 passed / 6.51 s**（上一档 **372** ⇒ **+4 = 3 条账接线行为判据 + 1 条结构判据**；落盘 `.qoder-tmp/b112-pytest-full.log`）。
- **变异**（摘掉 `collect_and_record` 里 `record_usage(capability, llm)` 那一行）：`pytest -q tests/test_nightly_eval.py` = **2 failed, 16 passed** —— 恰好红在
  `test_nightly_records_answer_per_capability_and_judge_separately` 与 `test_nightly_records_usage_gap_not_zero_tokens`（`assert (0 == 1)`）；
  `test_blocked_round_records_nothing` 仍绿属**预期**（拦下时两种情况账都该是 0，那条本就不辨向）。
  ⇒ 还原后 MD5 `9F4D567DB7E576764592109A406D357A` **与变异前逐字节相同**、复跑 **18/18 绿**。
- 基线：`baseline_mallai_pytest` **372 → 376**（🔴 读数，非推算）。

## 5 · 三分法

- ✅ **已实测**：记账点四条判据 + 变异恰好红 2 + 还原逐字节相同；全量 pytest **376** 不回退；`judge` 档结构判据。
- 🟡 **已修未实测**：**真模型那一发在账上出非 0 数字** —— 离线替身证的是**记账点本身**；「跑完真模型那一轮，末尾 `summary_text` 里 `chat`/`insight`/`marketing`/`judge` 档非 0」要**下次开窗**才看得到（⛔ 本批零真钱）。
  恢复后第一条命令 = `cd mall-ai && .venv/Scripts/python.exe jobs/nightly_eval.py --marker ../.qoder-tmp/nightly_runs.json`（⚠️ 先删该标记才符合「每晚 1 轮」；**会花真钱，等用户开窗**）。
- ⚪ **非代码问题**：无。
- 🔴 **仍待接（尾巴②，另立一批）**：结构化输出三类能力（`text2sql` / `comment_analysis` / `rerank_l2`）的 **schema / 排序**判据 + `answer_fn` 接 mall-ai 产品图（裸模型量不动结构化链）。

**环境交代**：本批 **A 档**（零 Docker 用途、零 JVM、零 node、零真模型）；本机 Docker 引擎**仍在跑**（`docker version` 现读 **27.5.1**；批110 按用户令启动的共享件 ⇒ ⛔ 未停）；云机隧道本批未用于任何判据（真模型那发未开窗）。