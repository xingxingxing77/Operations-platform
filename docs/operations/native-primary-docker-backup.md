# 原生主库与 Docker 备份

## 1. 当前形态

从 2026-11-24 起，mall-dev 的本机主库是 Windows 原生中间件；Docker 只作为**按通知触发的冷备份**。不注册新的 Windows 服务，不安排定时同步。

| 服务 | 原生主库 | Docker 备份 | 备份容器 |
|---|---|---|---|
| MySQL | `127.0.0.1:3307`，库 `mall` | `127.0.0.1:3308` | `bk-mysql` |
| Redis | `127.0.0.1:6379`，逻辑库 `db10` | `127.0.0.1:6381`，逻辑库 `db10` | `bk-redis` |
| MongoDB | `127.0.0.1:27017`，库 `mall-port` | `127.0.0.1:27018` | `bk-mongo` |
| MinIO | `127.0.0.1:9000`，控制台 9001 | `127.0.0.1:9002`，控制台 9003 | `bk-minio` |
| RabbitMQ | `127.0.0.1:5672`，管理口 15672，vhost `/mall` | `127.0.0.1:5674`，管理口 15674 | `bk-rabbitmq` |
| Nacos | `127.0.0.1:8848`，gRPC 9848，控制台 8855 | `127.0.0.1:8849`，gRPC 9850，控制台 8856 | `bk-nacos` |
| Elasticsearch | `127.0.0.1:9200` | `127.0.0.1:9201` | `bk-es` |

原来的 `CommerceMind` 数据卷和 `document/docker/docker-compose-commerce-mind.yml` 不动，作为迁移前回滚点保留。

## 2. 手动同步

前提：

1. 原生服务都在运行。
2. Docker Desktop 已启动。
3. 仓外 DPAPI 凭据文件存在：
   - `E:\java-agent\mall-native\secrets\mysql-root.dpapi`
   - `E:\java-agent\mall-native\secrets\source-credentials.dpapi`

在仓库根执行：

```bash
MALL_REDIS_PASSWORD=$(cat /e/_mall-secrets/redis-native-password.txt) \
  python document/sh/native-to-docker-backup.py
```

> 🔴 R-P4-1（2026-12-15）起原生 Redis 设了口令：脚本的 Redis 同步会读环境变量 `MALL_REDIS_PASSWORD` 做 `AUTH`（口令只从仓外密钥文件或环境变量来，不写进仓库）；没设这个变量会在 `SELECT 10` 处报 `NOAUTH`。脚本也会自动建 `.qoder-tmp/native-migration` 临时目录（2026-12-15 修复：该目录被清掉后 `sync_rabbitmq` 写临时定义文件报 FileNotFoundError）。

脚本每次只启动一个备份服务，同步并校验后立即停止。结束时检查没有任何 `bk-*` 容器在运行。

### 每种服务的同步方式

| 服务 | 同步方式 | 校验 |
|---|---|---|
| MySQL | 原生 `mysqldump` → 备份容器逻辑导入 | 源与备份的表/视图数、库存证据、103 张表逐表内容指纹一致（本次 4550 行） |
| Redis | 只导出 `db10`，逐键 `DUMP/RESTORE` | 键数量与每个键的序列化内容一致 |
| MongoDB | `mongodump` → 备份容器 `mongorestore --drop` | 源与备份的三个集合文档数实时一致（本次 `0 / 2 / 45`） |
| MinIO | 备份容器内 `mc mirror --overwrite --remove` | 源与备份的业务桶对象数实时一致（本次 239 个） |
| RabbitMQ | 原生定义导出 → 备份 vhost 重建 | 源与备份的队列/交换机数一致；有在途消息时拒绝只备定义 |
| Nacos | 从源端动态发现配置，逐条发布并回读 | 每条正文逐字相等（本次 11 份） |
| Elasticsearch | 原生创建官方快照 → 复制到本次独立目录 → 备份容器只读恢复 | 索引集合与每索引文档数和源实时一致（本次 15 个索引、23423 篇文档、27 个分片全成） |

## 3. 恢复演练

第一次同步就是恢复演练：备份卷初始为空，脚本把原生快照恢复进去，再从备份侧读取并校验。后续每次同步沿用同一套校验。

恢复某一种服务时，只启动对应的 `bk-*` 容器，使用上表备用端口连接。不要启动整个备份栈。

## 4. 边界与失败处理

- **RabbitMQ 有在途消息时拒绝同步**：当前脚本只备份拓扑定义，不复制消息。源队列消息数非 0 时会直接退出，避免把“定义备份”冒充“消息备份”。
- **Nacos 按源端清单覆盖**：每次从源端动态发现配置再逐份写入；备份端已有但源端已删除的配置不在本次清理范围。
- **Elasticsearch 快照目录**：源仓库固定在 `H:\mall-cloud-backup\2026-11-24\pre-native-cutover\es-snapshots`。脚本先验证源仓库并等待文件稳定，再复制到 `native-after\docker-es-snapshots-<快照名>`；备份容器只读挂载该独立目录，并用独立仓库名恢复，避免 Windows 挂载缓存和集群状态串代。
- **版本不强行一致**：本次原生 MySQL 8.0.40、备份 MySQL 8.0.46，103 张表内容指纹仍全部一致；MongoDB 备份侧用 8.2；RabbitMQ 备份侧沿用本地 3.9.11，已验证可导入原生 4.2.4 的拓扑定义。
- **mall JVM 必须使用 UTF-8**：Nacos 3.0.3 的 YAML 加载器在 Windows 默认 GBK 下会解析中文失败。启动时设置 `JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`。
- **mall-ai 测试要清代理变量**：本机 `HTTP_PROXY`、`HTTPS_PROXY`、`ALL_PROXY`、`NO_PROXY` 及小写形式会让 httpx2 解析失败，测试前全部清掉。
- **Elasticsearch 旧快照不自动删除**：每次同步都会新增源快照和一份恢复用临时目录；确认备份可恢复后，由用户决定保留周期并手工清理旧快照。本轮仅保留 N1 快照 `snapshot_2026-11-24` 与最终 N5 快照 `backup_1795499975`。

## 5. 回滚点

- 原生 MySQL 旧 `mall`：`H:\mall-cloud-backup\2026-11-24\native-before\mysql-native-mall-2026-11-24.sql.gz`
- 原生 Nacos 旧配置：`H:\mall-cloud-backup\2026-11-24\native-before\nacos-native-2026-11-24.tar.gz`
- 原生 RabbitMQ 旧定义：`H:\mall-cloud-backup\2026-11-24\native-before\rabbitmq-native-2026-11-24.json`
- Docker 迁移前原卷：`CommerceMind` 项目原数据卷，未删除、未改名。

## 6. 验收读数

- N1 实时快照清单：`H:\mall-cloud-backup\2026-11-24\pre-native-cutover\manifest-2026-11-24.json`
- N3 原生对账：`H:\mall-cloud-backup\2026-11-24\native-after\native-parity-2026-11-24.json`
- N4 真栈与测试：`E:\java-agent\mall-dev\.qoder-tmp\native-migration\n4-evidence-2026-11-24.json`
- N5 最终备份清单：`H:\mall-cloud-backup\2026-11-24\native-after\docker-backup-1795500004.json`
- N5 完整备份日志：`H:\mall-cloud-backup\2026-11-24\native-after\docker-backup-final-2026-11-24.log`
- N5 MySQL 逐表内容对账：`H:\mall-cloud-backup\2026-11-24\native-after\mysql-backup-parity-2026-11-24.json`

## 7. Redis 实例配置变更单（R-P4-1，2026-12-14 出单；2026-12-15 已执行）

> 对象：本机**原生** Redis（`127.0.0.1:6379`，配置文件 `F:\Redis\redis.conf`）。⚠️ 不是 Docker 那套 `cm-redis`/`bk-redis`，容器侧本轮不动。
> 为什么要改：现在无上限、`noeviction`、只做 RDB 快照 —— 内存满了写入直接失败，崩溃最多丢 15 分钟；改为有上限、只淘汰带过期时间的旧键、开 AOF，把"满了写不进"和"崩溃丢一段"两个风险降下来。

**要改的四项**（配置文件里逐行改，改完重启原生 redis-server 生效）：

| 项 | 现在 | 改成 | 配置写法 |
|---|---|---|---|
| 内存上限 | 未设（`maxmemory=0`） | 256MB | 新增一行 `maxmemory 256mb` |
| 淘汰策略 | `noeviction` | `volatile-lru` | 新增一行 `maxmemory-policy volatile-lru` |
| 追加日志 | `appendonly no`（第 29 行） | `appendonly yes` | 改第 29 行 |
| 密码 | 未设 | 由用户定值 | 新增一行 `requirepass <口令>`；⛔ 口令不写进本仓、不进对话 |

- 改前先记一份原文件：`copy F:\Redis\redis.conf F:\Redis\redis.conf.bak-20261214`。
- 改完停掉原生 redis-server（**只停这个进程，不动 Docker 引擎**），用同一份配置重启；开 AOF 后首次启动会在 `F:\Redis` 生成 `appendonly.aof`（RDB 快照保留，双写）。
- 验收（只读）：跑 `python .qoder-tmp/redis-plan/probe_native_redis.py`，三条读数应为 `maxmemory=268435456`、`maxmemory-policy=volatile-lru`、`appendonly=yes`；`aof_enabled=1`，重写结束后 `aof_rewrite_in_progress=0`。
- 设了密码之后：本项目读环境变量 `MALL_REDIS_PASSWORD`（`application.yml:50` / `:56` 已有 `${MALL_REDIS_PASSWORD:}`，⛔ 不补默认值）；本机 dev 的 Nacos dataId 里该键目前显式为空，需要用户把值填进 Nacos/环境变量。别的项目连的是 0/1/2/3/15 号库，也要同步改连接配置。

**执行结果（2026-12-15，按用户"帮我执行 R-P4-1 变更单"执行）**：

- 改前备份：`F:\Redis\redis.conf.bak-20261214`（原文件已在位，保留）。
- 四项已写入 `F:\Redis\redis.conf`：`maxmemory 256mb`、`maxmemory-policy volatile-lru`、`appendonly yes`（原第 29 行）、`requirepass`（口令存仓外 `E:\_mall-secrets\redis-native-password.txt`，⛔ 不进仓库/对话）。
- Nacos 本机 dev 配置已同步填入口令：`mall-admin-dev.yaml`、`mall-portal-dev.yaml`、`mall-gateway-dev.yaml` 的 `spring.data.redis.password`，以及 `mall-search-dev.yaml` 新增的 `spring.data.redis.password`（原文件备份在 `.qoder-tmp/rp0/nacos-backup/`）。其他连 0/1/2/3/15 号库的项目仍要自行补连接口令。
- 验收读数（重启后只读探针，`.qoder-tmp/rp0/rp4-1-probe.txt`）：`maxmemory=268435456`、`maxmemory-policy=volatile-lru`、`appendonly=yes`；`INFO persistence` 现 `aof_enabled=1`、`aof_rewrite_in_progress=0`、`aof_last_bgrewrite_status=ok`；`appendonlydir` 有 base/incr 文件。
- 🔴 **执行事故与教训（必须记）**：原实例只有 RDB（`appendonly no`）。直接把 `appendonly yes` 写进配置再重启，Redis 7.4（redis-windows 构建）会以**空数据集**启动并新建空的 AOF base，**不加载 `dump.rdb`**；随后一次保存把 `dump.rdb` 覆盖成 89 字节空库 ⇒ 重启前内存里的键全部丢失（0 号库其它项目的 12,351 个键、1/2/3/15 号库练习键、10 号库 mall 的订单号计数、权限路径表与缓存键）。mall 侧可自愈（缓存重建；权限路径表由后台启动时 `PathResourceRulesHolder` 重写；订单号计数由 R-P4-2 缺失恢复），但**其它项目的数据丢失**。正确做法：先以原配置（`appendonly no`）启动加载 RDB → 在线 `CONFIG SET appendonly yes` 触发 AOF 重写 → 再改配置文件。旧备份可用：`bk-redis` 卷（2026-11-24）与 `H:\mall-cloud-backup\2026-10-10\redis\dump-20261010-204031.rdb`（更旧），是否恢复由用户决定。
- **恢复（2026-12-15，用户令“恢复本项目的即可”）**：只启动 `bk-redis`（备用口 6381），把 10 号库 20 个键（18 枚 `mall-dev:oms:orderId<日期>`、`auth:pathResourceMap`、`mall-dev:search:hotwords`）用 `DUMP/RESTORE` 原样搬到当前 Native Redis 的 10 号库，回读 `DBSIZE=20`（`mall-dev:*` 19 + `auth:pathResourceMap` 1），随后停掉 `bk-redis`（恢复前它就是 Exited）。别的项目（0/1/2/3/15 号库）按用户指示**未恢复**，保持空库。

**必须让用户知道的三件事**：

1. **别的项目的键一枚都淘汰不了**：0 号库现有 12,351 个键，`INFO keyspace` 显示 `expires=0`（全部不带过期时间）；`volatile-lru` 只在"带过期时间的键"里挑，挑不到就报 OOM。所以 1、2、3、15 号库那些练习键同样删不掉。
2. **256MB 是整个实例的硬上限**：满了之后本项目和别的项目写入都可能失败（报 `OOM command not allowed`），由用户协调（调高上限，或让别的项目清理测试键）。现状实测只用了约 14MB，短期不会撞上，但上限是硬约束。
3. **设密码的时间由用户定**：这台 Redis 和别的项目共用，设密码后它们都要改连接配置；改的时机会造成别的项目短暂连不上。

**内存告警怎么接**（2026-12-15 R-P8 已接）：后台指标快照 `MetricsSnapshotCollector` 加一段 `redis`：`used_memory`（`INFO memory`）与 `maxmemory`（`CONFIG GET maxmemory`，字节）加 `utilization = used_memory / maxmemory`；读不到或字段缺失报 `missing`，不冒充 0。检测线新增规则 `M4`（`REDIS_MEMORY_HIGH`，`source_kind=metric`）：取最新 `mall-admin` 快照的 `redis.completeness=complete` 瞬时值，`utilization > 0.7`（256MB 上限下约 180MB）时命中；快照超过 120 秒、`maxmemory<=0` 或 `redis` 缺失时按不可用/失败关闭，不误报。读数为只读告警，不自动删键或改配置。
- 2026-12-15 原生 Redis 只读探针（`.qoder-tmp/rp8/redis-memory-probe.py`）：`used_memory=1241076`、`maxmemory=268435456`、`utilization=0.0046`、`maxmemory_policy=volatile-lru`。
