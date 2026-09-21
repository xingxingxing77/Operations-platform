# 运行手册（起停顺序、健康门禁、内存预算、环境复发故障）

> 状态：**全部命令于 2026-09-21 00:14–00:24 实测跑通**（不是抄来的清单）。自动化作业「mall-dev 阶段执行器」的第 1 步按本文件启动环境。
> 底稿来自 `plan/2026-09-19-运行基线与环境处置.md`，本文件是它的入库版并补了端口冲突这条复发故障。

## 0. 🔴 本机已知复发故障：mall 与 milk-tea 抢同一对宿主端口

2026-09-20 深夜 mall 全栈「莫名起不来」的真因，实测如下：

| 容器 | 归属 | 宿主端口 |
|---|---|---|
| `mall-redis` | 本项目 | **6380** → 6379 |
| `milk-tea-redis` | 另一个项目 | **6380** → 6379 ← 冲突 |
| `mall-mysql` | 本项目 | **3307** → 3306 |
| `milk-tea-mysql` | 另一个项目 | **3307** → 3306 ← 冲突 |
| `mall-nacos` | 本项目 | **8848 / 9848 / 8850** |
| `milk-tea-nacos` | 另一个项目 | **8848 / 9848 / 8850**(← `8080->8850`) ← 🔴 **三对全冲突（2026-09-21 12:0x 实测新增）** |

⚠️ **冲突面是 3 台不是 2 台**：上表 nacos 那两行是 12:0x 第二次复发时实测补进来的（`docker start mall-nacos` → `Bind for 0.0.0.0:8850 failed: port is already allocated`）。第一次记录时 `mall-nacos` 恰好抢赢了，所以只看到 redis/mysql 两对。**只解 6380/3307 仍然起不来** —— nacos 是 gateway/portal 服务发现的第一依赖。取证与三方案修正见 `error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md` §6。

**发作机理**：这些容器 restart policy 都是 `unless-stopped`。Docker Desktop 一重启，**谁先起来谁占住端口**，另一个 `docker start` 直接失败：

```
Error response from daemon: driver failed programming external connectivity on endpoint mall-redis:
Bind for 0.0.0.0:6380 failed: port is already allocated
Error: failed to start containers: mall-mysql, mall-redis
```

`milk-tea-*` 先抢到，于是 `mall-redis`/`mall-mysql` 双双停在 `Exited (255)`，**看起来像 mall 自己坏了，其实是端口被隔壁项目占了**。

**处置（本轮实测有效）**：

```bash
docker stop milk-tea-redis milk-tea-mysql      # 只是停，不动数据；要回去时 docker start 即可
docker start mall-redis mall-mysql
```

⚠️ **这是跨项目动作**：停的是另一个项目的容器。自动化作业在未经用户长期授权前，**遇到该冲突要把情况写进 `error/` 并停下问用户**，不许静默停掉别人的服务（详见 §5）。永久解法（任选其一，需用户拍板）：把 milk-tea 两个容器改宿主端口 / 把它们的 restart policy 改成 `no` / 把 mall 的 6380、3307 换掉（代价最大，Nacos 与各 yml 里都写死了）。

## 1. 启动顺序（实测于 00:14–00:24）

```bash
# ① Docker Desktop（安装在 E 盘，不是 C 盘！）
powershell -NoProfile -Command 'Start-Process -FilePath "E:\Docker\Docker Desktop.exe"'
#    等引擎就绪：轮询下面这条直到返回版本号（本次约 45s）
docker version --format 'server={{.Server.Version}}'      # → server=27.5.1

# ② 容器（只起本阶段需要的，见 §4 的最小集）
docker start mall-nacos mall-redis mall-mysql mall-rabbitmq mall-es
#    健康判据：docker ps 里全部 (healthy)

# ③ JVM（模块目录内跑，端口 8201/8085/8081 分别对应 gateway/portal/search）
cd E:\java-agent\mall-dev
mvn -o -pl mall-gateway spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"
mvn -o -pl mall-portal  spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"
mvn -o -pl mall-search  spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"
```

**实测耗时**：gateway `Started MallGatewayApplication in 14.744 seconds`、portal `in 13.629 seconds`；三个 JVM 可并行起（互不依赖，只依赖 nacos/容器已在跑）。

## 2. 健康门禁（起完必须过，否则别开始改代码）

```bash
docker exec mall-redis redis-cli -p 6379 ping                                  # 期望 PONG
docker exec mall-mysql sh -c 'mysql -uroot -p1234 -N -e "select count(*) from information_schema.tables where table_schema=\"mall\""'   # 期望 78
export MSYS_NO_PATHCONV=1
curl -s -m 15 -o /dev/null -w 'http=%{http_code}\n' localhost:8201/mall-portal/seckill/sessions   # 期望 200（证明 网关→Nacos 发现→portal 整条通）
curl -s -m 15 -o /dev/null -w 'http=%{http_code}\n' localhost:8201/mall-search/esProduct/search/hotwords?size=3                          # 仅起了 search 时；期望 200
```

⚠️ `MSYS_NO_PATHCONV=1` **只能内联给 curl 用**，与 `mvn` 同条命令会让 java 拿不到 classpath（报「找不到主类 Launcher」，看着像 OOM 但不是）。

## 3. 停止纪律与关闭序列

### 3.1 一轮跑完的关闭序列（2026-09-21 00:46 实测，`✓ Stopping Docker Desktop`、0 残留进程、端口全释放）

```bash
# ① 停 JVM（先按端口反查 PID，确认是自己起的）
netstat -ano -p tcp | grep LISTENING | grep -E ":8201|:8085|:8081"      # 取 PID
powershell -NoProfile -Command 'Get-Process -Id <PID> | Select Id,ProcessName,StartTime'   # 核对确实是本轮起的 java
powershell -NoProfile -Command 'Stop-Process -Id <PID...> -Force'

# ② 停容器（只停本轮为任务起的，按 runbook §4 的最小集）
docker stop mall-nacos mall-redis mall-mysql mall-rabbitmq mall-es

# ③ 干净停 Docker Desktop（不要用 taskkill 杀 Electron，会留脏 VM）
docker desktop stop

# ④ 验证：端口全释放、无 docker 进程
netstat -ano -p tcp | grep -cE ":6380|:3307|:8201|:8085"     # 期望 0
```

`docker stop` 的容器数据在 volume 里，`docker start` 即回；但注意 **`docker stop` 会把 `unless-stopped` 标记为"用户显式停止"**，下次 Docker Desktop 启动**不会**自动拉起它们 —— 这正是让第二天环境可重现的关键（否则又会撞上 §0 的抢端口）。

### 3.2 纪律

- 🔴 **只停自己起的进程**。停任何 JVM 前先 `netstat -ano -p tcp | grep LISTENING | grep :<端口>` 反查 PID，再确认该 PID 的 `StartTime` 在自己这轮之内 —— 直接按记忆里的 PID 杀会误杀（本机已因此把网关杀过一次）。
- `TaskStop` / 终止 `mvn spring-boot:run`、`npm run dev:h5` 的**包装器不会杀掉 java / node 子进程**，端口仍被占；要停必须按端口反查 PID 后 `Stop-Process`。
- ⚠️ **杀掉别的会话起的 JVM 会通过「后台任务失败」通知把那个冷会话唤醒**，它会带着过期认知回来改共享文件（`plan/automation-queue.md` 已发生过一次）。
- 收尾要在日志里写明**留了什么在跑、PID 多少、怎么重启**；全停就明确写「环境已全停，下一轮按 §1 从零起」。
- **隔壁项目的容器**（`milk-tea-*` 等）：若因 §0 抢端口被停，要么恢复原状、要么在日志与 `error/` 里写清"停在什么状态、谁该负责恢复"，不要默默留着。

## 4. 各阶段的最小服务集（16GB 硬约束，别多开）

| 阶段 | 容器 | JVM | 明确不用开 |
|---|---|---|---|
| BUG-B1 越权与资损（订单/购物车/会员/券） | nacos, redis, mysql, **rabbitmq**（T-03 延时取消要真实 MQ）, **mongo**（T-07 浏览记录是 `@Document`，见 `MemberReadHistory.java:10`） | gateway, portal | es, search, admin |
| BUG-B2 鉴权与凭据 | nacos, redis, mysql | gateway, portal, **admin**(判 Q-04 绑定地址时才起) | 其余 |
| BUG-B3 秒杀一致性 | nacos, redis, mysql, rabbitmq | gateway, portal | es, search, mongo |
| BUG-B4 健壮性 | nacos, redis, mysql, rabbitmq | gateway, portal, admin | es, search |
| BUG-B5 搜索与热搜 | nacos, redis, mysql, **es** | gateway, search | rabbitmq, mongo, admin |
| BUG-B6 日志与观测 | nacos, redis, mysql | gateway, portal | 其余 |
| Q5 集成测试 | **只需 Docker 引擎**（Testcontainers 自起容器） | 无（测试自己起上下文） | 业务 JVM 与 6 个业务容器都可停 |

- `mall-mongo`、`zipkin`、`sentinel-dashboard`、`mall-minio` **默认不起**（mongo 目前没有任何阶段需要它）。
- 全开（6 容器 + 3 JVM）实测吃掉约 2.6GB（容器侧）+ 3×512MB 堆，留给 Docker Desktop/IDE/浏览器的余量很小 → **宁少勿多**。

## 5. 自动化作业的处置边界

作业第 1 步遇到以下情况**要停下并写进 `error/`，不要自行扩大动作范围**：

1. mall 端口被**非本项目**容器占用（§0）→ 记录占用者名字与端口，问用户；
2. Docker Desktop 起不来 / 引擎轮询超时 → 记录 `docker version` 原始报错；
3. 健康门禁任一条不过 → 记录命令与输出，不要"绕过验证继续改代码"。

## 6. 相关

- 决策：`docs/decisions.md` D27（热搜 IP 口径）、D28（搜索双源）、D29（高亮可辨性用颜色）
- 测试门禁与镜像 tag 约束：`docs/testing.md`
- 配置生效链与 Nacos 发布纪律：`docs/architecture.md`
- 未解决问题登记：`error/README.md`
