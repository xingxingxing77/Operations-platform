# 批2（C 档）· M-REG：BUG-B1 越权面五条判据固化进回归网（新增 `OwnershipGuardIT`）

时间基准（`date` 原文，+08:00）：04:01:12 见锁空并认领 → 04:06:31 第一次编译失败 → 04:08:17 单类跑绿 → 04:09:16 九类合跑 → 04:11:56 门禁 → 04:1x 收口。
档位 = **C（只要 Docker 引擎，中间件由 Testcontainers 自起）**，业务 JVM 与业务容器全程零起。

## 1. 现象与目标

`docs/testing.md` §6 那张表列着 BUG-B1（越权与资损）的八条判据，2026-09-21 的读数**全部是网关 + 双会员 token 的 curl 黑盒**，一条都没进回归网 —— 也就是把这四处守卫改坏，CI 不会红。
八行里 `paySuccess`/`cancelTimeOutOrder` 的 dev 端点 404 那条已在 `PortalHttpChainIT` 第 5 条进网（§13），本批按队列 `next_run_hint` 领**前五条**：

| §6 行 | 判据 | 本批落点 |
|---|---|---|
| 1 | `GET /order/detail/{B 的订单}` 用 A 的 token → `200 + code:500 订单不属于当前会员` | `orderDetailRejectsForeignMemberButAllowsOwner` |
| 2 | `GET /order/detail/{不存在}` → `code:500 订单不存在`（不再是空明细 + 200） | `missingOrderFailsInsteadOfReturningEmptyDetail` |
| 3 | `POST /order/cancelUserOrder` A 取消 B 的单 → `code:500` 且 B 的 `status` 不变 | `cancelUserOrderCannotTouchForeignOrder` |
| 4 | `POST /order/cancelOrder`（投延时消息）A 投 B 的单 → `code:500` 且**没有产生消息** | `delayCancelMessageIsNotPublishedForForeignOrder` |
| 5 | `POST /cart/update/attr` A 用 B 的 `cartItemId` → `code:500` 且 B 的行 `delete_status` 仍 0 | `cartUpdateAttrDoesNotDeleteForeignCartItem` |

被测守卫（读码定位）：`OmsPortalOrderServiceImpl.checkOrderOwner`（`:261-270`，`detail` 在 `:451`、`cancelOrder(Long)` 在 `:326` 复用它，控制器 `OmsPortalOrderController.java:53` 的 `cancelOrder` 也先调它）与 `OmsCartItemServiceImpl.updateAttr` 的 `andMemberIdEqualTo(...).andDeleteStatusEqualTo(0)`（`:124-131`，`count==0` 直接 return，控制器按 `count>0` 判失败）。

## 2. 排查过程（含实际命令与读数）

### 2.1 环境
- 开工读数：`docker version --format '{{.Server.Version}}'` → **27.5.1**（引擎活着，本批既没起也没停）；`docker ps` → **空**（没有任何容器在跑，也没动别人的）。
- 中间件由 Testcontainers 自起：日志里 `tc.mysql:8.0 ... Container is started (JDBC URL: jdbc:mysql://localhost:64902/mall_it...)`、`tc.redis:7 started in PT0.3883743S`。业务端口 `:8085/:8201/:8080` 一次都没监听。

### 2.2 命令与读数（逐条原文）
1. 单类（不带 argLine，合跑才需要）：
   `mvn -o -pl mall-portal test "-Dtest=OwnershipGuardIT" -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false`
   → `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 45.09 s`、`BUILD SUCCESS`（04:08:17 → 04:09:14）。
2. 九类合跑（`*IT` 现在含本批新类）：
   `mvn -o -pl mall-portal test "-Dtest=*IT" ... "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1"`
   → **`Tests run: 50, Failures: 0, Errors: 0, Skipped: 0` / `Total time: 01:32 min` / BUILD SUCCESS**；逐类 `ContainerSmokeIT 4`、`CouponGuardIT 6`、`OrderStockGuardIT 4`、**`OwnershipGuardIT 5`**、`PaymentCallbackIT 3`、`PortalHttpChainIT 5`、`SeckillConcurrencyIT 14`、`SeckillDisabledIT 1`、`SeckillGuardIT 8` ⇒ **IT 网内 45 → 50**（八类旧数 45 是 M0 那轮实跑值，本批起是九类）。
3. 默认门禁：`mvn -o test` → **73 全绿**（逐模块 **27 / 2 / 13 / 31**，04:11:56 → 04:12:09，`Total time: 11.032 s`）⇒ 新类带 `@Tag("integration")`，没漏进默认网，基线不回退。
4. 残留判据：收口前 `docker ps` → **空**；`docker ps -a --format ... | grep -icE "ryuk|testcontainers"` → **0**。

### 2.3 五条判据各自拿到的读数（不是"跑绿了"一句话）
- 行 1：A 的 token 打 `ORDER_OF_B=997102` → `$.code=500` 且响应体含 `订单不属于当前会员`；**阳性对照**同一条用 B 的 token → `$.code=200` 且响应体含本类造的订单号 `IT-OWN-997102`（证明真从容器库读回来了，不是"链路坏了都回 500"）。
- 行 2：`997999`（从未插入）→ `$.code=500` + 体含 `订单不存在`；对照 A 自己的 `997101` → `$.code=200`。
- 行 3：A 打 B 的单 → `$.code=500` **且回读 DB `status` 仍为 0**；B 打自己的单 → `$.code=200` 且回读 `status=4`。
- 行 4：先取 `mall.order.cancel.ttl` 深度 `before`，A 打 B 的单 → `$.code=500` 且 `queueDepth == before`（**没有产生消息**）；A 打自己的单 → `$.code=200` 且 `queueDepth == before + 1`（**这条正向对照是关键**：没有它，"计数不变"可能只是根本没连上队列）。
- 行 5：A 用 B 的 `cartItemId=997202` 改规格 → `$.code=500` 且回读 B 那行 `delete_status` **仍为 0**；B 自己改 → `$.code=200` 且原行 `delete_status` 变 1（`updateAttr` 是"置删原行 + 新增"语义，正向档把这个形状一起钉住）。

## 3. 根因 / 结论

这批不产出新根因 —— 它产出的是**防止这四条守卫倒退的断言**。三条设计结论值得记下来：

1. **会员态只能由真 `DispatcherServlet` 建立**（`@AutoConfigureMockMvc` + `/sso/login` + `Authorization: Bearer`），所以本类 5 条里有 8 次真登录；`RequestContextHolder` 那条路 09-22 已被实测否决（§5 更正段）。
2. **队列深度问 `RabbitAdmin.getQueueInfo`，不要自己开原生连接做 passive declare**：监听容器按 `auto-startup=false` 关着，队列是 Spring 在自己那条连接上声明的；自己另开一条连接去 passive declare 会在"还没声明过"的时候直接 404，把判据读成工装坏。
3. **夹具只用显式 id 插两行订单、不经 HTTP 建单** ⇒ 既满足"号段守卫"（`@AfterEach` 按 id + `member_id` 双条件删净），又不像 `SeckillConcurrencyIT` 那样把 `oms_order` 的 AUTO_INCREMENT 顶进 98 万段。

## 4. 三分法标注

- ✅ **已修并实测（本批 = 已固化并实测）**：§6 行 1/2/3/4/5 五条 → 进网 5 条断言，单类 **5/5**、九类合跑 **50/50**、门禁 **73** 不回退。
- ⬜ **未做（不是没做完，是有意留下批）**：§6 还剩两行 ——
  ① `POST /member/readHistory/delete` 的删除归属：`MemberReadHistory` 是 `@Document`（Mongo），而 `PortalItMiddleware` 只起 mysql/redis/rabbitmq 三台 ⇒ **要么给 IT 加 Mongo 容器（依赖与镜像都得现场确认），要么按「故意不写期望为负」结案**，不属本批 C 档容量；
  ② 满减三件 649/699/649 分摊 `=120.00`：本批在 `document/sql/mall.sql` 里查到 `pms_product_full_reduction` 种子只有 `product_id` 7/8/9（100 减 20），**商品 28 那组「1000 减 120」不在种子里** ⇒ 要走这条得自己造 promotion + 三档 SKU + 三行购物车夹具，属独立一件（时间盒内没塞，写进 `next_run_hint`）。
- ⚪ **不是代码问题（我自己造成的两次工具级失败，照实记）**：
  ① 第一次编译失败：凭印象写了 `AmqpAdmin.getQueueNames()`（该接口在这个版本上没有这个方法，`找不到符号`，04:06:31）；
  ② 第二次编译失败：把 `QueueInformation` 导成了 `com.rabbitmq.client.QueueInformation`（真身在 `org.springframework.amqp.core`，04:07:20）。
  两次都是 8 秒内由 `mvn` 报出来的，没有伪装成被测系统的缺陷；改成 `RabbitAdmin.getQueueInfo` 后一次跑绿。
- ⚠️ **一处账面欠账没偷偷补**：`docs/testing.md` §6 的「其余七条仍在网外」现在应为「五已入网、二未固化」，但那份文件挂着别的会话的未提交 hunk（`git diff --numstat` = 48/2）⇒ **本轮不碰它**，翻面留给它的 owner 或队列 §2.5 的账面目的一批（与批1 对 §5 表的处置同口径）。

## 5. 环境与残留

- **已全停**：本批没有起过任何业务 JVM / 业务容器；Testcontainers 的 mysql/redis/rabbitmq 由框架随 JVM 退出回收，收口复核 `docker ps` 输出为**空**、`ryuk|testcontainers` 名称匹配 **0**、Docker 引擎**未动**（也没停，供下一批用）。
- 数据残留：**零**。夹具（2 会员 + 2 订单 + 2 购物车行）在 `@AfterEach` 按 id 与 `member_id` 双条件删除；唯一留在容器实例里的是那条延时消息 —— 它在 Testcontainers 的 rabbit 实例内，实例已随进程销毁，**共享库一条都没连**。
- 锁：`plan/.automation.lock` owner `auto-session-20260923-0400`，收口时删除。

## 6. 文档与提交

- 新增（唯一代码面）：`mall-portal/src/test/java/com/dev/mall/portal/it/OwnershipGuardIT.java`（5 条断言，零生产代码改动）。
- 本份日志 + `logs/README.md` 索引行（索引文件在别会话手里 ⇒ **只加行、不代提交**）。
- 提交：`a487b1d`（`git diff --cached --numstat` = 日志 75/0 + `OwnershipGuardIT.java` 267/0，secret-scan 通过）—— 只 add 本轮自己的两个文件；`logs/README.md` 只加了索引行、**不代提交**（该文件挂着别会话的 hunk）。
- 时间盒用量：动手 04:01:12 认领 → 04:12:09 末次判据/门禁读数 = **11 分钟**，写账与提交到 04:17:34 释锁 = **16 分 22 秒**（含收口 ≤50 分钟硬盒还剩 ~34 分钟）；**未跨档**（全程 C 档，没起业务服务）。收口复核：`docker ps` 运行中容器 **0**、`tasklist` 里 `java.exe` **0**。
