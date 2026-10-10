-- ============================================================================
-- upgrade-ai-readonly-user.sql —— 重建 text2sql 只读账号 `ai_readonly`
-- ----------------------------------------------------------------------------
-- 为什么需要单独的脚本（批279 现证）：
--   `mysqldump <库名>` 是**库级导出**，它只带 schema/数据，**不带 MySQL 用户与授权**
--   （用户/授权住在 `mysql` 系统库里）⇒ 把云机 dump 灌进新库后，本机只有 `root`，
--   而 mall-ai 的 text2sql 读路径要用 `ai_readonly` 账号读那两个视图 ⇒ 必挂。
--   ⇒ **凡"重灌 MySQL"的流程都必须跑一遍本脚本**（见
--      docs/operations/cloud-middleware.md 的 15.8 与"重灌流程"一节）。
--
-- 账号来源与口令怎么取（⛔ 本文件不写明文）：
--   Nacos dataId `mall-admin-dev.yaml` 里有
--       mall.ai.query.readonly-username: ai_readonly
--       mall.ai.query.readonly-password: ENC(...)          ← jasypt 密文
--   用仓里的助手解密（密钥走文件、明文只走 stdout，见批235 的 EncryptHelper）：
--       java -cp ".qoder-tmp/b235;<jasypt-1.9.3.jar>" EncryptHelper .qoder-tmp/b235/master.key decrypt
--   （主钥另有仓外备份 E:\_mall-secrets\t46-jasypt-master.key；⛔ 明文不许进仓库/对话/本文件）
--
-- 授权面**逐行对齐云机**（最小权限，⛔ 不是 mall.*）：
--   GRANT USAGE ON *.* TO `ai_readonly`@`%`
--   GRANT SELECT ON `mall`.`v_ai_comment_aspect` TO `ai_readonly`@`%`
--   GRANT SELECT ON `mall`.`v_ai_product_overview` TO `ai_readonly`@`%`
--
-- 用法：把下面 CHANGE_ME 换成解出来的明文后整份执行（一行一处，改完即执行、别落盘留明文）：
--   docker exec -i <mysql容器> sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot mall' < upgrade-ai-readonly-user.sql
-- 回滚：DROP USER IF EXISTS 'ai_readonly'@'%';
-- ============================================================================

SET @pwd = 'CHANGE_ME';                       -- ← 只改这一处，值来自 Nacos 的 ENC 解密

SET @ddl = CONCAT("CREATE USER IF NOT EXISTS 'ai_readonly'@'%' IDENTIFIED BY '", @pwd, "'");
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

SET @pwd = NULL;                              -- 立刻丢掉变量里的明文

GRANT USAGE ON *.* TO 'ai_readonly'@'%';
GRANT SELECT ON `mall`.`v_ai_comment_aspect`   TO 'ai_readonly'@'%';
GRANT SELECT ON `mall`.`v_ai_product_overview` TO 'ai_readonly'@'%';
FLUSH PRIVILEGES;

-- ---- 判据（跑完自己读回三条）--------------------------------------------------
-- ① 授权与云机逐行相同：
--    SHOW GRANTS FOR 'ai_readonly'@'%';
-- ② 阳性对照（读视图应当通）：
--    SELECT COUNT(*) FROM mall.v_ai_product_overview;        -- 期望 > 0
-- ③ 阴性对照（读基表/建表应当被拒）：
--    SELECT COUNT(*) FROM mall.pms_product;                  -- 期望 ERROR 1142 denied
--    CREATE TABLE mall.__probe_should_fail (id INT);         -- 期望 ERROR 1142 denied
