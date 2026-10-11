# RAG5 · 修 `category_name` 恒空缺陷 + 真索引复跑验证（假设被证伪 · D92 全步 · 已回滚）

时间：2026-10-12 01:2x ~ 01:4x（+08:00）
用户令：「两个都做：修好 bug 并在 prod 上跑一次测」。

## 现象

RAG4 在真索引复评时挖出一条主干缺陷：`jobs/embedding_job.py:280` 把 `'category_name': ''` 写死 ⇒
**生产向量索引该字段恒为空**（`pms` 里 `productCategoryName` 明明有值），商品面那条 BM25 字段在生产上永不参与匹配。
当时登记未改（改的是生产构文档）。用户令：修 + 在真环境跑一枪验效果。

## 排查过程（含实际命令与证据）

- 改之前先把**三处**都找齐（只改一处等于没修）：`fetch_pms` 的 `_source` **根本没请求** `productCategoryName`；
  构文档那行写死空串；`src_hash` 只有三段（`category_name` 不在指纹里 ⇒ "只改类目"永远不落库）。
  ⇒ 三处 + `jobs/bench_load.py` 的调用点一起改。
- **假链路跟不上**：测试的假 ES `/pms/_search` 响应里**没有** `productCategoryName` ⇒ 先把它加进假响应与 `PMS` 夹具，
  判据才咬得住真实路径。
- **真环境复跑**（第二次走 D92 四步）：灌库**带 `--default-character-set=utf8mb4`**（RAG4 那次自伤的教训），
  起 `mall-search` 走 `/importAll`，再跑对齐。
  ⚠️ 对齐这次 **embedded=9,607**（不是上次的 9,587）：因为**指纹从三段改四段** ⇒ 每篇现有文档的 `src_hash` 都不再匹配
  ⇒ 一次性全量重嵌。**预期内**，但要点名（否则会被读成"变化集失效"）。

## 交付物

- `jobs/embedding_job.py`（三处）+ `jobs/bench_load.py`（调用点）+ `tests/test_embedding_job.py`（+2 条判据，夹具补字段）。
- 真环境一枪：灌 → `importAll` → 对齐 → 复评 → **回滚**（DB / `pms` / 向量索引三处现读都对回原状）。
- 口径：`docs/testing.md` §117；台账：`docs/database/schema-changes.md`（RAG5 复跑一节）。

## 一手读数

```
pytest 841 → 843（+2）| 变异三发：M1 构文档写死 ⇒ 2 failed；M2 指纹不含类目 ⇒ 1 failed；M3 取数不映射 ⇒ 2 failed
真索引 900001 的 category_name：'' → 'T恤'（现读，缺陷确实修好了）
复评（同一份 999 条、缺省 k=60、无精排）：
  overall nDCG  0.6883 → 0.6878 (-0.07%) | precision 0.6050 → 0.6052 | MRR 0.6989 → 0.6979
  colloquial    0.6098 → 0.6104 (+0.10%) | price 0.9288 → 0.9303 | longtail 0.3415 不变
bench 索引对照：overall 0.6970 / colloquial 0.6707
回滚：DB 38 行 / CHECKSUM 4252944554（真库与还原库逐字相同）/ pms 20 / ai_product_vector 20 / bench 10000
```

## 三分法

- ✅ **已实测（修复）**：三处改动 + 2 条判据 + 3 发变异有牙 + 复原 sha256 逐字相等；真索引里该字段从 `''` 变 `'T恤'`。
- 🔴 **已实测（结论是"假设被证伪"）**：修好之后复评**基本不动**（overall −0.07%、`colloquial` +0.10%）
  ⇒ **`category_name` 恒空不是 `colloquial` −9.1% 的原因**。修复本身仍然正确（字段从恒空变有值），但**质量不动**。
- 🟡 **下一个假设（登记未验）**：两枚索引**文档集不同**（bench 10,000 含 296 下架 + 117 已删 vs 生产 9,607，
  `importAll` 有在售闸门）⇒ BM25 的词频/逆文档频率统计不同，对口语化长查询最敏感。验法 = 把 bench 索引也裁到 9,607 篇再比一次。
- ⚪ **非代码问题**：`importAll` **只加不删**（回滚要显式 `_delete_by_query`）—— RAG4 已入册，本批复现。
- ⚪ **未触碰**：零 Java 改动；前端两仓一行没动；`ai_bench_product_vector` 全程未动。

## 相关提交

`fix(RAG5): embedding_job 的 category_name 恒空缺陷（三处 + 判据）+ 真索引复跑：假设被证伪（质量不动）`
