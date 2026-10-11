# RAG 收尾链 · RAG1~RAG3 已交 + RAG4 卡在一个"二选一"（用户令「做RAG1到RAG4做完向我汇报」）

时间：2026-10-11 23:36 ~ 2026-10-12 00:5x（+08:00）

## 现象

四张卡按序做。**RAG1 / RAG2 / RAG3 三卡已交**（读数在下方）；**RAG4 停在动手前** ——
不是做不了，是它有一个**我在立卡时没写进卡里的二选一**，那个选择有跨会话的副作用（详见末段）。

## 排查过程（含实际命令与证据）

- **RAG1(a)**：先探环境（`cm-es`/`cm-nacos` 都停着 ⇒ 起两件），再 `--size 20/10/30` 各跑一遍完整十二档网格。
  🔴 **中途我发现自己先前说错了一句**：我曾判断"前两批的读数不是在生产那档融合长度下量的"——
  三档逐格比完才看清 **`size` 只影响 k=1 那行的影响面**，k≥3 全部逐格相同（机理由 `legUnionStats` 给出）。
- **RAG1(b)** 第一枪直接 fail-closed：`--rerank-base 已给但 MALL_INTERNAL_TOKEN 未配（sidecar 是 fail-closed）`。
  查码：**侧车与评测器两边都读同一枚环境变量 `MALL_INTERNAL_TOKEN`**（`rerank_server/server.py:40`、`jobs/bench_eval.py:203`）。
  我的侧车是**不带令牌**起的 ⇒ 重启带令牌 + 客户端同带，先用一次真调用验通（HTTP 200，相关文档 0.828 vs 无关 0.000022）才起跑。
  ⚠️ 途中一次误判：用 `curl -d` 带中文验侧车，body 被 GBK 控制台弄坏（回 `There was an error parsing the body`）——
  **不是形状问题，是编码问题**；改用 Python 客户端验通。
- **RAG3**：先落预登记再花钱（照批310 同形）。跑前用探针自带的那条断言把 11 个畸形串逐个过本地校验，
  **S8 初稿被拦下**（`limit:"5"` pydantic 会强制转换 ⇒ 本地能过）⇒ 换成真越界的 9 条 `filters`，并把这个替换
  如实写进预登记（**换夹具、不是改门槛**）。
- **RAG4**：只读前置全绿（回滚件 2 行在位、`pms_product` 38 行且 **900001~999999 段位 0 行**、ES `pms` 20 篇
  ⇒ 灌 9,587 篇后 ≈ 9,607，仍在 1 万条天花板内）。然后**停手**，因为撞上了下面那个二选一。

## 交付物

- **RAG1**：三档 size 复扫 + 两枪端到端（含精排）。摘要 `evals/rrf_k_size_and_end2end_summary.json`；口径进 `docs/testing.md` §115。
- **RAG2**：`tests/test_budget_gate_survives_holders.py` **+18 条行为档**（6 处持有人 × 三档）。
- **RAG3**：`evals/text2sql_repair2_PREREG.md` + `..._summary.json`；探针畸形档 5 → 11。
- **RAG4**：卡里补进那个二选一（`plan/08` 的 `卡·RAG4`），⛔ 未动库。

## 一手读数

```
RAG1(a) size 20/10/30：三枪 baseVsReal 全 0 差；size20==size30 逐格相同；size10 与 size20 只在 k=1 行不同
        并集 ≤ size 的查询数：size10 = 103/999，size20 = 999/999
RAG1(b) k=60: overall ndcg 0.7539 / precision 0.6278 / mrr 0.7721 / longtail 0.5768
        k=3 : overall ndcg 0.7539 / precision 0.6278 / mrr 0.7721 / longtail 0.5768   ← 逐切片完全相同
        rerankAppliedCases 999/999，池恒 20（= 生产 rerank.candidates）
RAG2    pytest 823 → 841（+18）；变异摘 comment_analysis 守卫 ⇒ 2 failed，复原 sha256 逐字相等
RAG3    修回 19/19 = 100%（11 形态 × 2 次；4 发环境失败已剔除）；CNY 0.03866 / 33 发 / calls_without_usage 0
        环境失败 4 发**全是 empty-generation**（推理吃光 max_tokens）⇒ 频率 ≈ 12%
RAG4    只读前置：pms_product 38 行、id 段位 900001+ **0 行**、ES pms 20 篇、ai_product_vector 20 篇
```

## 三分法

- ✅ **已实测**：RAG1 两枪（含 `baseVsReal` 对撞、逐切片比对）；RAG2（841 passed + 变异有牙 + 复原逐字相等）；
  RAG3（预登记 → 33 发真模型 → 19/19）；RAG4 的**只读前置**。
- 🔴 **已实测（两条自我更正，都写进文档）**：① 「前两批读数不是生产 size 下量的」是错的（`size` 对 k≥3 无影响）；
  ② RAG3 的 S8 初稿夹具不成立（本地能过）⇒ 换掉。
- ⚪ **非代码问题**：侧车的 `MALL_INTERNAL_TOKEN` fail-closed 两处都要带；`curl -d` 带中文被 GBK 弄坏。
- 🟡 **未做（RAG4 停手）**：灌库+重建索引**未执行** —— 卡在下面那个二选一，**需要用户拍**。
- ⚪ **未触碰**：RAG1/RAG3 零生产码改动、RAG2 只加测试 ⇒ 门禁 **449** / IT **280** 照引。

## RAG4 卡在哪（要我拍的那句）

`plan/04` §7.2 原文：`publish_status=1` 的 **9,587 条会同时出现在 admin 商品列表与 H5 页**
（⚠️ 另有会话正在做 `mall-admin-web` / `mall-agent-web` ⇒ **他们的列表与截图判据会被冲掉**）；
要免这条就得灌 `publish_status=0`，**但那样 AI 商品面的 filter 会把它们全筛掉、语料等于没灌** ⇒ **两者不可兼得**。
**我的建议**：灌 `publish_status=1` + **量完立刻跑回滚**（一条双守卫 DELETE 即退），把可见窗口压到最短；
若另有会话正在跑前端截图判据，则先错开。

## 相关提交

（收口时补）
