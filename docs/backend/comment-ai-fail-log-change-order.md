# 变更单 · 评价 AI 分析失败账 `pms_comment_ai_fail_log`（🔴 **纸面方案，本期不执行**）

> **状态**：**等拍 + 等 DBA**。本文件只是方案与回滚，⛔ 没有任何 DDL 被执行，`document/sql/` 里也没有新增可执行脚本。
> **来由**：批164 台账复核（M4 卡区第 9 轮）量出的唯一一条"后端确实缺一格、且卡在权限不在工装"的活口。
> **口径依据**：`AGENTS.md` §2「⛔ 任何 DDL —— 需要改表结构的只出纸面方案 + 回滚脚本，执行权在用户/DBA」。

> 🔴 **状态更新（2026-10-12 批315）**：**已执行** —— 批199（2026-10-06）执行于云机 dev 库、可执行 SQL 落 `document/sql/upgrade-comment-ai-fail.sql`；本机库随 10-10 数据回搬已有（批315 现证 11 列 + 4 行在用）。代码侧（DAO/写账/重放/对账口）由批200/201/210/216 交付。§7 三问现状：建不建 = **已建**；加强项（虚拟列唯一索引）= **未做、仍登记待拍**；谁执行 = 批199 已执行。标题里「纸面方案，本期不执行」是批165 当时的字面，保留不改。

---

## 1. 不对称在哪（一手出处，2026-10-05 现读）

| 链 | 失败时做什么 | 有没有账 | 判据 |
|---|---|---|---|
| **商品 → ES 同步**（批24） | 重试到上限 / 队列满 / 任务抛异常 / 停机残留 ⇒ 写一行 `pms_es_sync_fail_log`，另有重放口 | ✅ **有**：`document/sql/upgrade-es-sync-fail.sql:26-42` + DAO 六法 `EsSyncFailLogDao.java:18-40`（`bumpPending` / `insertFailure` / `resolveByProduct` / `selectPendingProductIds` / `selectRecent` / `countByStatus`） | `EsSyncFailLogIT`（admin 侧 5 条，批155 合跑真数里） |
| **评价 → AI 分析**（批74/75） | 失败**只落日志与 metric**，⛔ 不抛回业务线程 | ❌ **没有账**：`CommentAiService.java:42` 把这条分寸写死在注释里；三处失败点 `:133`（线程池拒）、`:199`（mall-ai 回非 2xx，含 429）、`:202`（连不上/超时/形状不对）⇒ 只 `log + metric` | 无任何"这条评价分析失败了、后来补没补"的读数 |

⚠️ **不建账的实际后果**（不是理论风险）：分析失败是**静默的**——评价照提交成功、六列一直空，前台/后台看到的就是"这条评价没被 AI 分析过"，与"分析完但没维度"两种情况**在数据上长得一模一样**（本仓 §54 那条「值为 NULL 读不到 与 被 WHERE 挡掉读不到 长一样」的同族）。运维唯一的线索是日志，而日志会滚。

## 2. 变更（DDL · **只贴在本文，不落文件、不执行**）

```sql
-- 表名沿用 ES 那张的形状与分寸；本期只加不删（见 docs/database/schema-changes.md 顶部规则）
CREATE TABLE IF NOT EXISTS `pms_comment_ai_fail_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `comment_id` bigint NOT NULL COMMENT 'pms_comment.id：要分析的是哪一条评价',
  `product_id` bigint DEFAULT NULL COMMENT 'pms_comment.product_id；重放按商品聚合（批133 的条带锁）时要用它，带上省一次回查',
  `fail_reason` varchar(24) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'http_status=mall-ai 回非 2xx（含 429）/ transport=连不上·超时·形状不对 / queue_full=分析线程池满被丢 / task_error=回写六列自己抛 / shutdown=停机时队列里的残留',
  `attempted_action` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '已经判过"该分析还是该跳过"的那一次：analyze（会员提交）/ reanalyze（运维重分析口）；执行之前就丢的取 NULL',
  `attempts` int NOT NULL DEFAULT 1 COMMENT '累计尝试次数（含重放补的那几次），只在同一条 PENDING 上累加',
  `last_error` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL
      COMMENT '最后一手失败读数：异常类名 + message，或本仓失败体 "HTTP 200 + body code=..."，超长按 512 截断',
  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'PENDING'
      COMMENT 'PENDING=这条评价至今没分析成功 / RESOLVED=重放已成功（保留行做审计，⛔ 不删）',
  `replay_time` datetime DEFAULT NULL COMMENT '重放成功的时刻；PENDING 时为 NULL',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_status_create` (`status`,`create_time`) COMMENT '对账只读 PENDING 那一截，按时间取最近若干条',
  KEY `idx_comment` (`comment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评价 AI 分析失败账（与 pms_es_sync_fail_log 同形制）';
```

🔴 **一处刻意留给用户拍的加强项**（⛔ 本单不擅自加）：`bumpPending` 靠 `WHERE comment_id=? AND status='PENDING'` 找"那一条在飞的账"，**并发对同一评价两次失败时可能各留一行 PENDING**。要堵死需要唯一约束，而 MySQL 不能对"仅 PENDING 行"建部分索引 ⇒ 得走**虚拟列 + 唯一索引**（与 `原待拍板与移交件 05` 档 A 里 `T-19` 那条同一个手法、同一类执行权）。⇒ 建议：**先按 ES 那张的原分寸建（不加强）**，实践中 PENDING 多行只影响"重放多做一次"，不影响正确性；真要加再单开一单。

## 3. 回滚

1. **紧急回滚 = 只 revert 代码**（表原地保留，老代码不感知这张表 ⇒ 零影响）。这与 `docs/database/schema-changes.md` 顶部那条"本期只加不删 / 回滚只 revert 代码"的规则一致。
2. 真要回收结构（单独排期，⛔ 不与功能同批）：
   ```sql
   DROP TABLE IF EXISTS `pms_comment_ai_fail_log`;
   ```
   回收前先跑一次 `SELECT status, COUNT(*) FROM pms_comment_ai_fail_log GROUP BY status;` 并把读数贴进 `logs/`（⛔ 别把没重放完的 PENDING 一起删掉，那等于把欠账销毁）。

## 4. 代码侧改动清单（**等 DDL 执行后单独成批**，⛔ 不与本单混做）

| 落点 | 改什么 | 为什么这么放 |
|---|---|---|
| 🆕 `mall-portal/.../dao/CommentAiFailLogDao.java` + `resources/dao/CommentAiFailLogDao.xml` | 六个方法与 `EsSyncFailLogDao` **逐一对应**（`insertFailure` / `bumpPending` / `resolveByComment` / `selectPendingCommentIds` / `selectRecent` / `countByStatus`） | 同形制 = 运维只需要学一套；也是本仓「复用现有约定」的口径 |
| `CommentAiService`（三处失败点 `:133/:199/:202`） | 每处的 `log + metric` **保留**，后面**追加**写账：`insertFailure`，若已存在同评价的 PENDING 则 `bumpPending` | 记账是**旁账**：⛔ 不许因写账失败而把分析结果丢掉，也不许把异常抛回业务线程（`feedback：副作用不许打断主流程`）⇒ 写账本身再包一层 try，失败只 log |
| 成功路径（六列回写之后） | 调 `resolveByComment(commentId)` | 让账"会自己消"，不然后台只剩一堆 PENDING |
| 🆕 重放：`mall-admin` 的 `POST /internal/comment-ai/replay`（内部 token 门，照 `InternalProductIndexSyncController` 那套） | 取 `selectPendingCommentIds(limit)` → 逐条走**已有的**重分析口（`InternalCommentController.java:32` 的 `POST /internal/comment/{id}/reanalyze`）⇒ 成功即 `resolveByComment` | ⛔ 不新建分析逻辑，只新建"补做"的调度；重放与 ES 侧同性质（运维/巡检用） |
| 只读对账口（同上，`GET /internal/comment-ai/fail-log?status=&limit=`） | 出 `selectRecent` + `countByStatus` | 没有只读口，账就只能靠人肉进库看；批24 那条链也是这么配的 |

## 5. 判据（执行批按 `AGENTS.md` §6 出读数，封顶 6 条）

1. mall-ai 回**非 2xx**（打桩 429 或 500）⇒ 账上**恰好 1 行 PENDING**、`fail_reason=http_status`、`last_error` 含状态码；🔴 同时**评价提交仍 200**（副作用不许打断主流程）。
2. **连不上**（把 mall-ai 停掉/给错端口）⇒ 1 行 PENDING、`fail_reason=transport`，评价仍提交成功。
3. 🔴 **同一评价二次失败 ⇒ 不新增行、`attempts` 从 1 变 2**（这一条专打 `bumpPending`，摘了它就多插一行）。
4. 重放成功 ⇒ 该行转 `RESOLVED`、`replay_time` 非空、六列回写生效，⛔ 行不删（留审计）。
5. `queue_full` / `shutdown` 两支 ⇒ `attempted_action` 为 **NULL**（"执行之前就丢了"不许假装知道自己当时要做哪一步）。
   🔴 **执行状态（批210 / 批216 补记）**：`queue_full` 一支由批210 取到真库读数（`CommentAiQueueFullFailLogIT`，queue-size 压到 1 + 桩睡 5 秒占住两枚 worker ⇒ 第 4~10 条被 `AbortPolicy` 拒）；`shutdown` 一支当时**只在纸面、代码里根本没落账**（`@PreDestroy shutdown()` 只做 `shutdown/await/shutdownNow`，丢弃的排队任务一条都不进账）⇒ 批216 补实现：任务包成 `AnalyzeTask`（⛔ 裸 lambda 从 `shutdownNow()` 的清单里取不回 comment_id），`awaitTermination(5s)` 超时后按 `fail_reason=shutdown`、`attempted_action=NULL` 逐条落账，判据 `CommentAiShutdownFailLogIT`（变异 M12 退回裸 lambda ⇒ 红；M13 改错标签 ⇒ 红）。⚠️ 正在跑而被打断的那两枚走既有 `task_error` 分支，本批没改它的归因。
6. **阳性对照 + 变异三发**：摘 `insertFailure` ⇒ ①② 红；摘 `bumpPending` ⇒ ③ 红；成功路径不转 `RESOLVED` ⇒ ④ 红。

## 6. 不做什么（以及为什么）

- ⛔ **不在请求线程里重试**：分析是异步旁路，重试要放在 `CommentAiService` 已有的有界池里（`core=1/max=2`），把它改成同步 = 拿会员提交评价的响应时间去赌一个外部服务。
- ⛔ **不建"失败即告警"**：本仓对告警的口径是「重试 + 告警 + 降级」三件一起（见 `user-security-baseline-stance`），单加一张没人看的表不算告警；告警接线属运维面（`原待拍板与移交件 05` 档 B）。
- ⛔ **不动 `pms_es_sync_fail_log`**：那张表是 ES 链的，混用会让两条链的对账互相污染。
- ⚠️ **表会不会变垃圾堆**：`RESOLVED` 保留 + `PENDING` 有重放口 ⇒ 上限是"评价量 × 失败率"。真要回收，走 §3.2 的排期，⛔ 不设 TTL 自动删（删了就等于没账）。

## 7. 要拍的三件事（归用户）

1. **建不建**（不建也是一个合法答案：继续只靠日志，代价是"这条评价到底分析没分析成功"在库里不可区分）。
2. 建的话，**第 2 节那条加强项（虚拟列唯一索引）要不要一并做**（本单默认不做）。
3. 谁执行、在哪一轮（本期只加不删，回滚 = revert 代码 ⇒ 风险面低；但 `T-19` 那笔账说明"纸面与执行分离"要一直守着）。

🔴 登记位置：`原收尾清单 09` §2.1/§2.2、队列 `next_run_hint` ①、`docs/database/schema-changes.md` 一行「纸面待执行」。
