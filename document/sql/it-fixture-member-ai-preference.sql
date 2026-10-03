-- ============================================================================
-- it-fixture-member-ai-preference.sql —— 🔴 **只给 IT 夹具（Testcontainers 那台一次性库）用**
-- ============================================================================
-- 来处：`document/sql/upgrade-member-ai-preference.sql` §2（T-53 建表段，**逐字照抄**）。
--
-- 为什么不直接把那份 DBA 包挂进 `MallMysqlContainer.SCHEMA_SCRIPTS`：
--   那个包是**给人分段执行**的作业单 —— §1 是前置核对（SELECT），§2 建表，§3 验证，
--   🔴 **§4 回滚里带 `DROP TABLE IF EXISTS ums_member_ai_preference;`**。
--   而夹具的表数断言是在**灌完全部脚本之后**才数的 ⇒ 整包挂进去会得到"建 → 80、删 → 79"，
--   于是 `EXPECTED_TABLES` 照样绿、**表却根本不在**（比直接报错阴得多）。
--   —— 这条陷阱是 10-04 批141 现证的，记 `plan/06` §12 与 `logs/2026-10-04-批141-*.md`。
--
-- ⚠️ 成对纪律：改 T-53 包 §2 的列形状，必须同步改这里。
--   这条不是口头约定 —— `MemberAiPreferenceIT.dbaPackageAndFixtureAreAPairedCopy()` 会逐字比对两段文本，改一边就红。
--   （口径照 `UnmigratedSchemaGuardIT`：判据要读**产品真正会跑的那份文本**，⛔ 别手抄一份当第二份知识。）
--
-- ⛔ 本文件**不对任何真实库执行**：dev/prod 的 T-53 已由用户 2026-09-29 17:3x 按 DBA 包执行完毕
--   （见 `docs/database/schema-changes.md` 第 9 行），生产侧再动它要走同一份包 + 签字位，不是走这个夹具。

CREATE TABLE `ums_member_ai_preference` (
  `id`           bigint(20)  NOT NULL AUTO_INCREMENT,
  `member_id`    bigint(20)  NOT NULL                COMMENT '会员 id；只从 aiTicket 取，参数不参与授权判定',
  `preferences`  json        NULL DEFAULT NULL       COMMENT 'AI 跨会话偏好（JSON 对象）；🔴 白名单字段，敏感项禁入',
  `update_time`  datetime    NULL DEFAULT NULL       COMMENT '最后一次写入/清除时间',
  `delete_status` int(11)    NOT NULL DEFAULT 0      COMMENT '软删位：0=有效 1=会员已自助清除',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_member_id` (`member_id`) USING BTREE
) ENGINE = InnoDB AUTO_INCREMENT = 1 CHARACTER SET = utf8mb4 COLLATE = utf8mb4_unicode_ci
  COMMENT = '会员AI跨会话偏好' ROW_FORMAT = DYNAMIC;
