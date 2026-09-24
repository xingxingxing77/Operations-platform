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
