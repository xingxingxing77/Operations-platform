# 现象 · 接线轮：`/retrieval/search` 上线并清掉五枚检索债，同时现出「商品面 BM25 召不回复合词」

**时间**：2026-09-29 **19:05~19:2x**（`date` 现值 19:05:11 起、收口 19:2x —— 本轮每条时间都抄自 `date`，不再按推算写）
**档位**：A 档零服务起步 → 末段起**一枚 Python 侧车**（不起 JVM）；云机 ES + 本机 Ollama + 云机 Nacos。

## 1. 做了什么（顺序即依赖序）

1. `config.py` 加四片可选叶子键：`mall.ai.es.base-url`、`mall.ai.es.ollama-base-url`、`mall.ai.retrieval.rrf-k`、`mall.ai.retrieval.top-k`。
   🔴 仍然**不进 `REQUIRED_KEYS`**（配了 ES 没配 Ollama 才 fail-loud 报错，两者都不配 = 服务照常起、这格能力降级）—— 保住批66「配齐五键起得来」那格不回退。
   ⚠️ 我自己的算错：写脚本时按「五键」算断言，实际是 4 片叶子（`es` 两 + `retrieval` 两）⇒ 断言当场红，改成 +4 才发。
2. 新建 `app/retrieval/service.py`（`HybridSearch`）：归一 → 缓存键 → BM25 与 kNN **两次独立请求** → 客户端 RRF → 回显 `rrfK/numCandidates/topK/cacheKey/cacheHit`；下游任何异常收敛成 `SearchUnavailable`。
3. `main.py` 加 `POST /retrieval/search`（**非对话口**，D43 裁决 4 只管对话入口）+ `auth.py` 加 `SCOPE_SEARCH`。
   🔴 单列一个 scope 而不是复用 `chat`：复用等于把"能对话"当成"能拉检索结果"，那正是要避免的越权面。
   三条错误形状：**票不行 → 401/40101**；**scope 不够 → 403/40301**；**未知语料面 → 400/40000（用法错，不降级）**；**下游挂/没配置 → 200 + `X-AI-Fallback: true` + 空 hits**（与 D72、批70 同形）。
4. Nacos 行级 patch 发这四键（断言"原键集合是真子集 + llm/ticket 两段没动"才 POST）⇒ 7 → **11 片叶子**，18 s 回读 `MATCH=True`。
5. `tests/test_retrieval_service.py` 11 条 + 清债：**可达性判据当场红了一次**（五枚 `app.retrieval.*` 已可达却没清账）⇒ 删掉那五条债，这条机制第一次自证有效。

## 2. 一手读数

**套件**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` ⇒ **112 passed / 2.07 s**（上一档 101 ⇒ +11）。
**变异四发**（`.qoder-tmp/service-mutate.py`、`ms34.py`，逐发落盘 + sha256 证还原）：

| 刀 | 摘掉什么 | 读数 |
|---|---|---|
| MS1 | 融合里写死 `k=60`（不读配置） | **1 failed** = `test_rrf_k_and_topk_are_echoed_from_config_not_hardcoded` |
| MS2 | 缓存键退回 `sha1(原始 query)` | **2 failed** = 归一键那条 + 同义只算一次那轮 |
| MS3 | `num_candidates` 退成 `= k` | **8 failed**（服务层守卫直接抛 ⇒ 整条链路都红）——牙最狠的一发 |
| MS4 | 商品面 `publish/delete` 闸门丢掉 | **1 failed** = `test_product_face_carries_publish_and_delete_filters` |

（另：第一版脚本里 MS1 被我写成一处**只加注释的空刀**，"变异存活"是噪声不是结论 ⇒ 删掉重跑。坏刀不算牙。）

**in-situ 六发**（`.qoder-tmp/in-situ-search.log`，侧车 PID 起来后真 ES + 真 bge-m3）：

| # | 请求 | 读数 |
|---|---|---|
| 1 | `product` / `500 以内的蓝牙耳机`（scope=search 的自签票） | **200**、`hits=5 ids=[44,28,42,37,41]`、`rrfK=60`、`nc=50`、`topK=5`、`knn=5`、🔴 **`bm25=0`** |
| 2 | `product` / `≤五百的耳麦`（同义措辞） | 200、`hits=5` 但**与第 1 发不同序**；`cacheHit=False`、两条 `cacheKey` 不同 |
| 3 | `faq` / `退款要多久到账` | **200**、`bm25=5 knn=5`、融合后 `hits=3 ids=[7,1,5]`、`nc=50` |
| 4 | 无票 | **401 + code 40101** ✅ |
| 5 | 只有 `chat` scope 的票 | **403 + code 40301** ✅（证明新 scope 真在门上） |
| 6 | `corpus=comment`（还没建的面） | **400 + code 40000**、消息里回显可选面 ✅ |
| — | 侧车日志 | `检索层已装配：es=127.0.0.1:9200 rrf_k=60 top_k=5`；三发各一行 `检索 corpus=… cacheHit=… rrfK=60 numCandidates=50 hits=… ticket_via=signed` |

## 3. 🔴 两处 in-situ 现出来的真问题（都**没有**用调判据的方式糊过去）

1. **商品面 BM25 对复合词召回 0**。同一发里 kNN 拿到 5 条、BM25 拿到 0 条；而 p8 那轮搜 `耳机` 时 BM25 是 1 条。归因（现证到形状为止，不下结论）：索引期 `ik_max_word` 会把「蓝牙耳机」切成 `蓝牙/耳机`，检索期 `ik_smart` 对这个**词典里没有的复合词**大概率整词出token ⇒ 精确项不存在 → 0 命中。
   ⇒ 这正好是 §6.5 ④「类目词表映射」要解决的问题域，但**词表没有来源**：`HybridSearch` 的 `lexicon` 省参 = 空 dict。真来源有两条：`/product/categoryTreeList`（要起 portal）或在配置里显式给一张词表。⛔ 我没有偷偷内置一张硬编码词表把这条判据做绿。
2. **同义不同措辞命中同一缓存项，这一发没证成**（第 2 发 `cacheHit=False`、两个 `cacheKey`）。原因同上：没有词表时 `蓝牙耳机` 与 `耳麦` 归不到同一个 canonical。
   ⇒ 单元层（`test_two_synonyms_cost_only_one_round_trip`，带词表）**机制是通的**；in-situ 这一格只能标 🟡，且**卡点很具体：词表的取数口**。

## 4. 清账与残留

- `tests/test_reachability.py` 债表从 8 条减到 **3 条**（`app.state`、`app.checkpoint`、`app.security.redact`），并留了一段"清账记录"注释说明它红过一次。
- 共享面零残留：两张探针索引都 `DELETE 200`，`_cat/indices` 回到 **`['pms']`**；侧车按端口反查 PID 并断言映像名是 `python.exe` 才停，2 s 后 `:8000` 无监听、`/health` 000。
- Nacos 回退件在盘：`.qoder-tmp/mall-ai-dev.yaml.before-retrieval`（11 键 → 7 键的复原就靠它）。

## 5. 三分法

- ✅ **已实测**：112 条套件；四发变异各有牙；Nacos 发布与回读（11 键、MATCH）；in-situ 六发的 HTTP/码/回显字段；侧车日志三行；债表清空机制（红过一次）。
- 🟡 **已落码未证成**：① 商品面 BM25 的复合词召回（等词表取数口）；② 同义缓存的 in-situ 那一格（同因）；③ 降级两档（`es` 挂 / `ollama` 挂 ⇒ 200+fallback）本轮**没真触发过**，只有单元层 `SearchUnavailable` 那两条；④ 判据⑤-5 要的**真 429** 仍缺（key 有效了，但没打并发闸）。
- ⚪ **非代码问题**：`comment` 面 400 是"这个面还没建"的正确响应，不是缺陷。
- **环境**：侧车已停；Ollama 与隧道留跑（ollama 常驻是 embedding 前置）；本机零 JVM。
- **恢复后第一条命令**：`cd mall-ai && PYTHONPATH=. .venv/Scripts/python.exe -m pytest -q`（期望 **112**）；要再演 in-situ：`P_KEEP=1` 跑 `p8`+`p11` 播种 → 起 `.qoder-tmp/run-mall-ai.py` → 跑 `.qoder-tmp/in-situ-search.py` → **手工删两张索引 + 按 PID 停进程**（本轮全程照这个顺序做的）。
