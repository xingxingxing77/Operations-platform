-- ============================================================================
-- AI · mall-ai 的 prod 档 checkpoint 建表包（PostgreSQL）
-- ============================================================================
-- 🔴 状态：**⚪ 未执行**（本包出在批256，同批只交代码接缝的判据与这份纸面件，⛔ 没装包、没起库、没建表）
-- 归属：`plan/04-AI能力与RAG.md` §8 第 1 行 + `docs/decisions.md` D86（默认 SQLite / 何时才谈换后端）
-- 执行权：用户 / DBA —— AGENTS.md §2「任何 DDL」我方零执行权；本文件里唯一有副作用的一段是 §2。
--
-- 🔴 目标引擎：PostgreSQL。⚠️ **不是本仓那枚 MySQL**（云机 dev 库 `mall` = MySQL 8.0.27）。
--    期望 server_version >= 12（JSONB 需 9.2+；`CREATE INDEX CONCURRENTLY IF NOT EXISTS` 需 9.5+；
--    `ADD COLUMN IF NOT EXISTS` 需 9.6+）。
-- 🔴 实例归属未定：本机唯一那枚 Postgres 属 **langfuse 栈**（`docker-compose-observability` 那一套），
--    AGENTS §2 禁启停别人的容器，且它当前 Exited ⇒ 不在射程内。
--    §0 的前置问题（哪枚实例 / 哪个库 / 谁持有 CREATE 权）不由代码回答。
--
-- 🔴 §2 那十条语句是**逐字**取自 `langgraph_checkpoint_postgres-3.1.2` wheel 里的
--    `langgraph/checkpoint/postgres/base.py::MIGRATIONS`（生成脚本 `mall-ai/.qoder-tmp/w2-gen-pg-package.py`）。
--    ⛔ 不要手改、不要"合并成净形状"：净形状会悄悄固化上游在第 4 条做的选择（`blob` 去 NOT NULL），
--    那正是本仓反复审出来的"两个真相"那一类缺陷。版本号（0..9）必须与库里的位置一一对应。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 0. 前置核对（全只读；期望值写在行内注释里）
-- ---------------------------------------------------------------------------
SHOW server_version;                              -- 期望 >= 12
SELECT current_database(), current_schema();      -- 期望 = 交付给 mall-ai 的那枚库/那把 schema
SELECT to_regclass('checkpoint_migrations') AS m0, to_regclass('checkpoints') AS m1,
       to_regclass('checkpoint_blobs') AS m2, to_regclass('checkpoint_writes') AS m3;
                                                 -- 期望 4 个 NULL（首跑；非 NULL 见 §4 的判前问）
SELECT count(*) AS existing_ai_tables            -- 期望 0
  FROM pg_tables WHERE schemaname = current_schema()
   AND tablename IN ('checkpoint_migrations','checkpoints','checkpoint_blobs','checkpoint_writes');


-- ---------------------------------------------------------------------------
-- 1. 应用角色（🔴 只给 DML：mall-ai 进程的执行权不存在，这一节就是那条禁令的机器可读形式）
--    ⚠️ 口令真值⛔绝不进本仓（AGENTS §3）：`CHANGE_ME` 由 DBA 侧替换，仓库里只留占位。
-- ---------------------------------------------------------------------------
-- CREATE ROLE mall_ai LOGIN PASSWORD 'CHANGE_ME';
-- GRANT USAGE ON SCHEMA <schema> TO mall_ai;
-- （§2 建完之后）
-- GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA <schema> TO mall_ai;
-- 🔴 明确 NOT 授予：CREATE / ALTER / DROP。核对（期望 false）：
-- SELECT has_schema_privilege('mall_ai', current_schema(), 'CREATE') AS must_be_false;


-- ---------------------------------------------------------------------------
-- 2. 建表（🔴 唯一有副作用的一段；逐字 = 上面说的那份 MIGRATIONS，版本号 0..9）
--    ⚠️ 每条**单独 autocommit 执行**：v6~v8 是 `CREATE INDEX CONCURRENTLY`，
--       放进 `BEGIN; ... COMMIT;` 事务块里会当场报错 —— 那是 PostgreSQL 的规则，不是我们的选择。
--    ⚠️ 这段就是 saver 自己的 `setup()` 会发的东西；我们**永不显式调它**
--       （3.1.2 的 PG saver 没有任何内部 `setup()` 调用点，一手核过 wheel ⇒ "永不调"是一条可 grep 的断言）。
-- ---------------------------------------------------------------------------

-- v0
CREATE TABLE IF NOT EXISTS checkpoint_migrations (
    v INTEGER PRIMARY KEY
);

-- v1
CREATE TABLE IF NOT EXISTS checkpoints (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    checkpoint_id TEXT NOT NULL,
    parent_checkpoint_id TEXT,
    type TEXT,
    checkpoint JSONB NOT NULL,
    metadata JSONB NOT NULL DEFAULT '{}',
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id)
);

-- v2
CREATE TABLE IF NOT EXISTS checkpoint_blobs (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    channel TEXT NOT NULL,
    version TEXT NOT NULL,
    type TEXT NOT NULL,
    blob BYTEA,
    PRIMARY KEY (thread_id, checkpoint_ns, channel, version)
);

-- v3
CREATE TABLE IF NOT EXISTS checkpoint_writes (
    thread_id TEXT NOT NULL,
    checkpoint_ns TEXT NOT NULL DEFAULT '',
    checkpoint_id TEXT NOT NULL,
    task_id TEXT NOT NULL,
    idx INTEGER NOT NULL,
    channel TEXT NOT NULL,
    type TEXT,
    blob BYTEA NOT NULL,
    PRIMARY KEY (thread_id, checkpoint_ns, checkpoint_id, task_id, idx)
);

-- v4
ALTER TABLE checkpoint_blobs ALTER COLUMN blob DROP not null;

-- v5
SELECT 1;

-- v6
CREATE INDEX CONCURRENTLY IF NOT EXISTS checkpoints_thread_id_idx ON checkpoints(thread_id);

-- v7
CREATE INDEX CONCURRENTLY IF NOT EXISTS checkpoint_blobs_thread_id_idx ON checkpoint_blobs(thread_id);

-- v8
CREATE INDEX CONCURRENTLY IF NOT EXISTS checkpoint_writes_thread_id_idx ON checkpoint_writes(thread_id);

-- v9
ALTER TABLE checkpoint_writes ADD COLUMN IF NOT EXISTS task_path TEXT NOT NULL DEFAULT '';


-- 版本账：`setup()` 本来会逐条 INSERT 进 checkpoint_migrations；我们永不调它，
-- 这一段让那张账表与 §2 的真实形状一致（saver 读它来判"这库是哪一版"）。
INSERT INTO checkpoint_migrations (v) VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9)
  ON CONFLICT (v) DO NOTHING;


-- ---------------------------------------------------------------------------
-- 3. 验证（只读；每条都带期望值。⚪ 空集一律写成 COUNT 形式 —— 批内现证空集在批模式下什么都不印）
-- ---------------------------------------------------------------------------
SELECT count(*) AS migrations_rows               -- 期望 10
  FROM checkpoint_migrations WHERE v BETWEEN 0 AND 9;
SELECT count(*) AS thread_indexes                 -- 期望 3
  FROM pg_indexes WHERE schemaname = current_schema() AND indexname LIKE '%thread_id_idx';
SELECT count(*) AS invalid_indexes                -- 期望 0（CONCURRENTLY 中途失败会留下 INVALID 索引，
  FROM pg_index i                                  --   它不服务查询却占着名字，第二次 CONCURRENTLY 建同名会撞）
 WHERE i.indisvalid = false;
-- v4 与 v9 的净效果（成对断言的锚点，判据拿它们与库内形状比）：
SELECT column_name, is_nullable FROM information_schema.columns
 WHERE table_name = 'checkpoint_blobs' AND column_name = 'blob';        -- 期望 YES（v4 去掉了 NOT NULL）
SELECT column_name, column_default FROM information_schema.columns
 WHERE table_name = 'checkpoint_writes' AND column_name = 'task_path';  -- 期望 ''::text


-- ---------------------------------------------------------------------------
-- 4. 回滚（保持注释态；顺序 = 先回代码再删表，同 `docs/database/schema-changes.md` 第 8/9 行口径）
-- ---------------------------------------------------------------------------
-- 🔴 第一步是判据不是动作：这一档里有没有活的对话态？
-- SELECT count(*) FROM checkpoints;   -- 期望 0；若非 0：先把 `mall.ai.checkpointer` 改回 sqlite 并重启
--                                     --   （对话态会随 SQLite 那份重新长出来，PG 这份是留底不是真相）
-- DROP TABLE IF EXISTS checkpoint_writes;
-- DROP TABLE IF EXISTS checkpoint_blobs;
-- DROP TABLE IF EXISTS checkpoints;
-- DROP TABLE IF EXISTS checkpoint_migrations;
-- DROP ROLE IF EXISTS mall_ai;        -- 仅当该角色只服务这一档
