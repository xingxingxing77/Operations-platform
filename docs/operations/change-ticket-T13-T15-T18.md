# 变更单：`T-13` 端口暴露面 / `T-15` JWT 密钥轮换 / `T-18` 秒杀取消队列 DLX（纸面三件套之②）

> 用途：这三件早已**移交用户与运维**（不是代码问题就是越界动作），本文件把「谁、按什么顺序、跑哪些命令、怎么判断成功、出事退到哪」写清，**执行归用户/运维，我方不代跑**。
> 取证轮 = 批13（A 档零服务，2026-09-23 17:0x）。每条「现状」都注了本仓出处；⚪ 标的是**没在本轮复跑**的历史读数。

## A. `T-13` 后台/服务端口暴露面

**口径（用户 09-21 已定，不许换方案）**：❌ 不采纳「主机防火墙只放网关端口」，✅ **各服务自己加鉴权**（零信任：网络边界不算鉴权）。
所以这张单子的目标**不是**改防火墙，是把「直连服务端口=裸接口」这条补齐。

| 步 | 动作 | 判据（成功长什么样） | 回退点 |
|---|---|---|---|
| 1 | 先列敞着的面：逐服务 `netstat -ano \| findstr LISTENING` 对照 `docs/architecture.md` 端口表（admin 8080 / portal 8085 / search 8081 / gateway 8201） | 得到一份「端口 → 进程 → 是否绑 `0.0.0.0`」清单 | 只读，无需回退 |
| 2 | 复现敞着：经 LAN 地址打 `GET http://<lan>:8080/actuator/health`（不带 token） | ⚪ 09-21 实测是 `200` 且无需 token（本轮没复跑）⇒ 若仍 `200` 说明敞着 | 只读 |
| 3 | **actuator 收敛**：暴露清单只留 `health,info`（`management.endpoints.web.exposure.include`），`env`/`beans`/`configprops`/`loggers` 一律不外露（临时提日志级别改用 `POST /actuator/loggers/...` 的替代方案：走运维 SSH + 重启，或专配内部端口） | 步 2 那条从 `200` 变 `404`；`health` 仍可访问 | 改回原 `include` 值并重启该服务 |
| 4 | **search 写侧内部凭据**：`mall.internal.token` 发布进 `mall-search-dev.yaml` —— 🔴 该 dataId 的授权**刚由用户 15:5x 批准**（D22 第 8 组），执行姿势按 `docs/decisions.md` D22 四条硬条件（一次一个 dataId、发前 diff 进 `logs/`、纯 ASCII 无注释、判据看服务端 `Refresh keys changed` + 容器内 dataId 文件，**不许用 v1 `GET /cs/configs` 读回**；可回退物 = 本机快照 + md5）。**这一条是批20** | 不带 `X-Mall-Internal-Token` 打 `POST :8081/esProduct/importAll` ⇒ 拒；带上 ⇒ 通；`tasklist` 起服务时不带 env 也能起来（值来自 Nacos） | 重发快照即回退（版本号拿不到是这台 Nacos 的既成事实，见 D22 末） |
| 5 | admin 侧 `/internal/**` 守卫补齐（OPS-1②：`docs/decisions.md` D41 `:320` 记着「逐服务的账没全清」；admin 目前没有内部接口 ⇒ 要么显式声明「无内部接口」并加一条断言，要么加守卫） | 有一条在网的 IT 断住「未带内部凭据打 admin 的 `/internal/**` 拿不到 2xx」 | 代码改动，单文件可 revert |

**风险**：步 3/5 会让「靠直连端口跑的旧脚本/旧判据」失效 ⇒ 改前先 `grep -rn ":808[05]/" docs/ plan/` 看有多少文档命令依赖直连，**同批把文档翻面**（否则下一批会把这些读成回归）。

## B. `T-15` sa-token JWT 密钥轮换

**先纠正一句旧口径**：`T-15` 的危害**低于原判** —— 明文常量确实是后台 HS256 的签名密钥（本地算出的签名与服务端签发字节级一致），但离线新签 `loginId=1`、篡改 `loginId=999` 重签、去掉 `rnStr` 三种做法**全部 `code:401`**（B2 轮实测）。
🔴 而且 `StpLogicJwtForSimple` 下**签名根本不参与登录判定**（`docs/backend/auth-satoken.md:43`，token 串实质是 Redis 会话键）⇒ **换密钥 ≠ 踢人；踢人靠清会话**。这条已由 `docs/decisions.md` **D46** 定成「维持 Simple、不切 JWT 模式」。

| 步 | 动作 | 判据 | 回退点 |
|---|---|---|---|
| 1 | 生成强随机值，**只在内存里**：`secrets.token_hex(48)`（96 字符纯 ASCII）；🔴 不落文件、不进对话、不进提交信息，只留一个**指纹**（前 12 位）供三处交叉核对 | 三个 dataId 里的键值前 12 位一致 = 记录的指纹 | 无需（没落地） |
| 2 | 发布 `mall-{gateway,admin,portal}-dev.yaml` 的 `sa-token.jwt-secret-key`（D22 四条硬条件同上） | 三个服务日志同时刻出现 `Refresh keys changed: [sa-token.jwt-secret-key]`；容器内 `/home/nacos/data/tenant-config-data/public/DEFAULT_GROUP/<dataId>` 字节数/md5 与发布前比对 | 重发本机快照（记录改前 md5） |
| 3 | **重启两侧服务**（🔴 拦截器是**构造期**取值、不是 `@RefreshScope` ⇒ 光发布不重启等于没换） | 新登录可用；经网关四种走法全 `code:200` | 起回旧构建 |
| 4 | **清会话**：`redis-cli -p 6380 --scan --pattern 'Authorization:*'` 逐个删（键形如 `Authorization:memberLogin:token:<jwt>`、`Authorization:login:token:<jwt>`，⚠️ **没有 `satoken` 前缀**） | 清后四条走法全 `HTTP 200 + body code:401`「暂未登录或token已经过期」；重新登录又 `200`。⚪ 09-21 那轮清了 52 个键 | **不可回退**（会话丢了，用户要重登）⇒ 这一步必须放在低峰窗口 |
| 5 | 仓库面核对：`grep -rn "sa-secret-key123" --include=*.yml --include=*.java .` 必须**零命中**（已外置成 `${SA_TOKEN_JWT_SECRET}` 无默认值） | 零命中；且离线 `mvn spring-boot:run`（不配 Nacos）会启动失败 = 刻意的 fail-loud | 见 D38 代价段：这是有意的，别加默认值「方便」回去 |


#### ✅ 批63 实测读数（2026-09-28 18:3x~18:4x，dev 演练，第 1~3+5 步做完并逐字复原，第 4 步未做）
- 实例身份（运行时级三时刻）：发 1 portal PID 21028 @18:32:16 / gateway PID 34928 @18:32:16；发 2（绑新密钥）portal PID 26176 @18:35:32 / gateway PID 28768 @18:35:30；发 3（复原后）portal PID 29516 @18:36:58 / gateway PID 11960 @18:36:56。每枚启动 14~16 s。
- 步骤 1（内存生成）：`openssl rand -hex 48` ⇒ 96 字符纯 ASCII，指纹前 6 位 `0e2fe0`，**全值不落文件、不进对话、不进提交信息**。
- 步骤 2（发布三个 dataId）：三枚 `jwt-secret-key:` 行**改前 md5 全等 = 8cdf0b7feed0** ⇒ D38 那句"三处交叉核对同一指纹"在 09-28 复证成立；发布后**等 16 秒**再回读，三份 `cmp` 逐字 == 新内容（🔴 这条等待是批62 学到的纪律：回执 `true` 之后紧接的 GET 会读到旧值）。
- 步骤 3（重启才生效）+ 本单原来那句"光发布不重启等于没换"现在有读数：换新密钥**未重启**时旧 token 打 `GET :8201/mall-portal/cart/list` = `code:200`；**重启后仍旧 token = `code:200`**、新登录 `code:200`、新 token `code:200`。
- 🔴 **本批最重要的一条**：D46 那句"换密钥 ≠ 踢人"在**现行栈**（云机中间件 + 三枚 dataId 都带键）上复证成立 ⇒ **本单第 4 步（清 `Authorization:*` 会话键）是唯一能真正让旧 token 失效的动作**，它不可回退 ⇒ 必须低峰窗口 + 用户点头。
- 对照配齐：不带 token = `code:401 暂未登录或token已经过期`；把新签发 token 末三位改坏 = `code:401` ⇒ 上面那些 200 不是"恒通过"。
- 步骤 5（仓库面）：`grep -rn "sa-secret-key123" --include=*.yml --include=*.java .` ⇒ **0 命中**（占位符 `${SA_TOKEN_JWT_SECRET}` 形态，别补默认值）。
- 复原：三份 dataId 现读 md5 = `a4f074b8c6ee / f2317791e910 / 7a8da512c85a` 与改前**逐字相等**，重启后三格回到原读数 ⇒ dev 环境无残留；`/root/b63` 已删并 root 复证。取证 `logs/2026-09-28-批63-T15密钥轮换第1-3-5步演练与D46复证.md`。
**风险**：dev 环境所有登录态会被清掉（含两个前端仓要重登）；生产做这件事必须配「执行前公告 + 低峰窗口」。

## C. `T-18` 秒杀取消队列没有 DLX

**现状（两条现证 + 一条批10 的定性读数）**：
- `RabbitMqConfig:96-108` 声明的是 `mall.seckill.cancel.ttl` → 死信打到**业务 exchange** `mall.seckill.direct` + rk `mall.seckill.cancel`，**不是任何 DLX 队列**；
- 仓库里**根本没有 DLX 队列的声明**，而种子 SQL 里那个 `mall.seckill.dlx` 全仓无 owner（批7 用 `grep -rin dlx document mall-portal/src/main mall-common/src/main` 零命中现证）；
- ⚪ 批10 的定性读数：`mall.seckill.cancel.ttl => messages=3 consumers=0`、`mall.seckill.cancel => messages=0 consumers=1`（Testcontainers 自起的空实例上，三趟逐字相同）⇒ 说明「TTL 队列有声明、没消费者」是**设计如此**（它只等到期转死信），不是漏挂；
- 🔴 队列参数**建后不可改**（D42 原话），所以只能「新建 + 迁移在途消息」，不能原地加 `x-dead-letter-exchange`。

| 步 | 动作 | 判据 | 回退点 |
|---|---|---|---|
| 1 | 先量「重试耗尽会丢什么」：数一下消费端抛异常的消息去哪了 —— 现在是无 DLX ⇒ 默认 `requeue=true` 会**热循环**（不是丢，是转圈），这正是批11 把 MQ 那档改成「只记 ERROR 不回滚」的原因（见 `docs/backend/stock-release-guard-design.md` §6） | `rabbitmqctl -p /mall list_queues name messages messages_unacknowledged consumer_utilisation` 有基线读数 | 只读 |
| 2 | 新建 DLX + 死信队列：`mall.seckill.dlx`（direct）+ `mall.seckill.cancel.dlq`（绑定 `mall.seckill.cancel.failed` rk），并给**新**的 `mall.seckill.cancel` 声明 `x-dead-letter-exchange=mall.seckill.dlx` | `rabbitmqctl -p /mall list_queues name arguments` 里该队列 arguments **非空**（09-21 那轮实测是 `[]`，就是它没配的证明） | 删新建的 dlq/dlx（新声明的队列未被使用即可删） |
| 3 | 迁移在途消息：**停生产端发送 → 排空旧队列（消费者跑完，`messages=0`）→ 删旧队列 → 按第 2 步参数重建 → 恢复发送**。窗口内取消链路会短暂不通，🔴 必须有超时扫描兜底在场（`sweepUnpaidExpired` 每 60 秒那一档，见 D30 代价段） | 排空前 `messages` 归 0 才允许删队列；重建后打一条真取消 ⇒ 消费端回补 + `cancelled=1`；再故意制造一次消费失败 ⇒ 消息落进 `mall.seckill.cancel.dlq` 而不是无限重投 | 若第 3 步中断：旧队列已删、新队列已建 ⇒ **只能继续往前**（恢复发送 + 靠扫描兜底），这栏写「无干净回退」是有意的 |
| 4 | 补一条告警：`dlq` 深度 > 0 要能看见（现在只有 `logs/`，没有告警链路 = 企业级基线里「异步链路要重试+告警+降级」那条欠账） | 有可执行的读数入口（哪怕是 `rabbitmqctl list_queues` 的一条巡检命令 + 文档化阈值） | 只读巡检，无需回退 |

### C.1 ✅ 批64 已把 dev 云机这一格做完（2026-09-28 18:4x~18:5x）—— 生产照这一节做，读数就是判据形状

- **迁移前现状（现读）**：`mall.seckill.cancel` messages=0、consumers=0、**arguments = `[]`**；exchange 只有 `mall.seckill.direct`/`mall.seckill.direct.ttl` ——种子 SQL 里那个 `mall.seckill.dlx` 在真拓扑里**根本不存在**（批7 的"全仓无 owner"这条在 broker 侧复证）。
- **第 2 步（代码声明）落地**：`QueueEnum.QUEUE_SECKILL_CANCEL_DLX`（exchange `mall.seckill.dlx` / queue `mall.seckill.cancel.dlq` / rk `mall.seckill.cancel.failed`）+ `seckillCancelQueue()` 换成带 `x-dead-letter-*` 的 `QueueBuilder`。
- 🔴 **第 3 步最重要的一个纠正（我先前写错了，被读数推翻）**：在**未迁移**的队列上启动新代码，**服务照样起来、消费端照样挂上**——现证 `Started MallPortalApplication in 26.013 s`、`mall.seckill.cancel` consumers=1 而 arguments 仍是 `[]`，只有 `RabbitAdmin` 的声明连续报 `PRECONDITION_FAILED - inequivalent arg 'x-dead-letter-exchange'`（同一轮 **5 次**）。⇒ 危害形态是「**死信接线静默不存在**」，不是"起不来"——服务看着完全健康，所以比启动失败更容易漏。本单第 2 步原先那句"启动会失败"按此更正。
- ⚠️ **还有一个连带的坑（同一轮现证）**：那一轮排在其后的声明会被跳过——第一次迁完出现 `dlq` 建出来了而 **dlx→dlq 绑定缺失**；把队列删掉后**再重启一次让整轮声明跑完**（`PRECONDITION_FAILED` 计数归 **0**）绑定才补齐。⇒ 交付判据不能只看队列在不在，要看**绑定 + 一次真投递**。
- **第 3 步执行序列（照做即可）**：先证 `messages=0`（本例就是 0，不是排空出来的）⇒ `rabbitmqctl -p /mall delete_queue mall.seckill.cancel`（回执 `Queue was successfully deleted with 0 messages`）⇒ 起服务由声明重建 ⇒ 需要时再重启一次补绑定。
- **迁移后现读（三条都在）**：`mall.seckill.cancel` arguments = `[{x-dead-letter-exchange, mall.seckill.dlx}, {x-dead-letter-routing-key, mall.seckill.cancel.failed}]`、consumers=1、messages=0；`mall.seckill.dlx`(direct) 存在；绑定 `mall.seckill.dlx → mall.seckill.cancel.dlq (rk mall.seckill.cancel.failed)` 在 `list_bindings` 里可见。
- **端到端接线证明（第 3 步的"判据"本体）**：`rabbitmqadmin -V /mall publish exchange=mall.seckill.dlx routing_key=mall.seckill.cancel.failed payload={...}` ⇒ `dlq` 深度 **1**；再用 `rabbitmqadmin get queue=mall.seckill.cancel.dlq ackmode=ack_requeue_false` 把它取出来，回显的 `exchange=mall.seckill.dlx / routing_key=mall.seckill.cancel.failed` 与 payload 逐字对上 ⇒ 路由真在跑，不是"队列建了个空壳"。验完 `purge_queue` 归零（现读 dlq messages=0）。
- 第 4 步（告警）落成的形状：**巡检命令 + 阈值口径**写进 `docs/operations/runbook.md` §2.1；⚪ 没接监控链路，这条不许写成"已告警"。
- ⚪ **本批没做的两件事**：① 消费端抛业务异常 ⇒ 重试耗尽 ⇒ 落 dlq 这**整条真实故障路径**没造（要 contrived 一条会抛的单；现证的是接线与参数，Spring 默认 3 次重试后 reject 不重投属既有行为）；② `mall.order.cancel` 那条老队列**同形但没动**（它的 DLX 缺不缺归下一次评估，本批不扩范围）。复跑判据：`mvn -o -pl mall-portal test -Dtest=SeckillScheduledAndMqIT`（批64 现证 5/5 绿，且日志里 PRECONDITION_FAILED 计数 0）。

**风险与边界**：⚠️ 第 3 步是**运维动作**不是代码改动，我方不代跑也不借机偷偷做（队列拓扑一改，全仓 `@RabbitListener` 的绑定期望值都要复跑）。
✅ **原先写在这里的那个前置已经满足**（09-23 批14 前置，用户拍「开」⇒ **D47**）：普通订单的兜底定时器 `OrderTimeOutCancelTask`
从「注释掉的 `@Component`」换成配置开门控，`application-dev.yml`/`application-prod.yml` 都置 `mall.order.timeout-cancel.enabled=true`，
同时 `getTimeOutOrders` 加 `IFNULL(o.order_type,0)=0` 与秒杀那把 60 秒扫描分工 ⇒ **「做 DLX 之前要有兜底在场」这条不再阻塞第 3 步**。
🔴 但它给第 3 步添了一件新动作：**迁移窗口内若这把十分钟扫描正好跑到**，被排空/重建期间积压的普通单会照常被关闭（这是目的不是事故），
而秒杀单不会被它碰 ⇒ 排期时不必刻意避开整十分，只需在事后核 `logs/` 里那条 `取消订单数量：N` 的读数。

## D. 这张单子交付了什么、没交付什么

- ✅ 交付：三件的**顺序、命令级动作、成功判据、回退点**，以及两处「以前写成另一回事」的纠正（`T-15` 的危害等级、`T-18` 的「不通」实为热循环风险）。
- ⛔ 没交付：任何执行结果（三件都没跑）、`T-19` 那条 DDL 的执行、步 5 的告警链路实现。
- ✅ 交付后翻面的一件：本单 §C 末段那句「普通订单兜底要不要打开（等你拍）」**已由用户 09-23 17:1x 拍「开」并落地**（**D47**：配置开门控 + SQL 按 `order_type` 分工，判据与变异证明见 `logs/2026-09-23-批14前置-普通订单超时取消兜底启用-门控与秒杀分工.md`）⇒ `T-18` 现在**只剩运维窗口**这一个前置。
