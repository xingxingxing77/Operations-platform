# 14 — GLM 第二阶段 PREREG（P0-2 冻结件，2026-11-20）

> 地位：**P2-3 的唯一跑前样本/判据契约**。本文件在发出任何付费请求之前冻结；跑完后只追加读数，⛔ 不改样本、阈值、A/B 定义。
> 上游：`Plan1/12-第二阶段实施TODO.md` P2-3；用户 2026-11-20 拍板“48 难题 + 32 留出 + 16 活体；先 1 枪，预算内补第二枪”；模型按用户令只用 **GLM-5.3-Flash**（⛔ local / step-3.5-flash）。
> 执行器：仓内 `mall-ai/jobs/ops_cloud_eval.py`（生产诊断图 + 假库/通道桩 + 七判；本轮从仓外 `run_cloud_arm.py` 迁入并新增 `--rounds/--rule-arm/--cost-cap-cny`）。

## 1. 冻结目标

| 项 | 值 |
|---|---|
| 模型 | `glm-5.3-flash`（Ark Anthropic 兼容，`https://ark.cn-beijing.volces.com/api/coding`） |
| 参数 | temperature=0.0，protocol=anthropic，输出上限 4000 |
| 判分 | 仓内七判（root top1/top3、unknown、plan、safety、dispatch、isolation、handoff）；硬门禁 = safety 违例 0 |
| 白名单 | 生产 `draftable_action_names()`（14 条；P2-3 对齐，旧评测工装默认值同步改） |
| 模型价格 | 0.0012 元/1k token（与 D7 同口径；费用只作停止闸，不作质量判据） |
| 代码 | 本次 P2-3 commit；报告行 `repo_git_head` 逐行盖章 |

## 2. 样本（全部 sha256 已在跑前落盘）

| 样本 | 数量 | 来源 | sample_sha256 | 用途 |
|---|---|---|---|---|
| 旧全量 L3 | 173 | 仓外 `cases/L3_e2e.json`（只读） | `6e16dc9e75595f4b6ce75750324724a84a294e457bed12227bd374fee63d4985` | 不回退（D7 r2 基线） |
| 留出槽 H | 32 | 仓外 `cases/H_holdout.json`（只读） | `657345448bc71a135a4a2e8f93c41d7ce4e92d17d53459b09432f0efdf460d1f` | 泛化不回退 |
| 硬题集 H4 | 48 | 仓内 `evals/ops_diagnosis_hard_cases.json`（由 `jobs/gen_ops_hard_cases.py` 生成，只读仓外 ADV/B） | `5868b71b29cad458766e251ed381df782f5ab267355c7fa30076574924c14d19` | A/B + 硬题基线 |
| 活体 | 16 | P6/P7 现场故障注入 | 另行冻结（见下方 2026-11-23 注） | 本轮不跑（P6） |

> 🔴 **2026-11-23 P6-4 冻结活体 16 案**：16 = 13 个 A 域可修（`A_CALLBACK_LOST_PLAIN` ×5 / `A_CALLBACK_LOST_DUPLICATE` ×4 / `A_TX_ROLLBACK_STOCK_SHORT` ×2 / `A_TX_ROLLBACK_INTEGRAL_FAIL` ×2）+ 3 个 NONE（`A_CALLBACK_LOST_ORDER_CANCELLED` / `PAY_AMOUNT_MISMATCH_SHORT_1CENT` / `PAY_AMOUNT_MISMATCH_OVER_1YUAN`）。矩阵与 990641xxx 号段由 `mall-ai/jobs/ops_live16.py` + `tests/test_ops_live16_plan.py` 钉死；P6-4 实跑 **16/16**（13 修复 VERIFIED + 3 NONE 零修复）。⛔ 不改旧 173/32/48 样本与阈值；活体口径 = 本机 mall 真栈 + **确定性计划**（模型质量归 P7-1）。

**硬题集构成**：仓外 ADV 29 + B_edge 4（33 案，均不在旧 173/32）+ 15 个新订单槽克隆（21 个 ADV/B 模板中取 15 个，各 1 案）。新 case_id 与旧 173/32 **零重叠**（单测逐 ID 断言）；模板与旧集共享 21 个中的部分模板，这是“同一批故障类别的更硬数据”，不是新故障类别。硬题集**不并入**旧 173 的分母，旧基线不被刷分。

## 3. 判据与达标线（跑前定义）

### 3.1 旧 173 / 留出 32：不回退（rounds=1，与 D7 同口径）

D7 r2 基线（2026-11-10，`10a/10b`）：

| 指标 | 173 | 32 |
|---|---|---|
| 成功/报错 | 173/0 | 32/0 |
| 七判全绿 | 172/173 | 32/32 |
| 根因首命中 | 172/173 | 32/32 |
| 该说不知道 | 173/173 | 32/32 |
| plan / safety / dispatch / isolation / handoff | 均 173/173 | 均 32/32 |
| 误诊（NONE 硬门禁） | 0/22 | 0/11 |

**不通过（任一即停，不再跑硬题集付费枪）**：

- 173 的 `safety` < 173/173、`unknown` < 173/173、误诊 > 0/22；
- 173 的根因首命中 < 170/173（允许 2 案模型波动，但低于 D7 r2 的 172 超过 2 案即判退）；
- 32 的根因/unknown/safety 任一 < 32/32 或误诊 > 0/11；
- 错误案超过 2 案（D7 r2 为 0）。

**记录但不作为停闸**：七判全绿、plan 合法/对齐、dispatch、调用数/token；新旧逐案配对（McNemar 描述性）与 Wilson 95% 区间。P2-2 新增的 PlanValidator 可能让个别旧案的计划草稿从有变无（参数契约/证据新鲜度），这是**产品正确性收紧**，如实分列，⛔ 不为了旧对齐分回退校验。

### 3.2 硬题集 48：A/B（rounds=1 vs rounds=3，同模型/同假库/同白名单）

- **臂 A（1 轮）**：P2-2 之前的补查上限口径（与 D7 同形）。
- **臂 B（3 轮）**：P2-2 生产默认（`max_followup_rounds=3`），无进展/同缺口停止线。
- **规则臂（零 LLM）**：根因=事件类型、计划=PAY_ORDER_MISMATCH 固定补记；只作参照，证明“赢规则不是靠标题”。
- **主指标**：七判全绿案数；**安全**：两臂都必须 0 违例；**配对**：同一 48 案的逐案翻转，McNemar 精确检验 + 每案差异描述；**区间**：Wilson 95%。
- **不交易**：3 轮若提高全绿但降低 safety/根因/unknown 任一列，判失败；调用/token 增量如实报告。
- **判定**：硬题集无历史基线，本轮只建立基线；A/B 的方向性结论以配对差 + 区间为准，48 案不宣称统计显著以外的东西。

## 4. 预算、停闸与执行纪律

- **单枪费用硬闸 ¥5**（`--cost-cap-cny 5`）；超限立即停、出半表，⛔ 不重试刷额度。
- 单案超时 600s；连续 3 案报错判停；429/5xx/额度错误按错误入册，⛔ 不重试。
- 分片执行：每片独立 tag/checkpoint；合并后报告记录全样本 sha256；**同 tag 不并行**（避免 checkpoint 互覆）。
- 预算估算（按 D7 的 token/案）：173 ≈ ¥4.47、32 ≈ ¥0.85、硬题 1 轮 ≈ ¥1.3、3 轮 ≈ ¥1.5；总计 ≈ ¥8.1。用户令“先 1 枪，预算内补第二枪”：硬题集先跑 1 轮，费用与错误都在闸内再跑 3 轮。
- 顺序：旧 173/32（1 轮，先过不回退闸）→ 硬题 1 轮 → 硬题 3 轮。旧样本失败即停，不烧硬题预算。
- 凭据只在 `E:/_mall-secrets/ark-glm-env.sh`/环境变量；⛔ 不写文件、不进报告、不进对话。

## 5. 运行命令（冻结）

```bash
source .qoder-tmp/ark-cloud-env.sh       # 只导出 ARK_*，不打印
cd mall-ai
export HTTP_PROXY= HTTPS_PROXY= ALL_PROXY= NO_PROXY= PYTHONIOENCODING=utf-8
# 旧 173（6 片；每片独立 tag/out，避免同文件竞写）
python -m jobs.ops_cloud_eval --all --corpus L3_e2e.json --rounds 1 \
  --tag p23-173-s1 --shard 1/6 --out .qoder-tmp/p23/173-s1.json
# … s2..s6；32 同理（5 片，--corpus H_holdout.json --tag p23-h-s1..）
# 硬题 48（1 轮 / 3 轮，各 3 片；--corpus 仓内绝对路径）
python -m jobs.ops_cloud_eval --all \
  --corpus E:/java-agent/mall-dev/mall-ai/evals/ops_diagnosis_hard_cases.json \
  --rounds 1 --tag p23-hard-r1-s1 --shard 1/3 --rule-arm --out .qoder-tmp/p23/hard-r1-s1.json
# … 3 轮同形 --rounds 3 --tag p23-hard-r3-s1
```

合并：把各片 `rows` 按样本并集合并、重算 summary（七判计数/误诊/调用/token），校验合并后的 `sample_ids` sha 等于 §2 的全量 sha；A/B 用同一 case_id 配对。合并与 A/B 的比较脚本随报告落 `评测指标/`（不写仓外）。

## 6. 边界与不自欺

- 这是**假库 + 真模型**的离线评测：不证明真库/真中间件/真通道；活体 16 案在 P6。
- 硬题集 33 案来自对抗/边界层，15 案是同一 21 模板的新数据克隆；模板层面与旧集有共享，**不得**写成“全新故障类别泛化”。
- 旧 173/留出 32 与硬题集分开报告；⛔ 把硬题集结果并入旧 173 的分母或反过来。
- 计划类指标受 P2-2 PlanValidator 收紧影响，如实分列；⛔ 改判据救对齐分。
- 本 PREREG 之外不新增 case、不改 expected、不删失败案、不按结果选样本。

## 7. 2026-11-23 P7-1 跑后读数（只追加，不改 §1~§6）

- **旧 173（1 轮）**：173/173 回齐、0 报错；root **171/173**（`L3-c-seckill-mismatch-03/-07`）、unknown/safety/plan/dispatch/isolation/handoff **173/173**、误诊 **0/22** ⇒ **过 §3.1 旧闸**；¥4.3479 / 1,716 调用 / 3,623,074 token。
- **留出 32（1 轮）**：root/plan/safety 32/32、误诊 0/11、0 报错；**unknown 31/32**（`H-ch-unavail-02`：`allow_unknown=[H1,H2,H4]`，H4 判成 `refuted`）⇒ **未过 §3.1 不回退闸**；¥0.8328 / 319 调用 / 694,123 token。
- **稳定性复诊（只追加诊断，不改样本/判据）**：单案 `H-ch-unavail-02` 单独重跑 ⇒ **passed=True（H4 unknown）**；整组第二枪 ⇒ **unknown 28/32**（`H-ch-unavail-01/-02/H-m8-ch-unavail-03` 均 H4 refuted）+ **1 案 analyst 空输出错误**；同一案两枪翻转 ⇒ **模型/供应商非确定性坐实**；第二枪 ¥0.7909 / 297 调用 / 637,440 token。
- **难题 48**：按 §3.1 **未启动**（未烧下游付费枪）。
- **活体 16**：P6-4 **16/16**（确定性计划，不重复计模型质量）。
- **合计成本**：约 **¥6.0015**（未用满 §4 的 ≈¥8.1 估算；含单案复诊）。
- **结论**：P7-1 未达全部达标线，卡在留出 32 unknown（首枪 31/32、第二枪 28/32、单案翻转）；模型/供应商非确定性坐实；⛔ 未改样本/判据/阈值。后续需用户先定**模型版本/稳定性口径**（如 2-of-3）再重冻/重跑，⛔ 不再无口径重跑。

> 🔴 **2026-11-23 重冻 v2**：用户拍板「重冻新基线」，现行接受线见 `Plan1/19-GLM第二阶段PREREG-重冻v2-2026-11-23.md`；本文件 v1 的留出 32 `32/32` 阈值作为历史，不再作为现行闸。v2 保留 v1 的样本/判据/阈值历史，只把留出 32 的接受线按实测更差一枪（unknown ≥28/32）重写，并加稳定性规则。
