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
  LocalForward 9411  127.0.0.1:9411      # 2026-09-24 20:1x 第 8 条：zipkin（gateway:104 / portal:66 的 endpoint 就是它）
```
`ssh -N mallcloud` 挂在单独一个终端里（`-N` = 不开 shell，只转发）。

🔴 **新会话开工第一条命令就是它**（幂等：报 `Address already in use` 就说明隧道已在跑，别重复起）。
复证两条：`curl -s localhost:9200` 回 JSON（`8.12.0`）、`ssh mallcloud docker ps` 见七件（六件中间件 + `mall-zipkin`）`(healthy)`。
⚠️ **隧道与本机那套旧 `mall-*` 容器抢同一批端口**（3307/6380/5673/8848/9848/9200/27017/9411）：
要用本机旧容器必须先停隧道，**取 pid 用 `tasklist | grep -i ssh.exe`**——
🔴 **`tasklist /fi "IMAGENAME eq ssh.exe"` 在本机会返回空**（2026-09-24 20:1x 现证：过滤器没匹配上，而 `tasklist | grep -i ssh` 明明列出了那个 pid）
🔴 **成因今天（09-30 18:1x）量准了：不是 `/fi` 本身坏，是参数在 bash→tasklist 的传递链上被打断**。同一台机同一时刻（2 条 ssh 在跑）三种形态：
   ① `tasklist /fi "IMAGENAME eq ssh.exe"`（经 bash 字符串）→ **0，假空**；
   ② `subprocess.run(['tasklist','/fi','IMAGENAME eq ssh.exe','/fo','csv'], env={MSYS_NO_PATHCONV:1})`（list-form，不过 shell）→ **2，正确**；
   ③ `tasklist | grep -c "^ssh.exe"`（不带过滤器）→ **2，正确**。
   ⇒ 规矩：判"有没有进程在跑"只用 ② 或 ③；⛔ 别用 ① —— 它的假空会被当成"没人用隧道"，而这条判据正守着"要不要重启共享隧道"这种会打断别人的动作（09-24 就为此打断过另一会话的 8 枚 JVM）。
⇒ **带 `/fi` 的"空输出"不是"没有进程"的证据**，必须用不带过滤器的形态交叉一遍再下结论（本会话就是拿这条假空去判"没人用隧道"，
结果在**另一个会话的 8 枚 `java.exe` 正在连接时**重启了共享隧道；后果可控——见 §11 的恢复证据，但这一步的顺序错了）。
🔴 **一切判据以云机库为准**：本机旧容器里的数据不再更新（dev 库已在 18:5x 单向同步到云机，含手工判据数据）。

### 5.0 🔴 隧道起不来的三条判据（09-25 15:4x 现证，别再从零猜）

```bash
ssh -fN mallcloud                       # ① 起（幂等）
python - <<'PY'                          # ② 八口逐个量（不要用 /fi 那类会假返回空的读法）
import socket
print([p for p in (3307,6380,5673,8848,9848,9200,27017,9411) if socket.socket().connect_ex(('127.0.0.1',p))==0])
PY
netstat -ano -p tcp | grep LISTENING | grep ":6380"   # ③ 有冲突时看占用者 pid，再用 tasklist 认身份
```

| 症状原文 | 真因 | 处置 |
|---|---|---|
| `ssh: connect to host <IP> port 22: **Connection timed out**` | **不是服务没起，是包被丢弃** ⇒ 云厂商安全组的**来源 IP 白名单没命中**（本机出口 IP 变了）。09-25 15:4x 一手：出口 IP = `120.85.125.254`，同时 22 与 8888 **一起超时**（昨天 15:3x 前两者都是 `connect_ex=0`）⇒ 两条都靠同一条白名单，故 IP 一变全断 | 去控制台把安全组 22 端口的授权对象改成**当前出口 IP/32**（⛔ 不要图省事改成 `0.0.0.0/0`：那六件中间件**没有口令**，这道口子就是唯一的门，`T-51` 已按"已知并接受"归档） |
| `kex_exchange_identification: read: **Connection reset by peer**`（**隧道已在跑、新开一条 ssh 却被挡**） | sshd 层在丢未认证连接，**不是白名单坏、也不是服务没起**：云机 `sshd_config` 里 `LoginGraceTime/MaxSessions/MaxStartups` 三行**全是注释**（= 用默认 `10:30:100`，第 10 条起开始随机丢），09-30/10-01 两次都是**我短时间内反复起/试隧道**触发的。旁证：当时经隧道打 ES 仍回 `8.12.0` ⇒ 已建立的连接不受影响 | 处置 = **等 20~60 秒重连一次即可**（10-01 15:13 重试就通了）；⛔ 别因此去改安全组、别 kill 现有隧道、别并发开第三条 ssh。判"要不要动白名单"的唯一依据是 `Connection timed out`（丢包），不是这条 reset |
| 🔴 **同一台机第二次复发**（09-30 出口 `120.85.125.254` → 10-02 变 `27.47.168.54`，两日两次）| 家用/宽带出口 IP 会变，而安全组是按 /32 放行的 ⇒ **每次换 IP 就要改一次规则**，且症状与"云机挂了"完全一样。（`27.47.168.54` 只有 ifconfig.me 一处读数，第二源 `api.ip.sb` 当时取失败 ⇒ 未交叉，改规则前自己再核一次）| 每次开工先跑 `ssh -fN mallcloud`，超时就先量出口 IP（见 §5.0 上面那段），别先去查云机。想少改几次：把授权对象从 `/32` 放宽到运营商那段（**不是** `0.0.0.0/0`），代价是暴露面变大——按 `T-51`「已知并接受」的口径，这仍是你的决定 |
| `Connection refused` | 对端在但没人听（服务未起） | 看 `ssh mallcloud sudo docker ps`；⚠️ 隧道活着时对远端的探测也会回 refused，别混 |
| `Could not request local forwarding.` 出现在**已经有一条隧道在跑**的时候 | 🔴 这是**正常警告不是故障**：第二条 ssh 想再绑一遍同一批本地口，发现被第一条占了 ⇒ 前面的转发照旧可用，别去杀进程 | 看到它就别再起第二条；判"隧道好不好"看 §5.1 那三条（ES 出 JSON、redis 回 `+PONG`、nacos 读回 1067 字节），不看 ssh 有没有吐字 |
| 七口通、**唯独 6380 不是我的** | 本机 `langfuse-langfuse-redis-1` 也发布在 `127.0.0.1:6380` ⇒ ssh 那条转发**静默绑不上**（默认 `ExitOnForwardFailure=no`），而 mall 的服务照样连得上——**连到的是别人的 redis**，症状是 `-NOAUTH Authentication required.` 而不是"隧道坏了" | 🔴 这是**假故障**：先 `netstat` 认 6380 的 pid（本次 = `com.docker.backend.exe` pid 17052 → `docker ps` 见 `langfuse-redis-1`）。要么停掉那套非本项目容器（**需用户点头**，§2 不许我动别人的），要么改它的发布端口；⛔ 别把隧道的 6380 挪号——那会破"宿主同号 ⇒ 22 处 `localhost` 零改动"这个支点 |

### 5.1 现证隧道通（不通就别往下走，往下全是假故障）

```bash
MSYS_NO_PATHCONV=1 curl -s localhost:9200 | head -5          # 期望 version.number = 8.12.0
docker exec mall-nacos curl -s localhost:8848/nacos/v1/console/health/readiness
python -c "import socket;[print(p,socket.connect_ex(('127.0.0.1',p))) for p in (3307,6380,5673,8848,9848,9200,27017,9411)]"
```

### 5.2 只跑一条命令时，**别**让 ssh 再顺手起一遍隧道（09-24 23:0x 现证）

`~/.ssh/config` 里那八条 `LocalForward` 对**每一条** `ssh mallcloud <cmd>` 都会先试着绑一遍口。隧道已在跑时，八行 `bind [127.0.0.1]:3307: Address already in use` 会**混进读数里**（本轮把它当"查询失败"排了两次才认出是噪声）。加一条就好：

```bash
ssh -o ClearAllForwardings=yes mallcloud 'sudo docker exec -i mall-mysql sh -c ...'
```

配套的取云机库读数姿势（口令**不进命令行、不出本机、不进对话**）：SQL 走 **stdin**，口令只在容器内展开——

```bash
echo "select count(*) from mall.pms_es_sync_fail_log" | \
  ssh -o ClearAllForwardings=yes mallcloud \
  'sudo docker exec -i mall-mysql sh -c '\''exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B --default-character-set=utf8mb4'\'''
```

⚠️ 三个都会假绿/假故障的写法本轮全踩过一遍：① 把 SQL 拼进 `-e "..."` 再套两层引号 ⇒ 口令被吃掉，回 `ERROR 1045 (using password: NO/YES)`；② 在工装里加 `2>/dev/null` ⇒ 报错被吞成"空读数"，看着像"没有行"（同 §11 那条本机十一次自纠里的同族坑）；③ 判"表里 0 行"时必须**同一条通道先跑一句 `select 'ok-1'`** 拿阳性对照，否则"工具坏了"和"真的没数据"分不开。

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

- 🔴 **2026-09-24 20:2x 现证，本文件先前那句"安全组只放 22、不分配公网入方向端口"是错的**：这台机是**带宝塔面板的镜像**，
  主机侧常驻 `BT-Panel:0.0.0.0:8888` + `nginx:0.0.0.0:80 / 0.0.0.0:888(phpmyadmin)` + **原生 `mysqld:*:3306 / *:33060`**（`systemctl` 里的 `mysqld.service`、`BT-FirewallServices.service`、`site_total.service` 都在跑）。
  从本机直连公网 IP 的实测：`22` 可达、**`8888` TCP 可连（HTTP 请求被对端重置）**、`80/888/3306/33060` 与全部容器端口**超时不通**（安全组未放行）。
  ⇒ 结论两半：**① 七件中间件对外不通（既因只绑 `127.0.0.1`、也因安全组没放行）；② 但"这台机只有 22 开着"这个前提不成立**，8888 是公网可连的面板入口。
  那条不是我起的、也不是 E 线范围（⛔ 我不动别人的服务）⇒ **交回用户/运维处置**（改端口、加面板安全入口、或直接卸面板）。
- 七件发布端口已收进回环：`docker-compose-cloud.yml` 全部 `published` 写成 `127.0.0.1:<宿主端口>`，重建后 `docker ps` 七行全带 `127.0.0.1:` 前缀。
  🔴 **核对命令必须按"归属"列判，别按"行里有没有 127.0.0.1"判**（我第一版判据就是把两者混了，读出来"非回环 = 0"是假的）：

  ```bash
  ssh mallcloud 'sudo ss -lntp | tail -n +2 | awk "{print \$4}" | grep -v "^127\." | sort -u'
  # 期望只剩：0.0.0.0:22 / [::]:22（sshd，故意开）+ 主机侧那三行宝塔的（80/888/8888）+ 原生 mysqld 3306/33060
  # 🔴 中间件的宿主端口（3307/6380/5673/8848/9848/9200/27017/9411/15673/8850）一个都不该出现在这张表里
  ```
- 六件中间件**仍然零鉴权**（`NACOS_AUTH_ENABLE=false`、ES `xpack.security.enabled=false`、Redis 无 `requirepass`、RabbitMQ `mall/mall`、MySQL 弱口令）⇒
  这条**既不属 `T-13`（那是 admin 本机 `0.0.0.0:8080`）也不属 `T-15`（JWT 密钥轮换）**，已单独立号 **`T-51`** 记在 `plan/05` 档 B；E 线不执行，只登记。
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

🔴 **未做/待办**：ES healthcheck、redis 回读、真下单链路、IT 复跑回写基线（🔴 **2026-10-01 批104 补记：已结清** —— IT 合跑自批60 起多轮复跑并回写，**现值只认队列 `baseline_it_combined`**）、云机 17 个匿名卷残留清理（需授权）、本轮七处仓库改动仍未提交（并发会话在跑批25——这是 2026-09-24 当时的账）。
✅ 其中「portal 往 `localhost:9411` 发 span 刷 `ConnectException`」这条已在 20:1x 结案，**方向改了**：当时我写的"正解是关 tracing"被实测推翻
——多一个 `mall-zipkin` 只占 **212 MiB 云内存**、出向 0 字节（span 是本机→云机＝入向），换来的是 gateway/portal **已声明却没处可发**的链路真能看，
所以起服务比改 yml 关掉更划算（做法与判据见 §13）。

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

⛔ 顺带一条同源约束：**大流量观测件不要搬上云机**（日志采集、指标拉取这类"云机往外吐"的持续出向流才是问题）。
🔴 本会话先前在这里写过「zipkin 也别上云，正解是把 tracing 关掉」——**那条的论据是错的**：span 是**本机→云机**方向＝**入向**，
按 §12 的口径根本不进 15 GB 预算；把它当成出向成本算，是我把方向记反的一次。zipkin 的实际落法与读数见 §13。

## 13. zipkin 链路追踪（2026-09-24 20:0x~20:2x 加装并现证，第 7 件）

**为什么仓库里"已经需要它"**：`mall-gateway/pom.xml:24` 与 `mall-portal/pom.xml:27` 都引了 `zipkin-reporter-brave`，
`mall-gateway/src/main/resources/application.yml:100-104` 与 `mall-portal/.../application.yml:62-66` 写了
`endpoint: http://localhost:9411/api/v2/spans` + `sampling.probability: 1.0` ⇒ 没有收集端时这两个服务的 span 一直在静默丢弃。

**落法（三点，全部与"零改仓库配置"同构）**：
1. compose 加 `zipkin` 服务：`mem_limit: 640m` + `JAVA_OPTS=-Xms192m -Xmx320m -XX:MaxMetaspaceSize=112m -XX:+UseSerialGC`（🔴 只给 limit 不给 `-Xmx` = 默认堆按容器可见内存 25% 算，等于白给）；
   存储用镜像默认的 `memory`（**不落盘**，云机重建即清空 —— dev 要留档的是 `logs/java/`，不是 span）。
2. 端口按**宿主同号**写 `127.0.0.1:9411:9411` ⇒ 隧道只需加第 8 条 `LocalForward 9411`，**两个 yml 一个字不改**。
3. 镜像走 `docker.m.daocloud.io/openzipkin/zipkin:3` 拉完 retag（155 MiB，**入向不计费**）。

**一手读数（20:1x~20:2x）**：

| 项 | 读数 |
|---|---|
| 容器 | `healthy`、`restarts=0`、`OOMKilled=false`、`docker stats` 实占 **211.5 MiB / 640 MiB** |
| 云机内存 | `free -m` used **3954 → 4205**、available **3566 → 3316**（⇒ 第 7 件的净代价 = 251 MiB） |
| limit 合计 | 七件 **7040 MiB**（= 6.875 GiB）／总 7521 MiB —— 🔴 这是**天花板不是占用**（见 [[本文件 §6]]） |
| 本机侧 | 隧道复证 **8/8 口 `connect_ex=0`**；`POST /api/v2/spans` → **202**；`GET /api/v2/services` → `["mall-portal","probe-service"]` |
| 真 span（不是探针造的） | 近 60 min 按 `serviceName=mall-portal` 查到 **7 条**，span 名含 `task seckill-preheat-task.preheat-upcoming` ×3、`sweep-unpaid-expired` ×3、`http get /actuator/health` ⇒ **本机 JVM → 隧道 → 云机 zipkin 整条通** |

🔴 **Zipkin 3 的查询 API 路径与 2.x 不同**（我按 2.x 的路径连打四次 404 才现证）：

```bash
curl -s "http://localhost:9411/api/v2/traces?serviceName=mall-portal&endTs=$(date +%s%3N)&lookback=3600000&limit=20"   # 列表：/api/v2/traces
curl -s "http://localhost:9411/api/v2/trace/5da4485850ee4318"                                                          # 按 id：/api/v2/trace/{id}（单数）
curl -s "http://localhost:9411/api/traces?limit=10"                                                                    # ← 2.x 路径，v3 回 404
```
⚠️ 阳性对照一条：合成 span 的 `timestamp` 我写成了 **2025**-09-24 的微秒值 ⇒ 它进了 `/api/v2/services` 名单、按 id 取回 200，
但按 `serviceName` + 默认时间窗查是 `[]` ——**"查不到"不等于"没收下"**，先看窗口再看写入。

### 13.1 跨服务链路现证 + 🔴 覆盖面只有 2/4（2026-09-24 21:0x，全程只读）

```bash
curl -s -o /dev/null -w '%{http_code} %{size_download}
' localhost:8201/mall-portal/home/content
curl -s "localhost:9411/api/v2/traces?serviceName=mall-portal&endTs=$(date +%s%3N)&lookback=3600000&limit=50" | head -c 200
curl -s "localhost:9411/api/v2/trace/<traceId>"        # 看这一条 trace 里有几个服务
```

- ✅ **一条 traceId 跨了两个进程**：`mall-gateway:http get` → `mall-gateway:http get` → `mall-portal:http get /home/content`（3 个 span）
  ⇒ traceId 经 Spring Cloud Gateway 传到了下游，**不是各说各话**。这就是"网关侧 span 从没实测"那条 🟡 的勾销证据。
- 🔴 **`mall-search` / `mall-admin` 恒零 span**（本轮给 search 打过 200 请求之后仍然 0/0）。成因不在环境侧，两查即定：
  `grep -l zipkin-reporter-brave mall-*/pom.xml` 与 `grep -l tracing mall-*/src/main/resources/*.yml` **都只列出 gateway、portal**。
  ⇒ 要全栈可追得给这两枚补同一段依赖 + 配置（**功能面决定，E 线不顺手塞**）。
- ⚠️ 判"某服务没埋点"之前先看它有没有别的 span：本轮 portal 近 1 h 有 **50 条 trace**，绝大多数是 `task seckill-preheat-task.*`
  这类**并发会话实例在跑的定时任务** ⇒ 也正是**此刻不能造测试单**的原因：TTL 到点会被**别人那个实例**扫走，归属不是我的
  （取证 `logs/2026-09-24-环境线E5-云机中间件宿主跑通与本机内存回收.md` §12）。
