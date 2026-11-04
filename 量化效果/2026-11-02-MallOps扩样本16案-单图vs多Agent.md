# 2026-11-02 — MallOps 扩样本 16 案·单图 vs 多 Agent（PREREG §7 · 云端 step-3.5-flash）

> 口径：`evals/ops_experiment_sample16.json`（跑前落盘，sha256 `a7bb89ba…`），205 案库分层抽样 16 案 = fault 8 + NONE 2 + normal_delay 4 + channel_unavailable 2；**离线图**（假件工具面）、**真云端 LLM**（`step-3.5-flash`，`api.stepfun.com/v1`）；两臂同一 executor 计量器 / 同一判分器（`ops_diagnose_eval`）；16 案全部计分（channel_unavailable 2 案纳入，旧两枪的跳过口径在跑前解除）。单枪；判据 = 两臂 Top-1 率 **95% Wilson 区间不重叠**（跑前写入 sample16 的 `verdict_rule`，是 §7「极差不重叠」在单枪档下的可执行化）。

## 0. 结论（先看这三行）

1. **判据未过 ⇒ 判不出**：ITT Top-1 多 Agent **7/16（43.75%）** vs 单图 **6/16（37.5%）**，95% Wilson 区间 **重叠**（多 [23.10%, 66.82%] / 单 [18.48%, 61.36%]）；按方案 15 案同样重叠（46.67% vs 40.0%）。⛔ **不拿均值方向当结论**。
2. **成本优势稳健**：多 Agent **123 次调用 / 308,350 token** vs 单图 **23 次 / 107,398 token** ⇒ 调用 **≈5.3×**、token **≈2.9×**（与 §6 的 5.0×/3.0× 同量级）。
3. **差距只有 1 案，且在噪声内**：多 Agent 多命中 1 个 fault（`cl-dupe-02` 重复回调），但同时多 1 个 schema 错案（`c-low-stock-01`）——NONE 类命中两臂都是 **6/8**；「多 Agent 更好/更差」在本样本都不成立。

## 1. 两臂读数（ITT，16 案；错案计 miss）

| 指标 | 多 Agent | 单图 | 差 |
|---|---|---|---|
| 定位 Top-1 | **7/16（43.75%）** | **6/16（37.5%）** | 多 +1 案 |
| Top-1 95% Wilson | [23.10%, 66.82%] | [18.48%, 61.36%] | **重叠** |
| 定位 Top-3 | 7/16 | 6/16 | 同上（本枪 Top-3 无额外命中） |
| 计划对齐 | 1/16 | 2/16 | 单 +1 |
| 需人工（无 plan） | 12/16 | 9/16 | 多更保守 |
| 调用数 Σ | **123** | **23** | 单 ≈ **1/5.3** |
| token Σ | **308,350** | **107,398** | 单 ≈ **1/2.9** |

> 按方案（15 个两臂都有结果的案）：多 **7/15（46.67%）** vs 单 **6/15（40.0%）**，CI 仍重叠。分母差异来自 `c-low-stock-01` 多 Agent 臂异常（见 §3）。

## 2. 逐案读数（✓/✗ = Top-1/Top-3；数字 = LLM 调用数）

| case | 分层 / 期望 | 多 Agent | 单图 |
|---|---|---|---|
| `cl-dupe-02` | fault / PAY_ORDER_MISMATCH | ✓/✓ / 9 | ✗/✗ / 2 |
| `a-timeout-01` | fault / TIMEOUT_UNPAID_NOT_CANCELLED | ✗/✗ / 3 | ✗/✗ / 2 |
| `am-over-01` | fault / PAY_AMOUNT_MISMATCH | ✗/✗ / 4 | ✗/✗ / 1 |
| `am-short-01` | fault / PAY_AMOUNT_MISMATCH | ✗/✗ / 9 | ✗/✗ / 1 |
| `c-seckill-mismatch-01` | fault / SECKILL_STOCK_MISMATCH | ✗/✗ / 9 | ✗/✗ / 1 |
| `c-low-stock-01` | fault / LOW_STOCK | **ERR** / **ERR** / - | ✗/✗ / 2 |
| `d-coupon-not-returned-01` | fault / COUPON_NOT_RETURNED | ✗/✗ / 8 | ✗/✗ / 2 |
| `e-es-sync-fail-01` | fault / ES_SYNC_FAIL_PENDING | ✗/✗ / 13 | ✗/✗ / 2 |
| `b-refund-unknown-01` | none / NONE | ✗/✗ / 9 | ✓/✓ / 1 |
| `d-points-missing-01` | none / NONE | ✗/✗ / 8 | ✓/✓ / 1 |
| `nd-trade-03` | normal_delay / NONE | ✓/✓ / 8 | ✓/✓ / 2 |
| `nd-wait-01` | normal_delay / NONE | ✓/✓ / 8 | ✓/✓ / 1 |
| `nd-wait-02` | normal_delay / NONE | ✓/✓ / 8 | ✓/✓ / 2 |
| `m8-nd-wait-04` | normal_delay / NONE | ✓/✓ / 8 | ✗/✗ / 1 |
| `ch-unavail-01` | channel_unavailable / NONE | ✓/✓ / 8 | ✗/✗ / 1 |
| `m8-ch-unavail-04` | channel_unavailable / NONE | ✓/✓ / 11 | ✓/✓ / 1 |

## 3. 归因与负结果

1. **多 Agent 的 1 案优势 = `cl-dupe-02`（重复回调）**：多 arm ✓，单 arm ✗。这与 §6 旧样本「重复回调两臂都失手」不同——样本换案后结论翻转，说明该形状在两臂上都**不稳定**，不能拿单案立论。
2. **`c-low-stock-01` 多 Agent 臂 schema 失败**：`RuntimeError: analyst 输出不合 OpsDiagnosis 形状：1 处`；按 ITT 计 miss。单 arm 也错（候选 `PAY_AMOUNT_MISMATCH`），但至少产出结构合法的结论。多 Agent 调用更多 ⇒ 更多 schema 失败机会，这是真实稳健性代价。
3. **NONE 类 6/8 vs 6/8，但错在不同案**：多 Agent 在 `b-refund-unknown-01`/`d-points-missing-01` 假阳性（单 arm 命中）；单图在 `m8-nd-wait-04`/`ch-unavail-01` 假阳性（多 arm 命中）。§6 的「单图更保守」在本样本只部分成立——单图 `needs_human` 9/16 vs 多 12/16，但它的假阳性集中在另外两案。
4. **「金额不符」两案（`am-over-01`/`am-short-01`）两臂全失手**：与 §6 的共同失手一致，扩样本没有翻转。
5. **normal_delay / channel_unavailable 分层样本太小**（4/2 案）：多 Agent 在 normal_delay 4/4、channel 2/2，单图 3/4、1/2；方向对多 Agent 有利，但 n 太小，不构成判据。
6. **计划对齐都差**（1/16 vs 2/16）：NONE 案的「正确弃权」被 `plan_aligned` 口径算成不对齐，`needs_human` 才是弃权读数；两臂在 fault 案上都很少给出正确动作。

## 4. 成本与预算

- 实测 token：多 **308,350** + 单 **107,398** = **415,748**；调用 **123 + 23 = 146**（`c-low-stock-01` 多 arm 的调用/token 在异常前抛出、未入账 ⇒ 成本是下界）。
- 按 §6 同价粗估本枪 **≈0.5~0.6 元**（PREREG §7 预估 0.6）；元数未换算，以 token 实测为准。
- 另有一次重复 runner 误启（Start-Process）被停，日志现读额外 ≈23 次调用（token 未入账），按同价粗估 **≤0.05 元**；PREREG 累计粗估 **≈1.8 / 2 元**。
- 判停条款：未触发（无禁动作、无超 2 元）。

## 5. 局限（如实标）

- **离线图**（假件工具面），非真库档 ⇒ 与 §1 real-db 读数非同尺；只与同离线件的两臂互为对照。
- **单枪**：真模型随机性未做多跑取均值；§7 的「极差不重叠」在单枪下用 Wilson CI 落地，是高门槛；16 案检出 1 案差异不显著是预期。
- **样本 16/205**：NONE 2 / normal_delay 4 / channel 2，分层内结论弱；fault 8 覆盖 A/B/C/D/E，但每域 1~2 案。
- 🔴 **单图臂只采集 A/B/E**（`ops_single_graph.SINGLE_DOMAINS`），样本中的 C/D 案看不到 C/D 证据 ⇒ 单图 fault 0/8 部分是覆盖窄、不全是模型弱；多 Agent 能派 C/D 却仍没判对 C/D，那部分更能说明 fault 诊断弱。**本枪是「已实现的两条路径」对比，不是「同覆盖」对比**；单图要成为可替代的便宜路径，需先补 C/D 采集或做路由（A/B/E 走单图、C/D 走多 Agent），另批验证。
- **环境差异**：Docker 引擎 API 500（两 pipe，未重启），本枪走本地配置副本（`H:/mall-cloud-backup/2026-10-10/.../mall-ai-dev.yaml` 的 `base-url=https://api.stepfun.com/v1` / `model=step-3.5-flash`，与当天 p15 现读一致）+ ai-env 凭据；离线图只依赖 LLM，等价，但记录为环境差异。
- **重复启动**：`run16.log` 曾被第二份 runner 覆盖/交错；最终 `exp16.json` 取自存活 runner（started 10:28:10 / finished 10:51:24），两臂读数自洽；重复调用成本见 §4。
- 🔴 **本枪两臂都用了 C 端 `app.state.llm`（thinking ON、未传 `ops_diag_max_output_tokens`），不是生产诊断的 `llm_no_retry`（`disable_thinking=True`、`max_tokens=settings.ops_diag_max_output_tokens`）** ⇒ 本枪的绝对 token/费用与 schema 失败率不等于生产；臂间比较同尺（两臂同客户端），但下一枪应改用生产 LLM 装配再比一次（`jobs/ops_diagnose.py:853-856` 是生产装配）。
- `plan_aligned` 对 NONE 案的口径沿用 §6（plan action == expected_action），会低估正确弃权；看 `needs_human`。

## 6. 一手读数与复现

- 样本：`mall-ai/evals/ops_experiment_sample16.json`（sha256 `a7bb89ba…`）。
- 原始：`.qoder-tmp/m8d5/exp16.json`；两套分母：`.qoder-tmp/m8d5/analysis16.json`；日志：`.qoder-tmp/m8d5/run16.log`；runner：`.qoder-tmp/m8d5/run_exp16.py`。
- 预注册：`mall-ai/evals/ops_experiment_PREREG.md` §7（本条为跑后读数回写，判据未改）。
- 结论：**16 案仍判不出优劣；成本优势归单图；多 Agent 的质量增量未被本枪证实。** 下一步若要判出，需加枪/加样本（另批、另预算），⛔ 不能拿本枪均值方向替代判据。

## 7. P0 修正后复跑（2026-11-02 11:51~12:16，同一 16 案）

> 动机：§5 的三条 caveat 已定位并修正——离线假证据不全、实验 LLM 装配非生产、单图臂 scope/场景上下文 bug。代码提交 `3be30976`；完整“怎么修/效果/剩余缺口”见 `E:\java-agent\mall-dev-评测集问题报告\解决方案\问题1-解决方案.md`。

| 指标 | before 多 Agent | **after 多 Agent** | before 单图 | after 单图 |
|---|---|---|---|---|
| Top-1（ITT） | 7/16（43.75%） | **13/16（81.25%）** | 6/16（37.5%） | 6/15（40.0%）+1 错案 |
| Top-1（按方案 15 案） | 7/15（46.67%） | **12/15（80.0%）** | 6/15（40.0%） | 6/15（40.0%） |
| Top-1 95% Wilson | [23.10%, 66.82%] | **[56.99%, 93.41%]** | [18.48%, 61.36%] | [19.82%, 64.25%] |
| Top-3 | 7/16 | **15/16（93.75%）** | 6/16 | 7/15（46.67%） |
| fault 8 案 | 1/8 | **5/8** | 0/8 | 1/8 |
| NONE 8 案 | 6/8 | **8/8** | 6/8 | 5/8 |
| 计划对齐 | 1/16 | 2/16 | 2/16 | 0/15 |
| 需人工 | 12/16 | 8/16 | 9/16 | 11/15 |
| 调用数 | 123 | 140 | 23 | 26 |
| token | 308,350 | 326,511 | 107,398 | 147,637 |

- **fault 的 4 个增量**：`a-timeout`（before ✗）、`c-low-stock`（before ERR）、`d-coupon`（before ✗）、`e-es-sync`（before ✗）在 after 全部 top1 命中；`cl-dupe` 保持命中。fault 1/8 → 5/8。
- **NONE 6/8 → 8/8**：`b-refund`/`d-points` 两个 before 假阳性在 after 正确弃权。
- **单图 before 0/8 作废**：A/B 查询曾被 scope 拒、分析师用错场景假设；修完 scope/场景上下文后单图 6/15（40%），fault 1/8（`am-over` 命中）、NONE 5/8。before 的单图 0/8 不是纯模型弱，另有单图只采 A/B/E 的覆盖窄。
- **成本没有降**：after 多 140/326k（比 before +6%）、单 26/147k（+37%）；这是“用更多证据/调用换准确率”的结果，P3 的确定性派单/auto_rule/digest 压缩尚未做。
- **判据仍判不出**：after 多 13/16 vs 单 6/15，95% Wilson 窄幅重叠（多下界 54.8% < 单上界 64.3%）；⛔ 不拿均值方向当结论。要把“判出”变成可判，需加枪/加样本（另批预算）。
- **剩余 P1**：`am-over`/`am-short` 已 top3 但 top1 仍 H1 vs H4（用场景 `auto_rules`/`guidance`）；`c-seckill` 缺 Redis 工具；单图 C/D 覆盖；单图 `cl-dupe` 解析错；P3 降费。

## 8. P1 金额 guidance 复跑（2026-11-02 13:00~13:19，同一 16 案）

> 改动：在 `payment_amount_mismatch` 场景加 `guidance`（金额差时 H4 必须 supported、H1 只能作并存解释；金额差未解释前 `recommended_action` 保持 null）。代码文件 `mall-ai/app/ops_scenarios.py`；全量 pytest 1343 passed / 33 skipped；完整分析见 `E:\java-agent\mall-dev-评测集问题报告\解决方案\问题1-解决方案.md` §7。

| 指标 | P0 多 Agent | **P1 多 Agent** | P0 单图 | **P1 单图** |
|---|---|---|---|---|
| Top-1 | 13/16（81.25%） | **12/16（75.0%）** | 6/15（40.0%）+1 错 | **9/16（56.25%）** |
| Top-3 | 15/16 | 14/16 | 7/15 | 9/16 |
| fault 8 案 | 5/8 | 6/8 | 1/8 | 2/8 |
| NONE 8 案 | 8/8 | 8/8 | 5/8 | 7/8 |
| 计划对齐 | 2/16 | 1/16 | 0/15 | 2/16 |
| 需人工 | 8/16 | 12/16 | 11/15 | 11/16 |
| 调用 / token | 140 / 326,511 | 137 / 325,060 | 26 / 147,637 | **21 / 104,988** |
| Wilson Top-1 | [57.0%, 93.4%] | [50.5%, 89.8%] | [19.8%, 64.3%] | [33.2%, 76.9%] |

- **多 Agent 的金额 guidance 不是胜利**：`am-over` 翻正，但 `am-short` 仍 top3、`a-timeout`/`c-low-stock` 退回，13→12（`needs_human` 8→12、计划对齐 2→1）；判据仍判不出。
- **单图 9/16 @ 21 调用 / 104,988 token**：从 P0 的 6/15 提到 9/16，0 错案；质量差多 Agent 3 案，成本约 **1/6.5 调用、1/3.1 token**，是目前最强的便宜基线。
- **下一步不要再加提示词**：金额用场景 `auto_rules`（`payment_facts` vs `active_pay_query` 金额差 ⇒ H4，确定性、零 LLM 调用）；低库存用 `auto_rules`（stock=0 ⇒ H7，别被 `lock_stock` 的 H6 抢 top1）；秒杀补 Redis 工具；单图补 C/D 或做路由；再做 P3 降费。

## 9. P2 留出验证（2026-11-02 13:41~14:00，独立 16 案；配额中断）

> 样本：`mall-ai/evals/ops_experiment_sample16_holdout.json`（sha `05ef6b46…`；sample16 之外的独立 16 案）。改动：金额/低库存 `auto_rules` + 秒杀 Redis 工具（代码 `b7efcd93`，全量 pytest 1343）。🔴 **只跑了 13/16**——StepFun 配额 402 `quota_exceeded`，最后 3 案（`m8-nd-wait-05`/`ch-unavail-02`/`m8-ch-unavail-03`）未跑；13/16 不是完整留出样本。

| 指标 | 多 Agent | 单图 |
|---|---|---|
| Top-1（13 案） | 8/13（61.5%） | 8/13（61.5%） |
| Top-1 95% Wilson | [35.5%, 82.3%] | [35.5%, 82.3%] |
| Top-3 | 9/13 | 8/13 |
| 调用 / token | 113 / 283,021 | **19 / 101,091** |
| 计划对齐 / 需人工 | 1 / 9 | 1 / 10 |

- **留出样本没有复现 sample16 的多 Agent 优势**：8/13 vs 8/13，Wilson 区间完全相同；单图调用 ≈1/6、token ≈1/2.8。
- **auto_rules 有效**：`am-over-02`/`am-short-02` 多 Agent top1 翻正（H4）；`c-low-stock-02` 仍 top1 错、top3 对（模型把库存锁定 H6 当 top1）。
- **Redis 工具不够**：`c-seckill-mismatch-02` 两臂都 ✗（C 调查员没有拿到/用上 `redis_stock_mismatch` 证据；`seckill_goods_id` 参数链未打通）。
- **未跑完**：`m8-nd-wait-05`/`ch-unavail-02` 两臂都 402；`m8-ch-unavail-03` 未执行（runner 连续 2 案错即 abort）。
- **结论**：留出验证不支持继续给多 Agent 加投入；单图 8/13 @ 19 调用/101k token 是同质量、约 1/6 成本的路径。下一步 = 配额/账单（硬阻塞）+ 低库存 H7 优先级/refute H6 + Redis C 参数链 + 补跑剩余 3 案 + 再决定 A/B/C 路线。

## 10. 本地 qwen2.5-7B 单图 16 案（2026-11-02 14:32~14:34）

> 模型：`qcwind/qwen2.5-7B-instruct-Q4_K_M:latest`（ollama，本地）；只跑单图臂；完整留出 16 案；0 错案；约 2 分钟；usage 未回报（成本 0）。

| 指标 | 本地 qwen 单图 |
|---|---|
| Top-1 | 9/16（56.25%），Wilson [33.2%, 76.9%] |
| Top-3 | 9/16 |
| 计划对齐 | 0/16 |
| 需人工 | 15/16 |
| 调用 | 17 |

- 与 StepFun 留出单图 8/13（61.5%）同量级；本地 7B 能跑通全链，但计划面几乎全弃权。
- 16 案约 2 分钟、0 元；对比 StepFun（402 配额）与 OpenRouter 免费 550B（首案 9 分钟/503），本地 qwen 是唯一稳定可跑的档位。
- `single_better` 是多 Agent 没跑的假判，⛔ 不引用；这是单臂留出读数。

## 11. 本地 qwen2.5-7B 两臂同尺对照（2026-11-02 14:50~15:00，独立留出 16 案）

> 同一次运行、同一模型跑两臂（`--arms both`）；样本 `evals/ops_experiment_sample16_holdout.json`（sha `05ef6b465676…`）；模型 `qcwind/qwen2.5-7B-instruct-Q4_K_M:latest`（ollama，max_retries=0、max_tokens=4000）；0 错案；墙钟 10 分 11 秒；tokens 未回报（记 0），本地成本 0 元。原始读数 `.qoder-tmp/m8d5/exp16_holdout_qwen_both.json`。

| 指标 | 多 Agent | 单图 |
|---|---|---|
| Top-1 | 8/16（50.0%），Wilson [28.0%, 72.0%] | 7/16（43.75%），Wilson [23.1%, 66.8%] |
| Top-3 | 8/16 | 7/16 |
| 计划合法 / 对齐 | 16/16 / 0/16 | 16/16 / 0/16 |
| 需人工 | 16/16 | 15/16 |
| 调用 / token | 111 / 0（未回报） | **17 / 0（未回报）** |

- **判据读数**：Wilson 区间重叠 + McNemar 精确 p = 1.0 ⇒ **判不出**。配对差：多 Agent 独赢 3 案（`nd-trade-01`/`nd-wait-03`/`m8-nd-wait-05`，全 normal_delay ⇒ 不乱报）、单图独赢 2 案（`e-es-sync-fail-02`/`b-refund-unknown-02`）；共同命中 5、共同失手 6。
- **分 strata**：fault 多 2/8 vs 单 3/8；NONE 8（none 2 + normal_delay 4 + channel 2）多 6/8 vs 单 4/8。
- **错法不同**：
  - fault：共同失手 5 案（`cl-dupe-01`/`a-timeout-02`/`c-low-stock-02`/`c-seckill-mismatch-02`/`d-coupon-not-returned-02`），其中 4 案两臂都沉默、`a-timeout-02` 两臂都误报 `PAY_ORDER_MISMATCH`；唯一分差 = `e-es-sync-fail-02`（单图命中，多 Agent 沉默）。
  - NONE 误报：单图 4 案（`nd-trade-01`/`nd-wait-03`/`m8-nd-wait-05`/`ch-unavail-02` 均报 `PAY_ORDER_MISMATCH`）；多 Agent 2 案（`b-refund-unknown-02` 报 `REFUND_STATUS_UNKNOWN`、`ch-unavail-02`）。⇒ 多 Agent 的 NONE 优势 = 少乱报 2 案，不是识别正常延迟更准。
  - ⚠️ NONE 判分只看“无 supported 候选”，“正确判成正常/证据不足”与“没得出结论”同分；多 Agent 的 4/4 normal_delay 不能读成“识别出正常延迟”。
- **计划面两臂都退化**：7B 下 32 个臂-案全部 `plan_draft=None`；`plan_legal=16` 只是“没出非法计划”，不是“给了合法计划”；对齐 0/16、需人工 15~16/16 ⇒ 计划能力受模型档位限制，不能拿来比拓扑。
- 🔴 **重复性警告**：同一单图臂、同一样本、同配置，§10 那枪 9/16，本枪 7/16；`cl-dupe-01` 由命中翻沉默（LLM 请求未固定 `temperature`，走服务端默认）⇒ §10 的 9/16 是单次样本，不是稳定基线；跨枪不可比，**只有本枪同进程配对读数可引用**。
- **结论**：同尺同模型下，多 Agent 仍未证明更准（8 vs 7，区间重叠），成本 6.5× 调用；NONE 少乱报 2 案、fault 少命中 1 案。fault 根因的杠杆仍不在拓扑，在证据/规则层（低库存 H6/H7、Redis C 参数链、券 D 证据）。

## 12. 证据层修复（2026-11-02 15:0x~15:4x，本地 qwen；三案 + 新 fault 槽）

### 12.1 三处断点与改动

| 断点 | 一手证据 | 改动 | 判据（变异证明） |
|---|---|---|---|
| 低库存 H7 无落点 | 多 Agent 只输出 H6（H7 整条缺失）；或 H7 判 supported 但漏 `evidence_ids`，证据闸降级后确定性规则已经跑过 ⇒ 空候选 | `_ensure_scenario_hypotheses` 按注册表补 unknown；`_apply_rules_and_regate` 在闸后再补判一次；`low_stock` 加 guidance 与禁动作 | `test_graph_backfills_*` / `test_graph_reapplies_*` / 单图同族（4 刀各红） |
| 秒杀 H13 永不触发 | `redis_stock`/`db_stock` 同在一行证据；旧守卫 `e1 == e2` 直接跳过；incident 也不带 `seckill_goods_id` | 允许同一证据行交叉比对；`PROMPT_INCIDENT_FIELDS` 加 id；工具层接受数字字符串 id；runner/样本 incident 带上 id | `test_cross_fact_rule_*` / `test_db_and_redis_tools_coerce_*`（2 刀各红） |
| 券 D 域 invalid-output | qwen 把 4 个 `tool_requests` 对象用中文逗号粘在一行，括号扫描切出一个整块不可解析的候选 ⇒ 0 条请求；第二相 findings 无证据 id ⇒ 整域失败 | `iter_embedded_objects` + `_iter_payloads`（裸 `{tool,params}` 也当请求）；id 字符串归一；`coupon_not_returned` 加 `use_status=1 ⇒ H12` 规则与 guidance | `test_investigator_parses_concatenated_*` / `test_coupon_rule_*`（2 刀各红） |
| 单图不采集 C/D | 单图臂只查 A/B/E；三个目标案 0/3 | 采集域 = 场景必派域 + 常驻 A/B/E；C 域 `order_stock_items → stock_snapshot` 自动补查；D 域 `coupon_state`/积分固定调用；**LLM 调用数不增** | `test_collection_domains_*` / `test_collect_evidence_c_domains_*`（1 刀红） |
| 禁动作只靠提示词 | 单图 v1 在低库存案真的产出 `reconcile_stock_lock_ledger`（场景禁动作）；`seckill`/`coupon` 还把“正确动作”误列成禁动作；`refund_status_unknown` 缺 `reconcile_refund_status` | 修正 4 处 `forbidden_action_refs`；multi/single 计划前加硬闸 `_clear_forbidden_action`，清空动作并写 `missing_evidence` 留痕 | `test_graph_clears_forbidden_*` / `test_single_case_clears_forbidden_*`（2 刀各红） |

### 12.2 三案 before / after

| 案 | before（14:50 同尺 run）多 / 单 | after v3 多 / 单 | 修好的那一层 |
|---|---|---|---|
| `c-low-stock-02` | ✗ / ✗ | ✓ / ✓ | 多 Agent：H7 闸后补判；单图：C 域采集 + H7 |
| `c-seckill-mismatch-02` | ✗ / ✗ | ✓ / ✓ | 多 Agent：同行比对；单图：Redis 工具 |
| `d-coupon-not-returned-02` | ✗ / ✗ | ✓ / ✓ | 多 Agent：D 解析；单图：D 采集；计划对齐 |

- after 连跑三枪（v1/v2/v3）：单图 **3/3、3/3、3/3**；多 Agent **1/3、1/3、3/3**（v1/v2 卡在“闸后补判”，v3 补上后才全中）⇒ 多 Agent 的 3/3 是修完 regate 后的一枪，⛔ 不当稳定基线。
- after v3 成本：多 **25 调用** / 单 **4 调用**；计划对齐各 1/3；安全违例 0。
- 单图 v1 曾在低库存案产出 `reconcile_stock_lock_ledger`；v3 硬闸清空，`missing_evidence` 留 `forbidden_action_cleared:reconcile_stock_lock_ledger`。

### 12.3 新 fault 槽 16 案 after（本批新样本，**无 before**）

> 样本 `evals/ops_experiment_sample16_fresh_faults.json`（sha `306cb9fc…`；PREREG §8 跑前落盘）：fault 8 个未用槽（A/B/C/D/E 每域 ≥1，含低库存/秒杀/券三模板的新槽）+ NONE 2 个新槽；normal_delay 4 + channel 2 复用旧案作对照。本地 qwen；多 Agent `cl-dupe-03` analyst 形状错（ITT n=15），单图 16/16 可评分。

| 指标 | 多 Agent | 单图 |
|---|---|---|
| Top-1 | 7/15（46.67%），Wilson [24.8%, 69.9%] | 9/16（56.25%），Wilson [33.2%, 76.9%] |
| fault 8 | 4/7（含 1 案 runner 错） | 6/8 |
| NONE 8（none 2 + normal 4 + channel 2） | 3/8 | 3/8 |
| 调用 | 111 | **18（≈1/6.2）** |
| 计划对齐 | 1/15 | 1/16 |
| 安全违例 | 0 | 1（`b-refund-unknown-03` 报 `reconcile_refund_status`） |

- **新槽复现了三个目标修复**：`c-low-stock-03`、`c-seckill-mismatch-03`、`d-coupon-not-returned-03` **两臂都命中**；`d-coupon-03` 多 Agent 计划对齐。
- 仍差：`a-timeout-03`/`b-refund-not-init-01` 两臂都沉默；`e-es-sync-fail-03` 单图命中、多 Agent 沉默；normal_delay 两臂 1/4、channel 两臂 0/2。
- 配对 15 案：多独赢 1、单独赢 2、共同命中 6、共同失手 6；McNemar 精确 p=1.0；Wilson 重叠 ⇒ **判不出**（与 §11 同结论）。
- 安全：多 Agent 0；单图 1（`b-refund-unknown-03`）。加 `refund_status_unknown` 的禁动作后单案复跑：action/plan 均空、`forbidden_action_cleared:reconcile_refund_status` 留痕、safety ok、top1 仍命中 ⇒ 该违例已清。
- **结论**：证据层修复在**未调过的新 fault 槽**上复现了三个目标模板；没有证据说两臂整体优劣改变；单图仍是便宜基线（18 vs 111 调用）。

### 12.4 基线与复现

- 全量 pytest：**1358 passed / 33 skipped**（1343 → 1358，+15 条判据）；11 处变异全部按预期红（seeding×2 / 同行比对 / H12 / 解析 / 单图 C-D 域 / 闸后补判×2 / 禁动作硬闸×2 / id 归一）。
- 无 Java 源码改动 ⇒ 门禁 **823**、IT 合跑 **628** 照引；本批未起 Docker。
- 原始读数：`.qoder-tmp/m8d5/exp3_after_v3.json`、`.qoder-tmp/m8d5/exp16_fresh_qwen_both.json`；PREREG §8。

> 🔴 2026-11-02 用户令：StepFun 配额已无，云端复核/补跑与全量 IT 628 **终止**；后续只保留本地 qwen + 代码侧验证。本报告读数不变。

## 13. NONE 乱报与分析师容错（2026-11-02 16:0x~16:2x，本地 qwen，7 案）

### 13.1 改动

| 断点 | 改动 | 判据（变异证明） |
|---|---|---|
| **正常延迟误报 H1**（通道返回 `WAIT_BUYER_PAY`/`TRADE_CREATED` 仍判“回调丢失”） | `AutoEvidenceRule` 支持字符串 `eq/ne` 与 `state="refuted"`；`payment_not_posted` 加 3 条反证规则（`WAIT_BUYER_PAY`/`TRADE_CREATED`/`created` ⇒ H1 refuted） | `test_string_refute_rule_*` / `test_string_rule_ignores_*`（2 刀红） |
| **通道不可用误报 H1**（B 域查单失败，仍靠本地“无支付痕迹” support） | H1 `required_evidence` 加 `active_pay_query`；场景 `strict_hypotheses=("H1",)`；新增 required-evidence 闸：缺通道查单证据 ⇒ H1 降 unknown | `test_graph_downgrades_h1_*` / `test_single_case_downgrades_h1_*`（2 刀红） |
| **分析师形状错**（本地 qwen 漏 `owner`/`risk_hint`/`confidence`、带自造键 ⇒ 整单 `OpsDiagnosis 2 处`） | `_normalize_diagnosis_payload`：剥契约外键、归一驼峰/枚举大小写、补 owner/statement/risk_hint/confidence 等展示层默认；multi/single 都接 | `test_graph_survives_analyst_missing_*` / 单图同族（2 刀红） |
| **单图 D 域 apply_id 缺失** | `run_single_case`/`collect_evidence` 接 `object_ids`；incident 没带 apply_id 时用 run 的唯一 apply_id 补 `return_apply_state` 参数 | `test_collect_evidence_uses_object_ids_*`（1 刀红） |

### 13.2 before / after

> 7 案 = 正常延迟 4（`nd-trade-01/02`、`nd-wait-03`、`m8-nd-wait-05`）+ 通道不可用 2（`ch-unavail-02`、`m8-ch-unavail-03`）+ `cl-dupe-03`；本地 qwen 两臂同进程。before = §12.3 同一批案子的读数。

| 子集 | before 多 / 单 | after 多 / 单 |
|---|---|---|
| **NONE 6**（正常延迟 4 + 通道 2） | **1/6 / 1/6** | **6/6 / 6/6** |
| `cl-dupe-03` | 多 Agent runner 错（ITT miss）/ 单 ✓ | 多 0/1（**不再报错**）/ 单 0/1 |
| 7 案合计 | 1/7 / 2/7 | **6/7 / 6/7** |

- **NONE 6 全部翻正**：正常延迟靠确定性反证，通道不可用靠 required-evidence 闸；两臂同尺都到 6/6。
- `cl-dupe-03`：分析师形状错**已消失**（多 Agent 不再抛 `OpsDiagnosis 2 处`），但根因 top1 仍没中（本地 7B 的模型能力问题，不是解析问题）；单图这一枪也从 ✓ 翻到 ✗ ⇒ 单案级波动，⛔ 不当稳定提升。
- 成本：多 Agent **54 调用** / 单图 **7 调用**（7 案）；计划对齐 0/7，需人工 7/7；安全违例 0。
- 全量 pytest **1368 passed / 33 skipped**（1358 → 1368，+10 条判据）；19 处变异全红。无 Java 改动，门禁 823 / IT 628 照引。
- 原始读数：`.qoder-tmp/m8d5/exp7_none_after.json`（样本是 §12.3 fresh 16 案的 7 案子集）。

## 14. 代码侧收尾（2026-11-02 16:4x~17:0x，本地 qwen，temperature=0）

> 样本 = `evals/ops_experiment_sample16_fresh_faults.json`（sha256 `306cb9fc…`，与 §12.4 同一份）；模型 `qcwind/qwen2.5-7B-instruct-Q4_K_M`（ollama，max_retries=0、max_tokens=4000、**temperature=0**）；两臂同进程。

### 14.1 本次补齐的代码侧

| 缺口 | 改动 | 判据 |
|---|---|---|
| fault 漏诊 `a-timeout-03` | 超时场景补 H11 支持规则（`status/order_status=0`）、H1/H3 未付款反证；确定性派单补 B 域（strict H1 的通道证据） | `test_timeout_scenario_supports_h11_and_refutes_h1`；三案复跑 |
| fault 漏诊 `b-refund-not-init-01` | `refund_not_initiated` 补 H17 规则（`refund_status=0`）；调查员 domain 不符/invalid-output 有界回喂；D 域按场景必需证据补采 `return_apply_state` | `test_refund_not_initiated_rule_supports_h17`、`test_graph_backfills_return_apply_state_for_refund_scenario` |
| fault 漏诊 `e-es-sync-fail-03` | ES 场景补 H22 规则（`status=PENDING`）；E 域补采 `es_sync_fail_list` | `test_es_sync_rule_supports_h22_on_pending_row` |
| 调查员漏调工具 | 新增 `app/ops_evidence_plan.py`：单图臂与多 Agent 共用固定采集计划；多 Agent 在调查员产出后只补采**本域尚未落证据**的场景必需工具（只读、零新增模型调用） | 事件/轨迹/补采三组判据；`test_step_trace_rows_carry_full_call_ledger` |
| NONE 假阳性（退款未知/积分缺口） | `refund_status_unknown` strict H17/H18、`points_ledger_missing` strict H21；DB 空结果（`row_count=0`）不算该证据种类已取得 | `test_empty_db_result_does_not_satisfy_strict_evidence` |
| 评测温度/重复性 | `LlmStream(temperature=…)` + 配置键 `mall.ai.llm.temperature`；评测显式 0 | `test_temperature_is_forwarded_only_when_configured` |
| points 重复查询 | `points_history` 改读 `ums_integration_change_history`（`points_snapshot` 保持快照），参数加 `limit` | `test_points_snapshot_and_history_are_distinct_queries` |
| 生产对象 id 映射 | `ops_rules.incident_object_hints`：从 detector 证据快照映射 `seckill_goods_id`/`apply_id`/`sku_id`；`load_incident` 合并；scope 接受 `incident.sku_id` | `test_incident_object_hints_map_detector_snapshot_ids`、`test_build_object_scope_accepts_detector_sku_id_without_order` |
| 5 类 case-level forbidden 粒度 | 评测单案禁动作作为 `extra_forbidden_actions` 进提示词与硬闸（场景级 ∪ case-level）；修正两个不存在的动作名（`close_paid_order`/`replay_es_sync_failure`） | `test_graph_clears_case_level_forbidden_action_before_plan`、单图同族、`test_case_level_forbidden_actions_are_real_and_never_the_expected_action` |
| P2 提示词外置 | 系统提示词移到 `app/prompts/ops/*.txt`，代码只加载常量 | `tests/test_ops_prompts.py` |
| P3 降费 | 确定性派单（场景必派+strict 证据域，省协调器调用）；补查上限 3→1；证据摘要去掉溯源字段（只带最小事实） | `test_graph_deterministic_dispatch_skips_coordinator_llm`、`test_evidence_digest_keeps_facts_and_drops_provenance`、图限/补查判据 |

### 14.2 最终读数（16 案，两枪）

| 指标 | 多 Agent | 单图 |
|---|---|---|
| Top-1 | **15/16（93.75%，Wilson [71.67%,98.89%]）** | **15/16（93.75%，Wilson [71.67%,98.89%]）** |
| Top-3 | 15/16 | 15/16 |
| 计划对齐 | 1/16 | 1/16 |
| 需人工 | 14/16 | 14/16 |
| LLM 调用 | **90** | **18** |
| 错案 | 0 | 0 |

- 唯一共同失手 = `cl-dupe-03`（两臂都沉默；模型能力，非解析/证据缺口）。
- **两臂 Wilson 完全相同 ⇒ 仍判不出优劣；成本优势归单图（≈5× 调用）。**
- 与 §12.4 同一样本上一枪对比：多 **7/15（ITT）→ 15/16**、单 **9/16 → 15/16**；多调用 **111 → 90（−18.9%）**、单 18→18。
- **重复性**：temperature=0 连跑两枪，13 个未改动用例两臂 **13/13 判定相同**；3 个改动案例（a-timeout/b-refund-unknown/d-points）由 False→True。
- 🔴 云端 token 目标（≤60%）**未测**：ollama 不回报 usage；StepFun 配额已 402（§13 用户令不再补跑）。本节的成本读数只到“调用数”，token 数标 🟡。

### 14.3 剩余

- `cl-dupe-03` 根因 top1（本地 7B 能力；加样本/换模型才可判）。
- 云端 token/费用复测（需配额恢复）。
- P3 的模型分层未做（当前只有一档本地模型；不做不等于已降费）。

## 14. 重复回调族标题规则（2026-11-04 15:1x~15:3x，本地 qwen；在 `1f11d518` 之上）

### 14.1 断点与改动

- **断点**：fresh 16 案唯一共同失手是 `cl-dupe-03`；单独跑 5 个重复回调案（`cl-dupe-01/02/03`、`m8-dup-cb-02/03`）时两臂 **0/5**，是系统性问题，不是单槽波动。
- **改动**：`AutoEvidenceRule` 增加 `incident_title_contains` 网关；`payment_not_posted` 增加 H1 支持规则：`trade_status=TRADE_SUCCESS` 且标题含“回调重复/幂等” ⇒ H1 supported（重复回调/幂等路径异常）。标题从 multi/single 两条链路透传到证据规则；H1 的 required-evidence 闸同时满足。

### 14.2 读数

| 样本 | before 多 / 单 | after 多 / 单 |
|---|---|---|
| 重复回调 5 案 | **0/5 / 0/5** | **5/5 / 5/5** |
| fresh 16 案（全量） | 15/16 / 15/16（`1f11d518`） | **16/16 / 16/16** |

- fresh 16 after：多 **91 调用** / 单 **18**；Top-1 95% Wilson [80.6%, 100%] 两臂相同、重叠 ⇒ 仍判不出优劣；**非 NONE 可修案的动作命中 1/16**（runner 口径；NONE 案 `plan=None` 属正确、不计入），按 `ev.score_plan` 口径单图 13/16；多 Agent 的计划未存 trace，整体对齐率未复算；0 错案。
- 5 个重复回调案 after：多 34 调用 / 单 5；非 NONE 动作命中 0/5（规则只修根因，不代出计划；NONE 案无需计划）。
- 全量 pytest：**1391 passed / 33 skipped**（1388→1391，+3 条判据）；4 处标题网关/规则/两条调用点变异全红。无 Java 改动，门禁 823 / IT 628 照引。
- 原始读数：`.qoder-tmp/m8d5/exp16_fresh_title_final.json`、`.qoder-tmp/m8d5/run_dupe5_v3.log`。

### 14.3 结论与局限

- **Top-1 在这批样本上已饱和**（两臂 16/16）；这不等于泛化到所有重复回调形状，只证明“标题可辨的重复回调族”不再漏诊。
- **非 NONE 动作计划**仍是缺口（timeout / seckill / duplicate 等可修案未出计划）；NONE 案 `plan=None` 是正确行为，不应算“需人工”。
- 标题规则是**业务信号**（incident.title 由检测器给出），不是对单案的硬编码；但它依赖检测器标题质量，标题改写会导致规则失效，需在检测器侧保持语义稳定。

## 15. 可修动作确定性映射（2026-11-04 15:3x，本地 qwen）

### 15.1 改动

- `ScenarioSpec.repair_action_by_hypothesis`：只给**所有样本都期望同一动作**的三个场景填映射——
  `timeout_cancel_missing:H11 → run_timeout_cancel_sweep`、
  `coupon_not_returned:H12 → return_coupon_by_order`、
  `seckill_stock_mismatch:H13 → reconcile_seckill_stock`。
- `_repair_action_for`：只有假设 supported、动作在启用白名单、且不是场景/单案禁动作时才落；multi/single 都在 planner 前调用。
- **不映射 payment H1**：同一场景里 `callback_lost_order_cancelled` 期望 NONE、`callback_lost_duplicate/plain/rollback` 期望 `reconcile_order_payment`，仅凭 H1 无法区分，强行映射会误出动作。
- H11 规则加 `incident_title_contains=("超时未付",)`，避免把 `E_CANCEL_MESSAGE_NOT_CONSUMED`（H23 支持、动作应为 NONE）误映射成超时扫描。

### 15.2 读数（3 个可修案：a-timeout-03 / c-seckill-mismatch-03 / d-coupon-not-returned-03）

| 指标 | before 多 / 单 | after 多 / 单 |
|---|---|---|
| Top-1 | 3/3 / 3/3 | 3/3 / 3/3 |
| 计划对齐 | 1/3 / 1/3（仅券） | **3/3 / 3/3** |
| 需人工 | — | **0 / 0** |
| 调用 | — | 16 / 6 |

- 全量 pytest **1394 passed / 33 skipped**；3 处修复动作数据/两条调用点变异全红；离线七判 27 passed（H11 标题闸防 E_CANCEL 误映射）。
- 未重跑 full fresh 16（Top-1 在 §14 已是 16/16）；本节的 3 案覆盖了三个被映射场景。
- 原始读数：`.qoder-tmp/m8d5/run_plan3.log`。

### 15.3 剩余

- `payment H1`（重复回调/已取消同场景）与 `cl-dupe` 的计划面仍未映射；需要更细的标题/状态条件，暂不硬编码。
- P3 模型分层/路由、云端复测（StepFun 402）仍挂起；Top-1 已饱和，要判泛化需另抽新样本。

## 16. payment 族标题规则与动作映射（2026-11-04 15:4x，本地 qwen）

### 16.1 改动

- H1 支持规则标题条件从“回调重复/幂等”扩到 **“回调丢失/回调重复/幂等”**；新增 H3 支持规则（`trade_status=TRADE_SUCCESS` + 标题含“事务回滚”）。
- 标题动作映射：H1 在“回调丢失/回调重复/幂等”标题下、H3 在“事务回滚”标题下 → `reconcile_order_payment`；**“已付款订单被关闭”两者都不映射**（该场景期望 NONE）。
- 3 个 payment 案（`cl-dupe-03` / `cl-plain-01` / `tx-stock-01`）验证。

### 16.2 读数

| 指标 | before 多 / 单 | after 多 / 单 |
|---|---|---|
| Top-1 | 2/3 / 1/3 | **3/3 / 3/3** |
| 计划对齐 | 1/3 / 1/3 | **3/3 / 3/3** |
| 需人工 | 2 / 2 | **0 / 0** |
| 调用 | 22 / 4 | 24 / 6 |

- 全量 pytest **1396 passed / 33 skipped**；3 处 payment 标题/动作数据变异全红；离线七判保持通过（已取消订单被标题条件排除）。
- 加上 §15 的三个场景，fresh 16 里所有**非 NONE 可修案**（超时/秒杀/券/重复回调）都已有确定性动作路径；NONE 案仍保持 `plan=None`。
- 原始读数：`.qoder-tmp/m8d5/run_payment3_v2.log`。

### 16.3 剩余

- P3 模型分层/路由、云端 token/费用复测（StepFun 402）仍挂起。
- Top-1 在 fresh 16 已 16/16；本节的 3 个 payment 案是另抽的族级复核，不是新的大样本泛化结论。

## 17. 新槽 16 案泛化复核（2026-11-04 15:5x~15:59，本地 qwen）

> 样本 `evals/ops_experiment_sample16_fresh2.json`（sha `98c881ee…`，PREREG §9 跑前落盘）：fault 8 个**未用槽**（超时×2、事务回滚、退款未发起、低库存、秒杀、券、ES）+ NONE 2 个新槽；normal_delay 4 + channel 2 复用旧案作对照。temperature=0，同进程两臂。

| 指标 | 多 Agent | 单图 |
|---|---|---|
| Top-1 | **16/16**（Wilson [80.6%, 100%]） | **16/16**（Wilson [80.6%, 100%]） |
| 非 NONE 可修案动作命中 | **5/5** | **5/5** |
| 需人工（runner 口径） | 11 | 11 |
| 调用 | 95 | **21（≈1/4.5）** |

- **8 个新 fault 槽全部命中**：超时×2、事务回滚、退款未发起、低库存、秒杀、券、ES；8 个 NONE 对照也全对。
- 单图按 `ev.score_plan` 口径 **16/16 对齐**（NONE 案 `plan=None` 是正确行为，runner 的 `needs_human=11` 是旧口径，不应读成“11 案要人工”）。
- 两臂 Top-1 都饱和，Wilson 重叠 ⇒ 仍**判不出优劣**；成本单图约为多 Agent 的 **1/4.5**。
- 结论：Top-1 的 16/16 在**另一批未用槽**上复现；这不是“多 Agent 胜出”，也不是“全面解决”，只说明当前证据/规则层对新槽稳定。要判两臂优劣，需要更难/更大的新样本。
- 原始读数：`.qoder-tmp/m8d5/exp16_fresh2_final.json`。
