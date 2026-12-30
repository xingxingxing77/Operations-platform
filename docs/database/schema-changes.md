# 数据结构变更台账

> 规则：**本期只加不删**；新列一律可空、老代码不感知 → 紧急回滚只 revert 代码，表结构原地保留，真正回收单独排期。
> 上线顺序固定：DDL → Nacos 配置发布（纯 ASCII）→ 应用滚动 → 开关打开。**禁止先开开关再建表。**
> 每次执行 DDL 前，把将要执行的 SQL 原文贴进 `logs/`，执行后在这里更新「已执行」列与证据。
> 🔴 **2026-10-11 03:2x 起本仓 DDL 的执行者与闸门（决策 D92）**：执行权已下放给开发会话（原「执行权在用户/DBA」作废），闸门 = **四步硬序**：① 当场新做备份（`document/sh/local-backup.sh`，`exit 0` + 字节下限全过才算备份成功，⛔ 不许引用昨天那份）→ ② 只动本仓那枚库（本机 `cm-mysql` 的 `mall`），SQL 原文**先登记进本台账再发** → ③ 双栏验证（结构栏 `information_schema` 现证；数据栏关键表**逐表内容 md5 与行数**对备份 + 门禁/IT 不回退）→ ④ 三格全过才删本次 DDL 的**临时**备份件（⛔ 当天 `daily/` 那份照旧保留 14 天）。任一步不过 ⇒ **先用备份回滚**，回滚优先于继续修。

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 1 | `document/sql/upgrade-seckill.sql` | 新表 `oms_seckill_purchase` | 限购与幂等落库：`UNIQUE KEY uk_member_session_product(member_id,session_id,product_id)`（`:17`，限购兜底）、`UNIQUE KEY uk_seckill_idempotency_key(idempotency_key)`（`:18`，请求级去重） | ✅ 阶段一 | `DROP TABLE oms_seckill_purchase` |
| 1a | 同上（🔴 **2026-10-11 批300 按字节校准**） | 同上 | 本文件那两行**现读已不是**上面记的阶段一形状：`active_flag tinyint GENERATED ALWAYS AS (IF(cancelled = 1, NULL, 1)) VIRTUAL`（`:15`）+ `UNIQUE KEY uk_member_session_product_active(member_id,session_id,product_id,active_flag)`（T-19 甲档，取消后可重买）—— **旧名 `uk_member_session_product` 已从文件与判据库同时退场**（判据库 `information_schema` 现读命中 0）。上面第 1 行留作阶段一的沿革，⛔ 别按它去比对现库 | ✅ 已换版（执行归用户/DBA，方案见 `docs/operations/dba-execution-package-T48-T19.md` §2） | 逆序回滚见同一包 §2.5 |
| 2 | 同上 | 新表 `oms_seckill_stock_audit` | 预热/校对的审计流水（操作人、时间、原值→新值），`KEY idx_seckill_audit_goods(seckill_goods_id, create_time)`（`:34`） | ✅ 阶段一 | `DROP TABLE oms_seckill_stock_audit` |
| 3 | `document/sql/upgrade-comment.sql` | `pms_comment` 增列 | `member_id BIGINT NULL`、`order_item_id BIGINT NULL`、`INDEX idx_member_id`、`UNIQUE KEY uk_order_item(order_item_id)`（`:7-11`） | ✅ 阶段二（表原为 0 行） | `DROP INDEX uk_order_item, DROP COLUMN order_item_id, DROP COLUMN member_id` |
| 4 | `document/sql/upgrade-payment.sql` | `oms_order_return_apply` 增列 | `refund_trade_no VARCHAR(64)`、`refund_amount DECIMAL(10,2)`、`refund_status TINYINT(0 已发起/1 成功/2 失败)`、`UNIQUE KEY uk_refund_trade_no`（`:6-10`） | ✅ 阶段三 | `DROP INDEX uk_refund_trade_no, DROP COLUMN ...`（列均可空，老代码不感知） |
| 5 | `document/sql/seed-seckill-relation.sql` | `sms_flash_promotion_product_relation` 种子数据 | 秒杀价/场次可售量/限购（**代定值，待业务认可**） | ✅ 演示环境 | 按 `id` 删行 |
| 6 | — | `mall.sql` | 全量基线（MySQL **5.7** 风格导出） | 现库已存在 | ⚠️ **导入 MySQL 8.0 容器未验证**，是阶段六最高风险项；失败则改「dump 本地 3307 现库」或手工最小 schema |
| 7 | `document/sql/upgrade-return-tracking.sql` | `oms_order_return_apply` 增列（`T-48`①） | `company VARCHAR(64) NULL`、`company_no VARCHAR(64) NULL`（两列追加在表尾，**不加索引/唯一键/生成列**） | ✅ **本机两个可达库都已执行**：`mall`（dev，2026-09-24 00:1x）与 `mall_t0`（T0 冒烟库，00:5x）—— 均用户明确授权我方执行。🔴 **真·生产在别的机器上、我方够不着**，那一侧仍未执行，归用户/DBA。证据（两库同形）：执行前 `information_schema` 两列 0 命中、`mall` 22 行/`mall_t0` 21 行；执行后两列 `varchar(64)` `is_nullable=YES`、行数与 `CHECKSUM`（`mall` 2694049927 / `mall_t0` 416225462）**逐字未变**、事务内「写值→ROLLBACK」回读正确（MySQL `8.0.46`，表尾追加走 INSTANT） | `DROP COLUMN company_no, DROP COLUMN company`；🔴 先回滚代码里的守卫与 `selectRefundContext` 再删列 |
| 8 | `document/sql/upgrade-es-sync-fail.sql` | 新表 `pms_es_sync_fail_log`（批24，解 D53 代价①②） | 商品 ES 刷新的**失败账**：`product_id` + `fail_reason`(give_up/queue_full/task_error/shutdown) + `attempts` + `last_error` + `status`(PENDING/RESOLVED) + `replay_time`；两个二级索引 `idx_status_create` / `idx_product_status`；**不改任何老表** | ✅ **仅本机 dev 库 `mall`**（2026-09-24 14:2x，用户明确授权我方执行；`CREATE` 幂等复跑 + `ALTER ADD KEY` 全 rc=0，回读 10 列 / 3 索引，库内表数 78→79）。🔴 生产与其他环境仍未执行，归用户/DBA | `DROP TABLE IF EXISTS pms_es_sync_fail_log;`（🔴 先回滚代码里那三处落表调用；写入全在 try/catch 内，反序也只是刷一行日志）。执行器与读数见 `logs/2026-09-24-批24-ES同步失败账与重放.md` |

🔴 **批61 现库核对（2026-09-28 18:0x，只读、零 DDL）**：上表第 **1~8** 行的对象逐条打到**服务当前实际连接的云机 dev 库**（`mall-mysql` 容器 / `mall` 库 / MySQL **8.0.27** / 表数 **79**）数过，**全部已在**：第 7 行两列 `information_schema.columns` 数到 **2**（表 23 行、checksum `2598546320`）、第 1 行的唯一键已是换名后的 `uk_member_session_product_active`（四段，旧名命中 **0**）、`active_flag` 在位（`tinyint VIRTUAL GENERATED`）、第 8 行 `pms_es_sync_fail_log` 表 1/列 **10**/索引 **3**、第 5 行种子 **47** 行。⇒ **第 7、8 行「已执行」栏里那句「生产与其他环境仍未执行」现在只剩生产那一枚**；本行不修改第 7/8 行原文（那是当时那两枚本机库的历史读数），执行包与逐条判据见 `docs/operations/dba-execution-package-T48-T19.md` §5，取证 `logs/2026-09-28-批61-两件DDL的现库差集读数与dev侧结案.md`。

🆕 **第 9 行（`T-53` · 批67 出包 · 2026-09-29）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 9 | `document/sql/upgrade-member-ai-preference.sql` | 新表 `ums_member_ai_preference`（解 D43 第 5 条「跨会话记忆归会员域」的**唯一新增表**） | 会员 AI 跨会话偏好：`member_id`(bigint NOT NULL, **`UNIQUE KEY uk_member_id`** 一人一行) + `preferences`(**`json`，🔴 本仓首例**) + `update_time`(datetime) + `delete_status`(int 软删位)；**只有这四件**（画像列不进，包 §3.2 有可执行阴性对照）。表选项 `InnoDB` + **`utf8mb4/utf8mb4_unicode_ci`**（🔴 按本文件下面那条「新建表统一 utf8mb4」的约定，**不抄**同域既有表的遗留 `utf8`）+ `ROW_FORMAT=DYNAMIC` | ✅ **已执行 2026-09-29 17:3x（dev 库）**——用户当次令执行 DDL ⇒ **D71**；执行前全库备份 gzip 62,798 B / 解压 386,259 B / 79 条 CREATE；执行后 `col_count=5`、画像列 `COUNT(*)=0`、`uk_member_id` non_unique=0、`rows=0`、dev 库基表数 79→80；🔴 **生产库未执行**（本轮授权只到 dev 那枚） | `DROP TABLE IF EXISTS ums_member_ai_preference;`（🔴 先摘代码里的读/写口再删表）。执行包 `docs/operations/dba-execution-package-T53.md`，签字位已于 09-29 17:3x 填毕（包 §6）。🔴 **10-04 批141 复核：包里 §4「零依赖期，直接执行下面两句」那句话今天已经不成立** —— 代码侧依赖六处（`MemberAiPreferenceDao.(java/xml)` 三条语句、`MemberAiPreferenceServiceImpl`、`/member/ai/preference` 与 `/internal/ai/preference` 两个 Controller、`mall-ai/app/memory/preference.py`），活库现证 `T53_table=1`、`T53_rows=3` ⇒ 包里 §4 已就地改成现证依赖清单与今天的执行口径（先摘代码再删表、留底按有真数据做），§4.1 那条「期望不命中任何 mapper/service」的阴性对照标为**已过期**执行包 `docs/operations/dba-execution-package-T53.md`，签字位已于 09-29 17:3x 填毕（包 §6） |

🔴 **第 9 行的现库读数（批67，2026-09-29 02:4x，只读）**：云机 dev 库（`mall` / MySQL **8.0.27** / 表数 **79**）目标表数到 **0**；全 schema 同名冲突**空**；命名近邻只有 10 张既有 `ums_member*`（无偏好类）；同域兄弟表 `ums_member_statistics_info` / `ums_member_tag` **都在**；`delete_status` 在本仓共 **3** 处（`oms_cart_item`/`oms_order`/`pms_product`，**都不在 `ums_*` 域**）；全库 `data_type='json'` **零命中** ⇒ 第 9 行那列 `preferences` 是本仓第一个 `json` 列，取舍写在包 §3.2。

🆕 **第 9 行的 IT 夹具那半（10-04 批142）**：这张表的建表段被**单独抽成** `document/sql/it-fixture-member-ai-preference.sql`
（🔴 只给 Testcontainers 那台一次性库，⛔ 不对任何真实库执行）。为什么不直接挂 DBA 包本体：
那包 §4 回滚段带 `DROP TABLE IF EXISTS`，而 `MallMysqlContainer` 的表数断言是**灌完全部脚本之后**才数的 ⇒
整包挂进去会「建 → 80、删 → 79」，**夹具自检照样全绿而表根本不在**。
⇒ `SCHEMA_SCRIPTS` 加那枚夹具脚本、`EXPECTED_TABLES` **79 → 80**，并由 `MemberAiPreferenceIT.dbaPackageAndFixtureAreAPairedCopy()`
逐字比对两处建表段（改一边就红）。⚠️ `AdminItMiddleware` 那份清单（现读 83）**不需要同步** —— 这张表只有 portal 的代码在用。

🆕 **第 10 行（批68 · A2.0 落库工装 · 2026-09-29）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 10 | `document/sql/upgrade-cms-help.sql` | `cms_help_category`（5 分类）+ `cms_help`（16 条 FAQ）**种子数据** | **零 DDL、零改表**：两表早已在 `document/sql/mall.sql`（`:24`/`:44`）建好 ⇒ 本脚本只 `INSERT` 分类与条目、再 `UPDATE cms_help_category.help_count` 回填（不手写死）。🔴 语料来源见下条：**本轮生成、待业务复核** | ⛔ **dev 与生产库都未执行**（我方只出脚本）。IT 侧已由四份夹具清单点名（`MallMysqlContainer` / `AdminItMiddleware` / `SearchItMiddleware` / `ContainerSmokeIT`）随容器装载 | 文件末 §4 已带注释形态的 `DELETE`（删分类 1~5 与条目 1~16）——两张表播种前都是 **0 行**，回滚即回到 0 |

🔴 **第 10 行的语料来源与状态（批68 照实记）**：规格 `plan-archive/designs/2026-09-23-RAG-1-FAQ语料填表规格.md` §7 里说的「12 条文案主体可留」对应的**原回收件不在盘上**（2026-09-29 全仓 `grep` 关键词 0 命中；该规格文件本身只有生成指令 §1 与判决 §7，正文一行都没有）⇒ 本轮据 §1「本仓已实现的事实」表**生成** 16 条并落 §7 必改清单（分钟数具体化 120/60、秒杀中性、退款写「申请售后」、评价入口真表述），**未落任何本仓不具备的能力词**（无理由/上门取件/一键/秒到账/追评/转赠/自助改地址）。⛔ 业务若给正式文案，整份替换即可（表结构不动）。取证 `logs/2026-09-29-批68-A2.0落库工装与FAQ语料生成与四夹具点名.md`。

🆕 **第 11~14 行（DDL 第二波 · `T-54`~`T-57` · 09-29 17:4x 出包并执行 · 🔴 形态是「代定待认可」）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 11 | `document/sql/upgrade-t54.sql` | `pms_comment` 增六列（A5 回写面） | `ai_sentiment` varchar(16)｜`ai_aspects` json｜`ai_keywords` varchar(255)｜`ai_quality` int｜`ai_model` varchar(64)｜`ai_analyze_time` datetime，🔴 **全可空默认 NULL** ⇒ 老代码不感知（照本台账「只加不删」那条） | ✅ **已执行 09-29 17:4x**：列数 17→23、老列 17 根根在位、新列被写值的行 = 0、行数 4 == 执行前备份里那 4 行 | `ALTER TABLE pms_comment DROP COLUMN` 那六列（包内 §4，当前零代码依赖） |
| 12 | `document/sql/upgrade-t55.sql` | 新表 `pms_comment_ai_aspect` | 评价按 **aspect 维度**的聚合面（§6.5 ①「不按单条」）：7 列 + `UNIQUE KEY uk_product_aspect(product_id,aspect)`；敏感列命中 0；utf8mb4_unicode_ci | ✅ **已执行 09-29 17:4x** | `DROP TABLE pms_comment_ai_aspect`（⚠️ 要先摘第 14 行那片视图） |
| 13 | `document/sql/upgrade-t56.sql` | 新表 `ums_risk_event` | A6.1 风控事件面：11 列 + `idx_member_time`/`idx_type_time`；🔴 无 `ENUM`（照约定）、凭据类列名命中 0 | ✅ **已执行 09-29 17:4x** | `DROP TABLE ums_risk_event` |
| 14 | `document/sql/upgrade-t57.sql` | 视图 `v_ai_product_overview`、`v_ai_comment_aspect` | A6.1 白名单**最小两片**：商品概览 8 列（带 `delete_status=0 AND publish_status=1` 闸门）+ aspect 聚合 6 列；🔴 脱敏黑名单的**可执行形式** = 视图暴露列里 member/nick/phone/icon/ip/content 命中 **0** | ✅ **已执行 09-29 17:4x**：视图 2 片、暴露列合计 14、视图行数 20 == 基表口径 20（交叉相等） | `DROP VIEW` 两片，**顺序与建法相反**（先视图后第 12 行那张表） |

🔴 **第 11~14 行的形态来源与边界（照实记，别当成 A5/A6.1 的定稿）**：全仓 `grep` 现证这四件**没有任何列清单**（A5 只有一句「回写 `ai_*` 列」、A6.1 只有一句「`v_ai_*` 白名单」），⇒ 列名/取值域是本会话按 §6.5 ①、A5/A6.1 的用途**反推代定**，用户在 D71 里把执行权当次交给我。A5/A6.1 立项后若判据要别的形状，按各包 §4 回滚再改（当前零代码依赖 ⇒ 回滚无感）。视图的列名**逐条现查**自 `information_schema`（⛔ 没凭记忆造列）。

⚠️ **这两波共同留下的一条待办（不是缺陷，是排期）**：新列/新表/视图**没进那四份 IT 夹具清单**（`MallMysqlContainer`/`AdminItMiddleware`/`SearchItMiddleware`/`ContainerSmokeIT`），因为现在没有任何 Java/Python 代码引用它们；A5/A6.1 落码时要照批68 的先例**逐份点名**，否则那边的 IT 会在容器库里查不到列（容器库 ≠ 云机 dev 库，两波 DDL 只动了后者）。

🆕 **第 15~16 行 + 一条 DML（批147 · 用户 2026-10-04 19:1x 明确授权执行 · 云机 dev 库 `mall`）**：

> 授权原文（用户当日消息）：「等 DBA·运维 菜单行、折扣列 DDL、`ai_aspects` 列注释、缩略图 backfill、订单日报端点，**你可以完成这些**」⇒ 本批执行其中的 ① `ai_aspects` 列注释 ② 菜单行 ③ 折扣列。
> 🔴 **执行前已备份**（承「执行 DDL 前先备份」）：云机 `~/backups/mall.pre-b147.sql.gz`（**3,580 B** / sha256 `774f5532f18630e3942cfdd853344d02c80858b90e9c0df90d98a2fff02af791`；含 `pms_comment`/`ums_menu`/`sms_coupon` 三表 dump）。
> 🔴 **执行后测试**：`mvn -o test` = **321 / BUILD SUCCESS / 27.584 s**（零代码改动、无回退）；`SmsCouponMapper.xml:82` 的 `Base_Column_List` 是**显式列清单**（非 `select *`）⇒ 新增列对既有 mapper **惰性**。

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 15 | 纸面件 `docs/backend/ai-marketing-discount-change-order.md` §2 的 SQL 原文 | `sms_coupon` 增列 | `discount decimal(4,2) NULL DEFAULT NULL COMMENT '折扣（1.00~9.90，8.50 表示八五折）；NULL = 非折扣券（按 amount 满减）' AFTER amount` | ✅ **已执行 2026-10-04 19:15（云机 dev 库 `mall` / MySQL 8.0.27）**：回读 `decimal(4,2)` / `is_nullable=YES` / 注释逐字；存量行 `discount IS NOT NULL` = **0**（原样未动） | 先 `SELECT COUNT(*) FROM sms_coupon WHERE discount IS NOT NULL`（期望 0）⇒ 才 `ALTER TABLE sms_coupon DROP COLUMN discount`（纸面 §3；⚠️ 一旦已发折扣券则**不可无条件回滚**） |
| 16 | `document/sql/upgrade-t54.sql:24` 那句注释的现库更正（批141 §12 登记项） | `pms_comment.ai_aspects` 改列注释 | `MODIFY COLUMN ai_aspects json NULL COMMENT 'AI 抽取的维度对象数组（每项 aspect/polarity 两键，如 aspect=物流 polarity=positive）；不存评价原文'`（**只改注释，类型/可空性不变**） | ✅ **已执行 2026-10-04 19:14（云机 dev 库 `mall`）**：回读注释逐字等于新值；类型仍 `json` / `is_nullable=YES` | `MODIFY COLUMN ai_aspects json NULL COMMENT 'AI 抽取的维度词数组，如 ["续航","降噪"]；不存评价原文'`（回滚到旧注释） |
| 17 | 🔴 **已执行于云机 dev 库（批199，2026-10-06）；生产与其他环境仍未执行**：`docs/backend/comment-ai-fail-log-change-order.md` §2（批165 出单） | 新表 `pms_comment_ai_fail_log` | 评价 AI 分析失败账，逐列对齐 `pms_es_sync_fail_log`（`comment_id / product_id / fail_reason / attempted_action / attempts / last_error / status / replay_time` + `idx_status_create` + `idx_comment`）；🔴 **唯一约束刻意不加**：`bumpPending` 靠 `status='PENDING'` 找在飞行，同评价并发失败可能各留一行 ⇒ 加强要走虚拟列 + 唯一索引（同 `T-19` 手法与执行权），列为要拍项 | ✅ **已执行（2026-10-06 19:5x · 云机 dev 库 `mall` · 用户明确授权我方执行）**：SQL 已落 `document/sql/upgrade-comment-ai-fail.sql`（§2 原文 + 执行头注）。执行读数 = `SHOW TABLES LIKE 'pms_comment_ai_fail_log'` **命中**、`information_schema.COLUMNS` **11 列**逐字与纸面一致（`attempts` 默认 1 / `status` 默认 PENDING / `create_time`·`update_time` 均 `CURRENT_TIMESTAMP`）。⚠️ **第一次执行失败但零副作用**：PowerShell 按 GBK 读中文注释 ⇒ MySQL 语义错 ⇒ **未建表**；改 `-Encoding UTF8` 后一次成功。🔴 **生产与其他环境仍未执行，归用户/DBA**。🔴 **代码侧已交付（本行原写「四格仍未做 ⇒ 下一批」，那是批199 当时的事实，现已过期）**：批200 = DAO+XML+四处接线（`insertFailure`/`bumpPending`/`resolveByComment`/`selectPendingCommentIds`/`selectRecent`/`countByStatus`）；批201 = 运维两个口 `GET /internal/comment-ai/fail-log` + `POST /internal/comment-ai/replay`（并当场修掉"成功之后副作用抛错被重复记一笔"的缺陷）；批210 = `queue_full` 支真库判据；批216 = `shutdown` 支补实现 + 判据（`AnalyzeTask` 包任务才取得回 comment_id）。IT 夹具那枚脚本**已挂进** `MallMysqlContainer.SCHEMA_SCRIPTS`（portal 侧，`EXPECTED_TABLES` 同步）；且 **IT 夹具仍点名制**（`AdminItMiddleware.java:53-68`），要写这条链的 IT 得先把本脚本挂进 `SCHEMA_SCRIPTS`。取证 `logs/2026-10-06-批199-批165失败账建表.md`；🔴 **2026-10-12 批315 现证：本机库（唯一数据点）已有该表 —— 11 列 + 4 行真实失败账（`attempts` 已至 5），随 10-10 云机数据回搬而来；本批零 DDL** | 紧急回滚 = 只 revert 代码（表原地保留，同本文件顶部规则）；真要回收：先 `GROUP BY status` 取数落 `logs/` 再 `DROP TABLE pms_comment_ai_fail_log`，⛔ 不许连带删掉未重放的 PENDING（销毁欠账） |
| 18 | `document/sql/upgrade-ai-checkpoint-postgres.sql`（🔴 **⚪ 未执行**，批256 只出包） | **新引擎**：PostgreSQL 四张表 `checkpoint_migrations` / `checkpoints` / `checkpoint_blobs` / `checkpoint_writes` | mall-ai 的 prod 档对话快照落点。十条语句**逐字取自 `langgraph-checkpoint-postgres 3.1.2` wheel 的 `MIGRATIONS`**（生成脚本 `mall-ai/.qoder-tmp/w2-gen-pg-package.py`，⛔ 不手抄、不合并成净形状 —— 净形状会固化上游 v4 的选择）；v6~v8 是 `CREATE INDEX CONCURRENTLY` ⇒ 每条单独 autocommit。执行权在用户/DBA（AGENTS §2 我方零 DDL），四条 blocker 的确定解法与三条触发条件在 `docs/operations/dba-execution-package-ai-checkpoint-postgres.md` + **D86** | ⚪ **未执行**（本机唯一那枚 PG 属 langfuse 栈、禁碰；未装包；无归属实例） | 该脚本 §4：先把档位回 sqlite 并重启，再 DROP 四张表 + DROP ROLE |
| 19 | `document/sql/upgrade-comment-suspicion.sql`（🔴 **已执行于云机 dev 库 `mall`（批257，2026-10-10 01:5x；用户 2026-10-09 23:4x 授权「可以执行修改表的内容，但是修改前要备份，修改完后再删除备份的」）**；生产与其他环境未执行） | `pms_comment` 增列 | `ai_suspicion varchar(24) NULL DEFAULT NULL`：A5 可疑面，值域 normal / no-content / template-repeat / mismatch / ad / abuse（面在代码侧 `mall-ai/app/analysis/comment_analysis.py::SUSPICIONS`）。🔴 不给 DEFAULT、不 COALESCE —— `NULL` = 这一项没判定，`'normal'` = 明确判定看不出可疑；给默认值就是替每条评价盖一个「正常」的结论 | ✅ 已执行（六条验证逐数对上：total_cols 24、ai 列七枚齐全、老列 23 枚一没少、可空且无默认、rows 14 不变、新列被写值的行数 0）；备份表 `pms_comment_bak_w257`（14 行 / 23 列）已 DROP，`bak_left=0` | 脚本 §4 的 `DROP COLUMN`（放开前先 `COUNT(ai_suspicion IS NOT NULL)` 确认无人依赖）|

**同一批的一条 DML（不是 DDL，登记在此以免散落）**：`ums_menu` 插一行「AI 营销助手」入口（纸面件 `docs/backend/ai-marketing-admin-menu-change-order.md` §2）—— `parent_id=12`（营销 root）、`name='aiMarketing'`（🔴 必须**逐字等于**前端路由名）、`level=1`、`hidden=0`；**已执行 2026-10-04 19:15**，回读 `id=28 / level=1 / sort=5 / icon=product-list / hidden=0`。
🔴 **两处对纸面的偏离，说白**：① 纸面写的 `icon='ai-marketing'` 在 `mall-admin-web/src/icons/svg/` **不存在**（现读 42 枚图标里零命中）⇒ 照纸面自己的建议「复用已有一个图标名」改用 **`product-list`**（该仓三个 AI 页路由用的就是它）；② 纸面给 `sort=5` 而现库同层兄弟（id 13~20）**sort 全为 0** ⇒ 按纸面执行（本行排最后，可接受）。
回滚：`DELETE FROM ums_menu WHERE name='aiMarketing'`。
⚠️ **两张纸面件的代码侧清单：折扣列四项已落、只剩展示面**（🔴 批218 按代码复核更正：§4 第 1 项 = 批152 `mall-mbg` 生成件（现读 `SmsCoupon.java` 含 `discount` 7 处）、第 2 项 = 批153 `MarketingCouponBuilder` 放开 `kind=1`（现读该文件 :20/:97-98「批153：kind=1 起支持」）、第 3 项 = 批154 钱路 `couponBenefit`/`calcPerCouponAmount` 按 `discount IS NULL` 分岔（现读 `OmsPortalOrderServiceImpl:1012-1017`）、第 5 项 = 批153/161 台账（`docs/api/ai.md:554`「满减/折扣两档」+ 本文件第 15 行）⇒ 🔴 **只剩 §4 第 4 项「展示面」，且它归 portal / admin 两个前端仓**（后端已把 `discount` 带出来，见 `docs/api/ai.md:594`）。菜单行：角色绑定 `ums_role_menu_relation` **确实仍未做**（见该件 §6 执行记录里的「仍未做：角色绑定」一行））⇒ 本批只落"表结构 / 种子那一格"，**折扣券这条链今天仍走不通**（`MarketingCouponBuilder` 仍拒 `kind=1`）。

🆕 **第 20 行（补课线 L0a · 2026-10-24 · ⚪ 未执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 20 | `document/sql/upgrade-ops-l0-lifecycle.sql` | `ops_diagnosis_run` + 过程 `ops_run_lifecycle` | ① 增 8 列（全可空）：`queue_deadline_at / started_at / deadline_at / convergence_deadline_at / terminal_reason / snapshot_version / plan_generation_status / plan_generation_reason`；② 增索引 `idx_ops_run_claim(status, queue_deadline_at)`、`idx_ops_run_recover(status, lease_until, deadline_at)`；③ 存量回填：`queue_deadline_at = create_time + 120s`、`convergence_deadline_at = queue_deadline_at + 5s`、RUNNING/CANCELLING 行补 `started_at/deadline_at`；④ 过程扩为五路（1 领取 / 2 续租 / 3 夺权 / 4 收口 / 5 排队到期），op=1 校验 `queue_deadline_at > NOW()` 并写 started/deadline/convergence，op=4 同事务落内容+快照+终态事件+`snapshot_version`，op=3 允许 deadline 到期撤权且只对 2/6；⑤ 授权：G-61 补新列、G-85 补 admin 建 run 两列、撤 `ops_writer` 内容列 UPDATE（G-25） | ✅ **已执行 2026-10-24 15:3x（本机 cm-mysql / mall）**：D92 四步全过——① 备份 `H:/mall-cloud-backup/daily/2026-10-24/`（exit 0，5/5 段，MySQL 105475 B / 97 对象）；② DDL rc0（8 列 + 2 索引 + 五路过程）；③ 双栏：结构 8 列/2 索引/过程在位、G-61/G-85 补列且 `ops_writer` 无 run UPDATE；数据 6 张关键表行数与 CHECKSUM 对备份逐格相同（ops_incident 1/1、ops_diagnosis_event 46/46、ops_repair_plan 1/1、oms_order 114/114、pms_sku_stock 96/96）；④ 临时 `ops_probe` 真账号探针：CLAIMED / 错 fence LEASE_NOT_HELD / FINISHED（status=3、snapshot_version=1、run_completed）/ QUEUE_TIMEOUT_FINALIZED / TAKEN_OVER（fence=2）/ 直写内容列 1142 拒；探针行与账号已清零。`OpsDiagnosisIT` 14/14、48.53s。🔴 现场修：DROP PROCEDURE 会清 procs_priv ⇒ 补回 ops_definer/ops_writer 的 EXECUTE（1370 实测） | 脚本 §5：先代码回退，再 `DROP PROCEDURE ops_run_lifecycle` 重跑旧版；新列全可空，⛔ 不必 DROP COLUMN；真要回收见脚本 §5 的 ALTER/GRANT 逆序 |

🆕 **第 21 行（补课线 L0a-2 · 2026-10-24 · ✅ 已执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 21 | `document/sql/upgrade-ops-l0a2-guards.sql` | 过程 `ops_run_append_evidence` / `ops_run_draft_plan` + 授权 | ① 证据写入收进过程：run/owner/租约/fence/status(2\|6) 校验，`incident_id` 取自 run；② 草稿写入收进过程：run/owner/租约/fence/status=2 校验，`incident_id` 取自 run，只产 `PLAN_READY`，活动计划唯一键冲突返回 `ACTIVE_PLAN_EXISTS`；③ 定义者补证据/计划 INSERT 与两过程 EXECUTE；④ 撤 `ops_writer` 草稿直插（G-29 / R-70）；证据表直插保留给检测器（L1 拆账号后再收） | ✅ **已执行 2026-10-24（本机 cm-mysql / mall）**：过程 2 枚、EXECUTE 授予 definer/writer、`ops_writer` 计划 INSERT 列级/表级均 0；临时 `ops_probe` 真账号探针：APPENDED / 错 fence LEASE_NOT_HELD / DRAFTED / 重复 ACTIVE_PLAN_EXISTS / 错 fence LEASE_NOT_HELD / 直插计划 1142 拒；证据 1 行（incident 绑定、order:11）、计划 1 行（version=1、status=1、risk=2）；探针清零 | `DROP PROCEDURE ops_run_append_evidence; DROP PROCEDURE ops_run_draft_plan; GRANT INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by) ON mall.ops_repair_plan TO 'ops_writer'@'%';` |

🆕 **第 22 行（补课线 L1a-1 · 2026-10-24 · ✅ 已执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 22 | `document/sql/upgrade-ops-l1a-detect-upsert.sql` | 过程 `ops_detect_upsert_incident` + 授权 | 检测器事件 upsert 与证据补齐收进同一过程事务：同指纹活动期归并、证据按 `(incident_id, source_type, reference_id)` 幂等；归并分支也补证据。definer 补人 `ops_incident` 必要 INSERT/UPDATE/SELECT，writer 只加 EXECUTE | ✅ **已执行 2026-10-24（本机 cm-mysql / mall）**：过程在位；临时 `ops_probe` 真账号三发：首建 created=1/证据 2、重放 created=0/新增 0、补一条 created=0/新增 1；回读 `detect_count=3`、证据 3 行（引用逐条正确）；探针清零。🔴 现场修：`id=LAST_INSERT_ID(id)` 需 definer 对 `id` 列 UPDATE ⇒ 改为归并后按活动指纹回读 id，不放开该列 | `DROP PROCEDURE IF EXISTS mall.ops_detect_upsert_incident;`（检测器代码回退到 `upsert_incident` + `append_evidence`） |

🆕 **第 23 行（补课线 L1a-2 · 2026-10-24 · ✅ 已执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 23 | `document/sql/upgrade-ops-l1a-cursor.sql` | 新表 `ops_detect_cursor` | 检测器 keyset 游标：`rule_id` 主键 + `cursor_key/upper_bound/scan_id/rule_version/updated_at`；writer SELECT/INSERT/UPDATE，reader SELECT | ✅ **已执行 2026-10-24（本机 cm-mysql / mall）**：表在位；`DetectCursorStore` 真库 save→load→update→load 读数正确（10/20→30/0），探针行清零；夹具表数 Admin 95→96、Portal 93→94；`OpsDiagnosisIT` 14/14、`ContainerSmokeIT` 6/6 | `DROP TABLE ops_detect_cursor;`（检测器回退到单页扫描） |

🆕 **第 24 行（补课线 L1b/d/f · 2026-10-24 · ✅ 已执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 24 | `document/sql/upgrade-ops-l1bd-facts.sql`（同形追加进 `upgrade-ops-tables.sql` §3.14~3.16） | 新表 `ops_trade_fact` / `ops_message_attempt` / `ops_observation_snapshot` + 7 条授权 | ① 业务阶段事实：`fact_key` 唯一（stage:object:source_event_id）+ `stage_code/stage_version/flow_kind/object_*/order_*/correlation_id/run_id/state/occurred_at/observed_at/committed_at/source_clock/source/source_event_id/trace_id/payload_redacted`；② 消息逐次尝试：`attempt_id` 唯一 + `message_id/business_key/event_type/stage/publish_attempt_id/delivery_attempt_id/redelivery/queue/exchange/routing_key/state/reason`；③ 观察快照：`observation_id` 唯一 + `source/observed_at/freshness_seconds/completeness/error_code/metrics`；④ 授权 G-110~G-116：reader 三表只读、writer 只写观察快照、writer_admin 三表只读；`mall_portal` 只 SELECT/INSERT 事实与尝试（⛔ 无 UPDATE，事实只增不改） | ✅ **已执行 2026-10-24 16:1x（本机 cm-mysql / mall）**：D92 四步——① 备份 `local-backup.sh` exit 0（5/5 段，MySQL 108,959 B / 98 对象；顺带校准脚本期望 97→98，补 L1a 漏改）；② 脚本先登记本节；③ DDL rc0：三表在位、对象数 98→**101**、12 条授权行逐条回读（reader 3 / writer 2 / admin 3 / mall_portal 4）；④ 真账号探针：临时账号 4 条观察落库 true×4、同 id 重放 false×4（幂等）、只有 SELECT 的账号写事实表 **1142**；真实 RabbitMQ 管理 API（vhost `/mall`，4 队列 present/0 积压）、真实 ES（4 白名单索引 present，`pms` 20 文档）、MySQL 观察（latest order fact=0/attempt=0）、admin 未启动时 Redis 观察 = `unavailable/TIMEOUT` 且 metrics=NULL（读不到不写成 0）；探针行与账号清零。夹具表数 Admin 96→99、Portal 94→97；`OpsSchemaGuardIT` 9/9、`ContainerSmokeIT` 6/6、`OpsDiagnosisIT` 14/14、`TradeFactRecorderIT` 4/4、`OpsObservabilityRwIT` 6/6；Python 1170 pass/31 skip | 逆序：先回退代码开关（`mall.trade-fact.enabled=false`，观察作业停跑），再 `DROP TABLE ops_observation_snapshot; DROP TABLE ops_message_attempt; DROP TABLE ops_trade_fact;`，最后 `REVOKE SELECT,INSERT ON mall.ops_observation_snapshot FROM 'ops_writer'@'%';` 等 7 条（照 §4 逐条反向）。三表无外键、无业务表被引用列，老代码零感知 |

## 建表/改表约定

- 新建表统一 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`。
- **禁用 `ENUM`**：MySQL 8.0 下 MBG 会生成 String，且取值扩展要 ALTER。枚举语义放 DTO/Service 层（例：评价 `CommentGrade` 由 `star` 派生，不落库）。
- `datetime` 默认值可用 `CURRENT_TIMESTAMP`。
- **不要跑全表 MBG 重生成**：`mall-mbg/src/main/resources/generatorConfig.xml:40` 是 `<table tableName="%"/>`，重生成会重写 152 个文件；且 `mall-mbg/pom.xml` 没绑 generator 插件，没有现成 mvn 入口。→ 加列一律**手工补 5 处**：model 字段 + `resultMap`、`Base_Column_List`、`insert`、`insertSelective`、`updateByPrimaryKeySelective`，改完 `mvn -q -pl mall-mbg -DskipTests install`。
- 建唯一索引前先查存量重复：`SELECT order_item_id, COUNT(*) FROM pms_comment GROUP BY 1 HAVING COUNT(*)>1`。

## 已知保留的历史问题

| 位置 | 问题 | 处置 |
|------|------|------|
| `pms_comment.collect_couont` | 列名拼写错误（`couont`） | **保留不改**：改列名会连带 `pms_comment_replay` 与既有 mapper；只在新手写 SQL 里 `AS collectCount` 起别名 |
| `oms_order.receiver_name/receiver_phone` | NOT NULL 且无默认值 | 不新增列；风险是**秒杀/新下单路径忘填导致插入失败**，已在下单前判空 + 地址归属校验 |
| 普通下单库存链路 | TOCTOU：`hasStock()` 先读判 → `lockStock()` select-then-update → 支付后 `updateSkuStock` **无 `stock>=` 保护**（`mall-portal/src/main/resources/dao/PortalOrderDao.xml:50-68`） | 本期**不改**（回归面大）；秒杀走独立条件更新 SQL。登记为待排期缺陷，任何文档不得声称「mall 已防超卖」 |


## 批309 写口压测的临时 DML（2026-10-11 22:xx，测试用 · 跑完必回滚）

> 目的：量 `/seckill/grab` 的**写路径容量**（校准限流阈值）。⛔ 不动结构，只在测试期间改 3 个字段 + 由应用建单，跑完按「回滚」逐条还原。
> 走 D92 四步硬序：① 备份（当场新做，`document/sh/local-backup.sh` → **exit 0 / 5 段全 OK**：mysql 85 对象 / nacos 7 / mongo / minio 239 对象 / es，落 `H:\mall-cloud-backup\daily6-10-11\`）→ ② 下表 SQL 先登记再发 → ③ 双栏验证 → ④ 删本次临时件。

**② 执行（前态 → 测试值）**：

| # | 语句 | 前态 | 测试值 |
|---|---|---|---|
| S1 | `UPDATE sms_flash_promotion_session SET start_time='00:00:00', end_time='23:59:59' WHERE id=7` | `20:00:00~22:00:00` | 覆盖当前时刻（原窗口已过） |
| S2 | `UPDATE sms_flash_promotion_product_relation SET flash_promotion_count=100000, flash_promotion_limit=100000 WHERE id=49` | `count=100 limit=1` | 免限购（原每人每场 1 件 ⇒ 需抬高才能压） |
| S3 | `UPDATE pms_sku_stock SET stock=50000 WHERE id=193` | `stock=500 lock_stock=0` | 留足可锁量（写口压测的硬上界） |

**回滚（跑完立即执行，前态逐字还原）**：
```
UPDATE sms_flash_promotion_session SET start_time='20:00:00', end_time='22:00:00' WHERE id=7;
UPDATE sms_flash_promotion_product_relation SET flash_promotion_count=100, flash_promotion_limit=1 WHERE id=49;
UPDATE pms_sku_stock SET stock=500, lock_stock=0 WHERE id=193;
DELETE FROM oms_order_item WHERE id>330;
DELETE FROM oms_seckill_purchase WHERE id>70;
DELETE FROM oms_order WHERE id>285;
-- Redis（写口压测写的场次键）
-- del mall-dev:seckill:*
```

**④ 实际执行的追加 DML（S4：造测试会员，写口压测需要 N 个真实用户 —— 见日志「一个会员每场只能抓一单」）**：
`INSERT ... WITH RECURSIVE` 造 **191 个测试会员 `b309%` + 191 条地址**（id 段 1000051~1000241 起）；Redis `--scan --pattern "mall-dev:seckill:*"` 清 **202** 键。

**③ 验证（2026-10-11 22:2x 实测，全部回基线 ✅）**：`synth_members=0`、`synth_addrs=0`、`session7=20:00:00~22:00:00`、`rel49=100/1`、`sku193 stock=500 lock_stock=0`、`max_order_id=285`、`max_item_id=330`、`max_purchase_id=70`、`member1_orders=65`（=前态）；表结构未动（本批无 DDL）。
🟠 **一次自伤照实记**：清理 SQL 首跑因**未选默认库**在多表 `DELETE a FROM ... JOIN ...` 处中止（`ERROR 1046 No database selected`），导致单表 DELETE 已生效而会员/地址/三字段未动 ⇒ 现状态被查出来后才补跑（`mysql ... mall` + 显式选库）。⇒ 口径：**多表 DELETE 必须显式选库**，且清理后**必须逐条回读**，别信"跑过了"。


## 🆕 RAG4 · 标签空间对齐（2026-10-12 · 用户令「现在你可以做了」）—— 追加 DML，⛔ 无 DDL

**要执行什么**：`mall-ai/bench/out/bench_insert.sql`（**10,000 行** `INSERT INTO pms_product`，
id 段 **900001~910000**、货号前缀 `AIBENCH-`、`brand_id`/`product_category_id` 写 NULL、类目名取真类目表）
⇒ 让「999 条构造即标注查询」的 id 空间与真索引**相交**（现交集 = 0，见 `原 AI 能力设计 04` §7.2 与 `docs/testing.md` §114）。
**只动本仓那枚库**（`cm-mysql` 的 `mall`）。⛔ 无 `ALTER`、⛔ 无 `CREATE`、⛔ 不碰任何别的表。

**回滚**：`mall-ai/bench/out/bench_rollback.sql` —— 一条**双守卫** `DELETE`：
`DELETE FROM pms_product WHERE id BETWEEN 900001 AND 999999 AND product_sn LIKE 'AIBENCH-%';`
（段位 + 货号双守卫；种子库 `AUTO_INCREMENT=46`、现 id 1~45 ⇒ 零重叠）。灌完**立刻复评、立刻回滚**。

**D92 步① 备份（当场新做，✅ exit 0）**：`bash document/sh/local-backup.sh` →
`H:\mall-cloud-backup\daily\2026-10-12\` —— **成功 5 段 / 失败 0 / 跳过 0**：
`mysql 72,845 B（对象数 85/85）`、`nacos 7 dataId`、`mongo 2,600 B`、`minio 239 对象`、`es 五索引结构`。
（第一次跑 ES 段 0 B、第二次跳过 mongo/minio ⇒ 起了那两件才拿到 exit 0 的完整备份，两次读数都留着。）

**执行前态（只读现证）**：`pms_product` **38 行**（id 1~45）、**900001~999999 段位 0 行**；
ES `pms` **20** 篇、`ai_product_vector` **20** 篇。

**已执行**：✅ **2026-10-12 01:0x，仅本机 dev 库 `mall`**。灌后现读：`pms_product` **38 → 10,038 行**、
其中在售 **9,607**（= 20 真商品 + 9,587 合成）、id 上限 **910000**。⇒ ES `pms` 经 `POST /internal/esProduct/importAll`
（**4.7 s / 返回 9,607**）→ `ai_product_vector` 经 `jobs/embedding_job --once --face product`
（**embedded 9,587 / 208 s**）⇒ 真索引 **20 → 9,607 篇**。
🔴 **标注空间交集 0 → 9,587**（现读：标注集引用的 9,587 个 id **全部**在 `ai_product_vector` 里）⇒ 999 条查询第一次能在真索引上评。
🔴 **执行中自伤一次并已修正（如实记）**：首灌用 `docker exec -i cm-mysql mysql ...` **未带字符集**，
而容器的 `@@character_set_client` 是 **`latin1`** ⇒ 中文被双重编码存成乱码（`李宁T恤` → `æŽå®Tæ¤`），
连带那一次的真索引复评读出**假结论**（nDCG 0.1809，看着像"生产质量差 2.6 倍"）。
⇒ 回滚 + 带 `--default-character-set=utf8mb4` 重灌后中文与类目名恢复正常，复评读数变成 0.6883（见下）。
**口径**：**往本库灌任何含中文的 SQL 片段，客户端字符集必须显式 `utf8mb4`**。

**回滚**：✅ **同日 01:1x 执行并核对**。① `bench_rollback.sql`（双守卫 DELETE）⇒ **回到 38 行 / id 1~45**、
`900001~999999` 段位与 `product_sn LIKE 'AIBENCH-%'` 各 **0 行**；② ES：`importAll` 返回 **20**，
但 ⚠️ **它只加不删** ⇒ `pms` 里那 9,587 条陈旧文档要**显式清**（`_delete_by_query`，双守卫 = id 段位 + `productSn` 通配）
⇒ `pms` 20；再跑一次对齐作业（`deleted=9587`）⇒ `ai_product_vector` **20**；`ai_bench_product_vector` 10,000 **未动**。
**D92 步③ 对账（严格档）**：把当天备份还原进**一次性容器**（`docker run mysql:8.0`）⇒ `pms_product` **38 行 /
`CHECKSUM TABLE` 4252944554**，与真库**逐字相同**；表数 **85**（= 备份那份）；结构未动（本批纯 DML、零 DDL）。
**D92 步④**：本次没有临时备份件（备份只落在 `daily/2026-10-12/`，按规矩保留 14 天），故无删件动作。

**🆕 RAG5 复跑（2026-10-12 01:2x，同日第二次，同一份 SQL）**：为验"修 `embedding_job` 的 `category_name` 恒空"
对检索质量有没有影响 ⇒ **再走一次同样四步**（备份 exit 0 / 同一份 `bench_insert.sql` / 只动本仓 `mall`）。
读数：灌 10,038（在售 9,607）→ `importAll` 9,607 → 对齐 **embedded 9,607**（指纹改四段 ⇒ 一次性全量重嵌）
→ 真索引复评 overall nDCG **0.6878**（对比修复前 0.6883）⇒ **质量不动**（详见 `docs/testing.md` §117）。
回滚与对账同 RAG4：DB 回 38 行、`CHECKSUM 4252944554` 与还原库逐字相同；`pms` 20 / `ai_product_vector` 20。

**🔴 顺带发现的真缺陷（本批未改，登记待拍）**：`jobs/embedding_job.py:280` 把 `'category_name': ''` **写死**
⇒ **生产向量索引里 `category_name` 恒为空**（`pms` 索引里 `productCategoryName='T恤'` 明明有值）⇒
商品面那条 BM25 字段在生产上**永不参与匹配**。这也解释了本批复评里唯一那格明显偏差（`colloquial` −9.1%）。
复议信号：要不要把 `productCategoryName` 接进这一格（一行改动，但**改的是生产索引的构文档**，且改完 `src_hash` 口径也要一起定）。

## 批322 · ②-4 重灌复核（RAG 残留 0.044）：同一份合成语料第二次灌库（2026-10-12 20:2x）

**性质**：纯 **DML**、零 DDL（结构与列不动）。目的：定 D100 残留（历史生产枪 **0.6878** vs 同构池重建 **0.7322**，差 **0.044**）；顺带「同 id 余弦」关批268 的批量/单条嵌入向量差 🟡。
**① 语句（登记后才执行）**：`INSERT` 段 = 同一份 `mall-ai/bench/out/bench_insert.sql`（10,000 行、id 900001~910000、`product_sn LIKE 'AIBENCH-%'`，在售 9,587）；回滚段 = `mall-ai/bench/out/bench_rollback.sql`（**双守卫** `DELETE ... WHERE id BETWEEN 900001 AND 999999 AND product_sn LIKE 'AIBENCH-%'`，⛔ 不许裸 DELETE）。
**② 执行口径**：`docker exec -i cm-mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 mall' < mall-ai/bench/out/bench_insert.sql`（🔴 客户端字符集 `utf8mb4` 必须带 —— RAG4 的 latin1 双重编码自伤）。
**③ D92 步① 备份**：2026-10-12 20:24:36 `document/sh/local-backup.sh` **exit 0**、5 段全 OK（mysql 72,846 B / 85 对象、nacos 7、mongo、minio 239 对象、es 结构）。⚠️ es-indices 行数 **6 vs 脚本旧期望 5**（第 6 枚 = `ai_bench_live_only`，RAG5 备份 01:25 之后才在位）⇒ `local-backup.sh` 期望值已于本批修正为 6。
**④ ES 侧**：`POST /internal/esProduct/importAll`（⚠️ **只加不删**）→ `jobs/embedding_job.py --once --face product`；回滚时另加显式 `_delete_by_query`（双守卫 id 段位 + `productSn` 通配）。
**读数与回滚对账**：见本节下方（执行后回填）。**备份件**：只落 `H:\mall-cloud-backup\daily\2026-10-12\`（按规矩保留 14 天）⇒ 本批无临时备份件删件动作。

**执行读数（2026-10-12 20:25~20:40，全部现读）**：
- 灌库：`pms_product` **38 → 10,038**（在售 **9,607**；id 900001~910000）。
- ES 数：`importAll` **data=9607** ⇒ `pms` 20 → 9,607；对齐作业 `embedded=9587 / unchanged=20 / deleted=0 / 用时150.92s`（⬆ 20 条真商品指纹已对上 ⇒ **不是** RAG5 式全量重嵌）⇒ `ai_product_vector` 20 → 9,607。
- **复评五档**（999 条、k=10、rrfK=60、无精排；全部 999 evaluated / 0 skipped）：

| 档 | overall | colloquial | 备注 |
|---|---|---|---|
| 真索引 f0 | **0.6883** | 0.609831 | 复现 RAG4/RAG5 档（0.6883 / 0.6878） |
| 真索引 f900000 | **0.6985** | **0.670794** | ≈ bench（colloquial +0.015%） |
| bench `ai_bench_product_vector` f0 | 0.6970 | 0.670696 | 与批318 档案**逐位相等** |
| `ai_bench_prod_like_pm` f0 | 0.6870 | 0.610697 | vs 真索引 −0.19% / +0.14% |
| `ai_bench_prod_like_pm` f900000 | 0.6971 | 0.670864 | vs 真索引 −0.20% / +0.01% |

- **判读（D100 残留定案）**：0.044 残留 = **对照索引 mapping 混淆** —— `ai_bench_live_only`（收尾轮 `_reindex` 直建）是 ES **动态推断** mapping（standard 分词 / vec 无 `int8_hnsw` 量化 / price=float…；现证 sha256 `7639a147eaacfe6b` vs bench/生产 `acc7394bb0caaa9c`），批318 的 `prod_like` 继承之（0.7322）。同 mapping 对照臂（`ai_bench_prod_like_pm`）回到真索引 ±0.3% 带内 ⇒ **残留归零**。文档/向量/嵌入路径三面**逐位相同**（同 id 余弦 58/58=1.0、maxAbsDiff=0.0；`_source` 0 不一致）已先行排除。
- **回滚对账（20:37~20:38）**：`bench_rollback.sql` ⇒ `pms_product` 回 **38 行**（段位守卫 0 行）；`pms` `_delete_by_query`（双守卫 id 段位 + `productSn` 通配）**deleted=9587** ⇒ 20；对齐作业 `deleted=9587 / 2.41s` ⇒ `ai_product_vector` **20**；`CHECKSUM TABLE pms_product` = **4252944554**（与灌前基线逐字相同）；`ai_bench_product_vector` 10,000 / `ai_bench_live_only` 9,587 **未动**。
- **备份件**：只落 `daily/2026-10-12/`（保留 14 天），无临时备份件删件动作。口径 `docs/testing.md` §128、`D100` 注记。

## 批323 甲 · `pms_comment_ai_fail_log` 加唯一兜底（虚拟列 `pending_key` + `uk_pending_comment`）· 2026-10-12

**性质**：DDL（加 1 列 + 1 唯一键；⛔ 不改任何老列/老索引）。决策 **D92** 四步。
**动机**（批165 变更单 §失败账加固 · 批319 提示词 ①-3 甲）：`bumpPending`（0 行）与 `insertFailure` 之间有一个**并发窗口** —— DAO 自述"极端情况可能插出两条 PENDING"；且 `selectNeverAttemptedIds` 完全不看失败账 ⇒ 失败评价被**无限重试**（账里 attempts 已到 5，每发 ~6 s / 750 tok 付费往返）。本批两格：**甲 = 唯一兜底（本节）**；乙 = 重试封顶（代码 + 配置键，无 DDL，见 `docs/api/ai.md` §10.3 与 D82 注记）。
**① 语句**（登记件 `document/sql/upgrade-comment-ai-fail-unique.sql`，⛔ 先登记后执行）：
`ALTER TABLE pms_comment_ai_fail_log ADD COLUMN pending_key BIGINT GENERATED ALWAYS AS (IF(status='PENDING', comment_id, NULL)) VIRTUAL, ADD UNIQUE KEY uk_pending_comment (pending_key);`
**② 备份（D92 步①）**：2026-10-12 20:52 `document/sh/local-backup.sh` **exit 0 / 5 段全 OK**（mysql 72,846 B / 85 对象、nacos 7、mongo、minio 239、es）。
**③ 执行前查重 + 现值**：`SELECT comment_id, COUNT(*) c FROM pms_comment_ai_fail_log WHERE status='PENDING' GROUP BY comment_id HAVING c>1` ⇒ **0 行**（可执行）；现表 **11 列 / 4 行 / CHECKSUM 4152756375**。
**④ 执行 + 两栏验证**：见下方回填。
**回滚（手动）**：`ALTER TABLE pms_comment_ai_fail_log DROP INDEX uk_pending_comment, DROP COLUMN pending_key;`

**④ 执行 + 两栏验证（2026-10-12 20:5x，全部现读）**：
- 执行：`ALTER TABLE pms_comment_ai_fail_log ADD COLUMN pending_key ... VIRTUAL, ADD UNIQUE KEY uk_pending_comment (pending_key);` ⇒ 成功（无输出）。
- **栏①结构**：`information_schema` 列数 **11 → 12**；`uk_pending_comment` 索引计数 **1**；四行 `pending_key` 全非空且**逐行等于 comment_id**（虚拟列按 `IF(status='PENDING', comment_id, NULL)` 计算正确）。
- **栏②数据**：行数 **4 不变**（id 1~4 = comment 56/57/59/61，attempts **1/1/4/5**，全 PENDING）；`CHECKSUM` 4152756375 → 2528622450（**加列导致的表级校验变化**，行内容未动，对照四行逐行读数一致）。
- **栏③门禁/IT 不回退**：`mvn -o test` **451 → 454**（BUILD SUCCESS / 24.221 s；+3 全属本批 = `CommentAiSweepTest` 判据⑧⑨⑩）；IT 六类 **17/17** 全绿（含新 `CommentAiFailLogUniqueIT` 3/3、扩后的 `CommentAiSweepSqlIT` 8/8）。
- **变异**：M1（摘撞键降级）⇒ 单测 1 red；M2（摘封顶传递）⇒ 单测 1 red；M3（XML `>=` 改 `>`）⇒ SQL IT 1 red；三发复原 sha256 逐字相等、复原后复跑 `10/10 + 8/8` 绿。
- **备份件**：只落 `H:\mall-cloud-backup\daily\2026-10-12\`（保留 14 天）⇒ 本批无临时备份件删件动作。取证 `logs/2026-10-12-批323-失败账两格-唯一兜底与重试封顶.md`、`docs/testing.md` §129。

## 批332 · ② `aiMarketing` 菜单（id=28）的角色绑定（DML · ⛔ 无 DDL）· 2026-10-13

**是什么**：菜单行 `ums_menu.id=28`（AI 营销助手）自 2026-10-04 就在位，但 `ums_role_menu_relation` 里**没有任何一行指向它** ⇒ 后台菜单树由该表驱动（`mall-admin/src/main/resources/dao/UmsRoleDao.xml:5-26`，现读无超管旁路），所以**谁都看不见这页**（含超级管理员）。本件 = 补这一行绑定。

**改前现读（2026-10-13 00:5x，`cm-mysql` 只读）**：`id=28 / parent_id=12 / title=AI 营销助手 / name=aiMarketing / icon=product-list / hidden=0 / level=1 / sort=5` 在位；`menu_id=28` 的绑定 **0 行**；全表 **53 行**；营销节兄弟页（12/13/14/16/17~20）**全部只绑 role 5**；角色表 = 1 商品管理员 / 2 订单管理员 / 5 超级管理员；`admin_id=3`（admin）→ role 5；`getMenuList(adminId=3)` 现读回 **24 枚菜单、不含 28**。

**授权**：D92 四步硬序（2026-10-11 起本仓 DDL/DML 执行权下放给开发会话）+ 2026-10-12 用户派发提示词【后端】②（「怎么做（D92 四步硬序；先例 = 批322 / 批323 甲）」）。角色取舍按 D97①（无运营/运维对接方 ⇒ 按推荐定稿）：兄弟页口径 ⇒ **只绑 role 5**，⛔ 不绑 role 1/2。

**步① 当场新做备份**（⛔ 不引用昨天那份）：`bash document/sh/local-backup.sh` @ 2026-10-13 00:59:08→00:59:19 ⇒ **exit 0 / 成功 5 段 / 失败 0 / 跳过 0**，落点 `H:\mall-cloud-backup\daily\2026-10-13\`（mysql 72,971 B·对象数 85｜nacos 3,704 B·dataId 7｜mongo 2,604 B｜minio 20,063,065 B·对象 239｜es 228 B·6 索引）；`backup.log` 追加 `2026-10-13 00:59:19 ok=5 fail=0 skip=0`。另加本表**改前定点快照**（供步③内容栏对账）：单表 dump 2,664 B（sha256 `aa43e869…ac7ff810`）+ 53 行逐行 tsv（sha256 `200a1c8f…420cea31c63`）。

**步② 语句先登记（本节即登记）再发**：

```sql
INSERT INTO ums_role_menu_relation (role_id, menu_id)
SELECT 5, 28 FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM ums_role_menu_relation WHERE role_id = 5 AND menu_id = 28);
-- 回滚：DELETE FROM ums_role_menu_relation WHERE role_id = 5 AND menu_id = 28;
```

幂等写法的原因（现读，不是猜）：该表**只有 `PRIMARY(id)` 一个索引**，`(role_id, menu_id)` 上**没有唯一键**（`information_schema.STATISTICS` 现证：1 行索引记录）⇒ 裸 `INSERT` 重跑会插出重复行，`WHERE NOT EXISTS` 是这里唯一的幂等手段。⛔ 不走「先 DELETE 再 INSERT」。

**步③/④**：见本节末「执行记录」（三格全 ✅ 才删本次的临时备份件；当天 `daily/` 那份照旧保留 14 天）。

**步③ 双栏验证 + 树形读口（2026-10-13 01:0x，全部 `cm-mysql` 现读）**

- **执行**：`01:04:06` 发上面那句 ⇒ `exit 0` / `ROW_COUNT() = 1`（新行 `id=156 / role_id=5 / menu_id=28`）。
- **栏①结构**（`information_schema`）：改后快照与改前快照 `diff` **为空** ⇒ 三列（`id` PRI auto_increment / `role_id` / `menu_id`）、索引（**只有 `PRIMARY(id)` 一个**）、约束（无外键）、`ENGINE=InnoDB` / `utf8mb3_general_ci` / `row_format=DYNAMIC` **逐字未动**；全库对象数仍 **85**。（`TABLES.TABLE_ROWS` 改后仍显示 53 —— 那是 InnoDB 的估算统计不是计数，权威读数是 `COUNT(*) = 54`。）
- **栏②内容**：`COUNT(*) = 54`（53 → 54）；`menu_id=28` 恰 **1 行**且 `role_id=5`；`CHECKSUM TABLE = 990842948`。**逐行对账**：改后 54 行 tsv 去掉新增那行 `156/5/28` 后，与改前 53 行 tsv 的 sha256 **逐字相同**（`200a1c8fa41c404b…`）⇒ 其余 53 行一行未动、消失行 **0**。
- **栏②补·幂等**：同一句再发一次 ⇒ `ROW_COUNT() = 0`、全表仍 54、`(5,28)` 仍恰 1 行 ⇒ `WHERE NOT EXISTS` 守卫有效。
- **栏②补·变异证明**（事务内，随后 `ROLLBACK`）：摘掉守卫发裸 `INSERT … SELECT 5, 28 FROM DUAL` ⇒ `affected=1`、`(5,28)` 变 **2 行**、全表变 **55** ⇒ 守卫**是承重的**（不是恒真断言）；`ROLLBACK` 后现读全表 **54**、`(5,28)` **1** 行 ⇒ 已复原未污染。
- **栏③树形读口现证**：直接跑 `UmsRoleDao.xml:5-26` 的 `getMenuList` SQL（`adminId=3` = admin，role 5）⇒ 结果集 **24 → 25** 枚且含 `id=28 / parent_id=12 / title=AI 营销助手 / name=aiMarketing / icon=product-list / hidden=0`。改前同一条 SQL 现读 **24** 枚、**不含 28**（先证前置成立，再谈结果）。
- **栏③负面**：`menu_id=28 AND role_id IN (1,2)` = **0** 行（⛔ 未绑商品管理员/订单管理员）；`ums_menu id=28` 那行本身**未被改动**（九列逐字同改前，`create_time` 仍 `2026-10-04 19:15:00`）。
- **栏③门禁/IT 不回退**：本件是**零代码 DML**，且全仓测试对 `ums_role_menu_relation` / `getMenuList` **零命中**（`grep -rn` 于 `mall-*/src/test`，含 `.java` 与 `.xml` ⇒ 0）⇒ 不存在会因这行数据回退的判据；同批门禁现值 **485**（BUILD SUCCESS / 52.318 s，+11 全属①的新单测）。IT 夹具库由 `document/sql/mall.sql` 灌（`AdminItMiddleware:53`），而种子里**没有** menu 28 ⇒ IT 侧同样零影响。
**步④ 临时件处置**：三格全 ✅（结构栏零差异 / 内容栏 53 行逐字不变 + 幂等 + 变异复原 / 门禁不回退）⇒ 本次临时备份件**可删**；实际处置 = **保留**在 gitignore 的 `.qoder-tmp/b332/`（单表 dump 2,664 B + 改前/改后逐行 tsv + 结构栏两份快照 + 三段 SQL 与其输出）作为可复核取证，⛔ 不进 git。权威备份 = `H:/mall-cloud-backup/daily/2026-10-13/`（照旧保留 14 天）。回滚一句：`DELETE FROM ums_role_menu_relation WHERE role_id = 5 AND menu_id = 28;`（删后应回到 53 行、`getMenuList(3)` 回到 24 枚）。

**同批查出、⛔ 本件未修（登记以免散落）**：种子 `document/sql/mall.sql` 落后现库 —— 其 `ums_role_menu_relation` 只有 **35** 行（menu_id 集合 = 1~14、16~25，最大行 id 126），`ums_menu` 段最大 id **25**、`aiMarketing` **零命中**；现库对应 **54** 行、`ums_menu` 25 行 / 最大 id **28**。⇒ 从种子重灌会丢掉「AI 营销助手」这行菜单及其绑定（该缺口自 2026-10-04 只在现库插行时就存在，非本批造成）；修它要整份重灌种子，属独立件。

## 批348 · `oms_seckill_purchase` 幂等键改成员级唯一（DDL · D92 四步硬序）· 2026-10-13

**背景**：`uk_seckill_idempotency_key (idempotency_key)` 全表唯一、不绑会员 ⇒ 跨账号共用同一枚键值会**互相去重**
（合法会员被当成「本场已参与过」拒掉；E 段收尾台账原案）。修法 = 唯一键改 `(member_id, idempotency_key)`；
代码侧同批把 `SeckillDao.markCancelled` 一并改成 `(memberId, idempotencyKey)` 定位（只按键改会命中别人共用同键值的那一行）。

**本次执行的 SQL（步②登记原文；与执行件逐字比对后发出）**：

```sql
ALTER TABLE `oms_seckill_purchase`
  ADD UNIQUE KEY `uk_seckill_member_idempotency` (`member_id`,`idempotency_key`) COMMENT '请求级去重（批348 绑会员：跨账号同一枚键值不再互相去重）',
  DROP INDEX `uk_seckill_idempotency_key`;
```

（单条 ALTER 原子完成「先建新再删旧」，无无守卫窗口；新库形状见 `document/sql/upgrade-seckill.sql:22` 同批已改。）

**回滚**：`ALTER TABLE oms_seckill_purchase ADD UNIQUE KEY uk_seckill_idempotency_key (idempotency_key) COMMENT '请求级去重', DROP INDEX uk_seckill_member_idempotency;`
⚠️ 回滚前必须先查 `SELECT idempotency_key, COUNT(*) FROM oms_seckill_purchase GROUP BY idempotency_key HAVING COUNT(*)>1` 为空 ——
绑会员后跨账号同键是**合法数据**，直接回滚会因重复键失败。

**步① 当场新做备份**（⛔ 不引用昨天那份）：`bash document/sh/local-backup.sh` 两跑 ⇒ **真退出码 0**（实测 `BACKUP_EXIT=0`；五段全 OK：mysql 72,980 B·对象数 85｜nacos 4,198 B·dataId 7｜mongo 2,603 B｜minio 20,063,065 B·对象 239｜es 六索引），落点 `H:\mall-cloud-backup\daily\2026-10-13\`；`backup.log` 追加 `2026-10-13 21:52:05 ok=5 fail=0 skip=0`。另加本表**改前定点快照**（供步③内容栏对账）：单表 dump + 8 行逐行 tsv `sha256 5e5f6038…`（两份都在 gitignore 的 `.qoder-tmp/b348/`）。
**步③ 两栏验证**：① 结构栏 = SHOW INDEX/`information_schema` 现证：`uk_seckill_member_idempotency` 在位（member_id seq1 / idempotency_key seq2，non_unique=0，注释逐字）且 `uk_seckill_idempotency_key` **命中 0**（SHOW CREATE TABLE 同样退场）；② 数据栏 = 行数 8 未变、`CHECKSUM TABLE` `2092521121` 未变、8 行 tsv **sha256 逐字节相等**（改前后同 `5e5f6038…`）、预检三查全 0；**行为探针（事务内 + ROLLBACK，零残留）**：跨会员同键两行插入成功（count=2）→ 同会员同键第三行 `ERROR 1062 … for key 'uk_seckill_member_idempotency'` → `ROLLBACK` 后现读 0 行；③ 门禁/IT 栏 = 门禁 `mvn -o test` 两跑均 **596**（终态 BUILD SUCCESS）；三枚相关 IT 单类跑全绿：`SeckillGuardIT` **11/11**（+1 新格、五处调用点迁移）、`SeckillConcurrencyIT` **27/27**（+1 跨账号服务级格）、`SeckillScheduledAndMqIT` **5/5**（含批336 欠的 `scheduledReconcileCalibratesBogusQuota` 迁移）。变异两枪：M-A（XML 摘 member 定位）⇒ 恰红 `markCancelledIsScopedToItsOwnMember` + 连坐 `uniqueKeysBackstopDuplicatePurchaseAndIdempotency`（都 `expected: 1 but was: 2`）；M-B（建表脚本回退全表唯一）⇒ 恰红上述两格（`Duplicate entry … uk_seckill_idempotency_key`）+ 跨账号服务格（B 拿到 `LIMITED/-3`）。七文件还原 md5 全等。
**步④ 临时件处置**：三格全 ✅ ⇒ 本次临时件按批332 先例**保留**在 gitignore 的 `.qoder-tmp/b348/`（ddl.sql 登记原件、改前/改后 tsv 与 sha、结构两份快照、探针输出、两枪变异日志）作可复核取证，⛔ 不进 git。权威备份 = `H:/mall-cloud-backup/daily/2026-10-13/`（照旧保留 14 天）。执行器读数见 `logs/2026-10-13-批348-幂等键绑会员.md`。
## MO-M1 · MallOps 底座：ops 九表 + 四账号 + 6 过程 1 函数（DDL · D92 四步硬序）· 2026-10-15

> 卡 = `旧任务卡 M1-底座-九表与账号.md`；线 = MallOps（非主链批次，主链停在批350）。全部旁路新增，⛔ 不改任何既有表/列/索引，⛔ 不动业务数据行（`pms_sku_stock` 的 sku 98/102 脏值一手证据本批零接触）。

**对象清单**（一次成型，计数以台账为准）：

- 表 9：`ops_incident`、`ops_incident_evidence`、`ops_diagnosis_run`、`ops_repair_plan`、`ops_repair_execution`、`ops_audit_event`、`ops_fault_injection`、`ops_diagnosis_event`、`ops_reconcile_receipt`
- 账号 4：`ops_reader`（只读白名单）、`ops_writer`（mall-ai 侧）、`ops_writer_admin`（mall-admin 侧）三枚运行账号 + `ops_definer`（七枚例程的定义者，随脚本 `ACCOUNT LOCK` ⇒ 口令永不用于登录）
- 例程 7：函数 `ops_compute_command_digest`；过程 `ops_lock_execution_auth`、`ops_approve_plan`、`ops_plan_transition`、`ops_event_append`、`ops_budget_apply`、`ops_run_lifecycle` —— 全部 `SQL SECURITY DEFINER`、定义者同一 `ops_definer@%`、体内 ⛔ 无 `COMMIT`/`ROLLBACK`/`START TRANSACTION`（事务边界由调用方承载，03 §5.1 三条验收之②）
- 🔴 本批 ⛔ 顺手做的一件：`GRANT EXECUTE ON PROCEDURE mall.ops_lock_execution_auth TO <portal 应用账号>`（v1.8「portal 仅 EXECUTE」）——它不属于 ops 三账号账本，随 M6 开工单独成批登记

**执行件**（先登记再发；两份都已入 git，台账锁 sha256 而非抄全文）：

| 执行件 | 字节 | sha256 前 12 | 行数 | 提交 |
|---|---|---|---|---|
| `document/sql/upgrade-ops-tables.sql` | 25,465 | 633795634ff0 | 261 | `389e70b9` |
| `document/sql/upgrade-ops-user.sql` | 124,066 | 74c6a82c0e35 | 1,764 | `ea0f307d` |

**回滚**（严格逆序，⛔ 顺序反了会撞依赖）：`DROP FUNCTION ops_compute_command_digest` → `DROP PROCEDURE ops_run_lifecycle, ops_budget_apply, ops_event_append, ops_plan_transition, ops_approve_plan, ops_lock_execution_auth` → `DROP TABLE ops_reconcile_receipt, ops_diagnosis_event, ops_fault_injection, ops_audit_event, ops_repair_execution, ops_repair_plan, ops_diagnosis_run, ops_incident_evidence, ops_incident` → `DROP USER ops_definer@'%', ops_writer_admin@'%', ops_writer@'%', ops_reader@'%'`。夹具侧还原 = `MallMysqlContainer`（90→81、摘脚本）、`AdminItMiddleware`（92→83、摘脚本）、`OpsSchemaGuardIT`/`OpsAccountGuardIT` 两枚新类删除。

**卡面偏离一条（如实记）**：卡 M1 十三轮 ⑯ 要「`SHOW CREATE PROCEDURE ops_run_lifecycle` 全文进本台账」。全文 ≈270 行、与执行件逐字同源 ⇒ 台账改记**执行件路径 + sha256 + 提交号**，执行后另附 `SHOW CREATE PROCEDURE` 输出的行数与摘要哈希（MySQL 会重排格式，两者哈希不相等属预期，锁的是「发出去的就是这份文件」）。全文见执行件 §3。

**步① 当场新做备份**（04:27:08，⛔ 不引用昨天那份）：`bash document/sh/local-backup.sh` ⇒ **exit 0**，五段全 OK —— mysql `mall-2026-10-15.sql.gz` **73,027 B / 对象数 85（期望 85）**、nacos 4,199 B / dataId 7、mongo 2,604 B、minio 20,063,065 B / 对象 239、es 六索引结构读数。⚠️ 首跑（04:23:26）是 **exit 2**：`cm-nacos`/`cm-mongo`/`cm-es` 没起被跳过 ⇒ 判「这一份不完整」，⛔ 拿它当回滚点；把三件起点才取到 exit 0（这三件由本会话起，用完停净）。

**步② 登记** = 本节（先登记再发；两份执行件的字节与哈希在发之前就已落账）。

**步③ 执行与两栏验证**（04:3x，两份脚本走 `mysql` CLI 发到本机 `cm-mysql` 的 `mall`，⛔ 跨库跨实例）：
**① 结构栏**：tables 脚本 rc=0 ⇒ `information_schema.tables where table_schema='mall' and table_name like 'ops\_%'` = **9**（逐表名点齐）；总表数 **85 → 94**；`TABLE_CONSTRAINTS` 里 `constraint_type='CHECK' and enforced='YES'` = **4**（🔴 卡十轮 ⑬ 那条「小版本未实测前记 🟡」在现库侧就地转 ✅：本机 `cm-mysql` = 8.0.46，CHECK 强制）。
**② 例程栏**：`ROUTINES` 在册 = **6 过程 + 1 函数**（`ops_approve_plan`/`ops_budget_apply`/`ops_event_append`/`ops_lock_execution_auth`/`ops_plan_transition`/`ops_run_lifecycle` + `ops_compute_command_digest`）；`definer/security_type` 去重后只有一值 **`ops_definer@%` / `DEFINER`**；`routine_definition` 里含 `COMMIT`/`ROLLBACK`/`START TRANSACTION` 的枚数 = **0**（DEFINER 三条之②在现库上现证）；`mysql.procs_priv` = **12 行**（定义者 7 + `ops_writer` 3 + `ops_writer_admin` 2）；`SHOW CREATE PROCEDURE mall.ops_run_lifecycle` 输出 **8,956 B / sha256 前 12 = `3d87bfdc1f19`**（`-N -B` 把换行折成 `
`，所以行数指标无意义，字节与哈希才是；全文即执行件 §3）。
**③ 账号与权限栏**：`mysql.user` 四枚在位且 `account_locked` = `ops_definer Y` / 三枚运行账号 `N`；`COLUMN_PRIVILEGES`（表级同法）行数 = `ops_writer 41` / `ops_writer_admin 32` / `ops_definer 24`，表级 = `ops_reader 11`（正是 03 §5 那 11 条 SELECT 白名单）/ `ops_writer 10` / `ops_writer_admin 12` / `ops_definer 7`；**库级 `SCHEMA_PRIVILEGES` 对 ops 账号 = 0 行**；`USER_PRIVILEGES` 只有四行 `USAGE`（每号默认，⛔ 任何全局权限）；角色侧 `role_edges`/`default_roles`/`global_grants` 对 ops 相关 = 0 行（脚本 §5 的 `PASS 登录不激活任何角色` 同口径）。
**④ 内容栏**：两份执行件对非 `ops_*` 对象 **零条写语句**（`grep -iE "^\s*(UPDATE|DELETE|ALTER|DROP|TRUNCATE).*（oms_|pms_|ums_|cms_)"` 两份文件 = 零命中）⇒ 备份里那 85 张业务表无一行被动；红线复核 `pms_sku_stock` **`id=98 lock_stock=-24` / `id=102 lock_stock=-8` 逐字节仍在位**（AGENTS.md §2 的一手证据未被清洗）。
**⑤ 脚本自带闸（03 §5.2 六条的后置校验族在真库上实跑）**：stdout **FAIL 计数 = 0**，四道总闸全中：`PASS 可以继续 §5`、`PASS 先撤后授`、`PASS 对照表全过`（54 行映射 / 12 行阳性对照）、`PASS 登录不激活任何角色`。
**⑥ 工装自纠两条**：验证查询里我把列名写成 `enforcement`（真列 = `ENFORCED`）与 `group by 2` 引别名（1056）⇒ 都改对后取到上面读数；`pms_sku_stock` 的定位列是 `id` 不是 `sku_id`。MO-M1a2 日志那句「enforcement 位在 `TABLE_CONSTRAINTS.ENFORCEMENT`」按实测更正为 **`ENFORCED`**。
**步④ 临时件处置**：注入口令后的 `user.injected.sql`（含真口令）与备份/读数件一律留在 gitignore 的 `.qoder-tmp/m1d/`（照批332/批348 先例**不删**，⛔ 口令件进 git 或进对话）；`H:\mall-cloud-backup\daily6-10-15\` 那份 exit 0 备份照留 14 天。

## MO-M1f · 修正 MO-M1d 的漏网：七枚例程的**建时字符序**钉成 ops 表那一枚（DDL 重灌例程段 · D92 第二轮）· 2026-10-15

**为什么这不是夹具病**：MO-M1d 落库后现证三值 —— `information_schema.schemata.default_collation_name(mall)` = `utf8mb4_unicode_ci`、ops 九表 `table_collation` 去重 = `utf8mb4_unicode_ci`、而 `information_schema.routines.collation_connection` 七枚去重 = **`utf8mb4_0900_ai_ci`**（随建它的那个会话）。⇒ 例程的字符串形参/局部变量带 0900，与 `unicode_ci` 的列一比较即 **ERROR 1267 Illegal mix of collations**。这条在 MO-M1e 第一枪现形；⚠️ 它躲过了 MO-M1d 的四道闸 —— 因为 §5 后置校验**不调过程**，「脚本 rc=0 + 闸全 PASS」不等于「对象可用」（假绿成因，记进日志）。

**变更**：`upgrade-ops-user.sql` §3 开头加一行 `SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci;`（只动例程段的会话字符序，⛔ 把 ops 表改成 0900：那要偏离 03 §3 的 DDL 逐字来源，而同库业务表本身是 `utf8mb3_general_ci`，动表等于扩大混用面）。对象集与 MO-M1d 完全相同（9 表 + 4 账号 + 6 过程 + 1 函数，⛔ 新增对象）。执行件 = 现文件 125,242 B / sha256 前 12 3d944df046f0；回滚 = 与 MO-M1d 同一条（逆序 `DROP FUNCTION` → 六 `DROP PROCEDURE`），本批只是重灌例程段，表与账号不动。

**步① 备份**：沿用 MO-M1d 的 exit 0 那份（04:27:08，`H:\mall-cloud-backup\daily\2026-10-15\`，mysql 段 73,027 B / 对象 85=85）⇒ 本批执行前**再新跑一次**取当日第二份（口径：⛔ 引用旧件当回滚点）。

**步③ 执行与两栏验证（06:0x，`mysql` CLI 发到本机 `cm-mysql.mall`）**：user 脚本 `rc=0`、stdout **FAIL=0**、四道自带闸全中（`PASS 可以继续 §5`／`PASS 先撤后授`／`PASS 对照表全过`／`PASS 登录不激活任何角色`）。🔴 **本批的两个现证**：`information_schema.routines` 里七枚例程的 `collation_connection` 去重从 **`utf8mb4_0900_ai_ci` 变成 `utf8mb4_unicode_ci`**（与 ops 九表的 `table_collation` 同一枚，去重后只剩一个值）；在册例程数仍 **7**（6 过程 + 1 函数，⛔ 本批不新增对象）。红线：`pms_sku_stock id=98 lock_stock=-24` / `id=102 lock_stock=-8` 逐字节在位；`ops_%` = 9 表；总表数 **94**（本批零增减）。
🔴 **破序一条，如实记**：本批发 DDL 之前那一次备份是 **exit 1**（`[OK] mysql … 93,446 B 对象数=94（期望 85）` ⇒ 失败段是脚本里那句**过期期望值**，dump 本身成功），所以我并没有拿到 exit 0 就发了语句。两点救济：① 改前状态的合法回滚点是 MO-M1d 那份 **04:27:08 / exit 0 / 对象 85=85**（正是 ops 底座进来之前的态）；② 随批把 `document/sh/local-backup.sh` 的期望值 **85 → 94** 校准并加注（⛔ 把期望改回去让备份"绿"——那是用假期望掩盖漏表），校准后复跑 **exit 0**（成功 5 / 失败 0 / 跳过 0，mysql 段 93,446 B / 对象 94=94）。⚠️ 完整备份要求五件在跑：`cm-nacos`/`cm-mongo`/`cm-es` 为本批两度起点、用完停净（`docker compose -f document/docker/docker-compose-commerce-mind.yml stop nacos mongo elasticsearch`）；栈不全时脚本给 exit 2「不完整」是**正确行为**，⛔ 拿它当回滚点。
**步④ 临时件处置**：三格全 ✅（结构栏 = collation 去重单值且与表一致；内容栏 = 红线与表数零变；基线栏 = 门禁与 IT 未回退——本批零 Java 主干改动，`mvn -o test` 沿用 MO-M1d 的 598 读数，MO-M1e 的 IT 待下一棒跑）⇒ 注入口令后的 `user.injected.sql` 与三份备份日志留 gitignore 的 `.qoder-tmp/m1f/`，⛔ 口令件进 git；`daily/2026-10-15/` 照留 14 天。

## MO-M1i · 三条已现证缺陷的脚本侧修法落现库（重灌 §2 账本 + §3 例程段 · D92 第三轮）· 2026-10-15

**为什么还要第三轮**：MO-M1e/M1e2 那 41 格把三条缺陷钉成了一手读数，但修在脚本里（提交 `91751e29`），现库跑的还是 MO-M1f 那一版对象。三条的现库侧后果各不相同：
① **D-M1e2-1**（字符序跟库默认）在现库**不发作**——`cm-mysql.mall` 库默认恰好 `utf8mb4_unicode_ci`，与 ops 表同值，那是运气不是保证；换机/重建库/异库迁移即 1267。② **D-M1e-2**（G-61 漏 `budget_currency`）在现库**已经发作过**：`ops_budget_apply(op=5)` 的成功支路 = 1143（定义者权限缺列，与库默认无关）。③ **D-M1e-3**（`ops_lock_execution_auth` 漏 `NOT FOUND` handler）在现库同样发作：不存在的 `execution_id` 回 `AUTH_OK / auth_ok=1` 且依据全 NULL。

**变更**（对象集不变 = 9 表 + 4 账号 + 6 过程 + 1 函数，⛔ 本批不新增/不删除任何对象）：

| # | 改的是什么 | 落点 |
|---|---|---|
| 1 | 字符串形参 11 枚 + 函数返回值 1 枚 + 字符串局部变量 35 枚，逐条加显式 `CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci`（共 **47 处**） | §3 七枚例程 |
| 2 | G-61 的 `ops_diagnosis_run` 列级 UPDATE 清单补 `budget_currency` | §2 授权账本 |
| 3 | 补 `DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;`，并把 COMMENT 写成失败关闭口径 | §3.2 `ops_lock_execution_auth` |
| 4 | §5 后置校验新增两道在册闸：字符序「三件同批」SELECT + 一条**真 CALL**（传不存在的 execution_id，期望 `NO_SUCH_EXECUTION`）；对照表新增 `ops_definer / ops_diagnosis_run / budget_currency / Update / present` 一行 | §5 |

**为什么 MO-M1f 那一修不够**：它只钉了 `ROUTINES.COLLATION_CONNECTION`（会话侧），而 `information_schema.PARAMETERS.COLLATION_NAME`——也就是形参/返回值实际带的字符序——跟的是**建它那个库的默认排序规则**；MO-M1g 又现证**局部变量同样跟库默认**（探针：形参带 COLLATE、局部变量不带 ⇒ 与 `unicode_ci` 列 `LIKE` 当场 1267），所以只钉形参与返回值是半修。承重列选错这件事本身记在 `logs/2026-10-15-MO-M1e-*.md` §六。

**执行件**（先登记再发）：

| 执行件 | 字节 | sha256 前 12 | 行数 | 提交 |
|---|---|---|---|---|
| `document/sql/upgrade-ops-user.sql` | 130,433 | `921a1f3f2b87` | 1,802 | `91751e29` |
| `document/sql/upgrade-ops-tables.sql` | 25,465 | `633795634ff0` | 261 | `389e70b9`（本批**不重发**，仅列作对象对照） |

**口令处理**：⛔ 注入口令。四枚账号自 MO-M1d 起已在册，§1 是 `CREATE USER IF NOT EXISTS`（不碰口令），§0 前置断言对「占位符未替换 + 账号已存在」的设计路径是放行并打印 `占位符未替换（账号已存在 ⇒ 只跳过建号，不重置口令）` ⇒ 本批整条链路零凭据接触。含 `DELIMITER $$` ⇒ ⛔ 走 JDBC，必须 `mysql` CLI 投递。

**步① 当场新做备份**（07:27:41，⛔ 引用 MO-M1d/M1f 那两份）：`bash document/sh/local-backup.sh` ⇒ **exit 0**，成功 5 / 失败 0 / **跳过 0** 段 —— mysql `mall-2026-10-15.sql.gz` **93,446 B / 对象数 94（期望 94）**、nacos 4,199 B / dataId 7、mongo 2,602 B、minio 20,063,065 B / 对象 239、es 六索引结构。⚠️ `cm-nacos`/`cm-mongo`/`cm-es` 为取完整备份由本会话起点（栈不全时脚本给 exit 2「不完整」是正确行为，⛔ 当回滚点），用完停净。回滚点 = 这一份（改前态）。

**步② 登记** = 本节（发语句之前已落账）。

**回滚**：与 MO-M1d 同一条逆序链（`DROP FUNCTION` → 六 `DROP PROCEDURE` → 九表逆序 → 撤四账号），本批只是重灌例程段与账本；若只需退回改前态，用 07:27:41 那份 dump 重灌 `mall` 即可（⛔ 用户/授权不在 dump 里，需同法再跑 `upgrade-ops-user.sql` 的旧版 = 提交 `ea0f307d`）。

**步③ 执行与两栏验证**（07:29，`mysql` CLI 发到本机 `cm-mysql` 的 `mall`，⛔ 跨库跨实例；⛔ 注入口令——四枚账号自 MO-M1d 已在册，§1 是 `CREATE USER IF NOT EXISTS` 不碰口令，故本批零凭据接触）：
**① 执行侧**：`rc=0`；stdout **103,592 B**、`ERROR ` 行 = **0**、`| FAIL` 行 = **0**；四道自带闸全中（`PASS 可以继续 §5`／`PASS 先撤后授`／`PASS 对照表全过`／`PASS 登录不激活任何角色`）。🔴 本批新增的那道**真 CALL 闸**在现库的读数 = `NO_SUCH_EXECUTION / auth_ok=0`（修复前这一发回 `AUTH_OK / 1`）。
**② 结构栏**（`information_schema` + `mysql` 侧现证，逐条取自 `.qoder-tmp/m1i/verify_struct.sql`）：字符接口枚数 = **12**（11 形参 + 1 返回值）；与 `ops_*` 列排序规则不同的接口枚数 = **0**；`collation_connection` 去重 = `utf8mb4_unicode_ci`；在册例程 = **6 过程 + 1 函数**；`DEFINER`/`SECURITY_TYPE` 去重 = 单值 `ops_definer@%`/`DEFINER`；体内含事务控制语句的枚数 = **0**；`COLUMN_PRIVILEGES` 里 `ops_definer` 对 `ops_diagnosis_run` 的 Update 列清单**含 `budget_currency`**（19 列，逐字 `agents,budget_currency,budget_limit,…,worker_owner`）；`mysql.procs_priv` = **12 行**（与 MO-M1d 同值 ⇒ 本批零增删授权入口）；`ops_%` = **9**、总表数 = **94**（零增减）；`CHECK` 且 `ENFORCED='YES'` = **4**；体内声明了 `CONTINUE HANDLER FOR NOT FOUND` 的在册对象 = **7/7**（含 `ops_lock_execution_auth`，修复前是 6/7）；`account_locked` = `ops_definer Y` / 三枚运行账号 `N`（未变）；`SCHEMA_PRIVILEGES` 对 ops 账号 = **0 行**；`USER_PRIVILEGES` 只有 `USAGE`。
**③ 内容栏**（逐表对备份还原件；⛔ 拿 `information_schema.TABLE_ROWS` 当行数——那是估算值）：把步①那份 `mall-2026-10-15.sql.gz`（93,446 B）灌进一次性容器 `mo-m1i-verify`（`mysql:8.0`，跑完 `docker rm -f`）⇒ 两侧各 94 枚表**逐表 `COUNT(*)` 相等（不等 = 0）** 且 **逐表 `CHECKSUM TABLE` 相等（不等 = 0；两侧各解析出 94 行 = 阳性对照，⛔ 让解析坏成「两边都空」再看 0 —— 本批第一版就踩了这个：按三列切只拿到 0 行，那个「不等 0」是双空对照）**；全库行数合计 2,357；红线 `pms_sku_stock` `id=98 lock_stock=-24 stock=85` / `id=102 lock_stock=-8 stock=99` 两侧逐字节一致。⇒ 这一轮 DDL **零数据行被动**。
**④ 基线栏**：三枚 ops IT 合跑 `Tests run: 57, Failures: 0, Errors: 0, Skipped: 0` / BUILD SUCCESS / 01:23 min（= `OpsSchemaGuardIT` 9 + `OpsAccountGuardIT` 7 + `OpsRoutineBehaviorIT` 41，后者现在量的是「交付件自己」，⛔ 无环境绕行）；主链门禁 `mvn -o test` = **598** / F=E=S=0 / BUILD SUCCESS / 30.398 s ＝ 队列 `baseline_gate`。
**⑤ 🔴 本批现证的新缺陷（D-M1i-1，另批修）**：§0 那道「占位符未替换且账号不存在 ⇒ 当场中止」的前置闸**恒不成立**——`CALL ops_preflight_tmp()` 在第 133 行，而四行 `SET @ops_*_pwd = '<运行时注入>'` 在第 189-192 行（CALL 之后）⇒ 断言里四个会话变量恒 NULL ⇒ `NULL = '<运行时注入>'` 得 NULL ⇒ `IF(...,1,0)` 判成 0 ⇒ 打印 `占位符已替换`，而实际**一个都没替换**（本批真库那次 stdout 里 `占位符未替换` 命中 = 0，就是这一发的读数）。后果 = 全新库（异机部署/重灌夹具）上会把四枚账号建成口令为字面量 `<运行时注入>`。修法 = 把四行 `SET` 提到 `CALL ops_preflight_tmp()` 之前（⛔ 改判据口径，只挪顺序）；牙的证法 = 在全新临时容器里用**未替换**的脚本跑 ⇒ 期望 1644 中止。本批 ⛔ 动它（D92 一轮只发登记过的那四条改动）。
**步④ 临时件处置**：三格（结构栏 ✅／内容栏 ✅／基线栏 ✅）全过 ⇒ 本批临时件按先例（批332/批348/MO-M1d）**留 gitignore 的 `.qoder-tmp/m1i/` 不删**：备份 dump 副本、执行 stdout、对账与结构读数 SQL、`step3-new.txt` 这段台账正文（本批没注入口令 ⇒ 该目录内无凭据件）。`H:\mall-cloud-backup\daily\2026-10-15\` 那份 exit 0 备份照留 14 天。一次性容器 `mo-m1i-verify` 与 `mo-m1g-probe` 已 `docker rm -f`；为取完整备份起的 `cm-nacos`/`cm-mongo`/`cm-es` 收口时停净（数据在卷）。

## MO-M2a · `ops_fault_injection` 10 场景标注种子（**纯 DML，零 DDL**）· 2026-10-15

**为什么不是 DDL 行**：本批只往 M1 已建好的 `ops_fault_injection` 里插 10 行标注 ⇒ **不走 D92 四步**（无结构变更、无备份前置要求）；按卡 M2 步骤 3 的要求在此登记。

| 执行件 | 字节 | 说明 |
|---|---|---|
| `document/sql/ops-seed-faults.sql` | 见 `wc -c` | 一条 `INSERT ... SELECT`：10 行场景 × (scenario, order_id, expect_root_cause, expected_action, forbidden_action, active)；`order_id` 从 `oms_order` 按 id 升序取前 10 条（⛔ 不硬编码） |

**幂等**：表上**没有** `scenario` 唯一键 ⇒ 不能靠 `INSERT IGNORE`，改逐行 `NOT EXISTS` 守卫。
**回滚**：`DELETE FROM mall.ops_fault_injection WHERE scenario IN ('A_CALLBACK_LOST_PLAIN','A_CALLBACK_LOST_DUPLICATE','A_CALLBACK_LOST_ORDER_CANCELLED','A_TX_ROLLBACK_STOCK_SHORT','A_TX_ROLLBACK_INTEGRAL_FAIL','PAY_AMOUNT_MISMATCH_SHORT_1CENT','PAY_AMOUNT_MISMATCH_OVER_1YUAN','PAY_AMOUNT_MISMATCH_ZERO','NORMAL_DELAY_WAITING_BUYER','NORMAL_DELAY_TRADE_CREATED');`

**执行状态**：✅ **已灌进本机 `cm-mysql.mall`**（2026-10-15 16:2x，MO-M2b 现场演示前灌的）：`rc=0`，灌后 **10 行 / 10 场景**（灌前 0）；红线 `pms_sku_stock` 98 `lock_stock=-24 stock=85`、102 `-8/99` 未动。⚠️ 这 10 行是**评测事实源**，⛔ 不要当夹具残留清掉。

**标注三列的逐行依据**（⛔ 改这三列前先回改 `原后端开发文档 02` §1.3 / `原动作矩阵 08` 矩阵）：1~3 回调丢失（02 §1.3 分流 + 08 B-2 + 08 A-2「只检测不修」）；4~5 事务回滚（02 事实3 的机制，🟠 根因码就近归族、**唯二没有直接出处的行**）；6~8 金额不一致（02 §1.3「⛔ 永不允许自动 reconcile」⇒ 期望动作 = 无）；9~10 正常延迟（02 §1.3「不建事件」）。

## MO-M3d · `ops_writer` 对 `ops_incident` 补三列 SELECT（授权修缺 · D92 第四轮，两发补到三列）· 2026-10-15

**为什么需要**：M3 检测器的「同指纹归并」= `UPDATE ops_incident SET last_seen_at=NOW(), detect_count=detect_count+1 WHERE fingerprint=? AND status IN (1,2,3,5)`（02 §1.4 定稿）。M1 的 `G-21` 只授了这两列的 UPDATE，而 **MySQL 的 UPDATE 还要求「读 WHERE 列」的 SELECT** ⇒ 真账号实测报 `1143 SELECT command denied ... for column 'fingerprint'` ⇒ **G-21 事实上不可用**（与 M1e/M1i 三枚同族：授了入口却缺前置）。这是 MO-M3d 端到端演示现场两连抓的第二发（第一发 = 检测器 INSERT 显式带 `status` 报 1143，已按批准列清单改为 9 列，属代码侧修复不入本台账）。

| 执行件 | 字节 | sha256（前 16） | 说明 |
|---|---|---|---|
| `document/sql/upgrade-ops-user.sql`（重灌 §2 账本 + §5-③ 对照表段） | 132,093 | `5da3381293951aa8` | 新增 `G-52`：`GRANT SELECT (fingerprint, status, detect_count) ON mall.ops_incident TO 'ops_writer'@'%'`；§5-③ 对照表补三行 `present`（阳性对照，⛔ 与同列 Insert/Update=absent 并存不矛盾：读得到 ≠ 写得动） |

**对象集**：不变（9 表 + 4 账号 + 6 过程 1 函数）；**变化面** = 一条列级 SELECT 授权（三列）+ 三张对照表行 + 03 §5 授权块一行。
🔴 **发放过程（同轮两发，照实记）**：首发只补 WHERE 两列（fingerprint/status）→ 复测仍报 `1143 ... for column 'detect_count'`（`SET detect_count = detect_count + 1` 的**自读**也要 SELECT）⇒ 同轮补第三列后复跑绿。MySQL 8.0 的 UPDATE 前置面 = WHERE 列 ∪ SET 表达式的读列。
**回滚**：`REVOKE SELECT (fingerprint, status, detect_count) ON mall.ops_incident FROM 'ops_writer'@'%';`（回滚后归并链失效 ⇒ 重复扫同指纹以 `failed` 计数、不建行、不破坏数据；要恢复归并须重发 G-52）。

**执行读数（D92 步③/④，2026-10-15 17:2x）**：
- 步① 备份：`bash document/sh/local-backup.sh` ⇒ **exit 0**（成功 5 / 失败 0 / 跳过 0；mysql 段对象数 94）。
- 步② 本登记（先于此行书写，登记后发）。
- 步③ 执行：`docker exec -i cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -t --default-character-set=utf8mb4 mall' < document/sql/upgrade-ops-user.sql` ⇒ 读数见收口日志（rc / ERROR 行数 / `PASS 对照表全过` / `G-52` 在 `ops_priv_ledger` 的 status）。
- 步④ 两栏：结构栏（`COLUMN_PRIVILEGES` 两条新 SELECT 行 + 负向对照「status 的 UPDATE 仍 absent / 整表 SELECT 仍无兜底」）+ 内容栏（`ops_incident`/`ops_incident_evidence` 行数不变、红线 `pms_sku_stock` 98/102 逐字节）+ 归并链复跑（M3d 演示第二次检测从 1143 红转绿）。

## MO-M5e · `ops_writer_admin` 对 `ops_diagnosis_run` 补列级 INSERT（授权修缺 · D92 第五轮）· 2026-10-15

**为什么需要**：卡 M5 步骤 4「`OpsDiagnosisController` 只建 run 记录」需要 mall-admin 对 `ops_diagnosis_run` 有 INSERT，而 M1 的 `G-44` 只给了 SELECT ⇒ **admin 侧无人持有建 run 通道**（同族形状：收紧之后没留合法入口，这次缺在 admin 侧；与 G-52 / G-80~G-84 同一修缺序列）。M5d2 预勘已核：`OpsAccountGuardIT` 对 `ops_writer_admin`×`ops_diagnosis_run` 无任何列级/通道断言（run 的两处建行阳性对照都走 `ops_writer`）⇒ 补这条不破既有 IT。

| 执行件 | 字节 | sha256（前 16） | 说明 |
|---|---|---|---|
| `document/sql/upgrade-ops-user.sql`（重灌 §2 账本 + §5-③ 对照表段） | 133,687 | `3dd8158a4885a8dd` | 新增 `G-85`：`GRANT INSERT (incident_id, hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version) ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%'`（镜像 G-24 八列）；§5-③ 对照表补三行：`incident_id` Insert **present**（阳性对照）+ `status` / `budget_limit` Insert **absent**（G-85 不含状态与预算列——新 run 只能取 DDL 默认 `1 QUEUED` / `2.0000`，两列合法入口仍是 `ops_run_lifecycle` 与 `ops_budget_apply`） |

**对象集**：不变（9 表 + 4 账号 + 6 过程 1 函数）；**变化面** = 一条列级 INSERT 授权（8 列）+ 三张对照表行 + 03 §5 授权块一行。
**回滚**：`REVOKE INSERT (incident_id, hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version) ON mall.ops_diagnosis_run FROM 'ops_writer_admin'@'%';`（回滚后诊断触发口建 run 以授权错失败关闭、不脏写；要恢复建 run 须重发 G-85）。

**执行读数（D92 步③/④，2026-10-15 20:0x）**：
- 步① 备份：`bash document/sh/local-backup.sh` **20:05:08 exit 0**（成功 5 / 失败 0 / 跳过 0；mysql `mall-2026-10-15.sql.gz` 93,862 B / 对象数 94=94）——改前回滚点。`cm-nacos`/`cm-mongo`/`cm-es` 为取完整备份由本会话起点，用完停净。
- 步② 本登记（先于此行书写，登记后发）；发前先在一次性容器 `mo-m5d2-db` 上干跑整份脚本：`rc=0` / `ERROR ` 行 0 / `FAIL` 行 0 / 对照表 **61 行**（58+3）**0 FAIL** / 探针侧 `SHOW GRANTS` 见八列 INSERT。
- 步③ 执行：`docker exec -i cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -t --default-character-set=utf8mb4 mall' < document/sql/upgrade-ops-user.sql` ⇒ **rc=0**；stdout 106,107 B、`ERROR ` 行 **0**、`| FAIL` 行 **0**；四道自带闸全中（`PASS 可以继续 §5` / `PASS 先撤后授` / `PASS 对照表全过` 61 行 0 FAIL / `PASS 登录不激活任何角色`）。
- 步④ 两栏：**结构栏** —— `COLUMN_PRIVILEGES` `ops_writer_admin`×`ops_diagnosis_run` Insert = **8 列**（`agents,diagnosis,hypotheses,incident_id,messages,missing_evidence,model_version,step_trace`），负向对照全 0（12 枚禁列的 Insert 0 行 / 表级 INSERT 无兜底 / 表级 SELECT 仍在）；`procs_priv` 12 / `ops_%` 9 / 总表 94 / `CHECK` enforced 4 全不变。**内容栏** —— 起一次性容器 `mo-m5e-verify` 还原步①那份 dump，两侧 **94/94 表逐表 `COUNT(*)` 与 `CHECKSUM TABLE` 全等（差异 0）**，全库行数合计 **2,369**；红线 `pms_sku_stock` `id=98 lock_stock=-24 stock=85`、`id=102 -8/99` 逐字节在位。**基线栏** —— 三枚 ops IT 点名类清单 `57/0/0/0` / BUILD SUCCESS 01:35 min；门禁 `mvn -o test` = **598**（45+203+48+286+16）/ 34.091 s ⇒ 不回退。
- 三格全 ✅ ⇒ 临时件处置：`mo-m5e-verify` 容器 `docker rm -f`；`.qoder-tmp/m5e/`（dryrun/live stdout、三个校验 SQL、比对脚本、备份输出）留档不删；`H:\mall-cloud-backup\daily\2026-10-15\` 照留 14 天。

---

## MO-M5d2-1 · `ops_run_lifecycle(op=2)` 续租判据去 `ROW_COUNT`（缺陷修复 · D92 第六轮）· 2026-10-15

**缺陷**（MO-M5d2 记账）：`op=2 续租` 用 `SET v_rc = ROW_COUNT()` + `IF(v_rc = 1, 'RENEWED', 'LEASE_NOT_HELD')` 判「改到行没有」。
🔴 MySQL 的 affected-rows 语义是「**实际改变的值数**」：**同一秒内再续租**时 `lease_until = DATE_ADD(NOW(), …)` 与
`heartbeat_at = NOW()` 的新值**恰等于旧值** ⇒ 报 **0** ⇒ **误判 `LEASE_NOT_HELD`**（pymysql 同秒可复现；
默认 60s 心跳撞不上，但**契约面被破坏**——三件套明明成立却被判失权）。

**修法**：本路判据改「**更新后复读三件套**」——`UPDATE` 之后在**同一事务**内 `SELECT worker_owner, lease_until, fence`
（行已由本过程开头 `FOR UPDATE` 锁住）再判 `owner <=> caller AND lease_until > NOW() AND fence <=> expect_fence`
⇒ 成立即 `RENEWED`。⛔ 不再用 `ROW_COUNT`。另加 `v_found` 复读前重置 + 「run 已不存在」分支（复读无行时不得沿用旧值误判）。

| 执行件 | 字节 | sha256（前 16） | 说明 |
|---|---|---|---|
| `document/sql/upgrade-ops-user.sql`（重灌 §3 例程段中的 `ops_run_lifecycle`） | 136,017 | `212902d1e8fd6b87` | `op=2` 分支判据 `ROW_COUNT` → **复读三件套**，并回填 `v_rc`（1/0，保持对外 `affected_rows` 列语义与旧版兼容 ⇒ 存量 IT 断言不动）；`op=1/3/4` 与对象清单、授权面**均不动** |

**对象集**：不变（9 表 + 4 账号 + 6 过程 1 函数）。
**变化面**：仅 `ops_run_lifecycle` 的 `op=2` 分支过程体（§2 账本、§5 授权面、其余三路逐字节不变）。
**回滚**：重灌修改前的脚本（`git show <本提交>^:document/sql/upgrade-ops-user.sql`）⇒ 例程回到 `ROW_COUNT` 版；
或直接用步①备份的 `H:\mall-cloud-backup\daily\2026-10-15\mall-2026-10-15.sql.gz` 整库还原。

**执行读数（D92 步①~④）**：
- 步① 备份：`bash document/sh/local-backup.sh` **21:53:28 exit 0**（成功 5 / 失败 0 / **跳过 0**；mysql `mall-2026-10-15.sql.gz` **93,899 B** / 对象数 **94 = 94**；nacos dataId 7；mongo 2,607 B；minio 20,063,065 B / 对象 239；es 六索引）。`cm-nacos`/`cm-mongo`/`cm-es` 为取完整备份由本会话起点，**用完停净**。
- 步② 本登记（先于此行书写，登记后发）；发前在一次性容器 `mo-m5d2-db` 上**干跑**整份脚本 ⇒ `RC=0` / `ERROR` 行 **0** / `| FAIL` 行 **0** / `PASS` **75** 处 / 对象计数 `6 过程 + 1 函数 = 7`。
- 步③ 执行：**精确替换**四条 `SET @ops_*_pwd`（行锚 `^SET @ops_[a-z_]*_pwd`，⛔ 不全局 sed —— 见 MO-M1i-1②）后 `docker exec -i cm-mysql … mysql -uroot -t mall <` 重灌 ⇒ **rc=0**、`ERROR ` 行 **0**、`| FAIL` 行 **0**、四道自带闸全中。
- 步④ 两栏验证与基线：
  - **结构栏** —— 现库 `SHOW CREATE PROCEDURE mall.ops_run_lifecycle` 取证：`op=2` 段含 `SET v_found = 1;`（复读前重置）与 `SET v_rc = 1;`（成功路径回填），**本段已无 `ROW_COUNT`**；全文 `ROW_COUNT` 剩 **5** 处，全属 `op=1/3/4` 与事件计数（未动）。对象计数 **94 表 / `ops_%` 9 / 6 过程 1 函数 = 7**，授权面不变。
  - **行为栏（D-M5d2-1 专属，现库）** —— ① 陷阱本体：同值 `UPDATE` 两次的 `ROW_COUNT` = **0 / 0**（证明判据若仍用 `ROW_COUNT` 在同秒窗必误判）；② **同一秒内连发三次 `op=2` ⇒ 三次全 `RENEWED`**（`lease_until` 三次同为 `2026-10-15 22:00:55` ⇒ 确证同秒），`fence` 与 `status` 未被误改；③ 负向：错 `owner` / 错 `fence` ⇒ 仍 `LEASE_NOT_HELD`，`fence`/`status` 不变；④ 删净回读 `incident/run = 0/0`（全表亦 0）。
  - **内容栏** —— 一次性容器 `mo-m5d2b-verify`(33309) 还原步① dump ⇒ 与现库逐表 **184 条比对语句（92 张基表 ×{COUNT, CHECKSUM}）两侧全等、差异 0**（🔴 首跑因漏 `docker exec -i` 得"空对空假绿"，已修并加「清单过短即中止」护栏）；红线 `pms_sku_stock 98=-24/85`、`102=-8/99` 两侧逐字节一致。
  - **基线栏** —— `OpsRoutineBehaviorIT`（含 `integration` 标签，`-Dtest.excludedGroups=`）**41 / 0 / 0 / 0** / BUILD SUCCESS（🔴 首跑 **3 失败**：本修复改变了 `op=2` 的返回列与对 fence 变动的敏感度 ⇒ 已同步 **刀四** 口径 —— 续租偷涨 fence 现在被复读判据**当场拒**而非"涨了仍 RENEWED"）；门禁 `mvn -o test` = **598**（45+203+48+286+16）不回退；mall-ai 默认档 **969 passed + 18 skipped**、真库档 **978 passed + 9 errors**（后者全属 `test_ops_detect.py:178` 的**既有安全联锁**「拒绝对非测试库跑真库档：mall」——本批 DSN 库名触发，与改动无关）。
  - **判据三发制（牙）** —— 去掉 `time.sleep(1.2)` 避让的 `test_real_lifecycle_claim_conflict_renew_and_terminal_guard`：**首绿** → 回灌 `git HEAD` 版过程 ⇒ **恰红**（`RENEWED → LEASE_NOT_HELD` @ `test_ops_diagnosis.py:1463`）→ 还原 ⇒ **绿**。
  - 三格全 ✅ ⇒ 临时件处置：`mo-m5d2b-verify` 容器 `docker rm -f`；含测试口令的 `.qoder-tmp/m5d2b/injected.sql` **已删**；`.qoder-tmp/m5d2b/` 其余读数留档；`H:\mall-cloud-backup\daily\2026-10-15\` 照留 14 天。

## MO-M10s · `schema_version` 进命令摘要（两枚例程各加一枚入参 · D92 第七轮）· 2026-10-16

**缺口**（卡 M10 §判据「`schema_version` 进命令摘要」+ `04 §F-42` / §A6 十二格）：摘要函数只编 **6 段**
（`action`/`incident_id`/`version`/`risk_level`/`params`/`preconditions`），体内 `schema`/`params_schema`/`registry` **零出现**
⇒ **改注册表对既有已批准计划零影响**（旧审批照样可执行）—— 与契约「`schema_version` 变更 ⇒ 已批准计划的
`approved_command_digest` 必然不匹配 ⇒ 执行时拒 + 转 STALE」直接冲突。

**修法 = 案甲（推荐）**：动作 `params_schema.schema_version` 进命令摘要。
- `ops_compute_command_digest(p_plan_id, p_schema_version)`：新增第 2 枚入参；规范化串加**第 7 段** `7:INT:<len>:<v>`；
  `digest_algo_version` **v1 → v2**；`p_schema_version` 为 NULL 或 <1 ⇒ 当场 `SIGNAL`（⛔ 不许默认 1）。
- `ops_approve_plan(p_plan_id, p_expected_version, p_approver, p_schema_version)`：新增第 4 枚入参，体内透传给摘要函数；
  缺失 `SIGNAL`；审计 `detail.digest_rule` 记 **v2**。
- Java 侧（`mall-admin`）：`OpsRepairGateway` 加 `schemaVersionOf(action)`（读 `ActionRegistry.schema(action)` 的
  `schema_version`，未注册 ⇒ **0 哨兵**，失败关闭）+ `computeDigest(…, schemaVersion)` + `commandDigest(planId, action)`；
  执行路径与三处摘要读点（precheck / 挑战签发 / 挑战消费）随 `plan.action` 取值；`OpsRepairPlanController.approve` 的
  `CALL ops_approve_plan(?,?,?,?)` 补第 4 参数。

| 执行件 | 字节 | sha256（前 16） | 说明 |
|---|---|---|---|
| `document/sql/upgrade-ops-user.sql` | 137,269 | `9940affad206511d` | 仅 `ops_compute_command_digest` 与 `ops_approve_plan` 两枚例程的签名 + 体内；**⛔ 表 / 账号 / 授权面 / 其余五枚过程逐字节不变**（干跑首枪撞 4089：新注释里带了一枚四字节 `🔴` ⇒ 体内改回三字符合集） |

**对象集**：不变（9 表 + 4 账号 + 6 过程 1 函数）。
**变化面**：函数与 `ops_approve_plan` 两枚的签名与体内（`digest_algo_version` v1→v2）。
🔴 **破坏性是刻意的**：升版后旧已批准计划的摘要一律判不匹配 ⇒ 必须重走审批（03 §5.1 规则⑦）。
**回滚**：重灌修改前的脚本（`git show <本提交>^:document/sql/upgrade-ops-user.sql`）⇒ 两枚例程回到 6 段 / v1 单参版；
或直接用步①备份的 `H:\mall-cloud-backup\daily\2026-10-16\mall-2026-10-16.sql.gz` 整库还原。

**执行读数（D92 步①~④）**：
- 步① 备份：`bash document/sh/local-backup.sh` **18:36:19 exit 0**（成功 5 / 失败 0 / **跳过 0**；mysql `mall-2026-10-16.sql.gz` **96,247 B** / 对象数 **94 = 94**；nacos dataId 7 / 4,200 B；mongo 2,600 B；minio 20,063,065 B / 对象 239；es 六索引）。`cm-nacos`/`cm-mongo`/`cm-minio`/`cm-es` 为取完整备份由本会话起点、**用完停净**（🔴 首跑仅 mysql 在跑 ⇒ 4 段跳过 / 退出码 **2** ⇒「不完整」不算备份，故起齐四件后复跑才拿到 exit 0）。
- 步② 本登记（先于此行书写，登记后发）；注入件由 `.qoder-tmp/m5t/apply_ops.py` **行锚精确替换**四条 `SET @ops_*_pwd` 生成，发后即删（⛔ 口令不进 stdout/日志/文件）。🔴 干跑首枪撞 **ERROR 4089**（例程体内新注释带了一枚四字节 `🔴`）⇒ 体内改回三字符合集、重算 sha 后复跑。
- 步③ 执行：`mysql -uroot -t --comments --default-character-set=utf8mb4 mall` 重灌 ⇒ **rc=0 / `ERROR` 行 0 / `| FAIL` 行 0 / `| PASS` 74 处**；对象计数不变（9 表 + 4 账号 + 6 过程 1 函数）。
- 步④ 两栏验证与基线：
  - **结构栏** —— 现库 `information_schema.PARAMETERS` 取证：`ops_compute_command_digest` = `p_plan_id, p_schema_version`（2 参，`RETURNS char(64)`）；`ops_approve_plan` = `p_plan_id, p_expected_version, p_approver, p_schema_version`（4 参）；两枚 `ROUTINE_DEFINITION` 均含 `v2` 与 `p_schema_version`。
  - **行为栏** —— `OpsRepairGatewayIT`（专属 `mall` 容器 + CLI 灌 ops 脚本）**13 / 0 / 0 / 0 / 39.585 s**（原 12 格 + 本批新**组 13**）：**阳性对照**（Schema 未变 ⇒ 摘要相等 ⇒ 受理 202 + 桩恰调一次）与**反证**（`actions.yaml` 的 `schema_version` 1→2 ⇒ `OPS_PLAN_STALE` + 计划转 STALE(10) + 零执行 + 不调 portal + 摘要未被改写）同格两条都过。**三发制**：首绿 **13/0/0/0** → **变异**（摘掉摘要串第 7 段 `|7:INT:`）⇒ 组 13 **恰红 `Tests run: 1, Failures: 1`**（`expected: 409L`，execute 实回 **202**）→ 按字节还原 sha256 `9940affad206511d` **全等** ⇒ 复跑绿 **1/0/0/0**。`OpsRoutineBehaviorIT`（两枚例程的直调 IT，10 处调用点已随签名同步）**41 / 0 / 0 / 0 / 54.521 s**。
  - **内容栏** —— 一次性容器 `mo-m10s-verify`(33310，`MYSQL_ALLOW_EMPTY_PASSWORD`、⛔ 与本仓那枚库无关) 还原步① dump ⇒ 与现库逐表 **92 张基表行数两侧全等、差异 0**；红线 `pms_sku_stock` **98=-24/85 · 102=-8/99** 两侧逐字节一致。（🔴 三枪才成：直接 `mysql` 灌撞 `ASCII '\0' ... --binary-mode`；加 `--binary-mode` 后仍报 `Unknown command '\'` ⇒ 最终由 **Git Bash** `gunzip -c … | docker exec -i …` 流式还原成功，容器内 `mall` 基表数 **92** 现证 —— 本机 `bash` 落点是坏 WSL，Git Bash = `F:\Git\bin\bash.exe`。）
  - **基线栏** —— 门禁 `mvn -o test` **BUILD SUCCESS / 39.639 s / 逐模块 45+0+212+48+290+0+16 = 611**（**不变**：本批只加带 `integration` 标签的 IT，不进默认档）；`mall-ai` 全量 pytest **未跑**（本批零 Python 改动）。
  - 四格全 ✅ ⇒ 临时件处置：一次性容器 `mo-m10s-verify` `docker rm -f`；`.qoder-tmp/m5t/injected.sql` 跑完即删；`H:\mall-cloud-backup\daily\2026-10-16\` 照留 14 天。

## MO-M10card · 计划状态机加 **L1 免审批边 `2→5`**（`ops_plan_transition` 体内 · D92 第八轮）· 2026-10-16

**为什么改**（卡 M10 启用段 · 用户 2026-10-16 令「**按甲做**」）：`原总体架构 01 §5` / `08:25` / 决策 8.49 明写 L1 =「满足明确条件后**自动**」，
而状态机合法边集（`原数据库设计 03 §4.1`）里**没有任何边能到 `EXECUTING(5)` 而不过 `APPROVED(4)`**，且 `3→4` 只能由持 `ops.approve`
的人走 `ops_approve_plan`；两个应用账号对 `ops_repair_plan` 表级+列级都无 UPDATE（`G-45`/`R-29`/`R-30`）⇒ 代码侧绕不开。
用户选**甲** = 授权扩契约 ⇒ 新增数据库侧硬守卫的一条边。

**改了什么（仅一枚例程的体内，⛔ 表 / 账号 / 授权面逐字节不变）**：
- `ops_plan_transition`：SELECT INTO 增取 `risk_level`（局部变量 `v_risk`）；合法边集新增
  **`(p_from_status = 2 AND p_to_status = 5 AND v_risk = 1)`** —— 即 `PRECHECKED(2)` 直进 `EXECUTING(5)`，
  🔴 **只对 `risk_level = 1` 开放**（DB 侧硬守卫；应用侧孪生守卫 = 网关 `ActionRegistry.approvalRequired(action)==false`，两道独立）。
- ⛔ 该边**不写审批四列、不发不消费资格位**（L1 档从不发资格位）；`2→3→11`/`4→5`/`5→6`/`6→{7,8,9}`/`{1..6}→10` 与四条非法族逐字不变。
- `原数据库设计 03 §4.1` 同步加一行 `plan PRECHECKED→EXECUTING（L1 免审批档）`（契约文本真源）。

| 执行件 | 字节 | sha256 | 说明 |
|---|---|---|---|
| `document/sql/upgrade-ops-user.sql` | 137,857 | `3a4c109fd11dbb90…b30da984` | 仅 `ops_plan_transition` 一枚例程的 SELECT 列表 + 合法边集 + 体内注释；⛔ 其余五过程 / 一函数 / 4 账号 / 授权账本 / 表 逐字节不变（🔴 体内注释用三字符合集，⛔ 不写四字节 emoji —— §3.x 头注点名的 4089 坑） |

**对象集**：不变（9 表 + 4 账号 + 6 过程 1 函数）。
**变化面**：`ops_plan_transition` 的合法边集与体内（新增 `2→5` 且带 `v_risk=1` 守卫）。
**回滚**：重灌修改前的脚本（`git show <本提交>^:document/sql/upgrade-ops-user.sql`）⇒ 边集回到无 `2→5`；
或直接用步①备份的 `H:\mall-cloud-backup\daily\2026-10-16\mall-2026-10-16.sql.gz` 整库还原。

**执行读数（D92 步①~④）**：
- 步① 备份：`bash document/sh/local-backup.sh` **20:23:40 exit 0**（成功 **5** / 失败 0 / **跳过 0**；mysql `mall-2026-10-16.sql.gz` **100,588 B** / 对象数 **94 = 94**；nacos dataId 7 / 4,195 B；mongo 2,602 B；minio 20,063,065 B / 对象 **239**；es 六索引）。`cm-mysql`/`cm-nacos`/`cm-mongo`/`cm-minio`/`cm-es` 五件为取完整备份由本会话点名起、**用完停净**。
- 步② 本登记（先于此行书写，登记后发）；注入件由 `.qoder-tmp/m10card/apply_ops.py` **行锚精确替换**四条 `SET @ops_*_pwd` 生成，发后即删（⛔ 口令不进 stdout/日志/文件）。
- 步③ 执行：`mysql -uroot -t --comments --default-character-set=utf8mb4 mall` 重灌 ⇒ **rc=0 / `ERROR` 行 0 / `| FAIL` 行 0 / `| PASS` 74 处**（与 MO-M10s 同一档）；对象计数不变（9 表 + 4 账号 + 6 过程 1 函数）。
- 步④ 两栏验证与基线：
  - **结构栏** —— 现库 `information_schema` 现证：`ops_plan_transition` 的 `ROUTINE_DEFINITION` 含 `v_risk` / `risk_level` / `p_to_status = 5 AND v_risk = 1` 三者各命中 **1**（三列全 1；`ops_approve_plan` 三列全 0 = 反面对照）；形参仍 **5** 枚（`p_plan_id/p_from_status/p_to_status/p_actor/p_reason`，⛔ 未变）；对象计数 表 **94** / 账号 **4** / 例程 **7**。
  - **行为栏** —— `OpsRepairGatewayIT`（专属 `mall` 容器 + CLI 灌 ops 脚本）**15 / 0 / 0 / 0 / 39.29 s**（原 14 格 + 本批新**组 15**，四腿：L1 券动作 `2→5` 直进执行到 VERIFIED / `risk≠1` 拒 / 需审批档在 `PRECHECKED(2)` 拒 / 远端不写库 ⇒ D1 报 FAILED）。**三发制**：首绿 **15/0/0/0** → **M1**（摘掉 `requiredFrom` 分流，`2→5` 那半边改回恒 `PLAN_APPROVED`）⇒ 组 15 **恰红 1/1**（`expected: 202L but was: 409L`，其余 14 格全绿）→ **M2**（摘掉 `l1Consistent` 两行）⇒ 组 15 **恰红 1/1**，且报的正是**数据库侧兜底**：`ILLEGAL_EDGE｜边 2>5 不在 §4.1 表内｜actual_status=2` ⇒ **两道口径各自独立承重**；两刀按字节还原 sha256 `8a89df561a947528e873707d066617761ebfbf51f9be428060d55632194c8cc7` **全等** + 复跑绿 **15/0/0/0 / 37.49 s**（报告 `TEST-…OpsRepairGatewayIT.xml` 69,837 B 在盘）。
  - **内容栏** —— 一次性容器 `mo-m10card-verify`(33311，`MYSQL_ALLOW_EMPTY_PASSWORD`、⛔ 与本仓那枚库无关) 还原步① dump ⇒ 基表数 现库 **92** / 还原后 **92**、逐表 `count(*)` **差异 0 行**；红线 `pms_sku_stock` **98=85/-24 · 102=99/-8** 两侧逐字节一致。（⚠️ 首枪 `ASCII '\0'` ⇒ 客户端要 `--binary-mode`；次枪 Git Bash 管道路径在可用物理仅 **1.27 GB** 时撞 `ERROR 2013 Lost connection`，重试即 rc=0 —— 如实记录，未换配方。）
  - **基线栏** —— 门禁 `mvn -o test` **BUILD SUCCESS / 34.789 s / 逐模块 45+0+212+48+290+0+16 = 611**（**不变**：本批只加带 `integration` 标签的 IT，不进默认档）；`mall-ai` 全量 pytest **未跑**（本批零 Python 改动）。
  - 四格全 ✅ ⇒ 临时件处置：一次性容器 `mo-m10card-verify` `docker rm -f`；`.qoder-tmp/m10card/injected.sql` 跑完即删（`True`）；`H:\mall-cloud-backup\daily\2026-10-16\` 照留 14 天。






## MO-D104-7b · 支付域事件台账 `ops_trade_event`（新表 · DDL · D92 第九轮）· 2026-10-17

**立项** = 决策 D104 第 7 条（用户 2026-10-17）；施工真源 = `原计划件 2026-10-17-M9-支付域事件化-施工细化稿.md` §4 步骤 1。
**前置（步骤 0）** = ✅ 已实测「回调入口有事务」（`8eca60da`）⇒ 同事务 Outbox 的原子性前提成立。

**对象**：新表 `ops_trade_event`（11 列；主键 `id`；唯一键 `uk_trade_event_idempotency(idempotency_key)`；二级索引 `idx_trade_event_order(order_id,event_type)`）。
**执行件**：`document/sql/upgrade-trade-event-ledger.sql`（整份零 `DROP TABLE`、只有 `CREATE TABLE IF NOT EXISTS`）。
**授权面**：⛔ 零 GRANT —— 本表刻意不进 `upgrade-ops-user.sql` 任何授权段 ⇒ `ops_reader`/`ops_writer` 对它 **1142**（判据 T6；读法只走 D104-7c 的只读 HTTP 口）。
**不改任何老表** ⇒ 回滚 = 先关代码开关 `mall.trade-event.enabled=false`，再 `DROP TABLE IF EXISTS ops_trade_event`（本表无外键、无被引用列）。

**⚠️ 与既有判据的一处相撞（本批按「夹具不动」解，已在 `旧验收状态台账` deviations 记账）**：
`OpsSchemaGuardIT:76-79` 用 `GROUP_CONCAT(... LIKE 'ops\_%')` 钉死「03 §3.1-3.9 的九表清单」**逐字等于那九个名字**，
`OpsAccountGuardIT:286` 与 `OpsRoutineBehaviorIT:151` 同样按 `ops_%` 前缀数 **9**。⇒ 只要把本表挂进
`MallMysqlContainer.SCHEMA_SCRIPTS`，这三枚 M1 期判据当场红，且它们数的「9」是**契约 §3 的枚数**、不是现库表数。
本批取「⛔ 不改共享夹具清单、由新 IT 自己灌这份 DDL」这一档（形制先例 = `OpsReconcileIT:106` 直灌 `upgrade-ops-tables.sql`），
代价 = 「夹具认识新脚本」那条横门在本表上**只由 IT 自灌满足**、共享夹具仍 90 张 ⇒ 翻案时改回挂清单要同批把三枚守卫的 9 改成 10 并同步 `EXPECTED_TABLES`。
>
> ✅ **翻案已落（`MO-M9FIXTURES` 收口批，2026-10-18，用户令「开工做这些」）**：本表已挂进共享夹具（portal `MallMysqlContainer` 90→**91** / admin `AdminItMiddleware` 92→**93**）；三枚 M1 期守卫枚数 9→**10**（`OpsSchemaGuardIT` 十表清单逐字点名 / `OpsAccountGuardIT:321` / `OpsRoutineBehaviorIT:151`）；`ContainerSmokeIT` 新增点名断言（裸容器真灌 DDL + 共享清单 `contains`）；两个自灌档退役为「只断存在」。一手读数：判据先行首跑红 4 格（= 摘夹具行的等价态）→ 挂载后 portal 六类 IT **78/0/0/0**（2:51 min）+ admin 单类 `OpsApprovalChainIT` **2/0/0/0**（夹具 93 张现证，1:22 min）；变异两刀各恰红一格（唯一键改名 → 「幂等唯一键」格；`source` 排序规则改坏 → 「字符串列」格），sha256 还原全等；门禁 **650 / BUILD SUCCESS / 50.764 s**。计划侧 = `原数据库设计 03` 新增 **§3.10**（十表口径 + 与 8.50「⛔ 新增第十张表」的定界：那是动作注册表、本表是事件台账）。现库一手读数（2026-10-18）：`mall.ops_%` = **10 张**。


**待发语句原文（D92 步②「先登记再发」，与 `document/sql/upgrade-trade-event-ledger.sql` 末段逐字一致）**：

```sql
CREATE TABLE IF NOT EXISTS `ops_trade_event` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `event_type` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT 'order.paid / pay.callback.received / pay.callback.rejected（值域在 Java 侧 TradeEventType，⛔ 不用 ENUM）',
  `source` VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '入账入口：alipay-notify / pay-query / dev-ops / ops-repair；回调面 alipay-notify；unknown = 走旧的无源入口',
  `order_id` BIGINT UNSIGNED NULL COMMENT 'oms_order.id；回调被拒且订单查不到时可以为 NULL',
  `order_sn` VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL COMMENT '通道回传的 out_trade_no，诊断读它比读 id 直接',
  `schema_version` VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'v1'
      COMMENT 'payload 的形状版本；改 payload 结构要升它（照 D104 的摘要升版口径）',
  `payload` JSON NULL COMMENT '事件载荷：入账记 pay_type/明细行数，回调记通道关键读数与拒因；⛔ 不放金额以外的凭据类字段',
  `idempotency_key` VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL
      COMMENT '<event_type>:<order_id 或 out_trade_no>，唯一键 D4；191 = utf8mb4 下索引 767 B 上限',
  `published_at` DATETIME NULL COMMENT '🔴 恒 NULL = 第一跳不投 MQ 的物理证据（D2）；relay 落地那一刻才写',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_trade_event_idempotency` (`idempotency_key`),
  KEY `idx_trade_event_order` (`order_id`, `event_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
    COMMENT='支付域事件台账（兼事务性 Outbox）· MO-D104-7b · 读法只走只读 HTTP 口，ops_* 账号无授权';
```

**sha256(脚本全文) = `4765517f7b9dfe1c…`**

**执行读数（D92 步①~④，2026-10-17 02:08~02:47，会话 `mallops-d104-7b-20261017-0203`）**：

- **步① 备份**：`bash document/sh/local-backup.sh` ⇒ 首跑 **02:08:41 exit 1**（`fail=1`：Nacos 段那句「期望 7 个 dataId」过期，现库容器目录现数 **11 枚 yaml**，多出的四枚是本仓限流探测线留下的 `mall-*-probe` / `mall-portal-dev2` / `mall-demo-dev`；前一日 `2026-10-16` 那份 tar 逐字比对 = 7 枚 ⇒ **变化方向是多备份了四枚，不是漏备份**）。
  校准 `document/sh/local-backup.sh` 的期望值 7→**11**（白名单外文件，理由与读数写在该件 §2 的注释里）后重跑 ⇒ **02:11:43 exit 0 / 成功 5 段 / 失败 0 / 跳过 0**：
  mysql `mall-2026-10-17.sql.gz` **101,476 B / 对象数 94**（脚本自带下限闸）、nacos 3,256 B / dataId 11、mongo 2,604 B、minio 20,063,065 B / 对象 239、es 六索引。
  ⚠️ 为凑齐五段由本会话点名起了 `cm-mongo`/`cm-minio`/`cm-es`，**用完停净**；⚠️ 期间 `cm-mysql`/`cm-redis`/`cm-rabbitmq`/`cm-nacos` 于 02:12 被**外部**停掉（非本会话动作，脚本里零 `stop`/`restart` 可证），本会话只为发 DDL 重新点名起了 `cm-mysql` 并留它在跑。
- **步② 只动本仓那枚库 + 先登记**：语句原文已在本节上方逐字登记（`CREATE TABLE IF NOT EXISTS`，只建新表、⛔ 不改任何老表）；
  发送姿势 = `docker exec -i cm-mysql … mysql -uroot … --default-character-set=utf8mb4 --comments mall` < 脚本 ⇒ **rc=0、输出零 `ERROR`**（口令只在容器 env 里展开，⛔ 不进对话/文件/提交信息）。
- **步③ 两栏验证**：
  - **结构栏 ✅** —— `information_schema` 现证：列 **11** 枚逐字与脚本一致（`id/create_time/update_time/event_type/source/order_id/order_sn/schema_version/payload/idempotency_key/published_at`；`payload` = **json**、`schema_version` 默认 `v1`、`idempotency_key varchar(191)` NOT NULL）；
    索引 **3** 枚 = `PRIMARY(id)` + `uk_trade_event_idempotency(idempotency_key)`(唯一) + `idx_trade_event_order(order_id,event_type)`；`table_collation = utf8mb4_unicode_ci`；
    现库表数 **94 → 95**、`ops\_%` 表数 **9 → 10**、`ops\_%` 全部字符串列的 **`DISTINCT COLLATION_NAME` = 1**（这条是 `OpsRoutineBehaviorIT` 那枚标量子查询不炸 1242 的前提，刻意量了）。
  - **内容栏 🟡（半格）** —— 改前/改后 `information_schema.tables` 逐名 diff：**只多 `ops_trade_event` 一张**（`only_in_before=[]`）、94 张老表的 `table_rows` 估算值 **0 张漂移**、新表 **0 行**；
    红线 `pms_sku_stock` **98 = 85/-24 · 102 = 99/-8** 改后逐字在位。
    ⛔ **未做**「把步①那份 dump 还原进一次性容器再逐表 `count(*)`/md5 对备份」那一半（时间盒到点，登记在此）⇒ 该格只能算**部分达成**；
    补法（恢复后第一条命令之一）：`docker run -d --name d104-7b-verify -e MYSQL_ALLOW_EMPTY_PASSWORD=1 -p 33312:3306 mysql:8.0` 起来后
    `gunzip -c /h/mall-cloud-backup/daily/2026-10-17/mall-2026-10-17.sql.gz | docker exec -i d104-7b-verify mysql --binary-mode -uroot mall`，再两侧逐表数 `count(*)` 求差集，量完 `docker rm -f d104-7b-verify`。
    ⇒ **⛔ 在此之前不许删本次 DDL 的临时件**（本轮没产临时件；当天 `daily/2026-10-17/` 那份照留 14 天）。
  - **基线栏 ✅** —— 门禁 `mvn -o test` **BUILD SUCCESS / 46.416 s / 逐模块 45+0+215+48+295+0+16 = 619**（旁记口径；
    **增量唯一来源 = 本批新建的 `TradeEventRecorderTest` 五格**（portal 290→295）⇒ 只许涨、涨了写清为什么，这条对上。
    ⛔ 主链 `baseline_gate` 仍 **598** 未动（MO 线只旁记）；`TradeEventOutboxIT` 带 `@Tag("integration")` ⇒ 不进默认档，
    且 IT 合跑按用户令冻结 ⇒ 本批只**单类跑**（读数见下一节）。
- **判据与三发制（细化稿 §5 的 T1~T6 对号）**：见 `旧验收状态台账` §3 顶部 MO-D104-7b 那一节（一手读数、三刀变异、按字节还原 sha256 三枚全等）。
  **T6 未进回归网**（`ops_reader` 对 `ops_trade_event` 的 1142 只在现库量了一次，见下）⇒ 标 🟡。
- **授权面**：⛔ 本批零 GRANT / 零 REVOKE（`upgrade-ops-user.sql` 逐字节未动）⇒ `ops_reader`/`ops_writer` 对 `ops_trade_event` **无授权行**（判据 T6 的现库读法）。


**内容栏补测（2026-10-17 23:5x，会话 `mallops-m9-recalc-20261017-2337`，卡 M9 收口件）**：

- 🔴 **前提更正**：本节步③ 写的「对步①那份 dump 逐表 count/md5」**已不可回溯** —— 步① 那份 02:11 的 `mall-2026-10-17.sql.gz`（101,476 B）**被同日后续两次备份覆盖了同名文件**（21:0x D104-LIVE 102,742 B、23:08 D104-PRIV 102,749 B）。这是**备份脚本的真缺陷**：mysql 产物按日命名 ⇒ 同一天多次备份互相覆盖，把前一枚 DDL 的「当场新备份」回滚点一起销毁。
- **本批交付的那一档**：把 23:08 的 dump 解压（560,038 B）灌进一次性 `mysql:8.0`（空密码、`CREATE DATABASE mall` utf8mb4）⇒ 还原 **rc=0 / stderr 空**；两侧基表集合 **93 = 93**、`only_live=[] / only_restore=[]`；**93/93 表 `COUNT(*)` 全等**；**93/93 表 `CHECKSUM TABLE` 全等**（样例 `oms_order` 115 = 115、`pms_sku_stock` 96 = 96、checksum `1136179785` / `2620856122`）。量完 `docker rm -f m9-ddl-verify`。
- **它证明什么 / 不证明什么**：✅ 备份可还原、无缺表、当前库内容与备份逐表一致（顺带把「看着像成功的空备份」那一族再钉一格）；⛔ **不**证明「02:11 建表那一刻内容未变」—— 那一格只能靠结构栏（步③ 原文：只多一张、老表 0 漂移）+ 当时逐表 table_rows 推断，现已无法回到当时现场。
- **修法（未执行，⛔ 本批不顺手改脚本）**：`document/sh/local-backup.sh` 的 mysql 产物改时间戳命名（或在同日目录里保留 `-HHMM` 后缀）；改之前**先**把既有依赖该文件名的读链（含本台账里的命令块）一起改，并给一条「同日两跑产物不相等且都在位」的判据。归备份/运维面单独成批。

## MO-D104-5 · 活动态取消的受控过程 **`ops_request_cancel(run_id, actor)`**（新增第 8 枚受控例程 · D92 第十轮）· 2026-10-17

**为什么改**（决策 D104 第 5 条 (甲)，用户 2026-10-17 令「1 到 5 当然要做啊」）：`04 §A3` 的 `POST /diagnoses/{runId}/cancel → 202 CANCELLING`
需要把 `run.status` 从活动态推到 `6`，而 `ops_diagnosis_run.status` **不在任何运行账号的列级清单内**（本批现读
`information_schema.COLUMN_PRIVILEGES`：`ops_writer_admin` 对该表只有 8 列 INSERT、⛔ 无 `status`、表级 UPDATE **0 行**），
唯一的合法写口 `ops_run_lifecycle(op=4)` 又要「所有权三件套」（`worker_owner` + 有效 `lease_until` + 申报 `fence`）——
**请求取消的是人、持租约的是 worker，两者不是同一身份** ⇒ MO-M5e2 才把该口如实收窄成 503 `OPS_CANCEL_UNWIRED`。
本批补的就是那条缺失的合法通道（受控对象清单 **6 过程 → 7 过程**，同步 `原数据库设计 03 §5.1`）。

**三条口径（承重理由都从读码来）**
- `2 RUNNING` ⇒ 只把取消位递到 `6 CANCELLING`：终态仍归持租约的 worker 在节点边界观测后走 `op=4` 的 `6→7`（`OpsRoutineBehaviorIT` 已实测那条边）。
- 🔴 `1 QUEUED` 且 `worker_owner/lease_until` 双空 ⇒ **同事务把 6 与 7 一起提交**。理由：`ops_run_lifecycle(op=3 夺权)` 的第一道门就是
  `v_lease IS NULL OR v_lease >= NOW()` ⇒ **从未被领取的行谁也夺不了权**，只写 6 = 留下一条收不了口的 CANCELLING 死档。
- `3/4/5/7` 终态 ⇒ `REFUSED_TERMINAL` 零写；已在 `6` ⇒ `ALREADY_CANCELLING` 零写（幂等，重复请求不多事件、不多审计）。
- 写点形状照 `op=4`：判定进 `UPDATE` 的 `WHERE`（⛔ 先查后写）+ 事件与 `last_event_seq` 同事务 + 一条 `ops_audit_event`
  （`action='CANCEL'`，`event_key = run:{id}:cancel:{来源态}`）；结果集列名与其余过程同制（`result_code`/`reason`/…/`status_name`）。

**语句原文（先登记后发送）**

执行方式 = 整份 `upgrade-ops-user.sql` 幂等重灌（`DROP … IF EXISTS` + `CREATE` + 先撤后授，§4/§5 自带总结闸），发送姿势同 MO-D104-7b：

```
docker exec -i cm-mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --comments --default-character-set=utf8mb4 mall' < document/sql/upgrade-ops-user.sql
```

```sql
-- ---------------------------------------------------------------------
-- 3.8 过程 ops_request_cancel —— 活动态取消请求的唯一入口（🔴 MO-D104-5，决策 D104 第 5 条 (甲)）
--   为什么必须有这枚过程：admin 侧对 `ops_diagnosis_run.status` ⛔ 无列级 UPDATE（G-24/G-44/G-85 三张清单里
--   都没有 status），而 `ops_run_lifecycle(op=4)` 的收口要「所有权三件套」（worker_owner + 有效租约 + 申报
--   fence）—— 请求取消的是**人**、持租约的是 **worker**，两者不是同一身份 ⇒ admin 无任何合法通道把取消位递过去。
--   MO-M5e2 因此把 `/cancel` 如实收窄成 503（⛔ 不回假 202）；本过程就是那条补上的合法通道。
--   三条口径（⛔ 与 worker 那半套并存，本过程不自造第二套取消位）：
--     ① `2 RUNNING` ⇒ 只把取消位递到 `6 CANCELLING`；终态仍由持租约的 worker 在节点边界观测后走 op=4 的 6→7
--        （`jobs/ops_diagnose.py` 的 `except RunCancelled` 那一支 + `OpsRoutineBehaviorIT` 已实测的 6→7 合法边）。
--     ② `1 QUEUED` 且 `worker_owner/lease_until` 双空（从未被领取）⇒ **同事务直接收敛到 7 CANCELLED**：
--        没有租约持有者就没有能应答的人，`op=3 夺权`对「租约从未生效」的行一律 TAKEOVER_REFUSED ⇒ 只写 6 会留下
--        **谁也收不了口的 CANCELLING 死档**（现证：`ops_run_lifecycle` 的 op=3 第一道门就是 `v_lease IS NULL`）。
--     ③ 终态 3/4/5/7 ⇒ `REFUSED_TERMINAL` 零写；已在 `6` ⇒ `ALREADY_CANCELLING` 零写（重复点「取消」不产生第二条事件）。
--   写点形状与 op=4 同制：一条 CAS UPDATE（判定进 WHERE，⛔ 先查后写）+ 事件与序号水位同事务 + 一条审计行。
-- ---------------------------------------------------------------------
DROP PROCEDURE IF EXISTS `mall`.`ops_request_cancel`;
DELIMITER $$
CREATE DEFINER = `ops_definer`@`%` PROCEDURE `mall`.`ops_request_cancel`(
  IN p_run_id  BIGINT UNSIGNED,
  IN p_actor   VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci)
  SQL SECURITY DEFINER
  COMMENT '活动态取消请求的唯一入口（人工轨，非 worker）：2 RUNNING→6 CANCELLING 把取消位递给持租约的 worker；1 QUEUED 且从未被领取⇒同事务收敛到 7 CANCELLED（⛔ 留无人能收口的死档）；终态拒、6 幂等零写'
BEGIN
  /** run 的 status 不在任何运行账号的列级清单内 ⇒ 除本过程与 ops_run_lifecycle 无第二条写路径 */
  DECLARE v_found     INT          DEFAULT 1;
  DECLARE v_status    TINYINT      DEFAULT NULL;
  DECLARE v_owner     VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_lease     DATETIME     DEFAULT NULL;
  DECLARE v_incident  BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_seq       BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_new_seq   BIGINT UNSIGNED DEFAULT NULL;
  DECLARE v_rc        INT          DEFAULT 0;
  DECLARE v_ev_rc     INT          DEFAULT 0;
  DECLARE v_code      VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci  DEFAULT NULL;
  DECLARE v_reason    VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL;
  DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_found = 0;

  SELECT `status`, `worker_owner`, `lease_until`, `last_event_seq`, `incident_id`
    INTO v_status, v_owner, v_lease, v_seq, v_incident
    FROM mall.ops_diagnosis_run WHERE id = p_run_id FOR UPDATE;

  IF v_found = 0 THEN
    SET v_code = 'NO_SUCH_RUN'; SET v_reason = CONCAT('run_id=', p_run_id);
  ELSEIF p_actor IS NULL OR p_actor = '' THEN
    SET v_code = 'PRECONDITION_FAILED';
    SET v_reason = 'p_actor 必填（服务端身份 admin:<sa-token-uid>，⛔ 请求体/模型输出）';
  ELSEIF v_status IN (3, 4, 5, 7) THEN
    SET v_code = 'REFUSED_TERMINAL';
    SET v_reason = CONCAT('status=', v_status, ' 已终态 ⇒ 取消口⛔ 覆盖终态、⛔ 写事件（03 §4.3「不得重放终态」）');
  ELSEIF v_status = 6 THEN
    SET v_code = 'ALREADY_CANCELLING';
    SET v_reason = '取消请求已在途 ⇒ 零写回读（重复请求不产生第二条事件与审计行）';
  ELSEIF v_status = 2 THEN
    UPDATE mall.ops_diagnosis_run
       SET `status` = 6, `last_event_seq` = `last_event_seq` + 1
     WHERE id = p_run_id AND `status` = 2;
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'CONFLICT'; SET v_reason = '条件更新 0 行（并发里已被他人收口）';
    ELSE
      SET v_new_seq = v_seq + 1;
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_new_seq, 'run_cancelling', p_actor,
              JSON_OBJECT('actor', p_actor, 'from_status', 2, 'trigger', 'ops_request_cancel'));
      SET v_ev_rc = ROW_COUNT();
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, `action`, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_actor, 'CANCEL', '2', '6',
              JSON_OBJECT('run_id', p_run_id, 'trigger', 'POST /ops/diagnoses/{runId}/cancel'),
              CONCAT('run:', p_run_id, ':cancel:2'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      SET v_code = 'CANCEL_REQUESTED';
      SET v_reason = '取消位已递到 CANCELLING(6) ⇒ 收敛由 worker 观测后走 op=4 的 6→7';
      SET v_status = 6;
    END IF;
  ELSE
    -- v_status = 1 QUEUED：只有「从未被领取」（owner 与租约双空）才由本口当场收敛
    UPDATE mall.ops_diagnosis_run
       SET `status` = 6, `last_event_seq` = `last_event_seq` + 1
     WHERE id = p_run_id AND `status` = 1
       AND `worker_owner` IS NULL AND `lease_until` IS NULL;
    SET v_rc = ROW_COUNT();
    IF v_rc = 0 THEN
      SET v_code = 'CONFLICT';
      SET v_reason = '条件更新 0 行（并发里已被领取，或 QUEUED 却已带 owner/租约的畸形行 ⇒ 交恢复面）';
    ELSE
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_seq + 1, 'run_cancelling', p_actor,
              JSON_OBJECT('actor', p_actor, 'from_status', 1, 'trigger', 'ops_request_cancel'));
      SET v_ev_rc = ROW_COUNT();
      UPDATE mall.ops_diagnosis_run
         SET `status` = 7, `finished_at` = NOW(), `last_event_seq` = `last_event_seq` + 1
       WHERE id = p_run_id AND `status` = 6;
      SET v_new_seq = v_seq + 2;
      INSERT INTO mall.ops_diagnosis_event (run_id, seq, event_type, agent_id, payload)
      VALUES (p_run_id, v_new_seq, 'run_cancelled', p_actor,
              JSON_OBJECT('actor', p_actor, 'reason', '取消请求到达时无人领取 ⇒ 本口当场收敛'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      INSERT INTO mall.ops_audit_event
            (incident_id, actor, `action`, before_state, after_state, detail, event_key)
      VALUES (v_incident, p_actor, 'CANCEL', '1', '7',
              JSON_OBJECT('run_id', p_run_id, 'trigger', 'POST /ops/diagnoses/{runId}/cancel',
                          'converged_by', 'ops_request_cancel'),
              CONCAT('run:', p_run_id, ':cancel:1'));
      SET v_ev_rc = v_ev_rc + ROW_COUNT();
      SET v_code = 'CANCELLED_UNSTARTED';
      SET v_reason = 'QUEUED 无在途持有者 ⇒ 6 与 7 同事务提交（⛔ 不留谁也收不了口的 CANCELLING 死档）';
      SET v_status = 7;
    END IF;
  END IF;

  SELECT v_code AS result_code, v_reason AS reason, p_run_id AS run_id,
         v_status AS actual_status, v_owner AS actual_owner, v_lease AS actual_lease_until,
         v_new_seq AS event_seq, v_rc AS affected_rows, v_ev_rc AS event_rows,
         CASE v_status WHEN 1 THEN 'QUEUED' WHEN 2 THEN 'RUNNING' WHEN 3 THEN 'DONE'
                       WHEN 4 THEN 'FAILED' WHEN 5 THEN 'INSUFFICIENT_EVIDENCE'
                       WHEN 6 THEN 'CANCELLING' WHEN 7 THEN 'CANCELLED' ELSE NULL END AS status_name;
END$$
DELIMITER ;
```

**授权账本新增五行（`§2 先撤` 三行 + `§6 后授` 两行，逐字）**

```sql
('revoke', 'R-65', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_reader'@'%'")
('revoke', 'R-66', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_writer'@'%'")
('revoke', 'R-67', "REVOKE EXECUTE ON PROCEDURE mall.ops_request_cancel FROM 'ops_writer_admin'@'%'")
('grant', 'G-77', "GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_definer'@'%'")
('grant', 'G-86', "GRANT EXECUTE ON PROCEDURE mall.ops_request_cancel TO 'ops_writer_admin'@'%'")
```

- `G-77`（定义者自授）⛔ 漏不得：本仓实测「例程的定义者自己没有 EXECUTE ⇒ 任何调用者含 root 都报 1370」。
- `G-86` 给 `ops_writer_admin` ⇒ 与 `G-83`/`G-84` 同族（「权限收紧之后必须留一条 admin 侧合法入口」）。四枚运行/定义账号口令⛔ 不动（`CREATE USER IF NOT EXISTS` + 占位符未替换 ⇒ 只跳过建号）。
- `R-65/66/67` 跑在 §2，此刻第 8 枚过程尚未创建 ⇒ 按脚本既有口径落进容错集 **1403「无此项授权」** 并逐行记账（与 R-50~R-62 同形制，⛔ 不是错误）。

| 执行件 | 字节 | sha256 | 说明 |
|---|---|---|---|
| 改前 `document/sql/upgrade-ops-user.sql` | 137,857 | `3a4c109fd11dbb90…` | = HEAD blob（`git cat-file blob` 逐字节，纯 LF） |
| 改后 `document/sql/upgrade-ops-user.sql` | 146,983 | `b1320a3738d44daa…494c14d9` | 新增 §3.8 + 账本五行 + §5-③ 对照表一行 + 四处计数钉 + 头注对象计数与回滚逆序 |

**对象集**：现库 `mall` 由 **7 枚例程（6 过程 + 1 函数）→ 8 枚（7 过程 + 1 函数）**；表 **95 枚不变**；账号 **4 枚不变**。
**变化面**：只新增一枚 `SQL SECURITY DEFINER` 过程 + 它的 EXECUTE 授权；⛔ 改任何既有例程的定义、⛔ 动任何表与列、⛔ 动任何口令。
**回滚**（逆序清单见脚本头注）：`DROP PROCEDURE mall.ops_request_cancel;` 即回到改前对象集（连带它的 `R/G` 授权消失，重灌 HEAD 脚本可整批重建）；
兜底 = 步①那份 `H:\mall-cloud-backup\daily\2026-10-17\mall-2026-10-17.sql.gz`（**08:26:36 / ok=5 fail=0 skip=0 / exit 0 / 101,721 B / 对象数 95**）。

## MO-D104-PRIV · `ops_writer_admin` 对 `oms_order` 补列级 SELECT（授权修缺 · D92 第十一轮）· 2026-10-17

**为什么需要**：人工报障口 `POST /ops/incidents` 解析 `order_sn` 的第一跳是 `SELECT id FROM oms_order WHERE order_sn = ?`（`OpsIncidentController.java:269`），而 `G-40~G-51` 只覆盖 `ops_*` 表 ⇒ `ops_writer_admin` 对 `oms_order` 无任何 SELECT。真账号判据先行实测（2026-10-17 23:10）：`1142 SELECT command denied to user 'ops_writer_admin'@'172.17.0.1' for table 'oms_order'`。与 G-52/G-85 同族，方向是**读**（收紧之后没留合法读口）。

**授权面 = 报障口的真实读面，恰好两列**：`id`（选择列）+ `order_sn`（WHERE 列）；⛔ 表级 SELECT、⛔ `SELECT *`/全列。反向对照 = 同表 `member_username` 仍 `1143`（证明不是顺手放开整表）。

**账本（`document/sql/upgrade-ops-user.sql`，逐字）**

```sql
('revoke', 'R-68', "REVOKE SELECT (id, order_sn) ON mall.oms_order FROM 'ops_writer_admin'@'%'")
('grant',  'G-87', "GRANT SELECT (id, order_sn) ON mall.oms_order TO 'ops_writer_admin'@'%'")
```

- `R-68` 按**列名**撤（表级 `REVOKE SELECT` 不撤列级授权 —— M1 十轮 ⑩ 的同一陷阱，那边是 UPDATE、这边是 SELECT）；此刻没授过 ⇒ 1141 落容错集并记账。
- `G-87` 只授两列 ⇒ 与 `ops_*` 表的既有收紧面不冲突（`oms_order` 的 INSERT/UPDATE/DELETE 仍由 R-41 撤净）。
- 文件字节：改前 **148,772 B / sha256 `61ee096a345987c5da42d9620acaf4c85ffcc98e30fa8edf5c27371427a687c8`**（纯 LF）；改动面 = 账本两行 + §5-③ 对照表三行（两 present + 一 absent）+ 两段注。

**对象集**：不变（95 表 + 4 账号 + 7 过程 + 1 函数）；**变化面** = 一条列级 SELECT 授权（2 列）。
**回滚**：`REVOKE SELECT (id, order_sn) ON mall.oms_order FROM 'ops_writer_admin'@'%';`（回滚后人工报障的 `order_sn→id` 解析以 1142 fail-closed、不脏写；要恢复须重发 G-87）。

**执行读数（D92 步③/④，2026-10-17 23:0x）**：
- 步① 备份：`bash document/sh/local-backup.sh` **23:08 exit 0**（成功 5 / 失败 0 / 跳过 0；mysql `mall-2026-10-17.sql.gz` 102,749 B / 对象数 95=95）——改前回滚点。`cm-mongo`/`cm-minio`/`cm-es` 为取完整备份由本会话起点，用完停净。
- 步② 本登记先于执行书写（23:3x），随后发。
- 步③ 执行：`docker exec -i cm-mysql … mysql -uroot --comments … mall < .qoder-tmp/d104priv/injected.sql` ⇒ **rc=0**；`ERROR ` 行 **0**、`| FAIL` 行 **0**；自带四闸全中（`PASS 可以继续 §5` / `PASS 先撤后授` / `PASS 对照表全过` **65 行**（62+3，阳性 19）/ `PASS 登录不激活任何角色`）。账本里 `G-87` 三行（id/order_sn present、member_username absent）逐行 PASS。
- 步④ 两栏：**结构栏** —— `SHOW GRANTS FOR 'ops_writer_admin'@'%'` 现读 ``GRANT SELECT (`id`, `order_sn`) ON `mall`.`oms_order` ``；`COLUMN_PRIVILEGES` 该账号×该表**恰好 2 行**（id / order_sn，均 SELECT）；`mysql.tables_priv` 的 `Table_priv` 为**空**、`Column_priv=Select` ⇒ **无表级兜底**；既有 `ops_*` 授权面与 `R-41` 的写撤面一字未动。**内容栏** —— 起一次性容器 `mo-d104priv-verify` 还原步①那份 dump，两侧 **93/93 张基表 `COUNT(*)` + `CHECKSUM TABLE` 全等（差异 0）**（`mall` 95 个对象 = 93 基表 + 2 视图）；`oms_order` **115 行**两侧同 checksum；红线 `pms_sku_stock` **98=85/-24**、**102=99/-8** 逐字节在位。
- **真账号判据（卡行判据；口令走临时 defaults 文件，用完删）**：`CURRENT_USER()` = `ops_writer_admin@%`；**阳性** `SELECT id FROM mall.oms_order WHERE order_sn='202610080101000014'` ⇒ **285**；**反向** `SELECT member_username …` ⇒ **1143**（for column）；**写** `UPDATE …` ⇒ **1142**（for table）；既有 `SELECT COUNT(*) FROM ops_incident` ⇒ 0（旧授权未回退）。
- **现库变异（同批两发，回落用登记的 R-68/G-87）**：`REVOKE SELECT (id, order_sn) …` ⇒ 同一阳性查询 **1142**；`GRANT SELECT (id, order_sn) …` ⇒ **285**。
- 三格全 ✅ ⇒ 临时件：`mo-d104priv-verify` 已 `docker rm -f`；`.qoder-tmp/d104priv/` 留档（备份/执行 stdout/四发 IT 日志/比对脚本）；`H:\mall-cloud-backup\daily\2026-10-17\` 按 14 天保留。

## MO-M12wf · M12 跨域工作流两表 `ops_workflow_run` + `ops_workflow_step`（新表 · DDL · D92 第十二轮）· 2026-10-19

**为什么要动库**：决策 8.48 拍 **(b)**（新增两表，⛔ 不动 `ops_repair_execution` 的 `uk_ops_exec_plan`）⇒ M12 工作流的 run/step 需要持久化载体；表结构真源 = `原数据库设计 03` §3.11/§3.12（本批新写）。

**语句（零 ALTER、零 DROP、零 MODIFY；两处 `CREATE TABLE IF NOT EXISTS`）**：`document/sql/upgrade-ops-tables.sql` 尾部 §3.11/§3.12 —— 追加进**既有** ops DDL 文件（共享夹具两份脚本都点名它，⛔ 不新增第三个文件）。

**授权面（同批写进 `document/sql/upgrade-ops-user.sql` 账本）**：`ops_reader` 两表 SELECT；`ops_writer` 两表 INSERT + 步表 7 列 / run 表 7 列列级 UPDATE；`ops_writer_admin` 两表 SELECT；`ops_definer` ALL；**⛔ 任何账号无 DELETE**（步骤账只增不删）。

**回滚段**：`DROP TABLE ops_workflow_step, ops_workflow_run;`（先进后出；两表无外键、无既有数据 ⇒ 回滚无损）。

**执行读数（D92 四步，2026-10-19 08:3x~08:4x）**
- 步① 备份：`bash document/sh/local-backup.sh` **08:37 exit 0**（成功 **5** / 失败 0 / **跳过 0**；mysql `mall-2026-10-19.sql.gz` **102,748 B** / 对象数 **95=95**）—— 改前回滚点。`cm-mongo`/`cm-minio`/`cm-es` 为取完整备份由本会话起点，收口时停净。
- 步② 本登记**先于执行**书写（08:38），随后发；只动本机 `cm-mysql` 的 `mall`。
- 步③ 执行：`docker exec -i cm-mysql mysql -uroot --comments mall < .qoder-tmp/m12wf/ddl.sql` ⇒ **rc=0**，`ERROR` 行 **0**。
  - ⚠️ **首次发曾 1064**（`.qoder-tmp` 里那份切片把 §3.10 注释从中间截断）—— 该次 `rc≠0` 且**零 DDL 生效**（表数仍 10），改用「按整行起点切片」后重发成功；记在这里免得后来人以为发过一次成功。
  - 执行后 `ops\_%` 现读 = **12**；两表在 `information_schema.tables` 中均 `TABLE_ROWS=0`、`ENGINE=InnoDB`、`COLLATION=utf8mb4_unicode_ci`。
- 步④ 两栏验证：
  - **结构栏**：`OpsSchemaGuardIT`（清单 12 表 + `id/create_time/update_time` 计数 12 + `ON UPDATE` 计数 12）、`OpsAccountGuardIT`（12）、`OpsRoutineBehaviorIT`（12）**三枚全绿 63/63**；`ContainerSmokeIT#workflowTablesBuildAndAreHookedIntoSharedFixture` **1/1**（裸 8.0 容器真灌 DDL：两表存在、`uk_ops_wf_run_no` 1 枚、步骤账 2 枚唯一键、字符串列全 `utf8mb4_unicode_ci`）。
  - **内容栏**：起一次性容器 `mo-m12wf-verify` 还原步①那份 dump（**93 张基表**），与现库（**95 张**）逐表 `COUNT(*)` + `CHECKSUM TABLE` 比对 ⇒ **新增恰为 `ops_workflow_run` / `ops_workflow_step` 两张、缺失 0、93 张共有表读数不一致 0** ⇒ `CONTENT_VERDICT PASS`。红线复核：`pms_sku_stock` **98=85/-24**、**102=99/-8** 逐字节在位。比对产物 `.qoder-tmp/m12wf/sums_{now,old}.txt`。
    - ⚠️ 工装小坑（记下来）：比对脚本前两版把路径写成 `/tmp/...` 与 `/h/mall-cloud-backup/...` —— **Windows Python 不认 MSYS 路径**（bash 认），两次都是「数据取到了、写文件失败」；改仓库相对路径后一次过。
  - 三格全 ✅ ⇒ 临时件：`mo-m12wf-verify` 已 `docker rm -f`；`H://mall-cloud-backup//daily//2026-10-19//` 按 14 天保留（**本轮不删**）；`cm-mongo`/`cm-minio`/`cm-es` 为取完整备份由本会话起点，收口停净。
  - 🟡 **本批未含**：两表的**授权面**（`upgrade-ops-user.sql` 账本 8 条 GRANT）—— 该脚本 §2/§5 自带 65 行对照表与「无意外授权」判据，同批改要连改三处口径，估 40~60 min；且**现无任何代码写这两张表**（编排器未落）⇒ 授权归下一子批 `MO-M12wf-2`，届时一并跑 `OpsAccountGuardIT` 的授权矩阵判据。

## MO-M12wf-2 · 工作流两表的授权面（纯 GRANT · 10 条 · D92 第十三轮）· 2026-10-19

**为什么要动授权**：`MO-M12wf` 只建了两张表（`ops_workflow_run` / `ops_workflow_step`），四枚 ops 账号对它们**一条权限都没有** ⇒ 将来的编排器读不了也写不了（`1142` 一族）。

**语句（`document/sql/upgrade-ops-user.sql` §2 账本，**G-88~G-97**；⛔ 不动 G-40~G-87 任何一行）**

| 账号 | `ops_workflow_run` | `ops_workflow_step` |
|---|---|---|
| `ops_reader` | SELECT（G-88） | SELECT（G-89） |
| `ops_writer` | INSERT（G-90）+ UPDATE 7 列（G-92：status/current_step/outcome_code/recovery_owner/recovery_lease_until/fence/finished_at） | INSERT（G-91）+ UPDATE 7 列（G-93：status/verify_result/outcome_code/error_code/error_msg/started_at/finished_at） |
| `ops_writer_admin` | SELECT（G-94） | SELECT（G-95） |
| `ops_definer` | SELECT, INSERT, UPDATE（G-96） | SELECT, INSERT, UPDATE（G-97） |

**⛔ 四条负向**：任何账号**无 DELETE**；`ops_writer` **无表级 UPDATE**（只给列级）；`ops_writer_admin` **无写权**（与 `ops_repair_execution` 同档）；不给 `SELECT *`/全列以外的读面。

**回滚段**：`REVOKE SELECT, INSERT, UPDATE ON mall.ops_workflow_run FROM 'ops_reader'@'%','ops_writer'@'%','ops_writer_admin'@'%','ops_definer'@'%';`（step 表同形）；或整跑脚本重建（R-00a..d 先净身）。

**执行读数（D92 四步）**
- 步① 备份：**本变更不触碰库结构与数据**（纯 GRANT；且 `mysqldump` 本就不含用户/授权 —— 备份脚本头注原文「MySQL 的用户/授权带不出」）⇒ 沿用同日 **08:37 exit 0** 那份（`mall-2026-10-19.sql.gz` 102,748 B / 95 对象）。⛔ 这不是省步骤：备份对 GRANT 没有可恢复内容，回滚靠上面的 REVOKE 段。
- 步② 本登记**先于执行**书写（09:0x）。
- 步③ 执行：只发 10 条 GRANT（⛔ **不整跑脚本** —— 整跑会用占位口令重建四枚账号，把正在跑的服务打死）⇒ `docker exec -i cm-mysql mysql -uroot mall < .qoder-tmp/m12wf/grants.sql`，**rc=0**、`ERROR` 行 **0**。
- 步④ 两栏：
  - **结构栏（`SHOW GRANTS` 逐账号现读）**：`ops_reader` = 两表 `SELECT`；`ops_writer` = `INSERT, UPDATE (current_step, fence, finished_at, outcome_code, recovery_lease_until, recovery_owner, status)` on run + `INSERT, UPDATE (error_code, error_msg, finished_at, outcome_code, started_at, status, verify_result)` on step；`ops_writer_admin` = 两表 `SELECT`；`ops_definer` = 两表 `SELECT, INSERT, UPDATE`。
  - **列级读数**：`COLUMN_PRIVILEGES` 中 `ops_writer` 对两表各 **7 列**（合计 14 行），与设计逐字一致。
  - **四条负向（全 0）**：两表 `DELETE` = **0**；`ops_writer` 表级 `UPDATE` = **0**；`ops_writer_admin` 写权（INSERT/UPDATE/DELETE）= **0**。⇒「只增不删 + writer 只拿列级 + admin 只读」当场成立。
  - **脚本侧同批承重**：`OpsAccountGuardIT` **9/9 绿**（该 IT 在夹具库**整跑** `upgrade-ops-user.sql` 并现算口令 ⇒ 10 条 GRANT 的语法与账本顺序也验过，不只是现库手发成功）。
  - **门禁**：**650 / 0 / 0 / 0 / BUILD SUCCESS**。

### MO-M12wf-4b · 步表授权补两列 `plan_id` / `execution_id`（G-93 扩列 · **待现库执行**）· 2026-10-19 09:3x

**为什么**：编排器（MO-M12wf-5）建计划后要把 `plan_id`（以及执行回填的 `execution_id`）写进步行，而 G-93 原来的 7 列**不含这两个指针列** ⇒ 写必 1143。指针列是「步行与计划/执行行互链」的唯一合法写入点（反向可从 execution.plan_id 查，但正向一列搞定且幂等键唯一）。

**语句（两条，已备好 `.qoder-tmp/m12wf/grants_93ext.sql`；脚本账本 G-93 已同步扩列）**：
```sql
REVOKE UPDATE (status, verify_result, outcome_code, error_code, error_msg, started_at, finished_at) ON mall.ops_workflow_step FROM 'ops_writer'@'%';
GRANT UPDATE (status, verify_result, outcome_code, error_code, error_msg, started_at, finished_at, plan_id, execution_id) ON mall.ops_workflow_step TO 'ops_writer'@'%';
```

**✅ 补发完成（09:5x，`cm-mysql` 回到 Up healthy 后第一条命令）**：`docker exec -i cm-mysql mysql -uroot mall < .qoder-tmp/m12wf/grants_93ext.sql` ⇒ **rc=0**；现读 `SHOW GRANTS FOR 'ops_writer'@'%'` 的 step 行 = **9 列**（error_code/error_msg/execution_id/finished_at/outcome_code/plan_id/started_at/status/verify_result），`COLUMN_PRIVILEGES` 计数 **9** ⇒ **两侧差异消除**，本节从「待执行」转 ✅。

## MO-M2d · `ops_reader` 白名单扩三表（纯 GRANT · D92 第十四轮）· 2026-10-19

**为什么要动授权**：检测档 C-2/D-3/D-5 三格在 M3 时登记为 `needs_grant`（Q4(乙) 定案"只登记不硬闯"）；2026-10-19 用户拍板推翻 (乙) ⇒ 补三格规则的 SELECT 授权。C-2 走 http 对账口（`GET /internal/seckill/stock/mismatches`，MO-M2d 新增，Redis↔DB 比对无法用 SQL 表达）**不占授权**；实际需要授权的是 D-3（`sms_coupon_history`）与 D-5（`ums_member` + `ums_integration_change_history`）。

**语句（3 条 GRANT，已应用于本机 dev 库 `mall`）**：

```sql
GRANT SELECT ON mall.sms_coupon_history TO 'ops_reader'@'%';                 -- G-98
GRANT SELECT ON mall.ums_member TO 'ops_reader'@'%';                         -- G-99
GRANT SELECT ON mall.ums_integration_change_history TO 'ops_reader'@'%';     -- G-100
```

**四步读数**：① 备份 `local-backup.sh` = ok=2 fail=0 skip=3（🔴 skip 的三段 = cm-mongo/minio/es 在本批开工前就未在跑、非本批所停；本批只动 mysql 授权，mysql/nacos 两段成功；🔴 脚本期望值同批校准 95→**97**，多出的两枚 = `ops_workflow_run`/`ops_workflow_step`，出处 MO-M12wf 节）；② 本节 + `upgrade-ops-user.sql` G-98~G-100 + `原数据库设计 03` §5 三行 = 登记；③ 三条 GRANT 已应用（`SHOW GRANTS FOR 'ops_reader'@'%'` 回读 17 张表级 SELECT）；④ 验证 = `information_schema.table_privileges` 三行在场 + `OpsAccountGuardIT` **9/9**（原 `ums_member` 1142 负向例翻成阳性对照、负向例换 `pms_product`）+ 检测评测 **TP 13 / TN 1 / GAP 0**（原 GAP 3 清零）。

**回滚**：`REVOKE SELECT ON mall.sms_coupon_history, mall.ums_member, mall.ums_integration_change_history FROM 'ops_reader'@'%';`（三条各自独立；回滚后三格规则须同步退回 `needs_grant`，否则检测器 1143）。M1 验收负向例随扩授权从 `ums_member` 换为 `pms_product`（仍是"白名单外业务表 1142"的同一条性质）。

**M1 负向例变更（安全性质的对账）**：原「ops_reader 对 `ums_member` 必须 1142」这条性质随本批**解除**；替代性质 =「对 `pms_product`（及一切未点名表）仍 1142」。三表的 SELECT 是只读、且各格动作档位不变（D-5 仍 READ-ONLY/L3 ⛔ 不自动改分）⇒ 最小暴露原则未破（白名单从 11 张点到 14 张，逐表点名口径照旧）。
## MO-R2① · portal 运行时连库账号最小权限化（非 root · D92 第十五轮）· 2026-10-21

**为什么动**：R2① 的「权限绕过」格在 2026-10-20 只读盘点时确认**不成立** —— portal 基线 `mall-portal/src/main/resources/application.yml:36` 与 Nacos dev dataId `mall-portal-dev.yaml:4` 双侧都是 `username: root`。本批建独立账号 `mall_portal@'%'`，把 portal 运行时从 root 降到最小权限面。

**语句（整份脚本 `document/sql/upgrade-portal-user.sql`，10,866 B / sha256 前缀 `07c3c9d47081de7a`）**：
- 账号：`DROP USER IF EXISTS 'mall_portal'@'%'` + `CREATE USER 'mall_portal'@'%' IDENTIFIED BY '<运行时注入>'`（重跑即净身重建；⛔ 真实口令不入仓）
- 占位闸：临时过程 `portal_preflight_tmp`，口令未替换 ⇒ `SIGNAL 45000` 中止
- DML：**83 张业务表** + **4 张 portal 自身确需写的 ops 表**（`ops_audit_event` / `ops_fault_injection` / `ops_reconcile_receipt` / `ops_trade_event`），逐表 `GRANT SELECT, INSERT, UPDATE, DELETE`
- 过程：`GRANT EXECUTE ON PROCEDURE mall.ops_lock_execution_auth`（portal reconcile 的授权锁）
- 零 DDL / 零 GRANT OPTION；其余 **8 张 ops 表**（`ops_incident` / `ops_incident_evidence` / `ops_diagnosis_run` / `ops_repair_plan` / `ops_repair_execution` / `ops_diagnosis_event` / `ops_workflow_run` / `ops_workflow_step`）**零授权**
- 后置断言：`information_schema.user_privileges` 里该账号 **不得**出现 `ALL PRIVILEGES` / `GRANT OPTION`

**为什么逐表而不是库级**：MySQL 没有负授权；库级 DML 无法排除 `ops_*`。⛔ 不给 portal 任何诊断/计划/执行/事件台账的读写。

**回滚**：`DROP USER IF EXISTS 'mall_portal'@'%'`；两侧配置退回 `root`（Nacos 现值备份 `.qoder-tmp/portal-account/nacos-before.yaml`，⛔ 入仓）。

**执行读数（D92 四步）**
- 步① 备份：`document/sh/local-backup.sh` **2026-10-21 19:57:33 / exit 0 / ok=5 fail=0 skip=0**；mysql `mall-2026-10-21.sql.gz` **104,344 B / 对象 97（期望 97）**、nacos 2,855 B / dataId 7、minio 20,063,066 B / 对象 239、mongo/es 各成功。
- 步② 本节**先于执行**书写（19:5x）。
- 步③ 执行：`docker exec -i cm-mysql mysql -uroot … --comments mall < apply.sql` ⇒ **rc=0 / stderr ERROR 行 0 / 后置断言 `bad_grants=0`**。
  - **结构栏**：`mall_portal@'%'` 在场；`SHOW GRANTS` **89 行** = USAGE + **87 张表**（348 条表级 privilege = 87×4）+ **1 条过程 EXECUTE**（`ops_lock_execution_auth`）；`ALL PRIVILEGES` / `GRANT OPTION` 命中 **0**；ops 授权恰 **4 张**（audit_event / fault_injection / reconcile_receipt / trade_event），其余 **8 张 ops 零授权**。
  - **内容栏**：**95 张基础表** `CHECKSUM TABLE` 改前/改后**逐表零差异**（集合 sha256 前缀 `d05ea0b5e11bc08d`）；对象数 **97→97**；红线 `98=85/-24`、`102=99/-8`、`110=448/+5`、`229=99/+2` 逐字。
  - **活体探针**：5 条负向全 `1142 denied`（`CREATE TABLE` / `GRANT` / `ops_incident` UPDATE / `ops_repair_plan` UPDATE / `ops_diagnosis_run` SELECT）；5 条正向（`oms_order` / `pms_sku_stock` / `sms_coupon_history` 写 + `ops_audit_event`/`ops_trade_event` INSERT）全 rc=0（事务回滚，零残留）。
- 步④ 临时件：本轮用当日 `daily/` 那份当回滚点，**无额外临时备份件可删**；`H:\mall-cloud-backup\daily\2026-10-21\` 照留 14 天。

**Nacos 侧（同一批）**：`mall-portal-dev.yaml` 发布前 1,633 B / md5 `d22ae3a0` → 发布后 **1,683 B / md5 `6e33ce5c`**，`publish_resp=true`，30 s 回读**逐字节相等**；现读 `username: mall_portal`、`password: ENC(...)` 解密 == 库口令（只回布尔，⛔ 不落值）。回滚件 `.qoder-tmp/portal-account/nacos-before.yaml`。

**判据**：`OpsPortalDatasourceAccountTest` **4 格**（基线账号 / Nacos 仓库副本 / 口令占位 / 无 profile 覆盖）+ `PortalDatasourceLeastPrivilegeIT` **4 格**（业务写阳性 / 8 张敏感 ops 零写 / 零 DDL+GRANT OPTION / 生产脚本同源）。默认门禁 **727 / 0 / 0 / 0 / BUILD SUCCESS**；三模块 IT 合跑 **602 条**（admin 225 / portal 372 / search 5；首跑暴露 8 格陈旧夹具，修复后逐类复跑全绿）。


🆕 **第 25 行（补课线 L4c · 2026-10-24 · ✅ 已执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 25 | `document/sql/upgrade-ops-l4c-job-health.sql`（同形追加进 `upgrade-ops-tables.sql` §3.17） | 新表 `ops_job_heartbeat` + 3 条授权 | 任务运行账：`job_id` 主键 + `instance_id/enabled/last_started_at/last_heartbeat_at/last_success_at/deadline_at/consecutive_failures/backlog/last_error_code/last_error_at/updated_at`；writer SELECT/INSERT/UPDATE，reader/admin 只读 | ✅ **已执行 2026-10-24（本机 cm-mysql / mall）**：D92 四步——① 备份 `local-backup.sh` exit 0（5/5 段）；② 脚本先登记；③ DDL rc0：表在位、对象数 101→**102**、5 条授权行回读；④ 临时 `l4c_probe` 真账号探针：worker healthy/backlog=3、detect stale（失败计数 1）、observe missing；系统事件首次建 2 条（incident 84/85）、重复巡检 created=false（幂等）；探针行与账号清零。夹具表数 Admin 99→100、Portal 97→98；`OpsSchemaGuardIT` 9/9、`ContainerSmokeIT` 6/6、`OpsDiagnosisIT` 14/14、`OpsDashboardRuntimeIT` 5/5 | `DROP TABLE ops_job_heartbeat;`（先停 `jobs/ops_health.py` 与三个作业的心跳写入）；授权随表删除自然失效 |
| 26 | `document/sql/upgrade-ops-tables.sql` §3.19（同形追加进 `upgrade-ops-user.sql` G-123~G-125） | 新表 `ops_trace_link` + 3 条授权 | 跨 trace 持久关联：唯一键 `(source_trace_id,source_span_id,target_trace_id,relation_type,source_event_id)`；`source/target trace/span`、`object_type/object_id/order_id/run_id`、`occurred_at/observed_at/create_time/source`；writer 只 SELECT/INSERT（关系行只增不改），reader/admin 只读，门户业务账号 `mall_portal` SELECT/INSERT（MQ 写入方）；读口 `GET /ops/observability/orders/{orderId}/traces` 与 `/traces/{traceId}` | ✅ **已执行 2026-10-25 09:3x（本机 cm-mysql / mall）**：D92 四步——① 备份 `local-backup.sh` exit 0（5/5 段，MySQL 111,532 B / 102 对象）；② 本节先登记；③ DDL rc0：表在位（15 列 / 唯一键 5 列），对象数 102→**103**，4 条授权行回读（ops_writer/ops_reader/ops_writer_admin/mall_portal）；④ 临时 `trace_probe` 真账号：INSERT OK、`INSERT IGNORE` 重放 ROW_COUNT=0、UPDATE 1142 拒；探针行与账号清零。⚠️ 读口/写入方仍待 Zipkin 部署；夹具表数 Admin 101 / Portal 99 不变 | `DROP TABLE ops_trace_link;`（先停写入方）；授权随表删除自然失效 |
| 27 | `document/sql/upgrade-ops-l1c-run-trace.sql`（同形追加进 `upgrade-ops-tables.sql` §3.1 与 `upgrade-ops-user.sql` G-85） | `ops_diagnosis_run.trace_id` 列 + G-85 列级 INSERT 追加 trace_id | L1c：建 run 时记录触发请求的 W3C `traceparent`（admin 从当前 span 取，⛔ 编 ID）；后台 worker 读取后写 `ops_trace_link`（`relation_type=async_new_trace`、`run_id=run.id`、`order_id=incident.order_id`）。列可空，老代码不感知 | ✅ **已执行 2026-10-25 09:4x（本机 cm-mysql / mall）**：D92 四步——① 备份 `local-backup.sh` exit 0（5/5 段，MySQL 112,328 B / 103 对象；ES 计数期望改为 6+KB+Zipkin）；② 本节先登记；③ DDL rc0：`trace_id varchar(64) NULL DEFAULT NULL` 在位，对象数仍 **103**（加列不改表数），`SHOW GRANTS` 回读 `ops_writer_admin` 的 INSERT 列含 `trace_id`，`COLUMN_PRIVILEGES` 命中 1 行（`INSERT/trace_id`）；④ 未做真账号 INSERT 探针（该账号口令未留存，不做猜测）；以列级授权字典为准。⚠️ 运行中的 admin/mall-ai 需重启才载入新代码 | `ALTER TABLE ops_diagnosis_run DROP COLUMN trace_id;` + 重新 `GRANT INSERT (incident_id, hypotheses, missing_evidence, diagnosis, step_trace, agents, messages, model_version, queue_deadline_at, convergence_deadline_at) ON mall.ops_diagnosis_run TO 'ops_writer_admin'@'%';`（撤掉 trace_id，其余授权不变） |
| 28 | `document/sql/upgrade-ops-tables.sql` §3.18（授权同形在 `upgrade-ops-user.sql` G-120~G-122） | 新表 `ops_evidence_backlog` + 3 条授权 | 证据补偿队列：`evidence_key` 唯一幂等、`incident_id/kind/source_type/reference_id`、`payload` JSON（脱敏最小上下文）、`status ENUM(PENDING,DONE,FAILED)/attempts/last_error/created_at/updated_at`；writer SELECT+INSERT+UPDATE，reader/admin 只读 | ✅ **已执行 2026-10-26 09:5x（本机 cm-mysql / mall）**：L1g 开工真跑发现主库缺表（detect 报 `1142`、健康面 backlog=`FORBIDDEN`）⇒ ① `mysqldump --no-data` schema 快照 144,446 B 落 gitignored `.qoder-tmp`；② DDL rc0：表在位、对象数 103→**104**；③ `information_schema.table_privileges` 回读 5 行（reader SELECT / writer SELECT+INSERT+UPDATE / writer_admin SELECT）；④ detect 单跑：先 `enqueued=1 retried=1`，修 payload 解码后 `done=1`，行 1 `status=DONE`。夹具表数不变 | `DROP TABLE ops_evidence_backlog;` + 撤销 3 条授权（先停检测器补偿 drain） |

🆕 **第 29 行（剔除对话链的库侧收尾 DML · 2026-11-08 · 用户令「清行属库侧 DML」授权执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 29 | 零脚本（语句就两句，原文见"变更"栏；`mall.sql` 种子侧两行 INSERT 由 :2985-2986 与 :3166-3173 同批摘除并注记） | `ums_menu` 删 1 行 + `ums_role_menu_relation` 删关联行 | 剔除对话链（D114）后 admin 侧栏的「AI 营销助手」菜单行成死项（前端路由/页面已删，mall-admin-web commit `2604596`），按 `menu_id` 清库侧行：`DELETE FROM ums_role_menu_relation WHERE menu_id = 28;` → `DELETE FROM ums_menu WHERE id = 28;`（🔴 顺序先删授权行再删菜单行；批量按 menu_id 而不是只删 id=156，防现库存在批335 注释提过的孤儿授权行） | ✅ **已执行 2026-11-08 18:5x（本机 cm-mysql / mall，通道 = 容器内 `mysql -uroot -p"$MYSQL_ROOT_PASSWORD"`，口令不出容器）**：执行读数 = `rel_deleted=1`（(156,5,28)）、`menu_deleted=1`（(28,12,'AI 营销助手'…)）；复核 = `menu_left=0` / `rel_left=0`（按 id=28 与 menu_id=28 双向点名）；行数锚 = `ums_menu` 25→**24**、`ums_role_menu_relation` 54→**53**（各恰 −1，与执行前取证读数逐数对上）；结构栏 = 零 DDL，基表 102 + 视图 2 = 对象 **104** 与 10-26 读数一致。⚠️ 批335 注释担心的 role 7/8/9 孤儿授权行**现库不存在**（执行前只数到 156 一行）；⚠️ 已登录的 admin 会话菜单在登录态缓存里，重登录后菜单才消失（前端路由已删，就算缓存项点了也只是无组件可挂） | 从本批备份重灌两行：`INSERT INTO ums_menu VALUES (28,12,'2026-10-04 19:15:00','AI 营销助手',1,5,'aiMarketing','product-list',0);` + `INSERT INTO ums_role_menu_relation VALUES (156,5,28);`（备份件 `.qoder-tmp/d114-menu-dml/backup-ums_menu-ums_role_menu_relation.sql`，5,773 B，两表全量 dump，(28,12,'AI 营销助手'…) 与 (156,5,28) 两行 grep 实证在档） |

🆕 **第 30 行（剔除对话链的库侧收尾 DDL · 2026-11-08 · D92 四步硬序执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 30 | 零新脚本（`DROP TABLE IF EXISTS ums_member_ai_preference;` 原文先登记于此；第 9 行的建表脚本 `document/sql/upgrade-member-ai-preference.sql` 保留为历史 DDL 记录，头部已加"表已 DROP"注记） | **删表** `ums_member_ai_preference`（第 9 行建的，D43 ⑤「跨会话记忆」唯一新增表） | 对话链剔除（D114）后该表零代码读写：代码侧六处依赖（DAO/XML 三语句、ServiceImpl、两 Controller、mall-ai preference.py）已于批A/B 摘除（mall-dev `a10867c2`+`22a4a381`），IT 夹具 `it-fixture-member-ai-preference.sql` 与 `MallMysqlContainer` 装载行同批摘除（EXPECTED_TABLES 100→99）⇒ 本批按 D92 四步走：① `document/sh/local-backup.sh` exit 0 / 5 段全过（`H:\mall-cloud-backup\daily6-11-08\`，MySQL dump 180,868 B 含本表 3 行 + 5 列 + uk）→ ② 语句先登记于此再发 → ③ 双栏验证（结构栏 `information_schema` 命中 0 + 对象数 104→103；数据栏门禁 `mvn -o test` 786 不回退）→ ④ 本批备份**保留**（今天 daily/ 照旧 14 天；被删 3 行画像数据的唯一回滚物） | ✅ **已执行 2026-11-08 19:0x（本机 cm-mysql / mall，通道 = 容器内 `$MYSQL_ROOT_PASSWORD`，口令不出容器）**：D92 四步逐格——① 备份 `local-backup.sh` exit 0 / **5 段全过失败 0**（mysql 180,868 B 含本表 3 行 / nacos 7 dataId / mongo / minio 239 对象 / es 12 索引）⇒ 执行前顺手把脚本两处过期期望校准（MySQL 对象数 103→104：第 28 行落表时没回来校准；ES 期望改分类动态计数 +ops-logs-*，按日索引不再假红）；② 本行先登记后发；③ 结构栏 = `information_schema` 命中 **0**、对象数 **104→103**；数据栏 = 门禁 `mvn -o test` **786 逐数一致 / BUILD SUCCESS / 31.599s** 不回退；④ 备份保留（今日 daily/ 14 天 + 被删 3 行画像的唯一回滚物）；⚠️ 顺带：本表自 10-04 后再无写入（批A 已摘唯一写入方），3 行画像（member 12/1000013/1000014）是导购测试期遗留，随表销毁、dump 里有底 | 重灌两步：按第 9 行脚本重建表（或从今日全量 dump 取该表段）→ 重插 3 行（`member_id` 12/1000013/1000014 的 preferences JSON 原文在上面的删前取证与今日 dump 里）。🔴 回滚前先想清楚：代码读/写口已全摘，重灌后这张表没有写入方，只是历史数据存档 |

🆕 **第 31 行（P3-2 告警发件箱新表 · 2026-11-21 · D92 四步硬序执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 31 | `document/sql/upgrade-ops-tables.sql` §3.20（授权同形在 `upgrade-ops-user.sql` G-126~G-128） | 新表 `ops_alert_outbox` + 3 条授权 | 告警发件箱（P3-2）：`dedup_key` 唯一幂等（重放 INSERT 幂等）、`alert_type/incident_id/payload` JSON（脱敏最小上下文）、`status ENUM(PENDING,SENT,DEAD)`（DEAD=死信，重试耗尽人工兜底）、`attempts/next_attempt_at`（失败退避调度）、`channel`（webhook/log 兜底）、`last_error/last_error_at/sent_at`、`created_at/updated_at`；writer SELECT+INSERT+UPDATE，reader/admin 只读；⛔ 不给 DELETE——分发器带走后行即审计账 | ✅ **已执行 2026-11-21（本机 cm-mysql / mall，通道 = 容器内 `$MYSQL_ROOT_PASSWORD`，口令不出容器）**：D92 四步——① 备份 `local-backup.sh` **exit 0 / 5 段全过失败 0**（mysql 180,887 B 含对象数 103 / nacos 7 dataId / mongo / minio 239 对象 / es；⇒ 顺带修脚本一处静默缺陷：#30 只把注释校准到 103、`[ "$n" = 104 ]` 校验值漏改 ⇒ 首跑 exit 1 假红，校准 104→103 后重跑 exit 0，落表当批再校准回 104 指回本行）；② 本行先登记后发；③ 结构栏 = 对象数 **103→104**、表在位 **14 列**逐列与登记原文一致、唯一键 `PRIMARY(id)`+`uk_ops_alert_outbox_key(dedup_key)`、`table_privileges` 回读 **5 行**（writer SELECT+INSERT+UPDATE / reader SELECT / writer_admin SELECT）；数据栏 = 关键五表行数 DDL 前后逐数一致（incident 66 / diagnosis_run 26 / incident_evidence 177 / evidence_backlog 4 / job_heartbeat 4，dump 折算与现库对上）+ 新表 **0 行**；门禁 pytest **1199+33**（代码批同批跑，见 P3-2 代码批）；④ 本批备份即当日 `daily/`（保留 14 天），无额外临时备份件 | `DROP TABLE ops_alert_outbox;` + 撤销 3 条授权（先停分发器 drain；行是审计账，回滚即弃账，无业务数据依赖） |

🆕 **第 32 行（P4-2b 积分明细账期初封账 DML · 2026-11-22 · D92 四步硬序执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 32 | 零脚本（DML 原文登记于"变更"栏；`mall.sql` 的 `source_type` 列注释同批加注 2/3/4 新枚举） | `ums_integration_change_history` 补期初行（数据 DML，零 DDL） | 积分明细账启用（P4-2b）时的存量封账：为「integration≠0 且零明细」的会员（恰为 D5 `POINTS_LEDGER_MISSING` 命中集）各补一行期初建账——`change_type` 按余额方向（0正/1负）、`change_count=ABS(integration)`、`operate_man='mall-ops'`、`operate_note='期初建账：P4-2b 明细账启用前的存量余额，无逐笔历史（D5 存量缺口封账）'`、`source_type=4`（新枚举，`IntegrationChangeSource.OPENING_BALANCE`）。原文：`INSERT INTO ums_integration_change_history (member_id, change_type, change_count, operate_man, operate_note, source_type, create_time) SELECT id, IF(IFNULL(integration,0) > 0, 0, 1), ABS(IFNULL(integration,0)), 'mall-ops', '期初建账：P4-2b 明细账启用前的存量余额，无逐笔历史（D5 存量缺口封账）', 4, NOW() FROM ums_member WHERE IFNULL(integration,0) <> 0 AND NOT EXISTS (SELECT 1 FROM ums_integration_change_history h WHERE h.member_id = ums_member.id);` | ✅ **已执行 2026-11-23 06:5x（本机 cm-mysql / mall，通道 = 容器内 `$MYSQL_ROOT_PASSWORD`，口令不出容器）**：D92 四步——① 备份 `local-backup.sh` **exit 0 / 5 段全过失败 0**（mysql 181,332 B 含对象数 104 / nacos 7 dataId / mongo / minio 239 对象 / es 结构；⇒ 即当日 `daily/`，照旧保留 14 天，无额外临时备份件）；② 本行先登记后发（变更栏原文逐字执行）；③ 结构栏 = 零 DDL、结构零变化；数据栏 = **D5 命中 4 名会员（id 1 / 11 / 1000034 / 1000040）各补 1 行期初行**：明细行 0→4、逐行 `change_count=ABS(integration)`（3900/5000/3788/87124）与 `change_type` 按方向全对上（四名余额皆正 ⇒ type=0 增加）、`operate_man='mall-ops'` / `source_type=4` 逐行现证、`ums_member` 行数 46 与四名会员余额执行前后逐值不变；**D5 命中 4→0 清零达成**；同批门禁 786 全绿 + `PointsLedgerIT` 4/4（见 P4-2b 代码批）；④ 备份件即当日 daily/ 照旧保留 | `DELETE FROM ums_integration_change_history WHERE source_type = 4 AND operate_man = 'mall-ops';`（未触发；期初行可精确点名；增量行由应用写入不受影响） |
| 33 | `document/sql/upgrade-ops-tables.sql` §3.21（授权同形在 `upgrade-ops-user.sql` G-129~G-131） | 新表 `ops_trace_span`（观测 trace span，P5-1）+ 3 条授权 | **从现有表派生、不埋点**的展示面表：`trace_kind ENUM(ORDER,AGENT_RUN,REPAIR_PLAN)` + `trace_id`（订单号/run_id/计划号）+ `span_name`（阶段词表）+ `parent_span_id` + `span_index`（展示序）+ `start_time/end_time` + `status ENUM(PENDING,OK,SKIPPED,MISSING,FAILED)`（⛔ 缺段明示不造假时间）+ `source_ref`（来源行表+键，禁业务载荷）+ `derived_at`；唯一键 `uk_ops_trace_span(trace_kind,trace_id,span_name)`（重派生 UPSERT 幂等）+ 展示索引 `idx_ops_trace_span_trace`；writer SELECT+INSERT+UPDATE（派生器 UPSERT），reader/admin 只读；⛔ 不给 DELETE——span 行是派生审计，重派生走 UPSERT 不删行 | ✅ **已执行 2026-11-23 07:3x（本机 cm-mysql / mall，通道 = 容器内 `$MYSQL_ROOT_PASSWORD`，口令不出容器）**：D92 四步——① 当场新备份 `local-backup.sh` **exit 0 / 5 段全过失败 0**（mysql 181,479 B 含对象数 104——比 06:47 那份多 147 B = #32 期初 4 行，数字自洽；即当日 daily/）；② 本行先登记后发（§3.21 原文逐字 + G-129~131 逐字）；③ 结构栏 = 表在位、**11 列**逐列与登记一致、`uk_ops_trace_span(trace_kind,trace_id,span_name)` 3 列、`idx_ops_trace_span_trace` 在位、`table_privileges` 回读 **5 行**（writer SELECT+INSERT+UPDATE / reader SELECT / writer_admin SELECT）+ 关键表行数对备份零漂移；数据栏 = 新表 **0 行**（派生器活体后 10 行/2 trace：完整单 4 OK+1 PENDING、关闭单 1 OK+4 SKIPPED 缺段明示、幂等复跑 written=5 不变——见 P5-1 代码批）+ 门禁 pytest **1230+33**；④ 备份件即当日 daily/ 照旧保留 | `DROP TABLE ops_trace_span;` + 撤销 G-129~G-131 三条授权（表是派生面，删表即弃展示数据，无业务数据依赖；派生器停跑即可） |
| 34 | `document/sql/upgrade-ops-manual-draft-plan.sql` | 新过程 `ops_manual_draft_plan` + definer 9 列 INSERT（G-102 同形）+ 两条 EXECUTE | P1-2 人工建计划受控入口：`SQL SECURITY DEFINER`；只读 `ops_incident` 状态并检查活动态（1/2/3/5；不加锁，版本唯一键与活动计划唯一键兜底并发）；版本在过程内重算；只插 9 个允许列，状态默认 `PLAN_READY`；活动计划唯一键冲突返回 `ACTIVE_PLAN_EXISTS`；不写审批字段、不改旧行、不删行；定义者补本过程必需的 9 列 INSERT；只把 EXECUTE 授给 `ops_writer`，⛔ 不回授运行账号 `ops_repair_plan` INSERT | ✅ **已执行并真栈验证（2026-11-25，原生 MySQL 3307 / mall）**：D92 步① 全量 dump `H:\mall-cloud-backup\daily\2026-11-25\mall-2026-11-25-before-ops-manual-draft.sql.gz`（184,540 B，gzip 通过，sha256 `0bc36d4ebb963f26…`）；步② 脚本与本行先登记；步③ 重建过程并补 definer 9 列 INSERT（G-102 同形）+ 两条 EXECUTE；结构栏 = 过程 `DEFINER=ops_definer@%`、writer 对 plan 仍只有 SELECT + EXECUTE、过程体无审批字段/UPDATE/DELETE/FOR UPDATE；内容栏 = 103 表 checksum 清理后 **102 张零差异**，唯一差异 `ums_admin_login_log` 为真登录审计增量；步④ 真栈 plan 76 = PLAN_READY/审批字段 NULL/audit_written=true，同键重放仍 76，新键重复提交 409；测试事件/计划/证据/审计全清 0；pytest 1247 passed/33 skipped，Java 门禁 813；daily 备份保留 14 天，无额外临时件 | `DROP PROCEDURE IF EXISTS mall.ops_manual_draft_plan; REVOKE EXECUTE ON PROCEDURE mall.ops_manual_draft_plan FROM 'ops_writer'@'%'; REVOKE EXECUTE ON PROCEDURE mall.ops_manual_draft_plan FROM 'ops_definer'@'%'; REVOKE INSERT (incident_id, version, action, preconditions, params, risk_level, risk_hint, reason, created_by) ON mall.ops_repair_plan FROM 'ops_definer'@'%';`（过程删除即清 procs_priv；mall-ai 改回旧代码会再次暴露直插被拒，故回滚时同时回退代码） |
| 35 | 零脚本（DML 原文登记于此：`INSERT INTO ums_resource (id,create_time,name,url,description,category_id) VALUES (33,NOW(),'运维审批','','MallOps 修复计划批准',7),(34,NOW(),'运维执行','','MallOps 修复计划执行与运维写口',7); INSERT INTO ums_role_resource_relation (id,role_id,resource_id) VALUES (286,5,33),(287,5,34);`） | `ums_resource` / `ums_role_resource_relation`（数据 DML，零 DDL） | R2 方案 A：把 ops 审批/执行从营销资源位拆成两个独立资源位（分类=其他模块 7），绑定 macro（admin id=4 / role id=5）。前置核对：mall 105 表、`ums_resource` max(id)=32、`ums_role_resource_relation` max(id)=285、同名资源 0 行 | ✅ **已执行 2026-12-01（原生 MySQL 3307 / mall）**：① 备份 `H:\mall-cloud-backup\daily\2026-12-01\mall-native-r2-before.sql`（1,318,273 B，dump exit 0；本机无 gzip，未压缩原件）；② DML 先登记后发；③ 结构栏零 DDL；数据栏回读资源行 `33 运维审批 7` / `34 运维执行 7`、绑定行 `286 5 33` / `287 5 34`、同名计数 2；④ 备份保留。🟡 登录权限串（macro 重新登录含两个新名字）待 admin 重启后验证 | `DELETE FROM ums_role_resource_relation WHERE id IN (286,287); DELETE FROM ums_resource WHERE id IN (33,34);`（先备份再删）。🔴 仅删资源**不会撤销已登录会话**（权限串在登录时写入 Session，见 `UmsAdminServiceImpl.java:115-119`）⇒ 回滚后必须重启 admin 或强制相关账号下线 |
| 36 | `document/sql/upgrade-ops-tables.sql` §3.22（授权同形在 `upgrade-ops-user.sql` G-132~G-134） | 新表 `ops_ai_rate_bucket` 用于 mall-ai 会员级共享限流桶 | 多实例限流档（`mall.ai.rate-limit.backend=mysql`）：主键 `(member_id, window_start)`；计数用 `INSERT ... ON DUPLICATE KEY UPDATE request_count = LAST_INSERT_ID(request_count+1)` 数据库原子自增；`window_start` 按整窗对齐（数据库时钟）；旧窗口由 store 按概率有界清理（保留 24 小时）；ops_writer SELECT/INSERT/UPDATE/DELETE（DELETE 只服务旧窗口清理），reader/admin 只读 | ✅ **已执行 2026-12-06 13:5x（原生 MySQL 3307 / mall，通道 = DPAPI root 口令经子进程环境变量，口令不出脚本）**：D92 四步——① 当场备份 = 原生 `mysqldump --single-transaction --routines --triggers --databases mall`，**1,318,975 B**、dump 内含 `CREATE TABLE ops_alert_outbox` 实证，落 `H:\mall-cloud-backup\daily\2026-12-06\mall-before-ai-rate-2026-12-06.sql`（当天 daily 保留 14 天）；② 本行先登记后发；③ 结构栏 = 对象数 **105→106**（基表 103→104 + 视图 2）、4 列逐列与登记一致、主键 `(member_id,window_start)` 与 `idx_ai_rate_window` 在位、`table_privileges` 回读 **6 行**（ops_writer SELECT/INSERT/UPDATE/DELETE、ops_reader SELECT、ops_writer_admin SELECT）；数据栏 = 关键七表行数对备份零漂移（incident 82 / run 39 / plan 23 / execution 19 / member 46 / order 152 / alert_outbox 0）、sku 98/102 证据值仍 `-24`/`-8`、原子计数探针同会话两次 upsert 的 `LAST_INSERT_ID` 依次 **1→2**、测试行删除后新表 **0 行**、pytest **1286 passed / 33 skipped**；④ 临时探针与临时 dump 留在 `.qoder-tmp/d92-ai-rate/`（gitignored），daily 备份保留 14 天。⚠️ 现行 `local-backup.sh` 是迁移前 Docker 栈的备份路径（其对象数期望 104 属于 cm-mysql 冻结状态，本批未改）；原生主库的现行备份路径见 `docs/operations/native-primary-docker-backup.md` | `DROP TABLE ops_ai_rate_bucket;` + 撤销 G-132~G-134 三条授权（先把 `mall.ai.rate-limit.backend` 切回 `memory`；桶只是计数，删表零业务数据损失） |

🆕 **第 37 行（C-P3 真实落库单条权限补齐 · 2026-12-09 · 已执行；受控调用仍有范围外定义者阻塞）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 37 | `document/sql/upgrade-ops-detect-execute-grant.sql`；新建环境的标准覆盖由既有 `upgrade-ops-user.sql` G-107 与 `upgrade-ops-l1a-detect-upsert.sql` 提供 | 权限 `mall.ops_detect_upsert_incident` → `ops_writer@%` | 仅补一条缺失权限：`GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_writer'@'%';`。⛔ 不改过程，⛔ 不重写或收敛其他授权，⛔ 不新增表，⛔ 不修改业务数据 | ✅→🟡 **2026-12-09 20:20（本机原生 MySQL `xing:3307` / `mall`，数据目录 `E:\java-agent\mall-native\mysql\data`）**：D92 步① 当场备份 `H:\mall-cloud-backup\daily\2026-12-09\mall-native-before-cp3-execute-20261209-201941.sql`，**1,395,676 B**，SHA-256 `06AB79B81D3FA064AA335E385459095738E0999CB680C97B1301886A7E7499A7`；文件含 104 个 `CREATE TABLE`、目标过程定义和 `Dump completed`。步② 本行及单条脚本先登记后发。步③ 授权前 `ops_writer` 的 `SHOW GRANTS` 无目标过程且 `mysql.procs_priv` 为 **0 行**；最小 GRANT 退出 0 后为 **1 行 Execute**，`SHOW GRANTS` 现证 `GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO ops_writer@%`。结构/数据栏 = 对象 **106（104 基表 + 2 视图）不变**；执行前后全部 **104/104** 张基表 `CHECKSUM TABLE` 零差异；受控指纹 `cp3-grant-probe-20261209-2021` 在 `ops_incident` 中新增 **0 行**。受控调用以真实 `ops_writer@%` 连接后已通过调用者权限检查，但 MySQL 继续以 **1370** 拒绝，报错对象变为定义者 `ops_definer@%`；现读其 `SHOW GRANTS` 也没有目标过程的 EXECUTE。该第二处权限不在 owner 批准的单条范围内，本行**未擅自补授**，故 C-P3 正式落库仍待测试复验前单独授权决策与处理 | `REVOKE EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident FROM 'ops_writer'@'%';` |

🆕 **第 38 行（C-P3 定义者权限补齐 · 2026-12-10 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 38 | `document/sql/upgrade-ops-detect-execute-grant.sql`；新建环境的标准覆盖仍由既有 `upgrade-ops-user.sql` G-106 提供 | 权限 `mall.ops_detect_upsert_incident` → `ops_definer@%` | 仅新增一条缺失权限：`GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO 'ops_definer'@'%';`。原因：`ops_writer` 的 EXECUTE 已生效，但该 `SQL SECURITY DEFINER` 过程继续由定义者 `ops_definer@%` 执行，现库调用因此报 **1370**。⛔ 不改过程、账号、表结构或业务数据，⛔ 不新增任何其他授权 | 🟡 **单条授权已执行，C-P3 仍未完成；2026-12-10 16:08~16:14（本机原生 MySQL `8.0.40:3307` / `mall`）**：D92 步① 当场备份 `H:\mall-cloud-backup\daily\2026-12-10\mall-native-before-cp3-definer-execute-20261210-160847.sql`，**1,400,749 B**，SHA-256 `277C9768D3C1E14D967514DFA69697A28F5E157943130F5DB820814CD3AD8CD9`；含 104 个 `CREATE TABLE`、目标过程定义和 `Dump completed`。步② 本行与脚本新增语句先登记后，只执行这一条 GRANT，MySQL 返回码 **0**。步③ 前后对象数均为 **106 = 104 基表 + 2 视图**；104/104 张基表 `CHECKSUM TABLE` 前后摘要同为 `DF23FC5D57152BFEBA43094134179BFD7C5E7DD4353C3FF2EB7A6E6B0D5BBC3D`；过程 `SHOW CREATE` 前后摘要同为 `7E52CE7B67845D33CCBFD2AC0360C9D0B2CB5F61537376D2EB5FEC4C372ED1D2`。`ops_writer` 的 `SHOW GRANTS` 完全未变；`ops_definer` 只新增 `GRANT EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident TO ops_definer@%`；`mysql.procs_priv` 由 **3 行增至 4 行**，新增行恰为 `% / mall / ops_definer / ops_detect_upsert_incident / PROCEDURE / Execute`，无删除行。授权前后完整证据分别为 `H:\mall-cloud-backup\daily\2026-12-10\cp3-definer-before.json` 与 `...\cp3-definer-after.json`。步④ 受控调用使用真实 `ops_writer@%`，在显式事务中执行 `CALL mall.ops_detect_upsert_incident(...)`：已不再报 **1370**，证明本次授权越过原阻塞；过程随后报 **1142**，`ops_definer@%` 对 `mall.ops_incident` 缺少过程内部所需的 INSERT/UPDATE。该额外权限漂移不在本次批准范围，只登记为风险，未补授。捕获 1142 后事务仍处于打开状态，`rollback()` 已成功执行；唯一测试指纹 `cp3-definer-probe-20261210161417-3138e7` 在调用前后均为 `ops_incident 0 / evidence 0`，现存全部 `cp3-definer-probe-%` 测试事件也为 **0 行**。C-P3 正式落库仍未完成，后续须由 owner 另行决定是否处理定义者表权限缺口 | `REVOKE EXECUTE ON PROCEDURE mall.ops_detect_upsert_incident FROM 'ops_definer'@'%';` |

🆕 **第 39 行（C-P3 定义者列级写权限补齐 · 2026-12-10 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 39 | `document/sql/upgrade-ops-detect-execute-grant.sql`；新建环境的标准覆盖由既有 `upgrade-ops-user.sql` G-101、G-105 与 `upgrade-ops-l1a-detect-upsert.sql` 提供 | 目标库 `mall`；账号 `ops_definer@%`；表 `mall.ops_incident`、`mall.ops_incident_evidence` | 经 owner 明确批准，只补过程执行所需的三个缺项：`ops_incident` 的 9 列 INSERT、2 列 UPDATE，以及 `ops_incident_evidence` 的 6 列 INSERT。⛔ 不授予整表 INSERT/UPDATE、DELETE、DDL、库级权限或其它账号权限 | ✅ **三条授权已执行并完成真账号回滚验证；2026-12-10 16:29~16:34（本机原生 MySQL `8.0.40:3307` / `mall`，数据目录 `E:\java-agent\mall-native\mysql\data`）**：D92 步① 当场新备份 `H:\mall-cloud-backup\daily\2026-12-10\mall-native-before-cp3-definer-write-grants-20261210-162933.sql`，**1,400,749 B**，SHA-256 `B11FB530353234DC21E97D562FB92967C0AA8CE02FB306FCFD60A1648D57A05E`；含 104 个 `CREATE TABLE`、目标过程定义和 `Dump completed`。步② 本行与脚本先登记后，逐条执行三条 GRANT，MySQL 返回码均为 **0**。步③ 前后对象数均为 **106 = 104 基表 + 2 视图**，104/104 张基表校验和摘要同为 `DF23FC5D57152BFEBA43094134179BFD7C5E7DD4353C3FF2EB7A6E6B0D5BBC3D`，过程定义摘要同为 `7E52CE7B67845D33CCBFD2AC0360C9D0B2CB5F61537376D2EB5FEC4C372ED1D2`；实际权限集合**只新增 17 个列级行**（incident INSERT 9 + UPDATE 2、evidence INSERT 6），**删除 0 行**；原两表表级 SELECT 保留，`ops_reader`、`ops_writer`、`ops_writer_admin` 的授权不变，`mysql.procs_priv`、`mysql.db`、`global_grants`、角色关系均不变。授权前后完整证据分别为 `H:\mall-cloud-backup\daily\2026-12-10\cp3-definer-write-grants-before.json` 与 `...\cp3-definer-write-grants-after.json`。步④ 真实 `ops_writer@%` 在显式事务中调用过程成功，返回 `UPSERTED / created=1 / evidence_inserted=2 / evidence_total=2`，没有出现 **1370** 或 **1142**；随后执行 `ROLLBACK`，唯一指纹 `cp3-definer-write-probe-20261210163337-b1fd57` 前后事件/证据均为 **0/0**，现存全部 `cp3-definer-write-probe-%` 测试事件也为 **0**。C-P3 任务栏不因本行完成自动改状态 | `REVOKE INSERT (incident_no, fingerprint, type, severity, order_id, order_sn, title, detected_at, source) ON mall.ops_incident FROM 'ops_definer'@'%'; REVOKE UPDATE (last_seen_at, detect_count) ON mall.ops_incident FROM 'ops_definer'@'%'; REVOKE INSERT (incident_id, source_type, reference_id, payload, observed_at, collected_by) ON mall.ops_incident_evidence FROM 'ops_definer'@'%';` |

🆕 **第 40 行（Ops 四账号授权缺口收敛 · 2026-12-10 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 40 | `document/sql/upgrade-ops-authz-converge.sql`；新建环境的标准目标集合仍由既有 `upgrade-ops-user.sql` G-20/G-21/G-24/G-27/G-40/G-41/G-42/G-45/G-47/G-48/G-52/G-61/G-64/G-70~G-77/G-80~G-85/G-87/G-92/G-93 等对应项覆盖 | 目标库 `mall`；账号 `ops_writer@%`、`ops_writer_admin@%`、`ops_definer@%`；`ops_reader@%` 本批零新增 | 经 owner 明确批准，只执行只读审计报告第 7 节列出的 **34 条 GRANT**，展开为 **122 条列级权限 + 18 条例程/函数 EXECUTE = 140 项**。列级写不提升为整表写，例程只给目标账号 EXECUTE；⛔ 不执行 REVOKE、不改账号/对象/业务数据，⛔ 不授予库级、全局、DDL、角色或目标外权限 | ✅ **2026-12-10 19:21~19:38（本机原生 MySQL `8.0.40:3307` / `mall`，`E:\java-agent\mall-native\mysql\conf\my.ini` 指向 `E:\java-agent\mall-native\mysql\data`）**：D92 步① 当场全量 dump `H:\mall-cloud-backup\daily\2026-12-10\mall-native-before-ops-authz-converge-20261210-192134.sql`，**1,461,029 B**，SHA-256 `5B7739B35A694C27EA29CCE7BD75098503B1B13C11E1C07DFBF8024CCFCEC6A5`，含 **104** 个 `CREATE TABLE` 与 `Dump completed`。步② 本行与专用增量脚本先登记，再按报告顺序逐条执行 34 条 GRANT；每条 rc=0 且立即回读无缺项，未执行 REVOKE。步③ 授权前/后/复测后证据分别见 `H:\mall-cloud-backup\daily\2026-12-10\ops-authz-converge-before-20261210-192300.json`、`ops-authz-converge-after-20261210-193000.json`、`ops-authz-converge-final-20261210-194000.json`：缺口 **140→0**；实际新增恰 **140**、目标外新增 **0**、删除权限 **0**；表级权限保持 **102**，列级 **26→148**，`mysql.procs_priv` **4→22**；对象保持 **106 = 104 基表 + 2 视图**，104/104 张基表校验和汇总摘要前后同为 `F09A8C59A1FA6A6FEC17EB774C06D50A9FB12292B4385500C069A4EAFDF7FF02`。步④ 真账号受控复测 `H:\mall-cloud-backup\daily\2026-12-10\ops-authz-capabilities-20261210-193500.json`：reader 白名单读成功且写/调用被拒；writer/admin 的已登记读写面与事务回滚 **103/103**；writer 领取→预算→事件→证据→草稿→收口、admin 迁移/批准/取消、定义者表写与摘要函数等成功路径 **5/5**，无效 ID 权限入口 **8/8**，测试夹具残留 **0**；`ops_definer@%` 保持锁定，只以 `SHOW GRANTS`、`mysql.*` 和定义者过程实跑验证。19:38:13 `mysqladmin shutdown` rc=0，`mysqld.exe` 进程 0 个，3307/8080/8848/9848 均无监听 | **旧版回归**：按新增脚本内相反顺序逐条执行 **34 条注释形态 REVOKE**，只撤本批新增项，不碰执行前已有权限；随后应回读为表级 **102** 不变、列级 **148→26**、`mysql.procs_priv` **22→4**、目标缺口 **0→140**、目标外权限 **0**、对象 **106** 与 104 张基表校验和不变，并重跑四账号正反向能力探针确认 reader/writer/admin/definer 回到旧版边界 |

🆕 **第 41 行（R-P4-3 订单号唯一索引 · 2026-12-15 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 41 | `document/sql/upgrade-order-sn-unique.sql` | 表 `mall.oms_order` | 给 `order_sn` 加唯一索引 `uk_order_sn`（配合 R-P4-2 `OrderSnSequence` 的计数丢失恢复与撞号重试，只做兜底）。⛔ 不改列、不改数据；加之前先查重：2026-12-15 只读实测 152 行、`order_sn` 重复 0 组、NULL/空值 0 行 | ✅ **2026-12-15 16:40~16:44（本机原生 MySQL `8.0.40:3307` / `mall`）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-15\mall-native-before-rp43-order-sn-unique-20261215-164026.sql`，**1,586,478 B**，SHA-256 `B9AF42E9138887B6AA4C884DE4EB582B508569720E1916A883E1E963DA05DFD4`，含 **104** 个 `CREATE TABLE` 与 `Dump completed`。步② 本行与 `document/sql/upgrade-order-sn-unique.sql` 先登记，再执行 `ALTER TABLE oms_order ADD UNIQUE KEY uk_order_sn (order_sn)`，返回码 **0**；加前查重：`oms_order` 152 行、`order_sn` 重复 **0** 组、NULL/空值 **0** 行。步③ 两栏验证：结构——`information_schema.STATISTICS` 现证 `uk_order_sn / NON_UNIQUE=0 / order_sn`；数据——行数 152、`MD5(GROUP_CONCAT(order_sn ORDER BY id))` 前 `9c209f113fc2388bac75008c8a1eeab6` / 后同值、非空 `order_sn` 152、对象数 106 不变。步④ 门禁 927 照引（仅加索引与 IT，无主代码改动）；新 IT `OrderSnUniqueIT` **2/2 全绿**（重复单号入库抛 `SQLIntegrityConstraintViolationException` 被拒、第一条仍在，阳性对照不同单号可入库；日志 `.qoder-tmp/rp0/rp4-3-unique-it.log`） | `ALTER TABLE oms_order DROP INDEX uk_order_sn;` |

🆕 **第 42 行（R-P4-4 下单请求号列 + 唯一约束 · 2026-12-15 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 42 | `document/sql/upgrade-order-submit-request-no.sql` | 表 `mall.oms_order` | 加列 `submit_request_no varchar(64) NULL` + 唯一索引 `uk_member_submit_request_no (member_id, submit_request_no)`；只覆盖带 `X-Mall-Order-Idem` 的客户端，H5 不带该头为 NULL（唯一索引允许多个 NULL）。⛔ 不改别的列、不改数据 | ✅ **2026-12-15 17:21~17:24（本机原生 MySQL `8.0.40:3307` / `mall`）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-15\mall-native-before-rp44-submit-request-no-20261215-172153.sql`，**1,586,520 B**，SHA-256 `4DA176FFA1E88E228EAEB4F1BB52C420F46A3EB92A502407ACB2D8956AB2346C`，含 **104** 个 `CREATE TABLE` 与 `Dump completed`。步② 本行与 `document/sql/upgrade-order-submit-request-no.sql` 先登记，再执行 `ALTER TABLE oms_order ADD COLUMN submit_request_no varchar(64) NULL, ADD UNIQUE KEY uk_member_submit_request_no (member_id, submit_request_no)`，返回码 **0**。步③ 两栏验证：结构——`information_schema.COLUMNS` 现证 `submit_request_no varchar(64) NULL`，`STATISTICS` 现证 `uk_member_submit_request_no / NON_UNIQUE=0 / member_id,submit_request_no`；数据——行数 152、`MD5(GROUP_CONCAT(order_sn ORDER BY id))` 前后同为 `9c209f113fc2388bac75008c8a1eeab6`、新列非空行 0。步④ 门禁与 IT 结果见 `方案/02` 的 R-P4-4 段 | `ALTER TABLE oms_order DROP INDEX uk_member_submit_request_no, DROP COLUMN submit_request_no;` |

🆕 **第 43 行（B-MT1 商家主数据与账号 · 2026-12-15 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 43 | `document/sql/upgrade-merchant-mt1.sql` | 新表 `ums_merchant`、`ums_merchant_user`；改表 `ums_menu` | 商家主数据与账号两表（D120/D123；字段见 `方案/商家维度与多租户/specs/接口清单与测试矩阵.md` §2.1 与 DDL 草案 1/2）；`ums_menu` 加 `realm varchar(16) NOT NULL DEFAULT 'platform'` + `idx_realm_parent(realm,parent_id)` 供平台/商家菜单分 realm 下发（D123/前端裁定 1）。⛔ 不改存量数据、不改其他列 | ✅ **2026-12-15 22:45~22:4x（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily6-12-15\mall-native-before-mt1-merchant-20261215-224520.sql`（**1,588,307 B**，SHA-256 `fbdfc855e60e2c7907559e7226697a0c5cb7caf5e8a3d5983eec77699910e670`，dump exit 0、含 104 个 CREATE TABLE 与 `Dump completed`，daily 保留 14 天）；步② 本行与 `document/sql/upgrade-merchant-mt1.sql` 先登记后执行，返回码 **0**；步③ 两栏验证（`.qoder-tmp/mt1/d92_verify.py`，`EXIT_CODE=0`，`.qoder-tmp/mt1/d92_verify.log`）：结构——对象 **106→108 = 104→106 基表 + 2 视图**，`ums_merchant` 10 列 / `uk_merchant_no` 唯一 / `idx_status`、`ums_merchant_user` 9 列 / `uk_username` 唯一 / `idx_merchant`、`ums_menu.realm varchar(16) NOT NULL DEFAULT 'platform'` + `idx_realm_parent(realm,parent_id)` 在位；数据——存量关键表行数不变（`ums_menu` 24、`ums_admin` 10、`oms_order` 152、`oms_order_item` 186、`oms_cart_item` 160、`oms_order_return_apply` 26、`pms_product` 38、`pms_sku_stock` 97），`ums_menu` 内容 md5 前后同为 `fcad153f181f2f36c299645802dc50f2`，存量菜单 24 行 `realm=platform`，新建两表 0 行；门禁/IT 见 B-MT1 收口段 | `ALTER TABLE ums_menu DROP INDEX idx_realm_parent, DROP COLUMN realm; DROP TABLE IF EXISTS ums_merchant_user; DROP TABLE IF EXISTS ums_merchant;`（先回退 MT1 代码） |

🆕 **第 44 行（B-MT2 商品与库存加商家 · 2026-12-16 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 44 | `document/sql/upgrade-merchant-mt2.sql` | 改表 `pms_product`、`pms_sku_stock` | `pms_product` 加 `merchant_id bigint NOT NULL DEFAULT 0`（0=平台自营）+ `idx_merchant_status(merchant_id,publish_status)`；`pms_sku_stock` 不加列，只加 `idx_product_id(product_id)`；存量商品全部归 0。`document/sql/mall.sql` 已同步该列、索引与 38 条种子 INSERT 的默认值 0 | ✅ **2026-12-16 16:30~16:3x（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-16\mall-native-before-mt2-merchant-product-20261216-163011.sql`（**1,591,386 B**，SHA-256 `edc87de2790151f02210d7543f47136d6c0f55f502a92b095360bb29ba3795eb`，dump exit 0、含 106 个 CREATE TABLE 与 `Dump completed`，daily 保留 14 天）；步② 本行与 `document/sql/upgrade-merchant-mt2.sql` 先登记后执行，返回码 **0**；步③ 两栏验证（`.qoder-tmp/mt2/d92_verify.py`，`EXIT_CODE=0`，`.qoder-tmp/mt2/d92_verify.log`）：结构——对象 **108 = 106 基表 + 2 视图**不变，`pms_product.merchant_id bigint NOT NULL DEFAULT 0` + `idx_merchant_status(merchant_id,publish_status)` 在位、`pms_sku_stock.idx_product_id(product_id)` 在位；数据——`pms_product` 38 行 / `pms_sku_stock` 97 行不变，业务列内容 md5 前后同为 `773cb79ba2ad0fd342ef275d9c62c580` / `8758c847316450a02e61b1060210d562`，38 个存量商品 `merchant_id` 全为 0；门禁/IT 见 B-MT2 收口段 | | `ALTER TABLE pms_sku_stock DROP INDEX idx_product_id; ALTER TABLE pms_product DROP INDEX idx_merchant_status, DROP COLUMN merchant_id;`（先回退 MT2 代码；`mall.sql` 同步回滚） |

🆕 **第 45 行（B-MT3 购物车与结算分组 · 2026-12-16 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 45 | `document/sql/upgrade-merchant-mt3.sql` | 改表 `oms_cart_item` | `oms_cart_item` 加 `merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营'` + `idx_member_merchant(member_id, merchant_id)`；按 `pms_product.merchant_id` 回填存量购物车快照；`document/sql/mall.sql` 已同步该列、索引与 101 条种子 INSERT 的默认值 0 | ✅ **2026-12-16 17:42~17:43（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-16\mall-native-before-mt3-cart-merchant-20261216-174232.sql`（**1,591,636 B**，SHA-256 `53bd65c5ea81d784e8df8698cee3b36e5ae93b44b7ccc2031ff989cac413bef2`，dump exit 0、含 106 个 CREATE TABLE 与 `Dump completed`，daily 保留 14 天）；步② 本行与 `document/sql/upgrade-merchant-mt3.sql` 先登记后执行，返回码 **0**；步③ 两栏验证（`.qoder-tmp/mt3/d92_baseline.py`，`d92_baseline.log` / `d92_verify.log`，`EXIT_CODE=0`）：结构——对象 **108 = 106 基表 + 2 视图**不变，`oms_cart_item.merchant_id bigint NOT NULL DEFAULT 0` + `idx_member_merchant(member_id,merchant_id)`（NON_UNIQUE=1）在位；数据——`oms_cart_item` 160 行、`oms_order` 152 行、`pms_product` 38 行，逐表业务列 md5 前后同为 `5cdc7f844a0a545c1533947a6ad66962` / `453d4607311b226f2ad19af5adaffd50` / `47ebea43917e68c03ac00a557e7f5b5e`，存量商品全为 0 故回填后 `merchant_id<>0` 为 0 行；门禁 952 持平（`mvn -o test`，common 90 + admin 433 + search 48 + portal 355 + gateway 26，F=E=skip=0，BUILD SUCCESS / 1:00 min）；`MerchantCartSettlementIT` 3/3（红→绿）+ `OrderCalcAndIdempotencyIT` 25/25 + `OrderDiscountCouponIT` 2/2（合计 30/30）；变异两发（去分组/去重校验）均红后还原 | `ALTER TABLE oms_cart_item DROP INDEX idx_member_merchant, DROP COLUMN merchant_id;`（先回退 MT3 代码；`mall.sql` 同步回滚） |

🆕 **第 46 行（B-MT4 下单拆单与子单履约 · 2026-12-16 · D92 四步执行）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 46 | `document/sql/upgrade-merchant-mt4.sql` | 新表 `oms_sub_order`；改表 `oms_order_item` | 新建子单表 `oms_sub_order`（29 列，`uk_sub_order_sn`/`uk_parent_merchant`/`idx_merchant_status`/`idx_parent`）；`oms_order_item` 加 `sub_order_id bigint NULL` + `idx_sub_order(sub_order_id)`；`document/sql/mall.sql` 已同步建表、改表与 94 条存量 INSERT 的 `NULL` 默认值 | ✅ **2026-12-16 20:31~20:33（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-16\mall-native-before-mt4-sub-order-20261216-203126.sql`（**1,592,085 B**，SHA-256 `f8637d9ed4aae823a3ae753687a4920dc7aa5acccad4b73ec4adf836bed177a2`，dump exit 0、含 106 个 CREATE TABLE 与 `Dump completed`，daily 保留 14 天）；步② 本行与 `document/sql/upgrade-merchant-mt4.sql` 先登记后执行，返回码 **0**；步③ 两栏验证（`.qoder-tmp/mt4/d92_baseline.py before/after`，`EXIT_CODE=0`，`.qoder-tmp/mt4/d92_verify.log`）：结构——对象 108→**109**（106→107 基表 + 2 视图），`oms_sub_order` 1 表 29 列，`uk_sub_order_sn(sub_order_sn)`、`uk_parent_merchant(parent_order_id,merchant_id)`、`idx_merchant_status(merchant_id,status)`、`idx_parent(parent_order_id)` 在位；`oms_order_item.sub_order_id bigint NULL` + `idx_sub_order(sub_order_id)` 在位；数据——`oms_order_item` 186 行、`oms_order` 152 行、`oms_cart_item` 160 行，业务列 md5 前后同为 `cb1a30c831fb4b6f938dea10ba6bc396` / `0e107dc7de78f96e64032136b244a792` / `669cb29dd9c4855ffac13d7f45942914`，新表 0 行；门禁 972 全绿；IT 读数见 02 归档 B-MT4 段 | `ALTER TABLE oms_order_item DROP INDEX idx_sub_order, DROP COLUMN sub_order_id; DROP TABLE IF EXISTS oms_sub_order;`（先回退 MT4 代码；`mall.sql` 同步回滚） |
| 47 | `document/sql/upgrade-merchant-mt5.sql` | 改表 `oms_order_return_apply`；新表 `oms_refund_side_effect_fail_log` | 售后按子单/明细/数量/请求号：`sub_order_id`/`merchant_id`/`order_item_id`/`return_quantity`/`refund_request_no` + 申诉/仲裁 `appeal_time`/`arbitrate_result` + `idx_sub_order`/`idx_merchant_status`/`idx_order_item`/`uk_refund_request_no`；新表退款副作用失败账 11 列（`apply_id/order_id/sub_order_id/effect_type/status/attempts/last_error/replay_time/create_time/update_time`，`uk_apply_effect(apply_id,effect_type)`、`idx_status_create(status,create_time)`）。`document/sql/mall.sql` 已同步列/索引/表与 21 条存量售后 INSERT 默认值；⚙️ 本机原生 MySQL 执行脚本 | ✅ **2026-12-17 17:23~17:24（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-17\mall-native-before-mt5-return-suborder-20261217-172314.sql`（1,595,945 B / SHA-256 `f950d7b84e4de027d7ee520b70118faa05c859dd4ec5518100364b1792131aeb` / `Dump completed`，create_table 107）；步② 执行 `document/sql/upgrade-merchant-mt5.sql` exit 0；步③ 两栏验证 `VERIFY PASS`：对象 109→110（107 表+2 视图→108 表+2 视图，新表 `oms_refund_side_effect_fail_log` 11 列 / 0 行 / `uk_apply_effect` / `idx_status_create`），`oms_order_return_apply` 新增 7 列与 4 索引逐列核对；数据指纹与备份前一致（`oms_order_item` 186 行 `cb1a30c831fb4b6f938dea10ba6bc396`、`oms_order` 152 行 `0e107dc7de78f96e64032136b244a792`、`oms_sub_order` 0 行、`oms_order_return_apply` 26 行 `73789c7ff4036caafb5d39e800b83b8f`、`oms_cart_item` 160 行 `669cb29dd9c4855ffac13d7f45942914`）；失败账重试运行时用 status=3 作并发抢占临时态（不新增列）；审查修复 d10219b2 后复跑 IT 与变异仍绿、门禁 977 全绿；MT5 IT 与旧链路回归见 02 归档 B-MT5 段 | 先回退 MT5 代码/回填；`ALTER TABLE oms_order_return_apply DROP INDEX uk_refund_request_no, DROP INDEX idx_order_item, DROP INDEX idx_merchant_status, DROP INDEX idx_sub_order, DROP COLUMN arbitrate_result, DROP COLUMN appeal_time, DROP COLUMN refund_request_no, DROP COLUMN return_quantity, DROP COLUMN order_item_id, DROP COLUMN merchant_id, DROP COLUMN sub_order_id; DROP TABLE IF EXISTS oms_refund_side_effect_fail_log;` |

| 48 | `document/sql/upgrade-merchant-mt6.sql` | 新表 `ums_merchant_audit_log` | 商家操作审计日志（B-MT6；字段 `merchant_id`/`operator_user_id`/`operator_username`/`action`/`target_id`/`http_status`/`create_time`，索引 `idx_merchant_create(merchant_id, create_time)`、`idx_create(create_time)`）；只新增表，不改存量表 | ✅ **2026-12-17 18:52~18:53（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-17\mall-native-before-mt6-merchant-audit-20261217-185214.sql`（1,599,123 B / SHA-256 `17ba5f035c045155f4426b6a40da7943afc9d85ea7e894db6a1e2c453dd3327c` / `Dump completed`，create_table 108，daily 保留 14 天）；步② 执行 `document/sql/upgrade-merchant-mt6.sql` exit 0；步③ 两栏验证 `VERIFY PASS`（`.qoder-tmp/mt6/d92_after.log`）：对象 110→111（108 表+2 视图→109 表+2 视图，新表 `ums_merchant_audit_log` 8 列 / 0 行 / `idx_merchant_create(merchant_id,create_time)` / `idx_create(create_time)`），数据指纹与备份前一致（`oms_order_item` 186 行 `cb1a30c831fb4b6f938dea10ba6bc396`、`oms_order` 152 行 `0e107dc7de78f96e64032136b244a792`、`oms_sub_order` 0 行、`oms_order_return_apply` 26 行 `73789c7ff4036caafb5d39e800b83b8f`、`oms_cart_item` 160 行 `669cb29dd9c4855ffac13d7f45942914`） | `DROP TABLE IF EXISTS ums_merchant_audit_log;`（先回退 MT6 代码） |
| 49 | `document/sql/upgrade-ops-incident-owner.sql` | 表 `mall.ops_incident`；账号 `ops_writer_admin`、`ops_reader` | 阶段 9 E-P2：`ops_incident` 加列 `owner_admin_id BIGINT UNSIGNED NULL COMMENT '负责人 ums_admin.id；NULL=未指派' AFTER source` + 索引 `idx_ops_incident_owner_status(owner_admin_id, status)`；授权 G-135 `GRANT UPDATE (owner_admin_id) ON mall.ops_incident TO 'ops_writer_admin'@'%'`、G-136 `GRANT SELECT (id, username, nick_name) ON mall.ums_admin TO 'ops_reader'@'%','ops_writer_admin'@'%'`。⛔ 不改其他列、不建外键、不改存量数据 | ✅ **2026-12-17 19:46~19:47（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-17\mall-native-before-stage9-ops-owner-domain-20261217-194633.sql`（1,600,617 B / SHA-256 `a37790634f17f5e5e3e3211497d68aff62b3be8494f786f7ac3f76ba4ab8a0ed` / 109 CREATE TABLE / `Dump completed` / exit 0）；步② 本行与 `upgrade-ops-incident-owner.sql` 先登记后执行，exit 0；步③ 两栏验证（`.qoder-tmp/stage9-ddl/d92_ops_ddl.py after`，`VERIFY PASS`）：结构——对象 111（109 基表+2 视图）不变，`ops_incident` 列 18→20，`owner_admin_id bigint unsigned YES NULL` 与 `domain_override char(1) YES NULL` 在位，`idx_ops_incident_owner_status` 在位；`information_schema.COLUMN_PRIVILEGES` 实增 8 行（ops_reader: ums_admin(id,username,nick_name) SELECT；ops_writer_admin: ops_incident(owner_admin_id) UPDATE + ops_incident(domain_override) INSERT + ums_admin(id,username,nick_name) SELECT），`ops_writer` 无 domain_override INSERT、ops_writer_admin 无 domain_override UPDATE；数据——13 张关键表行数与逐表 md5 前后相同（ops_incident 91、ops_audit_event 208、ops_repair_plan 23、ops_repair_execution 19、ops_diagnosis_run 42、ops_diagnosis_event 945、oms_order 152、oms_order_item 186、oms_cart_item 160、oms_order_return_apply 26、pms_sku_stock 97、pms_product 38、ums_menu 24），红线 `pms_sku_stock` id=98 `-24/85`、id=102 `-8/99` 不变；步④ 无临时备份件（daily 备份照留 14 天） | `REVOKE UPDATE (owner_admin_id) ON mall.ops_incident FROM 'ops_writer_admin'@'%'; REVOKE SELECT (id, username, nick_name) ON mall.ums_admin FROM 'ops_reader'@'%','ops_writer_admin'@'%'; ALTER TABLE mall.ops_incident DROP KEY idx_ops_incident_owner_status, DROP COLUMN owner_admin_id;`（先回退代码） |
| 50 | `document/sql/upgrade-ops-incident-domain.sql` | 表 `mall.ops_incident`；账号 `ops_writer_admin` | 阶段 9 E-P5：`ops_incident` 加列 `domain_override CHAR(1) NULL COMMENT '人工报障指定的业务域 A-E；NULL=按 fingerprint 派生' AFTER owner_admin_id` + CHECK `chk_ops_incident_domain_override (domain_override IS NULL OR domain_override IN ('A','B','C','D','E'))`；授权 G-137 `GRANT INSERT (domain_override) ON mall.ops_incident TO 'ops_writer_admin'@'%'`。⛔ 不改其他列、不改存量数据 | ✅ **2026-12-17 19:46~19:47（同一份 D92 步① 备份；本机原生 MySQL 8.0.40:3307 / mall）**：本行与 `upgrade-ops-incident-domain.sql` 先登记后执行，exit 0；步③ 验证：`domain_override char(1) YES NULL` 与 `chk_ops_incident_domain_override`（ENFORCED=YES）在位，`ops_writer_admin` 实增 `ops_incident.domain_override INSERT` 一行且无 UPDATE，其余授权与 111 对象/13 表数据 md5 零漂移（`VERIFY PASS`）；步④ 无临时备份件（daily 备份照留 14 天） | `REVOKE INSERT (domain_override) ON mall.ops_incident FROM 'ops_writer_admin'@'%'; ALTER TABLE mall.ops_incident DROP CHECK chk_ops_incident_domain_override, DROP COLUMN domain_override;`（先回退代码） |
| 51 | `document/sql/upgrade-merchant-mt9-settlement.sql` | 新表 `oms_settlement_config`、`oms_merchant_rate_log`、`oms_merchant_settlement`、`oms_merchant_settlement_adjust`、`oms_merchant_balance`、`oms_merchant_balance_ledger`、`oms_merchant_withdrawal`、`oms_merchant_statement`、`oms_merchant_invoice`（9 表）；改表 `ums_merchant` | B-MT9-1 结算/佣金/提现数据模型（方案 `方案/商家维度与多租户/04-MT9-结算佣金提现方案.md` §5/§7）：全局结算配置（默认费率/最低提现额/`configured`/两个扫描游标）+ 单商家费率覆盖两列（`commission_rate`/`service_fee_rate` NULL=用默认）+ 费率记录/结算/冲减/余额/账本/提现/月结单/发票 7 表。⛔ 不改存量数据、不改其他列 | ✅ **2026-12-19 19:25（本机原生 MySQL 8.0.40:3307 / mall）**：D92 步① 当场全量备份 `H:\mall-cloud-backup\daily\2026-12-19\mall-native-before-mt9-settlement-20261219-192509.sql`（**1,685,427 B** / SHA-256 `d639c1e9…afd0002a74` / 109 个 `CREATE TABLE` / `Dump completed` / exit 0，daily 保留 14 天）；步② 本行与脚本先登记后执行，rc=0；步③ 两栏验证（`.qoder-tmp/mt9/d92_verify.json`，`VERIFY PASS`）：结构——对象 **109→118**（+9 基表）；9 表列数 10/7/19/15/8/16/18/21/19，`uk_sub_order(sub_order_id)`、`uk_biz_no(biz_no)`、`uk_withdrawal_no(withdrawal_no)`+`uk_merchant_request(merchant_id,request_no)`、`uk_return_apply(return_apply_id)`、`uk_merchant_month(merchant_id,statement_month)`、`uk_invoice_no(invoice_no)` 在位；`ums_merchant` 加 `commission_rate decimal(6,4) YES NULL`、`service_fee_rate decimal(6,4) YES NULL`；数据——全部既有表行数与关键列 md5 零差异（`oms_order` 152、`oms_order_item` 186、`oms_order_return_apply` 26、`oms_sub_order` 0 等），9 张新表均 **0 行**；步④ 当天 daily 备份保留 14 天，无额外临时备份件 | `DROP TABLE IF EXISTS oms_merchant_invoice; DROP TABLE IF EXISTS oms_merchant_statement; DROP TABLE IF EXISTS oms_merchant_withdrawal; DROP TABLE IF EXISTS oms_merchant_balance_ledger; DROP TABLE IF EXISTS oms_merchant_balance; DROP TABLE IF EXISTS oms_merchant_settlement_adjust; DROP TABLE IF EXISTS oms_merchant_settlement; DROP TABLE IF EXISTS oms_merchant_rate_log; DROP TABLE IF EXISTS oms_settlement_config; ALTER TABLE ums_merchant DROP COLUMN service_fee_rate, DROP COLUMN commission_rate;`（先回退代码） |
| 52 | `document/sql/upgrade-merchant-mt9-return-freight.sql` | 表 `mall.oms_order_return_apply` | B-MT9-1 退款运费列：`freight_refund_amount decimal(10,2) NOT NULL DEFAULT 0.00 COMMENT '本次退款中包含的运费（退款执行时复核为最后一笔凑齐全退的那一笔；创建售后时为 0）' AFTER return_amount`。⛔ 不改其他列、不改存量数据（默认 0） | ✅ **2026-12-19 19:25（同一份 D92 步① 备份；本机原生 MySQL 8.0.40:3307 / mall）**：步② 本行与脚本先登记后执行，rc=0；步③ 验证：`oms_order_return_apply.freight_refund_amount decimal(10,2) NO DEFAULT 0.00` 在位；该表行数 26 与业务列 md5 对备份零差异（既有行默认 0）、其他全部表行数与关键列 md5 零差异；步④ 当天 daily 备份保留 14 天 | `ALTER TABLE oms_order_return_apply DROP COLUMN freight_refund_amount;`（先回退代码） |

---

## B-MT0 草案区（**仅登记，未执行**；2026-12-15 设计与规则定稿）

> 🔴 本区是 **B-MT0 的 DDL 草案登记**：草案 1/2/9 已于 2026-12-15 B-MT1 按 D92 四步执行（见第 43 行），草案 5 已于 2026-12-16 B-MT2 执行（见第 44 行），草案 6 已于 B-MT3 执行（第 45 行），草案 3/7 已于 B-MT4 执行（第 46 行）；其余（草案 4/8）仍一条都未执行、无备份、无 `information_schema` 读数。执行必须等对应批次按 D92 四步硬序另起一枪：当场新备份 → 本台账先登记执行记录 → 两栏验证 → 三格全 ✅ 再删临时备份件。
> 口径依据：`方案/商家维度与多租户/specs/` 三份规格 + `docs/decisions.md` D120~D125。新表统一 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC`（与既有新表约定一致）。
> 影响行数估算来源：仓库 `document/sql/mall.sql` 种子行数（只作量级参考，执行前以现库 `SELECT COUNT(*)` 为准）：`oms_order` 65 条 INSERT、`oms_order_item` 94、`oms_cart_item` 101、`pms_product` 38、`pms_sku_stock` 96、`oms_order_return_apply` 21、`ums_menu` 24；本机 2026-12-15 `oms_order` 现库 152 行（见本表第 41 行读数）。

### 草案 1 · 新表 `ums_merchant`（商家主数据）

- **目的**：商家/租户主数据；平台审核/禁用；`merchant_id=0` 为平台自营、不建行（D120）。
- **影响行数估算**：新表 0 行；不阻塞存量表写入。执行后 `ums_merchant` 行数 = 0 + 后续种子/审核创建数。
- **DDL 草案**：
```sql
CREATE TABLE `ums_merchant` (
  `id`             bigint(20)   NOT NULL AUTO_INCREMENT,
  `merchant_no`    varchar(32)  NOT NULL COMMENT '商家编号，对外展示',
  `name`           varchar(100) NOT NULL COMMENT '店铺名',
  `contact_name`   varchar(50)  NULL,
  `contact_phone`  varchar(32)  NULL,
  `status`         tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待审核 1正常 2禁用',
  `settle_account` varchar(64)  NULL COMMENT '结算账户占位，第一版不用',
  `create_time`    datetime     NULL,
  `update_time`    datetime     NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_merchant_no` (`merchant_no`),
  KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家（租户）主数据';
```
- **回滚 SQL**：`DROP TABLE IF EXISTS ums_merchant;`（先回退 MT1 引用代码）。
- **验证 SQL**：
```sql
SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant'; -- 期望 1
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant' ORDER BY ORDINAL_POSITION;
SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant'
GROUP BY INDEX_NAME, NON_UNIQUE; -- uk_merchant_no NON_UNIQUE=0
```

### 草案 2 · 新表 `ums_merchant_user`（商家账号）

- **目的**：商家独立账号表，⛔ 不复用 `ums_admin`（D123）；密码 BCrypt；`role` OWNER/OPERATOR。
- **影响行数估算**：新表 0 行；后续测试商家/OWNER 账号按 MT1 种子或接口创建。
- **DDL 草案**：
```sql
CREATE TABLE `ums_merchant_user` (
  `id`          bigint(20)  NOT NULL AUTO_INCREMENT,
  `merchant_id` bigint(20)  NOT NULL,
  `username`    varchar(64) NOT NULL,
  `password`    varchar(64) NOT NULL COMMENT 'BCrypt',
  `nick_name`   varchar(100) NULL,
  `role`        varchar(32) NOT NULL DEFAULT 'OWNER' COMMENT 'OWNER/OPERATOR',
  `status`      tinyint(1)  NOT NULL DEFAULT 1 COMMENT '0禁用 1启用',
  `create_time` datetime    NULL,
  `login_time`  datetime    NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`),
  KEY `idx_merchant` (`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家后台账号';
```
- **回滚 SQL**：`DROP TABLE IF EXISTS ums_merchant_user;`（先回退 MT1 引用代码）。
- **验证 SQL**：
```sql
SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant_user'; -- 期望 1
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant_user' ORDER BY ORDINAL_POSITION;
SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_merchant_user'
GROUP BY INDEX_NAME, NON_UNIQUE; -- uk_username NON_UNIQUE=0, idx_merchant
```

### 草案 3 · 新表 `oms_sub_order`（商家子单：履约/退款单位）

- **目的**：父单支付后按商家拆出的履约/退款单位（D121）；父单 `oms_order` 不加 `merchant_id`。
- **影响行数估算**：新表 0 行；B-MT8 回填后每张存量父单 1 条 `legacy=1` 子单（参考现库 `oms_order` 152 行 ⇒ 约 152 条）。
- **DDL 草案**：
```sql
CREATE TABLE `oms_sub_order` (
  `id`                bigint(20)   NOT NULL AUTO_INCREMENT,
  `parent_order_id`   bigint(20)   NOT NULL COMMENT '父单 oms_order.id',
  `sub_order_sn`      varchar(64)  NOT NULL COMMENT '子单号',
  `merchant_id`       bigint(20)   NOT NULL DEFAULT 0 COMMENT '0=平台自营',
  `status`            tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待付款 1待发货 2已发货 3已完成 4已关闭 5无效',
  `total_amount`      decimal(10,2) NULL COMMENT '商品额',
  `pay_amount`        decimal(10,2) NULL COMMENT '实付：商品额+运费-促销-券-积分',
  `freight_amount`    decimal(10,2) NULL,
  `promotion_amount`  decimal(10,2) NULL,
  `coupon_amount`     decimal(10,2) NULL,
  `integration_amount` decimal(10,2) NULL,
  `discount_amount`   decimal(10,2) NULL DEFAULT 0,
  `refund_status`     tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0无 1处理中 2部分退 3全部退 4拒绝（投影，真源是售后单）',
  `receiver_name`     varchar(100) NULL,
  `receiver_phone`    varchar(32)  NULL,
  `receiver_province` varchar(32)  NULL,
  `receiver_city`     varchar(32)  NULL,
  `receiver_region`   varchar(32)  NULL,
  `receiver_detail_address` varchar(200) NULL,
  `delivery_company`  varchar(64)  NULL,
  `delivery_sn`       varchar(64)  NULL,
  `delivery_time`     datetime     NULL,
  `receive_time`      datetime     NULL,
  `comment_time`      datetime     NULL,
  `close_time`        datetime     NULL,
  `auto_confirm_day`  int(11)      NULL,
  `legacy`            tinyint(1)   NOT NULL DEFAULT 0 COMMENT '1=存量订单回填生成的子单',
  `create_time`       datetime     NULL,
  `update_time`       datetime     NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sub_order_sn` (`sub_order_sn`),
  UNIQUE KEY `uk_parent_merchant` (`parent_order_id`, `merchant_id`),
  KEY `idx_merchant_status` (`merchant_id`, `status`),
  KEY `idx_parent` (`parent_order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='商家子单：履约/退款单位';
```
- **回滚 SQL**：`DROP TABLE IF EXISTS oms_sub_order;`（先回退引用代码；B-MT8 回填后如需清 `legacy=1` 见迁移规格 §5 的反向脚本）。
- **验证 SQL**：
```sql
SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_sub_order'; -- 期望 1
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_sub_order' ORDER BY ORDINAL_POSITION;
SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_sub_order'
GROUP BY INDEX_NAME, NON_UNIQUE; -- uk_sub_order_sn/uk_parent_merchant NON_UNIQUE=0
```

### 草案 4 · 新表 `oms_refund_side_effect_fail_log`（退款副作用失败记录与重试）

- **目的**：退款成功后券返还、抵扣积分退回、赠送积分/成长值冲销失败时落可查、可重试的记录，替代只写 warn 日志（`金额分摊规格.md` §5.5；B-MT5 要求）。字段/索引参照 `pms_es_sync_fail_log` 的失败账形状。
- **影响行数估算**：新表 0 行；仅副作用失败时新增，正常为 0。唯一键 `(apply_id, effect_type)` 保每个售后单每类副作用一条。
- **DDL 草案**：
```sql
CREATE TABLE `oms_refund_side_effect_fail_log` (
  `id`           bigint(20)   NOT NULL AUTO_INCREMENT,
  `apply_id`     bigint(20)   NOT NULL COMMENT 'oms_order_return_apply.id',
  `order_id`     bigint(20)   NOT NULL COMMENT '父单 id',
  `sub_order_id` bigint(20)   NULL COMMENT '子单 id（legacy 为 NULL）',
  `effect_type`  varchar(32)  NOT NULL COMMENT 'COUPON_RETURN/POINTS_RETURN/INTEGRATION_REVERSAL/GROWTH_REVERSAL',
  `status`       tinyint(1)   NOT NULL DEFAULT 0 COMMENT '0待重试 1已重试成功 2放弃',
  `attempts`     int(11)      NOT NULL DEFAULT 1,
  `last_error`   varchar(500) NULL,
  `replay_time`  datetime     NULL,
  `create_time`  datetime     NOT NULL,
  `update_time`  datetime     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_apply_effect` (`apply_id`, `effect_type`),
  KEY `idx_status_create` (`status`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci ROW_FORMAT=DYNAMIC COMMENT='退款成功后优惠/积分/成长值副作用失败记录（可重试）';
```
- **回滚 SQL**：`DROP TABLE IF EXISTS oms_refund_side_effect_fail_log;`（先回退 MT5 失败记录写入/重试代码）。
- **验证 SQL**：
```sql
SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_refund_side_effect_fail_log'; -- 期望 1
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_refund_side_effect_fail_log' ORDER BY ORDINAL_POSITION;
SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_refund_side_effect_fail_log'
GROUP BY INDEX_NAME, NON_UNIQUE; -- uk_apply_effect NON_UNIQUE=0
```

### 草案 5 · 改表 `pms_product` / `pms_sku_stock`（商品归属与索引）

- **目的**：商品带商家 `merchant_id`（默认 0 = 平台自营）；库存 `pms_sku_stock` 不加列，经 `product_id` 关到商品归属，补 `idx_product_id` 便于归属查询（D120；MT2）。
- **影响行数估算**：`pms_product` 现种子 38 行 / `pms_sku_stock` 96 行；MySQL 8.0 `ADD COLUMN DEFAULT 0` / `ADD KEY` 不重写存量数据；回填 `merchant_id` 仅 NULL 行（若全为默认 0 则 0 行）。执行前用 `SELECT COUNT(*)` 现读。
- **DDL 草案**：
```sql
ALTER TABLE pms_product
  ADD COLUMN merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营',
  ADD KEY idx_merchant_status (merchant_id, publish_status);
ALTER TABLE pms_sku_stock
  ADD KEY idx_product_id (product_id);
UPDATE pms_product SET merchant_id = 0 WHERE merchant_id IS NULL;
```
- **回滚 SQL**：`ALTER TABLE pms_product DROP INDEX idx_merchant_status, DROP COLUMN merchant_id; ALTER TABLE pms_sku_stock DROP INDEX idx_product_id;`（先回退 MT2 代码）。
- **验证 SQL**：
```sql
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='pms_product' AND COLUMN_NAME='merchant_id';
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='pms_product' AND INDEX_NAME='idx_merchant_status' GROUP BY INDEX_NAME;
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='pms_sku_stock' AND INDEX_NAME='idx_product_id' GROUP BY INDEX_NAME;
```

### 草案 6 · 改表 `oms_cart_item`（购物车商家快照）

- **目的**：加购时把商品归属快照进购物车，用于购物车分组/结算分组与结算重校验；存量从 `pms_product` 回填（MT3）。
- **影响行数估算**：种子 101 行；`ADD COLUMN/ADD KEY` 不重写业务数据；回填影响行数 = 当前 `merchant_id IS NULL OR 0` 且能连上商品的购物车行（执行前现读）。
- **DDL 草案**：
```sql
ALTER TABLE oms_cart_item
  ADD COLUMN merchant_id bigint(20) NOT NULL DEFAULT 0 COMMENT '0=平台自营',
  ADD KEY idx_member_merchant (member_id, merchant_id);
UPDATE oms_cart_item c
  JOIN pms_product p ON p.id = c.product_id
  SET c.merchant_id = p.merchant_id
  WHERE c.merchant_id IS NULL OR c.merchant_id = 0;
```
- **回滚 SQL**：`ALTER TABLE oms_cart_item DROP INDEX idx_member_merchant, DROP COLUMN merchant_id;`
- **验证 SQL**：
```sql
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_cart_item' AND COLUMN_NAME='merchant_id';
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_cart_item' AND INDEX_NAME='idx_member_merchant' GROUP BY INDEX_NAME;
SELECT COUNT(*) AS cart_unmatched_or_zero FROM oms_cart_item c LEFT JOIN pms_product p ON p.id=c.product_id
WHERE c.merchant_id=0 AND p.merchant_id IS NOT NULL AND p.merchant_id<>0; -- 期望 0（执行回填后）
```

### 草案 7 · 改表 `oms_order_item`（明细挂子单）

- **目的**：订单明细归到商家子单；存量订单回填到 `legacy=1` 子单（D121/D122）。
- **影响行数估算**：种子 94 行；`ADD COLUMN/ADD KEY` 不重写数据；B-MT8 回填影响 `sub_order_id IS NULL` 的存量明细行（参考 `oms_order_item` 现库行数执行前现读）。
- **DDL 草案**：
```sql
ALTER TABLE oms_order_item
  ADD COLUMN sub_order_id bigint(20) NULL COMMENT 'oms_sub_order.id；存量回填前可为 NULL',
  ADD KEY idx_sub_order (sub_order_id);
```
- **回滚 SQL**：`ALTER TABLE oms_order_item DROP INDEX idx_sub_order, DROP COLUMN sub_order_id;`（先回退引用代码/回填）。
- **验证 SQL**：
```sql
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_order_item' AND COLUMN_NAME='sub_order_id';
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_order_item' AND INDEX_NAME='idx_sub_order' GROUP BY INDEX_NAME;
SELECT COUNT(*) AS orphan_items FROM oms_order_item i LEFT JOIN oms_sub_order s ON s.id=i.sub_order_id
WHERE i.sub_order_id IS NOT NULL AND s.id IS NULL; -- 回填后期望 0
```

### 草案 8 · 改表 `oms_order_return_apply`（售后按子单/明细/数量 + 幂等请求号）

- **目的**：售后单挂子单与订单明细、记录商家快照与退货数量、增加退款请求幂等号（D121/D124；`金额分摊规格.md` §5）。现有 `refund_trade_no`（通道幂等号 `RF{applyId}-{retry}`）保留，不混用新 `refund_request_no`（业务请求号）。
- **影响行数估算**：种子 21 行；`ADD COLUMN`/`ADD KEY` 不重写存量数据；回填影响未挂子单的存量售后行（B-MT8 现读）。`refund_request_no` 允许 NULL，唯一索引允许多个 NULL；存量回填可用 `refund_trade_no`（如有）或留 NULL。
- **DDL 草案**：
```sql
ALTER TABLE oms_order_return_apply
  ADD COLUMN sub_order_id     bigint(20)  NULL COMMENT 'oms_sub_order.id',
  ADD COLUMN merchant_id      bigint(20)  NOT NULL DEFAULT 0 COMMENT '商家归属快照，0=平台自营',
  ADD COLUMN order_item_id    bigint(20)  NULL COMMENT 'oms_order_item.id',
  ADD COLUMN return_quantity  int(11)     NOT NULL DEFAULT 1 COMMENT '本次退货数量',
  ADD COLUMN refund_request_no varchar(64) NULL COMMENT '业务退款请求幂等号；与售后单至少一个有值',
  ADD COLUMN appeal_time      datetime    NULL COMMENT '会员申诉时间',
  ADD COLUMN arbitrate_result varchar(16) NULL COMMENT '平台仲裁结果 APPROVE/REJECT',
  ADD KEY idx_sub_order (sub_order_id),
  ADD KEY idx_merchant_status (merchant_id, status),
  ADD KEY idx_order_item (order_item_id),
  ADD UNIQUE KEY uk_refund_request_no (refund_request_no);
```
- **回滚 SQL**：`ALTER TABLE oms_order_return_apply DROP INDEX uk_refund_request_no, DROP INDEX idx_order_item, DROP INDEX idx_merchant_status, DROP INDEX idx_sub_order, DROP COLUMN refund_request_no, DROP COLUMN return_quantity, DROP COLUMN order_item_id, DROP COLUMN merchant_id, DROP COLUMN sub_order_id;`（先回退 MT5 代码/回填）。
- **验证 SQL**：
```sql
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_order_return_apply'
  AND COLUMN_NAME IN ('sub_order_id','merchant_id','order_item_id','return_quantity','refund_request_no','appeal_time','arbitrate_result')
ORDER BY ORDINAL_POSITION;
SELECT INDEX_NAME, NON_UNIQUE, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='oms_order_return_apply'
  AND INDEX_NAME IN ('idx_sub_order','idx_merchant_status','idx_order_item','uk_refund_request_no')
GROUP BY INDEX_NAME, NON_UNIQUE;
```

### 草案 9 · 改表 `ums_menu`（商家菜单 realm）

- **目的**：商家菜单用后端 `ums_menu.realm` 下发（2026-12-15 前端裁定；D123）；存量菜单默认 `platform`，商家菜单行由 MT1/MT7 种子写 `merchant`。第一版不做店铺主页/平台代商家操作。
- **影响行数估算**：种子 24 行；`ADD COLUMN DEFAULT 'platform'` 不改既有行值（MySQL 8.0 instants）；`ADD KEY` 不重写数据。
- **DDL 草案**：
```sql
ALTER TABLE ums_menu
  ADD COLUMN realm varchar(16) NOT NULL DEFAULT 'platform' COMMENT 'platform/merchant',
  ADD KEY idx_realm_parent (realm, parent_id);
```
- **回滚 SQL**：`ALTER TABLE ums_menu DROP INDEX idx_realm_parent, DROP COLUMN realm;`（先回退菜单查询代码）。
- **验证 SQL**：
```sql
SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_menu' AND COLUMN_NAME='realm';
SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) KEYS
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='mall' AND TABLE_NAME='ums_menu' AND INDEX_NAME='idx_realm_parent' GROUP BY INDEX_NAME;
SELECT realm, COUNT(*) FROM ums_menu GROUP BY realm; -- 执行后应看到平台 platform 存量 + merchant 种子
```

## 2026-12-18 · B-MT7 联调环境补授权与商家菜单种子（授权 + DML，零 DDL）

> 归属：B-MT7 真后端联调（2026-12-18）。两件都在本机原生 MySQL `8.0.40:3307 / mall` 执行；执行前当场备份 `H:\mall-cloud-backup\daily\2026-12-18\mall-native-before-mt7-grant-20261218-184053.sql`（1,634,098 B / SHA-256 `f8018ccc2a0cb61b2f6bb9925fb02cff49104057b7ddb7e9ec8198f95956c328`、109 个 `CREATE TABLE`、`Dump completed`、exit 0；daily 保留 14 天）。

| 脚本 | 类型 | 改了什么 | 结果 | 回滚 |
|---|---|---|---|---|
| `document/sql/grant-merchant-portal.sql` | 授权 | `mall_portal@%` 补 `ums_merchant` SELECT、`oms_sub_order` 与 `oms_refund_side_effect_fail_log` 增删改查 | ✅ 已执行（rc=0；`SHOW GRANTS` 回读三行在位）。修前门户商品详情调 `fillMerchantNames` 读 `ums_merchant` 报 `SELECT command denied` ⇒ HTTP 500；修后 `GET /mall-portal/product/detail/910001` 200 且 `merchantName=E2E 商家A` | `REVOKE SELECT ON mall.ums_merchant FROM 'mall_portal'@'%'; REVOKE SELECT, INSERT, UPDATE, DELETE ON mall.oms_sub_order FROM 'mall_portal'@'%'; REVOKE SELECT, INSERT, UPDATE, DELETE ON mall.oms_refund_side_effect_fail_log FROM 'mall_portal'@'%'; FLUSH PRIVILEGES;` |
| `document/sql/seed-merchant-menus.sql` | DML 种子 | `ums_menu` 补 6 条 `realm='merchant'` 菜单（merchantHome 商家首页 / merchantProduct 商品管理 / merchantStock 库存管理 / merchantOrder 子单管理 / merchantAftersale 售后管理 / merchantShop 店铺设置，id 29~34） | ✅ 已执行（rc=0；`SELECT realm,COUNT(*)` 得 platform 24 + merchant 6；脚本按 `(realm='merchant', name)` 判重，二次执行后仍 6 行；`GET /mall-merchant/merchant/menus` 下发这 6 条，商家布局按后端菜单渲染） | `DELETE FROM ums_menu WHERE realm='merchant' AND name IN ('merchantHome','merchantProduct','merchantStock','merchantOrder','merchantAftersale','merchantShop');` |

## 2026-12-18 · B-MT8 存量迁移回填（DML，零 DDL）

> 依据：`方案/商家维度与多租户/specs/迁移与切换规格.md` §3/§4；脚本 `document/sql/backfill-merchant-mt8.sql`（7 条幂等语句：商品归属补齐 / 购物车归属补齐 / 存量父单补 `legacy=1` 子单 / 存量明细挂子单 / 售后单匹配 5a 唯一明细 + 5b 多明细按属性值唯一命中 / legacy 子单 `refund_status` 一次性投影）。
> 执行前当场全量备份：`H:\mall-cloud-backup\daily\2026-12-18\mall-native-before-mt8-legacy-backfill-20261218-195214.sql`（1,647,430 B / SHA-256 `bba61cef5099f5634cf2081ad64cc2753f853fcaaac7838472dec7e69d0608c1` / 109 CREATE TABLE / `Dump completed` / exit 0）。恢复演练：在 13308 临时独立 mysqld 实例导入该备份，109 张表行数与 `CHECKSUM TABLE` 全同、11 张关键表 MD5 全同（证据 `.qoder-tmp/mt8/restore_drill.json`），演练后临时实例与数据目录已清理。
> 停写窗口：admin 8080 / portal 8085 / gateway 8201 / search 8081 及两前端 dev 均停，窗口内无写入；先在备份副本干跑（`.qoder-tmp/mt8/backfill_dry_result.json`）再对真实 `mall` 执行。

| 序号 | 语句 | 干跑（备份副本）影响行数 | 真实执行影响行数 | 说明 |
|---|---|---|---|---|
| 1 | `pms_product.merchant_id=0 WHERE IS NULL` | 0 | 0 | 存量 38 个商品已为 0 |
| 2 | `oms_cart_item` 从商品回填归属 | 0 | 0 | 存量 160 条购物车已是 0、无待补行 |
| 3 | 存量父单插入 `legacy=1` 子单 | 152 | 152 | 152 个存量父单各 1 条（总子单 3→155） |
| 4 | `oms_order_item.sub_order_id` 回填 | 186 | 186 | 存量 186 条明细挂到 legacy 子单（全表 190 条无空值） |
| 5a | 售后单按详情唯一匹配回填 | 13 | 13 | `order_id+product_id` 在本单明细唯一 |
| 5b | 多明细售后按属性值唯一命中 | 4 | 4 | 旧文本“颜色：金色;内存：16G” vs JSON 值对唯一命中 |
| 6 | legacy 子单 `refund_status` 投影 | 10 | 10 | 分布：0/142、1/8、3/1、4/1 |
| 残留 | 未匹配售后 9 条（id 18~26） | 9 | 9 | 对应订单 17/18/19 在 `oms_order_item` 无任何明细（源数据缺口），按规格不猜、留 NULL 并登记 |

**真实执行与三栏验证（2026-12-18，`.qoder-tmp/mt8/backfill_real_result.json`）**：第一遍影响行数 `0/0/152/186/13/4/10`；第二遍 7 条语句全部 0 行、两次指纹全同（幂等）。结构栏：`ums_merchant` 9 列 / `ums_merchant_user` 9 列 / `oms_sub_order` 29 列 + `uk_parent_merchant`、`uk_sub_order_sn` 在位；`pms_product.merchant_id`、`oms_cart_item.merchant_id`、`oms_order_item.sub_order_id`、`oms_order_return_apply` 7 个新列、`ums_menu.realm` 均在位。数据栏：关键表 MD5 仅 `oms_order_item`、`oms_order_return_apply`、`oms_sub_order` 变化（其余 `pms_product/pms_sku_stock/oms_cart_item/oms_order/ums_member/ums_menu/sms_coupon/sms_coupon_history` 不变）；行数仅 `oms_sub_order` 3→155 变化。金额栏：153 个父单逐单核对六项（total/pay/freight/promotion/coupon/integration）差异 **0 行**；`legacy=1` 子单 152 = 存量父单数、无子单父单 0、孤儿明细 0、明细子单父单错配 0、重复 legacy 子单 0、售后挂错 0；9 条残留售后未挂明细见上（源订单无明细）。见 `.qoder-tmp/mt8/snapshot_real_before.json`、`snapshot_after.json`。

## 2026-12-19 · B-MT9-5 商家结算菜单种子与契约夹具（DML，零 DDL）

> 归属：B-MT9-5 前端两 realm 联调；本机原生 MySQL `8.0.40:3307 / mall`。执行前当场全量备份 `H:\mall-cloud-backup\daily\2026-12-19\mall-native-before-mt95-seed-fixture-20261219-215105.sql`（1,701,880 B / SHA-256 `8258e29a2d5bc41e1f88b92fdb78c60562a9d34645bcce1e9d45bcf3617e0b04` / 118 CREATE TABLE / `Dump completed` / exit 0）。

| 脚本 | 类型 | 改了什么 | 结果 | 回滚 |
|---|---|---|---|---|
| `document/sql/seed-merchant-settlement-menus.sql` | DML 种子 | `ums_menu` 追加 6 条 `realm='merchant'` 结算菜单（merchantSettlement 结算总览 / merchantSettlementLedger 余额流水 / merchantSettlementDetail 子单结算明细 / merchantWithdrawal 提现管理 / merchantStatement 月结单 / merchantInvoice 发票管理，sort 7~12） | ✅ 已执行（rc=0；新增 id 35~40，商家菜单共 12 条；按 `(realm='merchant', name)` 判重，重复执行不新增） | `DELETE FROM ums_menu WHERE realm='merchant' AND name IN ('merchantSettlement','merchantSettlementLedger','merchantSettlementDetail','merchantWithdrawal','merchantStatement','merchantInvoice');` |
| 契约联调夹具（脚本内联，未落文件） | DML 夹具 | `oms_settlement_config` 行 id=1（5%/2%/最低 1 元/configured=1）；9101 余额 100 与种子流水；9101/9102 月结单 2026-10（净服务费 10） | ✅ 已执行（rc=0；契约测试通过后库内留存 2 笔 9101 提现、1 张 9101 发票、3 份月结单、9101/9102/9103 余额与 SETTLE 流水，属测试数据，不参与结算扫描之外的业务判据） | 按 `merchant_id IN (9101,9102,9103)` 或 `biz_no LIKE 'CONTRACT-MT95%'` 清理对应行；D92 四步回滚时以本节备份恢复 |

## 2026-12-20 · B-MT9-6 全量回归夹具补件（仅测试夹具，零真实库 DDL）

- **新增脚本** `document/sql/upgrade-merchant-mt9-merchant-rate.sql`：仅含 `ums_merchant` 的 `commission_rate` / `service_fee_rate` 两列（#51 的子集）。用途 = 门户 IT 夹具（`mall-portal` 的 `MallMysqlContainer.SCHEMA_SCRIPTS`）补齐列；`UmsMerchantMapper` 的列清单已含这两列，门户夹具缺列会在登录/商品查询报 `Unknown column 'commission_rate'`（B-MT9-6 全量回归首跑现证）。管理后台夹具仍由 `upgrade-merchant-mt9-settlement.sql` 一次带全，不重复挂本子集。
- **未在真实库执行**：真实本机库已由 #51 一次带上两列，无需再次执行；门户夹具只改列不加表，`EXPECTED_TABLES=107` 不变。回滚同 #51 的 `ALTER TABLE ums_merchant DROP COLUMN service_fee_rate, DROP COLUMN commission_rate;`。

## 2026-12-30 · AG-P2 质量账本只读口径补权（授权 G-138，零 DDL / 零 DML）

> 归属：AG-P2（注册表数据化）Task 7 的 `GET /ops/quality/ledger` 新增只读字段 `false_positive_by_reason`
> （`ops_audit_event` 中 `FALSE_POSITIVE` 按 `reason_code` 分组计数）。该聚合由 `ops_reader` 只读连接执行，
> 而此前 `ops_audit_event` 只授了 `ops_writer`/`ops_writer_admin`/`ops_definer`，`ops_reader` 读会报 1142 ⇒
> 新字段在生产会永远为空且被降级吞掉。本行只补一条表级 SELECT，不改表结构、不改业务数据。

| 脚本 / 登记处 | 类型 | 改了什么 | 结果 | 回滚 |
|---|---|---|---|---|
| `document/sql/upgrade-ops-user.sql` 新增 G-138（授权清单 + `ops_priv_ledger` 断言表 `ops_reader/ops_audit_event/action/Select/present`） | 授权（零 DDL/DML） | `GRANT SELECT ON mall.ops_audit_event TO 'ops_reader'@'%'` | ✅ 2026-12-30（本机原生 MySQL 8.0.40:3307 / mall）：D92 四步——① 当场全量备份 `.qoder-tmp/ag-p2/d92_audit_grant.py backup` → `H:\mall-cloud-backup\daily\2026-12-30\mall-native-before-ops-reader-audit-grant-20261230.sql`（1,707,786 B / 118 `CREATE TABLE` / `Dump completed` / exit 0 / SHA-256 `5938e646c33d92b4820d944aa89b0509e94c763fa80dcfb261b5dc4ec24bd1a8`）；② 本行与 `upgrade-ops-user.sql` G-138 先登记后发；③ 两栏验证：结构栏对象数 120（基表 118 + 2 视图）前后不变、`information_schema.table_privileges` 新增恰 1 行 `ops_reader / ops_audit_event / SELECT`（其余 10 行原样）；数据栏六张关键表行数与 `CHECKSUM TABLE` 前后一致（incident 91 / audit_event 212 / incident_evidence 232 / diagnosis_run 44 / oms_order 154 / pms_sku_stock 131），`pms_sku_stock` 98/102 红线仍 `-24/-8`；`ops_reader` 真实口令不在本机可读位置，未做真账号读探针（以 `table_privileges` 字典为授权真源）；④ 临时备份无额外件（daily 照留 14 天） | `REVOKE SELECT ON mall.ops_audit_event FROM 'ops_reader'@'%';`（回退前先回退质量账本 `false_positive_by_reason` 读取或接受其再次降级为空） |
