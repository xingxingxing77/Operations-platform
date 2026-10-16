# 后端异步链路：RabbitMQ 队列拓扑与消费端配置

> 事实来源：`mall-portal/.../config/RabbitMqConfig.java`、`domain/QueueEnum.java`、`seckill/SeckillCancelSender.java`、`seckill/SeckillCancelReceiver.java`、`component/CancelOrderReceiver.java`、`mall-portal/src/main/resources/application.yml`。
> **秒杀消息体字段与取消语义不在这里重复** → 见 `docs/api/seckill.md` §4。本页只管「有哪些队列、延迟怎么实现、消费端怎么配」。

## 0. 连接与环境

`mall-rabbitmq` 容器：宿主 **5673**（容器内 5672），管理台宿主 **15673**，用户/口令 `mall/mall`，vhost **`/mall`**（`application.yml:44`）。镜像 `rabbitmq:3.9.11-management` —— 已 EOL 但本期不升级，条件见 `docs/decisions.md` D12。

## 1. 拓扑：两套形状相同的「延迟队列 → 死信」

RabbitMQ 原生无延迟队列，这里用**只有 TTL、没有消费者的延迟队列 + 到期转死信**实现。四个 direct exchange + 四条队列，全部 `durable(true)`，枚举在 `QueueEnum.java:13-25`。

| 用途 | 投递到（exchange / rk） | 延迟队列（**无消费者**） | 到期落到（**有消费者**） | 声明位置 |
|---|---|---|---|---|
| 普通订单超时取消 | `mall.order.direct.ttl` / `mall.order.cancel.ttl` | `mall.order.cancel.ttl` | `mall.order.direct` / `mall.order.cancel` → `mall.order.cancel` | `RabbitMqConfig.java:18-77` |
| 秒杀订单超时取消 | `mall.seckill.direct.ttl` / `mall.seckill.cancel.ttl` | `mall.seckill.cancel.ttl` | `mall.seckill.direct` / `mall.seckill.cancel` → `mall.seckill.cancel` | `:79-121` |

死信参数挂在**延迟队列**上（不是主队列）：`:51-52`（订单）、`:103-104`（秒杀），两个属性 `x-dead-letter-exchange` + `x-dead-letter-routing-key` 必须成对写，只写一个的话消息会进默认 exchange 而被丢弃。

## 2. 延迟时长：per-message `expiration`，不是队列级 TTL

- 队列上**没有** `x-message-ttl`；延迟由每条消息的 `expiration` 指定 → `SeckillCancelSender.java:30` `properties.setExpiration(String.valueOf(delayMs))`。
- `delayMs` 取 `seckill.order-overtime-ms`（`application.yml:98`，当前 **900000 = 15min**；代码默认值同 `SeckillProperties.java:17`）。投递点：`SeckillTradeService.java:253`。
- 好处：改 TTL 不需重建队列（队列级 `x-message-ttl` 建后不可改）。
- ✅ **已实测（2026-09-21，普通订单队列）**：per-message TTL 的过期回收由**队头**驱动，同一队列混投不同延迟值会出现队头阻塞。复现：`normal_order_overtime` 从 120 分钟改成 1 分钟（`oms_order_setting`，经 `sendDelayMessageCancelOrder` 换算成 60s 的 `expiration`）后，新发的 60s 消息排在队列里已有的 120min 消息**后面 → 85 秒后仍未到期、订单状态不变**；`rabbitmqctl -p /mall purge_queue mall.order.cancel.ttl` 清空后重测才拿到正确行为。影响面：秒杀队列同队列只有一档延迟（900000ms）故不显现，但只要有人调 `normal_order_overtime`（或将来做多档延迟）就会重现。要支持多档延迟：换 `rabbitmq_delayed_message_exchange` 插件，或按档分队列。

## 3. 序列化：两条队列**故意不一致**（改动前必读）

| 队列 | 编码 | 载荷 | 转换器 |
|---|---|---|---|
| `mall.order.cancel` | Java 原生序列化 | 裸 `Long` orderId | `SimpleMessageConverter`（Boot 默认） |
| `mall.seckill.cancel` | JSON bytes，`content-type=application/json` | `SeckillCancelMessage` | **无** —— 发送方自己 `writeValueAsBytes` 后 `amqpTemplate.send(Message)`（`SeckillCancelSender.java:31-33`），消费方收 `byte[]` 自己 `readValue`（`SeckillCancelReceiver.java:28-36`） |

**为什么不给秒杀队列注册全局 `Jackson2JsonMessageConverter`**：老队列在途消息是 Java 原生序列化的裸 `Long`，全局换转换器会在上线瞬间让存量消息反序列化失败（类注释 `SeckillCancelSender.java:14-17` 已钉死这条约束）。→ 后来人若要统一消息格式，必须**同时**处理老队列的在途消息（排空或双读兼容），不能只改转换器。

## 4. 消费端容器配置（影响消息会不会静默丢掉）

```yaml
# application.yml:47-53
spring.rabbitmq.listener.simple:
  retry:
    enabled: true          # 默认是 false：消费异常会直接丢弃，超时取消消息静默丢掉 → 库存永不释放
    max-attempts: 3
    initial-interval: 500ms
  default-requeue-rejected: false   # 重试耗尽后不无限 requeue
```

- `retry.enabled=true` 是本轮之前补的（原先默认值会造成「消息进了队列但业务没跑、也不报错」）。
- **解析失败与业务失败不是一条路**：`SeckillCancelReceiver.java:33-37` 对**无法解析**的消息 `LOGGER.error` 后直接 `return`（= ACK 丢弃，不重投），避免一条坏消息把队列堵死；业务异常才走上面的 retry → 耗尽 → 不 requeue。
- ⚠️ 未验：重试耗尽后的消息去向没有配 DLX（延迟队列的 DLX 只挂在延迟队列上，主队列 `mall.seckill.cancel` 没有 dead-letter 参数）→ 理论上耗尽即丢。**没做过「人为让消费异常」的实验**，登记为待验，别当成已确认行为。
- 消费并发未设（默认每容器 1），高吞吐下未压测。⚠️ 未验。

## 5. MQ 之外的兜底（已实测）

⚠️ 消费端的**额度回补**（秒杀 `mall.seckill.cancel`）自 2026-09-23 M0 起与入口扣减**共用同一把 Lua CAS**：`SeckillTradeService.replenishAfterCancel` → `SeckillQuotaCas.replenishStock`，上界 = `flash_promotion_count`（`SeckillDao.selectQuotaCeiling`）。两条后果写在这儿：① 回补**不可能把余量抬过场次量**（改前是裸 `INCR`，实测脏值 + 三条回补会走到 10002）；② 键已过期时脚本返回 `-4`、**只告警不建键**，改前的 `INCR` 则会就地建出一个**没有 TTL 的永久键**。

`SeckillPreheatTask.java:64` 每 `seckill.cancel-sweep-ms`（`application.yml:102`，60s）扫 `selectUnpaidExpired(orderOvertimeMs)`，把超时未付的秒杀单直接走取消，与 MQ 路径共用同一幂等入口 → **broker 挂了或被回收也不会永久占库存**。重复执行零变化。证据：`logs/2026-09-20-seckill-comment-payment.md`。

## 6. 已知限制

1. DLX/TTL 等**队列参数建后不可改**：改 `QueueEnum` 里的名字或映射，必须先手工删旧队列再启动，否则 Spring 声明期报 `PRECONDITION_FAILED` 并让应用启动失败。⚠️ 未验（本轮未做删队列实验）。
2. 无 `x-delayed-message` 插件，延迟精度受队头轮询与 broker 停止窗口影响。
3. ~~主队列未配 DLX，耗尽即丢（见 §4）~~ ⇒ 🔴 **本行是过期口径，2026-10-17 更正**：两条主队列**都已配 DLX** ——
   `orderQueue` 现证带 `x-dead-letter-exchange` + `x-dead-letter-routing-key`（`RabbitMqConfig.java:45`，两枚参数在 `:48-49`；
   那两枚是 **`T-18`** 2026-10-11 补的，注释在 `:38-43`），
   `seckillCancelQueue` 同形（`:179`，参数 `:182-183`）。注释里写死了它的代价形状（`:39-43` 与 `:168-171`）：
   在既存无参数的队列上启动 ⇒ 应用起得来、消费者挂得上，只有 `RabbitAdmin` 连报 `PRECONDITION_FAILED`，
   **危害是死信接线静默不存在，不是起不来**）。⛔ 别拿这句推广成「队列参数可以原地改」。
   更正取证 = 本会话读 `RabbitMqConfig.java:39-55,175-190`（源码级，revision = 本次提交）；原句留作沿革，⛔ 当现况读。
4. 🔴 **支付域没有 MQ**（MO-D104-7b，2026-10-17）：`paySuccess` 的入账**不落队列、不落交换机**，
   事件写的是**同库同事务的一张表** `ops_trade_event`（决策 D2「第一跳不投 RabbitMQ」、库即真源）。
   ⇒ 别在本文件里找「支付成功队列」——没有，也不该现在建（队列参数建后不可改 = 上面第 1 条，
   在没有消费者的时候建拓扑 = 把 `T-18` 那类迁移债提前埋进交易链）。
   台账面、开关与判据见 `docs/database/schema-changes.md` 的 MO-D104-7b 一节 + `plan/2026-10-17-M9-支付域事件化-施工细化稿.md`。
   🔴 **2026-10-17 更正（本行原文是过期口径）**：两条主队列**都已配 DLX** —— `orderQueue` 带
   `x-dead-letter-exchange` + `x-dead-letter-routing-key`（`mall-portal/src/main/java/com/dev/mall/portal/config/RabbitMqConfig.java:45-51`），
   `seckillCancelQueue` 同形（`:178-185`，`T-18`）。本行留作沿革：那句话是批64 之前的形状。
   ⚠️ **同一行别读反**：真正建后不可改的是**参数**（在无这些参数的既存队列上启动 ⇒ 应用起得来、消费者挂得上，
   只有 `RabbitAdmin` 连报 `PRECONDITION_FAILED`，危害是**死信接线静默不存在**，见 `:39-43` 的注释与实测）。

## 7. 普通订单取消的投递/消费契约（2026-09-21 BUG-B1 变更后）

| 环节 | 现在的形状 | 证据 |
|---|---|---|
| 投递时机 | `generateOrder` **在事务内**，但延时消息改由 `TransactionSynchronization.afterCommit` 投递 → **下单失败回滚时不留指向不存在订单的取消消息** | `OmsPortalOrderServiceImpl.java:250-255`；实测：清空 TTL 队列后「失败下单」队列 0→0 且 `lock_stock` 0→0，「成功下单」队列 0→1 且 `lock_stock` +数量 |
| 为什么不用 `@TransactionalEventListener` | `:249` 的 `sendDelayMessageCancelOrder(order.getId())` 是**自调用**，注解式事件在自调用上不经代理而不生效；且事件方案要新造 record+listener+publisher 三个构件 | 同上交接文件 §6.4，本轮按定档实现 |
| 第二个投递口 | 会员主动 `POST /order/cancelOrder` → 跨 bean 调用，`checkOrderOwner` 之后直接发（不经 afterCommit，因为这里没有外层事务） | `OmsPortalOrderController.java:52-53` |
| 消费入口 | `CancelOrderReceiver.java:22` 调 `cancelOrder(orderId, **null**)` —— **系统语义，不按会员过滤**。消费线程没有请求上下文，走 1 参版本会先进 `checkOrderOwner` → `getCurrentMember()` → `userDto.getId()` **NPE**，重试 3 次后消息丢失 | 实测回归护栏：`overtime` 调 1 分钟后投递，85 秒内消费完成（订单 93 → status 4、`lock_stock` 归 0、TTL 队列排空）→ 证明「两层归属校验」没有把超时取消路径改死 |
| 载荷 | 仍是 Java 原生序列化的裸 `Long`（§3） | 本轮未改消息格式，只改调用签名 |
