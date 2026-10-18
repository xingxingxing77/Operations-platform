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
| 状态 | 🟡 **已预注册未实跑**（花钱档走两道门：本 PREREG + 实跑前把费用读数报用户）。恢复后第一条命令 = `cd mall-ai && ./.venv/Scripts/python.exe -m jobs.ops_diagnose_eval --mode real --sample evals/ops_experiment_sample10.json`（命令以 `jobs/ops_diagnose_eval.py --help` 现读为准） |

## 2. 实验三：单图工作流 vs 多 Agent 协同

- **抽样 10 案**（同 §1 场景集，复用不重抽）；指标 = 定位命中率 / 平均成本 / 需人工比例。
- 费用 ≈ §1 B 臂的再一倍（协同图每场景 ≈8 次调用）；⛔ 与 §1 同批跑（先 §1 后 §2，两份读数分别落表）。
- 状态：🟡 已预注册未实跑（同 §1 两道门）。

## 3. ⛔ 禁改

- 跑完 ⛔ 改抽样名单、⛔ 改指标口径、⛔ 只报涨的（`量化效果/README.md` 三纪律）；负结果与"没有提升"照表入册。
