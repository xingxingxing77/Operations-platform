# 开发日志 2026-09-19 20:14 ~ 2026-09-20 04:40（+08:00）

覆盖：阶段一秒杀下单链路、阶段二商品评价、阶段三支付回调加固与退款、阶段七评价前端。
时间来源：git 提交时间、服务启动日志、surefire 报告文件名、命令输出。相关提交（mall-dev dev 分支）：
`7348782` → `70b16ea` `d23a0bb` `9216272` `08b5af4` `556f842` `481d66f` `f82282d` `8919ae5` `819ed1c`；
mall-app-web master：`1befcf4`、`12917b3`。

---

## 1. dev 分支自我分叉：一笔内容完全相同的提交 + 它的 revert

- **时间**：2026-09-19 20:14:37 / 20:29:36（提交时间），远端同内容提交 `7348782` 时间为 20:34:19。
- **现象**：`git status` 报 `dev` 与 `origin/dev` 分叉：本地 ahead 2、behind 1；本地工作树内容与 `master` 完全一致，等于把已推送的配置清理撤销了。
- **排查**：`git log --oneline --graph --all` 看出两条链并行；`git diff --stat a9a9e2c 7348782` **输出为空** → 两笔提交 tree 完全相同；`git reflog --date=iso` 显示顺序是「commit 7348782 → commit (amend) → revert」，即先推送、再 amend 改提交日期（为了让日期单调）、最后又 revert 了远端那笔。
- **根因**：为了修提交日期做了 amend，导致与已推送历史分叉；随后的 revert 又把真实改动撤回。净结果：历史脏、内容退回。
- **解决方案**：先打备份 tag `backup/dev-55f2bb0-note-20260919` 记住被丢弃的两个 SHA，再 `git reset --hard origin/dev` 让本地对齐远端。**没有强推、没有重写已推送历史**，远端一字未动。
- **效果**：`## dev...origin/dev` 无 ahead/behind，`git diff master dev` 由「空」恢复为「有那笔清理」，日期重新单调（19:52 → 20:06 → 20:34）。已实测。
- **附带结论**：AskUserQuestion 选项文字里带「授权」二字**不被 Auto 模式 classifier 认可**，起容器仍需用户正文明文确认（本次由用户自己启动）。

## 2. 网关白名单收窄「改了没用」——鉴权模型只覆盖两个前缀

- **时间**：2026-09-19 21:0x。
- **现象**：把 `/mall-search/**` 从网关白名单去掉后，匿名 `POST /mall-search/esProduct/importAll` 仍然进得到路由层（503），没有 401。
- **排查**：读 `mall-gateway/.../config/SaTokenConfig.java`，发现 `setAuth` 里只有 `SaRouter.match("/mall-portal/**")` 与 `/mall-admin/**` 两条登录校验；其余路径落到「用 Redis 里的 PATH_RESOURCE_MAP 匹配权限」，匹配不到就是空集合 → **直接放行**。也就是说白名单外不等于要登录。
- **根因**：鉴权是「前缀白名单式」实现，非 `mall-portal`/`mall-admin` 前缀的服务（mall-search、mall-demo、网关自身 actuator）历史上完全无校验。
- **解决方案**：`SaTokenConfig` 增加兜底 `SaRouter.match("/mall-search/**", "/mall-demo/**", r -> StpUtil.checkLogin()).stop();`。`/actuator/**` **不能**同样处理——Boot Admin 的 client 在各服务上，撤了会断监控采集；改为把 6 个模块的 `env`/`configprops` `show-values: always → never`，从源头掐掉明文回显。
- **效果（实测）**：匿名 `importAll` 返回 body `{"code":401}`，带 token 才进路由（503 只因 mall-search 未起）；`GET :8201/actuator/env` 全部 `"value":"******"`；并确认 Nacos 的 `mall-gateway-dev.yaml` 里没有 `secure.ignore.urls`，本地 yml 才是事实来源。

## 3. 秒杀专区「N/A」有两半根因，只修数据会复发

- **时间**：2026-09-19 22:2x 起，修到 2026-09-20。
- **现象**：H5 首页秒杀专区显示「下一场 N/A 开始」，商品价与原价一致。
- **排查**：① `GET :8201/mall-portal/home/content` → `homeFlashPromotion` 是 **`{}`**（非 null）；② `HomeServiceImpl.getHomeFlashPromotion()` 逻辑：取不到活动/场次时返回**字段全空的非空对象**；③ 模板是 `v-if="homeFlashPromotion"` → 空对象为真，区块照渲染；④ `formatTime(null)` 输出 `N/A`；⑤ DB 侧 `select ... from sms_flash_promotion where status=1 and start_date<=curdate() and end_date>=curdate()` → 唯一活动 `id=14` 窗口是 2022-11-09~2023-12-31，已过期。
- **根因**：数据（活动日期窗口过期）**加上**前端（空对象判定）两处。另外 `sms_flash_promotion_product_relation` 47 行里 41 行的 `flash_promotion_price/count/limit` 为 NULL，所以秒杀价回退成原价。
- **解决方案**：① `UPDATE sms_flash_promotion SET start_date='2026-09-01', end_date='2026-12-31' WHERE id=14`；② 前端改成「`productList` 非空才算有场次」，「下一场」那行单独加 `v-if="nextStartTime"`（当天最后一个场次之后本就没有下一场）；③ `document/sql/seed-seckill-relation.sql` 按「促销价（无则原价）× 0.9 / 每场 100 件 / 每人限购 1 件」补齐空值（限购取 1 是为了跟 `oms_seckill_purchase` 的唯一索引一致）。
- **效果（实测）**：场次内 `homeFlashPromotion.productList` 有 5 件、倒计时 `00:44:00`/`01:46:46` 与真实剩余一致、`N/A` 0 命中；非场次时段整块不渲染。**注**：为在 22:00 之后能验「场次内」这条路径，临时把场次 7 的 `end_time` 放宽到 23:59:59，测完已还原为 22:00:00。
- **一个被证伪的猜测**：我以为 `java.sql.Time` 序列化成 `1970-01-01T…` 会让倒计时失效；读 `cutDownTime`（`index.vue:252-258`）发现它只取 H/M/S 再 `setHours` 贴到当天，实测数值正确。结论：不是缺陷。

## 4. 计划文档与仓库现状不符的四处（照抄会出错）

| 计划写的 | 实际 | 依据 |
|---|---|---|
| Redis 键前缀 `mall-swarm:seckill:*`（含回滚命令） | `mall-dev:seckill:*` | 缓存命名空间早已由 `db802c9` 改掉；实测键名 `mall-dev:ums:authCode:*` |
| 秒杀扣库存 `stock = stock - n` 且 `lock_stock = lock_stock + n` | 只 `lock_stock += n`（条件 `stock - lock_stock >= n`） | 普通下单是「只锁不扣、支付时才 `stock-n, lock_stock-n`」（`PortalOrderDao.xml:50-68`）；按计划写会**双重扣减**，同一件库存扣两遍 |
| 「时间窗→通行证→限购→库存」四步全进 Lua | 时间窗在 Java，脚本三步 | 同文错误码表把 `-4 时间窗`明确划给 Java 前置，与脚本描述自相矛盾 |
| 验收命令 `POST /seckill/order` | `/seckill/grab` | 接口表已冻结为 `grab` |

## 5. `@RabbitListener` 收到消息却「静默丢弃」——handler 参数类型选错

- **时间**：2026-09-20 00:0x 投消息，00:2x 定位。
- **现象**：`--seckill.order-overtime-ms=3000` 抢单 84 后，订单一直不取消；`mall.seckill.cancel` 队列消费者数为 **0**、无业务日志。
- **排查**：① 先怀疑 broker，`rabbitmqctl -p /mall list_queues` 返回「Listing queues for vhost F:/Git/mall」→ **Git Bash 把 `/mall` 当路径转换了**，加 `export MSYS_NO_PATHCONV=1` 才拿到真数据；② 队列/交换机/绑定/DLX 参数全部正确，消息元数据里能看到 `x-death reason=expired`、`consumerQueue=mall.seckill.cancel` → 消息确实投递并被消费过；③ 抓异常栈：`ListenerExecutionFailedException: Failed to convert message`，随后 `RejectAndDontRequeueRecoverer: Retries exhausted`。
- **根因**：方法参数声明成 `org.springframework.amqp.core.Message` 时，容器默认的 `SimpleMessageConverter` 仍会先把 JSON 体按 Java 序列化反序列化 → 必然失败 → 重试 3 次后按「毒消息」丢弃。表现就是「投成功了但永远没人处理」。
- **解决方案**：改成 `@RabbitHandler public void handle(byte[] body)` 自己用 `ObjectMapper` 解析。**不注册全局 Jackson 转换器**——那会在上线瞬间打断老队列 `mall.order.cancel` 在途的裸 `Long` 消息（计划 §2.3 的兼容性红线）。解析失败记日志丢弃，业务异常才交给重试。
- **效果（实测）**：抢单 84 到期后 → `oms_order.status 0→4`、`lock_stock 1→0`（`stock` 全程不动）、`cancelled 0→1`、Redis 余量 `99→100`、订单缓存删除、限购 Hash 保留；消费者数恢复为 1、队列 0 积压。

## 6. 幂等标记与关单不在同一事务——重投被自己挡住，订单永久卡死

- **时间**：2026-09-20 00:4x（上一条修好后顺手发现）。
- **现象**：消费端 `markCancelled` 返回 0 行就直接 `return false`（当已处理）。但如果进程在「标记 cancelled=1」与「关单 status=4」之间崩溃，重投会永远被这个幂等闸门挡住，订单停在待付款、`lock_stock` 永不归还。
- **排查**：读 `handleTimeoutCancel` 的执行顺序 + 重投实验（management API `localhost:15673`，`mall` 用户带 management 标签，向 `mall.seckill.direct` 以路由键 `mall.seckill.cancel` 重发）。
- **根因**：跨存储的「幂等标记」和「业务变更」没在一个 DB 事务里。
- **解决方案**：三步（`markCancelled`、`cancelSeckillOrder`、`releaseSeckillStock`）合进 `SeckillOrderWriter.applyTimeoutCancel` 的单个 `@Transactional`；关单影响 0 行时抛异常回滚标记，让重投还有机会；Redis 回补与删缓存留在事务提交之后（这段崩溃残留由 `reconcile` 按差值校正）。
- **效果（实测）**：重投同一条消息 → 状态与库存零变化、日志 `processed:false`；单 84/83/82 全部收敛，库里 `order_type=1 and status=0` 计数为 0。

## 7. 「建单成功但延迟消息投递失败」没有兜底（计划里写了，我漏实现）

- **时间**：2026-09-20 00:5x。
- **现象**：单 82 是在 MQ 没起时抢的，`SeckillCancelSender` 当时抛异常被吞（不回滚订单），结果这单永远不会被取消——正是补偿矩阵里「DB 成功、MQ 失败」那一档。
- **排查**：`grep` 计划 §3.1 第 5 条「由兜底定时任务补发」，对照 `SeckillPreheatTask` 确认我根本没实现。
- **解决方案**：新增 `PortalPaymentDao.selectUnpaidExpired` + `@Scheduled(seckill.cancel-sweep-ms:60000)` 扫描「未取消 + 订单仍待付款 + 已超 `order-overtime-ms`」的记录，直接复用同一套消费逻辑（比补发消息更稳，不依赖 broker）。
- **效果（实测）**：重启后一轮扫描内，单 82 被正确关单并回补（`status 0→4`、`lock_stock 1→0`、Redis `99→100`），无需人工重投。

## 8. 重装 mall-common 后，网关报「找不到 UserDto」——我误判了一轮

- **时间**：2026-09-20 00:3x。
- **现象**：管理端所有经网关的带 token 请求都 `code:500`，报文是 `InvalidTypeIdException: Could not resolve type id 'com.dev.mall.common.dto.UserDto' ... SaSession["dataMap"]->ConcurrentHashMap["adminInfo"]`；**直连 mall-admin:8080 完全正常**。
- **排查**：`find . -name UserDto.java` 确认类在 mall-common 源码里、新装的 jar 里也有（`unzip -l`）；据此排除代码问题 → 剩下的差异只有「网关进程启动时用的是旧 jar，而我在它运行期间替换了仓库里的 jar」。
- **根因**：不是代码缺陷，是**旧 jar 句柄被替换**造成的运行态不一致。凡改 `mall-common`/`mall-mbg` 并 `install`，必须重启所有下游服务。
- **解决方案**：重启网关；把这条写进计划 §12 的「运维坑」。
- **效果**：重启后同一条请求 `code:200`，管理端预热/余量接口正常。

## 9. 退款：占位密钥让异常逃出 catch，退款态永久停在 0

- **时间**：2026-09-20 01:14。
- **现象**：`POST /returnApply/27/refund` 返回 Spring 原生 500（不是统一 `CommonResult`），`refund_trade_no=RF27-1` 已落库但 `refund_status` 停在 0。
- **排查**：读 portal 日志：`java.security.InvalidKeyException: DerInputStream.getLength(): lengthTag=11, too big`，且被包成 RuntimeException（不是我捕获的 `AlipayApiException`）。
- **根因**：配置里 `appPrivateKey: your appPrivateKey` 是占位值（P2-13 已知的「打开就会失败」），SDK 抛的是 `InvalidKeyException`，我的 catch 面太窄。
- **解决方案**：`catch (Exception e)` 一律回填 `refund_status=2` 并在日志里带异常类型；单号永不更换，重发在支付宝侧仍是同一笔请求。
- **效果（实测）**：两次调用都返回 `code:200` + `refundStatus:2`，全表 `refund_trade_no is not null` 计数为 1；开关 `alipay.refund.enabled` 恢复默认 false 后再次调用被正确拒绝。**未验**：真实退款成功分支（没有沙箱密钥）。

## 10. 支付落账不幂等 + C 端可替他人订单落账（读码发现，非报错驱动）

- **时间**：2026-09-20 01:2x。
- **现象/风险**：`paySuccess` 原先无条件 `updateByPrimaryKeySelective(status=1)` 再 `updateSkuStock`，重复回调会**二次扣库存**；且两步没有事务。`POST /order/paySuccess?orderId=` 不校验归属，任何登录会员可把别人订单标成已支付并触发扣库存。
- **排查**：读 `OmsPortalOrderServiceImpl:252-263`、`AlipayServiceImpl:69-94`（只有 `rsaCheckV1` + `trade_status` 两项校验，`app_id`/`seller_id`/金额/订单存在/幂等全缺）；`query()` 里 `response` 为 null 时还会 NPE。
- **解决方案**：`PaymentIdempotentGuard` 用 `UPDATE oms_order SET status=1 WHERE id=? AND status=0` 的影响行数抢闸门，只有赢家扣库存；`paySuccess` 加 `@Transactional` 与 detail 判空；新增 `AlipayCallbackVerifier`（纯逻辑）做 app_id/seller_id 可选/金额 `BigDecimal.compareTo`/订单存在校验，任一不过返回 `failure`；主动查单复用同一闸门并修 NPE；服务层新增 `checkOrderOwner` 给 C 端入口调用。
- **效果（实测）**：造单 86 后连调两次 → 第一次 `data:1` 且 SKU98 `stock 86→85`/`lock_stock -23→-24`，第二次 `data:0` 且库存纹丝不动；对他人订单 73 调用被拒「订单不属于当前会员」；伪造 `memberUsername=attacker / orderSn=FAKE / productPrice=99999.99` 的退货申请，落库全被服务端真值覆盖（`test` / 真单号 / `2699.00`）。回调验签通过分支只能靠单测覆盖（无密钥）。

## 11. 我自己写出来的三个低级问题（如实记录）

1. **SCSS 变量凭印象写**：新页面用了 `$main-color`/`$f-view-bg`/`$base-color-red` 和 `@include ellipsis`，本仓实际只有 `$base-color`/`$image-bg-color`/`$uni-color-error` 且无该 mixin；还凭空想写了 `@import '@/styles/style.scss'`（只有 `fonts.scss`）。→ 用 sed 改成真实变量、删掉无效 import。
2. **删样式删成半截选择器**：删 `.forget-section` 时把 new_string 写成 `.confirm-btn {`，留下未闭合选择器；下一步发现即修，随后 `build:h5` 覆盖到。
3. **getter 少写括号**：`properties.getMaxQuantityPerOrder` 当作字段用，编译期即暴露。→ 补 `()`。
4. 教训：**新增前端文件前先 grep 变量/资源是否存在**，不要照别的项目的记忆写。

## 12. 工具/环境造成的「假异常」四例（都花掉了排查时间）

- **`--data-binary @/tmp/c1.json` → curl 读不到文件**：Git Bash 的 `/tmp` 与 Windows 原生 curl 不是同一个路径。→ 先 `pwd -W` 拿真实路径再引用。
- **curl 直接 `-d '{...中文...}'` 得到 HTTP 400**：Git Bash 按 GBK 发出，服务端解不出 UTF-8 JSON，看起来像接口坏了。→ 写 UTF-8 文件再 `--data-binary @文件`。（`rabbitmqctl`/ES 都踩过同一条。）
- **命令串里出现 `//` 被工具直接拒绝**（报「UNC path not allowed」），例如 `sed 's/name="//;s/" //'`。→ 换 python 或改写去掉连续斜杠。
- **`Stop-Process -Id <PID>` 误伤**：Windows PID 复用，我按旧 PID 停进程时把网关一起停了，之后表现为「8201 拒连 / Nacos 只剩 1 个服务」，一度被当成代码问题。→ 一律先 `netstat` 按端口反查当前 PID 再停。
- **内存天花板实锤**：`npm run build:h5` 在「3 个 JVM + 2 个 dev server」时 `Fatal process out of memory` / 退出码 134；停到 2 个 JVM 才 `DONE Build complete.`。网关还留过一个 `hs_err_pid*.log`，内容就是 `Failed to commit metaspace`——之前它「莫名消失」是这个原因，不是代码。

## 13. 测试门禁：`skipTests=true` 让 6 个测试从未执行过

- **现象**：根 pom 第 34 行 `<skipTests>true</skipTests>`，`mvn test` 永远静默通过。
- **排查**：`git ls-files | grep src/test` 实际是 6 个测试类（不是记录里说的 7 个），且**全是 `@SpringBootTest`**，没有一个不依赖中间件。
- **方案**：删该属性，改 surefire `excludedGroups=integration`，6 个上下文测试打 `@Tag("integration")`；新写的 `SeckillContractTest`(4)、`CommentGradeTest`(2)、`AlipayCallbackGuardTest`(7)、`AlipayRefundServiceTest`(3) 全部是不依赖环境的单测。
- **效果**：`mvn -o test` 退出码 0、真实执行 16 条单测 0 失败；加 `-Dtest.excludedGroups=` 时网关上下文测试确实启动并因 Nacos 未就绪失败，证明标签分流有效。

## 14. 环境快照与残留（供下次接手核对）

- 在跑：`mall-mysql`(3307) `mall-redis`(6380) `mall-nacos`(8848) `mall-rabbitmq`(5673，管理端口宿主 **15673**)，宿主进程 gateway(8201)、portal(8085)；`mall-admin` 与两个 dev server 已停。
- 数据改动（有意保留）：活动 14 日期窗口 → 2026-09-01~12-31；relation 41 行秒杀字段已按 §3 的规则补值；新表 `oms_seckill_purchase`、`oms_seckill_stock_audit`；`pms_comment` 加 `member_id`/`order_item_id`；`oms_order_return_apply` 加 3 列。
- 测试残留：订单 82/83/84（秒杀，均已取消）、订单 86（已支付）+ 其退货申请 27（`refund_status=2`）、商品 26 的评价 1 条、后台账号 `devadmin`（role 5 超管）、预热审计 3 行。`mall.sql` 自带的订单 73（SKU201 `lock_stock=1`）**不是**我们的残留，未动。
- 未推送：`dev` 领先 `origin/dev` 若干笔（00:26 期间有人 push 过一次，远端已到 `481d66f`）；按用户指示推送不由我管。

## 15. 阶段四：「Docker Hub 不可达所以拿不到观测镜像」这条结论被推翻

- **时间**：2026-09-20 04:5x ~ 05:2x（+08:00，取自 zipkin 容器 uptime 与服务启动日志）。
- **现象**：按记忆与计划 §2.7/§3.4 的判断，Zipkin 镜像本地没有、Docker Hub 直连不可达 → 阶段四只能走「只留 traceparent + 日志 traceId」的退化路径。
- **排查**：`docker manifest inspect openzipkin/zipkin:3` 超时（exit 124，确实不可达）；但本机 milk-tea 等栈一直在用 `docker.1ms.run/...` 前缀 → 说明**不是没有镜像通道，而是直连域名被挡**。改试 `docker pull docker.1ms.run/openzipkin/zipkin:3`。
- **第一次尝试的坑**：300s 超时被 `timeout` 打断（exit 124），日志里层已全部 `Download complete`，只差解压 → 不要据此判定失败。第二次给足 480s 直接成功（393MB）。
- **根因**：把「registry-1.docker.io 不可达」当成了「拉不到任何镜像」，规划时没试镜像站前缀。**结论要改**：拉镜像先试 `docker.1ms.run/<org>/<image>:<tag>`，成功后 `docker tag` 回短名，配置里仍写短名。
- **解决方案**：
  1. `docker tag docker.1ms.run/openzipkin/zipkin:3 openzipkin/zipkin:3`，用 `-Xmx512m` 起容器（9411），并新增 `document/docker/docker-compose-observability.yml`（profile 化，只含 zipkin，不动上游那份 compose）。
  2. mall-gateway 与 mall-portal 各加 `micrometer-tracing-bridge-brave` + `zipkin-reporter-brave`（版本由 Boot 3.5 BOM 管；离线 `-o` 编译通过，说明传递依赖全在本地仓库）。**网关必须一起加**，否则 gateway→portal 第一跳就断链。
  3. 两个模块加 `management.tracing.sampling.probability=1.0`、`management.zipkin.tracing.endpoint`、`logging.pattern.level`（带 traceId/spanId）。日志配置无需动 `mall-common/logback-spring.xml`，它 include 的是 Boot defaults。
- **效果（实测）**：`/api/v2/services` → `["mall-gateway","mall-portal"]`；portal 日志出现 `[mall-portal,6aaf6eff8a1accbf…,e1c38c85…]`；造 6 次请求后 `/api/v2/dependencies?endTs=…&lookback=…` → `[{"parent":"mall-gateway","child":"mall-portal","callCount":6}]`，即跨服务链路连续。**退化路径不再需要**；Sentinel 的 dashboard 仍缺（同类镜像问题，下一步同样用镜像站试 `docker.1ms.run/bldos/sentinel-dashboard` 之类）。
- **我自己写错的两条探测命令**（不是产品问题，但浪费时间）：① 从网关启动日志里 grep 32 位 traceId —— 启动期没有 trace 上下文，`%X{traceId:-}` 输出空，取到空串导致后面 URL 拼成 `/api/v2/traces/` 报 JSON 解析错；② `/api/v2/dependencies` 少了必填的 `endTs`。判据应以 Zipkin 的 services/dependencies 为准，不要从启动日志反查。

## 16. Sentinel dashboard「三路全断、拿不到镜像」也被推翻

- **时间**：2026-09-20 05:3x ~ 05:5x。
- **现象/旧结论**：记忆里写 `sentinel-dashboard` 阿里云 Maven 404 + 无镜像 + GitHub 不通 → 只能走「无 dashboard」的 spike 判据。
- **排查**：先用 `docker manifest inspect` 探四个候选名，全部非 0 退出（124 超时 / 1 not found）——**这个探测方式本身不可靠**：上一条记录里 zipkin 的 `manifest inspect` 同样超时，但 `docker pull` 成功。于是直接 `docker pull docker.1ms.run/bladex/sentinel-dashboard:1.8.9`：第一次 420s 超时（所有层 `Download complete`，卡在解压），第二次给满 600s → `pull_exit=0`，530MB。
- **根因**：两个独立错误叠加 —— ① 把「Docker Hub 直连域名不可达」当成「拿不到任何镜像」；② 用 `manifest inspect` 判存在性 + 给 `docker pull` 的超时太短（解压 500MB 层需要几分钟，124 不代表失败）。
- **解决方案**：`docker tag` 回短名 `bladex/sentinel-dashboard:1.8.9`，以 `-Xms128m -Xmx256m` 起在 8858，并把它作为 profile 化服务写进 `document/docker/docker-compose-observability.yml`（不改上游那份 compose）。
- **效果（实测）**：`root=200`；`/version` → `{"success":true,...,"data":"1.8.9"}`（与我们客户端 1.8.9 对齐）；`/api/cluster/server/info` 返回 success。**结论变更**：Sentinel 不再只能走「无 dashboard」判据，观测面可用；剩下的是 mall-portal 侧接入（依赖 + Nacos 规则数据源 + 限流验证）尚未做。
- **两条踩坑复现记录**：① `curl -w "/ http=%{http_code}\n"` 里的 `/` 与 `\n` 被 MSYS 改写成 `F:/Git/` 和 `/n`，必须 `export MSYS_NO_PATHCONV=1` 且避免以 `/` 开头的参数；② 探测 dashboard 时我猜 `/index.html` 得 404，其实根路径 `/` 就是 200——先看日志再判服务状态，别猜路径。
- **顺带发现并处置**：起 dashboard 后 `docker ps` 少了一个容器 —— `mall-redis` 约一小时前被 Docker 以 `Exited (255)` 回收（内存压力），portal `/actuator/health` 因此 DOWN、Sa-Token 会话所在库消失。`docker start mall-redis` 后恢复 healthy，会员登录与匿名会场接口重新 200，Zipkin 仍有 `["mall-gateway","mall-portal"]`。**教训**：这台机器上每加一个常驻容器都可能挤掉已有容器，加完必须回头 `docker ps` 核对全清单。
