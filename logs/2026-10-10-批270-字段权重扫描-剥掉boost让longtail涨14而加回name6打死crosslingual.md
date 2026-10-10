# 批270 · AI/RAG 战役 Wave B / B4 第二格：商品面 BM25 字段权重三档扫描 ⇒ **落码了**（剥掉 `^3/^2/^2`）

时间：2026-10-10 16:00~17:0x（`date` 现读 16:00:14 起，收口 17:0x）· 分支 `dev` · 档 A（零 JVM）+ 本会话自起 `ollama serve`
一句话：**九档切片里 nDCG 最低的 `longtail` 相对涨 14.11%、`crosslingual` 涨 9.07%，最差护栏片只跌 0.21% ⇒ 门槛①过了 ⇒ 落码；而把 boost 加得更陡（`name^6`）会把 `crosslingual` 打死 31.31%。**

---

## 1. 现象（领批时看到的东西）

- 队列 `cursor`（批269 收口那行）指 **B4-2 字段权重**，`next_run_hint` 补了口径：「一次只动一组权重、三档扫描」。
- 批269 留了一句**警告**（`last_result` 的 `__NEXT-CELL-WARNING`）：字段权重动的是 BM25 那一路的**次序**，与 `rrf_k` 同族 ⇒ 先用同一把尺量「席位批次会不会变」，⛔ 别指望 precision 会动。
- 现网权重（`mall-ai/app/retrieval/service.py:46`）= `['name^3','sub_title^2','keywords^2','category_name']`，那三个 boost 是批71（A2.1）当场定的，**台账里没有任何一次前后对比读数** —— 也就是说这一格不是"调一个已知的旋钮"，而是"一个从没量过的假设"。
- 读 `es_hybrid.py:99-101` 时发现第二份副本：`'fields': fields or ['name^3', ...]` —— 兜底值把同一组权重**又写了一遍**。

## 2. 排查过程（为什么形状是这样）

1. **机理先行**（决定量具形状，不是事后找的解释）：`multi_match` 请求体里没写 `type` ⇒ ES 缺省 `best_fields` = 各字段**取最高**那一个（不是相加）。所以 `^3/^2/^2` 的语义不是"信息更全"，而是"**让 `name` 更容易当冠军**"。要量它，就得换权重看**谁胜出**。
2. **与 B4-1 的分工差异**：`rrf_k` 只出现在 `service.py` 融合那一步 ⇒ 离线重算成立；权重写在 **BM25 请求体**里 ⇒ ⛔ 离线重算不可能，**每档必须真发一次 ES 查询**（一趟 999 条 × 一次嵌入 + 两次 ES）。代价：四档 ≈ 9 分 18 秒墙钟（逐档 124.79 / 126.22 / 155.47 / 151.97 s）。
3. **接缝放哪儿**：先前考虑在扫描脚本里自己拼 `search_text` 再调 `EsHybrid.bm25()`，但那要把 `service.py:143` 那条「规范词进键、字面词进检索式」和 `:151` 那份 `gates` **复刻一遍** ⇒ 两份知识，正是本仓反复禁的形状。改成镜像既有 `index_overrides`：`HybridSearch(..., field_overrides={'product': [...]})`，生产装配点从不传 ⇒ 线上请求体一字不变，而扫描走的仍是**整条真链路**。
4. **两条只属于本量具的失效模式**，各配一栏自证（判据 + 报告栏都对得上）：
   - 覆盖没落到请求体 ⇒ 四档逐字相同，看着像"权重没用"（**等价变异体假绿**）⇒ 报告写 `legs.bm25DiffCases`，全 0 就 `seam.suspect=true`；
   - 档之间混进第二个变量 ⇒ `legs.knnMismatches`（kNN 请求体里没有 `fields`，按构造与权重无关）必须为 0。
5. **缓存这一格差点吃掉整批**：`HybridSearch` 自带进程内 `QueryCache`（`service.py:81`），键是 `corpus|cache_key()` ⇒ 若四档共用一台实例，第二档起就命中第一档存进去的两条腿，四档读出来必然逐字相同。做法是**每档新建一枚实例**（各带一台缓存），并把这条理由写进 `run()` 的注释。
6. **冒烟先验接缝**（`--limit 6` 那版是废的：`queries.json` 按 `type` 分组，前 6 条全是 `exact`，量不出差别）⇒ 写分层抽样 108 条（9 档 × 12）跑一遍：`flat` 改 44/108 条 BM25 腿、`name_6` 改 13/108、`no_category` 改 0/108，kNN 腿 0 漂移 ⇒ 接缝活着，才放全量。
7. **目标切片跑前声明** = `longtail`（批262 的同一把尺：nDCG 最低 = 排序深度缺口最大），⛔ 不许跑完再挑涨得多的那档当目标。

## 3. 交付物

| 文件 | 改了什么 |
|---|---|
| `mall-ai/app/retrieval/service.py` | 🔴 **落码**：`FACES['product'].fields` → `['name','sub_title','keywords','category_name']`（摘掉三段 boost，读数写进代码注释）；新增 `field_overrides` 形参与 `bm25_fields()` 取副本的接缝（评测器专用，`app/main.py` 一行没动） |
| `mall-ai/app/retrieval/es_hybrid.py` | 删掉 `bm25()` 里那份重复的权重兜底值 ⇒ `fields` 必传、缺失当场 `EsError`（权重单一来源归一到 `FACES` 一份） |
| `mall-ai/probes/p8_hybrid_real.py` | 三处 `bm25(...)` 补 `fields=FACES['product'].fields`（原来靠兜底值，兜底一删它就没得跑） |
| `mall-ai/jobs/field_weight_scan.py` | 新量具：四档真链路扫描 + `seam` / `legs` / `blast` / `deltas` / `gate` 五栏；影响面、切片增减、门槛**复用批269 那三把尺**（`from jobs.rrf_k_scan import ...`，判据里有 import 同一性那一发） |
| `mall-ai/jobs/bench_eval.py` | `build_search()` 透传 `field_overrides`（⛔ 它自己不决定任何权重） |
| `mall-ai/tests/test_field_weight_scan.py` | 新建 **21** 条判据 |
| `docs/testing.md` §89 | 口径 + 读数 + 处置（含"改名的那两格别再读成重测"） |
| `plan/04` §7.3 B4-2 行 / §7.5 | 战役编排与执行状态 |

## 4. 一手读数（全量 999 条同一份标注集，`--bench-index ai_bench_product_vector`，`skippedEnv=0`）

**四档总体**（`.qoder-tmp/b270-full.json`；`knnLegPrecision` 一栏四档逐字 `0.6078` = 只有 BM25 那一路在动）：

| 档 | 实际发出的 fields | nDCG | precision@10 | MRR | bm25LegPrec | BM25 腿变化条数 | top-10 换人条数 | 换掉席位 |
|---|---|---|---|---|---|---|---|---|
| `base`（旧现网） | `name^3 sub_title^2 keywords^2 category_name` | 0.6834 | 0.6021 | 0.7005 | 0.5912 | — | — | — |
| **`flat`（落码）** | `name sub_title keywords category_name` | **0.6967** | **0.6134** | **0.7107** | 0.6130 | **392/999** | **351** | 2553 |
| `name_6` | `name^6 sub_title^2 keywords^2 category_name` | 0.6534 | 0.5668 | 0.6770 | 0.5230 | 110/999 | 106 | 838 |
| `no_category` | `name^3 sub_title^2 keywords^2` | 0.6834 | 0.6021 | 0.7005 | 0.5912 | **0/999** | 0 | 0 |

**逐切片（落码档相对旧现网，`ndcg` 相对增减）**：`longtail` **+14.1082%**（0.297333→0.339281）、`crosslingual` **+9.0675%**（0.832176→0.907633，precision 0.912613→**0.998198** = +9.3781%）、`colloquial` +0.6359%、`exact` +0.4121%；跌的三格全在 2%  allowance 内：`paraphrase` **-0.2119%**（最差护栏）、`price` -0.2036%、`attr` -0.1774%；`typo` 0.0%；`noanswer` 克制栏 0.0 → 0.0（没变差）。⇒ `gate.pass = True`（门槛①：目标 ≥5% 且任一切片不跌 >2%）。

**反向那一格（为什么不是"更陡更好"）**：`name^6` 的 `crosslingual` nDCG 0.832176 → **0.571652（-31.31%）**、precision -30.11%，`changedByType` 里 94/111 条都落在 `crosslingual`。机理可陈述：品牌/型号那类词面（`DJI 摄影摄像`）在 `sub_title` / `keywords` 里，`best_fields` 取最高 ⇒ `name` 的 boost 一抬，英文/型号查询就让标题字段独裁了。

**`category_name` 那一格（为什么没顺手删）**：`no_category` 的 BM25 腿 **0/999** 条不同、总体七栏与逐切片逐字等于基准 ⇒ 在这份语料上它一次都没胜出过。⚠️ 但这**不等于它永不生效**：`keyword` 型字段的匹配是**整值相等**，单条词面恰等于类目名（如裸 query「空调」）时它会命中，而 999 条里没有这种形状 ⇒ 归 🟡（见 §5），⛔ 不许据此删字段。

**可信度三件**：
1. **量具没漂**：`.qoder-tmp/b270-compare.py` 把 `base` 档与批267 存档 `.qoder-tmp/b267-after.json` 对读 ⇒ **IDENTICAL**（逐案 + 逐切片共 **3955** 格差 0，总体 7 栏全等，缺案 0）。
2. **只有 BM25 在动**：落码档对同一份存档 **DRIFT**（逐案差 291、逐切片差 24）但 **knn 栏差 0**。
3. **接缝不是空转**：`seam.suspect=False`，`bm25DiffCases` 392 / 110 / 0（三档各异，`no_category` 那一档的 0 是**读数**而不是量具坏 —— 它有自己的正向对照：另两档非零）。

**变异（AGENTS.md §6.2）13 发，逐发有牙**（`.qoder-tmp/b270-mutation2.log`；基准 79 passed / 每发复原后 sha256 相等 `allRestored=true`）：
M1 `bm25_fields` 忽略覆盖→红 1｜M2 发原 list 不发副本→红 1｜M3 覆盖不按面隔离→红 1｜M4 调用点绕过接缝→红 1｜M5 `build_search` 丢形参→红 1｜M6 候选档硬编码→红 2｜M7 degenerate 守卫恒不触发→红 1｜M8 kNN 不变量恒 0→红 1｜M9 `skippedDifferential` 恒 0→红 1｜M10 `seam` 恒不 suspect→红 1｜M11 `orders` 取自 BM25 腿→红 1｜M12 零条跑成不喊停→红 1｜M13 `es_hybrid` 的 `fields` 守卫关掉→红 1。
🔴 第一版有**两发等价变异体假绿**（`equivalentGreen: [M2, M11]`），根因都在我的判据而不在守卫：M2 绿的因为副本测试只写了带覆盖那一面（没覆盖时拿到的正是 `FACES` 里那个对象），M11 绿的因为假链路的 `hits` 与 `bm25Ids` 我给了同一个序（融合后的序与单条腿同序 ⇒ 断言恒真）。两处都补强后 13/13 咬住。

**基线**：`baseline_mallai_pytest` **694 → 715**（`715 passed / 11.82 s`、`13.37 s` 两枪，`.qoder-tmp/b270-pytest*.log`）。+21 归属唯一 = 新建 `tests/test_field_weight_scan.py`（21 发）。⚠️ 其中 **2** 发是"先绿后补强"的（M2/M11 那两发的牙），落码当批的账。**零 Java 改动** ⇒ 门禁 **434**、IT 合跑 **279** 照引未复证（⚠️ IT 档自批260 起已跨 **10** 批没现证）。

## 5. 三分法

- ✅ **已实测**：四档 × 999 条同集前后对比（§4 那张表，`skippedEnv=0`，`wallSeconds` 逐档 124.79/126.22/155.47/151.97）；门槛判定 `gate.pass`；`base` 档与批267 存档 IDENTICAL（3955 格 0 差）；kNN 不变量 0 漂移；13 发变异逐发有牙 + sha256 复原；pytest 715 passed；`category_name` 档 0/999 腿不变。落码 = `service.py:46` 那一行 + `es_hybrid.py` 删兜底 + `p8` 三处补 `fields`（`git diff --numstat` 见提交）。
- 🟡 **已修未实测**（各带恢复后第一条命令）：
  1. **落码之后没复跑扫描** —— 落码后的 `base` 档 = 原 `flat` 档（同一形状同一索引，只是角色互换），复跑只是把 +14.11% 读成反向的 -12.36%。恢复后第一条命令：`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/field_weight_scan.py --bench-index ai_bench_product_vector --out ../.qoder-tmp/b270-after-land.json`（预期 `pre_batch270` 的 `longtail` rel ≈ **-0.1236**）。
  2. **`es_hybrid` 删兜底后的 `p8` 探针没重跑**（它现在从 `FACES` 取权重，行为等价但没实测）。恢复后第一条命令：`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe probes/p8_hybrid_real.py`（需隧道 + ollama）。
  3. **`no_category` 的 0/999 只在合成语料上成立**，裸单token恰等于类目名那一种形状没覆盖 ⇒ ⛔ 据此删字段。要证它需要一条专门造的查询（`--queries` 喂一份含 `{"text":"空调","relevant":{...}}` 的集）。
  4. 落码后的**真链路端到端**（`mall-ai` 服务起起来打 `/ai/search`）没跑 —— 本批走的是评测器那条真链路（同一枚 `HybridSearch`，不同装配点）。
- ⚪ **非代码问题 / 归谁**：
  1. **战役阶段1 的判定还差一格**：B4-2 交了，B4-3（精排候选池）前置未变 = 把 L1 reranker 接进 `jobs/bench_eval.py:build_search`；Wave B 的 B1/B2/B3/B4-1/B4-2 五格有读数，阶段1 九项**还没齐**，本批不写"完成"。
  2. **IT 现值 279 已跨 10 批没复证** —— 归"下一次有 Docker 引擎的槽"（本机引擎本批没起、也不该借本批起）。
  3. 批269 留的「阳性对照档打在 20 条生产索引上必须显著更差」仍引批261/262，⛔ 本批没重打（要写生产索引以外的东西，越界）。
- **环境（收口时复证）**：本会话起的 `ollama serve`（PID 27536）已停；`tasklist` 复证只剩非本批 python（11232/17476 按 §2 不动）；无 java 进程被我起；云机 ES 隧道**没动**、全程**只读**（`_search` / `_count` / `_cat/indices`）⇒ 🔴 **没建、没写、没删任何索引**。收口复证：`ai_bench_product_vector` `_count` = **10000**、按现网两把闸（`publish_status=1` + `delete_status=0`）= **9587**，与批269 收口那一刻逐字相同；三面生产索引 `_cat/indices` = `ai_product_vector` **20** / `ai_faq_vector` **48** / `ai_comment_vector` **4**，逐字未动；MySQL / Nacos / `document/sql/mall.sql` 未动；`plan/.automation.lock` 已删。重启方式：`ssh -fN mallcloud`（幂等）+ `"C:\Users\LUBIYUE\AppData\Local\Programs\Ollama\ollama.exe" serve`（本会话起的才停）。
