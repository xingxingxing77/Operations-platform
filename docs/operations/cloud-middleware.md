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
🔴 **判据口径（2026-10-10 批284 翻面）**：**一切判据以本机库为准** —— 云机已下线，本机 `CommerceMind` 的 `cm-mysql`/`cm-nacos`/… 是唯一运行时；本文件下方凡是写"以云机库为准 / 经隧道 `localhost:<口>` / `ssh -fN mallcloud`"的段落，**一律按历史读**（当时成立），现行纪律见 `AGENTS.md §3.9`。
（历史：2026-09-24 18:5x 起本机旧容器数据不再更新，dev 库单向同步到云机，含手工判据数据。）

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
| **多个端口（22/80/8888）同时「TCP 连得上、应用层一个字节都不回」**（🔴 这不是白名单也不是 sshd 配置） | **整台机在重启或用户态卡住**：内核 backlog 仍完成三次握手，所以 connect 成功；但 sshd 来不及发 banner、nginx/面板也不应答。10-06 16:1x~16:18 就是这样（当时连发 4 次都拿到 `Connection closed` 与零字节）；10-07 16:04 一次就通，而 `uptime` 回 **`up 23:26`** ⇒ 机器是在 10-06 16:3x 左右重启的，**时间点正好卡在那些失败之后** |
        | ⇒ 判法：`uptime` 一条就够（`up` 分钟数远小于故障时长 = 机器重启过）。这种时候 ⛔ 别再连发 ssh（会触发面板防爆破，把封禁续长），也 ⛔ 别改安全组；先 `ssh … uptime`/`df`/`free` 三件看状态，再看 `docker ps` 里七件是否 `(healthy)`（重启后容器会随 `restart=unless-stopped` 自己回来，**但 Nacos 配置与数据在卷里、不丢**） |
        🔴 **10-10 00:17 反例，把上面这条从"结论"降级成"候选之一"**：这 26 分钟的"三口零字节"期间云机 `up 3 days 7:39`（**没重启**）、load 0.20、无 OOM、 `df` 66%、inode 8%、七件全 `(healthy)`，而 `journalctl -u ssh --since "-30 min"` **0 条** ⇒ 连接根本没走到用户态。⇒ "多口通但零字节"至少有三种因：① 整机重启（10-06）② 用户态卡住 ③ **纯链路**（本次，什么都没动自己就好）。判序固定：**`uptime` → `journalctl -u ssh`（到过机器没有）→ 才谈重启动作**；三步都干净就等 20~30 分钟重试一次，⛔ 别重启实例。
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
SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='mall';   -- 期望 85（10-10 现测；E5 时是 79，AI 线加了 6 个）；🔴 真正的判据是「与 dev 库同数」，不是钉死某个数字 —— docs/testing.md:181，批24 由 78→79）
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

🔴 **10-02 更正这条的口径**：`tx_bytes` = 网卡总发送，**含阿里云内网（`100.100.0.0/16`：HBR 备份客户端 / 云盾 / 元数据）**。
   现值 10,613 MB，但同期按会话算的真实外发只有百 MB 量级 ⇒ 差额来自 09-25 起在跑的**云备份计划**（`/opt/alibabacloud/hbrclient/logs/backup_plan-*.log`），
   不是业务流量。**预算只看控制台公网指标**；本命令留着只用于看趋势与"有没有异常增长"。
   🔴 **再加一层（10-07 16:05 现证）：这两个计数器随开机归零** ⇒ 它既不是"计费累计"、也不是"跨重启累计"。云机 10-06 16:3x 重启过（`uptime` 回 `up 23:26`），本次开机 23.5 小时内 **tx 只有 432.8 MB / rx 82.6 MB**（含隧道应答与所有内网流量）。⇒ 我 10-02 那次读到的 10,613 MB **是一次性事件、不是持续速率**：若真是"每天上传几十 GB 的备份计划"，23.5 小时不可能只累计 433 MB ⇒ **我把增量归给 HBR 备份计划这条推断未被复现，撤回**；那 10 GB 到底是哪天、哪个进程发的，现有证据判不了（要判得开云监控的历史曲线）。
   ⚠️ 顺带排除一条：宝塔那个 `52 13 * * *` 的 cron 是 `acme_v2.py --renew_v2=1`（证书续期检查），字节量可忽略，不是流量源。

## 14. 容量账（10-10 00:17 现测）——这台机真正会致命的不是流量，是 **40 G 盘**

| 项 | 读数 |
|---|---|
| `df -h /` | 用 **25G / 40G（66%）**，剩 **13G** |
| `df -i /` | inode 用 8%（**不缺**） |
| 分项 | `/var/lib/docker` **7.3G** ｜ **`/www` 6.5G（宝塔面板自己的目录：面板数据 + 默认站 + 备份）** ｜ `/usr` 3.4G ｜ `/var/log` 0.1G ｜ `/opt` 212M（含 HBR 缓存 63M）｜ `/www/backup` 153M |
| `docker system df` | 镜像 5.106G + 容器层 1.793G + 卷 1.815G，**可回收 0B**（七镜像七容器七卷全在用 ⇒ `docker prune` 在这台机上等于删中间件，⛔ 禁） |
| 趋势 | 10-07 `23G` → 10-09 `25G` ⇒ **约 +0.7 GB/天**，照此 **约 18 天见顶** |

🔴 **为什么这条比流量重要**：盘满在这台机上的表征**不是报错，是"端口在、谁都不应答"**——ES/Mongo/RabbitMQ 写不进去会挂住，sshd 与 nginx 也起不来，就是 §5.0 第六条那个形状。届时 `df` 一条就能确诊。
⛔ 腾空间的顺序：**先看 `/www`（6.5G，不是我们的东西，要用户点头）→ 再考虑容器日志（compose 已限 `max-size:10m × 3`）**；⛔ 不许动卷（`mysql-data/rabbitmq-data/nacos-data/es-data/mongo-data` = 数据本体，`docker prune --volumes` 会删它们）。
⚠️ 顺带：`/var/log` 只有 100M ⇒ 系统日志不是元凶；增长大头在 `/www` 与 docker（ES 索引 + MySQL 数据 + 每日备份 dump 都写在这台机上）。

### 14.1 表数判据已从 79 变成 **85**（10-10 17:32 现测，`information_schema.tables`）

多出来的 6 个来自 AI 那条线（`v_ai_comment_aspect`、`v_ai_product_overview` 两个视图 + 四张 `ai*` 相关表，建表语句在
`document/sql/upgrade-comment-ai-fail.sql` / `upgrade-comment-suspicion.sql` / `it-fixture-member-ai-preference.sql` 等）。
⇒ **判据改口径**：不再钉数字，改成「**云机表数 == dev 库表数**」两侧同测（§14 那条"对账要比集合"的同一个道理）；
`AGENTS.md` 与 `docs/testing.md` 里凡是写死 78/79 的，都按"当时读数"理解，别拿来当今天的门。

## 15. 环境线 F · 云机退出预案：资产回搬与 `CommerceMind`（2026-10-10 批276 起）

用户令：云机随时到期，到期后项目要转到本地 ⇒ **先把云机上不可再生的东西逐件取回本机**，并在本机建一个统一管所有中间件的 Docker project。本批只完成"回搬 + MySQL 镜像级对账"，口径仍是**云机为唯一写库**（§5 那句「一切判据以云机库为准」本批没翻面，翻面归切换批）。

### 15.1 什么真的不可再生（现测，别按体积判断）

| 件 | 逻辑量 | 卷/物理量 | 结论 |
|---|---|---|---|
| MySQL `mall` | **72 KB** gz（83 表 + 2 视图 / 2,326 行） | 218.7 MB | ⛔ 不可再生 ⇒ 必搬（手工造的秒杀场次、判据前置数据都在这） |
| Nacos 配置 | **7 个 dataId / 5,688 B** | 卷 212.8 MB（derby 2.9 MB + 运行态） | ⛔ 不可再生 ⇒ 必搬。真 `sa-token.jwt-secret-key` 与 DB 口令**只在这里**（`docs/architecture.md:77`），`v3/admin/*` 回 403 拿不到 ⇒ 走容器内文件 |
| Mongo `mall-port` | **172 KB**（逐集合 0 / 2 / 45） | 卷 428.6 MB | ⛔ 会员收藏/关注/浏览历史，MySQL 无第二份 ⇒ 必搬 |
| RabbitMQ | definitions **2,809 B**（5 队列 / vhost `/mall`）；消息合计 **8 条** | 卷 957.4 MB | 🟡 只搬 definitions。⚠️ 那 914 MB **不是堆积**（`list_queues -p /mall` 现证），别按体积判断要不要搬 |
| Redis | `dbsize` **112** 键 | 卷 11.15 MB | 🟡 搬一份 `dump.rdb` 当参照。⚠️ 112 键含 sa-token 会话 ⇒ 丢了=全员重登；但换密钥不会让旧 token 失效，清 Redis 才会 |
| ES 五索引 | 结构件 + 小四件文档 | 卷 151.9 MB | ⚪ 派生，不搬：`importAll` + 嵌入作业 + `bench_load --products 10000 --seed 20261009`（批量 35.37 doc/s ⇒ **≈4.7 分钟**） |
| `mall-es-ik:8.12.0` | — | 2.12 GB | ⚪ **不回搬**：它是本机自建、当初 `docker save` 送上云机的（§4 那条）⇒ 本机现证仍在 |
| `/opt/mall/{compose,sql,conf}` | — | — | ⚪ 不搬：compose 与 7 份 SQL **md5 与仓内逐份全等** ⇒ 仓里才是原件 |

🔴 **落点纪律**：归档件一律 `H:\mall-cloud-backup\<日期>\`（仓外、不进 git、带 `SHA256SUMS.txt` + `manifest.json` + `probe/` 读数）；⛔ 不放 `E:`（现测只剩 5.2 GB），⛔ 不放任何仓库内。`.env`（299 B / 8 键）**只登记键名，不拷值**。

### 15.2 `CommerceMind` 是什么形状（不是"一枚总容器"）

Docker 里"一个总的管所有中间件"的原生对象是 **compose project**（Docker Desktop 容器列表里那一行分组 = project 名，卷名前缀就是它的指纹）。两份新文件：

- `document/docker/docker-compose-commerce-mind.yml` —— `name: CommerceMind` + 7 服务 + `cm-*` 容器名 + 顶层 6 命名卷；minio 用 `external: true, name: mall-minio-data` **复用既有卷**（商品图只有本机这一份 20.68 MB）；🔴 **刻意不挂 `/docker-entrypoint-initdb.d`**（见 §15.4）。
- `document/docker/docker-compose-commerce-mind-noports.yml` —— 七服务 `ports: !reset []`。因为七个宿主端口与隧道**同号**（现证 3307/6380/5673/8848/9200/27017/9411 同属一个监听 pid），带端口发布必撞车 ⇒ 恢复期用这一档，容器只在 project 网络内可达、灌入与校验一律走 `docker exec`，于是**本机副本与云机同时活着且云机继续当唯一写库**（这就是"不许双写"的结构保证）。
- ⚠️ compose 强制 project 名小写 ⇒ 分组行与卷前缀实际是 `commercemind`，不是 `CommerceMind`。
- ⚠️ 别改 `docker-compose-env.yml`：它写 `name: mall-dev` 且**零数据卷声明**，而本机实跑过的那套 project 是 `mall-swarm`（bind 源 `E:\java-agent\mall-swarm\document\sql\mall.sql`）⇒ **那份文件从没被真正 used 过**，改它只会把历史形状和接管形状搅在一起。

### 15.3 🔴 跨实例对账判据：用「逐表内容 md5」，不要用 `CHECKSUM TABLE`

本批现证：`oms_seckill_purchase` 两侧 `CHECKSUM TABLE` 不等（云机 `3280104783` / 本机 `2092521121`），但——两侧各连查三次均**稳定**、`show create table` **逐字相同**、`select *` 逐行 md5 **相同**、逐表内容 md5 **相等**、行数相等 ⇒ **不是数据差异**。候选成因是服务端小版本差（云机 **8.0.27** vs 本机 **8.0.46**）叠加该表的 VIRTUAL 生成列 `active_flag`，但这条归因被旁证削弱（另两张带生成列的表 `pms_es_sync_fail_log` / `pms_comment_ai_fail_log` 的 checksum 是相等的）⇒ 记 🟡 不定论。

有效的判据形状（本批跑通、83/83 全等）：

```sql
-- 逐表：列从 information_schema 取，按主键序聚合，与存储形状/版本无关
select md5(group_concat(x order by `<pk>` separator '|'))
from (select concat_ws('#', ifnull(cast(`col` as char),'\N'), ...) x from `tbl`) q;
```

配套三条：① 表名/视图名**集合**两侧各取一次比差集（`show tables` 含视图 ⇒ 85 行，别拿它当"表数"）；② 逐张 `count(*)`；③ **变异证明**——改本机一行看 checksum/md5 变不变、复原看是否回到原值（本批 `pms_product`：`4252944554 → 4145103478 → 4252944554`）。

### 15.4 新登记的两处账面缺陷（本批现证，未修）

1. 🔴 **initdb 清单与现库脱节**：`docker-compose-env.yml` 只挂 6 份 SQL ⇒ 删卷重建得到 **79 表**，而现库是 **85 对象**。缺的是 AI 那条线四份：`upgrade-cms-help.sql`、`upgrade-comment-ai-fail.sql`、`upgrade-member-ai-preference.sql`、`upgrade-comment-suspicion.sql`（另有 `seed-seckill-relation.sql`、`upgrade-t54~t57.sql` 未进清单）。云机那份 compose 的 initdb 也只有 7 份、同样旧——它之所以是 85 对象，是因为 DDL 后来手工执行过。⇒ 这条比"79/85 数字漂移"更该修，因为它决定"删卷重建"到底能不能重建出现库。
2. 🔴 **云机每日备份脚本 `/opt/mall/backup.sh` 对本目标失效四处**：`DATAIDS` 只列 6 个（**缺 `mall-ai-dev.yaml`** ⇒ AI 战役全部参数从没进过备份）；无 mongodump；只留 3 天；且注释自述"全部留在云机本地 ⇒ 不产生出向流量"⇒ **备份件与主库同机同时死**。用户令本批不修，登记。（另：`/www/backup/database/mysql/all_backup` 是 09-24 建的**空目录**，宝塔那套没在备份本项目的库。）

### 15.5 本机那份副本的现状

`commercemind_mysql-data`（现测 207.4 MB）= 由 15.1 那份 dump 灌成，与云机 **83/83 内容 md5 全等 + 行数全等 + 结构全等**。`cm-mysql` 本批收口时已 `compose stop`（**卷留着**）。
重启：`docker compose -f document/docker/docker-compose-commerce-mind.yml -f document/docker/docker-compose-commerce-mind-noports.yml up -d mysql`。
⚠️ 重灌前先 `docker volume rm commercemind_mysql-data` 或换新库名——dump 里是 `CREATE TABLE`，在已有表的卷上重复 import 会红。

### 15.6 四件灌入并读回（2026-10-10 批277 现测）

`cm-nacos` / `cm-mongo` / `cm-rabbitmq` / `cm-redis` 四件已把 15.1 的归档件灌进生效位并**读回**：

| 件 | 判据 | 读数 |
|---|---|---|
| Nacos | 7 个 dataId **两路**逐字节一致（容器内文件 + v1 GET API） | 7/7：1919 / 769 / 57 / 437 / 458 / 1471 / 577，三个来源逐条相等；recreate 容器后再读仍在 ⇒ 落在 `commercemind_nacos-data` 卷上 |
| Mongo | 逐集合条数 == 云机 | `memberBrandAttention 0 / memberProductCollection 2 / memberReadHistory 45`，与云机同数；`47 document(s) restored, 0 failed` |
| RabbitMQ | definitions 生效 | 5 队列；`mall.*` exchange **5** 个（`mall.order.direct(.ttl)` / `mall.seckill.dlx` / `mall.seckill.direct(.ttl)` / `mall.seckill.direct`）；导入日志 1 vhost / 1 permission / 5 queues / 5 exchanges / 5 bindings |
| Redis | `dbsize` == 112 | 112；键为 `Authorization:memberLogin:token:*` / `mall-dev:seckill:bought:5:41` 那批（⛔ 原文不入文件） |

🔴 **Nacos 两条会骗人的形状（批277 现证）**：
1. **v3.0.3 缺 `NACOS_AUTH_TOKEN` 起不来**——`exit 255` + 日志 `env NACOS_AUTH_TOKEN must be set with Base64 String.`，**即使 `NACOS_AUTH_ENABLE=false`**。云机 `.env` 里有这三个键（token / identity key / identity value），仓里 `docker-compose-env.yml` 没有 ⇒ 又一条"那份文件从没被真正 used"的旁证。本机占位值写在 `docker-compose-commerce-mind.yml` 的 nacos 段（auth 关着，值不承担安全职责）。
2. **探活端点**：`/nacos/v1/console/health/readiness` → **410**；用 `/nacos/`（或 `/nacos/v1/ns/operator/metrics`，都 200）才算对。抄 v1 那条会让**能用的** nacos 永远 unhealthy。

🔴 **Redis 主库搬 RDB 的正确姿势（三段日志佐证，别信"放文件就行"）**：AOF 开着时 ① 把 `dump.rdb` 拷进**正在跑**的容器 ⇒ 下次保存被空 RDB 覆盖；② 清掉 `appendonlydir` 后重启 ⇒ Redis 7 只新建**空 AOF 基文件**，`dbsize=0`（不回落读 RDB）；③ 正解 = 停容器 → 卷里 `rm -rf appendonlydir dump.rdb` → 拷入云机 RDB → **`--appendonly no` 起一次**（读到 112 键）→ `CONFIG SET appendonly yes` 触发 AOF 重写 → 拆临时容器 → compose 正常起。

⚠️ **MySQL 本机副本的新鲜度**：批276 灌的是 20:40 的 dump（当时 83/83 内容 md5 全等）。云机此后若有新写，本机即落后 ⇒ **刷新流程 = 先 `b276-pull.py mysql` 重导，再 `docker volume rm commercemind_mysql-data` 后重灌**。

### 15.7 ES / MinIO 就位与"不重算"的重建路子（2026-10-10 批278 现测）

**ES 五索引已按云机的 `_settings` + `_mapping` 在本机重建，4 个小索引的文档由拉回的 `_source` 重放**（`vec` 字段就在 `_source` 里 ⇒ 不需要 ollama 重算）：

| 索引 | 本机 docs.count | 云机 | 说明 |
|---|---|---|---|
| `pms` | **110** | 110 | 🔴 这条同时是 mapping 的判据：同样 20 个源文档，在**动态 mapping** 下 `docs.count` 只有 **20**；带上云机的 nested mapping 才是 110 |
| `ai_product_vector` | 20 | 20 | — |
| `ai_faq_vector` | 48 | 48 | — |
| `ai_comment_vector` | 4 | 4 | — |
| `ai_bench_product_vector` | **0** | 10,000 | 🟡 差这一件：需起 ollama → `mall-ai/jobs/bench_load.py --products 10000 --seed 20261009`（≈4.7 min @35.37 doc/s） |

- ⚠️ **`store.size` 不是相等判据**：本机 `pms` 36.6kb vs 云机 52.3kb、`ai_product_vector` 308kb vs 949kb（分片布局与 `_source` 压缩差异）⇒ 判据只认 `docs.count` / `_count`。
- ⚠️ **重建路径的差别要记账**：云机的 `pms` 是 `importAll` 从现库生成的，本机这份是**重放云机的 `_source`** ⇒ 文档数相同但生成路径不同；要"同路径"就得在切换预演批里跑 `importAll`。
- 重建脚本形状（可复用）：`DELETE /<idx>`（⛔ **DELETE 不带 body**）→ `PUT /<idx>`，body = 云机 `_settings` 铺平后**剥掉** `index.creation_date/uuid/version*/provided_name`（⛔ 别把 `{settings:{index:…}}` 再套一层，会拼成 `index.index.*`）→ `POST /_bulk?refresh=true`。

**MinIO**：`cm-minio` 复用既有卷 `mall-minio-data`，桶 `mall` 读到 **239 个对象 / 24 MB**（商品图只有本机这一份）⇒ 复用卷这条设计成立。

**MySQL 漂移判定**：批278 重拉了一份 dump 与批276 那份**逐行比**——行数 2677=2677、**只差 `-- Dump completed on …` 一行** ⇒ 云机在 20:40~21:18 之间**没有新写**，本机副本仍最新，**无需重灌**（将来刷新用同一条判据：重拉 → 比 sha/逐行 → 只有时间戳行不同就跳过导入）。

**这条路线的两个前置（本批实测）**：Docker VM `vm.max_map_count = 262144`（ES 8 的下限，**刚好达标**）；`ollama` 本批未起 ⇒ 凡涉及向量重算的作业先起 ollama。

### 15.8 配置与凭据对账：切过去 JVM 能不能连上本机中间件（2026-10-10 批279 现测）

**① 地址面 = 零改动（这条从"推断"变读数）**：7 份 dataId 里的 `url/uris/host/port` 全是 `localhost:<同号宿主口>` ——
`jdbc:mysql://localhost:3307/mall`、`localhost:9200`、`localhost:6380`、`localhost:5673`、`localhost:27017`、`http://localhost:9000`，
外加 `ollama-base-url: http://127.0.0.1:11434` 与 `https://api.stepfun.com/v1`（云端 LLM，不在云机上）。
⇒ **停隧道 + 主档发布端口后配置一行都不用改**（这正是 §3.9 那条支点）。

**② 凭据面：全是 jasypt `ENC(...)`，主钥在本机**。四条硬事实：
- 四个服务的 pom 都有 `jasypt-spring-boot-starter`；Nacos 里 `password`/`jwt-secret-key`/`token` 全是 `ENC(...)`。
- **主钥 = `.qoder-tmp/b235/master.key`（64 B），仓外另有一份 `E:\_mall-secrets\t46-jasypt-master.key`（64 B）**（批235/236 立的规矩）。
- 🔴 **起服纪律（切到本机后照旧）**：四枚 Java（gateway/portal/admin/search）**必须**带 `JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key)`；
  `mall-ai` 与其 `jobs/*` **必须**带四枚 `MALL_AI_*`（dev 通道 `.qoder-tmp/b236/ai-env.sh`）。**缺了起不来是判据、不是环境坏**，⛔ 别补默认值。
- **解密后只比哈希（明文不落盘）**：四份 dataId 的 `spring.datasource.password` 解出来与本机 `cm-mysql` 的 `MYSQL_ROOT_PASSWORD` **同哈希**、
  `username=root`；rabbitmq 用户名/口令与本机 `mall/mall` 同、vhost `/mall` 同 ⇒ **本机中间件的启动值不需要改**（两侧库口令长度都是 4）。

**③ 一个 schema dump 带不出来的缺口（本批已补）**：云机 `mysql.user` 里有 **`ai_readonly`@`%`**（text2sql 只读账号，口令也在 `mall-admin-dev.yaml` 的 `readonly-password: ENC(...)` 里），
而 `mysqldump mall` **是库级导出、不含用户与授权** ⇒ 本机原来只有 root。已在本机建号并按云机**逐行相同**的最小授权：
`USAGE ON *.*` + `SELECT ON mall.v_ai_comment_aspect` + `SELECT ON mall.v_ai_product_overview`（**不是** `mall.*`——我第一版给宽了，已 `revoke` 纠正）。
对照：以该账号读视图 `v_ai_product_overview` → 20 行 ✓；读基表 `pms_product` → `ERROR 1142 denied` ✓；建表 → `CREATE denied` ✓。

**④ 还没核的"数据之外"项（记 🟡）**：触发器/存储过程（云机现测均为 0）、事件调度器、`lower_case_table_names`、`sql_mode` 差异 —— 本批只核了用户与授权。

### 15.9 本机 ES 五索引与云机逐项对齐（2026-10-10 批280 现测）

`ai_bench_product_vector` 由 `jobs/bench_load.py` 在本机重新生成并嵌入后补齐，**五个索引的文档数从此与云机逐项相等**：

| 索引 | 本机 docs.count | 云机 | 备注 |
|---|---|---|---|
| `pms` | 110 | 110 | 本机是重放 `_source`，非 `importAll` 同路径 |
| `ai_bench_product_vector` | **10000** | 10000 | 本批补齐；作业自报 `written 10000 / countMatches true`，墙钟 **187.64 s**（embed 176.38 + write 10.98），`56.7 doc/s`（embed）/ `910.91 doc/s`（write） |
| `ai_faq_vector` | 48 | 48 | — |
| `ai_comment_vector` | 4 | 4 | — |
| `ai_product_vector` | 20 | 20 | — |

- mapping 复核：`ik_max_word` ✓、`dense_vector` ✓、`dims` ✓；抽样向量 **1024** 维。
- ⚠️ `store.size` 两侧**必然不同**（本机 `pms` 36.7kb vs 云机 52.3kb 等）⇒ 判据只认 `docs.count`/`_count`。

🔴 **可复用招式：宿主作业要打本机 ES，而不想停隧道** —— 配置里 `mall.ai.es.base-url` 是宿主口 `9200`（`mall-ai-dev.yaml`），而
9200 归隧道（= 云机 ES），且该键**没有环境变量通道**（`ENV_KEY_SOURCE` 只管四把凭据）。做法：
① 给 `cm-es` 一次性发布一个**高位宿主口**（本批用 `19200`，override 文件放 `.qoder-tmp` 不进仓库）；
② 作业用自带的 `--es http://localhost:19200`（`bench_load.py` 有 `--es/--ollama/--model/--recreate` 等参数）。
⇒ 与隧道并存、零打断、云机 ES 一行未写。
（`bench_load` 还有 `guard_index()`：⛔ 拒写 `pms` 与 prod 四枚，只写基准索引 —— 这条纪律在跑任何"灌载"类作业前先确认。）

### 15.10 "数据之外"余项对账 + 重灌 MySQL 的必备一步（2026-10-10 批281 现测）

**结论：云机与本机在"数据之外"没有实质差异。** 三组逐项比（原文见归档 `probe/non-data-surfaces.txt`）：

| 组 | 读数 | 判定 |
|---|---|---|
| `@@` 服务器变量（17 项） | 只有 `@@version` 不同（云机 **8.0.27** / 本机 **8.0.46**，同 major）；其余 16 项逐项相同（含 `sql_mode`、`lower_case_table_names=0`、`character_set_server=utf8mb4`、`collation_server=utf8mb4_unicode_ci`、`event_scheduler=ON`、`explicit_defaults_for_timestamp=1`、`log_bin=1`、`gtid_mode=OFF`、`innodb_default_row_format=dynamic`…） | OK |
| 逐表 ENGINE / ROW_FORMAT / COLLATION（83 张） | 差异**只有排序规则的名字**：云机 `utf8_general_ci` vs 本机 `utf8mb3_general_ci` —— **同一个 collation（id 33）在 8.0.30 之后改名**；引擎与行格式 **0 处不同** | 不是差异 |
| `AUTO_INCREMENT` | `information_schema` 报值普遍"本机 = 云机 − 1"（`oms_order` 287/286、`cms_help` 20/19…），但**两侧 `SHOW CREATE TABLE` 都写 287**（dump 里也是 287）⇒ 持久计数器相同，差的只是 I_S 的**报数口径**（新版本按 `max(id)+1` 报） | 不是差异 |
| triggers / routines / events / views / users | 0 / 0 / 0 / 2 / 6 == 0 / 0 / 0 / 2 / 6 | OK |

🔴 **重灌 MySQL 的必备一步**：`mysqldump <库名>` 是**库级导出、不带 MySQL 用户与授权**（用户住在 `mysql` 系统库）⇒ 灌完 dump 后本机只有 `root`，
而 mall-ai 的 text2sql 读路径要 `ai_readonly` 读那两个视图 ⇒ **必挂**。
⇒ 重灌流程固定为：`docker volume rm commercemind_mysql-data` → 起空库 → `mysql < mall-<日期>.sql` → **`mysql < document/sql/upgrade-ai-readonly-user.sql`**（口令从 Nacos `mall-admin-dev.yaml` 的 `readonly-password: ENC(...)` 解，用 `.qoder-tmp/b235/master.key` + `EncryptHelper`；⛔ 脚本里只留 `CHANGE_ME` 单点占位）。
该脚本的授权**逐行对齐云机的最小权限**（`USAGE ON *.*` + `v_ai_comment_aspect`/`v_ai_product_overview` 两视图的 `SELECT`），实测：读视图 20 / 10 行 ✓、读基表 `pms_product` → `ERROR 1142 denied` ✓。

### 15.11 切换预演：本机全链打通（2026-10-10 批282 实跑，含复原）

**结论：停掉隧道后，本机 CommerceMind 能独立承载"网关 → 服务发现 → 服务 → Redis 会话 → MySQL"整条链，且云机时代签发的会员 token 直接可用（用户无需重新登录）。**

操作序（可照抄；内存门槛：本批开工可用物理 4.99 GB，D 档 4 件 + 2 JVM 跑得动）：

```bash
tasklist | grep -i java                       # 确认无人在跑 JVM（⛔ 别用 /fi，会假返回空）
tasklist | grep -i ssh.exe                    # 取隧道真 pid
taskkill /PID <pid> /F                        # 停隧道；然后复测八口应全释放
docker compose -f document/docker/docker-compose-commerce-mind.yml up -d mysql redis rabbitmq nacos   # 主档 = 发布同号端口
mvn -o install -pl mall-common,mall-mbg -DskipTests                                                   # §8 那条旧 jar 陷阱的预防
JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key)   mvn -o -pl mall-portal  spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"
JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key)   mvn -o -pl mall-gateway spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"
```

判据（**全经网关**，不直连服务）：

| 判据 | 期望 |
|---|---|
| 本机 Nacos 服务列表 | `GET :8848/nacos/v1/ns/service/list` → `count=2`（`mall-gateway`、`mall-portal`） |
| 白名单路由 | `GET :8201/mall-portal/home/hotProductList` → **200 + 真数据** |
| 鉴权在岗 | `GET :8201/mall-portal/cart/list` 无 token → body `{"code":401,…}` |
| **会话连续性** | 从本机 Redis 的 `Authorization:memberLogin:token:*`（云机时代签发）取一枚**会员真实存在**的 token → 带 `Authorization: Bearer` 打 `cart/list` / `returnApply/list` → `code:200` |

⚠️ 两处"看着像故障其实是正常"：
1. **`Connection refused` 栈顶是 `ZipkinHttpClientSender.postSpans`** —— 隧道停后本机没有 zipkin（9411）；追踪上报失败是良性的，要干净可在 `docker-compose-observability.yml` 补一件。
2. **`/actuator/health` 回 000/空** —— dev 档没暴露 management 端点，不是服务没起；判活看日志 `Started MallXXXApplication` + 端口 + 业务接口。

恢复（收口必做）：停 JVM（按端口反查 PID，并核 `StartTime` 在本轮内）→ `compose stop`（卷留）→ **`ssh -fN mallcloud`** → 三重复证：八口通、`curl :9200` 回 `8.12.0`、云机七件 healthy。
⛔ **本批没改口径**：`AGENTS.md §3.9` 与本文档 §5 那句"一切判据以云机库为准"要等"正式切换"的拍板再翻面；预演≠切换。

## 16. 🔴 备份能真恢复 —— 首次恢复演练（2026-10-11 00:0x 批286 现证）

§15 那句「本机是唯一数据点」到今天才有**反向证据**：此前只证过"备份跑得成"（`local-backup.sh` 五段全过），
没证过"**拿备份能灌回一个等价的库**"。本轮补上，顺带把 §15.8 那条「重灌必须补跑 `upgrade-ai-readonly-user.sql`」
**第一次放进一次真重灌里验**（此前它只是纸面纪律）。

**做法（最小必要起停：全程只起两枚 MySQL，另五件 ES/Nacos/Mongo/RabbitMQ/Redis 未起）**

| 步骤 | 命令形状 | 读数 |
|---|---|---|
| 一次性恢复库 | `docker run -d --name b286-restore-mysql --memory 768m -p 127.0.0.1:33061:3306 mysql:8.0 ...`（口令随机生成、`unset` 后不落任何文件） | 就绪 `mysqld is alive`；`docker rm -f` 后容器与匿名卷各剩 **0** |
| 灌当天 dump | `gunzip -c H:\mall-cloud-backup\daily\2026-10-10\mall-2026-10-10.sql.gz \| docker exec -i ... mysql -uroot` | **exit 0 / stderr 空 / 3 s / 83 张基表**（dump 自带 `CREATE DATABASE mall IF NOT EXISTS` + `USE mall`） |
| 逐表内容 md5 | 工装 `.qoder-tmp\b286\restore-drill.py`（现库 `cm-mysql` vs 恢复库） | **83 / 83 张相等**；总行数 **2326 = 2326**；两边同为 **MySQL 8.0.46 / utf8mb4 / utf8mb4_unicode_ci**（指纹可比的前提） |
| `ai_readonly` 那步 | 工装 `.qoder-tmp\b286\ai-readonly-drill.py`：先 `DROP USER` 造"没补这一步"的形状 | 补跑前登录 = **ERROR 1045**（账号不存在）；按 §15.8 补跑后 = **rc 0**，与现库**六条逐字相等**：`SHOW GRANTS` 三条全等、`v_ai_product_overview` **20**、`v_ai_comment_aspect` **10**、三条负向对照全 **ERROR 1142**（读 `pms_product`/`ums_member` 与 `CREATE TABLE` 均被拒 ⇒ 最小权限有牙） |
| §2 那两枚证据脏值 | 现库与恢复库都读 | `id=98 lock_stock=-24 stock=85` / `id=102 lock_stock=-8 stock=99` **两边逐字相同**；阳性对照 `lock_stock<0` 行数 **4 = 4**（只查 98/102 会漏掉另外两枚，别把它当"只有两枚脏值"） |

**三条判据纪律本轮又各咬到一次**（都记在这儿，省下个人重踩）：
1. **变异证明**：第一版那条 `UPDATE` 的子查询没带库名 ⇒ `ERROR 1046 No database selected`，刀没砍下去却显示"改后=改前"——**坏刀不算牙**。修好后 `pms_product` 指纹 `b63cdafc…` → 改成 `9e2c3b89…` → 复原 `b63cdafc…`，且**行数 38 全程不变** ⇒ 只比 `count(*)` 会漏掉这一族漂移，逐表内容 md5 才有牙；同一轮里现库指纹未动（`现库全程未动=True`）。
2. **阳性对照**：`docker exec` 漏 `-i` 时 mysql 读不到 stdin ⇒ **`rc=0` + 空输出**，看着像"查询通过"。补一条 `select 1` 必须回 `1` 的传输层自测才敢用那六条。
3. **零值不证明**：`WHERE sku_id IN (98,102)` 那版两边都回空还"逐字相等=True"——列名猜错（真名是 `id`）。**两边同错的空匹配不是证据**，改完必须配"非零行数"那条对照。

**还没做的（仍归用户，见队列 `next_run_hint` ①⑤）**：备份**与主库同机**（`H:` 是这块盘的另一个分区，不是另一台机）；`daily/` 目前只有 2026-10-10 一天；定时的"每天一次 + 收口顺手跑"没挂；异机第二副本没做。⇒ 现在能说的是"**这份备份能恢复出一个与现库逐表等价的库**"，还不敢说"**数据丢不了**"。

> 🔴 **2026-10-11 批301 更新（本链第 9 行 E1）**：**第二份副本已落 `F:\commercemind备份\2026-10-11\`**，
> 且已按「灌的是 **F: 那份**」做过恢复演练：**逐表内容 md5 83/83 相等、总行数 2326 = 2326、两边 MySQL 8.0.46**
> （比法照批286，⛔ 不用 `CHECKSUM TABLE`；一次性库 `docker rm -f` 收尾）。两副本**逐文件 sha256 逐字相等**（6 文件）。
> ⚠️ **但这仍然是"同机的第二个分区"，不是异机/异地** ⇒ 抗的是单点文件损坏/误删，⛔ 挡不住整机故障；
> 「定时每天一次」也**仍未挂**（批287 那条已按用户令删除）。⇒ 结论只推进到「**两份都在、且都能恢复**」，
> 「数据丢不了」这句**仍然不下**。读数见 `docs/testing.md` §106、`logs/2026-10-11-批301-*.md`。

## 17. 每日备份任务已挂上（2026-10-11 00:2x 批287）+ 挂之前抓到的两处判据缺陷

§16 证了"这份备份能恢复"，本节把**每天跑一次**这件事落地；挂之前先让脚本在真状态下跑，抓出两处会静默产出**空备份**的洞。

### 17.1 两处缺陷（都现证了"改前红 / 改后绿"）

| # | 形状 | 根因 | 改法与读数 |
|---|---|---|---|
| 1 | **七件没起着时脚本打"成功 1 段 / 失败 0 段"并 `exit 0`** | 五段各自 `if running …` 软跳过，`skip` 根本没人计数 ⇒ 定时任务跑在停着的栈上 = **一份看着像成功的空备份** | 加 `skip` 计数 + 汇总打印 + **有跳过就 `exit 2`**；同一形状下对照：**改前 `exit=0` / 改后 `exit=2`**（今日 `backup.log` 里那行 `ok=1 fail=0 skip=4` 就是这一档） |
| 2 | **`tar czf -` 里那个 `-` 被 MSYS 换成盘符路径** | Git Bash 的路径转换（本仓 `AGENTS.md §8` 同族那条 `/x` 陷阱的另一个方向）；报错又被 `2>/dev/null` 吞掉 ⇒ minio 段 **0 B 却打 [OK]**（它只数对象不看字节）、nacos 段 0 B | 脚本顶部 `export MSYS_NO_PATHCONV=1` + `MSYS2_ARG_CONV_EXCL='*'`；再加一条 **`need_size <段> <文件> <下限B>`** 字节判据（mysql≥20 KB / nacos≥1 KB / mongo≥100 B / minio≥1 MB / es≥100 B 且行数=5）。A/B 对照：不加前缀 `0 B` + `tar: D\/: Cannot open`；加前缀 **20,063,066 B / 2,915 B（dataId=7）**，与 §15 那次批284 的读数**逐字相同** |
| 3 | （顺手）ES mapping 件同一天跑两次会**叠成双份** | 那段用 `>>` 追加且从不清空 ⇒ 2,233 B 变 4,466 B | 循环前 `: > "$DEST/es-mappings-$D.json"`；复跑回到 **2,233 B** |

字节判据本身也做了变异：把 minio 下限临时抬到 30,000,000 B ⇒ 输出 `[!!] minio 产物只有 20063066 B`、汇总 `fail=1`、`exit=1`；改回 1,000,000 后 `sha256` 与改前**全等**（`081f2d81…`），复跑 `ok=5 fail=0 skip=0 exit=0`。

### 17.2 挂上去的东西

- 计划任务 **`MallDev-LocalBackup`**：每天 **12:30** 执行 `document/sh/local-backup-task.bat`（**纯 ASCII** 包装件，259 B、0 个非 ASCII 字节、CRLF；中文进 `.bat` 会踩 GBK）。
- 建法（⚠️ `/tn /sc /f` 这些 `/` 开头的参数**必须**配 `MSYS_NO_PATHCONV=1`，否则被换成盘符路径）：
  `MSYS_NO_PATHCONV=1 schtasks /create /tn MallDev-LocalBackup /tr "E:\java-agent\mall-dev\document\sh\local-backup-task.bat" /sc daily /st 12:30 /f`
- **端到端证过它真能跑**（不是只看 create 的退出码）：`schtasks /run /tn MallDev-LocalBackup` ⇒ `backup.log` 增加一行 `ok=5 fail=0 skip=0`，回读 `上次运行时间=2026/10/11 0:26:14`、**`上次结果=0`**、`计划任务状态=已启用`、`下次运行时间=2026/10/11 12:30:00`。
- 一条可发现的账：`H:\mall-cloud-backup\daily\backup.log` 每次跑追加一行 `时间 ok/fail/skip 目录` ⇒ 定时任务的 stdout 没人看，没有这行日志就只能靠"目录里有没有文件"猜（而"有文件"在旧脚本下还可能是一段都没有）。
- ⚠️ **两个仍然成立的限制**：① 该任务是 **只使用交互方式**（`登录状态: 只使用交互方式`）⇒ 12:30 你没登录就不会跑；② 跑的时候**七件得在起着**，否则会 `exit 2` 并在日志里留 `skip=N`（这正是改动 1 的目的：**让"没备份成"看得见**）。要改成"到点自己起服务再备"需要先破"手动档"那条令 ⇒ 归用户拍。
- 撤销（可逆）：`MSYS_NO_PATHCONV=1 schtasks /delete /tn MallDev-LocalBackup /f`；改钟点：`schtasks /change /tn MallDev-LocalBackup /st 21:30`。

### 17.3 ⚠️ 本节那条计划任务**已按用户令删除**（2026-10-11 01:4x）

用户 01:3x 反问「你为什么要每日备份啊，数据不是已经从云服务器拉取到本机了吗」⇒ 这条自动化**不是他要的东西**，
当场撤掉：`MSYS_NO_PATHCONV=1 schtasks /delete /tn MallDev-LocalBackup /f`，回读 `/query /tn MallDev-LocalBackup`
现报 **「错误: 系统找不到指定的文件」**（`document/sh/local-backup-task.bat` 也删了，未再提交）。

留下的与撤掉的要分清：**17.1 那三处脚本缺陷的修复保留**（手工跑同样会踩，且 `backup.log` 那一行现在能查），
**计划任务与"每天一次"这个节奏归零** ⇒ 备份回到 `AGENTS.md §3.9` 那句「收口顺手跑一次」的人工纪律。
⛔ 后续 agent 不要再自行挂回去；要挂需要用户明说（17.2 的建法与两条限制原样留着，随时可用）。

---

## 18. CommerceMind 起第 8 件 `cm-zipkin` + 12 处发布口收进回环（2026-10-11 批302 · 链上第 10 行 = E6 + E3）

**背景**：`docker-compose-commerce-mind.yml` 原先 7 件、**11 处宿主发布口全部隐式绑 `0.0.0.0`**（`"9200:9200"` 这种写法）。而 `mall-gateway`（`pom.xml:24-25`）与 `mall-portal`（`pom.xml:27-28`）都引了 `zipkin-reporter-brave`、两处 `application.yml` 都写了 `management.zipkin.tracing.endpoint: http://localhost:9411/api/v2/spans` + `sampling.probability: 1.0`（gateway:126-130 / portal:64-69）⇒ **没有 zipkin 时这两个服务声明了的 span 一直在静默丢弃**。

**18.1 第 8 件 `cm-zipkin`（E6）**

```yaml
  zipkin:
    image: openzipkin/zipkin:3
    container_name: cm-zipkin
    mem_limit: 640m
    restart: "no"            # 照手动档，⛔ 不写回 unless-stopped
    environment:
      TZ: Asia/Shanghai
      JAVA_OPTS: -Xms192m -Xmx320m -XX:MaxMetaspaceSize=112m -XX:+UseSerialGC
    networks: [commercemind]
    ports:
      - "127.0.0.1:9411:9411"   # 宿主口与两处 yml 的 endpoint 同号 ⇒ 配置文件一行未改
    healthcheck:
      test: ["CMD", "sh", "-c", "wget -q -O /dev/null http://localhost:9411/api/v2/services || exit 1"]
```
存储用镜像默认 `memory`（不落盘）⇒ 容器重建即清空，dev 可接受（要留档的是 `logs/java/` 不是 span）。

**18.2 旧手搓容器 `zipkin` 的去隐患**：本机原有一枚**不带 compose 标签**的 `zipkin`（2026-09-20 `docker run --name zipkin -p 9411:9411 openzipkin/zipkin`，网络 `bridge`、`restart: unless-stopped`）⇒ 引擎一重启就会自起、抢 `0.0.0.0:9411`、把 `restart:"no"` 的 `cm-zipkin` 挤掉。已 `docker update --restart=no zipkin`（**可逆**：`docker update --restart=unless-stopped zipkin` 一步还原；**未删除**）。彻底清理 `docker rm zipkin` **留用户**（删除不可逆）。

**18.3 12 处发布口收进回环（E3）**：11 处既有口逐行加 `127.0.0.1:` 前缀（**端口号一位没改**）+ zipkin 的 9411 = 12。静态 `docker compose config` 现读 **`host_ip: 127.0.0.1` 计数 = 12**；运行态 `docker inspect … .HostConfig.PortBindings` **11/12 已 `HostIp=127.0.0.1`**（redis 6380 / nacos 8848+9848+8850 / rabbitmq 5673+15673 / es 9200 / mongo 27017 / minio 9000+9001 / zipkin 9411），**剩 1 处 = `cm-mysql` 的 3307**（用户持有那枚**未重建** ⇒ 仍 `0.0.0.0`，重建归用户）。

**18.4 「非回环不可达」证法（阳性对照必配）**：本机 LAN IP `192.168.1.13` ——
```bash
python -c "import socket;[print(h,p,socket.socket().connect_ex((h,p))) for h,p in (('127.0.0.1',9411),('192.168.1.13',9411),('192.168.1.13',3307))]"
# 127.0.0.1:9411 -> 0(通)  |  192.168.1.13:9411 -> 拒  |  192.168.1.13:3307 -> 0(通，因 cm-mysql 仍未回环)
```
即：回环化的口从**非回环地址连不上**（阳性对照：同口从回环连得上）；仍未回环的 `3307` 从 LAN 可连 —— 这条对照正是 E3 要消掉的面。

**18.5 真 trace 落数（E6 门槛）**：起 `cm-nacos` + `cm-redis` + `mall-gateway` JVM（`-Xmx512m`，带 `JASYPT_ENCRYPTOR_PASSWORD`，`Started … in 10.818 s`），打两条网关路由（下游未起 ⇒ 503）：
```bash
curl -s http://127.0.0.1:9411/api/v2/services        # -> ["mall-gateway"]
curl -s "http://127.0.0.1:9411/api/v2/traces?limit=3"  # -> 两条 trace（traceId 6acb3b07…a58 / 6acb3b07…351）
```
⇒ **来自本栈进程内的真 span 已入库、查得回**，非合成 span。🔴 **覆盖面按实报**：reporter **只在 2/4 模块声明**（gateway/portal 有，admin/search 无）；本批**实跑 1/2**（只起了 gateway）—— 云机那句「2/4」在**声明口径**上仍成立，别把它当实跑现值。

**18.6 该 compose 由用户持有、未提交**：`document/docker/docker-compose-commerce-mind.yml` 常年 ` M`（含用户自己加的 7 处 `restart: "no"`）⇒ agent **不代提交**、**不覆盖用户的改动**；批302 的改动以 patch 形式交付（以现状字节备份 `.qoder-tmp/b302/compose-before.yml` 为基线，sha256 逐字相等）。用户重建 `cm-mysql` 那条命令：`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d --force-recreate mysql`（卷不退；随后 `netstat -ano | findstr :3307` 源地址应为 `127.0.0.1`）。
