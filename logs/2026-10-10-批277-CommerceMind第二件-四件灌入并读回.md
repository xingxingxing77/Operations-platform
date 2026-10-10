# 批277 · CommerceMind 第二件：Nacos / Mongo / MongoDB / Redis 四件灌入并读回

时间：2026-10-10 21:07~21:17（锁 `qoder-2026-10-10-commercemind`，批277）
一句话：把批276 只"取回"的四件真正灌进 `cm-*` 并**读回**——Nacos 7 个 dataId 逐字节一致、Mongo 逐集合条数与云机相同、MQ definitions 生效（5 队列 + 5 个 `mall.*` exchange）、Redis `dbsize` 112 且键是那批真键；四容器全 healthy 后收口停净（卷留着）。ES 仍未起（下一批）。

---

## 一、现象

批276 收口时四件只有归档件、没有生效位。本批按 `next_run_hint` ①②③④⑤⑥ 执行；起法一律带 `ports: !reset []` 的 noports 档（与隧道并存，云机继续当唯一写库）。开工内存门复测：**avail phys 3.98 GB**（比批276 的 2.83 GB 宽），四件 `mem_limit` 合计 2.56 GiB ⇒ 一次性起四件可行。

## 二、排查过程（三个真坑 + 我一次期望值又算错）

1. 🔴 **Nacos v3.0.3 缺 `NACOS_AUTH_TOKEN` 直接启动失败**：`cm-nacos` 起来后一直 `Restarting`，日志尾部两行是 `env NACOS_AUTH_TOKEN must be set with Base64 String.` → `exit 255`。**即使 `NACOS_AUTH_ENABLE=false` 也强制要求**（`bin/docker-startup.sh` 里那条 `[[ -z ]]` 判断不看 auth 开关）。云机 `.env` 里正好有 `NACOS_AUTH_TOKEN` / `NACOS_AUTH_IDENTITY_KEY` / `NACOS_AUTH_IDENTITY_VALUE` 三键（所以云机能起），而仓里 `docker-compose-env.yml` 没有 ⇒ **又一条"那份文件从没被真正 used 过"的旁证**。修法：按本仓既有惯例（`${VAR:-本机 dev 一次性默认值}`，见 `docker-compose-env.yml:13`）给三个键加 dev 占位值并写明"auth 关着、它不承担安全职责"。
2. 🔴 **Nacos 探活端点 v3 已变**：`/nacos/v1/console/health/readiness` → **410 Gone**（`docs/architecture.md:76` 早记过 console 端点移除），而 `/nacos/` 与 `/nacos/v1/ns/operator/metrics` 都回 **200**。原 healthcheck 抄自 env compose 的那条 v1 写法 ⇒ 会让一个**能用的** nacos 永远 unhealthy（批276 首跑时 `cm-nacos` 正是 `unhealthy` 而服务其实在跑）。改成 `curl -f http://localhost:8848/nacos/` 后 recreate，**当场 `healthy`**——这条同时是"新判据生效"的阳性对照。
3. 🔴 **Redis 的 AOF 语义连踩三脚**（这是本批最值钱的一条）：
   - 第一脚：把云机 `dump.rdb` `docker cp` 进**正在跑**的 AOF 容器 ⇒ 下次保存时**被 89 B 的空 RDB 覆盖**（卷里那份 41,724 B 的云机件就此没了）。
   - 第二脚：我原以为"清掉 `appendonlydir` 后 Redis 会回落读 `dump.rdb`"——**错**。清空后重启，日志明写 `Creating AOF base file appendonly.aof.1.base.rdb on server start`，`dbsize=0` ⇒ **AOF 开着且没有 AOF 文件时，Redis 7 直接建一个空 AOF 基文件，根本不读 RDB**。
   - 第三脚（正解）：停容器 → 卷里 `rm -rf appendonlydir dump.rdb` → 拷入云机 RDB → **用 `--appendonly no` 起一次**（这次读到 `dbsize=112`、键是 `Authorization:memberLogin:token:*` / `mall-dev:seckill:bought:5:41` 那批真键）→ `CONFIG SET appendonly yes` 触发 AOF 重写（`Background AOF rewrite finished successfully`）→ 拆掉临时容器 → 用 compose 正常起（appendonly yes 读 AOF）⇒ `dbsize=112` ✓。**结论：AOF 主库搬 RDB 必须"临时关 AOF 起一次再转回 AOF"，光放文件两种姿势都会假成功。**
4. **我又一次把期望值算错**（同族第 37 条陷阱）：判据里写"4 个 `mall.*` exchange"，实际导出里有 **5 个**（`mall.order.direct.ttl` / `mall.order.direct` / `mall.seckill.dlx` / `mall.seckill.direct.ttl` / `mall.seckill.direct`）⇒ 那一格先报 FAIL 是判据错、不是灌入错（`import_definitions` 的日志逐行：1 vhost / 1 permission / 5 queues / 5 exchanges / 5 bindings，全成功）。

## 三、交付物

- 改 `document/docker/docker-compose-commerce-mind.yml` 的 nacos 段两处：① 补 `NACOS_AUTH_TOKEN` / `_IDENTITY_KEY` / `_IDENTITY_VALUE` 三个 dev 占位（附"为什么 v3 强制要它"的注释）；② healthcheck 换成 `/nacos/`（附"v1 端点已 410"的注释）。
- 归档件仍是批276 那批（`H:\mall-cloud-backup\2026-10-10\`），本批不新增文件——本批产出的是**生效位**。
- 工装：`.qoder-tmp/b277-import.py`（四件灌入 + 首批判据）、`.qoder-tmp/b277-nacos-redis.py`（Nacos 逐条 publish + 两路读回；Redis 清 AOF→落 RDB→重启）。

## 四、一手读数

| 件 | 判据 | 读数 |
|---|---|---|
| Nacos | 7 个 dataId 逐字节一致（**两路**：容器内文件 + v1 GET API） | 1919 / 769 / 57 / 437 / 458 / 1471 / 577 —— 原文件、容器文件、API 读回**三个数逐条相等**，7/7 |
| Nacos | 发布的是不是持久化到卷 | **recreate 容器之后** 再读 `mall-portal-dev.yaml` = 1471 B ⇒ 落在 `commercemind_nacos-data`（3.147 MB）而非可写层 |
| Mongo | 逐集合条数 == 云机 | 本机 `memberBrandAttention 0 / memberProductCollection 2 / memberReadHistory 45` == 云机同三个数；`mongorestore` 回 `47 document(s) restored successfully, 0 failed` |
| RabbitMQ | definitions 生效 | `list_queues -p /mall` = **5** 队列（`mall.order.cancel` / `mall.seckill.cancel(.ttl/.dlq)` / `mall.order.cancel.ttl`）；`list_exchanges` 里 `mall.*` = **5**；导入日志 1 vhost / 1 permission / 5 queues / 5 exchanges / 5 bindings |
| Redis | `dbsize` == 云机 112 | 112；抽样键 `Authorization:memberLogin:token:*`、`Authorization:memberLogin:session:<id>`、`mall-dev:seckill:bought:5:41`（⛔ token 原文不落任何文件） |
| 四容器 | 健康 | `cm-nacos` **healthy**（换判据并 recreate 后）｜`cm-mongo` Up｜`cm-rabbitmq` healthy｜`cm-redis` healthy |
| 内存 | 起四件后 | avail phys 从 3.98 GB → **2.24 GB**（四件实测占用远低于 `mem_limit` 合计 2.56 GiB） |
| 卷 | 现测 | `commercemind_mysql-data` 207.4 MB / `_mongo-data` 314.9 MB / `_rabbitmq-data` 415.5 MB / `_nacos-data` 3.147 MB / `_redis-data` 82.86 kB |

## 五、三分法

- ✅ **已实测**：四件全部灌入并**读回**（判据见上表，含 Nacos 两路逐字节、Mongo 与云机逐集合相等、MQ 计数、Redis 112 键）；Nacos 配置落在卷上（recreate 后仍在）；healthcheck 修正经 recreate 当场转 healthy（阳性对照）；Redis 那条修法有三段日志佐证（空 AOF 基文件 → 关 AOF 读到 112 → AOF 重写成功）。
- 🟡 **已修未实测**：
  1. **ES 未起未重建**（下一批）：`cm-es`（`mall-es-ik:8.12.0` 本机在位）→ `importAll`（需 `MALL_INTERNAL_TOKEN` 与 mall-search JVM）→ 嵌入作业 → `bench_load --products 10000 --seed 20261009`（≈4.7 min）。
  2. **MySQL 本机副本仍是 20:40 那份 dump**（批276 灌的，当时 83/83 全等）。若云机在 20:40 之后有新写，本机就落后——**下次刷新前先重跑 `b276-pull.py mysql` 再重灌**（⚠️ 重灌要先 `docker volume rm commercemind_mysql-data`）。
  3. MQ 那 8 条 TTL 消息**有意没搬**（过期件），未做任何验证。
- ⚪ **非代码问题**：云机 `/opt/mall/backup.sh` 四处缺（少 `mall-ai-dev.yaml`、无 mongodump、只留 3 天、备份件不出机）仍按用户令未修；`AGENTS.md §3.9` 与 `cloud-middleware.md:140` 的"以云机库为准"口径仍未翻面（云机仍是唯一写库）。
- 环境停净：四容器 `compose stop`（**卷全留**）；隧道未动；旧 `mall-*` 容器与 `mall-swarm_*` 卷未动。
  **重启方式**：`docker compose -f document/docker/docker-compose-commerce-mind.yml -f document/docker/docker-compose-commerce-mind-noports.yml up -d nacos mongo rabbitmq redis`（+ 需要时再加 `mysql`/`es`）。
