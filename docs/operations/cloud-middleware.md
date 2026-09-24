# 云机中间件宿主（E 线）· 落地手册

> **管什么**：把 6 件中间件从本机 Docker 挪到一台 4C8G 云机上常驻，本机只跑 JVM + 按需起的 Docker，
> 用 SSH 隧道让本机的 `localhost:<宿主端口>` 口径**一行配置都不用改**。
> **为什么这么分**：本机 16 GiB 里 Docker 侧常驻实测 ≈3.2 G（7 件全开 2.79 G + VM 基线 0.90 G），
> 挪走即释放 ≈2.1~3.2 G ⇒ `AGENTS.md` §3「3 枚 JVM 同起 ⇒ `mvn install` 失败」这条天花板解除。
> **一手底账与批次**：`plan/07-环境线-中间件宿主外置与本机内存回收.md`（§1 读数、§2.1 分配表、§3 批次 E0~E5、§4 判据）。
> **配套文件**：`document/docker/docker-compose-cloud.yml`（六件 + 全部内存参数）。

---

## 1. 开工前必须到手的三条信息（不写进任何文件）

| # | 要什么 | 为什么必须 |
|---|---|---|
| ① | **公网 IP（只用于首连）+ VPC 内网 IP** | 隧道走公网 22 端口；服务连的是内网 IP 映射出来的 localhost |
| ② | **SSH 用户 + 认证方式**（推荐：我生成密钥对，你把公钥追加到 `authorized_keys`；**不要把口令贴给我、也不要写进文件**） | §2 禁令：真凭据绝不入库、不进对话与提交信息 |
| ③ | **Region / OS 发行版** | Region 决定 RTT（同城 <1 ms，跨区 30~80 ms ⇒ 一次页面 200 次查询会多出秒级，会被误判成"代码变慢"）；OS 决定装 Docker 的包管理器 |

## 2. 云机第一次登录就做的五件事（顺序不能换）

```bash
# ① 磁盘余量（40 GiB 是硬约束，镜像就要 ~5 G）
df -h /var/lib/docker || df -h /
# ② ES 的内核门槛：**核对即可，不必再设** —— 2026-09-24 16:0x 在 Ubuntu 26.04/kernel 7.0 云机上实测
#    `vm.max_map_count=1048576`（≥262144 早已满足）。本条原写「不设则 mall-es 起不来」是从 CentOS 7/kernel 3.10
#    时代的经验抄来的，在新内核上属于**过期判据**，留着会误导下一个代理；老内核才需要下面这条。
sysctl -n vm.max_map_count          # 读到 ≥262144 就跳过设置
# sudo sysctl -w vm.max_map_count=262144 && echo 'vm.max_map_count=262144' | sudo tee /etc/sysctl.d/99-mall.conf
# ③ 4 G swap（不花钱的那条保险：没有它，内存吃紧时 OOM killer 只留下 `Exited (137)`，日志里没有任何"内存不足"字样）
fallocate -l 4G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
swapon --show; free -m
echo 'vm.swappiness=10' >> /etc/sysctl.conf && sysctl -p
echo '/swapfile none swap sw 0 0' >> /etc/fstab
# ④ Docker（Ubuntu: apt / Alibaba Cloud Linux: dnf+yum；官方脚本两者通吃）
curl -fsSL https://get.docker.com | sh && systemctl enable --now docker
# ⑤ 目录布局（compose 里 `${MALL_SQL_DIR}` 要指到这里）
mkdir -p /opt/mall/sql && cd /opt/mall
```

**凭据文件 `/opt/mall/.env`（`chmod 600`，绝不进仓库）**：

```
MYSQL_ROOT_PASSWORD=<自己定>
RABBITMQ_DEFAULT_USER=mall
RABBITMQ_DEFAULT_PASS=<自己定>
RABBITMQ_DEFAULT_VHOST=/mall
MALL_SQL_DIR=/opt/mall/sql
```
compose 里这些键写成 `${VAR:?set it}` ⇒ **忘了注入就直接拒绝启动**，不会悄悄用弱默认值起来。

## 3. ES 镜像必须传，不能拉

`mall-es-ik:8.12.0` 是**本机自建的 8.12.0 + IK 分词器镜像**（2.12 GB，`docker-compose-env.yml:99` 已注明 Hub 拉不到）。
没有 IK ⇒ `mall-search` 建索引即 **HTTP 400**（`document/es/pms-spike-mapping.json` 与 `SearchItMiddleware.java:25` 都是这条判据）。

```bash
# 本机（PowerShell）：管道直传，不落中间文件
docker save mall-es-ik:8.12.0 | ssh mallcloud "docker load"
# 云机核对
docker images mall-es-ik
```
> ⚠️ **版本必须严格 8.12.0**：IK 插件的 `elasticsearch.version` 与 ES 不同版 ⇒ ES **启动即失败**，别图快拉个 `elasticsearch:8`。

## 4. 起停顺序（4C 上首发约 2~4 分钟，**慢不是 bug**，别在 nacos healthy 之前起服务）

```bash
cd /opt/mall
docker compose -f docker-compose-cloud.yml up -d mall-mysql mall-redis mall-rabbitmq
docker compose -f docker-compose-cloud.yml up -d mall-nacos        # 等它 (healthy) 再往下
docker compose -f docker-compose-cloud.yml up -d mall-es mall-mongo
watch -n5 'docker ps --format "{{.Names}}\t{{.Status}}"'
free -m && docker stats --no-stream --format '{{.Name}}\t{{.MemUsage}}'
```
🔴 **Nacos 配置的迁移是必做步骤，不是可选项** —— 且 2026-09-24 16:2x 现证了一件事：
**`docker-compose-env.yml` 的 nacos 服务一个 volume 都没挂** ⇒ 六个 dataId 存在**容器可写层**
（路径 `/home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/mall-*-dev.yaml`，实测 6 个文件 / 20480 字节），
而不是命名卷里。两个后果：① **`--force-recreate` 会连配置一起销毁**（比 mysql 换卷更隐蔽，因为它不报错，只是变空）；
② 云机 Nacos 起来是**空的** ⇒ 服务不会报错，而是**静默回落到本地 yml**：`runbook.md:49` 写明 `portal` 本地写 `rabbitmq.port: 5672`、
靠 Nacos 覆盖成 5673，覆盖缺失就是「消息发了但队列永远是 0」——**这是假故障，不是代码问题**。

✅ **落地做法（18:5x 实测有效，且两边不同，别照搬本机经验）**：
本机那台旧容器的配置确实是文件布局（`/home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/*.yaml`，6 份 / 20480 字节），
可以 `docker cp` 出来；**但云机上新起的 v3.0.3 用的是 `derby-data`（内嵌库）**——
把 yaml 拷进 `tenant-config-data` **完全不生效**（实测 `nacos_dir=0`），只能走 **v1 开放 API 逐份发布**：

```bash
# 导出（只搬不回显；.qoder-tmp 已被 git 忽略；用完删明文副本）
docker cp mall-nacos:/home/nacos/data/tenant-config-data /tmp/nc && tar czf nacos-export.tgz -C /tmp/nc .
# 云机上发布六份（content 用 @文件，绝不打印内容）
for f in /tmp/nc/public/DEFAULT_GROUP/*.yaml; do
  curl -s -X POST "http://localhost:8848/nacos/v1/cs/configs" \
    --data-urlencode "dataId=$(basename $f)" --data-urlencode "group=DEFAULT_GROUP" \
    --data-urlencode "type=yaml" --data-urlencode "content@$f"     # 期望返回 true
done
# 复证（硬判据是"字节数相等"，不是 HTTP 200 —— 200 只说明接口活着）
for f in /tmp/nc/public/DEFAULT_GROUP/*.yaml; do d=$(basename $f);
  printf '%s 本地=%s 云上=%s\n' "$d" "$(wc -c < $f)" \
    "$(curl -s "http://localhost:8848/nacos/v1/cs/configs?dataId=$d&group=DEFAULT_GROUP" | wc -c)"; done
```

实测六份 `post=true` 且**逐份字节相等**（`mall-portal-dev.yaml` 1067=1067、admin 1047、search 417、gateway 358、demo 437、auth 57）。
⚠️ 两条坑：① v3 的 **admin 口 `/nacos/v3/admin/cs/config` 返回 403**（要登录），别用它；
② v3 的 **readiness 路径 `/nacos/v1/console/health/readiness` 返回 410 Gone** ⇒ compose 里的 healthcheck 要换成
`/nacos/v1/ns/operator/metrics`（实测 200），否则一个已经 `started successfully` 的 nacos 会永远显示 unhealthy。
🔴 两侧 nacos **版本必须同为 v3.0.3**（本机同名容器与云机行为不同源，别拿本机当基准）。

## 5. 本机 SSH 隧道（这一步让 22 处 `localhost` 免改）

`C:\Users\LUBIYUE\.ssh\config`：
```
Host mallcloud
  HostName <公网IP>
  User root
  IdentityFile ~/.ssh/id_ed25519
  ServerAliveInterval 30
  LocalForward 3307  127.0.0.1:3307      # → mall-mysql:3306（云机宿主口径已经是 3307，见 compose）
  LocalForward 6380  127.0.0.1:6380
  LocalForward 5673  127.0.0.1:5673
  LocalForward 8848  127.0.0.1:8848
  LocalForward 9848  127.0.0.1:9848      # 🔴 Nacos gRPC，漏了=「拉取配置超时」
  LocalForward 9200  127.0.0.1:9200
  LocalForward 27017 127.0.0.1:27017
```
`ssh -N mallcloud` 挂在单独一个终端里（`-N` = 不开 shell，只转发）。

🔴 **新会话开工第一条命令就是它**（幂等：报 `Address already in use` 就说明隧道已在跑，别重复起）。
复证两条：`curl -s localhost:9200` 回 JSON（`8.12.0`）、`ssh mallcloud docker ps` 见六件 `(healthy)`。
⚠️ **隧道与本机那套旧 `mall-*` 容器抢同一批端口**（3307/6380/5673/8848/9848/9200/27017）：
要用本机旧容器必须先停隧道，**取 pid 用 `tasklist /fi "IMAGENAME eq ssh.exe"`**——
`netstat` 报的 pid 可能是已死父进程的失效归属，按它杀会杀错或杀不掉（本会话就误杀过一次活隧道）。
🔴 **一切判据以云机库为准**：本机旧容器里的数据不再更新（dev 库已在 18:5x 单向同步到云机，含手工判据数据）。

### 5.1 现证隧道通（不通就别往下走，往下全是假故障）

```bash
MSYS_NO_PATHCONV=1 curl -s localhost:9200 | head -5          # 期望 version.number = 8.12.0
docker exec mall-nacos curl -s localhost:8848/nacos/v1/console/health/readiness
python -c "import socket;[print(p,socket.connect_ex(('127.0.0.1',p))) for p in (3307,6380,5673,8848,9848,9200,27017)]"
```

## 6. 判据：证明 `mem_limit` 与内部参数**真的进了容器**（只读一次不算判据）

| 回读 | 期望 | 不达标说明 |
|---|---|---|
| `docker exec mall-mongo mongo --quiet --eval 'print(db.serverStatus().wiredTiger.cache["maximum bytes configured"])'` | **268435456**（0.25 GiB） | 读到 `~3571449856` 量级 ⇒ `command` 没生效（本机实测值就是这个） |
| `docker exec mall-rabbitmq rabbitmqctl status \| grep -i watermark` | 不再是 `0.4 of available memory, computed to: 3.2x gb` | 仍按 VM 算 ⇒ 环境变量名写错 |
| `docker exec mall-redis redis-cli CONFIG GET maxmemory` | `209715200` | — |
| `docker exec <c> cat /sys/fs/cgroup/memory.max` | **一串字节数**，不是 `max` | 读到 `max` = 只写了文件没生效（`docker system df` 那类"看起来配了"最常见） |
| **变异证明**：摘掉 mongo 那行 `--wiredTigerCacheSizeGB 0.25` 重跑 | 上限必须回到按 8 G 算的 ~3.5 G | 不回到 ⇒ 这条参数根本没进容器，上一行的"达标"是假的 |

## 7. 数据迁移（两选一，都要留 fixture 进仓库）

- **甲：空库 + 仓库 SQL**（推荐，可重放）——云上 mysql 空卷首启会自动按字母序执行 `/docker-entrypoint-initdb.d` 的 5 份 SQL；随后 ES `POST :8081/internal/esProduct/importAll` 重建索引。
- **乙：全库 dump**——`docker exec mall-mysql mysqldump -uroot -p --single-transaction --routines --triggers mall > mall-$(date +%F).sql` 后灌进去。**手工造的秒杀场次/订单只有这条路带得走**。

**验收判据（两条都要过）**：
```sql
SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='mall';   -- 期望 79（docs/testing.md:181，批24 由 78→79）
SELECT id, lock_stock FROM pms_sku_stock WHERE id IN (98,102);              -- 🔴 必须仍是 -24 / -8：§2 禁止清洗的一手证据
```
🔴 **纪律（防"机器被收走"）**：云上手工 INSERT 的任何判据前置数据，收口时顺手抽成 `document/sql/fixture-*.sql` 进仓库。
机器到期/释放/换区时，**只有 MySQL 是不可再生的**（ES/Mongo/Redis/MQ 都是派生或运行时状态；快照只能在那朵云上恢复，**下载不到本地**）。

## 8. 回退点（每步都能退，别做不可逆动作）

| 步 | 退法 |
|---|---|
| 本机停 6 件 | **只 `docker stop`，不 `rm`、不 `docker volume rm`** ⇒ `docker start` 那六件 + 关隧道即回到今天 |
| 云机 compose 改坏 | `docker compose -f docker-compose-cloud.yml down`（不带 `-v`！带 `-v` 就删卷 = 删数据）后回改 |
| 数据没验过就切 | 先只切 `portal` 一件服务连隧道跑链路，`gateway/admin` 仍连本机旧库，双跑对账 |

## 9. 安全边界（🔴 归属别人，别顺手办）

- 这台机**不分配公网入方向端口**（安全组只放 22）。当前 compose 里 `NACOS_AUTH_ENABLE=false`、ES `xpack.security.enabled=false`、Redis 无 `requirepass`、RabbitMQ 走 `mall/mall` ⇒ 任何公网入口等于把数据库挂到网上。
- 开鉴权 = **`T-15` 密钥轮换/凭据治理**、端口暴露面 = **`T-13`** —— 两者 `AGENTS.md` §2 明令**已移交运维，E 线不执行**，本文件只登记为前置。
- 口令只活在 `/opt/mall/.env`（`chmod 600`）与本机 `.ssh/config`，**绝不进仓库、对话、提交信息**。

## 10. 这台机**不能承担**的读数（写死，防假故障）

- ⛔ 性能 / 并发 / P99 类判据：u1 是**共享算力池**，有抖动 ⇒ 秒杀并发、`T-03` 延时取消这类一律留本机或 Testcontainers。
- ⛔ **IT 合跑必须留本机 Docker**：Testcontainers 在"跑测试那台机器"上自起容器；也不许改成连云库（`docs/testing.md:143`：共享 MySQL 做并发判据会互相污染，且"每次干净库"这个变异证明前提会消失）。
- ⚠️ 云上 ES 不可达时 `mall-search` 是**启动期强依赖**（实测连不上即 `Application run failed`），但跨机之后"网络不通"会表现成**启动卡住**而不是明确报错 ⇒ E5 里要把 ES/MySQL 的 connect timeout 配短，保住 fail-loud。

## 11. E5 验收清单（2026-09-24 实跑，逐项带读数）

| # | 项 | 结果 |
|---|---|---|
| 1 | 云机准备 | ✅ Docker 29.8.1 + compose 插件；`vm.max_map_count` 实测 1048576（**"必设 262144"是过期判据**）；swap 4 G（在用 120 K） |
| 2 | ES 镜像 | ✅ `mall-es-ik:8.12.0 2.12 GB` 经 `docker save \| ssh docker load` 送达（**入向，不计 15 GB 预算**） |
| 3 | 六件起来 | ✅ 5 件 healthy + ES up，`restarts=0`；🔴 ES 仍**没配 healthcheck**（缺口） |
| 4 | 内存判据 | ✅ 六件 `cgroup memory.max` 全是字节数；`rabbit watermark=0.5 gb`（原 `0.4×VM=3.2867 gb`）；`wiredtiger=268435456`（原 3571449856）；🟡 `redis CONFIG GET maxmemory` 未回读 |
| 5 | Nacos 配置 | ✅ 6 份 dataId 经 **v1 API** 发布（`post=true`），GET 字节与本地相等（portal 1067=1067）；🔴 三把 `NACOS_AUTH_*` 必给且 **token 须合法 base64 解出 ≥32 B**；健康检查须换 `/nacos/v1/ns/operator/metrics`（v1 readiness 在 v3 是 **410**） |
| 6 | 数据重放 | ✅ `initdb_scripts_run=7`、`tables=79`、`es_sync_tbl=1`、`dirty=98:-24,102:-8`、`seed_null_price=0` |
| 7 | 端到端 | ✅ 本机 portal 经隧道：`Started MallPortalApplication in 8.919 s`、`/home/content` → 200 / 10,386 字节 / brandList 6 行、newProductList 4 行；🟡 **真下单链路（H5→MQ 延时取消）尚未跑** |
| 8 | 门禁 | ✅ 本轮 `mvn -o test` BUILD SUCCESS / 18.432 s / 合计 **117**（驱动器仍写 113/91/93） |
| 9 | 本机停中间件 | ✅ 本机 `mall-*` running = 0（只剩按需）；🟡 "释放 2.1~3.2 G" 只量到**过程值**（本机 avail 2.75 GB 时 portal+mvn 在跑），未做同条件前后对照 |
| 10 | IT | ⬜ 未跑（要本机按需起 Docker，见 `AGENTS.md` §5 的限内存 argLine） |

🔴 **未做/待办**：ES healthcheck、redis 回读、真下单链路、IT 复跑回写基线、云机 17 个匿名卷残留清理（需授权）、
portal 往 `localhost:9411` 发 Zipkin span 刷 `ConnectException`（正解是关 tracing 而不是起 zipkin）、本轮七处仓库改动仍未提交（并发会话在跑批25）。

## 12. 🔴 出向流量纪律（用户 2026-09-24 硬约束：云机**出方向按流量计费，严重禁止浪费**）

**方向先认清**（云机视角）：`入向=别人往云机灌` ⇒ 不计量；`出向=云机往外发` ⇒ 计费。
所以"**往云机搬**"（传镜像、灌 SQL、推代码）和"**从云机取**"（拉数据、取日志、回传镜像）**不是同一类动作**。

**一手实测（`cat /sys/class/net/eth0/statistics/tx_bytes`，2026-09-24 开机 2h25m 时）：出向 77.81 MB / 入向 3098 MB（≈40:1）**。
🔴 **预算是硬的：出向总共 15 GB**（用户 2026-09-24 明告），所以一切换算都按这个分母：

| 用法 | 单位成本（实测） | 15 GB 能用多少 |
|---|---|---|
| 日常 API 联调（**已开 SSH 压缩**） | 1,599 字节/请求 | ≈ **980 万次** ⇒ 用不完 |
| 同上，未压缩 | 29,730 字节/请求 | ≈ 53 万次 ⇒ 压缩换来 18.6× 余量 |
| `docker save` 云机镜像回本机 | **2.12 GB/次** | **一次吃掉 14%** ⇒ ⛔ 禁止 |
| 整包 `scp` 日志目录 | 未量（本机侧 logback 单日可达百 MB 级） | ⛔ 禁止，改成云机侧 `grep` 完只回读数 |
| `mysqldump` 全库备份 | gzip 后 66 KB/402 KB | ✅ 随便做（且这是**必要的**灾备） |
| 云机 `apt`/拉镜像/装软件 | **入向** | **不计**，免费 |

⚠️ **两个前提**：① **只有出向计量**，所以"往云机灌"（镜像、SQL、代码、apt 装包）随便做，"从云机取"要先压缩/先筛；② **`importAll` 全量重建索引会过两遍公网**（云 MySQL→本机读 + 本机→云 ES 写），真实商品量级下一趟约几百 MB（**当前索引是空的，还没量过**）⇒ 要么挪到云机侧执行，要么明确它每跑一次扣多少预算。

| 动作 | 方向 | 结论 |
|---|---|---|
| `docker save` 云机镜像回本机 | 出向 **2.12 GB** | ⛔ **禁止**（镜像的单向流动：只进不出） |
| `mysqldump` 备份到本机 | 出向，但 gzip 后很小 | ✅ **必须 ` \| gzip` 再传**（实测 gzip 出向 = 未压缩的 **16.1%**） |
| 取日志到本机看 | 出向 | ⛔ 改成**在云机侧 grep 完只回读数**（今天所有判据都是这么做的） |
| 日常 API 联调（本机 portal ↔ 云机 MySQL） | 出向 | ✅ 开 SSH 压缩后 **1,599 字节/请求**（未压缩 29,730，**差 18.6×**） |

**已经落地的那一条**：`~/.ssh/config` 的 `mallcloud` 块加了 `Compression yes`。实测同一判据（20 次 `/home/content`，响应体均值 10,386 字节）：

```
压缩前：单次出向 29,730 字节 = 响应体的 2.72×    ← SSH/TCP 协议开销比数据还大
压缩后：单次出向  1,599 字节 = 响应体的 0.15×    ← 降到比 payload 本身还小
```

**计量口径（随时可查，别靠控制台翻页）**：

```bash
ssh mallcloud 'awk -v t="$(cat /sys/class/net/eth0/statistics/tx_bytes)" \
  -v r="$(cat /sys/class/net/eth0/statistics/rx_bytes)" "BEGIN{printf \"出向 %.1f MB / 入向 %.1f MB\n\", t/1048576, r/1048576}"'
```

⛔ 顺带一条同源约束：**观测件不要搬上云机**。Zipkin 的 span 上报是持续出向/入向流量，而本机 portal 现在就在往 `localhost:9411` 发 span 并刷 `ConnectException`（17:5x 实测）——正解是把 tracing 关掉，而不是把 zipkin 起起来。


