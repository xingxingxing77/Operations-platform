# 数据结构变更台账

> 规则：**本期只加不删**；新列一律可空、老代码不感知 → 紧急回滚只 revert 代码，表结构原地保留，真正回收单独排期。
> 上线顺序固定：DDL → Nacos 配置发布（纯 ASCII）→ 应用滚动 → 开关打开。**禁止先开开关再建表。**
> 每次执行 DDL 前，把将要执行的 SQL 原文贴进 `logs/`，执行后在这里更新「已执行」列与证据。

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 1 | `document/sql/upgrade-seckill.sql` | 新表 `oms_seckill_purchase` | 限购与幂等落库：`UNIQUE KEY uk_member_session_product(member_id,session_id,product_id)`（`:17`，限购兜底）、`UNIQUE KEY uk_seckill_idempotency_key(idempotency_key)`（`:18`，请求级去重） | ✅ 阶段一 | `DROP TABLE oms_seckill_purchase` |
| 2 | 同上 | 新表 `oms_seckill_stock_audit` | 预热/校对的审计流水（操作人、时间、原值→新值），`KEY idx_seckill_audit_goods(seckill_goods_id, create_time)`（`:34`） | ✅ 阶段一 | `DROP TABLE oms_seckill_stock_audit` |
| 3 | `document/sql/upgrade-comment.sql` | `pms_comment` 增列 | `member_id BIGINT NULL`、`order_item_id BIGINT NULL`、`INDEX idx_member_id`、`UNIQUE KEY uk_order_item(order_item_id)`（`:7-11`） | ✅ 阶段二（表原为 0 行） | `DROP INDEX uk_order_item, DROP COLUMN order_item_id, DROP COLUMN member_id` |
| 4 | `document/sql/upgrade-payment.sql` | `oms_order_return_apply` 增列 | `refund_trade_no VARCHAR(64)`、`refund_amount DECIMAL(10,2)`、`refund_status TINYINT(0 已发起/1 成功/2 失败)`、`UNIQUE KEY uk_refund_trade_no`（`:6-10`） | ✅ 阶段三 | `DROP INDEX uk_refund_trade_no, DROP COLUMN ...`（列均可空，老代码不感知） |
| 5 | `document/sql/seed-seckill-relation.sql` | `sms_flash_promotion_product_relation` 种子数据 | 秒杀价/场次可售量/限购（**代定值，待业务认可**） | ✅ 演示环境 | 按 `id` 删行 |
| 6 | — | `mall.sql` | 全量基线（MySQL **5.7** 风格导出） | 现库已存在 | ⚠️ **导入 MySQL 8.0 容器未验证**，是阶段六最高风险项；失败则改「dump 本地 3307 现库」或手工最小 schema |
| 7 | `document/sql/upgrade-return-tracking.sql` | `oms_order_return_apply` 增列（`T-48`①） | `company VARCHAR(64) NULL`、`company_no VARCHAR(64) NULL`（两列追加在表尾，**不加索引/唯一键/生成列**） | ✅ **本机两个可达库都已执行**：`mall`（dev，2026-09-24 00:1x）与 `mall_t0`（T0 冒烟库，00:5x）—— 均用户明确授权我方执行。🔴 **真·生产在别的机器上、我方够不着**，那一侧仍未执行，归用户/DBA。证据（两库同形）：执行前 `information_schema` 两列 0 命中、`mall` 22 行/`mall_t0` 21 行；执行后两列 `varchar(64)` `is_nullable=YES`、行数与 `CHECKSUM`（`mall` 2694049927 / `mall_t0` 416225462）**逐字未变**、事务内「写值→ROLLBACK」回读正确（MySQL `8.0.46`，表尾追加走 INSTANT） | `DROP COLUMN company_no, DROP COLUMN company`；🔴 先回滚代码里的守卫与 `selectRefundContext` 再删列 |
| 8 | `document/sql/upgrade-es-sync-fail.sql` | 新表 `pms_es_sync_fail_log`（批24，解 D53 代价①②） | 商品 ES 刷新的**失败账**：`product_id` + `fail_reason`(give_up/queue_full/task_error/shutdown) + `attempts` + `last_error` + `status`(PENDING/RESOLVED) + `replay_time`；两个二级索引 `idx_status_create` / `idx_product_status`；**不改任何老表** | ✅ **仅本机 dev 库 `mall`**（2026-09-24 14:2x，用户明确授权我方执行；`CREATE` 幂等复跑 + `ALTER ADD KEY` 全 rc=0，回读 10 列 / 3 索引，库内表数 78→79）。🔴 生产与其他环境仍未执行，归用户/DBA | `DROP TABLE IF EXISTS pms_es_sync_fail_log;`（🔴 先回滚代码里那三处落表调用；写入全在 try/catch 内，反序也只是刷一行日志）。执行器与读数见 `logs/2026-09-24-批24-ES同步失败账与重放.md` |
| 9 | `document/sql/upgrade-member-ai-preference.sql` | 新表 `ums_member_ai_preference`（T-53 / D43 第 5 条） | 会员 AI 跨会话偏好：`member_id` 唯一键 + `preferences json` + `update_time` + `delete_status` 软删位，共 5 列；🔴 无画像列（§3.2 阴性对照 = 0 命中） | ✅ **已执行 2026-09-29 17:3x**（云机 dev 库；执行权按 **D71** 当次移交；执行前全库备份 gzip 62,798 B / 解压 386,259 B / 79 条 CREATE，执行后 `total_tables=80`） | `DROP TABLE ums_member_ai_preference`（包内 §4，当前零代码依赖 ⇒ 可直接删） |

🔴 **批61 现库核对（2026-09-28 18:0x，只读、零 DDL）**：上表第 **1~8** 行的对象逐条打到**服务当前实际连接的云机 dev 库**（`mall-mysql` 容器 / `mall` 库 / MySQL **8.0.27** / 表数 **79**）数过，**全部已在**：第 7 行两列 `information_schema.columns` 数到 **2**（表 23 行、checksum `2598546320`）、第 1 行的唯一键已是换名后的 `uk_member_session_product_active`（四段，旧名命中 **0**）、`active_flag` 在位（`tinyint VIRTUAL GENERATED`）、第 8 行 `pms_es_sync_fail_log` 表 1/列 **10**/索引 **3**、第 5 行种子 **47** 行。⇒ **第 7、8 行「已执行」栏里那句「生产与其他环境仍未执行」现在只剩生产那一枚**；本行不修改第 7/8 行原文（那是当时那两枚本机库的历史读数），执行包与逐条判据见 `docs/operations/dba-execution-package-T48-T19.md` §5，取证 `logs/2026-09-28-批61-两件DDL的现库差集读数与dev侧结案.md`。

🆕 **第 9 行（`T-53` · 批67 出包 · 2026-09-29）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 9 | `document/sql/upgrade-member-ai-preference.sql` | 新表 `ums_member_ai_preference`（解 D43 第 5 条「跨会话记忆归会员域」的**唯一新增表**） | 会员 AI 跨会话偏好：`member_id`(bigint NOT NULL, **`UNIQUE KEY uk_member_id`** 一人一行) + `preferences`(**`json`，🔴 本仓首例**) + `update_time`(datetime) + `delete_status`(int 软删位)；**只有这四件**（画像列不进，包 §3.2 有可执行阴性对照）。表选项 `InnoDB` + **`utf8mb4/utf8mb4_unicode_ci`**（🔴 按本文件下面那条「新建表统一 utf8mb4」的约定，**不抄**同域既有表的遗留 `utf8`）+ `ROW_FORMAT=DYNAMIC` | ⛔ **dev 与生产都未执行**（我方只读预检：云机 dev 库表数 0 复证、零 DDL；批67 明令不写 mall-ai 代码 ⇒ **现在零代码依赖**） | `DROP TABLE IF EXISTS ums_member_ai_preference;`（🔴 先摘代码里的读/写口再删表）。执行包 `docs/operations/dba-execution-package-T53.md`，签字位空着 |

🔴 **第 9 行的现库读数（批67，2026-09-29 02:4x，只读）**：云机 dev 库（`mall` / MySQL **8.0.27** / 表数 **79**）目标表数到 **0**；全 schema 同名冲突**空**；命名近邻只有 10 张既有 `ums_member*`（无偏好类）；同域兄弟表 `ums_member_statistics_info` / `ums_member_tag` **都在**；`delete_status` 在本仓共 **3** 处（`oms_cart_item`/`oms_order`/`pms_product`，**都不在 `ums_*` 域**）；全库 `data_type='json'` **零命中** ⇒ 第 9 行那列 `preferences` 是本仓第一个 `json` 列，取舍写在包 §3.2。

🆕 **第 10 行（批68 · A2.0 落库工装 · 2026-09-29）**：

| # | 脚本 | 对象 | 变更 | 已执行 | 回滚 |
|---|------|------|------|--------|------|
| 10 | `document/sql/upgrade-cms-help.sql` | `cms_help_category`（5 分类）+ `cms_help`（16 条 FAQ）**种子数据** | **零 DDL、零改表**：两表早已在 `document/sql/mall.sql`（`:24`/`:44`）建好 ⇒ 本脚本只 `INSERT` 分类与条目、再 `UPDATE cms_help_category.help_count` 回填（不手写死）。🔴 语料来源见下条：**本轮生成、待业务复核** | ⛔ **dev 与生产库都未执行**（我方只出脚本）。IT 侧已由四份夹具清单点名（`MallMysqlContainer` / `AdminItMiddleware` / `SearchItMiddleware` / `ContainerSmokeIT`）随容器装载 | 文件末 §4 已带注释形态的 `DELETE`（删分类 1~5 与条目 1~16）——两张表播种前都是 **0 行**，回滚即回到 0 |

🔴 **第 10 行的语料来源与状态（批68 照实记）**：规格 `plan-archive/designs/2026-09-23-RAG-1-FAQ语料填表规格.md` §7 里说的「12 条文案主体可留」对应的**原回收件不在盘上**（2026-09-29 全仓 `grep` 关键词 0 命中；该规格文件本身只有生成指令 §1 与判决 §7，正文一行都没有）⇒ 本轮据 §1「本仓已实现的事实」表**生成** 16 条并落 §7 必改清单（分钟数具体化 120/60、秒杀中性、退款写「申请售后」、评价入口真表述），**未落任何本仓不具备的能力词**（无理由/上门取件/一键/秒到账/追评/转赠/自助改地址）。⛔ 业务若给正式文案，整份替换即可（表结构不动）。取证 `logs/2026-09-29-批68-A2.0落库工装与FAQ语料生成与四夹具点名.md`。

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
