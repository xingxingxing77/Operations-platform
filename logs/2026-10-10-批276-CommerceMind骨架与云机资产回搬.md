# 批276 · CommerceMind 骨架 + 云机资产回搬（P0）+ 本机 MySQL 与云机逐张对账

时间：2026-10-10 20:40~20:53（锁 `qoder-2026-10-10-commercemind`）
一句话：把云机上**不可再生**的那一份取回本机，并在本机新建的 `CommerceMind` project 里灌出一份与云机**逐张内容 md5 全等**的 MySQL 副本；全程与 SSH 隧道并存，⛔ 没停隧道、没动旧 `mall-*` 容器与 `mall-swarm_*` 卷。

---

## 一、现象（为什么做这批）

用户令：「云机随时到期，到期后项目要转到本地 ⇒ 云机上有的数据一件件拉到本地」+「在 Docker 里建一个总的（截图指认 = compose project 分组行 `mall-swarm`）管所有中间件，镜像用本机已有的，数据放所属的卷」。

开工前的三处未知，全部现测收口：

1. 本机 `localhost:3307` 不是本机库，是隧道（监听 pid 与 3307/6380/5673/8848/9200/27017/9411 同属一个 pid）⇒ 今天所有 JVM 写的都是云机。
2. 仓里 `document/docker/docker-compose-env.yml` 写 `name: mall-dev` 且**零数据卷声明**，而本机实跑过的那套 project 是 `mall-swarm`、卷叫 `mall-swarm_mall-mysql-data`（`docker inspect` 现证 bind 源 = `E:\java-agent\mall-swarm\document\sql\mall.sql`）⇒ **那份 env compose 从没被真正 used 过**，改它会把历史形状和接管形状搅在一起。
3. 旧本机库并没有丢：`mall-swarm_mall-mysql-data` = 218.7 MB、**79 个 `.ibd`**、最新文件 `pms_es_sync_fail_log.ibd` mtime = **09-24 06:36** ⇒ 就是云机克隆那一刻的实物；它与云机 `mall-cloud_mysql-data`（218.7 MB）同尺寸 ⇒ 克隆点被两侧交叉证明。

## 二、排查过程（含三次自己咬自己）

1. **回搬前先定"什么不可再生"**：`SHOW DATABASES` 只有 `mall` ⇒ Nacos 用内嵌 derby，配置不在 MySQL 里；`tenant-config-data` 里 **7 个 dataId**（含 `mall-ai-dev.yaml` 769 B）；`/www/backup/database/mysql/all_backup` 是 09-24 建的**空目录**（云机自己的备份在 `/opt/mall/backup/`，`ecs-user` crontab `30 4 * * *`，今天 04:30 跑过）。
2. **RabbitMQ 那 914 MB 不是堆积**：`list_queues -p /mall` = 5 队列、消息合计 **8 条**（全在 `mall.order.cancel`）⇒ 判定"只搬 definitions、不搬 mnesia"（mnesia 绑节点名与 Erlang cookie，跨机裸拷通常起不来）。
3. **ES/Mongo/Redis 分层**：ES 五索引全可派生（`importAll` + 嵌入 + `bench_load --seed 20261009`，批量 35.37 doc/s ⇒ 10k ≈ 4.7 min）；`mall-port` 172 KB 是用户行为、MySQL 无第二份 ⇒ 必搬；Redis 112 键含 sa-token 会话 ⇒ 搬一份 RDB 当参照，并登记「本机 AOF 开着 ⇒ RDB 不会自动生效」这条坑。
4. **工装三次咬自己**（都当场改对，没蒙过去）：
   - 判据期望值错两处：视图语句形状是 `CREATE ALGORITHM=… VIEW` 而非我以为的 `CREATE VIEW ` 前缀；nacos tar 是「3 目录 + 7 文件 = 10 条」而我写死期望 8。⇒ 两处**是工装错，不是数据缺**。
   - `gzip` 对象直接当 `subprocess.stdin` ⇒ 子进程拿到的是 `fileno()`（压缩文件 fd），把**压缩字节**喂进 mysql，报 `ASCII '\0' appeared … Query: '\x1f\x8b\x08'`。改成先 `read()` 成 434,669 B 明文再喂。
   - 把 **`CHECKSUM TABLE` 写成 `CHECK TABLE`**（后者是完整性检查，返回 4 列）⇒ 解析成 0 条，一度看起来像"对账没数据"。
   - 另外更正一条我先前口头报错的数：**83 张表总行数 = 2,326**（80 张那批的和是 2,305，加 `cms_help` 16 + `cms_help_category` 5 + `cms_member_report` 0），我前两轮报的 2,347 是加法算错。

## 三、交付物

| 件 | 路径 | 说明 |
|---|---|---|
| 编排主档 | `document/docker/docker-compose-commerce-mind.yml` | `name: CommerceMind` + 7 服务 + 自定义网络 + 顶层 6 命名卷；`container_name: cm-*`（与旧 `mall-*` 并存不抢名）；🔴 **不挂 initdb**（清单只有 6 份 ⇒ 首建只有 79 表，现库 85 对象）；minio 走 `external: true, name: mall-minio-data` 复用既有卷（商品图只有本机这一份 20.68 MB） |
| 恢复期 override | `document/docker/docker-compose-commerce-mind-noports.yml` | 七服务 `ports: !reset []` ⇒ 与隧道**同号但不同时空**，对账期间云机仍是唯一写库（守住「⛔ 不许双写」） |
| 回搬落盘 | `H:\mall-cloud-backup\2026-10-10\`（1.7 MB / 23 个文件，仓外不进 git） | `mysql/mall-*.sql.gz` 72,728 B｜`nacos/config-data-*.tar.gz` 2,933 B（7 dataId 齐）｜`nacos/derby-data-*.tar.gz` 173,664 B｜`mongo/mall-port-*.archive.gz` 2,605 B｜`rabbitmq/definitions-*.json` 2,809 B｜`redis/dump-*.rdb` 41,724 B｜`es/settings-mappings-*.json` + 小四件全文档｜`host/` compose+conf｜`probe/` 6 份读数｜`SHA256SUMS-*.txt` |
| 本机副本 | 卷 `commercemind_mysql-data`（现测 207.4 MB） | 由上面的 dump 灌成，**与云机逐张内容 md5 全等** |
| 工装 | `.qoder-tmp/b276-pull.py` / `b276-verify.py` / `b276-bringup.py` / `b276-checksum.py` / `b276-contentmd5.py` | 口令一律在容器内展开（`MYSQL_PWD=$MYSQL_ROOT_PASSWORD` 走单引号进容器），SQL 走 stdin |

## 四、一手读数

- 回搬前底账（`probe/readings.txt`）：云机 `tables=83 views=2`、七件 `(healthy)`、`df` 26G/40G 剩 13G、`dbsize 112`、mq 5 队列 8 条消息、nacos 7 个 dataId、ES 五索引 `pms 110 / ai_product_vector 20 / ai_faq_vector 48 / ai_comment_vector 4 / ai_bench_product_vector 10000`。
- **MySQL 完整性**：云机侧 `sha256(/tmp/cm-mall.sql.gz)` == 本机文件 sha（相等）；本机解 gz 自数 `CREATE TABLE=83`、视图 2；导入 `rc=0 / 3.4 s`（434,669 B SQL）。
- **结构对账**：本机 表 83 / 视图 2 == 云机 83 / 2；表名差集两侧均**空**；视图名两侧均 `v_ai_comment_aspect, v_ai_product_overview`。
- **行数**：逐张相等 **83/83**，总行数 本机 **2326** == 云机 **2326**。
- **内容 md5**（`probe/content-md5.json`）：逐张相等 **83/83**（763 列全参与，按主键序 `group_concat` 后 md5）。
- **`CHECKSUM TABLE`**：82/83 相等，唯一不等 = `oms_seckill_purchase`（云机 3280104783 / 本机 2092521121）；两侧各连查三次均**稳定**；该表 `show create table` 两侧**逐字相同**；`select *` 逐行 md5 两侧相同（`b0bc8304d510`）；版本 云机 **8.0.27** vs 本机 **8.0.46**。
- **变异证明**：改本机 `pms_product` 一行 ⇒ checksum `4252944554 → 4145103478`（有牙），撤改动 ⇒ `4252944554`（回到原值）。⇒ 证明"逐张 checksum/内容 md5 这套判据不是恒真"。
- **阳性对照**：`docker port cm-mysql` = **空** ⇒ `!reset []` 真生效、确实没与隧道抢 3307；`docker ps` 期间只有 `cm-mysql` 一枚是我起的。
- 环境：`docker compose config --quiet` 两份都过（`exit=0`）；`docker compose version = v2.32.4-desktop.1`；compose 把 project 名强制小写 ⇒ 分组行与卷前缀是 `commercemind`（不是 `CommerceMind`）。
- 出向流量：本次回搬合计 **1.7 MB**（含 173 KB derby 与 41 KB rdb）。

## 五、三分法

- ✅ **已实测**：云机不可再生件全部落本机（MySQL/Nacos 7 dataId/Mongo/MQ definitions/Redis RDB/ES 结构件+小四件文档），逐件有 sha256 与自数；本机 `commercemind_mysql-data` 与云机 **83/83 表内容 md5 全等 + 行数全等 + 结构全等**；两份编排文件过 `config` 校验；`!reset` 的 noports 档经"端口为空"这条阳性对照证明生效；变异证明有牙。
- 🟡 **已修未实测**：
  1. `CHECKSUM TABLE` 那唯一一张不等，**归因未定**——候选是 8.0.27 vs 8.0.46 的小版本差叠加 VIRTUAL 生成列（`oms_seckill_purchase.active_flag`），但旁证削弱了它：另两张带生成列的表（`pms_es_sync_fail_log`、`pms_comment_ai_fail_log`）checksum 是相等的。已确定的是**不是数据差异**（内容 md5 + 逐行 md5 + DDL 三重排除）。复跑取法：`python .qoder-tmp/b276-checksum.py`。
  2. Nacos/Mongo/Redis/MQ 四件**只完成"取回"，没完成"灌进本机并读回"**：Nacos 7 dataId 未 publish 进 `cm-nacos`；mongo 归档未 `mongorestore`（它的阳性对照只有云机侧逐集合条数 `memberBrandAttention 0 / memberProductCollection 2 / memberReadHistory 45` + 归档件非空）；Redis 那份 RDB 因本机 AOF 优先而**不能直接生效**；MQ definitions 未 `import_definitions`。⇒ 恢复这几件的第一条命令：`docker compose -f document/docker/docker-compose-commerce-mind.yml -f document/docker/docker-compose-commerce-mind-noports.yml up -d nacos mongo rabbitmq redis`（内存：mysql 768m + nacos 896m + mongo 640m + rabbitmq 768m + redis 256m ≈ 2.8 GiB，**当前可用 2.83 GB 卡在上限**，先复测 `GlobalMemoryStatusEx`）。
  3. ES 未起未重建（`mall-es-ik:8.12.0` 本机镜像现证在位 2.12 GB，不需要拉）。
  4. MinIO 卷复用只在文件里声明，未起容器验证 `cm-minio` 能读到既有 20.68 MB。
- ⚪ **非代码问题 / 新登记的账面缺陷**：
  1. 🔴 **initdb 清单与现库脱节**：`docker-compose-env.yml` 只挂 6 份 SQL ⇒ 首建 79 表；缺 `upgrade-cms-help.sql`、`upgrade-comment-ai-fail.sql`、`upgrade-member-ai-preference.sql`、`upgrade-comment-suspicion.sql`（另有 `seed-seckill-relation.sql`、`upgrade-t54~t57.sql` 未进清单）。云机那份 compose 的 initdb 也只有 7 份，同样旧——它之所以是 85 对象，是因为 DDL 后来手工执行过。⇒ 任何"删卷重建 mysql"都会得到 79 表，这条比"79/85 数字漂移"更该修。
  2. 🔴 **云机每日备份脚本 `DATAIDS` 缺 `mall-ai-dev.yaml`**（6 of 7）⇒ AI 战役全部参数从没进过任何备份；且它只留 3 天、且**备份件从不出机**（脚本注释自述"全部留在云机本地 ⇒ 不产生出向流量"）。用户令本次不修它，登记。
  3. `AGENTS.md §3.9` 与 `docs/operations/cloud-middleware.md:140` 那句「一切判据以云机库为准」在接管批要翻面，本批**没动**（云机仍是唯一写库）。
  4. `.env`（299 B，8 个键）只登记了**键名**，⛔ 未拷值（`probe/cloud-env-keynames.txt`）。
  5. 🔴 **队列归档断档（本批现证，非本批造成）**：`plan/queue-archive-状态头.md` 最后一段是「批269 轮」⇒ **批270~275 六轮没做搬出**，那六轮的 `cursor`/`last_run`/`last_result`/`next_run_hint` 原文只存在于 git 历史。本批按协议补上了自己这一轮的搬出段，并在段头把断档写死；补齐六轮归后续卫生轮（`git log -p plan/automation-queue.md` 可取回原文）。
- 环境停净：`cm-mysql` 已 `compose stop`（卷留着）；隧道未动；旧 `mall-*` 容器与 `mall-swarm_*` 卷未动。
  **重启方式**：`docker compose -f document/docker/docker-compose-commerce-mind.yml -f document/docker/docker-compose-commerce-mind-noports.yml up -d mysql`（恢复期档）；要发布端口先停隧道再用主档。
