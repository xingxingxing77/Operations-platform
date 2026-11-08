# AI 检索链的分段延迟底账（批293 · 战役 C1）
> 🔴 **2026-11-08 剔除对话链（见 `docs/decisions.md` D114）**：被量对象（A4 导购那一跳）已整体摘除；分段延迟量具 `probes/p13_stage_latency.py`（检索面）保留。本文读数照旧（历史档案）。

> **这份文件回答一个问题**：A4 导购那一跳里，"慢"到底慢在哪一段。⛔ 不是端到端 P99 的口径（那个数在
> `jobs/bench_eval.py` 的 `wallSeconds` 与 `app/main.py` 的 `first_token_ms` 上各有归属），也不是效果指标
> （那些在 `docs/testing.md` §79~§97）。
> **一手档案**：`mall-ai/bench/out/stage_latency.json`（本批那一枪的逐档读数）（⚠️ `mall-ai/bench/out/` 按 `mall-ai/.gitignore:7` **不入库** ⇒ 档案只在盘上，别去 git 里找它；要复现就按 §6 那条命令重打一次），量具 `mall-ai/probes/p13_stage_latency.py`。

---

## 1. 口径（缺任一句，下面的毫秒数就会被读歪）

1. **量的对象 = 本机三件**：ES `127.0.0.1:9200`（8.12.0）+ 本机 ollama `11434`（`bge-m3:latest`，GPU CUDA 8.9）
   + 本机 L1 cross-encoder sidecar `127.0.0.1:8011`（`bge-reranker-v2-m3`，int8 动态量化档）。
   ⛔ **不含公网、不含反向代理、不含网关与 Java 侧任何一跳** ⇒ 这是"检索层自身的下界"，不是用户看到的延迟。
2. **kNN 是近似最近邻**：`num_candidates / top_k` 的比值本身改延迟（现值 `nc_factor=10`，
   `app/retrieval/es_hybrid.py:123` 的 `nc = num_candidates or max(k * 10, k)`）⇒ **换 `k` 或换候选宽度不是在换同一把尺**，
   跨报告比数之前先比 `recall` 与 `numCandidates` 两个字段。
3. **冷启动单列**：模型载入只发生在第一条请求上（ollama 空显存清单 = 真冷启的证据字段
   `coldStart.ollamaResidentBefore`），⛔ 混进 P50 会把整档抹平。
4. **样本 = 等距抽样，不是前 N 条**：`bench/out/queries.json` 是**按档顺序**排的（九档各 111 条），
   取前 250 条会只覆盖 `exact`/`attr` + 27 条 `paraphrase`，**`price` 那 110 条一条进不来** ⇒ `range` 闸的成本完全量不到
   （本批第一枪就是这么错的，档案留在 `.qoder-tmp/b293/stage_latency-run1-BIASED.json`）。
   现口径：`--stride 4` 等距 ⇒ 九档各 27~28 条（`caseTypes` 字段随报告落盘，偏置看得见）。

## 2. 六段与生产锚点（⛔ 探针不改热路径，只按同一顺序各跑一次）

| 段 | 生产落点 | 干的事 |
|---|---|---|
| `normalize` | `service.py:157-169` | `normalize_query` + 拼 BM25 检索式（残余词 + 被抽走的字面词）+ 缓存键 + 价格闸 |
| `bm25` | `service.py:174` | `EsHybrid.bm25(search_text, size=recall, fields=FACES['product'].fields, filters=gates)` |
| `embed` | `service.py:177` | `Embedder.embed(**原话**)` —— 注意喂的是 `raw_query`，不是拼装后的检索式（探针判据 ⑦ 钉住这一点） |
| `knn` | `service.py:178` | `EsHybrid.knn(vector, k=recall, filters=gates)`（与 BM25 **同一份闸门**，批267 那条口径） |
| `rrf` | `service.py:190` | `rrf_merge([bm25, knn], k=60, top_n=max(k, pool))` |
| `rerank` | `service.py:197-199` | 取正文 `fetch_texts` + `CrossEncoderReranker.rerank`（报告里拆 `rerankSplitMs.fetchTextsMs / modelMs`） |

⚠️ **探针绕过了 `QueryCache`**（`service.py:183-188`）：缓存一命中，`bm25/embed/knn` 三段就全读成 0，
那正是本探针要量的东西。⇒ 这里的每一档都是**未命中路径**的成本；线上同一会话内的重复提问比这便宜得多。

## 3. 读数（2026-10-11 04:00:58 那一枪；250 案等距抽样、`k=10`、`pool=20`、`skippedEnv=0`、`zeroHit=0`）

每档 `n=249`（冷启动那一条单独列，⛔ 不进任何档）。单位 ms。

| 段 | 档 A `rerank_on`（recall 20） | 档 B `rerank_off`（recall 10） | 档 C `rerank_off_wide`（recall 20，⛔ 生产不存在的组合） |
|---|---|---|---|
| `normalize` | 0.068 / 0.104 / 0.149 | 0.048 / 0.072 / 0.087 | 0.048 / 0.064 / 0.076 |
| `bm25` | 11.116 / 16.728 / 28.008 | 5.255 / 7.612 / 8.808 | 5.926 / 8.723 / 9.765 |
| `embed` | 289.498 / 432.356 / 480.684 | 186.136 / 231.776 / 260.122 | 177.897 / 224.819 / 240.606 |
| `knn` | 7.605 / 12.458 / 17.981 | 5.617 / 7.343 / 10.668 | 6.466 / 8.146 / 9.766 |
| `rrf` | 0.023 / 0.038 / 0.051 | 0.014 / 0.018 / 0.028 | 0.022 / 0.031 / 0.038 |
| `rerank` | **1148.955 / 1522.929 / 1690.300** | 这一段不存在（`n=0`） | 这一段不存在（`n=0`） |
| **整趟 total** | **1462.537 / 1864.139 / 2097.176** | 198.071 / 246.559 / 273.785 | 190.877 / 238.685 / 254.212 |

（每格 = P50 / P95 / P99；`rerank_on` 档 `rerankAppliedCases=249/249`，本枪没出现回落。）

**冷启动单列**：整趟 **10,699.2 ms**，其中 `embed 2,663.4` + `rerank 8,009.6`（torch 载入 + int8 量化），
其余四段加起来 <27 ms。`ollamaResidentBefore = []` ⇒ 这一条真的是冷的那一条。

## 4. 这四句话是这张表能说的全部

1. **慢在精排那一段**：装了 L1 之后整趟 P50 从 198 → 1,463 ms（**+1,265 ms**），其中 `rerank` 段自己就是 1,149 ms（占增量 91%）。
2. **候选池从 10 放宽到 20 几乎不要钱**：档 C（宽池、不精排）P50 190.9 ms，比档 B（窄池）的 198.1 **还低一点**（噪声内）
   ⇒ "ON 比 OFF 慢"这件事**不能**归因给池子变宽，这正是加档 C 的目的。
3. **不装精排时，钱在嵌入**：档 B 里 `embed` 186 ms / 整趟 198 ms = **94%**；ES 两路加起来 ~11 ms、归一与融合是微秒级
   ⇒ ⛔ 想压这一跳去调 ES/RRF 是没用的，能动的杠杆是嵌入头与精排。
4. **装精排那档的 `embed` 也更慢（289 vs 178 ms）**：同一条 GPU 上侧车在抢 CPU/GPU 的形状，
   ⚪ **归因未量**（要隔离得把 sidecar 停掉再跑一次同档 ⇒ 那其实就是档 B）。这条留给用户拍：
   要不要把"精排与嵌入的共租效应"单独量一格。

⚠️ **档 C 不许当生产读数引用**（生产不会 `reranker=None`  yet 又拉宽 recall，`service.py:166` 就是不让它俩分叉的）。
⚠️ 与批252 的对照：那一枪 B 档（顺序单条嵌入）P50 **139~143 ms**，本枪同一段 **178~186 ms** ⇒ 高 ~30%。
⛔ 我不给原因（本机上多了 `qwen2.5-7B` 常驻显存、ES 与 sidecar 同机抢核，两个都 plausible 但都没量）；
登记成 🟡 待复量，复量第一条命令就在下面 §6。

## 5. 这张表买不到的东西（别拿它论证）

- 用户看到的延迟（要加网关 + Java 会话 + SSE 首字节，见 `app/main.py:994` `first_token_ms`）；
- L2 云端精排的成本（本枪走的是本机 L1；L2 那一路是按发数计费的，口径在 `docs/testing.md` §90 与 `app/cost.py`）；
- 效果指标（分段延迟与 nDCG 无关；`rerank_on` 的效果读数是批261/272 那几枪）；
- 缓存命中路径（§2 末尾那句）。

## 6. 怎么复跑（三件都在本机，⛔ 不动生产索引）

```bash
# 起：最小必要集只起点名这三件（compose 七件全 restart: "no"，用户面板起的那枚不代停）
docker compose -f document/docker/docker-compose-commerce-mind.yml up -d elasticsearch
"/c/Users/LUBIYUE/AppData/Local/Programs/Ollama/ollama.exe" serve &          # 自己起的自己停
cd mall-ai && source ../.qoder-tmp/b236/ai-env.sh && export MALL_INTERNAL_TOKEN="$MALL_AI_INTERNAL_TOKEN"
./.venv/Scripts/python.exe -m uvicorn rerank_server.server:app --host 127.0.0.1 --port 8011 &
# 前置体检：ES 回版本 + bench 索引一万条 + ollama 空显存清单（冷启证据）
curl -s http://127.0.0.1:9200 | head -3
curl -s "http://127.0.0.1:9200/ai_bench_product_vector/_count"
curl -s http://127.0.0.1:11434/api/ps
# 量：250 案等距（要全量就 --limit 0，成本按本枪的 4 倍外推）
./.venv/Scripts/python.exe probes/p13_stage_latency.py --limit 250 --stride 4 --out bench/out/stage_latency.json
```
判据面（⛔ 不依赖任何容器，注入时钟 + 假件）：`tests/test_stage_latency_probe.py` 八条，
变异五发 M1~M5 逐发有牙（`logs/2026-10-11-批293-*.md`）。口径进 `docs/testing.md` §98。
