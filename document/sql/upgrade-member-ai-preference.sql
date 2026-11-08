-- 🔴 2026-11-08 剔除对话链（mall-dev 决策 D114）：本脚本建的 `ums_member_ai_preference` 表已 DROP
--（schema-changes 第 30 行，D92 四步，代码读/写口已于批A/B 摘除）。本文件保留为历史 DDL 记录，
-- ⛔ 不再对任何库执行（重灌需求见第 30 行回滚栏）。
-- ============================================================================
-- T-53 · 新建表 `ums_member_ai_preference`（会员 AI 跨会话偏好，唯一新增表）
-- ============================================================================
-- 归属：D43 第 5 条裁决「记忆两层，各有唯一真相」的跨会话那一层。
-- 执行权：⛔ 在用户 / DBA。本文件由开发方出包，**我方一条语句都没有在真实库上执行过**
--        （只读预检跑过，见 docs/operations/dba-execution-package-T53.md §2）。
-- 自包含：预检 → 建表 → 验证 → 回滚四段都在本文件里；DBA 不需要读计划树。
--
-- 🔴 适用范围：本脚本按 MySQL 8.0 写（云机 dev 库实测 VERSION() = 8.0.27）。
--    表结构对齐同域既有表 `ums_member_statistics_info` 的**类型与索引写法**；
--    🔴 字符集**刻意不抄它**：那 79 张表是遗留 5.7 dump 的 `utf8/utf8_general_ci`，
--    而本仓 `docs/database/schema-changes.md` §建表/改表约定 明文规定**新建表统一 utf8mb4** ⇒ 本表按约定走。
--    （本表无任何字符型列，charset 对存储无实际影响；照约定走是为了不给"新表该用什么"留第二种答案。）
--    唯一一处**本仓首例**是 `json` 类型列，理由与取舍见包 §3.2。
--
-- 红线回溯（本文件每条语句指回 D43 的哪一条）：
--   ① 表的存在性            ← D43 第 5 条「跨会话＝会员域…**唯一新增** ums_member_ai_preference」
--   ② 列清单只有四件        ← D43 第 5 条「降级为空画像」＋「不存敏感项」（⇒ 画像列一律不进本表）
--   ③ 软删位 + 自助清除     ← D43 第 5 条「提供自助清除」
--   ④ 以 member_id 为键     ← D43 第 6 条「member_id 只从票取、**参数不参与授权判定**」
--   ⑤ 表是真相 / Redis 可丢 ← D43 第 5 条「Redis 在本仓可回收不能当真相」
-- ============================================================================


-- ============================================================================
-- 1. 前置核对（🔴 全只读，无副作用；期望值已写死在注释里）
-- ============================================================================

-- 1.1 目标表是否已存在 —— 期望 0。非 0 ⇒ 这枚库已建过，跳到 §3 验证，**不要再执行 §2**。
SELECT COUNT(*) AS table_exists
  FROM information_schema.tables
 WHERE table_schema = DATABASE()
   AND table_name   = 'ums_member_ai_preference';

-- 1.2 同名冲突扫描（含其它 schema）—— 期望空。
SELECT table_schema, table_name
  FROM information_schema.tables
 WHERE table_name = 'ums_member_ai_preference';

-- 1.3 命名近邻扫描（确认没有别人已经建过一张同用途的表）—— 期望只回下面这 10 张既有 ums_member* 表。
SELECT table_name
  FROM information_schema.tables
 WHERE table_schema = 'mall'
   AND (table_name LIKE 'ums_member%' OR table_name LIKE '%preference%' OR table_name LIKE '%ai_pref%')
 ORDER BY 1;

-- 1.4 引擎基线（本表 ENGINE 抄这两行；🔴 **字符集不抄** —— 这两张是遗留 utf8/utf8_general_ci，
--     而新建表按 `docs/database/schema-changes.md` §建表/改表约定 走 utf8mb4/utf8mb4_unicode_ci）—— 期望 InnoDB + utf8_general_ci。
SELECT table_name, engine, table_collation
  FROM information_schema.tables
 WHERE table_schema = 'mall' AND table_name IN ('ums_member', 'ums_member_level');

-- 1.5 会员 id 类型对齐 —— 期望 `id` = bigint，本表 member_id 必须同型（否则 join 隐式转换、索引失效）。
SELECT column_name, column_type
  FROM information_schema.columns
 WHERE table_schema = 'mall' AND table_name = 'ums_member' AND column_name = 'id';


-- ============================================================================
-- 2. 建表（🔴 本段是唯一有副作用的部分；执行前请确认 1.1 回 0）
-- ============================================================================
-- 列清单 = D43 红线必需的四件 + 结构性主键，一共五行。**没有第六列**：
--   · 没有画像列（年龄/性别/收入/预算/消费档…）：D43 第 5 条「不存敏感项」—— 画像属于会员域既有表
--     （`ums_member_statistics_info` / `ums_member_tag`），需要时 join 取，不复制进本表。
--   · 没有 `create_time`：卡上只许「四件」，且「会员首次写入时刻」在本用途里没有判据依赖它。
--   · 没有会话态字段（current_agent / hop_count / pending_topic…）：那些归 LangGraph checkpoint，
--     按 D43 第 4 条进 State，**不进库**。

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


-- ============================================================================
-- 3. 验证（🔴 建表后跑；前三段是形状判据，第四段是"没多列"的阴性对照）
-- ============================================================================

-- 3.1 列清单契约：期望恰好 5 行，且列名/类型逐字等于下面这组。
--     （把期望值写进 SQL 而不是"人工看"，这样以后有人加列会当场露出来。）
SELECT column_name, column_type, is_nullable, column_default
  FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'ums_member_ai_preference'
 ORDER BY ordinal_position;

SELECT COUNT(*) AS col_count
  FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'ums_member_ai_preference';
-- 期望 col_count = 5

-- 3.2 🔴 阴性对照「画像列没进来」：期望 0 行。
--     这条是 §2 那句「没有画像列」的**可执行形式**——没有它，红线只是注释。
SELECT column_name
  FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'ums_member_ai_preference'
   AND (column_name REGEXP 'age|gender|sex|income|salary|budget|level|tag|portrait|profile'
        OR column_name LIKE '%money%' OR column_name LIKE '%amount%');

-- 3.3 唯一键在位：期望 `uk_member_id` 恰好 1 行（col=member_id, non_unique=0）。
SHOW INDEX FROM ums_member_ai_preference;
-- 或等价的 information_schema 写法：
SELECT index_name, column_name, non_unique
  FROM information_schema.statistics
 WHERE table_schema = DATABASE() AND table_name = 'ums_member_ai_preference'
 ORDER BY index_name, seq_in_index;

-- 3.4 写入形状（应用侧落码后照此写；`ON DUPLICATE KEY UPDATE` 是"一人一行、可反复覆写"的唯一写法）：
--       INSERT INTO ums_member_ai_preference (member_id, preferences, update_time, delete_status)
--       VALUES (?, CAST(? AS JSON), NOW(), 0)
--       ON DUPLICATE KEY UPDATE
--         preferences = VALUES(preferences),
--         update_time = VALUES(update_time),
--         delete_status = 0;
--     ⚠️ 参数是 JSON 文本，由应用侧（mall-ai / Java 任一写口）序列化后传入；不要拼 SQL 字符串。

-- 3.5 🔴 会员自助清除（D43 第 5 条「提供自助清除」的可执行形状 —— 卡上要求"不留以后再定"）：
UPDATE ums_member_ai_preference
   SET preferences  = JSON_OBJECT(),
       delete_status = 1,
       update_time   = NOW()
 WHERE member_id = ?;
--     语义三条（照此落码，别各写一套）：
--       · 清空偏好内容（不是只置标志）；`JSON_OBJECT()` = 空对象，比 NULL 更容易在读取侧判"已清空"；
--       · `delete_status = 1` 留下"这位会员明确清除过"的痕迹 ⇒ 区别于"从没写入过"（无行）；
--       · **不物理删行**：行还在、键还在 ⇒ 会员再次使用时走 3.4 的 ON DUPLICATE 覆写，不会插出第二行。
--     ⚠️ 若产品口径改成"必须不可恢复地抹除"，那是另一件事（物理 DELETE + 备份轮转），要单独走一轮，
--        本包不代它决定（卡上只要求"软删位 + 自助清除"）。

-- 3.6 读取形状：
--       SELECT member_id, preferences, update_time, delete_status
--         FROM ums_member_ai_preference
--        WHERE member_id = ? AND delete_status = 0;
--     读取侧口径：`delete_status = 0` 才算有偏好；回 `NULL preferences` 或空对象 = 降级为空画像
--     （D43 第 5 条「降级为空画像」），**不是错误**。

-- 3.7 表是真相 / Redis 可丢（D43 第 5 条）—— 本表**不依赖任何缓存**：
--       · 缓存（若日后加）只能是从本表读出来的副本、且**可随时整片丢弃**；
--       · 本表允许被单独 mysqldump / 单表恢复，不要求与 Redis 同生命周期；
--       · ⛔ 反向不成立：不许出现"偏好只存在 Redis、本表为空"的形态（那正是 D43 否掉三层记忆的
--         那半 —— Redis 在本仓是可回收会话库，`FLUSHDB` 是常规动作）。


-- ============================================================================
-- 4. 回滚
-- ============================================================================
-- 🔴 顺序：**先回滚代码，再删表**。理由：落码后读取侧会按本表 SELECT（3.6 形状），
--    先删表会让读口当场抛错；而先摘掉代码里的读/写口，表在着没人碰，删表才是无感的。
--    本包出包时（批67）**尚无任何代码依赖本表**（批67 明令不写 mall-ai 代码，也不接记忆功能）
--    ⇒ 那时是"零依赖期"，可以直接执行下面两句。
--
-- 🔴⛔ **10-04 批141 现证：那句话在今天已经不成立 —— 照它执行会删掉生产在读的表。**
--    代码侧依赖已经落地（现读三处，全在 src/main）：
--      · mall-portal/src/main/resources/dao/MemberAiPreferenceDao.xml 三条语句都打本表
--        （selectPreferences 的 SELECT、upsertPreferences 的 INSERT…ON DUPLICATE、clearPreferences 的 UPDATE）；
--      · MemberAiPreferenceServiceImpl 调它；MemberAiPreferenceController（/member/ai/preference）与
--        InternalAiPreferenceController（/internal/ai/preference）把这两条口对外挂着；
--      · mall-ai/app/memory/preference.py 读写同一张表。
--    活库侧（10-04 02:2x 只读现证，云机 mall 库）：T53_table=1、T53_rows=3 —— 表里已有真实行，
--    下面那句 DROP TABLE 是**连数据一起消失**。
--    ⇒ 今天的执行口径：① ⛔ 不许"直接执行 4.2"；② 必须先按本包 §4 自己那条顺序规则
--       **先摘代码里的读/写口并部署**，再回来删表；③ 留底要按现在有 3 行真数据来做（⛔ 别再按 rows=0 走）。

-- 4.1 确认无代码依赖（人工核对项，不是 SQL）：全仓 `grep -rn "ums_member_ai_preference" --include=*.java --include=*.xml --include=*.py`
--     期望（出包时）：只命中 SQL/文档，不命中任何 mapper / service / 视图。
--     🔴 10-04 批141 更正：这个阴性对照**今天必然翻红** —— 它会命中 MemberAiPreferenceDao(.java/.xml)、
--        MemberAiPreferenceServiceImpl、两个 Controller 与 mall-ai 的 memory/preference.py。
--        ⛔ 那不是你查错了，是依赖已经落地 ⇒ 本节的回滚前提不再成立。

-- 4.2 删表（⚠️ 数据一并消失；执行前若已有真实行，先 `SELECT COUNT(*)` 留底）
-- SELECT COUNT(*) FROM ums_member_ai_preference;   -- 留底
DROP TABLE IF EXISTS `ums_member_ai_preference`;

-- 4.3 回滚后复原核对（期望 0）
SELECT COUNT(*) FROM information_schema.tables
 WHERE table_schema = DATABASE() AND table_name = 'ums_member_ai_preference';


-- ============================================================================
-- 5. 签字位（🔴 空着 —— 由用户 / DBA 执行时填）
-- ============================================================================
-- 库实例（host:port / 库名）：__________________________
-- 执行人：__________________   执行时间：_____________
-- 执行前 1.1 读数：__________（期望 0）
-- 执行后 3.1 col_count：_______（期望 5）   3.2 画像列命中：_______（期望 0）
-- 是否同时执行了回滚：否 / 是（原因：__________________）
-- ============================================================================
