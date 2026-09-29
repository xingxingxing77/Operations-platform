# 现象 · ⑤-4：`embedding_job` 落码，但**卡上写的触发源在 Java 侧不存在**

**时间**：2026-09-29 19:48~19:51（`date` 收口读数 **19:51:30**）
**卡原文**（`plan/08` 卡·批71）：「`jobs/embedding_job.py` 监听 `product.change` → embed → upsert」。
**现证**：`product.change` 这个 exchange / routing key 在 Java 侧**零命中**（`mall-portal/config/RabbitMqConfig.java` 只有订单与秒杀的 `DirectExchange`；全仓 `grep product\.change` 只命中计划文档与卡本身）。
商品→ES 的同步自批58 起走的是**异步 HTTP + 失败账表**那条乙案轨道（D53/D54，`mall-admin` 的 `ProductIndexSyncService` + `replayPending` + `pms_es_sync_fail_log`，出口是 `mall-search /internal/esProduct/*`）—— 当年正是为了**不走 MQ** 才那么定的。

⇒ 所以卡上那句「监听 `product.change`」是**写作时的假设**，与已落地架构冲突。本轮**不凭空造一套没人发布的拓扑**（那只会得到一个永不干活的消费者 —— 本仓刚为这类事立过可达性判据），改成挂在既有轨道的**下游**做增量对齐，并把冲突登记成待你拍的一条（见 §5）。

## 1. 交付物与设计

`mall-ai/jobs/embedding_job.py`：源 = ES `pms`（由既有同步轨道刷新，只含 `publish_status=1 and delete_status=0`），目标 = `ai_product_vector`。一趟 tick 三件事，且**只 embed 变化集**：

1. 缺的补上（pms 有、向量索引没有）；
2. 变的刷新（新增字段 `src_hash = sha1(name + sub_title + keywords)` 不同才重 embed）；
3. 🔴 多的删掉（向量索引有、pms 没有 = 商品下架或被删，`importAll` 的闸门已经把它挤出去 ⇒ 向量索引必须跟着删，⛔ 不许留脏向量参与召回）。

模式：`--dry-run`（只算不发）、`--once`（测量用）、`--interval N`（常驻，默认 30 s，卡上⑤-4 的上限是 60 s）。
所有 httpx 客户端一律 `trust_env=False`（上一轮现证：Windows 系统代理会劫持本机隧道端口并回 502 空体）。

## 2. 一手读数

**离线套件**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` ⇒ **125 passed / 2.52 s**（上一档 119 ⇒ **+6**）。新判据里最要紧的一条是 `test_second_tick_embeds_nothing`（第二趟**一次 embed 都不许发**）与 `test_unpublished_product_gets_deleted_from_vector_index`（下架必须删向量）；假 ES 是**有状态**的（PUT/DELETE 真改内存索引），所以"第二趟 0 次"不是断言写死的。

**真 ES + 真 bge-m3 量增量**（`.qoder-tmp/b73-job-run.log` + 本文件）：

| 步 | 读数 |
|---|---|
| 起点 | `_cat/indices` = `['pms']`（向量索引不存在） |
| `--dry-run` | `pms=20 vector=0 待embed=20 待删=0 未变=0`（且**零写操作**） |
| 第一趟 `--once` | `embedded=20 deleted=0 unchanged=0 用时=7.83 s`（含建索引 + 20 次 embed） |
| 第二趟 `--once` | `embedded=0 unchanged=20 用时=0.26 s` ⇒ 🔴 **增量不重刷成立**，单趟空转成本 0.26 s ≪ 60 s |
| 抽掉一条（`DELETE _doc/45` → 200）后一趟 | `pms=20 vector=19 embedded=1 unchanged=19 用时=0.67 s` ⇒ 缺哪条补哪条 |
| 清场 | `DROP ai_product_vector=200`，`_cat/indices` = **`['pms']`** |

⚠️ 边界说清：上面量的是**对齐作业自己那一段**的时延与增量性。⑤-4 原句「三条写路径各测一次」还包含**上游那一段**（运营在后台改发布状态 → `ProductIndexSyncService` 刷 `pms`），那一段要起 `mall-admin` + 管理员登录态，本轮**没测** ⇒ 判据只能记 🟡（见 §5）。
本轮**没有**去改 `pms` 里的文档来"造一次变更" —— 那是共享业务索引，为了绿而改数据是 §2 明禁的；变化检测在离线层已有两条判据咬住。

## 3. 台账与债

- `es_hybrid.MAPPING` 加 `src_hash`（keyword）⇒ 增量比对的字段进了正式 mapping，不是动态映射碰运气。
- 可达性债表：`jobs/` 不在 `app/` 之下（入口是 `python -m jobs.embedding_job`），所以**不受**那条判据覆盖 ⇒ 已在本文件与下面 §5 写明"入口靠什么被拉起"仍未定，避免它变成下一个"写好了没人调"。
- 提交前状态：`pytest 125`；本机零 JVM、零侧车；ES 只剩 `pms`；Nacos 18 叶未动。

## 4. 三分法

- ✅ **已实测**：125 条套件；真 ES/bge-m3 四趟读数（20 → 0 → 1 的增量形状）；dry-run 零写；清场证明。
- 🟡 **已落码未测**：① 常驻循环（`--interval`）没长跑过；② **上游写路径**那一半（admin 改发布 → pms 变化）未量，要 JVM + 管理员登录态；③ 失败重试/幂等只做了"抛错不拖死循环"这一档（`loop` 里 try/except），没有失败账表（Java 侧那张 `pms_es_sync_fail_log` 没接）；④ `cms_help` 与 `pms_comment` 两个面的增量还没做（本轮只做商品面）。
- ⚪ **非代码问题**：卡上「监听 `product.change`」是与实况冲突的假设，不是缺陷；本轮按既有架构落地并把冲突交回你拍。

## 5. 要拍的一条（不拍就照我现在这么做）

⑤-4 的触发源，二选一：
- **A（本轮已做）**：下游对齐器，每 30 s 比一次 `pms` ↔ `ai_product_vector`。**代价**：最长延迟 = 一个 tick（30 s）+ 上游同步本身；**好处**：零 Java 改动、零新拓扑、下架自动清理。
- **B**：真按卡上写的做 —— 在 `mall-admin` 的商品写路径上**新增**一个 topic exchange + `product.change` 路由，由 mall-ai 消费。**代价**：要改 Java（`RabbitMqConfig` 本轮之外的事）+ 队列参数建后不可改（§2 对 T-18 那条教训）+ 又开一条 MQ 轨道，与 D53/D54「同步不走 MQ」的裁定**相反**。
⇒ 我推荐 **A**，已按 A 落码；若你要 B，需要单独成批（含 Java 侧发布点、队列声明、失败账），并且我建议先推翻/复核 D53/D54 那句再动。
