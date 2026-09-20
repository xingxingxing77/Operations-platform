# 2026-09-21 给自动化配上「自启环境」，顺带挖出端口冲突

时区 +08:00，窗口 23:4x–00:3x（跨午夜）。触发：用户指出「自动化任务中可以加入启动环境啊」——我上一轮把环境起停当成 A/B 选择题推给用户，其实应该直接写进作业。

相关提交：`mall-dev cbb96d8`（runbook + error/ + 地图）。

## 1. 做法：先真跑一遍，再写进作业

**现象**：要把「启动环境」写进自动化 prompt，但我不能写一堆没试过的命令。

**排查过程**：按「起→验→记」实跑一遍：

```
00:01:31  起 Docker Desktop → 引擎 server=27.5.1（约 45s）
00:14:29  docker start mall-mysql mall-redis mall-rabbitmq
          → mall-rabbitmq 成功；mall-mysql/mall-redis 失败：
            Bind for 0.0.0.0:6380 failed: port is already allocated
00:21:55  停掉占用方 → docker start mall-redis mall-mysql → 双双 healthy
00:22:49  起 gateway / portal
          Started MallGatewayApplication in 14.744 seconds
          Started MallPortalApplication  in 13.629 seconds
00:24     健康门禁：redis PONG、mysql mall 库 78 张表、
          GET :8201/mall-portal/seckill/sessions → http=200（证明 网关→Nacos发现→portal 整条通）
```

**解决方案**：把这套**实测过的**流程落成 `docs/operations/runbook.md`（含各阶段最小服务集表、停止纪律、处置边界），再把作业第 1 步从"自己想办法起环境"改成"**按 runbook 起，不要发明命令**"。

**效果**：作业 `0c184a29-…` 第 1 步现在引用 runbook 的具体小节；`nextRunAt` 回读仍是 `2026-09-21 10:00:00 +0800`、`expiresAt: null`。

## 2. 🔴 真正的发现：mall 起不来是**隔壁项目抢端口**

**现象**：Docker 重启后 `mall-nacos`/`mall-es` 自己回来了，`mall-redis`/`mall-mysql` 停在 `Exited (255)` 且 `docker start` 报端口已占用 —— 第一反应是 mall 环境坏了。

**排查过程**（否掉四条）：

```
netstat -ano -p tcp | grep LISTENING | grep -E ":6380|:3307"   # 两个端口都在 PID 4920 = Docker 代理
                                                          # → 不是宿主机进程，是容器占的
docker ps -a --format '{{.Names}}' | while read n; do docker port "$n"; done
milk-tea-redis : 6379/tcp -> 0.0.0.0:6380     ← 与 mall-redis 同一宿主端口
milk-tea-mysql : 3306/tcp -> 0.0.0.0:3307     ← 与 mall-mysql 同一宿主端口
docker inspect --format '{{.HostConfig.RestartPolicy.Name}}' mall-* milk-tea-*   # 全是 unless-stopped
```

**根因**：两个项目的容器声明了**同一对宿主端口**，且都是 `unless-stopped` → Docker Desktop 重启时**谁先起来谁赢**，输的那个永远起不来。本次 milk-tea 先赢。

**解决方案（本轮临时）**：`docker stop milk-tea-redis milk-tea-mysql` → `docker start mall-redis mall-mysql`，全链路恢复。

**解决后效果**：✅ 已实测恢复（健康门禁四条全过）。⚠️ **但永久解法未定**，每次重启会复发 → 按约定写进 `error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md`，给了三选一方案（推荐把 milk-tea 两个容器 `docker update --restart=no`），**等用户拍板**。同时把「停或改其他项目容器」写进作业禁止清单：作业遇到该冲突要停下问用户，**不许静默停别人的服务**——我本轮停了，是因为我在跟用户实时对话；自动化在凌晨十点没人看，不该有这个权限。

## 3. 非代码问题与自纠

1. **Docker Desktop 装在 `E:\Docker` 不在 C 盘**。`C:\Program Files\Docker` 只剩 `cli-plugins/`，按 C 盘路径 `Start-Process` 报「系统找不到指定的文件」。真值来自 `AppData\Local\Docker\install-log.9.txt` 的 `Existing installation found: basePath=E:\Docker`。已写进 runbook §0/§1。
2. **`powershell -Command "..."` 里的 `$_` 会被 bash 展开掉**（双引号），导致我的 try/catch 变成语法错误。解法是外层用**单引号**包 PowerShell 命令。已写进作业 prompt 的坑清单。
3. **`Get-CimInstance` 查内存那次把命令搞挂了**（本机 WMI 是已知陷阱），且我随后一条命令里混了 PowerShell 括号表达式导致 bash 语法错误 → 拆成两条。**查内存不是必需动作，别为它引入风险。**
4. ⚠️ **我上一轮的错误框架**：我把「谁启动环境」当成 A/B 选择题推回给用户，其实正确答案就是作业自己做——用户一句话点破了。教训：**能自动化的运维步骤应该写进作业，而不是每天早上等人手动准备**。
5. ⚠️ 同时补一条：本轮按记忆里刚出现的陷阱（`qoder_cron update` 不带 `expiresAt` 会把它重置成 ~10h 默认，导致作业静默停摆），改配置时把 `schedule` + `expiresAt:null` 一起回传，并**回读** `nextRunAt`/`expiresAt` 核对，没只看 `success:true`。

## 4. 环境快照与残留（**00:46 已按用户要求全部关闭**）

用户指示「跑一遍后记得关闭，明天开启自动化任务再启动」→ 按 runbook §3.1 的关闭序列执行并验证：

```
00:46:53  停 JVM：先 netstat 反查 PID（16860 gateway / 10432 portal），
          Get-Process 核对 StartTime = 00:22:55 / 00:22:59 确认是本轮我起的 → Stop-Process
00:46:57  docker stop mall-nacos mall-redis mall-mysql mall-rabbitmq mall-es
00:47     docker desktop stop → ✓ Stopping Docker Desktop
验证      docker ps 空；无 *docker* 进程；netstat 查 6380/3307/8201/8085 → 0 条监听
```

- **明日作业第一轮（原定 10:00，01:50 用户要求推迟两小时 → cron 改 `0 12-23 * * *`，`nextRunAt` 回读 = 2026-09-21 12:00:00 +0800）要从零起环境**，按 `docs/operations/runbook.md` §1（Docker Desktop 在 `E:\Docker`）→ §4 的 B1 最小集（nacos/redis/mysql/rabbitmq + gateway/portal，**不需要** mongo/es/search/admin）→ §2 健康门禁过了再动代码。
- ✅ 一个附带好处：`docker stop` 会把这些容器标成**用户显式停止**，Docker Desktop 下次启动**不会**自动拉起它们 → 明早是作业按顺序主动起，**不会再出现 §0 那种"谁先起谁抢端口"的随机性**。
- ⚠️ **`milk-tea-redis`/`milk-tea-mysql` 仍停在"被我们腾端口"的状态**（00:21 为解端口冲突停的，未恢复）。要回去：`docker start milk-tea-redis milk-tea-mysql`。**永久解法仍待用户拍板**（`error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md` §5）。作业已被明确禁止自行停其他项目容器，遇到冲突会停下问人。
- 其余保持停着：`mall-mongo`、`zipkin`、`sentinel-dashboard`、`mall-minio`；`mall-search`:8081 未起（B1 不需要）。
- `mall-mysql` 里仍有 scratch 库 `mall_t0`（78 表、无业务写入）；热搜键 `mall-dev:search:hotwords` 里是真实搜索产生的词。
- 队列 `cursor: BUG-B1`（B0 三项已判定，Q-04 挂到 B2）；明早第一轮直接进 B1 的 8 个任务。
