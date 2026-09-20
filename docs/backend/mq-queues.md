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
- ⚠️ 推理，未验：per-message TTL 的过期回收由队头驱动，同一队列混投**不同**延迟值时会出现队头阻塞（后面的短延迟消息要等队头到期）。当前同队列只有一档延迟 → 不显现。要支持多档延迟：换 `rabbitmq_delayed_message_exchange` 插件，或按档分队列。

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

`SeckillPreheatTask.java:64` 每 `seckill.cancel-sweep-ms`（`application.yml:102`，60s）扫 `selectUnpaidExpired(orderOvertimeMs)`，把超时未付的秒杀单直接走取消，与 MQ 路径共用同一幂等入口 → **broker 挂了或被回收也不会永久占库存**。重复执行零变化。证据：`logs/2026-09-20-seckill-comment-payment.md`。

## 6. 已知限制

1. DLX/TTL 等**队列参数建后不可改**：改 `QueueEnum` 里的名字或映射，必须先手工删旧队列再启动，否则 Spring 声明期报 `PRECONDITION_FAILED` 并让应用启动失败。⚠️ 未验（本轮未做删队列实验）。
2. 无 `x-delayed-message` 插件，延迟精度受队头轮询与 broker 停止窗口影响。
3. 主队列未配 DLX，耗尽即丢（见 §4）。
