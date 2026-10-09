# DBA 执行包 · mall-ai 的 prod 档 checkpoint（PostgreSQL）—— ⚪ 未执行

**出处**：批256（2026-10-10）。**为什么会有这份纸面件**：归档 v3.0 计划把 prod 档写成 `AsyncPostgresSaver`
+ `AI_CHECKPOINTER` 开关（`plan-archive/_archive/2026-09-19-AI能力实施计划.md:78,247,394`），那一档**从未落地**；
分诊结论在 `plan/04-AI能力与RAG.md` §8 第 1 行：不是评估后否决，是没执行到，且此刻换后端**买不到能力**。
本包的作用 = 把"真要换时那四条 blocker 怎么解"写死，⛔ 不是排期，⛔ 未执行。

## 一、四条 blocker 与各自的确定解法

| # | blocker | 解法（已定，不是待定） | 一手依据 |
|---|---|---|---|
| 1 | **我方零 DDL 执行权**（AGENTS §2），而 PG saver 的 `setup()` 就是发 `CREATE TABLE` | 🔴 **由代码形状保证，不靠约定**：3.1.2 的 `AsyncPostgresSaver` **没有任何内部 `setup()` 调用点、也没有 `is_setup` 字段** ⇒ "永不调 `setup()`"是一条可 grep 的断言（SQLite 那侧相反，`aios.py` 有 5 处内部调用 `:360/:452/:530/:583/:636`）。建表交 DBA 按 `document/sql/upgrade-ai-checkpoint-postgres.sql` §2 执行 | 逐字读 wheel：`.qoder-tmp/pg-src/langgraph_checkpoint_postgres-3.1.2-py3-none-any.whl`（生成脚本 `mall-ai/.qoder-tmp/w2-gen-pg-package.py`） |
| 2 | **多一枚凭据**（DSN 里含口令），而本仓纪律是"真值只在 Nacos/env，仓库里只留无默认值占位" | DSN 作第 5 枚 **env-only 锁**进 `ENV_KEY_SOURCE`（`MALL_AI_CHECKPOINT_DSN`，`required=False` ⇒ 改成**条件必填**：`checkpointer=postgres` 而无 DSN ⇒ 当场 `ConfigError`）。白捡一层保护：`config.py:233-236` 那条"dataId 里仍带敏感键 ⇒ 拒绝启动"的反向守卫会自动覆盖它 | `mall-ai/app/config.py:43-48,233-236` 现读 |
| 3 | **`/health` 会漏口令**：现有 `_host()`（`config.py:187-189`）把 `scheme://` 之后、第一个 `/` 之前整段切出来 ⇒ 喂 `postgresql://u:secret@h:5433/db` 得到 `u:secret@h:5433`，而 `main.py` 启动日志与 `/health` 都打 `fingerprint()` | 新增 `_dsn_host()`（先 `rsplit("@", 1)` 再取 host:port），⛔ 复用 `_host()`；配一条判据：指纹里出现 `127.0.0.1:5433` 与 `unset`，但 `"secret"` 与用户名**必须不出现**（把 `_dsn_host` 换成 `_host` 该判据当场红） | `config.py:187-189` 逐行读过 |
| 4 | **"没建表"会被演成"图坏了"**：表缺时异常发生在 `cs_graph.ainvoke` 里，被 `main.py:731-741` 整体兜成 `200 + X-AI-Fallback` + 账本 `graph-error` ⇒ 归因错到产品身上 | 启动期一次只读核对（不需要任何表的 SELECT 权，`to_regclass` 只是元数据）：三张表任一不在 ⇒ **起不来**并在消息里指点那份变更单。⛔ 不许回落 SQLite（静默换存储 = 第二个真相） | `main.py:731-741`、`app/retention.py` 的 fail-safe 同口径 |

开关本身的形状（真要落码时）：`mall.ai.checkpointer` 进 **`OPTIONAL_KEYS`**（不进 REQUIRED：批66 那格「配齐五键 ⇒ 服务起得来」不许回归），
取值是**枚举** `sqlite | postgres`，拼错与给 `redis` 都当场 `ConfigError`（Redis 那一条由开关自己执行 `app/checkpoint.py` 抬头的爆炸半径裁决：
Sa-Token 会话态在同一枚 Redis 上，一次误 `FLUSHDB` 双杀）；`open_checkpoint()` 的两个分支同形（`AsyncPostgresSaver.from_conn_string` 与
SQLite 那侧一样是 `@asynccontextmanager` ⇒ `main.py:196/215/223` 那套 `__aenter__/__aexit__` 一行都不用改）。

依赖面实测：`langgraph-checkpoint-postgres 3.1.2` 要 `langgraph-checkpoint>=4.1,<5`（现装 4.2.0 ✓ 满足）、
`orjson>=3.11.5`（现装 3.12.0 ✓）、`psycopg>=3.2`、`psycopg-pool>=3.2` ⇒ **真要多装的只有两枚 psycopg**，
不动任何现有 pin。（本机 `.venv` 现证：这两枚与 PG 包本身都**未安装**。）

## 二、DBA 执行那一圈（顺序不可换）

1. §0 前置：确认**哪枚实例 / 哪个库 / 哪把 schema**、`server_version >= 12`、四张表当前都是 `NULL`（= 首跑）。
   🔴 本机唯一那枚 Postgres 属 **langfuse 栈**（当前 Exited），按 AGENTS §2 不在射程内 —— 本包不假设能用它。
2. 备份：按当轮 DBA 常规对本库出一次留底（本包目标若是独立新库，建库即"空库起步"，无需行级备份）。
3. §1 角色：**只授 DML**，明确 ⛔ 不授 `CREATE/ALTER/DROP`；用 `has_schema_privilege(...,'CREATE')` 回 `false` 作核对。
4. §2 建表：**逐条 autocommit**（v6~v8 是 `CREATE INDEX CONCURRENTLY`，放进事务块会当场报错 —— PG 的规则不是我们的选择）。
   ⛔ 不要"合并成净形状"：净形状会固化上游在 v4 做的选择（`blob` 去 NOT NULL），那正是本仓反复审出的"两个真相"缺陷类。
5. §3 验证：`checkpoint_migrations` 10 行、`%thread_id_idx` 3 行、`indisvalid=false` 0 行、
   `checkpoint_blobs.blob` 可空、`checkpoint_writes.task_path` 默认 `''::text`。
6. 代码侧才谈落码：装包 → 加开关 → 判据跑绿（能离线量的先量，真连库那一档在 DBA 建表当天用
   `probes/p1_checkpoint_langgraph.py` 加 `--backend postgres` 补，⛔ 不要把容器后端测试塞进默认 pytest 网 ——
   那是 A 档零服务的基线）。

回滚（§4，注释态保存）：**先回代码再删表** —— 若已切过 `postgres`，先把档位改回 `sqlite` 并重启（对话态会随
SQLite 那份重新长出来，PG 那份是留底不是真相），确认 `select count(*) from checkpoints = 0` 之后再 DROP。

## 三、什么时候这份东西才该被执行（触发条件，三条任一）

1. mall-ai 要起**第二个进程/副本**（含 `uvicorn --workers N`）⇒ 会话态必须跨进程共享；
2. 要按会员**审计对话历史**（跨进程读）⇒ 但那已经不是 checkpoint 而是业务数据，落业务表 = DDL，走 DBA 立项；
3. 出现明确的跨主机恢复/备份要求，且现场本来就有带备份与监控的 Postgres 运维。

⚠️ 反向提醒（同 §8 那段）：若"多实例"有一天真成立，**首选 MySQL 而不是 Postgres** —— 同业务库引擎、
既有 DBA/备份/凭据路径、能与 `ums_member`/`oms_order` 同库 JOIN；代价是 LangGraph 无官方 MySQL saver
（要么探社区包，要么手写 `BaseCheckpointSaver`）。
🔴 且换后端之前必须先有**保留期**（本批批256 已落 `app/retention.py`）：快照里存着 `user_text` 与
渲染后的订单事实（`app/state.py:38-40`），本机文件可接受，共享库里就是无界 PII 存储。

## 四、本包的状态口径（三分法）

- ⚪ **未执行**：§1~§4 一段都没跑过；本仓未装 `langgraph-checkpoint-postgres`；没有任何 Postgres 实例归 mall-ai。
- ✅ **已实测**（本包内可证的部分）：四条 blocker 的解法各自指向现读的代码行；MIGRATIONS 十条逐字取自 3.1.2 wheel；
  PG saver 内部零 `setup()` 调用点、无 `is_setup`；依赖差集只有 psycopg 两枚。
- 🟡 无（这份不声称任何未量的运行时结论 —— 它刻意不去量"换了之后能扛多少并发"，那需要先有多实例需求）。
