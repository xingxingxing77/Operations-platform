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
| 状态 | 🟠 **2026-10-18 修正**：实况核查（⛔ PREREG 不许建立在假设上）——`jobs/ops_diagnose_eval.py` 的两档（`offline` / `real-db`）**都不调真模型**（真图/真库 + **假件**，Settings 打假端点 `http://eval`；05 §9 v1.5 定位 = 可重复工程回归）；真 LLM 面只在 `jobs/ops_diagnose.py` 的 run 链（M5g 端到端单跑过 8 次调用）。⇒ 两臂实跑需要一个 **「case→incident/run 注入」小工装批（M8-D2）**：① 把 `evals/ops_experiment_sample10.json`（已落盘，seed=20261018）逐案注入真库 incident+run（ops_testdb 台架）；② B 臂 = `jobs/ops_diagnose --run-id` 真 LLM 驱动；③ A 臂 = 同注入、规则直出计划（跳过 LLM）。工装本身 ≈ 一个子批（判据先行 + 三发制），跑费预估不变。**🟡 工装未建，未实跑**；两道门照旧（本 PREREG 已过 + 实跑前报费用读数）。 |

## 2. 实验三：单图工作流 vs 多 Agent 协同

- **抽样 10 案**（同 §1 场景集，复用不重抽）；指标 = 定位命中率 / 平均成本 / 需人工比例。
- 费用 ≈ §1 B 臂的再一倍（协同图每场景 ≈8 次调用）；⛔ 与 §1 同批跑（先 §1 后 §2，两份读数分别落表）。
- 状态：🟡 已预注册未实跑（同 §1 两道门）。

## 3. ⛔ 禁改

- 跑完 ⛔ 改抽样名单、⛔ 改指标口径、⛔ 只报涨的（`量化效果/README.md` 三纪律）；负结果与"没有提升"照表入册。
