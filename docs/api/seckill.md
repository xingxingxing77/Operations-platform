# 秒杀接口契约（as-built）

> 提交：`08b5af4`（下单链路）→ `556f842`（免登录场次列表）→ `481d66f`（超时取消事务化 + 兜底扫描）→ `f82282d`（管理端预热/余量/校对 + 审计）；前端 `mall-app-web@1befcf4`。
> 本页全部字段与路径**取自代码实测**（右侧给 `文件:行号`）。与 `plan/` 下工作稿冲突时以本页为准，漂移项见 §7。

## 1. C 端接口（`mall-portal`，类级路径 `/seckill`，见 `seckill/SeckillController.java:30`）

| 方法 | 完整路径 | 鉴权 | 入参 | 返回 `data` | 位置 |
|------|----------|------|------|-------------|------|
| GET | `/mall-portal/seckill/sessions` | **免登录** | — | `List<SeckillSession>`（场次列表，供会场页切换） | `:41` |
| GET | `/mall-portal/seckill/session/{sessionId}/goods` | **免登录** | path | `SeckillSession` + `goodsList[]`（含 `seckillGoodsId`、秒杀价、场次可售量、限购、`remainingStock`、`serverTime`） | `:48` |
| POST | `/mall-portal/seckill/pass` | 会员登录 | `SeckillGrabParam{seckillGoodsId}` | `SeckillPassResult{expireSeconds, message}` —— 🔴 **自 BUG-B3 起不再回显 `pass` 值**（值从不参与校验，回显只会让它看起来像可出示的凭证），实测响应 `{"expireSeconds":60,"message":"抢购资格已登记"}` | `SeckillTradeService.issuePass` |
| POST | `/mall-portal/seckill/grab` | 会员登录 | `SeckillGrabParam{seckillGoodsId, idempotencyKey}` | `SeckillGrabResult{status, orderId, orderSn, remainStock, errorCode, message}` | `:62` |
| GET | `/mall-portal/seckill/mine?seckillGoodsId=` | 会员登录 | query | `SeckillMine{status, orderStatus, orderId, orderSn, payDeadline}` | `:71` |

**建单是同步的**：Lua 原子扣减 → `@Transactional` 落库 → 同一响应返回 `orderId` + `orderSn`。MQ 只承担**超时取消**。「异步建单 + 前端轮询结果」不适用本实现。跳转用 `orderId`，展示用 `orderSn`。

### `grab.status` 取值（`dto/SeckillGrabResult.java:7`）
`SUCCESS` / `SOLD_OUT` / `LIMITED` / `NO_PASS` / `NOT_STARTED` / `ENDED` / `FAILED`
（`QUEUING` 是前端状态机预留的异步兼容位，本期不产生。）

### `mine.status` 取值（`dto/SeckillMine.java:6`）
`NONE` / `ORDERED` / `IN_FLIGHT` / `SOLD_OUT_CONFIRMED`，`ORDERED` 时**必须**带 `orderStatus`（`UNPAID`/`PAID`/`CANCELLED`）——否则前端分不清「去支付」与「已被超时取消」。

`IN_FLIGHT` 的成因（`SeckillTradeService.java:167,184,189`）：`bought` Hash 在 Lua 内写、早于 DB 提交 → 存在「Hash 已真、订单未落库」的反向窗口。此时**必须**返回 `IN_FLIGHT` 让前端退避重读，**不得**判成「没抢到」。

**批76（A6.1 半 B）在 `/grab` 上新增的一道本地风控闸门**：位置 = **入参门禁与会员态校验之后**、
**幂等/地址查询与 Redis 配额 CAS 之前**。命中 `block` 档 ⇒ 返回 `FAILED / -5` + 文案「操作被风控拦截，请稍后再试」，
并写一条 `ums_risk_event`（`event_type='seckill'`、`detail.rule` 记规则码）。两条规则：
`MEMBER_DISABLED`（`ums_member.status != 1` ⇒ block / 风险级 2）、`IDEMPOTENCY_KEY_SHAPE`
（幂等键字符集不在 `[A-Za-z0-9_-]` ⇒ **observe 只留痕、不改判**）。引擎是**纯函数**（⛔ 不查库/不联网/不调模型），
⛔ 位置不许往后挪：`GETDEL` 在 CAS 里，晚一步通行证就被吃掉了（`SeckillConcurrencyIT` 有一条**顺序契约**判据钉着）。

## 2. 错误码归属

| 码 | 含义 | 由谁产生 |
|----|------|----------|
| `1` | 扣减成功 | Lua（`seckill-quota-cas.lua` 的 `delta < 0` 方向） |
| `-1` | 库存不足/未预热 | Lua（键不存在、钳位之后仍不够、值不可解析三种都归这一档，维持旧契约） |
| `-2` | 通行证缺失或已被消费 | Lua（`EXISTS` 判后 `GETDEL`；🔴 **判定先于 `-1`**，所以「同会员并发第二单」实测拿到的是 `NO_PASS/-2`） |
| `-3` | 超限购 | Lua（`HGET` + `HINCRBY` 判） |
| `-4` | 不在场次时间窗 | **Java 前置校验**（`SeckillWindow`），不进 Lua，省一次 Redis 往返 |
| `-5` | 参数非法（件数 ≤0、商品与场次不匹配） | **Java 前置校验** |

Lua 脚本：`mall-portal/src/main/resources/lua/seckill-quota-cas.lua`（2026-09-23 M0 起，取代原 `seckill-grab.lua` 与 `SeckillGrabScript`），四步顺序照旧固定为 通行证 → 库存 → 限购 → 才写。`GETDEL` 需 Redis ≥6.2，实测容器 `redis:7`。
🔴 **一把脚本四个方向**，靠 `ARGV[1]=delta` 变号：`<0` 入口扣减、`>0` 回补（超时取消消费端与 DB 回滚补偿）、`=0` 读侧钳位；`ARGV[2]=cap` 就是 `flash_promotion_count`。守住一条不变式——**任何一次写入之后，Redis 余量必定 ∈ [0, 场次量]**（原子区内 `if clamped > cap then clamped = cap end`）。这条以前无人看守：2026-09-22 23:5x 实测「场次量 3 + 把键写成 9999」仍能五路全建单，取证 `logs/2026-09-23-M0秒杀额度统一CAS-四条判据真跑.md` §1。
脚本另有 `-4`（键不存在，**只可能来自回补/钳位方向**）与 `-5`（参数或值非法）两个返回值，它们**不出现在 `errorCode` 里**：`SeckillTradeService` 只把它们写成 WARN 并交给 `ensureStock`/`reconcile` 按 DB 重建。⇒ 客户端契约仍是上面四档 + Java 前置的 `-4`/`-5`，别把脚本内部码接进前端。

## 3. Redis 键（**唯一实现**：`mall-common/.../constant/SeckillKeyUtil.java`）

命名空间 = 配置 `redis.database` 的值（本项目为字符串 **`mall-dev`**，**不是 db index**；证据：`mall-portal/src/main/resources/application.yml:82` + `mall-admin/src/main/resources/application.yml:54` 均为 `mall-dev`，运行态 `docker exec mall-redis redis-cli -p 6379 --scan` 实测键是 `mall-dev:seckill:stock:5:44`、`mall-dev:ums:member:1`）。portal 与 admin 必须共用这个工具类，各自拼一遍早晚漂移。

| 键 | 类型 | 语义 | TTL |
|----|------|------|-----|
| `{ns}:seckill:stock:{sessionId}:{productId}` | Int | 场次可售余量，🔴 **值受 CAS 钳位：任何一次写入后必定 ∈ [0, 场次量]** | **场次结束时刻（跨零点场次记到次日）+ 30min 缓冲**；键缺失或**值不可解析**时按「场次量 − 未取消的已占用」校准写入（`SeckillSessionService.ensureStock`/`correctRemaining`），不再裸写总量。`ensureStock` 进门先走一次 `delta=0` 钳位：越界值被压回、**TTL 丢失也被补回**（外部裸 `SET` 会把有效期抹成 -1），值合法且带有效期时是纯读——不写也不续命 |
| `{ns}:seckill:pass:{sessionId}:{productId}:{memberId}` | String | 一次性资格标记（**非认证、值不外发**，防提前抢跑） | `seckill.pass-ttl-seconds`=60s |
| `{ns}:seckill:bought:{sessionId}:{productId}` | Hash，field=memberId | 限购计数 | **随场次**（批347 起：扣减/退还每处写值都 `EXPIRE`，与 stock 键同一次调用、同一 `ttlSeconds` ⇒ 两键同生死。改前零 EXPIRE = 只增不消的永久键。超出生效期后 `/seckill/mine` 对该旧场次不再回放状态条，订单中心照常可查） |
| `{ns}:seckill:order:{sessionId}:{productId}:{memberId}` | String(JSON) | 供 `/mine` 免查 DB | 3600s，**取消时必须删** |

> 通行证与 Sa-Token 是两个东西：认证交给网关，通行证只是「抢购资格」。命名一律 `pass/ticket`，代码与文档里**不出现 `token` 字样**以免混淆。

## 4. MQ 与超时取消

| 队列枚举 | exchange | queue | 位置 |
|----------|----------|-------|------|
| `QUEUE_SECKILL_CANCEL` | `mall.seckill.direct` | `mall.seckill.cancel` | `portal/domain/QueueEnum.java:21` |
| `QUEUE_TTL_SECKILL_CANCEL` | `mall.seckill.direct.ttl` | `mall.seckill.cancel.ttl` | `:25` |

- 延迟靠 **TTL + 死信**（RabbitMQ 3.9.11，非 RocketMQ 延迟消息）。TTL = `seckill.order-overtime-ms`（默认 900000 = 15min）。
- ⚠️ **TTL 队列只看队头**（2026-09-23 实测）：`mall.seckill.cancel.ttl` 里 5 条 15 分钟的旧消息，能把随后 3 条 20 秒的消息整段压住 ⇒ 排查「消息没被消费」第一件事是 `MSYS_NO_PATHCONV=1 docker exec mall-rabbitmq rabbitmqctl -p /mall list_queues name messages` 看清积压构成，别据此判代码坏了。⚪ 那条命令里的 `MSYS_NO_PATHCONV=1` 是必需的：Git Bash 会把 `/mall` 转成 `C:/Users/…/mall` 当 vhost 用（实测报 `Listing queues for vhost C:/Users/...`）。
- 消费端回补（`SeckillTradeService.handleTimeoutCancel` → `replenishAfterCancel`）**与入口扣减共用同一把 CAS**，上界取 `SeckillDao.selectQuotaCeiling`（与 `countOccupied` 同一个 `session+product` 坐标）；`bought` Hash 的限购件数在**同一把 CAS 里退还**（`T-19` 甲档起默认退还；`seckill.return-quota-on-timeout-cancel=false` 一键降级回「资格已用掉、field 保留」的旧口径），订单缓存键必须删。
- 消息体 `SeckillCancelMessage` **显式带 `memberId`**（消费端无请求上下文），并带 `orderId/orderSn/sessionId/productId/quantity/idempotencyKey/createdAt`。
- 发送方自管 JSON 字节（`objectMapper.writeValueAsBytes` + `amqpTemplate.send(Message)`，`SeckillCancelSender.java:31-33`），**没有**注册全局 `Jackson2JsonMessageConverter` —— 老队列 `mall.order.cancel` 用默认转换器发裸 `Long`，改全局转换器会让在途消息反序列化失败。完整拓扑（含订单链路）、per-message TTL 与消费端容器配置见 `docs/backend/mq-queues.md`。
- 消费端 `SeckillCancelReceiver.java:19`；兜底扫描 `SeckillPreheatTask.java:62`（`@Scheduled` `seckill.cancel-sweep-ms`，补 MQ 漏投）。
- 🔴 **批343 · A18 注记（调度池）**：这条兜底扫描改前与另外四个 `@Scheduled`（订单超时取消 / 评论扫描 / 秒杀预热 / 秒杀校对）共用 Boot **缺省单线程池**（`SpringTaskConfig` 只有 `@EnableScheduling`）—— 一个慢扫能把这条「broker 挂时唯一回补」饿死。现 `SpringTaskConfig` 挂自定义 `TaskScheduler`（池 = `@Scheduled` 方法数 **5**，线程前缀 `mall-task-`），判据 `SpringTaskConfigSchedulerTest`（配置 pin + 并发栅栏：单线程池下第二枚任务永远等不到线程 —— 变异 M18 池回 1 / M19 摘 bean 各红 2 格）。⚠️ 新增 `@Scheduled` 方法要同步把池 +1 并重跑判据。
- 消费端幂等：对 `idempotency_key` 建唯一索引，捕获 `DuplicateKeyException` **视为已处理直接 ACK**，禁止「先查后插」。

**取消语义四条（写死，不留给实现者现场决定）**：① 回补**与入口扣减同一把 CAS**（`lua/seckill-quota-cas.lua`，钳到 `flash_promotion_count`；M0 起不再是裸 `INCRBY`）；② `bought` Hash 的限购件数**退还**（`T-19` 甲档起默认退；开关可降级回旧口径）；③ 删 `seckill:order:*` 缓存；④ `lock_stock` 归还、订单 `status=4`。

## 5. 管理端接口（`mall-admin`，类级路径 `/flashProductRelation`）

| 方法 | 完整路径 | 参数 | 用途 | 位置 |
|------|----------|------|------|------|
| GET | `/mall-admin/flashProductRelation/stock/{seckillGoodsId}` | path | 查 Redis 实际余量 | `:85` |
| POST | `/mall-admin/flashProductRelation/preheat` | `seckillGoodsId`、`expectedRemaining`(可选) | 预热/带 CAS 的强制写入 | `:92` |
| POST | `/mall-admin/flashProductRelation/reconcile` | `seckillGoodsId` | 校对：按 `flash_promotion_count − 已占用` 调整差值 | `:100` |

**重入防护（这是防超卖的关键，不是可选项）**：活动进行中**拒绝**无 `expectedRemaining` 的裸重置（会把 Redis 余量拉回满值而 DB 已卖出 N 件 → 直接超卖且绕过 Lua）；调用写审计表 `oms_seckill_stock_audit`（`document/sql/upgrade-seckill.sql:23`，操作人/时间/原值→新值）。
**校对口径**：`已占用` 必须**排除已取消单**（`status<>4`）——取消路径已 `INCRBY` 回补过，若再按含取消的全量去减，同一件库存会被扣两次，表现为「越校对库存越少」。

## 6. 落库与幂等两层键

- 秒杀单标记 `oms_order.order_type=1`；库存沿用 mall 语义：**建单只加 `lock_stock`，支付成功才扣 `stock`**（DB 扣减原子 SQL 带 `AND stock>=#{n}` 并判影响行数，只服务秒杀，不改普通下单路径）。
- **限购**：`oms_seckill_purchase` 的 `UNIQUE KEY uk_member_session_product(member_id, session_id, product_id)` 兜底（`document/sql/upgrade-seckill.sql`）——Redis 被清库或预热竞态也拦得住。
- **请求级去重**：`idempotencyKey` 只做这件事，唯一约束本身 = `uk_seckill_member_idempotency (member_id, idempotency_key)`（🔴 批348 起绑会员；旧名 `uk_seckill_idempotency_key` 全表唯一 ⇒ 跨账号复用同一枚键值会互相去重、合法会员被拒成「本场已参与过」）；且**命中已有记录时必须比对 `record.memberId == 当前 memberId`**，不等不得返回他人订单（同设备换号会串单，属越权/资损）。前端 storage key 带 memberId 只是第一道，跨端/清缓存都能绕过。
- 收货人：`oms_order.receiver_name/receiver_phone` 是 NOT NULL 无默认值，必须填；地址取 `memberReceiveAddressService.getItem(id)`，它**已按当前会员过滤**（不存在越权）但**可能返回 null** → 秒杀路径判空给业务错误码，禁止裸调 `address.getName()`。

## 7. 与早期计划文档的漂移（实测纠正，改代码前先看）

| # | 计划里写的 | 实际 |
|---|-----------|------|
| 1 | Lua 文件 `lua/seckill-reduce-stock.lua` | **`lua/seckill-grab.lua`** → 计划中 `head -c 3 .../seckill-reduce-stock.lua` 那条验收命令路径是错的。🔴 **2026-09-23 M0 之后该文件又变成 `lua/seckill-quota-cas.lua`**（旧脚本被统一 CAS 取代并删除），再按 `seckill-grab.lua` 找文件会找不到——注意 `target/classes/lua/` 里可能还留着旧构建副本 |
| 2 | 下单入口 `/seckill/order` | **`/seckill/grab`**（计划正文两处不一致，验收命令按 `order` 写会 404） |
| 3 | Redis 前缀硬编码 `mall-swarm:` | 由 `SeckillKeyUtil` 单点拼，命名空间取配置 `redis.database` → 真实值 **`mall-dev`**（计划里的 `mall-swarm` 既不是硬编码值、也不是本仓前缀） |
| 4 | 时间窗在 Lua 内判 | 在 **Java 侧** `SeckillWindow` 判（返回 `-4`），Lua 内无时间判定 |
| 5 | 限流验收命令写 `POST :8201/mall-portal/seckill/order` + `Bearer $TOKEN` | 资源名是 **MVC 原始路径 `/seckill/grab`**（不含网关前缀）。验限流可直连 `:8085`（portal **没有**登录拦截器，鉴权只在网关），带不带 token 都能拿到 429 判据 |
| 6 | 限流返回「按本仓响应壳」 | Sentinel 命中返回真 **HTTP 429** + `text/plain` `Blocked by Sentinel (flow limiting)`，未包装（取舍见 `docs/decisions.md` D18） |
| 7 | 「时间窗按 HH:mm:ss 字符串比较即可」 | 🔴 **跨零点场次会判错**：`start>end` 时永远 NOT_STARTED，且库存键 TTL 算成负数被夹到 60 秒下限。实测（场次 5 改 16:00~00:30，真实 16:5x）：**改前 `describe` 判 `ENDED`、五个键 TTL = 58~59 秒；改后判 `IN_PROGRESS`、TTL = 29007 秒**。现在统一由 `SeckillWindow.statusAt/endAt/secondsToEnd` 折算绝对时间（`endAt` 在 `end<=start` 时加一天），全仓不再有第二份比较 |
| 8 | 「预热/重建写总量即可」 | 会把**已售出的量还原成可抢额度**。改前实测：Redis 键过期后 `describe` 把有 1 件占用的 product 41 余量显示回 **100**；改后按差值校准显示 **99**。DB 侧 `lockSeckillStock` 有 `AND stock - lock_stock >= count` 守卫，所以**不会真超卖到普通库存之外**，失守的是**活动额度**（`flash_promotion_count`）——实测把余量灌成 9999 仍能建成订单 95 |
| 9 | 「通行证值是一次性凭证」 | 值从不参与校验（Lua 只做 `EXISTS` + `GETDEL`），且客户端根本没回传它（`SeckillGrabParam` 无 `pass` 字段、前端 `seckillGrabAPI` 也不发）。故取消回显，语义改为「服务端按 (场次,商品,会员) 记的一次性资格标记」；`passes` 缓存变空只会让前端每次多点一次 `/seckill/pass`（幂等，实测第二次抢仍 `LIMITED`） |


## 8. 验收命令（可直接跑，环境需按 `plan-archive/support/2026-09-19-运行基线与环境处置.md` 起好）

```bash
export MSYS_NO_PATHCONV=1
TOKEN=$(curl -s -X POST "localhost:8201/mall-portal/sso/login" -d "username=test&password=123456" | jq -r '.data.token')
# ① 未登录必须被网关拒（HTTP 200 + body code:401）
curl -s -X POST localhost:8201/mall-portal/seckill/grab -H 'Content-Type: application/json' -d '{}' | jq .code      # 期望 401
# ② 会场可匿名读
curl -s localhost:8201/mall-portal/seckill/sessions | jq .code                                                       # 期望 200
# ③ 无 BOM
head -c 3 mall-portal/src/main/resources/lua/seckill-quota-cas.lua | od -An -tx1                                    # 首字节非 ef
# ③b 额度不变式（2026-09-23 M0 新增）：把余量写成大于场次量，describe 一次就必须压回，且建单数不得超过场次量
docker exec mall-redis redis-cli -p 6379 --no-auth-warning SET mall-dev:seckill:stock:<sid>:<pid> 9999
curl -s localhost:8085/seckill/session/<sid>/goods | python -c 'import json,sys;print(json.load(sys.stdin)["data"]["goodsList"][0]["remainingStock"])'
# ④ 库存不为负 + 秒杀单只占用 lock_stock
docker exec mall-mysql sh -c 'mysql -uroot -p1234 -N -e "select min(stock) from mall.pms_sku_stock"'
docker exec mall-mysql sh -c 'mysql -uroot -p1234 -N -e "select order_sn,order_type,status from mall.oms_order where order_type=1 order by id desc limit 3"'
# ④b 跨零点与 TTL（B3 新增判据）：把某场次 end_time 改成早于 start_time，
#     当场 describe 必须仍是 IN_PROGRESS（真值在窗口内），且 stock 键 ttl 应为「到次日 end + 30min」而不是 60
docker exec mall-redis redis-cli -p 6379 ttl mall-dev:seckill:stock:<sessionId>:<productId>

# ⑤ 超时取消：TTL 到期后订单转 4、余量回补、order 缓存删除、bought field 保留
docker exec mall-redis redis-cli -p 6379 keys 'mall-dev:seckill:*'   # ⚠️ 前缀是 mall-dev 不是 mall-swarm，写错必查不到东西
# 同前缀下另有 mall-search 写入的热搜键：mall-dev:search:hotwords（ZSET）、mall-dev:search:hotword:dedup:*（见 docs/api/search.md §6）
# ⑥ 限流（需先按 docs/backend/observability.md §3.2 下发 count=1 的 QPS 规则）
for i in $(seq 1 8); do curl -s -m 10 -o /dev/null -w "%{http_code} " localhost:8085/seckill/sessions & done; wait   # 期望 1×200 + 7×429
```

**已知未验**：真实支付宝通道（密钥为 `your appId` 占位）；秒杀价/场次库存/限购数值（`×0.9、每场 100 件、每人 1 件`）是代定值，待业务认可，见 `document/sql/seed-seckill-relation.sql`；**限流阈值同样是代定值**（spike 只用 `count=1` 证明能力），且当前规则不持久（客户端或 dashboard 重启即失效，见 D17）。

## 9. 余量校对 `reconcile` 的回写资格（批336）

`SeckillSessionService#reconcile` 的目标余量取自 DB 的 `countOccupied`（`SeckillDao.xml:106-112`，只数**已提交**的 `oms_seckill_purchase` 行），而 Lua 的扣减发生在建单事务**之前**（`SeckillTradeService#grab`：`:168` 先抢 Redis，`:176` 才 `place()`）。所以按场次状态分档：

| 场次状态 | 调用来源 | 缺键回种 | 偏差回写 |
|---|---|---|---|
| 开场前（预热） | `SeckillPreheatTask#preheat`（`upcoming` 分支）| ✅ | ✅ |
| **窗内** | `SeckillPreheatTask#reconcileActive`（`seckill.reconcile-scan-ms:300000`）| ❌ 只留一行 WARN「键缺失但在窗内」 | ❌ 只报条数，`回写:false` |
| 收窗后 | 同上（`mayRewriteStock` 为真时那一轮）| ✅ | ✅ |

判定唯一落点：`SeckillSessionService#mayRewriteStock(window, now) = window != null && !window.inWindow(now)`。

**改前的失效（超发）**：抢单在途时 DB 还看不见那笔扣减 ⇒ `target` 比真实余量高 ⇒ 裸 `SET` 把刚扣掉的量添回去 ⇒ 卖出量超过 `flash_promotion_count`（DB 侧 `lockSeckillStock` 只挡物理库存，挡不住场次额度）。这也是本方法绕开 `seckill-quota-cas.lua` 的那一格的代价，现按「窗内不写」收掉。

判据：`SeckillReconcileRewriteGateTest` 5 条 —— 窗口全部**相对当前时刻**取（与 T-50/批53-1 同口径，⛔ 不写死钟点）；变异 M3（`mayRewriteStock` 恒真）⇒ 红 3 条。
残余边界：窗内的真实漂移（例如取消回补失败）现在只报不修，收窗后那一轮才修 ⇒ 若要把窗内修复也收进来，得让 `countOccupied` 看得见在途那笔（新键或改 Lua），那是单独一批的活，见 `plan/09` §5 的后续档。
