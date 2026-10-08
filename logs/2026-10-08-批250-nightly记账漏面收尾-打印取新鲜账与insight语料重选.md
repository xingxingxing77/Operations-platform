# 批250 · nightly「记账漏面」收尾：成本账打印取新鲜 LEDGER + insight 语料重选（回放实测过守卫）（2026-10-08 21:1x · A 档零服务 · 零模型调用）

## 现象

批249 收口时登记的观察项：枪日志 **17 发 completion 2xx** vs 打印账面 **12 发** —— insight / text2sql / comment_analysis / rerank_l2 四档打印成 0，却都有产物与分。当时按 `app/cost.py` 头注的告诫推断「≥5 发真实支出没进账」。本批任务 = **先只读定位四个产品类的 `record_usage` 调用点，再定修法**（当日 nightly 日上限已用 1/1，不重跑全轮）。

## 排查过程

1. **只读审计四个产品类的记账调用点 —— 五处全在（含阳性对照）**：
   - `app/insight.py:109`（`record_usage("insight", self._llm)`，在 `_collect` 流读完处）；
   - `app/text2sql.py:171`、`app/analysis/comment_analysis.py:103`、`app/retrieval/rerank_l2.py:163`；
   - 阳性对照 `app/chains/marketing.py:215` —— 批249 账上 marketing **2 发已进账** ⇒ 自然段的记账机制本身是通的。
   ⇒ **「≥5 发没进账」的推断不成立：账本没有丢记账，根因在别处。**
2. **根因一（打印时机）· 三行码现证**：
   - `jobs/nightly_eval.py:690` 把 `LEDGER.summary_text`（bound method）交给 `run_nightly`；
   - `run_nightly:247-248` 在**自然语言段收尾**（返回前）物化快照：`report.cost_summary = cost_summary()`；
   - 结构化段在 `run_nightly` **返回之后**才跑（`:692` `run_structured(...)`）⇒ 它的 5 发记账发生在快照之后，而旧打印面（`:708` `print(report.cost_summary)`）打印的正是那份快照。
   - **对账**：17 发 = 12 发（chat 2 + marketing 2 + judge 8，快照内）+ **5 发**（t2s 2 + ca 2 + rerank_l2 1，快照外、只差打印）。
   - 「结构化段的调用会进账」这点有**既有测试钉着**：`tests/test_nightly_eval.py:315-324` —— `:321-323` 断 `text2sql 2 / comment_analysis 2 / rerank_l2 1` 进账、`:324` 断结构化段不进 judge 档（本批 493 全绿含它）⇒ 记账点无需改动。
3. **根因二（insight 语料结构性打不到模型）**：
   - `insight.write()` 的守卫（`app/insight.py:75-81`）：空清单**或** `not _has_word_overlap(query, hits)` ⇒ 直接回 `NO_EVIDENCE_TEXT`、**零模型调用**（设计行为，测试钉着：`:499-510` 有据 ⇒ `calls==1`；`:513-522` 无据 ⇒ `calls==0`）。
   - 批249 里两题（`降噪耳机` / `跑步鞋`）**有检索命中但零 CJK 2-gram 重叠** ⇒ 走 no-evidence 分支（`insight calls=0` 是**真读数**，不是漏记）；裁判对固定话术仍给了 4.75 / 5.0（话术本身合口径，所以当初没暴露）。
   - **零成本回放**（`.qoder-tmp/b250/insight-replay.py`，只调 search + 守卫，⛔ 零模型调用；读数 `.qoder-tmp/b250/replay.log`）：

     | 查询 | hits | overlap | 判读 |
     |---|---|---|---|
     | 降噪耳机（旧） | 5 | **False** | 打不到模型 ← 批249 为何 calls=0 |
     | 跑步鞋（旧） | 5 | **False** | 同上 |
     | 手机（新） | 5 | **True** | 过守卫 |
     | 笔记本电脑（新） | 5 | **True** | 过守卫 |
     | 平板电脑（备选） | 5 | **True** | 过守卫（本批未用） |

4. **修法（两处，都不动契约）**：
   - `nightly_eval.py:711` 打印改**新鲜取账** `print(LEDGER.summary_text())`（+why-comment；`:690` 传参保留——`run_nightly` 的 `report.cost_summary` 仍是自然段的合法快照，其它读它的地方不受影响）；
   - `evals/nightly_smoke.json` 两题重选语料：`insight-search-1` 降噪耳机→**手机**、`insight-reco-1` 跑步鞋→**笔记本电脑**（回放现证过守卫；⛔ 守卫契约、测试与 no-evidence 分支一字未动）。

## 交付物

- `mall-ai/jobs/nightly_eval.py`（+4 −1：打印取新鲜账 + why-comment）；
- `mall-ai/evals/nightly_smoke.json`（两题 prompt 重选，diff 恰 2 行）；
- 本日志 + `logs/README.md` 索引行 + 队列状态头回写（`next_run_hint` 记「下一轮 nightly 的复验判据」）。
- 零 DDL、零 Java、零 dataId 改动、零模型调用（回放零成本）。

## 一手读数

| 项 | 读数 | 口径 |
|---|---|---|
| 记账调用点 | **5/5 在**：insight.py:109 / text2sql.py:171 / comment_analysis.py:103 / rerank_l2.py:163 / marketing.py:215（对照） | 逐文件 grep `record_usage(` |
| 打印时机机制 | 快照物化 `nightly_eval.py:247-248`（自然段收尾）**先于**结构化段 `:692` ⇒ 旧打印面=`自然段时刻`的账 | 逐行读码 |
| 17 发对账 | `grep -ac 'completions "HTTP/1.1 200 OK"' .qoder-tmp/b249/nightly.log` = **17（全 200）** = 12（chat2+marketing2+judge8，打印面现读）+ 5（结构化段，只差打印） | 批249 枪日志 |
| 既有测试钉结构化进账 | `test_nightly_eval.py:321-323` 断 `2/2/1` 进账、`:324` 断不进 judge —— 本批 **493 全绿**含它 | pytest |
| insight 守卫 | `app/insight.py:75-81` 两分支；测试 `:499-510`（calls=1）/ `:513-522`（calls=0） | 逐行读码 |
| 回放 | 上表 5 题：旧两题 **False**（现证批249 为何 0）、新两题 **True**；零模型调用 | `.qoder-tmp/b250/replay.log` |
| git diff | 2 文件 `6+/3−`（smoke.json 4±2、nightly_eval.py +4−1） | `git diff --stat` |
| pytest | **493 passed / 8.18 s**（基线 493 **不回退**；本批未加测试） | `mall-ai/.venv` |

## 三分法

- ✅ **已实测**：五处调用点（行号）；打印时机机制（码 + 17/12 对账 + 既有测试钉）；insight 守卫两分支与「批249 calls=0 是真读数」；回放 5 题（含旧两题 False 的现证）；打印修正已落码；pytest 493 不回退；环境无新增占用（A 档零服务，未起任何 JVM/容器）。
- 🟡 **已改未实测**（恢复后第一条命令）：**下一轮 nightly 的打印面**必须出现 `text2sql 2 / comment_analysis 2 / rerank_l2 1`（本批修的打印时机）与 `insight 2`（本批重选的语料，两题各 1 发）—— 今日 marker 已 1/1、日上限所限不能当日开窗。恢复后第一条命令：按 runbook §附铺栈后 `cd mall-ai && ./.venv/Scripts/python.exe jobs/nightly_eval.py`（判据另见队列 `next_run_hint`）。
- 🔴 **自我更正（入账）**：批249 的「≥5 发真实支出没进账」**推断有误** —— 更正为「5 发（结构化段）**已进账、只是打印早了**；insight 0 是**真无调用**（守卫）」。真正的缺口是**语料面**（insight 两题结构性打不到模型），不是记账面。⇒ `cost.py` 头注的告诫没错，但这次的实例属于「面（打印）≠ 账」，不是「账缺了」。
- ⚪ **非代码问题**：无。
