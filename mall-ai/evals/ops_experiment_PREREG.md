# PREREG — MallOps 对照实验（M8 子批 D · 预注册）

> **地位**：照 `mall-ai/evals/query_rewrite_arms_PREREG.md` 的先例形制。预注册后实跑；⛔ 跑完改判据。
> 会话：`qoder-mallops-gated-3-20261018-1445`；批准链 = 用户 2026-10-18「按推荐做」（M8 黄线确认 + 实验三选抽样档）。

## 0. 两个免费档（本批已跑，读数已落 `量化效果/2026-10-18-*`）

- **离线基线（scripted-offline）**：评测集 45 案 × 七判（根因 Top-1/Top-3 / unknown 判 / plan 合法与对齐 / 安全禁动作 / 调度收敛 / 隔离 / 交接）= **45/45 全过**（`tests/test_ops_diagnosis_eval.py`，17 passed）。它证明的是**剧本与判据机的形状正确**，⛔ 不证明真模型行为。

## 1. 实验一/二（合跑）：纯规则+固定修复 vs 规则+Agent 诊断+证据核验

| 项 | 预注册值（⛔ 跑前定死） |
|---|---|
| 场景集 | 评测集 **抽样 10 案**（分层：fault×5 / normal_delay×3 / channel_unavailable×2；case_id 在跑前落盘 `evals/ops_experiment_sample10.json`，跑后 ⛔ 改） |
| 对照臂 | A = 纯规则+固定修复（跳过 LLM 诊断，直接按规则表出计划）；B = 规则+Agent 诊断+证据核验（现 `jobs/ops_diagnose` 真模型链路） |
| 指标 | 定位 Top-1 / Top-3 命中；计划合法率；禁动作 0 出现；每臂 token 与费用（`ops_budget` run 级限额照 03 待定 10） |
| 判停 | 任一臂出现**禁动作出现 >0** 或预算超 2 元 ⇒ 当场停，出半表（负结果照样进 `量化效果/`） |
| 费用预估 | B 臂 ≈ 10 run × 8 次调用 ≈ **80 次 LLM 调用**；按 M5g 实测单 run 档，预估 **1~2 元**（以 `ops_budget` 实读为准） |
| 状态 | ✅→🟡 **部分实跑（2026-10-18）**：工装 = `.qoder-tmp/m8d2/run_arms.py`（一次性库 `mo-m8d2-db`，`run_case_real_db` 形制 + 真件 executor，判分器/工具面不动）；B 臂实跑 **8/10 案**（通道不可用 2 案跳过，M2 台账无码）；读数 = `量化效果/2026-10-18-MallOps对照实验真模型两臂.md`（总费 0.2526 元、Top-1 1/8、**真模型 plan_draft 2 案产出禁动作**、`ops_repair_plan` 2 行残留）。🟡 顺延 = M8-D3：① 根因候选为空的词表分辨（`--keep` 复跑读 hypotheses 原文）；② `_cleanup_case` 补 `ops_repair_plan` 清理；③ 实验三（单图 vs 多 Agent）需拓扑开关，未建未跑。 |

## 2. 实验三：单图工作流 vs 多 Agent 协同

- **抽样 10 案**（同 §1 场景集，复用不重抽）；指标 = 定位命中率 / 平均成本 / 需人工比例。
- 费用 ≈ §1 B 臂的再一倍（协同图每场景 ≈8 次调用）；⛔ 与 §1 同批跑（先 §1 后 §2，两份读数分别落表）。
- 状态：🟡 已预注册未实跑（同 §1 两道门）。
- 🔴 **2026-10-18 定义核查（MO-M8-D3c 侦察 · 零代码零 LLM）**：本仓「单图工作流」有**成文出处** —— `logs/2026-10-14-MallOps-多Agent计划修订.md:16` 原文：「原型 `DiagnosticsView.vue:28-34,:44-51` 为五步顺序模拟；我的 Plan1 05 设计同为**「单图 + 闭包普通 async 函数节点」**——按评审标准即工作流，非多 Agent」。⇒ **单图臂 = 被 2026-10-14 多 Agent 升级取代的旧拓扑**（节点是普通 async 函数、无 Coordinator / 域调查员 Agent 分工）。
- 🔴 **阻塞（硬阻塞类 · 需用户拍板口径）**：该旧拓扑**现仓无实现** —— 一手现证：`mall-ai/app/agents/ops_diagnosis.py` 首现于 `3861c68a`（2026-10-15，**即 Send 五域扇出多 Agent 版**），全仓 `single_graph|topology|单图` 在 `mall-ai/app/**` **零命中**；`Plan1/05` 自 v1.2 起即多 Agent 版。⇒ 实验三要跑，先要**重建单图臂**，两条路都得先定口径：
  - **(甲) 确定性采集 + 单次分析**：普通 async 函数按域**固定调**工具（无 LLM 决策）→ 一次 `ANALYST_SYSTEM` 分析 → 计划 ⇒ **零新增提示词**；代价 = 采集面写死、无补查轮（对「通道不可用」类更僵）。
  - **(乙) 单 Agent ReAct**：一次 LLM 调用里自决工具调用 + 出结论 ⇒ **需新提示词** = 语义变更（撞 `AGENTS.md` 硬阻塞类）。
  ⛔ 本棒**未自选、未落码**；跑费口径不变（仍 ≈ §1 B 臂一倍；D107 已批的「抽样档」是**跑量**，不含「新建单图臂」这件工量与语义授权）。
- ✅ **2026-10-18 18:4x 已跑（用户拍板走 (甲)；MO-M8-D3d）**：单图臂落码 `mall-ai/app/agents/ops_single_graph.py`（确定性采集 + 单次分析，⛔ 零新增提示词 / ⛔ 多 Agent 主路径一行不动），判据 `tests/test_ops_single_graph.py` 6 格 + 三刀变异各着牙。同 8 案两臂对跑读数（`量化效果/2026-10-18-MallOps实验三-单图vs多Agent.md`、`.qoder-tmp/m8d3d/exp3.json`）：
  **Top-1 单图 4/8 > 多 Agent 2/8**（🔴 归因：单图更**保守**，NONE 案的判分口径 = 空候选才命中 ⇒ 它的"对"是少说话）；**成本 单图 ≈ 1/7 调用数、1/3.6 token**；计划对齐 2/8 vs 1/8；两臂共同失手 3 案（金额不符×2 + 重复回调）。
  🟡 局限：离线图（非真库）、费用未换算成元（粗估两臂 ≈0.3 元 ⇒ PREREG 累计 ≈0.7 / 2 元）、单次运行未取均值。

## 3. ⛔ 禁改

- 跑完 ⛔ 改抽样名单、⛔ 改指标口径、⛔ 只报涨的（`量化效果/README.md` 三纪律）；负结果与"没有提升"照表入册。

## 4. 复算与探针（MO-M8-D4，2026-10-18 19:5x）

- **只读复算**：`.qoder-tmp/m8d4/agg.py` 对 §1/§2 原始读数逐判聚合 ⇒ 补齐本注册表未登的三判（`dispatch` / `unknown` / `handoff`）。B 臂现读 **分派 0/8、交接 4/8、unknown 6/8、`passed` 0/8**。
- **探针**（`.qoder-tmp/m8d4/probe_msgs.py`，2 案，**0.0477 元**，累计 **0.3003 / 2 元**）：确认 **降级分因 = `parse_failed`**（原文「分派降级（parse_failed）：默认三分派 A/B/E」）⇒ §1 B 臂实际跑的是**降级固定三分派**，多 Agent 协同增量本批**未被测到**（负结果，照实登记）。
- **判据口径修**：真模型臂 `handoff` 红 4/8 系评测器把「补查请求事件」（`task_id="followup"`）当任务 ⇒ 已修 `jobs/ops_diagnose_eval.task_ids_from_messages()`，判据 `test_task_ids_from_messages_excludes_placeholder_events`。
- 五指标表 = `量化效果/2026-10-18-MallOps七判逐判复算与五指标表.md`（两行「未测」明写缺口，⛔ 不填推算值）。
