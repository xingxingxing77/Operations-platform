# AI 面的零结果率 / 降级率底账（批295 · 战役 C3）
> 🔴 **2026-11-08 剔除对话链（见 `docs/decisions.md` D114）**：账本写入方与量具 `jobs/problem_stats.py`、收编作业 `jobs/harvest_cases.py` 已随链剔除；
> `app/problem_ledger.py`（账本本体）按决策保留、登记为 reachability 欠账（tests/test_reachability.py DEBT_ALLOWLIST）。本文历史读数照旧。

> **这份文件回答一个问题**：「AI 这一跳今天降级了多少次、都是哪一类原因、有多少轮是"按设计答不出'"——
> 怎么一条命令读出来」。⛔ 它不是效果指标（那些在 `docs/testing.md` §79~§99），也不是延迟（`ai-stage-latency.md`），
> 也不是钱（`docs/api/ai.md` §26）。
> **量具**：`mall-ai/jobs/problem_stats.py`（只读，⛔ 不改账本、不标 `harvested`）。
> **实证工装**：`mall-ai/probes/p14_fallback_observability.py`（把每一类**真造一次**，零花费路子见 §2）。

---

## 1. 为什么是**两个来源**（一本账答不了两个问题）

| 来源 | 是什么 | 给的是 | 锚点 |
|---|---|---|---|
| **问题账本** `mall-ai/data/problems.jsonl` | 「这一轮**没按设计走**」的清单（append-only，⚠️ `data/` 整目录 gitignored ⇒ 只在盘上） | **降级分子**（按 `kind`，`turn-degraded` 再按 `finishReason`，故障类再按 `error`） | `app/problem_ledger.py`（`KINDS` 六档）+ `app/main.py` 七处 `PROBLEMS.record` |
| **每轮日志行** | 每个对话轮一行，带 `finish=`/`degraded=`/`source=`/`hit=` | **分母**（轮数）⇒ 率要它才除得出来 | `app/main.py:928` |
| **检索日志行** | 每次 `/retrieval/search` 一行，带 `rerankApplied=`/`rerankReason=`/`rerankCandidates=` | **精排没生效的原因**（只有这一处能按原因计数） | `app/main.py:410`（三件由批295 加进这一行） |

🔴 **设计内的结果刻意不进账本**（`*-not-found`、限流、scope 被拒 —— 见 `app/main.py:290` 那段注释、
`app/agents/cs.py:242` 的「`no-hit`/`no-evidence` = 确实没有，⛔ 不算降级」）。所以：
**账本里的 0 永远读不成「这类问题不存在」**，而零结果率**根本不在账本里**，只在每轮日志行里。

## 2. 取法（一条命令）

```bash
cd E:\java-agent\mall-dev\mall-ai
.venv\Scripts\python.exe -m jobs.problem_stats \
    --log ../.qoder-tmp/b295/run4.log --log ../.qoder-tmp/b295/run5.log \
    --since 2026-10-10T21:05:00+00:00
# 只要账本那一半：去掉 --log；给机器读：加 --json；换账本文件：--ledger <path>
```
退出码 0 = 跑通（含零行），2 = 工具级失败（`--since` 不是 ISO8601）。⚠️ 账本默认路径是**本机盘上那一份**，
`--since` 是唯一收窗口的办法（账本本身是全量流水）。

## 3. 读数（2026-10-11 05:09~05:10 那一枪 = `run4` + `run5` 两枪合并，`--since` 卡在两枪之间）

**账本（窗口内 14 行；跨度 `2026-10-10T21:05:32+00:00` → `21:10:06+00:00`）**

| kind | 计数 | 再按原因 |
|---|---|---|
| `graph-error` | **0** | 🔴 这一格的 0 **没有牙**（见 §5 第一句） |
| `first-token-fail` | 2 | `error=APIConnectionError` |
| `mid-stream-error` | 2 | `error=JSONDecodeError: Expecting property name…` |
| `llm-empty-reply` | 2 | （账本里不带 error 字段 = 那一档压根没有 usage/异常可记） |
| `channel-degraded` | 2 | `error=PortalUnreachable` |
| `turn-degraded` | 6 | `finishReason`：`clarify`=2、`policy-channel-unavailable`=2、**`shop-not-found`=2** |

**每轮日志（20 轮，两枪合并）**

- 降级率 **6/20**；零结果率（`finish` 以 `-not-found` 结尾）**4/20**。
- `finish=` 全分布：`policy-verbatim`=6、`plain-llm`=6、`clarify`=2、`policy-channel-unavailable`=2、
  `policy-not-found`=2、`shop-not-found`=2。
- `source=` 全分布：`faq`=10、`none`=6、`shop`=4。
- 🔴 **`hit=False` 有 12 轮**，而答案层零结果只有 4 轮 ⇒ 这两格**不是同一件事**（§4 第三条）。

**检索侧（2 次 `/retrieval/search`）**：`rerankApplied=False`=2，`rerankReason=None`=2，`rerankCandidates`=0。
⚠️ 本机的 dev 配置里 `mall.ai.rerank.base-url` **就是未配**（启动行现证 `精排=未配（按 RRF 排序）（候选池 20）`）
⇒ `rerankReason=None` 的含义是「**没装**」，不是「装了但坏了」。

## 4. 三对**不许混**的口径（这是这一批真正要钉的东西）

1. **`policy-not-found` ≠ `policy-channel-unavailable`**。同一次工装、同一个端点、同一句形状的"没答案"：
   前者 `X-AI-Fallback` 头**缺席** + `done.aiFallback=false`（P8.2「换货要几天能到」，`source=faq hit=False`
   ⇒ 词面证据闸拒了 ⇒ 固定话术、零生成）；后者头与帧**双真**（P4 把检索通道摘掉 ⇒ `main.py:394` 同一条
   `state.search is None` 的通道条件）。混读就会把"库里确实没有"报成"故障"，或反过来。
2. **`X-AI-Fallback` 与 `done.aiFallback` 同义，但同义有边界**（B-F6 原话只管"头还发得出去"那些档）。
   现证：**能带头的** = `channel-degraded`/`first-token-fail`/`policy-channel-unavailable`/`shop-not-found`
   四档，头 `true` 且帧 `aiFallback=true`（两真 ⇒ 同义成立）；**带不了头的** = `llm-empty-reply` 与
   `mid-stream-error`（头已随首帧发出，`app/main.py:1089` 那句「补不了 X-AI-Fallback，只能在 done 帧里交代」）
   ⇒ 这两档头缺席而帧 `true`。**⛔ 不许把"头没有"读成"没降级"**，率要按帧算、告警要按头算。
   ⚠️ 另有一格**两头都假但确实没生效**：P1 的 `rerankApplied=false`（精排未配）不带任何降级标记 ——
   它是能力档位，不是这一轮的失败。
3. **评测器里的 `noanswer` 与"克制发生在哪一层"是两句**（简报点名的混读风险）：
   `noanswer=0.0` 说的是**检索层给了候选**；而"不给答案"这件事发生在**两层**且都不在检索层 ——
   `has_evidence`（`mall-ai/app/tools/faq_tools.py:73`，🔴 不在 `app/agents/` 下）与
   `card_items`（`mall-ai/app/agents/shopping_guide.py:174` → `cs.py:386` 那条「零候选 ⇒ ⛔ 不出空卡、⛔ 不进 LLM」）。
   本枪的现证就是这条：**12 轮 `hit=False` vs 4 轮答案层零结果**，差的那 8 轮里
   `policy-verbatim` 有 6 轮（检索给了候选且词面有据 ⇒ 正常答）。⛔ 两句话不许并排写在同一格。

## 5. 这套读数**买不到**的东西

- 🔴 **`graph-error` 的 0 目前没有牙**：账本里其它五档都记下来了（⇒ 记账这条路是活的），但**没有任何一条
  工装造出过畸形回复计划** ⇒ 这一格只许读成「这个窗口没量到」，⛔ 不许读成「图不会崩」。
  单元档判据在 `tests/test_graph_fallback.py`（不依赖本取法）。
- ⚪ **`rerankApplied=true` 这一档本机没量**（精排未配 + sidecar 没起）。生效那侧的现证只在批293 的档案里
  （装 sidecar 那档 `rerank` 段 `n=20`，`docs/operations/ai-stage-latency.md` §3）⇒ 跨档比数要先比 `recall`/`numCandidates`。
- ✅ **`turn-degraded` 里"能力没装"与"精排坏了"此前分不开 —— 欠账批③（2026-10-11）已合上**：A4 的导购轮只要 `reranked is False` 就标降级
  （`app/agents/cs.py:377`）⇒ **精排未配时每一个导购轮都是 `turn-degraded`**。改前账本行里**没有**原因字段，取法分不开这两种。
  现在图把 `rerank-<rerankReason>`（`rerank-http-429` / 未配那一档…）写进 **sink**
  （⛔ 不走 state —— LangGraph 只认 schema 里声明过的键，多挂的会被丢掉），
  记账点把它落成账本字段 **`degradedReason`** ⇒ 取法可按它再分一档（判据 `tests/test_cs_graph.py::test_shop_rerank_fallback_marks_degraded_and_carries_the_reason`
  + `tests/test_graph_fallback.py::test_8_degraded_turn_records_why_it_degraded`，两发变异各自有牙）。
- ⚠️ **花费归属没查清的一发**：`run5` 里有 **1 发公网 `POST https://api.stepfun.com/…` 200**，落在 P9.1 那一轮
  （那一轮的回复计划是 `plan=fixed` ⇒ ⛔ 不是主生成腿）。本批的零花费闸只换了 `app.state.llm`，
  说明 shop 那侧还有**第二枚客户端**在花钱，且这一发的 `usage` 没回填（`cost: chat 这一发没有 usage` ⇒
  **账上 0 ≠ 没花钱**，`docs/api/ai.md` §26 第 2 条）。⛔ 不许折算成钱数（无 usage、无单价）。
  🔴 顺带：`run3`（加闸之前那一枪）**3 发 / prompt 175 / completion 518 / total 693 token** 是本批的真实超支，
  按在册 StepFun 单价外推 ≈ ¥0.0012 —— 那是**换算口径不是账本数**。
- ⛔ 这套读数**不是线上率**：分母是工装自己打的 20 轮（每相位一枚票、独立会话），⛔ 不许当"生产降级率"引用。

## 6. 复跑（环境 + 命令）

```bash
cd E:\java-agent\mall-dev
# 最小必要集点名起（⛔ 别整套起；cm-mysql 若是用户起的就别再起、也别代停）
docker compose -f document/docker/docker-compose-commerce-mind.yml up -d elasticsearch redis nacos
OLLAMA_MODELS="D:\Ollama model-location" "%LOCALAPPDATA%\Programs\Ollama\ollama.exe" serve &   # 无头
cd mall-ai && source ../.qoder-tmp/b236/ai-env.sh          # 四把 MALL_AI_*，⛔ 只印长度/sha8
.venv\Scripts\python.exe probes/p14_fallback_observability.py > ../.qoder-tmp/b295/run.log 2>&1
.venv\Scripts\python.exe -m jobs.problem_stats --log ../.qoder-tmp/b295/run.log
```
前置体检三条（缺一条就别读结果）：`GET :9200`（本枪 8.12.0）、`GET :11434/api/tags` 列 `bge-m3:latest`、
`GET :8848/nacos/v1/cs/configs?dataId=mall-ai-dev.yaml` 回 200。**⛔ Java 与 L1 sidecar 都不用起** ——
Java 不起正好是 `channel-degraded` 的负例，sidecar 不起正好是 `rerankApplied=false` 的负例。

⚠️ 工装的两条已知形状（改探针前先读）：
① **每相位必须独立一枚票** —— `sid` 是服务端权威会话号，复用就会把上一轮的追问/换题槽位带进来
（第一枪的「会飞的扫帚」因此回成 `clarify` 而不是 `shop-not-found`）；
② **`shop-not-found` 要槽位填满**（预算 + 场景 + 品类，且品类/场景要用 `CATEGORY_WORDS`/`SCENE_WORDS`
的字面词）—— 类目词表来自 Java 侧，本批没起 Java ⇒ 词表空（启动行现证 `类目词表返回空 fallback=PARTIAL`），
只靠自由文本填不满槽位。

## 7. 三分法（本批）

| 档 | 内容 |
|---|---|
| ✅ 已实测 | 取法一条命令跑通（三份报表、退出码 0）；五档 `KINDS` + `shop-not-found`/`policy-not-found` 两个零结果码 + `rerankApplied=false` 共 **7+ 类各≥1 条活体实证**（`run4`/`run5` 一手读数见 §3）；头/帧同义性的**两真与两头带不了**都量到（§4 第二条）；判据 10 条 + 变异四发逐发有牙（1/2/1/1 红、复原 sha256 全等）；pytest **783 → 793** |
| 🟡 已修未实测 | `graph-error` 的活体负例（⛔ 本批没造，恢复后第一条命令 = 在探针里加一相位把 `replies` 喂成非列表再打 `/chat/stream`）；`run5` 那 1 发公网的归属。✅ **原「`turn-degraded` 里精排坏了 vs 没装的可分性」已由欠账批③合上**（见上，账本行现有 `degradedReason`）；✅ **原「`rerankApplied=true` 本机没量」已由「⑤#1 窗口」合上（2026-10-11 18:3x）** —— 见下「L1 精排本机实测」 |
| ⚪ 非代码问题 | 零结果率/降级率的**绝对值**没有意义（分母是工装的 20 轮）；dev 配置里精排未配是**配置现状**不是缺陷（要真值要按 §6 起 sidecar） |

### ✅ L1 精排本机实测：`rerankApplied=true`（2026-10-11 18:3x · ⑤#1 窗口 · 用户批「准你写 Nacos 那一格」）

**为什么此前量不到**：不是侧车起不来，是**配置缺**——启动行一直报 `rerankBaseHost: unset`（Nacos `mall-ai-dev.yaml` 里没有 `mall.ai.rerank.base-url`）。
**这一窗怎么量的**：① 往 Nacos 写 `mall.ai.rerank.base-url: http://127.0.0.1:8011`（**先按字节备份 769 B**，量完**已还原并回读逐字相等**）；
② 起 L1 侧车（`rerank_server`，`bge-reranker-v2-m3` + torch 2.14 CPU + int8；`/health` 现读 `tokenSet:true`、`loaded:true / loadedMs 6656`）；
③ 起 `elasticsearch + redis + nacos` + ollama（`bge-m3`）⇒ 真 `lifespan` 下打一发商品检索。
**读数**：`rerankApplied = **True**` / `rerankReason = None` / 命中 **5** 条。
🔴 **两次对照（同一 query、同一语料）**：侧车**未生效那一发**（首次调用 ReadTimeout，模型还在懒加载）返回 `rerankApplied=False`、顺序 **`[35,31,28]`**；
侧车**生效那一发** `rerankApplied=True`、顺序 **`[45,29,41]`** ⇒ **换序可观察**，不是"标了个 true 但没动"。
⚠️ 首发的 `ReadTimeout` 是**模型懒加载**（约 6.7 s）撞上客户端 8 s 超时，**不是缺陷**；跑之前先打一次 `/health` 或一次 `/rerank` 预热即可。
