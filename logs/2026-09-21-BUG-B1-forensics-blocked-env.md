# 2026-09-21 BUG-B1 前置取证轮（环境阻塞，零代码改动）

- **时间**：开工 `date` 实测 **12:00:18**；收尾实测见文末。时区 +08:00。
- **阶段**：阶段 0 缺陷处置 · **BUG-B1 越权与资损**（队列 cursor 不变）。
- **本轮性质**：**环境阻塞 → 转只读取证**。`git status --short` 开工时仅 `?? .workbuddy/`（不是我建的），全程未碰任何业务代码。

## 1. 现象：环境起不来，BUG-B1 无法验证

按 `docs/operations/runbook.md` §1 起环境：

```
Start-Process "E:\Docker\Docker Desktop.exe"   → docker version → server=27.5.1（引擎就绪）
docker ps → milk-tea-redis / milk-tea-mysql / milk-tea-nacos  全部 Up（10 秒前自愈拉起）
           mall-*  全部 Exited
docker start mall-nacos mall-redis mall-mysql
  Error: Bind for 0.0.0.0:8850 failed: port is already allocated   (mall-nacos)
  Error: Bind for 0.0.0.0:6380 failed: port is already allocated   (mall-redis)
  Error: Bind for 0.0.0.0:3307 failed: port is already allocated   (mall-mysql)
  Error: failed to start containers: mall-nacos, mall-redis, mall-mysql   exit=1
docker start mall-rabbitmq → Up (healthy)  exit=0     ← 唯一不冲突的一台
netstat -ano -p tcp | grep LISTENING | grep -E ":8848|:9848|:6380|:3307" → 四个端口同属 PID 32072（Docker 代理）
```

**这是 `error/2026-09-21-...milk-tea抢宿主端口...` 记录的第二次复发**，处置边界命中 → 本轮**没有**停别人的容器（禁止清单），转只读工作。§0 的 nacos 三对端口是新事实，已回写 `error/` §6 与 `runbook` §0。

## 2. 排查过程与结论：**三条被推翻/修正的前提**（本轮主要产出）

### 2.1 已修并实测（指"已查实并改正文档"，非改代码）

**(a) 「全仓无 `@RestControllerAdvice`」是错的 —— 影响 T-40 定性与 B1 全部判据**

- 起点是纯偶然：读 `mall-common/.../exception/` 目录为了确认 `Asserts.fail` 抛的异常类型，`ls` 出来一个 `GlobalExceptionHandler.java`，与四处文档的「无兜底」陈述冲突，于是取证到底。
- 证据链：`GlobalExceptionHandler.java:15-16` 是 `@ControllerAdvice public class`；`grep -rn "ComponentScan" --include=*.java .` → **全仓 0 命中**，但 `MallPortalApplication.java:10` 写的是 `@SpringBootApplication(scanBasePackages = "com.dev.mall")` → **portal 扫得到它**。`mall-admin` 的启动类就在 `com.dev.mall` 包（`MallAdminApplication.java:13` 裸 `@SpringBootApplication`）→ 同样生效。`mall-search` 在 `com.dev.mall.search` + 裸注解 → **不生效**。
- 最后一环靠交叉印证：`docs/api/search.md:87` 早就写了 mall-search「不扩 `@SpringBootApplication` 的扫描面（扩了会把 mall-common 的 `GlobalExceptionHandler`、`RedisServiceImpl` 一起拉进来）」—— **它默认「不扩就扫不到」，与我的包路径分析完全一致**，两侧互证。
- 结论：`T-40` 的正确表述是「**兜底只覆盖 `ApiException` + 两类校验异常（`:19,28,42`），缺 `NotLoginException` 与未知异常**」，不是「无兜底」。P2 与归属（BUG-B6）不变。**Q1 那轮记的「未登录直连 :8085 返回 HTTP 500」现象本身没错**，错的只是给它的解释。
- **对 B1 的直接影响**：`checkOrderOwner` 的 `Asserts.fail` 会被这个 advice 接住 → 越权拒绝的形态是 **HTTP 200 + body `code:500`（`ResultCode.FAILED(500)`）+ 断言文本**。若照旧认知写成「预期 HTTP 401/403」，八条验收会全部误判。已把这条写进交接 §2 第 1 条。
- 文档已改正：`docs/decisions.md:181`、`docs/security-review.md:55`、`plan/automation-queue.md`（Q1 段 + T-40 行）。

**(b) T-01~T-08 八条逐条一手化，并把「🔍二手」项升级或限定**

| 项 | 原判 | 一手实测 |
|---|---|---|
| T-01 | ✅一手 | **成立**。`ServiceImpl.detail:411-421` 无归属比对；controller `:87-90` 也没调 `checkOrderOwner`。附带查出：**id 不存在时返回 `code:200` + 全 null 空明细**（`BeanUtil.copyProperties(null, …)`） |
| T-02 | ✅一手 | **成立**（`:316` 条件无 memberId、方法无 `@Transactional`）。但**修法不能照 T-01**，见 §2.2 |
| T-03 | 🔍二手 | **升级为成立**：`Controller:64-70` → `ServiceImpl:343-350` → `CancelOrderSender`（全文核对） → `CancelOrderReceiver:22` 调的就是 T-02 那个 `cancelOrder`。**且推出一条原文没写的结论**：T-02 若只改 controller，**MQ 路径完全绕过**，必须两层都补 |
| T-04 | 🔍二手（原注「已核实区间内无 @Transactional」） | **成立且步骤计数逐条对上**：`:167 lockStock → :226 insert order → :231 insertList → :234 updateCouponStatus → :242 updateIntegration → :245 deleteCartItemList → :247 sendDelayMessage`。调用方只有 `Controller:43`（`grep "generateOrder("` 已排他）→ 代理有效 |
| T-05 | 🔍二手 | **表述要改**：controller `:51` **已有** `checkOrderOwner` → 越权不成立；真缺陷是「**本人免付即置已支付并真实扣库存**」（`:279 updateSkuStock`）。属"免付开关"不是越权 |
| T-06 | 🔍二手 | **成立，范围不升级**：`updateAttr:117-128` 按主键软删无 memberId。我一度怀疑 `add(cartItem)` 会往他人车里塞商品 → **读 `add()` 后自己否掉**（第一行 `setMemberId(currentMember.getId())` 覆写请求体）。另查出**原文没有的第二处缺陷**：`:127` 硬编码 `return 1`，controller 靠 `count>0` 判成功 → 加条件更新后不改返回值就会出现「越权失败但前端提示成功」 |
| T-07 | 🔍二手 | **成立 + 第二处撒谎**：`delete:39-49` 无 memberId（造壳对象 `deleteAll`），且 `return ids.size()` 与真实删除数无关。对照同文件 `list:52-56`/`clear:59-62` 都带 memberId → 确认是遗漏 |
| T-08 | 🔍二手 | **成立且当前种子数据即可达**：`:94` `divide(totalAmount, HALF_EVEN)` 无 scale、除数可 0。可达性证据：`getProductFullReduction:184` 的匹配式 `totalAmount.subtract(fullPrice).intValue()>=0`，而 `document/sql/mall.sql` 里 **9 条 `full_price=0.00`**（行 1534-1542，商品 22/24/23/36/35/30/31/32/33）→ 门槛 0 恒匹配 → `totalAmount=0` 即 `ArithmeticException` |

**(c) `runbook` §4 的 B1 最小服务集漏了 mongo**

`MemberReadHistoryServiceImpl` 注入的是 `MemberReadHistoryRepository`（Spring Data Mongo），`domain/MemberReadHistory.java:10` 是 `@Document` → **T-07 不启 `mall-mongo` 根本跑不通**，而 §4 那行把 mongo 写在「明确不用开」。已改 §4。

### 2.2 查出的三条会决定修法形态的硬约束（写码前必须知道，否则改对一半）

1. **`cancelOrder` 有两个语义不同的调用方**：`Controller:96`（HTTP，有会员上下文）与 `CancelOrderReceiver:22`（`@RabbitListener`，**无请求上下文**）。而 `UmsMemberServiceImpl.getCurrentMember()` 第一行 `StpMemberUtil.getSession().get(...)` 拿到 `userDto` 后**直接 `.getId()` 无判空** → 把归属校验塞进 `cancelOrder` 内部会在消费线程 NPE，**等于把超时自动取消改死**。→ 归属守卫必须走「HTTP 层 + `(orderId, memberId)` 重载」两处，接口签名要动 `OmsPortalOrderService.java:49`。
2. **T-04 加事务会把 `:247` 的 MQ 投递圈进事务** → 「回滚了但延时消息已发出」。修法：`TransactionSynchronizationManager` 的 `afterCommit`（全仓无 `@TransactionalEventListener` 先例，不为此新造事件层）。
3. **T-05 的「下线」这一支不可行**：`mall-app-web/src/apis/order.ts:75-81` 定义了 `payOrderSuccessAPI`，`src/pages/money/pay.vue:41` 的 `USE_ALIPAY = VITE_USE_ALIPAY === 'true'` 为 false 时，`:100-104` **就是拿 `/order/paySuccess` 当支付主路径**。而支付宝沙箱凭据仍在「等外部材料」（队列拍板 B1）→ **直接下线会让 dev 环境无法完成任何支付、H5/小程序实测全断**。→ 按 prompt 的「产品口径先问用户」，本项转**待用户二选一**（推荐 profile 门控），不自行定。

### 2.3 已修未实测

- 无。本轮零代码改动，因此没有任何「改了但没验」的项 —— 这点写清楚，避免被读成"已交付 B1"。

## 3. 不是代码问题（环境/工具造成的）

| 症状 | 真因 |
|---|---|
| `docker start mall-*` 报 `port is already allocated` | 隔壁项目容器 `unless-stopped` 自愈抢端口（§1）。**mall 自身没坏** |
| 一度以为「只有 redis/mysql 冲突」 | 第一次记录时 `mall-nacos` 抢赢了，冲突面被低估成 2 台 → 本轮实测是 3 台 6 个端口 |
| `MemberReadHistory` 相关接口需要 Mongo | 不是缺陷，是 §4 最小集写漏（已在 §2.1(c) 更正） |

## 4. 本轮自纠

1. **一条我自己刚冒出的错误假设，靠读码当场否掉**：看到 `updateAttr` 里 `cartItem.setId(null); add(cartItem)`，我判断「请求体的 memberId 会被原样写进新行 = 可往他人购物车塞商品」并准备写成"影响面升级"。**读 `add()` 第一行才发现服务端覆写了 memberId** → 结论撤回，范围保持原文。教训：**`@RequestBody` 直接收实体不等于字段可信度未定义，必须逐个字段看服务端有没有覆写**，不能凭"body 进来的"就下升级结论。
2. 一次工具调用失败：想直接 Edit `docs/decisions.md` 时被「File has not been read yet」挡下（我先前只用 `sed` 看过局部）。按工具规则先 `Read` 再 `Edit`。

## 5. 产出与相关提交

| 产出 | 位置 |
|---|---|
| 阻塞登记 + 冲突面修正 | `error/2026-09-21-阶段0前-mall与milk-tea抢宿主端口6380-3307.md` §6（追加，不新建重复文件） |
| **本轮主交付：B1 实施蓝图** | `plan/2026-09-21-会话交接-BUG-B1越权与资损实施.md`（§0 环境 / §1 三条推翻的前提 / §2 判据前提 / §3 T-01~T-08 逐条修法与验收 / §4 落盘顺序） |
| runbook 两处更正 | `docs/operations/runbook.md` §0（3 台冲突）、§4（B1 加 mongo） |
| Advice 错陈述更正 | `docs/decisions.md:181`、`docs/security-review.md:55` |
| 队列回写 | `plan/automation-queue.md`：状态头 `last_result: blocked-env-port-conflict`、cursor 仍 `BUG-B1`、顶部漂移段新增一条、变更日志追加 |

**下一轮起点**：用户解掉端口 → 按交接 §4 的顺序一次写完八条 → 起 gateway+portal 跑 §3 的验收。**不要重读总计划第零部分再判一遍**（§1 三条前提已改正）。

---

## 6. 13:0x 追加：同一 prompt 二次注入本会话 → 判重后只做「未完成的收尾」；阻塞仍未解 → 改做第二次静态复核

- **判重结果**：`date` 实测 13:00:20，`git log --oneline -2` 顶部仍是本轮自己的 `a019ce9`、`git status --short` 只有 `?? .workbuddy/`（不是我建的）、`plan/.automation.lock` 已不存在 → **上一轮六件套已完整收口**，同一份 prompt 再次注入**同一个仍在跑的会话**（正是铁律 16 记过的「merged 模式下看起来像不断重试」）。→ 本轮**不重读文档、不重做已改文件**，只复核「阻塞是否已解」。
- **阻塞未解（实测）**：`docker ps -a` → `milk-tea-redis/milk-tea-mysql/milk-tea-nacos` 仍 `Up 59 minutes` 并持有 6380/3307/8848/9848/8850，`mall-redis/mall-mysql/mall-nacos` 仍 `Exited`。按「绝不允许绕过验证继续改代码」→ **BUG-B1 继续 blocked，八条一行代码没写**。
- 另：本轮把 `mall-rabbitmq`（唯一不冲突那台）起过又 `docker stop` 停回，避免 16GB 机器空占内存。

### 6.1 新查出 `T-41`：任意登录会员可触发**全站**超时订单取消 🔴P0

- 链条：**`OrderTimeOutCancelTask.java:13` 是 `//@Component`（被注释掉）** → 该类不是 bean → `:23` 的 `@Scheduled(cron = "0 0/10 * ? * ?")` **永远不会自己跑** → `grep -rn "cancelTimeOutOrder"` 剩下的唯一活入口是 **`OmsPortalOrderController.java:56-61` 的 `POST /mall-portal/order/cancelTimeOutOrder`**。
- 后果（`OmsPortalOrderServiceImpl:283-310`）：扫全站超时单 → `:297 updateOrderStatus(ids,4)` 一次把**所有人**的单置 4 → 循环里 `:300` 解锁库存 / `:302` 放券 / `:304-307` 退积分；**无 `@Transactional`**，且 `:305-306` 对 `getById(...)` 的结果不判空就取 `getIntegration()` → 中途 NPE 即留下「状态已 4、库存/券/积分未退」的**不可自愈半更新**（比 T-02 更宽，因为它一次动全站）。
- **归类**：与 `T-05` 同形（系统/运维动作挂在会员接口上）→ 建议并入 BUG-B1，口径与 T-05 **一并请用户拍板**。无条件要补的两件：`@Transactional` + 判空。⚠️ **全部读码结论，未实测**。

### 6.2 收紧三条边界（原本「下一轮要先查」的，本轮查完）

1. **`@Transactional` 不修超卖**（T-04 定性收口）：`lockStock` **不走 XML**，是 `selectByPrimaryKey` → `setLockStock(读到的值 + quantity)` → `updateByPrimaryKeySelective` 的**读-改-写绝对值赋值**；而 `hasStock` 判的 `realStock` 又来自同请求内 `OmsPromotionServiceImpl:73/96` 的快照。⇒ 加事务只保证「不留库存已锁无订单」，**并发丢失更新仍在 → `T-24`（BUG-B4）独立成立**，交付时**不许写成"下单库存已一致"**。
2. **`afterCommit` 选型定档**：`sendDelayMessageCancelOrder(order.getId())`（`:247`）是**自调用**，任何事务同步注解放它身上都会被代理漏掉 → 用 `TransactionSynchronizationManager.registerSynchronization(...)`，不新造 record + listener + publisher 三个构件。
3. **T-07 确切签名**：`MemberReadHistoryRepository` 现在只有 `findByMemberIdOrderByCreateTimeDesc` 与 `deleteAllByMemberId` 两个派生方法 → 按同款命名加 `long deleteAllByMemberIdAndIdIn(Long, List<String>)`；⚠️ 它是否真返回删除条数**必须实测**（不返回就退回「先查再删」）。
   - 附带防遗漏（不属 B1）：`PortalOrderDao.xml:50-67 updateSkuStock` 与 `:77-89 releaseSkuStockLock` 都是正确的**相对更新**写法，但 `WHERE` 只有 `id IN (...)`、**无 `stock >= qty` 守卫** → 并发可把 `stock`/`lock_stock` 写成负数 → 归 T-24 / Q5 的 `PaymentCallbackIT`。

### 6.3 本轮自纠（三处凭印象，全部被自己的命令当场打回）

1. 我准备引用「portal 本来就有 `DateLogAspect` 切面先例」（来源是队列对 `docs/testing.md` §5.1 的转述）→ `find . -name "DateLogAspect.java"` **零命中**，`grep -rl "@Aspect"` 全仓只有 `mall-common/.../log/WebLogAspect.java` 一个。**从文档转述来的"先例"不算证据。** 反向结论也值得记：`WebLogAspect` 是唯一切面且 portal/admin 扫 `com.dev.mall` 会装配它 → `T-37`/`T-38` 的前提交切面确实作用在 portal 上，别以为 portal 没日志切面。
2. 我看到 `OrderTimeOutCancelTask:23` 的 `@Scheduled` 就把它当活任务，正要把「10 分钟一次的并发扫描会干扰 B1 判据」写成验证注意事项 → 读到 `:13` 的 `//@Component` 才知道类根本没进容器。**若没纠正就会漏掉 T-41**（恰因定时器是死的，全站取消才只剩会员接口这一个入口）。提炼：**看到 `@Scheduled`/`@Async`/`@Transactional` 先确认宿主类是不是 bean**。
3. 一次白跑：按 `id="updateLockStock"` 去 `PortalOrderDao.xml` 找 SQL —— **该 id 不存在**（该文件的 `<update>` 只有 `updateSkuStock`/`updateOrderStatus`/`releaseSkuStockLock` 三个）。规则：**写「某 SQL 在哪」之前先 `grep -n "<update id=\|<select id="` 列全量，别猜 id**（与 §2.1 的 `updateLockStock` 假设是同一个错的两半）。
