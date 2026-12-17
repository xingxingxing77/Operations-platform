# 测试门禁与回归网（阶段六）
> 🔴 **2026-11-08 剔除对话链（见 `docs/decisions.md` D114）**：mall-ai 的 `/chat/stream` 与客服/导购对话图已整体摘除。
> 本文正文中凡涉及对话流端点、golden_set、nightly chat/marketing/rerank_l2 臂的小节（如限流端点档、AI 质量基线章）都是**当时的事实**，历史行照旧保留；
> 现行读数：mall-ai pytest **1247 passed + 33 skipped**（2026-11-25 真栈批实测），门禁 **813**（2026-11-25 实跑，见 `Plan1/20`），IT 合跑 **642 / 104 类**（2026-12-01 真跑，见 §160）。

> 状态：**T0 容器冒烟门禁已跑通**（2026-09-20 20:13，`ContainerSmokeIT` 4/4 全绿，32.26s）；**Q5-a 已把守卫 SQL 与 `@Transactional` 回滚语义收进网**（2026-09-22 00:43~00:5x，10 条，见 §12）；B6 MockMvc 链路 ✅（Q5-b）、秒杀服务级并发 A/B/E ✅（Q5-d + Q5-g）、支付回调幂等的服务级判据 ✅（Q5-h，§18）、`seckill.enabled=false` 开关格 ✅（Q5-h）、**`reconcile` 不回退（G）✅（Q5-i，§19）**⇒ **IT 网内 39 条、八类合跑 43/43、默认门禁 50**（⚠️ 这三个数是 **2026-09-22 05:5x Q5 收口时**的历史读数，照抄会误判：**现行门禁 = 72**（§1 表，17:33:42 实测）；IT 按注解现算 46 条/8 类但**未实跑确认** ⇒ 以 M0 收口实跑的新值为准，口径与逐类明细见 `plan/automation-queue.md` 状态头 `next_run_hint`），**Q5 四个步骤全部进网并已在队列勾上「完成」**。⚠️ **勾上不等于全测**：网外共**六块**（MQ 真实投递→消费端回补、三个 `@Scheduled` 真触发、网关侧 401/CORS/429、ES/MinIO 链路、`releaseSkuStockLock`/`updateSkuStock` 无 WHERE 守卫（B4 有意未改）、Redis 活动额度 CAS（移交项））—— 逐条与「为什么不在网内」见 §5 末的表（Q6 于 08:0x 补齐）。
> 位置：`mall-portal/src/test/java/com/dev/mall/portal/it/`，夹具脚本直接用仓库里的 `document/sql/*.sql`，**不复制一份进 test resources**。

## 1. 两层门禁的划分（默认命令必须还能离线裸跑）

**2026-10-28 R9 正式现值（D113 解冻后完整合跑，不是旁记或分次拼接）**：IT **628/628**，102 类，F=E=skip=0；admin **236/41类**、search **5/1类**、portal **387/60类**。最终一枪 10:59:10.270542~11:57:23，Maven `Total time: 58:11 min`，启动前哨兵至完成约 **58:13**，`BUILD SUCCESS / MVN_EXIT=0`。reactor 模块汇总、逐类日志、按起跑前 cutoff 过滤的102份XML三法均为628；源码102类与报告集合完全相等，漏类/多类均0。命令为 `mvn -o -fae -pl mall-portal,mall-search,mall-admin test -Dtest=*IT -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false`，argLine 使用 AGENTS §5 低内存档（Xmx448m，UTF-8及attach参数齐）。

沿革：正式IT基线 **602→628（+26：admin +11、portal +15）**，旧档是2026-10-21的组合读数；本轮没有新增或删除测试方法，增量属于期间已落地测试的补测入账。两次失败枪（首跑admin 41F/2E；第二枪portal 3F/3E）均保留，修复仅涉及陈旧测试前置/钉值及用户认可的现契约迁移，未放宽生产守卫或真实库权限。默认门禁最终 **810/810 / 49.995 s**（54+362+48+330+16，159份XML与模块汇总相等），时间线与权限回退两发变异各恰红1格、源码字节还原。

证据：`Plan1/AUTOPILOT_STATE.md` §R9七；`.qoder-tmp/r9-closeout-final-combined.log`、同前缀 `-cutoff.txt`/`-evidence.json`、`r9-closeout-final-reports/`；默认门禁 `r9-closeout-final-gate.log`。以下表内旧数字均为历史，不覆盖本段与队列现值。

| 层 | 命令 | 依赖 | 现状 |
|----|------|------|------|
| 纯单测（默认） | `mvn -o test` | 无 | 🔴 **2026-10-01 批98 更正：下面这串是 09-28 的历史读数，⛔ 别当现值** —— **现值只认队列 `baseline_gate`**（🔴 2026-10-02 批125 现读 = **311** = common 32 + admin 68 + search **37** + portal **164** + gateway **10**；「295」是批98 当时值）；**以下为历史**：205 条全绿（09-28 03:1x 实跑 BUILD SUCCESS / 30.256 s，逐模块 `mall-common` 32 + `mall-admin` 22 + `mall-search` **16** + `mall-portal` **126** + `mall-gateway` **9**，F=E=skip=0；本行此前一直写「72 条」= 2026-09-22 17:33:42 的历史读数，且**从未把 `mall-gateway` 这个模块列进这张表**，差 130 条 ⇒ 批52 翻面，旧数链保留在此：72（09-22）→ 99 → 106 → 117 → 120 → 136 → 147 → 150 → 165 → 166 → 178 → 185 → 193 → 198 → 202（批38）→ **205**（批53-1，+3 = `SeckillWindowRelativeFixtureTest`）。现行真值同时看 `AGENTS.md` §5/§6 与队列 `baseline_gate`）。根 pom `test.excludedGroups=integration`（`:34`），surefire 用它（`:339`） |
| 集成测试 | `mvn -o -pl mall-portal -am -Dtest=<类名> -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false test` | Docker + 本地镜像 | 🔴 **2026-10-01 批98 更正：现值只认队列 `baseline_it_combined`**（🔴 **2026-10-04 21:17:30~21:51:10 批155 现读 = 222** = admin **40** + search **5** + portal **177**，**39 枚类**，F=E=skip=**0**，两法交叉 **222==222**、分母自证 39==39，墙钟 **33:38 min**；**上一档** = **2026-10-04 17:29:40~18:02:16 批144 现读 = 215** = admin **38** + search **5** + portal **172**，**37 枚类**，F=E=skip=**0**，两法交叉 **215==215**，墙钟 **32:36 min**；**上一档** = **2026-10-04 00:39:47~01:11:08 批138 现读 = 205** = admin **38** + search **5** + portal **162**，**35 枚类**，F=E=skip=**0**，两法交叉 **205==205**；🔴 **分母另做一判**：三模块源码里 `*IT.java` 文件数 = `25+9+1 = 35`，与报告侧逐类对齐、"源码有报告无"= **0 类** ⇒ 排除掉合跑最阴的那种失效（最后一类 fork 崩、表现为少一类而不是失败）；上一档 **199**（2026-10-03 22:16~22:48 批134 现读 = admin 38 + search 5 + portal 156，**34 枚类**，F=E=skip=0，两法交叉 199==199）；portal 156→162 的 **+6 分三笔不并记** = 批135 `CouponGuardIT` +2（6→8）、批136 `MemberCancelCascadeIT` +3（**新建类 ⇒ 类数 34→35**）、批137 同类 +1（3→4）；⚠️ 本批交叉脚本第一发把 `F/E/skip` 全读成 `-1` 并报"异常类 35" —— **是工装的错**（正则写死了 surefire 的属性顺序，实际是 `tests errors skipped failures`），改逐属性取数并加"非负自证"后才取到 0；上一档 批126 的 195 与 10-03 午后那枪的 197 都被本枪覆盖 —— portal 152→154→155→156 的三笔分别是批128 `AuthCodeSceneIT` +2、批129 `OrderCalcAndIdempotencyIT` +1、批130 `MemberBirthdayShapeIT` +1，⛔ 别把三笔并成一记）；**以下为历史**：网内 150 条 / 25 枚 IT 类（`mall-admin` 21 + `mall-search` 3 + `mall-portal` **126**；09-27 22:24:49~22:42:22、09-28 01:08:13~01:24:52、09-28 02:23:41~02:41:39 三次现证，F=E=skip=0，墙钟 **17 分 33 秒** / `Total time 16:38 min` / **18.0 分钟** ⇒ 合跑成本按 **~30 分钟** 记（🔴 2026-10-03 批126 实测 = **30:35 min / 34 类**；🔴 同日批134 第四度实测 = **31:11 min / 34 类**（22:16:54 起 → 22:48:05 止，`Total time` 与 `Finished at` 两读一致）⇒ "~30 分钟"这一档已**五次坐实**（30:35 / 31:11 / 本枪墙钟 **31:21**、reactor `Total time **31:13 min**`）；「17~18 分钟」与「~27 分钟」都过期。⚠️ **报墙钟要说口径**：reactor 的 `Total time` 不含 fork JVM 启动那截，与宿主墙钟差几十秒，命令与限内存 argLine 见 `AGENTS.md` §5）。🔴 **09-28 18:5x~19:0x 第五枪（批64）= 150 / 25 类，与第四枪逐字相同**（`BUILD SUCCESS / Total time 17:39 min`，admin 21 + search 3 + portal 126，F=E=skip=0，两法交叉 150=150；这一枪的动机是校批61~64 欠账，批64 改的是主干代码（RabbitMqConfig 的队列声明）⇒ 同批门禁复跑 205 / 21.218 s，见 `.qoder-tmp/b64-gate.log`）。本行旧数「网内 39 条 / 八类合跑 43/43」是 2026-09-22 05:51:20~05:52:46 的历史读数，差 **+103 条 / +16 类** ⇒ 批52 起翻面、批54 续到 142；135→142 的 +7 是批54 新建的 `MemberProfileUpdateIT`；🔴 **09-28 16:2x~17:1x 第四枪 = 150 / 25 类**（三模块墙钟 `Total time 17:58 min` + portal 复跑 03:19，F=E=S=0，两法交叉 150=150：admin 21 + search 3 + portal **126**）⇒ +8 分两笔不同归属：批60 的未迁移形态负向夹具 `UnmigratedSchemaGuardIT` **+5**、另一会话批55 把 `OrderCalcAndIdempotencyIT` 8→11 = **+3**，两笔不许并成一笔记在一家账上。⚪ 第一枪那一发 `MemberFileUploadIT` 红是**环境因**（本机 `mall-minio` 被停回 Exited），起回后单类 3/3、portal 126 全绿 ⇒ 见 §34。🔴 **合跑必须给 forked JVM 限内存**（命令见 §18 末），否则跑到最后一类会崩且**表现为读数少一类而不是失败**；⛔ 23:50~23:59 不跑合跑（`SeckillConcurrencyIT.windowGate` 拿固定时刻当未来场次 ⇒ 那 10 分钟必假红，登记在 `T-50`）⇒ 🔴 **批53-1 已修并撤销该限制**：`windowGate` 改相对当前时刻取窗（未来 `[now+60s, 23:59:59]`、已收 `[00:00:00, now-15s]`）+ 前置断言判**回绕**；残余边界仅 `23:59:00~23:59:59` 与 `00:00:00~00:00:15` 两段，撞上时前置当场写明「换时刻重跑（TIME 列无日期）」，不再报成产品缺陷。不依赖墙钟的三判据在 `SeckillWindowRelativeFixtureTest`，三发变异 M1/M2/M3 各有牙 |

⚠️ 两个命令细节，漏了会白跑一轮：
- **`-Dtest.excludedGroups=` 必须显式清空**，否则打了 `@Tag("integration")` 的用例被静默过滤，表现为 `Tests run: 0` 而不是失败。
- **`-am` 会带上 mall-common/mall-mbg**，那里没有同名测试 → 必须加 `-Dsurefire.failIfNoSpecifiedTests=false`，否则在 mall-common 就 `BUILD FAILURE`（实测踩过）。
- 🔴 **`PortalProductDaoTests` 不是 Q5 可复用的底子**（2026-09-22 实测，交接文件那句已按实况改正）：它是裸 `@SpringBootTest`（`PortalProductDaoTests.java:17-18`，没有任何 properties），数据源要靠 Nacos 下发的 `mall-portal-dev.yaml` 才拼得出来 ⇒ 在「只起 Docker 引擎、不起业务 JVM、**不得把测试实例注册进共享 Nacos**」的口径下它起不来。Q5 的用例一律自带上下文，见 §12。

### 1.1 测试配速（2026-11-23 用户拍板：按风险点菜，⛔ 不再每批全套仪式）

> 触发：用户提出「每批大量相似测试拖慢开发、效果存疑」。按最近十批台账核对：测试抓到 6 个真问题 = 5 个真实缺陷（P5-2 时长恒空、P5-3 轨迹插错域、P6-1 漏挂权限、P4-2b 18 处调用未迁齐、P4-2b D5 4→0）+ 1 个测试夹具漂移（表数 99→100）；另有 P6-1 的变异证明（预览偷写恰红）证明断言有牙，不按缺陷计。但最贵的三模块合跑（约 45~60 分钟/次）近期没有它抓到问题的记录，且 628 条为照引旧读数、未重跑校准。⇒ 保留抓过真问题的层，把「全套每批」改为「按风险点菜」。细则与止损口径在 `AGENTS.md` §6「测试配速」。

| 档 | 什么时候跑 | 单次成本 | 只有它证明什么 |
|---|---|---|---|
| 每批必跑 | **有代码改动时**：门禁 + `mall-ai` pytest + 静态闸；纯台账/纯文档批零代码 ⇒ 不跑，照引基线并写明"零代码" | 约 1~2 分钟 | 逻辑回归、调用点漂移、全仓写法约束（如写接口必须挂权限） |
| 改到才跑 | 改到 SQL/DAO、HTTP 接口、新表/新接口/新事件：受影响的那一类 IT | 约 40~50 秒 | 真库/真容器接线行为（驱动类型、事务、零写） |
| 节点才跑 | 三模块合跑每 3~4 批或里程碑；活体只在新表 DDL（D92 四步）、端到端验收、零写/禁动作承诺节点 | 合跑约 45~60 分钟；活体另算环境准备 | 跨模块/夹具整体一致；真实例端到端能用 |
| 变异证明 | 只对新写的**负向守卫**（零写/禁动作/权限/失败关闭）做一次 | 单类 IT ×2 | 断言有牙，不是恒真 |

**止损**：每层记「真问题/小时」；连续 10 批零真 catch 且耗时高的层，降频或删除——由台账读数决定，不靠习惯。
**代价（明示）**：跨模块回归可能晚 3~4 批才发现，由「改到哪测哪」+ 静态闸兜底；⛔ 本配速不是跳过门禁/pytest/静态闸的借口。

## 2. 镜像与构件：为什么只能用标准短名

本机 **Docker Hub 直连不通**（镜像站 `docker.1ms.run` 前缀可用，但测试不该依赖网络），所以镜像 tag 必须与本地已有的一致：

| 用途 | 必须写的 tag | 本地是否已有 | 写错的后果 |
| MySQL | `mysql:8.0` | ✅ | 写 `mysql:8.4` 等 → 当场触发拉取 → 失败 |
| Redis | **`redis:7`** | ✅ | **`redis:7.2` 本地没有**（只有 `redis:7` 与 `redis:7-alpine`）→ 拉取失败。且 `redis:7` 与在跑的 `mall-redis` 同版本，满足「测试镜像=运行环境版本」 |
| RabbitMQ | `rabbitmq:3.9.11-management` | ✅ | 同上 |
| ryuk | `testcontainers/ryuk:0.12.0` | ✅ 且**无镜像站前缀污染** | 没有它则容器不会被自动回收 |

构件侧：`spring-boot-starter-parent:3.5.14` 已把 testcontainers 统一管到 **1.21.4**（`spring-boot-dependencies` 里 `<testcontainers.version>`），所以 `mall-portal/pom.xml` 新增的三个 test 依赖**不写版本号**。本地真实仓库是 **`E:\apache-maven-3.9.9\repo`**（不是 `~/.m2/repository`，后者是历史残留，查它会得出「构件缺失」的错误结论）。

## 3. T0 冒烟门禁（`ContainerSmokeIT`）

**规则：这一条不过，阶段六后续用例一律不开工。** 它刻意**不起 Spring 上下文**，只回答「容器/镜像/夹具这一层行不行」——上下文装配留到 B6，因为 portal 有三个 `@Scheduled` 扫描任务（`SeckillPreheatTask` 的 preheat/cancel-sweep/reconcile + `OrderTimeOutCancelTask`），空库启动会制造噪声，把两类失败混在一起就分不清是容器问题还是装配问题。

四条判据（2026-09-20 20:13 实测全绿）：

| 判据 | 做法 |
|------|------|
| MySQL 真实往返 | `SELECT 1` 得 1；`SELECT VERSION()` 以 `8.` 开头 |
| Redis 真实往返 | Lettuce `PING` → `PONG` |
| RabbitMQ 真实往返 | 建连接 → `queueDeclare` → `queueDeclarePassive` 回读到队列名 |
| **仓库 SQL 能灌进 8.0 容器** | 依次执行 `mall.sql` + `upgrade-seckill.sql` + `upgrade-comment.sql` + `upgrade-payment.sql`，断言 `information_schema` 表数 **== 78**，且 `pms_sku_stock`/`oms_order`/`sms_flash_promotion_session`/`sms_flash_promotion_product_relation`/`oms_seckill_purchase`/`oms_seckill_stock_audit` 六张关键表存在 |

### 3.1 第 4 条为什么是可行性门禁（阶段六最高风险项）

`document/sql/mall.sql` 是 **Navicat 从 MySQL 5.7.19 导出的**（文件头 `Source Server Version : 50719`）。若它导不进 8.0，阶段六就只能改成「dump 现库」或手写最小 schema —— 那是另一套工作量。实测结论：

- **5.7 dump 直接灌进 `mysql:8.0` 容器零报错**，与本机在跑的 8.0.46 行为一致（先在 8.0.46 的 `mall-mysql` 上用一个独立库 `mall_t0` 验过一遍：dump 给 76 张表，加三份 upgrade 到 **78 张**，与现库 `mall` 的表数精确相等，差的 2 张正是本计划新增的 `oms_seckill_purchase`、`oms_seckill_stock_audit`）；
- dump 里 **没有 `USE` / `CREATE DATABASE` / `DROP DATABASE`**，所以可以安全地灌进任意库；
- dump 里 **没有 `DELIMITER` / 触发器 / 存储过程**，所以不需要特殊语句处理。

🔴 **但每张表都有 `DROP TABLE IF EXISTS`** —— 绝不能把这份 dump 跑在共享的 `mall` 库上，那会清掉秒杀场次、订单、`ums_menu` 等全部运行数据。测试一律连容器里的独立库（`MySQLContainer.withDatabaseName("mall")` 起的是新库）。

### 3.2 整脚本一次发出去，不要自己按 `;` 切

`executeScript` 把整个文件作为**一次** `Statement.execute()` 发出，靠服务端解析语句边界（URL 上 `allowMultiQueries=true`，用 `MySQLContainer.withUrlParam` 声明）。

原因：dump 的 `INSERT` 值里含分号（商品描述文案），**按 `;` 朴素切分会把语句切坏**。多结果集要排空：`while (s.getMoreResults() || s.getUpdateCount() != -1)`。

⚠️ 踩过的坑：`MYSQL.getJdbcUrl()` **不保证带 `?`**，手工 `url + "&allowMultiQueries=true"` 会被解析成库名的一部分，报错是 `Access denied for user 'mall_it'@'%' to database 'mall&allowMultiQueries=true'`（看着像权限问题，其实是拼串）。用 `withUrlParam` 就没有这类问题。

### 3.3 RabbitMQ 的 vhost

portal 主配置是 `spring.rabbitmq.virtual-host: /mall`（那是共享实例上的 vhost），**新起的容器里只有默认的 `/`** → 测试上下文必须覆盖成 `/`，否则连接直接被拒。

## 4. 回收判据

`docker ps -a --format '{{.Names}}' | grep -ciE "ryuk|testcontainers"` **期望 0**。2026-09-20 20:14 实测为 0（ryuk 正常工作，不需要 `ryuk.disabled=true` 逃生门；真要关的话容器会泄漏，跑完必须手工 `docker rm`）。

## 5. Q5 点名的三条：已全部落地（2026-09-22 05:5x 收口，下面保留原始顺序与当时的预想差异）

✅ **2026-09-22 先插一条改序完成的事**：用户点名要收的 §9「未进回归网」主体（守卫 SQL + `@Transactional` 回滚）**已进网**，命令与判据形状见 §12。下面三条顺序不变，仍然不许改。

1. **B6**：Controller→Service 的 MockMvc 链路用例（`401` / 参数非法 / `SUCCESS` / `429` 各一条）。这一层才第一次真正让 portal 上下文对着容器起来，届时要在测试 profile 里处理：`spring.rabbitmq.virtual-host=/`、`spring.cloud.nacos.discovery.enabled=false`（**不能把测试实例注册进共享 Nacos**）、`redis.database` 换成测试专用命名空间、`seckill.order-overtime-ms` 缩到 1.5s、hikari 32、listener concurrency 4~8，以及**把三个 `@Scheduled` 扫描间隔推到不会干扰断言的量级**（`fixedDelay` 首次执行在启动后就会发生，光调大间隔挡不住第一次）。
   ✅ **2026-09-22 Q5-b 已完成**（`PortalHttpChainIT` 5 条，逐条判据与阳性对照见 §13）。上面这张清单的**实际落法**与写它时的预想有两处不同，照实记：
   ① **profile 是换掉而不是叠上去** —— `application-dev.yml:12` 的 `spring.config.import: nacos:...` **没有 `optional:` 前缀**，所以 `@ActiveProfiles("it")` 让 dev 那套文件根本不参与（比 `discovery.enabled=false` 更彻底，且不需要新建任何 `application-it.yml`）；
   ② `seckill.order-overtime-ms`/hikari 32/listener 并发 4~8 **这一项用不上**（本类只发 HTTP 请求、不起并发、不跑超时链路）—— 它们留给步骤 3；
   ③ 三个 `@Scheduled` 只把间隔推到 1 小时（`fixedDelay` 的首次执行仍会发生，但它只扫容器库，不影响断言）；监听容器用 `auto-startup=false`；
   ④ 新暴露一条硬约束：**测试包里带 `@Configuration` 的类会被生产组件扫描吃掉**（`scanBasePackages = "com.dev.mall"` 连 `target/test-classes` 一起扫）⇒ 见 §13 末尾与 `error/2026-09-22-Q5b轮-测试配置被生产扫描吃进去.md`。
2. `SeckillConcurrencyIT` 用例 A~H，**连续 3 次全绿**才算过。
    🟡 **2026-09-22 Q5-d：第一段 8 条已进网**（服务层门禁与回显：通行证 / 数量 / 幂等键 / 会员态 / 限购回显含 `cancelled=1` 仍 `-3` / 窗口两态 / 跨零点 / 预热重入），**整条命令连跑 3 次 8/8**、五类合并 35/35；✅ **04:1x A/B/E 也进网**（MockMvc 分发，见 §17）⇒ 会员态这一卡点已被解掉（**旧记录里那句「剩下的 A/B/E 卡在测试线程没有 sa-token 上下文」到 Q5-g 已不成立，保留只为脉络**：唯一没被证伪的路径就是让请求真走一遍 `DispatcherServlet`，`RequestContextHolder` 那条已实测否决，见 §15 更正段与 `error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md`）。同时钉住一处缺陷现状 = **`T-45`**（跨零点场次次日凌晨被判 `NOT_STARTED`，`SeckillWindow.java:37-48`），✅ 已于 04:0x 修好并把该条断言翻成验收（`4f52f1e`，见 §16）。
    ✅ **Q5-h（05:2x）补上开关格**：`seckill.enabled=false` ⇒ `grab` 第一行 `FAILED/-5 秒杀未开启`、四个秒杀键都不建（`SeckillDisabledIT`，§18 第 4 行）。✅ **Q5-i（05:4x~05:5x）最后一格 G 也补上了**：取消回补后 `reconcile` 不回退（§19）⇒ **步骤 3 点名的 F/G/H 三条与服务级 A/B/E 三条全进网，A~H 齐**，本条与整个 Q5 一起在队列勾完成。🔴 但 `reconcileActive()` 这个 `@Scheduled` **入口**本身没测（测试里推到 1 小时，测的是 `reconcile(sessionId)` 函数本体）。
3. `PaymentCallbackIT`（同一回调两次只扣一次库存）。✅ **Q5-h 已完成（2026-09-22 04:40~05:2x，3 条，见 §18）**：顺序两打一扣 + 并发两打一扣 + 超时扫描不扫已付单。

> 🔴 **2026-09-23 批10 之后这张表的账**：六块里 **①②④⑥ 四块已进网**，③ 网关侧走的是「零容器直驱真 `WebFilter`」那条路（批3 的 `SaTokenConfig`/`StpInterfaceImpl`/`GlobalCorsConfig` 六条断言，见 §12 与 `docs/security-review.md` §12），⑤ `releaseSkuStockLock`/`updateSkuStock` ✅ **批11 已进网（丙）** ⇒ **六块里只剩已移交运维的 `T-18` 那一跳在网外**（只出过定性读数，不改拓扑）。下面每一行的「为什么不在网内」都已按当批读数改写，**别把本表读成「Q5 四步收齐 = 全测了」**：

| 网外块 | 为什么不在网内 | 现在的证据形态 |
|---|---|---|
| RabbitMQ 真投递 → 消费端回补（TTL 到期 / 死信 / DLX） | ✅ **两半都已进网（2026-09-23 批7 直投半边、批10 TTL 半边）**：`SeckillScheduledAndMqIT` 置 `auto-startup=true`，① `realDeliveryReplenishesQuotaThroughConsumer` 直投消费队列 `mall.seckill.cancel`⇒ 真监听容器把余量抬回场次量并置 `cancelled=1` / `oms_order.status=4`；② `ttlDelayMessageReachesConsumerOnceItIsHeadOfQueue` 用生产发送器投 `mall.seckill.cancel.ttl`，🔴 **先 `purgeQueue` 让出队首**再投 300 毫秒那条 ⇒ 到期经 `x-dead-letter-exchange=mall.seckill.direct` 真到消费端。**批7 那句「不通、原因未定位」已由读数判掉**：`AmqpAdmin.getQueueInfo` 现证 TTL 队列**已声明**（非 null）且 `consumers=0`，真因是 **per-message TTL 只在队首生效**（前面判据投的 900000ms 消息堆在队首），不是「消息打在没队列的 exchange 被丢弃」。🔴 **拓扑一字未动** —— `mall.seckill.dlx` 无 owner 属**已移交的 `T-18`**，本行只出定性读数 `mall.seckill.cancel.ttl => messages=3 consumers=0 \| mall.seckill.cancel => messages=0 consumers=1`（三趟逐字相同） | ✅ **已固化**：五条断言（含批10 两条），单跑 5/5 × 六趟 + 合跑在 `62/62` 内（15:02:13）；取证 `logs/2026-09-23-批10手动收口-崩溃槽半截IT与时序假红的前置断言.md` |
| `@Scheduled` 三个扫描（预热 / 取消 / 校对）真的被触发 | ✅ **三格已收齐（2026-09-23 批10 补上最后一格）**：预热与校对两条批7 就在网内（键「不存在」→场次量；脏写 9 → 按 DB 收回，各带阳性对照）；🔴 **取消扫描 `T-49` 已于批10 从零写并连续三跑 5/5** —— `scheduledCancelSweepCancelsExpiredOrderByTerminalStateOnly`：回拨 `oms_order.create_time` 50 分钟后 `sweepUnpaidExpired()` 自己挑到它，**只断终态**（`cancelled=1` / `status=4` / 余量回场次量），中间态降级成 `awaitStock` 等收敛 + 20ms 采样打印（批7 那版把「读得到 2 件」写成快照前置 ⇒ 时序假红的源头）。**同批修掉的老病灶**：`realDeliveryReplenishesQuotaThroughConsumer:194` 的前置同样是快照读中间态 —— 单跑三趟侥幸绿、**合跑档红一次**（`*-scan-ms=200` 下 `reconcileActive()` 每 200ms 按 DB 真值覆盖键，抢在订单行可见前那次写回 3）⇒ 已改成 await 收敛 | ✅ **已固化**：三个扫描全在网内；⚠️ **教训留档**：判「快照读中间态」这类形状错时必须**扫全类全仓**，批10 当时只修了自己新写的那处，同形的另一处到批10 手动复跑才被抓出来（扫面命令见队列 `next_run_hint` ②） |
| 网关侧（8201）：401 拦截、CORS、Sentinel 真 429 | `mall-gateway` 是 WebFlux，Q5 全部起 portal 上下文，没有网关容器 | B1/B2 与阶段四的黑盒读数（`docs/security-review.md`） |
| ES 与 MinIO 两条链路 | ✅ **ES 半边已进网（2026-09-23 11:0x~11:2x，批8 的剩余半边）**：`mall-search/pom.xml` 加了 `org.testcontainers` 的 `junit-jupiter` + `mysql`（批8 现证那里零命中 ⇒ 是新增不是复用），新增 `mall-search/src/test/java/com/dev/mall/search/it/SearchEsChainIT.java`（2 条，`@Tag("integration")` + `@ActiveProfiles("it")`）与 `SearchItMiddleware`（独立 `mysql:8.0` 灌四份 SQL 并校验 78 张表 + `mall-es-ik:8.12.0`；`@DynamicPropertySource` 覆盖数据源、`spring.elasticsearch.uris`、`mall.internal.token`、`search.import.batch-size=5`）。🔴 ES 必须用 ik 镜像不是官方镜像：`EsProduct.java:31` 声明 `analyzer = ik_max_word`，无插件的镜像建索引即 400。✅ **MinIO 半边也已进网（2026-09-23 12:04~12:2x 的「批8 最后一件」）**：`mall-admin/pom.xml` 同样零 testcontainers（本批现证）⇒ 新加 `junit-jupiter` + `mysql` 两条 test 依赖，新增 `AdminItMiddleware`（`mysql:8.0` 灌四份 SQL 校验 78 表 + `redis:7` + `minio/minio:RELEASE.2025-03-12T18-04-18Z`，🔴 该镜像无 HEALTHCHECK ⇒ 就绪判据是 `Wait.forHttp("/minio/health/live")` 不是容器健康状态）与 `MinioUploadEchoIT` 2 条：① `minio.endpoint` 用 `@DynamicPropertySource` 注入成**容器随机映射地址**（实测 `http://localhost:49715`）⇒ 断 `data.url` 的 host:port 跟着配置走、对象名形状 `yyyyMMdd/32hex.png`、客户端报 `text/plain` 而扩展名仍是 `png`；② JVM 内真 `GET` 那个回显 URL ⇒ `200` + `image/png` + 与上传件逐字节相同（= 首建桶那段匿名只读策略真被应用，同时是①的阳性对照）。🔴 **变异证明**：把 `MinioController.java:95` 的 `ENDPOINT` 换成硬编码 `http://localhost:9000` ⇒ ①当场 `Failures: 1`（`.qoder-tmp/it-b10-mutation.log`），`cp` 还原后 md5 与改前一致 ⇒ 生产代码一行未改。读数：单类 **2/2（35.94 秒，12:09:40→12:10:54）**、🔴 **合跑三模块 60/60**（admin 2 + search 2 + portal 56，12:13:28→12:17:01 ⇒ 本行下面那句「58/58」作废，那是上一批不含 admin 的数）、默认门禁 **84** 不回退（12:17:30→12:17:47）；它的端到端读数批8 已取全三条 ⇒ 那条断言是「把读数搬进 JVM」而不是重跑一遍 | ✅ **合跑与门禁真数（本批实跑，别再引用旧的 53）**：`mvn -o -pl mall-portal,mall-search test "-Dtest=*IT"` 带 §5 末那条限内存 argLine，11:19:12→11:21:33 **58/58 全绿**（mall-search 2 条 + mall-portal 十类 56 条，含批7 的 `SeckillScheduledAndMqIT` 3 条）；默认门禁 `mvn -o test` **84** 不变（27/4/13/34/6，11:21:35→11:21:51，`BUILD SUCCESS`）⇒ 新 IT 没渗进默认网。🔴 **变异证明**：把 `EsProductServiceImpl.sanitizeHighlight` 里的 `HtmlUtils.htmlEscape` 摘掉 ⇒ 高亮那条当场 `Tests run: 1, Failures: 1`（`.qoder-tmp/it-b9-mutation2.log`），字节级还原后 `git diff --stat -- mall-search/src/main/` 为空 |
| ~~`releaseSkuStockLock` / `updateSkuStock` **没有 WHERE 守卫**~~ ⇒ ✅ **2026-09-23 批11 已进网（丙档实施）** | 用户 09-23 14:4x 拍板取**丙**（`docs/backend/stock-release-guard-design.md` §3），批11 落地：两条语句从「多行 CASE + `id IN(...)`」改成**按 (skuId, qty) 单行 + 下限守卫**（`lock_stock >= qty` / `stock >= qty AND lock_stock >= qty`），调用方逐行拿受影响行数 ⇒ 0 行按**有没有重试者**分两档：会员主动取消与超时扫描抛回滚（后者每单 `REQUIRES_NEW`，坏单不拖累同批），MQ 消费端只记 ERROR （本仓取消队列没有 DLX = 已移交的 `T-18`，抛出会让永久不成立的消息热循环） | ✅ **四条断言在网**：`OrderStockGuardIT.releaseGuardRejectsMoreThanWhatIsLocked` + `updateSkuStockGuardRejectsInsufficientStockOrLock`（各带阳性对照）、`PaymentCallbackIT.memberCancelRollsBackWholeOrderWhenReleaseGuardRejects`（状态 CAS 一起退回 0）、`oneBadOrderDoesNotBlockTheTimeoutBatch`（丙 与推翻条件的分界，跑绿 ⇒ 丙 成立）。**变异证明**：摘掉释放守卫 ⇒ 当场三条红（`.qoder-tmp/b11-mutation.log`），还原后 md5 与备份一致。读数：两连类连三跑 11/11、🔴 **合跑三模块 66/66**（admin 2 + search 2 + portal 62，16:37:26 ⇒ IT 基线 62→66）、默认门禁 **84** 不回退。取证 `logs/2026-09-23-批11网外⑤丙档实施-逐行守卫与逐单事务.md` |
| ~~Redis 活动额度 CAS~~ ⇒ ✅ **2026-09-23 已进网（M0）** | 原先「已移交、不在我方队列」，用户 09-22 12:09 授权后单开一轮 （D42 → D44） | `SeckillConcurrencyIT.inflatedQuotaIsClampedBeforeAnyDeduction` + `cancelReplenishSharesTheSameCeiling` 两条（脏值钳位 + TTL 带回 + 不回涨的阳性对照；真取消回补停在场次量、重投不二次回补）。🔴 同表的「RabbitMQ 真投递 → 消费端回补」那一行**仍在网外**（IT 一律 `auto-startup=false`），M0 只是把它跑成了黑盒读数（见 §23③） |

⚠️ 记着两条既有约束：**禁止 `@AutoConfigureTestDatabase`**（会用内嵌库顶掉容器数据源，测试白跑）；
🔴 **并发用例不能"直调 Service 并显式传 memberId"** —— 这句旧口径已在 2026-09-22 04:1x 被实测推翻：`grab` 链路里的 `memberReceiveAddressService.getItem()` 第一行就是 `getCurrentMember()` → `StpMemberUtil.getSession()`，而本项目装的是 `SaTokenContextForThreadLocal`，**上下文只由 web 过滤器建立**，`RequestContextHolder` 喂不进去（抛 `SaTokenContextException: SaTokenContext 上下文尚未初始化`）。正确做法 = **让请求真走一遍 `DispatcherServlet`**（`@AutoConfigureMockMvc` + `/sso/login` 取 token + `Authorization: Bearer`），样板 `SeckillConcurrencyIT`（12 条全绿）。取证：`error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md`（含 ✅ 解法段）、`docs/testing.md` §17。

## 6. BUG-B1 的九条断言目前是黑盒证据（Q5-B6 负责固化）

> ✅ **2026-09-22 更新这张表的固化进度**：下面八行里 **`paySuccess`/`cancelTimeOutOrder` 在 dev 端点关掉时 HTTP 404** 这一条已进网（`PortalHttpChainIT` 第 5 条，见 §13），
> 其余七条（归属断言三条、`cart/update/attr` 越权、`readHistory` 删除归属、满减分摊 120.00、`/order/detail` 不存在即失败）**仍在网外** ——
> 它们要双会员夹具与 sa-token 会话，属步骤 3/4 的活；**别把这五条的绿当成这张表清了**。
> 🔴 **2026-10-02 批122 补记：上面「其余七条仍在网外」已过期** —— 八行里 **五条早已进网**：`OwnershipGuardIT`（**批2 `a487b1d`**「BUG-B1 越权面五条判据固化进回归网，IT 网内 45→50」）覆盖「订单详情越权 / 不存在 id / `cancelUserOrder` 越权 / 延时取消消息 / `cart/update/attr`」；加 §13 的 404 那条 = **六条在网**。**仍在网外只剩两条**：`readHistory` 删除归属、满减分摊 120.00（2026-10-02 全仓 `src/test` grep `readHistory` / `reduceAmount` **零命中**；`CartFullReductionThresholdTest` 只覆盖「**选档** = 120.00」的单测口径，不是那条**分摊求和**的 IT）。
> 🔴 **2026-10-02 批123 再更新：满减分摊那一条已固化** —— `CartFullReductionAllocationTest`（**A 档零服务**：真 `calcCartPromotion` + 桩 `PortalProductDao`）判据①「三件 649/699/649 满 1000 减 120 ⇒ Σ(reduceAmount×quantity)=120.00」（实测 119.99988，容差 1e-3）+ 判据② 阴性对照（单件 199 ⇒ 逐件 0 + 「无优惠」）；**变异**：`divide(totalAmount,6,…)` 改回 `2` ⇒ **恰好红 1 且实测值 = 118.80**（与历史黑盒读数逐字相符）。门禁 **306 → 308**。⇒ **现在只剩 `readHistory` 删除归属一条在网外** —— 它要 **Mongo 容器 + 双会员夹具**（现有 `PortalItMiddleware` 只有 MySQL/Redis/RabbitMQ），需新中间件，另立一批。取证 `logs/2026-10-02-批123-满减分摊固化进回归网.md`。
> 🔴 **2026-10-02 批124：最后一条也落网 —— 表内 8 行全部在网**。`readHistory` 删除归属 = 新 IT `ReadHistoryOwnershipIT`（**真 `mongo:4` 容器 + 双会员真 HTTP**）：反证「A 只传 B 的 id ⇒ `code:500` 且双方文档都在」/ 正向对照「A 删自己的 ⇒ `200 + data:1` 且真删」/ 混合「[自己, 他人] ⇒ `data:1` 只删自己那条」；**变异**：摘掉 `MemberReadHistoryServiceImpl:65` 的 `and("memberId")` 守卫 ⇒ **恰好红 2（反证 + 混合）、正向对照仍绿**；还原 MD5 `A731AC61B06BCD31E62B18D6EEA091B4` 逐字节；单类 **3/3 × 两跑**（72.29 s / 46.50 s）；默认门禁 **308 不回退**。⚠️ **但本节末那条备注在 2026-10-02 批125 也已清** —— 新增 `CancelOrderMemberFilterTest`（**A 档零服务**：真 `OmsPortalOrderServiceImpl` + 桩三 DAO，**直调二参签名**）3 条：① 显式传 memberId=999 ⇒ 必须并进 `OmsOrderExample`（`member_id =` 条件在、值=传入值）；② 配对对照：memberId=null（MQ/系统路径）⇒ 不加 `member_id`；③ 查询空集 ⇒ 提前返回零动作 + 正向对照（命中 ⇒ 只尝试状态 CAS 到 4、0 行即收手）。**变异两发**：摘 `andMemberIdEqualTo` 恰好红 ①、去 `!= null` 分支恰好红 ②；两轮均 MD5 `5887C6B5CE93C56A1F6DF1E8D66F9427` 逐字节还原；门禁 308→**311**。取证 `logs/2026-10-02-批125-cancelOrder第二层归属过滤单测.md`。

2026-09-21 实测通过的判据全部走「网关 + 双会员 token」的 HTTP 黑盒，**没有一条进回归网**。逐条判据与取证见 `logs/2026-09-21-BUG-B1-实现与实测.md` 与 `security-review.md` §3。B6 落地时按这张表补用例：

| 待固化用例 | 预期形态 |
|---|---|
| `GET /order/detail/{B的订单}` 用 A 的 token | HTTP 200 + `code:500` + `订单不属于当前会员` |
| `GET /order/detail/{不存在的 id}` | `code:500` + `订单不存在`（**不再是字段全 null 的空明细 + 200**） |
| `POST /order/cancelUserOrder` A 取消 B 的单 | `code:500` 且 B 的单 `status` 不变 |
| `POST /order/cancelOrder`（投延时消息）A 投 B 的单 | `code:500` 且**没有产生消息**（黑盒已验队列深度不变） |
| `POST /cart/update/attr` A 用 B 的 cartItemId | `code:500 操作失败` 且 B 的行 `delete_status` 仍 0 |
| `POST /member/readHistory/delete` A 传 B 的记录 id | `code:500` 且 B 的文档仍在；混合传「自己 1 条 + 他人 1 条」→ `data:1` |
| `POST /order/paySuccess`、`/order/cancelTimeOutOrder` 在 `mall.order.dev-endpoints.enabled=false` 时 | **HTTP 404**（映射不存在）；true 时本人可调通 |
| 满减三件 649/699/649（商品 28，满 1000 减 120） | `sum(reduceAmount×quantity)` = 120.00（允许 1e-4 级残差；改前是 118.80） |

两点给 B6 省时间：
- **`@Scheduled` 的干扰面**：portal 里活的定时任务只有 `SeckillPreheatTask` 的三个（`:40,:62,:69`）。`OrderTimeOutCancelTask` 现在由配置门控（`mall.order.timeout-cancel.enabled`，`application.yml` 基线 false、dev/prod 各自 true）→ IT 用 `@ActiveProfiles("it")` 只吃得到基线 ⇒ **它仍然不是 bean，10 分钟一次的全站扫描不会在测试上下文里自己跑**（09-23 批14 前置之前是靠注释掉的 `@Component` 达成同一效果，那个不可配置）。§5.1 说的「三个 `@Scheduled` 扫描间隔」指前者。
- **`cancelOrder` 的第二层（memberId 过滤）没有对外入口**，黑盒只能验到第一层；这一层必须由单测直调 Service 才算覆盖。✅ **2026-10-02 批125 已覆盖**：`CancelOrderMemberFilterTest` 3 条直调二参签名（判据与两发变异见 §6 表后批125 更新）。
- 门禁读数：本轮改动后 `mvn -o test` 仍是 **20 条全绿**（mall-portal 16 + mall-search 4），签名改动未碰坏既有用例。

## 8. BUG-B2 的判据同样只有黑盒证据（16:0x 实测）

七条 + Q-04 的改前/改后读数全在 `security-review.md` §4，全部走 curl/HTTP。**要固化成回归用例时，下面三条必须先在测试 profile 里解决**：

| 判据 | 固化障碍 | 处置建议 |
|---|---|---|
| 权限层「未登记路径」边界（含 deny 开关） | 断言依赖 Redis 里 `auth:pathResourceMap` 的**内容与条数**（现网 31 条，来自 MySQL `ums_resource`） | 测试上下文自己建 2 条资源（一条登记、一条不登记），别依赖共享 Redis 的现存表；跑完删掉 |
| 规则重建无空窗 | 判据是「轮询 `hlen` 全程 > 0」，本质是时序断言，MockMvc 里不稳定 | 改成断言 `UmsResourceServiceImpl` 的**调用顺序**（用假 RedisService 记录调用序列：hGetAll → hSetAll → hDel，**不得出现先 del**）。这类"顺序断言"比时间轮询可靠 |
| 网关异常不外泄 | 需要制造内部异常（本轮是停 Redis / 塞一个非 JSON 值进规则表） | 测试里用假 `RedisTemplate` 抛 `RedisConnectionFailureException` 更可控；**不要为了测试去停共享容器** |

另记两条实测事实给后人省事：① 后台 token 是 **HS256 JWT**（`{"loginType","loginId","rnStr"}`），但校验仍要服务端会话存在 → 只签一个 JWT 过不了鉴权（实测 401）；② 网关的 401/403 响应体字符集取决于 `file.encoding`（不带 `-Dfile.encoding=UTF-8` 的 Windows 上测 JSON 会踩 GBK）。

🔴 **2026-10-03 批128 更新：本节三条『固化障碍』已全部清（处置建议均已执行，仓内级现证）** —— ① 「未登记路径」边界 ⇒ `GatewayAuthFilterTest`（批3）**自建规则表**跑 deny 开关**两态**（关：未登记放行 / 开：`403` 且已登记路径不受影响，各带阳性对照），不再依赖共享 Redis 的 31 条；② 「规则重建无空窗」⇒ 按本节建议改成**调用顺序断言**：`ResourceRebuildOrderTest`（`mall-admin`）钉「`hGetAll → hSetAll → hDel`、全路径不得出现先 `del`」；③ 「网关异常不外泄」⇒ `GatewayAuthFilterTest` 的 T-11 用假 `RedisTemplate` 抛异常：固定文案、响应体不含 `e.getMessage()`。另：本节末『两条实测事实』的第 ② 条已由 **P-34（批86）** 从代码面修掉 —— 401/403 错误体现为**纯 ASCII 转义 JSON**，字节与平台编码解耦（`GatewayAuthFilterTest.errorBodyIsAsciiEscapedSoPlatformCharsetCannotMojibakeIt` 有判据）。上述类持续在网：`mall-gateway` 10 条在默认门禁（批125 = **311**）、`mall-admin` 侧在批126 三模块合跑（**195 / 34 类**）内，最新为绿（该枪唯一 1 红 = `OwnershipGuardIT` 时序竞态，已修复复验）。

## 9. BUG-B4：唯一进了回归网的是入参守卫，其余七条没有（18:2x~18:4x）

B4 是第一批按 `deferred-batch-verify` 交付的批次（**零服务零容器**，门禁只到编译 + 纯单测），所以它的「已固化」范围天生窄：

| 已进回归网（6 条，`mall-common` 首个测试类） | 未进（其余七条全部） |
|---|---|
| `RequestParamGuardInterceptorTest`：正常分页放行 / `pageSize` 越界返回 `code:404` 且 `Content-Type` 带 UTF-8 / `pageNum<1` 被拒 / **逗号拼串 `ids` 按 token 计数** / 重复参数 `ids` 计数 / 非数字 `pageSize` 交回 Spring 绑定 | `lockSkuStock` 与 `decreaseCount` 的**守卫 SQL**（要真 MySQL；`AND stock - lock_stock >= #{count}` 是本轮唯一有实测样板的写法，样板本身在秒杀侧也没进单测）；`updateOrderStatus` 的 `expectStatus` 与「0 行不释放」；`cancelOrder` 的状态 CAS；验证码三个计数键与一次性消费（要 Redis）；`INSERT ... SELECT ... FROM (SELECT COUNT(*) ...) AS quota` 的限领原子性；本轮新改的全部判空点 |

**为什么没顺手补**：这几条的判定全在 SQL 条件与 Redis/事务时序上，用 Mockito 假 `RedisService` 只能断到「调了哪个方法」，断不到「守卫是否真的挡住」——那种断言写出来是**给自己看的绿**，与统一步验要的真实读数冲突。统一步验清单（`plan/automation-queue.md`）已把每条的夹具、命令、预期形态写好。
**并发类判据的位置**：两个会员同时下单/同时领券这类断言**不该进单测**（本机 16GB、且共享 MySQL 上做并发会互相污染），留在统一步验用 curl 并发 + SQL 读数做，Q5 再考虑 Testcontainers。
> ✅ **2026-09-21 23:1x 追加（统一步验第二轮的读数状态）**：`decreaseCount`（`count>0` + 三时间窗）与 `insertHistoryIfQuotaLeft`（派生表 `claimed < per_limit`）两条守卫 SQL **已有真 MySQL + 真并发的黑盒读数**（三次连跑全绿、`count 10→9` 证明失败方扣减被 `@Transactional` 回滚撤销），取证在 `logs/2026-09-21-统一步验-领券原子性与T40直连.md` §2.4。但**它们仍不在回归网里** —— 上面「未进」那一栏的结论不变，这六条 JVM 内断言仍是 B4 唯一的自动化覆盖。
> ✅ **2026-09-22 Q5-a 翻面（上一句里「仍不在回归网里」到期作废）**：`decreaseCount` 与 `insertHistoryIfQuotaLeft` 两条守卫 SQL、`@Transactional` 回滚语义、`lockSkuStock` 的剩余库存守卫、`updateOrderStatus` 的 `expectStatus` 条件，现在都有真 MySQL（Testcontainers）断言兜着 —— `CouponGuardIT` 6 条 + `OrderStockGuardIT` 4 条，见 §12。**仍不在网里**：验证码三个计数键与一次性消费（要 Redis）、`T-24附带` 的无守卫释放/扣减（未修，**故意不测成「期望写出负数」**）、以及本轮新改的其余判空点。
> ✅ **2026-09-22 16:16 Q10 轮再翻面（上一句里「验证码三个计数键与一次性消费」那半条到期作废）**：`AuthCodeRateLimitTest` 5 条把**判定逻辑**钉进回归网 —— 首发必出 6 位码且两个计数窗口取自配置（60 / 86400）、间隔命中即拒且**一次都不发码**、当日超上限即拒（同样不发码）、命中真码立刻删码 + 删失败计数、错满 `auth-code-max-verify-fail` 即删码且计数窗口=码 TTL。⚠️ **口径要说准**：这五条是**假缓存（stub `UmsMemberCacheService`）+ 真判定**，断的是「计数值到几分时走哪个分支」，**不含 Redis 侧的原子性** —— `incrAuthCodeCounter` 的「`count==1` 或 `ttl<0` 才补 `expire`」那条补偿分支仍只有运行态读数（本轮实测 `sendInterval` TTL=**60**、键名 `mall-dev:ums:authCode:sendInterval:<phone>`），要在回归网里钉住得加一个真 Redis 的 IT，本轮没做。取证 `logs/2026-09-22-Q10找回密码防刷收口-判据重取与XFF实验.md` §2。
> 🔴 **2026-10-03 批128 更新（本节收口）：『未进』栏两项已清，且 Q10 注点名的那条细分支本批补进网** —— ① **验证码三个计数键与一次性消费** ⇒ 批29 第二步（09-25）已进网：`AuthCodeSceneIT`（真 `redis:7`：场景隔离 / 摘要存储 / 一次消费 / 频控按场景分桶 / 默认档兼容）+ `AuthCodeRateLimitTest`（门禁级调用序列）；② **`T-24附带`（无守卫释放/扣减）** ⇒ 批11 补守卫（`releaseSkuStockLock`/`updateSkuStock` 改按 `(skuId, qty)` 单行 + 下限守卫；`OrderStockGuardIT` 同时覆盖），『故意不测期望写负数』口径作废；③ 🔴 **上面 Q10 注点名「仍只有运行态读数」的 `incrAuthCodeCounter` expire 补偿分支，本批补上**：`AuthCodeSceneIT` 新增 **2 条真 Redis 判据** —— 判据①（`count==1` 首次自增必带窗口 TTL：间隔键 ∈ (0,60]、日窗键 ∈ (0,86400]）+ 判据②（手工造「值 5、无 TTL」残留键 ⇒ 下次自增必补回 TTL）；**变异两发各有牙**：整块 `expire` 摘掉 ⇒ 恰好红 2（两条新判据）、只摘 `ttl<0` 补偿子句 ⇒ 恰好红 1（判据②）；还原 MD5 `91BD8252A4058E579484C8254A5E26F6` 逐字节、复跑 **7/7 绿**（原 5 + 新 2）⇒ `baseline_it_combined` 195 → **197 推算**（待下次合跑校准）。仅『本轮新改的其余判空点』属当时未列清单的历史类别、无法逐点追溯（后续批次单测/IT 按类别覆盖）。取证 `logs/2026-10-03-批128-testing第8第9节余项复核与计数键TTL补网.md`。

## 10. BUG-B5 新增的 8 条判据（2026-09-21 18:5x，全在 JVM 内，不碰 ES/Redis/MinIO）

| 测试类 | 条数 | 钉住的行为 |
|---|---|---|
| `mall-search/.../EsProductHighlightSanitizeTest` | 4 | 高亮片段里**只有我们自己的 `<em>`/`</em>` 能活着到前端**：商品名里的 `<script>`、`<img onerror>`、`<em onclick=x>`、引号与 `&` 全部被转义；`null` 保持 `null` |
| `mall-search/.../SearchHotwordPolicyTest`（原 4 条基础上新增 2 条，共 6） | +2 | 形态过滤（markup/URL/控制字符/反斜杠路径）与**边界**：正斜杠不拒、「iphone 15 手机」「小米-15」这类正常词必须仍然通过；黑名单按「包含」匹配且空表不误杀 |
| `mall-admin/.../MinioUploadPolicyTest` | 2 | `safeName` 对 `C:\uploads\a.png`、`../../etc/passwd/a.png`、百分号编码变体、`<xss onclick=1>.png` 的输出；`detectImageExtension` 认 5 种魔数、把 html 内容/`MZ`/`PK` 三种伪装一律判 null |

**为什么这批能写而 B4 大部分不能写**：本轮的判定形状恰好都是「输入 → 纯函数输出」（消毒、准入过滤、文件名消毒、魔数判定），不依赖中间件；B4 那七条的判定在 SQL 条件与事务时序上，Mockito 只能断"调了哪个方法"、断不到"守卫是否真挡住"。
**一个仓储事实**：`mall-admin` 的旧测试在 `src/test/com/dev/mall/PmsDaoTests.java`（**缺 `java` 层**）⇒ Maven 从不编译它，所以本轮之前 `mall-admin` 的有效测试数是 0。新测试放标准目录 `src/test/java/...` 后该模块才出现 2 条计数。**别把旧目录"顺手挪进来"** —— `PmsDaoTests` 是要连 MySQL 的（会打破"默认命令必须能离线裸跑"这条门禁），要留就留在那儿，或改成带 `@Tag("integration")` 后单独跑。

## 11. BUG-B6：日志脱敏是四批里最该被断言的一类（2026-09-21 19:1x，基线 34→40）

`WebLogSanitizerTest` 6 条（`mall-common`，纯 JVM）钉的是这些：

| 断言 | 为什么必须有 |
|---|---|
| 精确键（`password`/`authCode`）与派生命名（`userPassword`/`refreshToken`）都被遮 | 只遮 `password` 的黑名单式做法，加一个新字段名就漏，且漏了**没人会知道** |
| **业务 `code` 不被误遮** | 反向断言：子串表里有 `token`，一旦把 `code` 也遮掉，日志里就再也分不清成功失败 —— 脱敏做过头同样是事故 |
| 嵌套 `data.token` 被遮 **且原 Map 未被改动** | 响应对象还要继续返回给调用方，就地改写会把 token 从响应里抹掉 ⇒ 变成登录故障（这是最容易写错的一处） |
| 集合内元素也递归遮 | `@RequestBody List<...>` 这类入参不少 |
| 截断长度与 `...(truncated,N)` 尾巴 | 大响应（搜索结果页）撑爆日志文件 |
| `resolveClientIp` 默认不采信 `X-Forwarded-For`；并断 `getRemoteUser()` 为 null | 前者是 D27 那条教训的可执行版本；后者是**改前写法的反证**（防止有人改回去） |

**局限要说清**：以上证明的是「脱敏函数正确」，**不证明**「日志文件里真的没有凭据」—— 后者要在统一步验里对真文件 grep（清单 B6 第一条）。别拿单测绿了当"凭据不落盘已交付"。
**`T-37` 的断言强度**：`assertNull(request.getRemoteUser())` 是在 `MockHttpServletRequest` 上断的，真容器（Tomcat 无 Principal）下的形态仍需统一步验从实际日志行确认。

## 12. Q5-a：守卫 SQL 与事务回滚进网（2026-09-22，10 条，命令级连跑 3 次全绿）

四个新文件全在 `mall-portal/src/test/java/com/dev/mall/portal/it/`，**零生产代码改动**：

| 文件 | 职责 | 为什么是这个形状 |
|---|---|---|
| `MallMysqlContainer` | JVM 内**单例** `mysql:8.0` + 四份仓库 SQL 灌一次 + 表数≠**78** 即失败 | 单例 = 同一次 mvn 里多个 IT 类共用一台库（16GB 硬约束）；整脚本一次发出 + 排空多结果集（§3.2 那条：按 `;` 切会切断含分号的中文商品描述）；**夹具与回读一律走裸 JDBC**，断言不经过被测的 MyBatis 映射 |
| `GuardSqlTestConfig` | 最小 Spring 上下文：Hikari **32** + 生产同款 mapper 扫描面（`MyBatisConfig.java:12`）与 `mapper-locations`（`application.yml:54-57`）+ `@EnableTransactionManagement(proxyTargetClass=true)` | 不起 `MallPortalApplication` ⇒ nacos/Redis 会话/RabbitMQ/sa-token 全不在网里，而**守卫 SQL、真映射、真事务代理**三样是真的。`proxyTargetClass=true` 与 Boot 默认一致，让「注解写在实现类方法上是否生效」本身成为被测对象（B1 的 T-04 修法就是这个口径）。唯一替身是 `UmsMemberService.getCurrentMember()`：按 ThreadLocal 给身份，走的是 §5 早定档的「直调 Service 并显式传 memberId」 |
| `CouponGuardIT`（6 条） | `T-27` + `T-27附带` | 见下表 |
| `OrderStockGuardIT`（4 条） | `T-24` + `T-25` + 支付侧库存口径 | 断言落在 DAO 而不是 `generateOrder`：守卫在 SQL 里（`PortalOrderDao.xml:71-76`），走整条下单链路要把购物车/促销/订单落库/MQ 全拖进来 = 步骤 2 的活 |

每条判据的实测形状（`mvn -o -pl mall-portal test -Dtest=CouponGuardIT,OrderStockGuardIT -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false`，3 次都是 10/10；两个并发用例内部各再连跑 3 轮 ⇒ 并发场景共 9 次）：

| 用例 | 钉住的行为 | 阳性对照在哪 |
|---|---|---|
| `decreaseCountOnlyPassesCouponsWithinAllFourGates` | `count>0` + enable/start/end 三窗；被挡下的券余额不被改动 | 末尾一条同形状窗口内券 `decreaseCount` 返回 1、`count` 5→4 |
| `decreaseCountTreatsNullReceiveCountAsZero` | `receive_count` 是 `COALESCE(...,0)+1`，NULL 不是写回 NULL | 该档自身即反例档（写成 `receive_count+1` 就会得 NULL） |
| `insertHistoryIfQuotaLeftEnforcesPerLimitPerMember` | `per_limit`=1/2/NULL 三档的限领判定 | `per_limit=1` 拒第二次之后**换会员仍放行**（否则 WHERE 变成全局判定 = 限领改成了限量）；NULL 档三次都放行 |
| `concurrentClaimsNeverOversellTheLastCoupon` | `count=1` 两会员并发各领 1 张 → 恰好 1 成功、`count` 落 0 **不为负**、`receive_count`=1、history 1 行 | 同测试内成功方必须存在（`successCount==1`），否则「两边都失败」也会得到 count=0 的假绿 |
| `failedClaimRollsBackItsOwnQuotaDecrement` | `count=10/per_limit=1` 同一会员并发两次 `add()` → 1 成功，**最终 `count=9` 而非 8** | 失败文案必须恰为「您已经领取过该优惠券」：若是「已经领完」就说明扣减根本没发生、这条回滚断言会变假绿。再配 `unlimitedCouponAllowsTwoSequentialClaims...`（两次都提交的顺序两领实测 `count` 10→**8**）⇒ 9 只可能来自回滚 |
| `lockSkuStockNeverLetsConcurrentOrdersOversell` | `stock=5/lock=0` 上 20 线程各锁 1 件 → 恰好 5 行返回 1、`stock` 不动、`lock_stock=5`、夹具段无负数 | 「20 个线程都要有返回」+「行数总和恰等于 5」（防线程被吞造成假绿） |
| `lockSkuStockGuardComparesRemainingStockInclusively` | 守卫是 `>=` 不是 `>`：剩 3 买 3 放行；剩 3 买 4 零行且**不留部分扣减** | 同一行先放行一次（1 行）再拒一次，两档都在 |
| `updateSkuStockDeductsStockAndReleasesLockOnPayment` | 「下单只加 `lock_stock`、支付才扣 `stock`」的口径（`stock` 10→8、`lock_stock` 3→1） | 同一条语句里两个 CASE 各自可核对 |
| `updateOrderStatusOnlyRewritesWhenExpectedStatusMatches` | `expectStatus` CAS：首次 0→1 一行、**重复回调 0 行**、已付单不被超时取消覆盖、不存在的 id 0 行 | `expectStatus=null` 无条件改（后台批量用的这一档）必须仍 1 行 |
| `unlimitedCouponAllowsTwoSequentialClaimsBySameMember` | `per_limit=NULL` = 不限领，同一个人顺序两领都要成功（测成拒就是改错） | 上一条的对照 |

**三条边界照实记**：① `releaseSkuStockLock` / `updateSkuStock` 的「无 WHERE 守卫」**故意没测** —— 那是 B4 有意未改的 `T-24附带`（释放有两个入口，加守卫会把「重复释放静默写负」变成「静默跳过」，须与 `paymentIdempotentGuard` 一起设计），把它断成「期望写出负数」等于把缺陷固化成需求；② 秒杀侧 `lockSeckillStock` 未进网（步骤 3，`@MapperScan` 那时要加 `com.dev.mall.portal.seckill`）；③ 单例容器是 **JVM 内**粒度，将来若给 surefire 开并行执行，`negativeLockRows()` 这类「按 id 段统计全表」的断言要改成按类前缀隔离（见 `error/2026-09-22-Q5a轮-等用户口径的两项与测试底座起点.md` §3②）。
**默认门禁不受影响**：两条 `mvn -o test` 都仍是 **43 条**（新用例带 `@Tag("integration")`，`pom.xml:34` → surefire `:339` 生效）。**回收判据**：`docker ps -a --format '{{.Names}}' | grep -ciE "ryuk|testcontainers"` 跑完实测 **0**。

## 13. Q5-b：HTTP 链路五条进网（2026-09-22，`PortalHttpChainIT`，三个 IT 类同一次 mvn 连跑 3 次 15/15）

**这一层第一次让 portal 的真 servlet 上下文对着容器起来**，把「响应形态约定」写成断言 —— 以前 B1/B2/B4 的 18 条判据全靠 curl，改坏了 CI 不会红。

| # | 判据 | 断言形态 | 阳性对照 |
|---|---|---|---|
| 1 | `T-40` portal 侧：无会员会话不能是裸 HTTP 500 | `POST /member/coupon/add/{id}` 匿名 → `HTTP 200` + `$.code == 401`（`PortalSaTokenExceptionHandler.java:24-25`） | 同上下文里 `GET /seckill/sessions` → `200 + code:200` |
| 2 | `T-29` 分页上界守卫**在真链路里注册生效** | `GET /seckill/sessions?pageSize=100000` → `200 + code:404` + `Content-Type` 含 `UTF-8` | 同路径 `pageSize=20` → `200 + code:200` |
| 3 | SUCCESS 全链路往返（HTTP→Service→DAO→容器库） | 只有本测试插入的 `sms_flash_promotion_session` id=970001 那一行读得回来：`$.data[?(@.sessionId==970001)].name == 'IT-SESSION'` | `listSessions()` 无过滤（`SeckillSessionService.java:54-70`）⇒ 断言自身即对照 |
| 4 | `D18` 限流**不包装** | 装 `FlowRule("/seckill/sessions", QPS, count=0)` 后 → **真 `HTTP 429`** + `text/plain` 含 `Blocked by Sentinel` | 撤规则（`loadRules(空)`）后同一请求立刻回 `200 + code:200` ⇒ 429 确实来自规则 |
| 5 | `B1` 回归：dev 端点未注册时是 404，不是被兜底接成 `200 + code:500` | `POST /order/paySuccess`（`mall.order.dev-endpoints.enabled=false`）→ **`HTTP 404`** | `GET /seckill/sessions` → `200` |

上下文的四条口径（每条都是实测出来的，不是设计出来的）：
① `@ActiveProfiles("it")` —— `application-dev.yml:12` 的 nacos `config.import` **无 `optional:` 前缀**，dev 文件一参与就必须连 Nacos（也不需要新建任何 `application-it.yml`，覆盖全走 `properties` + `@DynamicPropertySource`）；
② `SA_TOKEN_JWT_SECRET` 由 `@DynamicPropertySource` 给 `"it-transient-" + UUID.randomUUID()` —— 仓库里那行刻意无默认值（fail-loud，D38），**测试不得往仓库落任何像凭据的字面量**；
③ Rabbit 用容器默认 vhost `/` + `username/password = guest`（新容器没有共享实例上的 `mall` 用户与 vhost），监听容器 `auto-startup=false`，`@Scheduled` 三个间隔推到 1 小时（`fixedDelay` 首次执行仍会发生，但它只扫容器库，不影响断言）；
④ 中间件三台走 `PortalItMiddleware`（JVM 内单例，MySQL 复用 §12 那个 holder），**Mongo 不起**：portal 的 Mongo 是懒连接，后台监控线程每几秒报一次 `Connection refused` 属**预期噪声**，与断言无关。

🔴 **给后人的硬约束**：`com.dev.mall` 这棵包树下的测试类**不要带 `@Configuration`**。
`MallPortalApplication` 的 `scanBasePackages = "com.dev.mall"` 会把 `target/test-classes` 一起扫，
带 stereotype 注解的测试配置会进**生产上下文**（实测报 `No qualifying bean of type UmsMemberService: found 2: umsMemberServiceImpl, umsMemberService`）；
`@SpringJUnitConfig` 显式列出的类按 lite 配置类处理，`@Bean`/`@MapperScan`/`@EnableTransactionManagement` 一样生效（本轮改完 Q5-a 那 10 条仍全绿，这一点是跑出来的）。
这与统一步验修过的「servlet bean 打死反应式网关」（D40）是**同一个病的两个方向**。

**这一层测不到的（别以为五条覆盖到了）**：经网关的 401/403 与网关侧 GBK/429 形状（`mall-gateway` 是反应式，没有 servlet 上下文）、
秒杀侧 `lockSeckillStock` 与并发 A~H（步骤 3）、服务级两次支付回调（步骤 4），以及 §6 那张表里其余八条 B1 判据。

## 14. Q5-c：秒杀侧守卫与幂等口径进网（2026-09-22，`SeckillGuardIT` 8 条，IT 网累计 23 条）

只依赖一台容器 MySQL（不起 Redis/MQ），逐条对着 `SeckillDao.xml` 的 SQL 语义：

| # | 语句 | 判据 | 对照/为什么不算自欺 |
|---|---|---|---|
| 1 | `lockSeckillStock` | `stock=5/lock=0` 上 20 线程各抢 1 → **恰好 5 行、`stock` 不动、`lock_stock=5`**（内部 3 轮） | 同一行同一句先测出 5 次放行，再断其余 0 行 ⇒ 排除「0 行是因为行不存在」 |
| 2 | 同上守卫 | `>=` 语义：剩 3 买 3 放行；剩 3 买 4 → 0 行且 `lock_stock` **不留部分扣减** | 两个方向都在同一条用例里 |
| 3 | `releaseSeckillStock` | `AND lock_stock >= count` ⇒ 4→2→0 两次放行，**第 3 次 0 行且不停写成负数** | 🔴 这道闸**普通侧的 `releaseSkuStockLock` 没有**（`T-24附带` 有意未改）。将来动普通侧释放时容易把两边抄平，这条就是参照物 |
| 4 | `cancelSeckillOrder` | status CAS：待付款可关（1 行、`status→4`）、重复取消 0 行、**已付单关不掉** | 已付单那一档是阳性对照（同批次两个订单，只差 `status`） |
| 5 | `markCancelled` + `insertPurchase` | 同一 `idempotency_key` 第一次 1 行、**第二次 0 行**（否则库存被回补两次）、不存在的 key 0 行；`useGeneratedKeys` 真回填主键 | 三条分开断，回填为 0 会立刻暴露 |
| 6 | `countOccupied` | 只算 `cancelled=0`：两件里取消一件 → 从 2 变 **1**；没买过的商品 → 0 | G 用例（取消回补后 `reconcile` 不回退）的 DB 前提；排除「用 `IS NOT NULL` 糊过去」 |
| 7 | `uk_member_session_product_active` / `uk_seckill_member_idempotency` | 重复插同 `(member,session,product)`（仍占位）→ `DuplicateKeyException`；同会员同键二次插 → `DuplicateKeyException`；🔴 **换人复用同一枚幂等键 ⇒ 插得进**（批348 翻面：唯一键绑会员） | 🔴 见下面那条现状（批348 注） |
| 8 | `selectUnpaidExpired` | 前推 20 分钟的未付秒杀单被扫到；刚创建的、已付款的**都不被扫到** | 断言用具体 order id 的 `contains/doesNotContain`，不依赖列表长度 ⇒ 不会撞种子数据 |

🔴 **一条对 `T-19` 有直接影响的实测现状**（`T-19` 在用户手上，本轮只登记不实施）：把上一单 `markCancelled`（`cancelled=1`）之后，
同一 `(member_id, session_id, product_id)` **再插一条仍被 `uk_member_session_product` 拒** —— 表级唯一键与 `cancelled` 标志无关。
⇒ 「取消后放开重买」不是改一处业务判断就够：要么改键（**属 DDL，需用户授权 + DBA 评审**），要么把已取消行做成软删/归档（数据模型变更）。
可复跑证据 = 第 7 条的第三个断言。🔴 **批348 注（2026-10-13）**：那段现状的第三格（复用别人的幂等键 → `DuplicateKeyException`）已随「幂等键绑会员」翻面 —— 换人同键现在**插得进**，`SeckillGuardIT.uniqueKeysBackstopDuplicatePurchaseAndIdempotency` 现断的正是这一支；T-19 本体已于 2026-09-23 批18 甲档落地（旧段其余内容为当时读数）。

**边界（照实记）**：本类**不碰 Redis 与场次额度** —— B3 查出的「全链路没有任何一处校验 Redis 值 ≤ 场次量」与额度 CAS 都是移交项，
测成「已防」就是自欺；A~H 的服务级并发（Redis 令牌、`SeckillServiceImpl` 编排、`-3` 返回码、预热重入）仍待做。
**扫描面调平**：`GuardSqlTestConfig` 的 `@MapperScan` 已补齐 `com.dev.mall.portal.seckill`，与生产 `MyBatisConfig.java:12` 逐字一致
——测试上下文比生产窄会造出「只属于测试的绿」。
**读数**：`SeckillGuardIT` 首跑 8/8（32.28s）；四个 IT 类同一次 mvn **连跑 3 次 23/23**（01:32~01:34）；`mvn -o test` 逐模块 **15/2/10/16=43**、IT 类零出现；回收判据 0（**隔 20s 再数**）。

## 15. Q5-d：秒杀服务层门禁进网 + 一处跨零点现状被钉住（2026-09-22 02:0x~02:2x，`SeckillConcurrencyIT` 8 条，IT 网内累计 31 条）

| # | 判据（断的是服务层返回码/文案，不是 HTTP） | 对照 |
|---|---|---|
| 1 | `issuePass(null, …)` → 「请先登录后再领取抢购资格」且 **pass 键与 stock 键都不建**；给 memberId → 「抢购资格已登记」+ `expireSeconds=60` + pass 键 TTL ∈ (0,60] + **stock 键 = 场次量 3** | 同一用例内先负后正 |
| 2 | `grab` 数量 `null/0/2` → `FAILED/-5`，文案同时含「购买数量非法」与「限购 1 件」 | 断完三条回读 Redis 确认没被写 |
| 3 | 幂等键 `null` / 全空白 / 65 字符 → 三条都「缺少幂等键」 | 64 是 `idempotency_key` 列宽，不是风格 |
| 4 | `memberId=null` → 「请先登录后再参与本场秒杀」；不存在的会员号 → 「会员不存在」 | 两条分支不同（后者真查库） |
| 5 | 已有 `oms_seckill_purchase` → `LIMITED/-3 本场已参与过` 且**回显原单** `orderId`/`orderSn` | 回显为 0/null 会立刻暴露 |
| 6 | 🔴 记录 `cancelled=1` 后**仍是 `LIMITED/-3`** ⇒ `selectPurchase` 的 WHERE 不看 `cancelled`（`SeckillDao.xml:66-82`）⇒ **`T-19` 的服务侧现状**（与库侧 `uk_member_session_product` 一致） | 与第 5 条同用例两轮，只差 `cancelled` |
| 7 | 窗口两态：未来一小时 → `NOT_STARTED/-4 本场尚未开始`；已过去 → `ENDED/-4 本场秒杀已结束` | 两条共用 `statusAt` |
| 8 | 跨零点 + 预热重入：22:00~02:00 当晚 23:30 = `IN_PROGRESS`（B3 回归绿）；🔴 次日 01:30 = `NOT_STARTED` ⇒ **钉住缺陷 `T-45` 现状，不是验收**；`ensureStock` 连调三次余量恒 3、TTL > 60s | 两个方向都在同一条里 |

**两条给下一轮省时间的实测约束**：

1. 🔴 **「换号段」不等于隔离**：`SeckillGuardIT` 的收尾断言是号段级全局（`SELECT COUNT(*) FROM pms_sku_stock WHERE id >= 980000` 必须为 0），99 万段也在里面 ⇒ 新增 IT 类**必须自带 `@AfterEach` 逐表删除**（实测不删会让它那 8 条因新类残留全红）。别去放宽那条守卫——它是防自己污染 `countOccupied` 的。
2. 🔴 **服务级真并发要先解决「测试线程里的会员态」**：`grab` 的 `getItem(addressId)` → `getCurrentMember()` → `StpMemberUtil.getSession()` 依赖请求上下文；「把 memberId 显式传进 Service」只覆盖 `grab` 自己的参数，覆盖不到地址查询。
   🔴 **03:0x 实测推翻了我自己写在上一版里的解法**：`RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()))` + `StpMemberUtil.login()` 直接抛 `SaTokenContextException: SaTokenContext 上下文尚未初始化`（栈：`StpLogic.login:464 → setTokenValueToStorage:224 → SaHolder.getStorage → SaTokenContextForThreadLocalStaff.getModelBox:73`）—— 本项目 sa-token 装的是 **`SaTokenContextForThreadLocal`**，它的上下文由 web 过滤器建立，**`RequestContextHolder` 不是它的上下文来源**。⇒ 唯一没被证伪的路径是**让请求真走一遍 `DispatcherServlet`**（`@AutoConfigureMockMvc` 的 `perform()` 会初始化 sa-token 上下文），即 A/B/E 改写成「每线程一次 MockMvc 打 `/seckill/pass` + `/seckill/grab`」。✅ **04:1x 已按这条路进网**（口令不猜种子 hash，改用 hutool `BCrypt.hashpw` 现算随机串），取证 `error/2026-09-22-Q5e轮-sa-token上下文不是RequestContextHolder.md` 的「已解决」段与本文件 §17。

**读数**：`SeckillConcurrencyIT` 8/8 **连跑 3 次**（02:22 / 02:26 / 02:26）；五类合并一趟 `Tests run: 35, Failures: 0, Errors: 0`；`mvn -o test` 逐模块 **15/2/10/16 = 43**、BUILD SUCCESS、IT 类零出现；`ryuk|testcontainers` 残留 0（隔 20s 再数）。**本轮零生产代码改动**，取证 `logs/2026-09-22-Q5集成测试-服务级门禁与跨零点现状.md`。

## 16. 门禁基线 43 → **50**（2026-09-22 04:0x，三件缺陷收口时新增 7 条）

| 模块 | 改前 | 改后 | 新增的 7 条 |
|---|---|---|---|
| mall-common | 15 | **19** | `GlobalExceptionHandlerTest` +2（`QueryTimeoutException` 被接住、反射钉住登记清单的正反例）｜`WebLogSanitizerTest` +2（`echoesCredentialInData` 的精确匹配正反例、`data` 只在被声明为敏感时遮且必须返回新树） |
| mall-portal | 16 | **19** | `SeckillContractTest` +3（跨零点次日段 `IN_PROGRESS`、`secondsToEnd` 在尾巴里是真实余量、非跨零点场次逐字不变） |
| admin / search | 2 / 10 | 不变 | — |

IT 侧另有一条语义翻面：`SeckillConcurrencyIT.windowAcrossMidnight` 从「钉住缺陷现状（`NOT_STARTED`）」改成「验收（`IN_PROGRESS`）」——**它就是 `T-45` 的回归闸门**，将来把 `startAt` 改回去会立刻红。读数：`mvn -o test` = **19 + 2 + 10 + 19 = 50 全绿**（03:52），六类合并一趟 `Tests run: 35, Failures: 0, Errors: 0`（04:00，改完 mall-common 之后重跑）。取证 `logs/2026-09-22-Q5集成测试f-三件缺陷收口.md`。

## 17. Q5-g：服务级真并发 A/B/E 进网（2026-09-22 04:1x~04:2x，`SeckillConcurrencyIT` 8 → 11 条，IT 网内 31 → **34**）

| # | 判据 | 实测读数 |
|---|---|---|
| A | 场次量 3，6 个会员各持通行证经 MockMvc **真并发**抢 | **恰好 3 个 `SUCCESS/1`** + `oms_seckill_purchase` 3 行 + Redis 余量 **0**；🔴 失败方是 `FAILED/-1` 而非 `SOLD_OUT/-1` —— `fromLua()` 只在「进 Lua 前读到的余量已归零」时才给 SOLD_OUT ⇒ **只按码断，不把状态名当契约** |
| B | 同一枚 token 并发两单 | 只 1 个 SUCCESS、purchase **恰好 1 行**；🔴 第二单是 `NO_PASS/-2` —— 通行证在 Lua 里 `GETDEL` 一次性消费，**先于限购回显与唯一键**；`LIMITED/-3` 那层由 Q5-c/Q5-d 的库侧与直调用例钉住（两层各测各的） |
| E | `handleTimeoutCancel` 连打两次 | 第一次 `true` + 余量回到 3 + `cancelled=1`；**第二次 `false` 且余量不再变** ⇒ 闸门是 `markCancelled(idempotencyKey)`；🔴 消息里漏传该键时**第一次就会 false**（本轮踩过） |

**接线口径**：`@AutoConfigureMockMvc` → `POST /sso/login`（form 参数；口令由 hutool `BCrypt.hashpw` 现算，**不猜种子 hash 的明文**）→ 带 `Authorization: Bearer <token>` 打 `POST /seckill/pass`、`POST /seckill/grab`；
**禁止 mock `UmsMemberService`**（否则「地址归属校验」这条被测语义变成假的）。sa-token 上下文只能由 web 过滤器建立这件事见 §15 的更正段。
**读数**：11 条**整条命令连跑 3 次**全绿（04:18 / 04:20 / 04:21）；六类合并一趟 **38/38**（04:22，= IT 网内 34 + `ContainerSmokeIT` 4）；默认 `mvn -o test` **50 全绿**（本轮零生产代码改动）；`ryuk|testcontainers` 残留 0。
**仍在网外**：MQ 投递→消费端真实回补（`auto-startup=false`，且 `T-18` DLX 在运维手上）、`seckill.enabled=false` 门禁分支、Redis 额度 CAS（移交项）。取证 `logs/2026-09-22-Q5集成测试g-服务级并发进网.md`。


## 18. Q5-h：支付回调幂等的服务级判据进网（2026-09-22 04:40~05:2x，`PaymentCallbackIT` 3 条 + `SeckillDisabledIT` 1 条，IT 网内 34 → **38**）

四条判据全在**服务级**，一次都没接 sa-token —— `paySuccess` 与 `cancelTimeOutOrder` 都不碰 `getCurrentMember()`
（这条边界是本轮自己读码确认的，不是沿用旧结论）：

| # | 判据 | 实测读数 |
|---|---|---|
| 1 | `paySuccess(orderId, payType)` 顺序打两次（`OmsPortalOrderServiceImpl.java:272-287`） | 第一次 `markPaidById` CAS **1 行** ⇒ `stock 50→48`、`lock_stock 2→0`、`status→1`、`pay_type=1`；第二次带 `payType=2` ⇒ **返回 0**，`stock`/`lock_stock` **一处都不再动**、`pay_type` 仍是 1（那条 UPDATE 连行都没碰上）。🔴 断的是「只减一次 + 只释放一次」，不是「状态没变」 |
| 2 | 同一单被**两线程同时**回调（支付宝回调 + 主动查单的真实形状） | 恰好一方返回值 > 0，最终 `stock=48`、`lock_stock=0`、`status=1`；输的一方在 `UPDATE ... WHERE status=0` 上等行锁、拿到锁时对方已提交 ⇒ 匹配 0 行。**用例内部 3 轮 + 整条命令连跑 3 次** |
| 3 | `cancelTimeOutOrder()` 不得扫掉已支付订单（`:289-321` 逐单 `updateOrderStatus(ids,4,0)`） | 未付老单 → `status=4` 且 `lock_stock` 归还（**阳性对照**：证明扫描真跑到了这一批）；已付老单 → `status`/`lock_stock`/`pay_type` 三处**都不动**。返回值断「== 调用前落在超时窗口里的待付单数」，🔴 **不硬编码 1** —— 容器库 `oms_order` 有 65 条种子行，写死数字等于对种子数据做猜 |
| 4 | `seckill.enabled=false` ⇒ `grab` 第一行即返回（`SeckillTradeService.java:95-97`） | `FAILED / -5 / 秒杀未开启`、`orderId` 为空、`stock`·`pass`·`bought`·`order` 四个键全 `hasKey=false`、`oms_seckill_purchase` 零行；同上下文阳性对照 = 夹具场次此刻确实 `IN_PROGRESS`（否则「场次没开」也能让这四项通过） |

**夹具口径**：`oms_order` 待付款（`status=0`、`pay_type=0`、`coupon_id`/`use_integration` 留 NULL ⇒ 取消路径不碰券表与会员表，
依据 `OmsPortalOrderServiceImpl.java:558-559`）+ `oms_order_item`（`product_sku_id` 指向自建 `pms_sku_stock`）+ 自建 `pms_product`；
超时条用 `create_time = NOW() - INTERVAL (normal_order_overtime + 30) MINUTE`，分钟数从 `oms_order_setting` 现读（种子 = 120，`mall.sql:848`）。
号段 **99.5 万**（`995_xxx`），`@AfterEach` 逐表删，并**自带离段自检**：
`SELECT GROUP_CONCAT(id) FROM oms_order / pms_sku_stock WHERE id >= 980000` 必须为 `NULL`。

🔴 **本轮把一条隐雷拆掉了**：`SeckillGuardIT` 的号段守卫（`oms_order WHERE id >= 980000 == 0`，`SeckillGuardIT.java:67-69`）
原来是**顺序依赖**的 —— `SeckillConcurrencyIT` 的 A/B/E 经真 HTTP 建出来的 **5 条订单（3+1+1）从来没删**，
只要同趟里有个类显式插过 98 万段以上的 `oms_order`（本轮 `PaymentCallbackIT` 插 `995_101~104` 把该表 AUTO_INCREMENT 顶到 995_105），
它的 8 条就会全红且计数恒等于 5。已在 `SeckillConcurrencyIT.removeFixtures()` 里按本类会员号段补删 `oms_order`/`oms_order_item`。
**规矩**：经 HTTP 建单的 IT 必须连订单一起删，别指望号段守卫替你兜。

**读数（`date` 原文）**：新类整条命令连跑 3 次 **4/4**（04:57:20→04:58:17；05:20:56→05:21:42→05:22:29→05:23:17）；
`SeckillConcurrencyIT` 改后 **11/11 ×3**（05:24:40 / 05:25:28 / 05:26:17）；**八类合跑 `Tests run: 42, Failures: 0, Errors: 0`**（05:19:02~05:20:31）；
`mvn -o test` **50 全绿**（05:23:40~05:23:52）；`ryuk|testcontainers` 残留 **0**；**零生产代码改动**。

**合跑必用的命令**（这台 16GB + 页面文件偏小，不限内存会在最后一类把 forked JVM 跑崩，且表现为「读数少一类」不是失败）：

```
mvn -o -pl mall-portal test "-Dtest=*IT" -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1"
```

`spring.test.context.cache.maxSize` 这个名字是从 `spring-test-6.2.6.jar` 的 `ContextCacheUtils.class` 常量池读出来的（默认会把 4 枚 full-boot 上下文同时留在堆里）。
单类跑不必带。另两条命令级事实：`-Dtest` 的多类分隔符**只认逗号**（写 `A+B` 会 0 条测试仍 `BUILD SUCCESS`）；
`-Dtest='*IT'` 在 reactor 全局会撞上「本模块没有同名测试」⇒ 合跑用 `-pl mall-portal`。

**仍在网外**（别把 §18 的四条当成这些的替身）：MQ 投递→消费端真实回补（监听容器 `auto-startup=false`，`T-18` DLX 在运维手上）、
**G 用例：取消回补后 `reconcile` 不回退**、Redis 活动额度 CAS（移交项）、`releaseSkuStockLock`/`updateSkuStock` 的无 WHERE 守卫（B4 有意未改，故意不写成期望为负）。
取证 `logs/2026-09-22-Q5集成测试h-支付回调幂等进网.md`、`error/2026-09-22-Q5h轮-嵌套TestPropertySource不改属性.md`。


## 19. Q5-i：`reconcile` 不回退（G 用例）进网，Q5 四个步骤收齐（2026-09-22 05:4x~05:5x，`SeckillConcurrencyIT` 11 → **12 条**，IT 网内 38 → **39**）

被测的是秒杀余量的**校对兜底**：`SeckillSessionService.reconcile(Long):197`（口径见同文件 `:193-196` 与 `:155` ——
「目标余量 = 场次总量 − 未取消的已购量，按差值调整而不是回写总量」），调用方 `SeckillPreheatTask.reconcileActive():70`。
B3 把 `ensureStock` 改成与它同口径之后，这条兜底一直没有自动化断言。

| 档 | 判据 | 实测读数 |
|---|---|---|
| ① | 建单成功后（Redis 余量 2、`countOccupied` 1）跑 `reconcile(sid)` | `adjusted == 0`，余量仍是 2（不改动、也不顺手回涨成场次量） |
| ② | 🔴 **阳性对照**：把余量凭空写成 `9` 再跑 | `adjusted == 1`，余量被按 DB 收回 **2**；日志原文 `秒杀库存校对 sessionId:990001 productId:990101 redis:9 -> target:2` |
| ③ | `handleTimeoutCancel`（带 `idempotencyKey`）回补到 3 之后再跑 | `adjusted == 0` 且余量**停在 3 不回退**；连跑第二次仍 `0`/3。🔴 若 `countOccupied` 忘了排除 `cancelled=1`，这里会被打回 2 = **同一件货二次扣减**，正是 G 要拦的形状 |

**前置（两条都会被漏掉，漏了整段空转）**

1. `reconcile` 第一行取 `currentPromotion()`（`:72-81`，条件 `status=1` 且今天落在 `start_date~end_date`，**不带 `ORDER BY` 的 `get(0)`）——
   库里唯一那条种子活动是 `mall.sql:1907` 的 `2022-11-09 ~ 2023-12-31`（已过期），所以夹具必须自己插一条当天在场的活动，
   并把 `sms_flash_promotion_product_relation.flash_promotion_id` 指过去；本类活动列名是 **`title`**（不是 `name`）。
2. 🔴 **日期一律由 JVM 算再拼字面量**（`LocalDate.now()` / `plusDays(1)`）。**容器时区是 UTC**：
   05:46（北京）时 SQL 侧的 `CURRENT_DATE` 还是 **09-21**，与 `currentPromotion()` 用的 JVM 日期差一天 ⇒
   `end_date >= today` 不成立 → 活动取不到 → `reconcile` 直接 `return 0`，而三条否定式断言**当时全部通过**。
   这一条是被 ② 档（阳性对照）当场拽红的（`expected: 1 but was: 0`）⇒ **「断言什么都没发生」的判据必须配一档「同样的输入下它确实会发生」**。

**读数**：12/12 **整条命令连跑 3 次全绿**（05:48:37 / 05:49:25 / 05:50:14）；八类合跑 **43/43**（05:51:20~05:52:46）；
`mvn -o test` **50**（05:53:17~05:53:29）；回收残留 0；**零生产代码改动**。
⚠️ 覆盖面照实记：测的是 `reconcile(sessionId)` **函数本体**；`reconcileActive()` 这个 `@Scheduled` 入口在测试上下文里被推到 1 小时，**定时链路真跑一次校对没测**。

**Q5 至此四个步骤全进网**（T0 4 + MockMvc 5 + 秒杀 DB 侧 8 + 秒杀服务级 12 + 开关格 1 + 支付回调 3 = IT 网内 39）。
仍在网外、别当成已测：MQ 真实投递→消费端回补（`auto-startup=false`，`T-18` DLX 在运维手上）、Redis 活动额度 CAS（移交项）、
`releaseSkuStockLock`/`updateSkuStock` 无 WHERE 守卫（B4 有意未改，故意不写成期望为负）、`T-19` 取消后放开重买（需 DDL 授权）。
取证 `logs/2026-09-22-Q5集成测试i-reconcile不回退与Q5收口.md`、`error/2026-09-22-Q5h轮-嵌套TestPropertySource不改属性.md` §4。

## 20. Q9-b：内部凭据守卫进网（2026-09-22 13:1x~13:2x，`mall-common` 19 → **24 条**，门禁 50 → **55**）

新增 `InternalAuthInterceptorTest` 5 条，**全部零服务**：
① 正确凭据放行（**阳性对照放第一个**，否则"接口本来就不通"会伪装成"鉴权生效"）；② 缺凭据被拒且是**真 HTTP 401** + body `code:401` + UTF-8；③ 错凭据被拒；④ `null`/空串/全空白三种"没配"都在**构造期**抛 `IllegalStateException`（fail-loud 的落点）；⑤ 被拒响应体不得回显期望凭据。

⚠️ 两条边界，别读成"已验完"：
- **装配生效**只能靠起服务（`@SpringBootTest` 的上下文测试整类带 `@Tag("integration")`，`-Dtest=` 也绕不开排除），守卫是否真挂在 `/internal/**` 上留给 Q9-c 直连 `:8085` 实测。
- ⚠️ **55 条对"删归属门"这件事是盲的**：实测 `grep -n "refund(\|svc\." AlipayRefundServiceTest.java` **无输出** —— 该测试类只测 `buildRefundTradeNo` 静态方法，全仓没有用例调用过 `refund(...)`。所以归属门的删除没有任何单测钉住，只有 Q9-c 的 HTTP 判据能覆盖（不要把这条写成"靠编译发现过"）。

---

## 21. Q10：验证码防刷的判定逻辑进网（2026-09-22 16:0x~16:16，`mall-portal` 25 → **30 条**，门禁 64 → **69**）

新增 `AuthCodeRateLimitTest` 5 条，零服务。夹具是 **stub 版 `UmsMemberCacheService`**（不是 Mockito 全方法 mock）：只实现计数键读写，其余缓存方法一律 `throw`（否则"没走到分支"会被假绿掩盖 —— 与 D40 那条"判据要能抓住旧实现"同族）。钉住的五件事：

| # | 断言 | 为什么值得钉 |
|---|---|---|
| ① | 首次取码返回 **6 位数字码**并写进缓存，且两个计数器各被走到一次、窗口值取自配置（`sendInterval`=60 / `sendDaily`=86400） | 没有这条正向，后面四条"被拒"都能被"根本没走到发码"伪装；窗口值写死在代码里也算红 |
| ② | 间隔键 `>1` 时拒绝（文案含「频繁」）且**一次都不发码** | 否则"被频控"与"照样发出去"两种实现都能过 |
| ③ | 当日键 `>auth-code-daily-limit` 时拒绝且**不发码**（`dailyReturn=11` / 上限 10） | 阈值语义（滚动 24h 不是自然日）唯一的 JVM 内证据 |
| ④ | 命中真码即 `delAuthCode` + `delCounter:verifyFail`，**同一个码第二次验不过** | 不删就是同一个码在 TTL 内可反复重置密码 |
| ⑤ | 错码累计达 `auth-code-max-verify-fail` 即删码，且失败计数窗口 = 验证码 TTL（90s） | 6 位码只有 1e6 组合，不封顶等于可穷举；窗口不同寿命会留下"码已废、计数还在"的空档 |

🔴 **本轮同时更正一条写在 `docs/architecture.md:37` 的判据姿势**：作废路径会把 `verifyFail` 键**删掉**，所以「键还在不在」这一面对⑤是**反向**的（读不到才算生效）；本轮把运行态证据面改成**码键存在性 + portal 日志 `验证码连续校验失败 5 次，已作废` 两条一起看**，并**先跑"错 1~4 次码键必须仍在"这一档当阳性对照**（`.qoder-tmp/q10_j3.py`，读数 §2）。
⚠️ **没进网的部分照实列**：`incrAuthCodeCounter` 的 `expire` 补偿分支（要真 Redis）、真实 Redis 下 `incr` 与 `del` 的时序、以及 XFF 那条"换桶"问题 —— 后者本轮已用真请求判成**空操作**（限频键里无 IP 维度，`docs/security-review.md` T-26 行）。

## 22. 第②步：ES 写侧的路径契约进网（2026-09-22 17:2x~17:4x，`mall-search` 10 → **13 条**，门禁 69 → **72**）

四个会改 ES 索引的端点从 `/esProduct/*` 挪进 `EsProductInternalController`（类级 `/internal/esProduct`）之后，
「写侧到底在不在守卫覆盖面内」这件事必须有人钉住 —— 守卫只认路径前缀，把某个写方法挪回 `/esProduct` 下是**编译期与单测都看不出**的回归。

| # | 断言 | 为什么这条形状才算数 |
|---|---|---|
| ① | `InternalAuthInterceptor.PATH_PATTERN` 恰为 `/internal/**` | 改这一行等于扩大守卫语义（该类注释写着「新增内部接口只往 `/internal/` 放」），必须显式红 |
| ② | **反射读注解**得出 mall-search 全部写端点（POST/PUT/DELETE/缺省 `method`），逐个必须匹配 `PATH_PATTERN`，且写端点数恰为 4 | 手写死路径字符串的断言改了注解也不会红 ⇒ 从 `@RequestMapping` 的类级 + 方法级值拼出真实路径 |
| ③ | 读端点必须**不**匹配 `PATH_PATTERN` | 反向钉：把 `/search/simple` 之类挪进 `/internal/` 会让免登录检索变成要内部凭据，前端直接挂 |

🔴 **阳性对照做过（自测不自绿）**：把 `EsProductInternalController` 的类级前缀临时改回 `/esProduct` 后重跑，`②` 当场红并列出四条
（`EsProductInternalController#delete -> /esProduct/delete/batch` 等），改回即 3/3 绿。⚠️ 这一趟第一次跑**没红** ——
`mvn -o -pl mall-search test` 的增量编译没识别到源文件改动（class 的 mtime 还是改前的），加 `clean` 重跑才拿到真读数。

### 22.1 补账：门禁 55→58→64 两跳此前只在 `logs/` 里，本表把来源钉全（第①步查出的文档缺口）

| 跳 | 新增测试类 | 落在哪个模块 | 出处 |
|---|---|---|---|
| 50 → 55 | `InternalAuthInterceptorTest`（守卫 5 条） | `mall-common` 19 → 24 | §20（Q9-b） |
| 55 → 58 | `RefundStatusGateTest`（`T-45` 状态门 3 条） | `mall-portal` 19 → **22** | `logs/2026-09-22-Q9d后台按钮与T45状态门修正.md` |
| 58 → 64 | `RefundIdempotencyGateTest`（`T-47` 3 条）+ `InternalAuthInterceptorTest` 指标 3 条 | `mall-portal` 22 → **25**、`mall-common` 24 → **27** | `logs/2026-09-22-OPS1判据核查查出T47与指标落地.md` |
| 64 → 69 | `AuthCodeRateLimitTest`（防刷判定 5 条） | `mall-portal` 25 → **30** | §21（Q10） |
| 69 → **72** | `EsProductInternalGuardTest` 3 条 | `mall-search` 10 → **13** | 本节 |
| 72 → **73** | `SeckillQuotaCasTest` 2 条，另删掉 1 条指向已删脚本的旧契约用例 | `mall-portal` 30 → **31** | §23 |

⚠️ 计数逐模块核对过（27/2/13/30），不是只加总数：`mall-common` 的 3 条指标用例与守卫 5 条同在 `InternalAuthInterceptorTest`（现 8 条 `@Test`）。

## 23. M0：秒杀活动额度的统一 CAS 进网 + 四条判据真跑（2026-09-22 23:40 ~ 09-23 00:3x，`mall-portal` 30 → **31 条**，门禁 72 → **73**）

**改了什么**：`lua/seckill-grab.lua` + `SeckillGrabScript` 删除，换成 `lua/seckill-quota-cas.lua` + `SeckillQuotaCas`
（扣减 / 回补 / 补偿 / 钳位四方向同一把，不变式 = 任何一次写入后余量 ∈ [0, 场次量]）；
`SeckillTradeService.handleTimeoutCancel` 的裸 `increment` 与 `rollback` 的读-改-写一并换掉；
新增 SQL `SeckillDao.selectQuotaCeiling`。生产代码四个文件 + 一把脚本，见提交（本轮 `last_result` 有号）。

**单测 +2 −1**：新增 `SeckillQuotaCasTest` 2 条（① 调用面契约：四种写侧同一把脚本、只差 `delta` 变号、
参数顺序与「脚本无返回值 ⇒ 降级成失败码」；② 脚本文本不变式：无 BOM、`GETDEL`/`HINCRBY` 在位、
两条钳位语句在位、**不得出现裸 `call('INCR`/`call('DECR`**）。
删掉 `SeckillContractTest.grabScriptIsBomFreeAndDoesPassStockLimitAtomically` —— 它验的是**已不存在的文件**，
其覆盖面被新类的第 ② 条完整吃掉（还多了一条 TTL 带回）。⇒ portal 30 → 31、门禁 72 → **73**。

**IT 网内 +2**（M-REG 网外六块的第 ⑥ 块随本轮收掉）：`SeckillConcurrencyIT` 12 → **14 条**：
`inflatedQuotaIsClampedBeforeAnyDeduction`（写 9999 ⇒ `ensureStock` 压回场次量 + TTL 带回；
阳性对照 = 写成合法值时**不回涨**但补有效期）、
`cancelReplenishSharesTheSameCeiling`（脏值 + 真取消回补 ⇒ 停在 `FLASH_COUNT`，🔴 改前形态是 10000；重投不二次回补）。

**读数（`date` 原文，全部真跑）**：
`mvn -o test` **73 全绿**（27/2/13/31，00:24:12→00:24:24）；
IT 八类合跑 **`Tests run: 45, Failures: 0, Errors: 0`**（00:18:39→00:20:31，带限内存 argLine）；
`SeckillConcurrencyIT` 整条命令**连跑 3 次 14/14**（00:20:49 / 00:21:51 / 00:22:49）；
ryuk/testcontainers 残留 **0**。

🔴 **顺带把一条推算换成实跑**：状态头 `next_run_hint` 里「IT 八类现算 46 条」的 `ContainerSmokeIT=5`、`SeckillDisabledIT=3`
两项与实跑不符（**4** 与 **1**）⇒ 46 从来不是跑出来的数，已按 45 更正。旧数链：39（Q5-i 网内）→ 42/43（同批合跑）→ 本轮 45。

✅ **这一行在批9（2026-09-23 13:0x，A 档零服务）翻面了 —— 断言已经进网**：`RabbitMQ 真投递 → 消费端回补` 由批7 新增的
`mall-portal/src/test/java/com/dev/mall/portal/it/SeckillScheduledAndMqIT.java` 吃掉，格名
`realDeliveryReplenishesQuotaThroughConsumer`（HEAD `:181`），该类把监听容器**打开**跑
（`:69` `spring.rabbitmq.listener.simple.auto-startup=true`，🔴 其余 IT 仍是 `false` ⇒ 「IT 一律关着监听器」这句到此作废），
直投 `mall.seckill.cancel` 后断言回补 1 件 + `purchase.cancelled=1` + `oms_order.status=4`。
**本批没有重跑它**（A 档不起服务）；可查证的最新一次绿 = 批8 末的三模块合跑
（`.qoder-tmp/it-b10-combined.log:2544` `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0 … in SeckillScheduledAndMqIT`，12:16:56）。
M0 那轮的黑盒读数照实留在下面当历史，别再拿它当「断言缺失」的证据：
三条 `delayMs=20000` 的日志 + 三行「秒杀订单超时已取消」+ `purchase.cancelled=1` + `oms_order.status=4` + `pms_sku_stock.lock_stock` 归零。

🔴 **但别把本节读成 M-REG 全清**，网外只剩三块：① `TTL → 死信`那一跳（批7 现证监听容器活着、缺口在 TTL→DLX 链路本身，
`mall.seckill.dlx` 无 owner 属**已移交用户的 `T-18`** ⇒ IT 里不补）；② 超时**取消扫描**那条断言（`T-49`，批7 之后不在 HEAD 里，要从零写）；
③ 本条 `releaseSkuStockLock` / `updateSkuStock` 无 WHERE 守卫 ⇒ **设计稿已出**（`docs/backend/stock-release-guard-design.md`，
推荐「逐行守卫 + 0 行就抛」，零 DDL），🔴 **实施属功能语义变更、等拍板**，故这条仍是 ⬜。

**M0 四条判据的验收命令**（夹具：`sms_flash_promotion_session` + `sms_flash_promotion_product_relation`，
场次量 3 / `limit` 1 / 跨零点 22:00~02:00；探测会员走 `/sso/register`）：

```bash
docker start mall-nacos mall-redis mall-rabbitmq mall-mysql
mvn -o -pl mall-portal spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8 \
  -Dseckill.reconcile-scan-ms=3600000 -Dseckill.order-overtime-ms=20000 -Dseckill.cancel-sweep-ms=3600000"
# 判据①：SET 9999 → describe 一次即压回 3；五路 grab 只成交 3（建单数 ≤ 场次量）
# 判据②：正常余量 3 → 2 精确 −1；未领通行证那一路仍 NO_PASS/-2 且余量不动
# 判据③：5 路并发恰好 3 单 → 真 MQ 到期回补 →「9999 + 回补」余量仍是 3 → 落单方再抢后有效占用 ≤ 3
mvn -o -pl mall-portal test "-Dtest=*IT" -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1"
```

---

## 30. 基线 99 → **106**（2026-09-24 08:2x 批21）

- 默认门禁 `mvn -o test`：**106 条全绿 / `BUILD SUCCESS` / 14.375 s**（08:28:14 实测）。逐模块 common **32** / mbg 0 / admin **11**（原 4，+7）/ search **13** / portal **44** / gateway **6**。
- 新增的 7 条全在 `mall-admin/src/test/java/com/dev/mall/service/impl/ProductIndexSyncServiceTest.java`，钉的是 ES 单条同步的形状：提交前一次都不碰 ES（阳性对照 = 不在事务里就当场排队）、下架/软删/行不存在 ⇒ 走 `delete` 而不是 `create`、本仓失败体 `HTTP 200 + code:500` 与传输异常都算失败且共 4 发后放弃、中途成功即停、开关关掉一条调用都不发。
- 🔴 变异证明（两处咬不同判据）：M-A 把「该不该在 ES 里」判成恒真 ⇒ `unpublishedProductsLoseTheDocumentInsteadOfBeingReindexed` 红；M-B 把 afterCommit 注册改成注册即执行 ⇒ `transactionDefersTheSyncUntilAfterCommit` 红。还原后 `Tests run: 7, Failures: 0` 且文件 sha256 与变异前一致（`b9597d1d…`）。
- 🟡 IT 合跑账面仍是 **79**（本批没跑合跑，批22 的 +3 与更早的欠账一起挂着）；⛔ 23:50~23:59 不跑合跑（`T-50`）。
- 🔴 本批另有一层**在测试之外**的证据：E 档真起 4 容器 + admin + search + ES 的端到端 10 条 + 反向对照 4 条（`.qoder-tmp/b21-e2e.py`、`b21-failpath.py` 各 rc 0）。IT/单测拿不到的「真跨服务」那一半在这里。
## 31. 基线 106 → **113**（2026-09-24 14:2x~14:5x 批24：ES 同步失败账与重放）

- 默认门禁 `mvn -o test`：**113 条全绿 / `BUILD SUCCESS` / 22.236 s**。逐模块 common **32** / mbg 0 / admin **18**（原 11，+7）/ search **13** / portal **44** / gateway **6**。
- 新增 7 条全在 `ProductIndexSyncServiceTest`，钉的是「什么时候该往失败账上动笔」：`give_up` 落账带商品 id 与判过的动作 / 反复失败只累加不新增行 / 刷成功才销账（阳性对照）/ 队列满那条**带得上是哪个商品** / 停机残留逐条落账 / **旁账写不进不许带倒业务线程** / 重放在开关关掉时照样走得通。
- 新增 `EsSyncFailLogIT` 5 条（真表，C 档）：列名↔`resultMap` 逐列读出、累加语义、销账范围与幂等、`selectPendingProductIds` 的去重+倒序+limit、两个端点的内部凭据守卫。**这条是必需的**——单测用的是内存替身，mapper XML 列名写错一个字母只会让字段静默变 null，门禁一条都不会红。
- 🔴 变异证明（两处咬不同层）：**M-C** 摘掉 mapper `bumpPending` 的 `AND status='PENDING'` ⇒ IT `repeatedFailureAccumulatesOnThePendingRowOnly` 红（`expected: 0 but was: 1`）；**M-D** 把 `executor.execute(task)` 改回 `submit(task)` ⇒ 单测 `queueFullDropKeepsTheProductId` 与 `shutdownRecordsEveryLeftoverTask` **两条**红。两次都逐字节还原并读回核对（`.qoder-tmp/b24-mutate.py`）。
- 🟡 IT 合跑账面：**预计 83 → 88**（admin 9→14）。本轮只跑了 admin 单模块四张 IT（**14/14 / 10:19 min**，含夹具表数 78→79 之后另外三类没红），**三模块合跑未复跑** ⇒ 按铁律只标 🟡。🔴 **2026-10-01 批104 补记：这句「三模块合跑未复跑」早已结清** —— 合跑自批60 起多次复跑，**现值只认队列 `baseline_it_combined`**。恢复后第一条命令：
  `mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=<AGENTS.md §5 那份限内存 argLine>"`
- ⚪ 非代码问题（记账防重提）：`.qoder-tmp/b24-mutate.py` 第一版用 `subprocess.call(["mvn", ...])` 直接 `FileNotFoundError`——本机 shell=False 只补 `.exe` 不查 `PATHEXT`，必须写 `mvn.cmd`。**后果更值得记**：异常发生在还原之前，变异态的 mapper 留在盘上没人还原，是 `git diff --numstat` + 逐字节比对才发现的 ⇒ 变异工装从此必须把还原放进 `finally`。
## 32. 基线 113 → **117**（2026-09-24 15:0x 批25：D53 代价③ 挂钩 + 文档字段守卫）

- 默认门禁 `mvn -o test`：**117 条全绿 / BUILD SUCCESS / 26.967 s**（common 32 / admin **22**（+4）/ search 13 / portal 44 / gateway 6）。
- 新增 `ProductIndexHookCoverageTest` 4 条：`updateRecommendStatus`/`updateNewStatus` 各登记一次同步（含"受影响行数不被同步掺手"）；
  **阴性对照** `updateVerifyStatus` 不许挂（依据：`mall-search:EsProductDao.xml` 不取 `p.verify_status`，🔴 将来加进文档这条就红并逼补钩）；老路径上下架/软删各挂一次没被带掉。
- 🔴 一条**工装结论**（防下一个会话重走）：本类最初想做"扫源码数花括号切方法"的结构判据，现证**不成立**——
  注释/字符串里的 `{` 会带偏计数（实测把 `updateVerifyStatus` 切成 4531 字的胖方法），于是"所有写口都挂了"是恒真读出来的。判据形状改成行为断言。
- 变异 **M-E**（摘掉 recommand 那句挂钩）⇒ 只红 `recommendStatusWriteRegistersSync`（`Wanted but not invoked`）；还原逐字节相同。
- 🟡 未实测：后台真点"推荐/新品"后 ES 文档值跟着变（要 D/E 档）；三模块 IT 合跑仍未复跑（命令同 §31）。🔴 **2026-10-01 批104 补记：后半句「合跑仍未复跑」早已结清**（合跑现值只认队列 `baseline_it_combined`）；**前半句「后台真点后 ES 值跟着变」仍缺 D/E 档读数**，照旧挂。

## 33. 券抵扣判据进网 + 一次对「相等类判据」的验尸（2026-09-26 17:1x~17:3x，批30 P1 欠账结清）

`mall-portal` 的 `OrderCalcAndIdempotencyIT` 从 **5 条 → 7 条**（生产代码零改动，门禁仍 150；IT 合跑现证 132，本批 +2 条 ⇒ 134 待复跑。🔴 **2026-10-01 批98：这是本节当时的读数，那句「待复跑」早已结清** —— 门禁/IT 合跑的**现值只认队列 `baseline_gate` / `baseline_it_combined`**）。

- **为什么批30 P1 当时只测了积分没测券**：种子券 `sms_coupon` 27~31 的 `end_time` 全在 2022 年（`document/sql/mall.sql:1804-1808`），
  而 `UmsMemberCouponServiceImpl.listCart()` 三条分支都要 `now.before(endTime)` ⇒ 恒假 ⇒ `getUseCoupon()` 返回 null ⇒ `Asserts.fail("该优惠券不可用")`（`OmsPortalOrderServiceImpl.java:263-264`）。
  ⇒ **判据必须自己铺"此刻可用"的券**，别指望种子数据。本类铺的券固定落 `id 997901~997999` 段、按段删，种子券一行不碰。
- **时间窗给 `NOW() ± 30 DAY`**：容器 UTC、JVM +08（§本仓老坑），几小时的窗口会被时区 skew 判成过期而假红。
- **两条新判据断的是绝对值，不只是"两边相等"**：`couponAmount == 面额`、`payAmount == total − 面额`、落库 `oms_order.coupon_amount == 10.00`、
  `sms_coupon_history.use_status` 0→1；指定商品券那一支**两个方向都测**（关联指向车内商品 ⇒ 出面额；关联指向别的商品 ⇒ `code:500` + 零订单 + 券未被消耗）。
- 🔴 **验尸结论（比判据本身更该记住）**：批30 P1 把试算与下单收进同一段共用计算之后，「`calcAmount.payAmount` 与 `oms_order.pay_amount` 逐分相等」这条判据
  **对"券分摊算错"这类缺陷不再敏感** —— 变异 N（`calcPerCouponAmount` 里 `multiply(coupon.getAmount())` → `multiply(new BigDecimal(0))`）让两条路径**一起**错，
  相等关系照样成立。实测读数是：**恰好 2 红（两条新判据，都是 `expected: 10.00 but was: 0.000`）、既有 5 条全绿**。
  ⇒ 共用段一旦成型，**"A==B" 类判据要配一条绝对值判据**才有牙；这正是 D58 那条（相等类判据在退化夹具下恒真）的推广形态。
  ⚠️ 口径分级：「相等那一格在 N 下会不会红」本趟**没观察到**（JUnit 在同一条用例第一条断言就抛）⇒ 那条按推断写，不算读数；
  要拿它当读数就得单开一条"只断相等"的用例，而**故意留恒真断言进回归网是坏事，所以没加**。
- ⚪ 真下单会改 `pms_sku_stock.lock_stock`，但改的是 **Testcontainers 那枚临时库** ⇒ 共享库零写入；§2 禁改的 sku 98/102 两条证据行照旧没进任何夹具。

## 34. 未迁移形态的负向夹具（批60，`UnmigratedSchemaGuardIT` 5 条）

🔴 编号说明：§24~§29 是历史空号（现最大号是 §33），本段按单调续 **§34**、不去占空号 —— 免得日后有人拿"24"去对旧引用。
🔴 **它补的是测试基线的一个盲点**：共享夹具 `MallMysqlContainer.SCHEMA_SCRIPTS` 一直把 `document/sql/upgrade-return-tracking.sql` 灌进去，所以「MBG `Base_Column_List` 末尾那两列在真库里不存在」这件事**在 142 条 IT 全绿的情况下完全看不见**（半径见 `docs/operations/dba-execution-package-T48-T19.md` §1.1）。

| 判据 | 形状 | 读数 |
|---|---|---|
| 前置自证 | 未迁移库两列数到 0、已迁移库数到 **2**、两库的 `refund_status` 都是 1 ⇒ 证明检测法测得出"已迁移"，不是只会数 0 | ✅ |
| 主判据两枚 | 从 classpath 上的 mapper XML **现读**产品 SQL（`Base_Column_List` 与 `selectRefundContext`，不手抄）：未迁移库必报 `Unknown column`、已迁移库必须过 ⇒ 唯一变量是那份迁移脚本 | ✅ |
| 正向对照 | 不点那两列的语句（后台列表形状）在未迁移库照过 ⇒ 半径钉在"列清单"而不是"整表不可用" | ✅ |
| 边界自证 | 本类零 DDL（§2）：迁移脚本只当文本核对（两列追加 + 回滚段 + `ALGORITHM=INSTANT` + 硬顺序字样） | ✅ |

- 单跑：`-Dtest=UnmigratedSchemaGuardIT` **5/5 绿 / BUILD SUCCESS**；两发变异 M1（把迁移脚本塞进负向夹具）红 **3** 条、M2（让正向对照去点那两列）红 **1** 条，均逐字节还原后复跑 5/5 绿。
- 🔴 一条读数纠正了三处断言写法：未迁移库上 MySQL **只报第一个缺列** —— 走列清单报 `Unknown column 'company'`，带别名那条报 `Unknown column 'a.company_no'`；断言要钉"缺列 + 指向这两列之一"，钉死列名会把真实故障判成断言坏。
- ⚠️ 运维提醒（本轮踩实）：**本机 `mall-minio` 是 C 端上传 IT 的依赖**，收口时别把它"归位"关掉 —— 关掉后 `MemberFileUploadIT` 会以 `code:500 图片上传失败，请稍后重试` 的形式**伪装成测试失败**（服务端的拒绝行为是对的，错在环境）。要停的是自己起的 JVM/node。

## 35. 积分「挣 → 花」首尾链进网（批129，`OrderCalcAndIdempotencyIT` 17 → **18 条**）

🔴 **为什么两半各自绿还不够**：批79 的 P-23 三条判据证的是「支付会把本单挣的分写进会员账」（只到"挣"），批114 的 `usedIntegrationIsPersistedAndRefundedOnCancel` 证的是「**有分**的前提下能抵、能退」（起点是 `@BeforeEach` 种进库的 1000 分）。两半之间那一格——**次单能不能当场花掉刚刚挣到的分**——七批以来没有任何读数。PC 仓那条反向结论（`mall-agent-web/plan/04` §202「会员积分除了直连改库以外没有第二条增长路径」、§231「支付完就能用积分抵扣下一单这条链路目前不成立」）正是卡在"没人真跑过"，⛔ 不能靠推理翻面 ⇒ 本批把它跑成读数。

| 判据 | 形状 | 读数 |
|---|---|---|
| 起手清零 | 把会员积分从夹具的 1000 改回 **0** 并清缓存 ⇒ 断掉一切外部注分来源，此后余额只可能是本链第一单挣的 | ✅ 数到 `0` |
| 反恒真前置 | 第一单落库的 `oms_order.integration` 必须 ≥ 最小使用门槛（`useUnit=100`）⇒ 铺不出可抵的量，下面全是恒真 | ✅ 挣到 **200** |
| 阳性对照（挣） | 支付后裸 JDBC 读会员余额 == 本单挣的（⛔ 不走 `/sso/info`：那条从 Redis 整份实体读，会读到缓存旧值） | ✅ `0 → 200` |
| 核心（花） | 同一 token、次单 `useIntegration=200` ⇒ `code:200` + `use_integration` 落库 == 200 + `integration_amount` == 2.00（100 分 = 1 元）+ `pay_amount < total_amount` | ✅ 四条齐 |
| 归零收口 | 花完余额回到 **0** —— 起点 0、挣 200、花 200，全程无注分 ⇒ 这条才是"首尾链"的钉，不是"余额变大了" | ✅ 回到 `0` |

- **变异两发各有牙**（都只跑那一发方法，`Tests run: 1` 先证它真被执行，⛔ 不拿 `BUILD SUCCESS` 当"跑过"）：
  - **M1** 摘掉 `paySuccess` 里的 `addIntegrationAndGrowth(...)` 两行 ⇒ 红在**阳性对照**那格（`expected: "200"`，会员余额仍是 `0`）。
  - **M2** 摘掉 `addIntegrationAndGrowth` 末尾的 `memberCacheService.delMember(id)` ⇒ 红在**次单下单**那格，回执原文 `{"code":500,"message":"积分不可用"}`。
  - 两发均逐字节还原：`OmsPortalOrderServiceImpl` MD5 `5887c6b5ce93c56a1f6df1e8d66f9427`、`UmsMemberServiceImpl` MD5 `10058df807b9675b82e806ce2ea0dc53`，全仓 `MUTANT` 残留 **0** 文件 ⇒ 还原后复跑整类 **18/18 绿 / 62.10 s / BUILD SUCCESS**。
- 🔴 **M2 的收获比"这条判据有牙"更大**：它的失效点不在扣分的数学，而在**缓存失效**。会员实体是「缓存读优先」（`getCurrentMember` 命中缓存就不回库）⇒ 入账写了库但没清缓存，下单读到的还是 0 分，于是"支付完能抵下一单"在**数据上成立、在行为上不成立**，且失败面是一条 `code:500 积分不可用` 的用户可见拒绝。凡写会员账的副作用都要连带失效会员缓存，这条纪律现在有了判据兜着（先前只散落在批30 N-8 与 `:535` 的注释里）。
- 基线：默认门禁 `mvn -o test` **319 / 29.480 s** 不回退（生产代码零净改动，新判据带 `@Tag("integration")` 只进 IT 档）；`baseline_it_combined` **197 → 198 推算**（+1 = 本条），下一次三模块合跑校准。取证 `logs/2026-10-03-批129-G9积分首尾链端到端.md`。

## 36. `/sso/info` 手机号只遮中间四位（批130，`MemberBirthdayShapeIT` 1 → **2 条**）

🔴 结案的是 `06` §2 C-1 那条待拍口径（用户 2026-10-03 拍「只遮中间四位」）。落点与批30 N-8 的 `password` **同一处同一分寸**：只遮 `getCurrentMemberForDisplay()` 里那份**本次反序列化出来的副本**，⛔ 不碰 `getCurrentMember()`／会话／库 ⇒ 注册查重、按号找回密码、P-35 注销拿到的仍是完整号。

| 判据 | 形状 | 读数 |
|---|---|---|
| 形状 | 11 位号 `19900099751` 出 `/sso/info` 必须逐字 == `199****9751`（前 3 + 遮 4 + 后 4，与前端 `utils/format.ts` 的 `phoneMask` 同形 ⇒ 双遮幂等） | ✅ |
| 不外泄 | 断的是**整份响应体** `doesNotContain(完整号)`，⛔ 不是只断那一格 —— 只断 `phone` 会漏「同一个号从 username/nickname 那两格漏出去」的形状 | ✅ |
| 阳性对照 | 裸 JDBC 回读 `SELECT phone FROM ums_member` **逐字未变** ⇒ 证明遮罩没被写成回库更新（这类事故只断响应永远看不见） | ✅ |

- **变异三发，各红在不同断言**（这才叫三条各有牙，⛔ 三发挤在同一条上）：M1 整块摘掉遮罩 ⇒ 红在形状那格；M2 `hide(3,7)` 改 `hide(0,4)` ⇒ 仍红在形状那格（钉的是「中间」这个位置语义，不是"有没有星号"）；**M3 遮罩后追加 `updateByPrimaryKeySelective` 回写库 ⇒ 前两格照样绿、红在阳性对照那格**（`expected: "19900099751"`）。
- 三发均还原：`UmsMemberServiceImpl` MD5 `73e0a5234ff7332d2dd7096d763a5835` 用 `md5sum -c` 校验（⛔ 不手抄 hash 比对），全仓 `MUTANT` 残留 **0** ⇒ 复跑整类 **2/2 绿 / 55.07 s**。
- 回归半径现查（改的是响应字段、必须查谁在读它）：portal 内 `getCurrentMemberForDisplay()` 只有两个出口（`UmsMemberController:70` 与 `:132` 资料更新回执）；`MemberProfileUpdateParam` **不收 `phone`**（7 个字段里没有）⇒ 不存在「前端把打码串回填进库」这条路。IT 侧四枚读 `/sso/info` 的类里 `phone` 全是**夹具入参**、无一处断言响应里的号。
- 基线：默认门禁 **319 / 37.859 s** 不回退；`baseline_it_combined` 批129 那档 **198 推算** 再 **+1 ⇒ 199 推算**（本条是**改已有类的方法数**、类数仍 34）。取证 `logs/2026-10-03-批130-ssoinfo手机号遮罩.md`。



## 37. mall-ai 侧 Langfuse 关联键的七条判据（批132（乙），pytest 407 → **414**）

🔴 这批的特殊之处：**服务一个都没起**（Langfuse 六枚仍 Exited、没碰 `E:\langfuse`、没起 JVM）。
所以判据必须全部离线可跑，而"离线"能证的边界要写清楚 —— 它能证**机制与接线**，证不了 **UI 里看得见**。

| 判据 | 形状 | 变异 | 读数 |
|---|---|---|---|
| ① 关联键原样递给 SDK | `spy.calls[0]['trace_context']['trace_id'] == TID`（断的是**递出去那枚上下文里的 id**，⛔ 不是"客户端里有个 id"——后者对"SDK 另生成一个"照样绿） | **M3**：不传 `trace_context` 让 SDK 自生成 ⇒ 红在① | ✅ `1 failed, 6 passed` |
| ② 形状守门 | 36 位带连字符 ⇒ 返回 False 且 **`c.calls == []`**（没递给 SDK）；阳性对照：同一个 client 换个合法 32-hex 照发 | **M1**：摘掉 `TRACE_ID_SHAPE` 那道守卫 ⇒ 红在② | ✅ `1 failed, 5 passed`（其余 5 条照绿） |
| ③ 未配三键 = 能力关闭 | `parse_config(GOOD)`（一个 langfuse 键都没有）⇒ `build_client` 回 None ⇒ `report_turn` 零发；且 `fingerprint()` 里 `langfuseKeysSet=N`（**配置照常解析** ⇒ 批66「配齐五键起得来」那格不回退） | 与④ 互为正反 | ✅ |
| ④ 配齐三键 = 恰好构造一次 | monkeypatch `langfuse.Langfuse` 成哨兵，数构造次数 == 1 且 host/两把 key 都送到构造函数；🔴 顺带断 `repr(fingerprint())` 里**不含** key 的值 | 与③ 互为正反 | ✅ |
| ⑤ SDK 炸了不许打断对话 | 替身 `start_observation` 抛 `RuntimeError` ⇒ `report_turn` 返回 False、**不外抛**，WARNING 里带着那个 trace_id | **M2**：`except Exception` 收窄成 `except ValueError` ⇒ `RuntimeError` 外抛到请求路径上，红在⑤ | ✅ `1 failed, 5 passed` |
| ⑥ metadata 出门前过 `redact()` | 表内凭据键（`internalToken`/`secret`）变 `[已脱敏]`；`token` 那档歧义口径钉住：短业务词**不许**被打码（否则 trace 里读不出用了哪张券）；正常读数 `frames` 不能被顺手洗掉 | **M4**：`metadata=redact(...)` 改成裸传 ⇒ 红在⑥ | ✅ `1 failed, 5 passed` |
| 🔴 ⑦ **接线**（本批重头） | 走**真流路**一轮（`build_app` + `open_stream` 真过 ASGI），拿 `done` 帧里的 `traceId` 与 SDK 收到的 `trace_context['trace_id']`、响应头 `x-trace-id` **三方逐字相等**；且一轮只发一条、`.end()` 恰好一次 | **M5**：摘掉 `main.py` 里的调用点 ⇒ **只红在⑦**（其余 6 条全绿） | ✅ `1 failed, 6 passed` |

- 🔴 **为什么必须有⑦**：前六条测的都是桥接件本身，**桥接件写对了但没人调，账面照样全绿** ——
  这不是假想：批70 的自签票验签四件就曾在主干上是死代码而 97 条判据全绿（`tests/test_reachability.py` 就是这么立起来的）。
  M5 摘掉调用点只红⑦、不红别的，正说明这条是**唯一在测接线**的那条。
- ⚠️ **⑦ 只覆盖离线那一半**：三方相等证的是"日志/契约帧/递给 SDK 的是同一个 id"，
  而"Langfuse UI 里那条 trace 真能打开"要有服务端 + project + key（属甲）。⛔ 别把⑦读成"批69 已收官"。
- 顺带清了一笔 reachability 账：`app.security.redact` 原本挂在「未接线」白名单里，本批经
  `langfuse_report` 把它接进主干 ⇒ 按该表的规矩删除条目，⚠️ **但只清了"可达"这一头** ——
  原句里的「日志打码没走 redact」那一半仍欠（`tests/test_reachability.py` 注释里写明，别当"日志脱敏做完了"读）。
- 全量：`mall-ai/.venv/Scripts/python.exe -m pytest -q` ⇒ **414 passed / 8.43 s**（407 基线 + 7 条新判据，零回归）。
  五发变异均逐字节还原：`langfuse_report.py` MD5 `bf84e72a6402c929ae5d548b044554cb`、`app/main.py` MD5 `c89fa91a26d328112cc7d81a0c572db3`（脚本内 `md5()==BASE` 断言，不是肉眼看 diff）。
- Java 侧三条基线本批**不动**：没有改一行 Java，`baseline_gate` 仍 **319**、`baseline_it_combined` 仍 **199 推算**（本批 +0 —— 新判据全在 pytest 那一侧）。
- 取证 `logs/2026-10-03-批132-乙-langfuse关联键.md`；机制与探针③ 读数见 `docs/backend/observability.md` §7。

## 38. A5 聚合按 `product_id` 串行化进网（批133，门禁 **319 → 321**）

🔴 这批不测"聚合算得对不对"（那在批75 已测），只测**临界区的排他性**，而且两条是一对：

| 判据 | 形状 | 变异 | 读数 |
|---|---|---|---|
| ① 同商品必须串行 | 桩 DAO 记在飞并发；两条线程先到 `CyclicBarrier(2)`（🔴 这是"争抢真发生过"的自证，没到齐就判这条是空的）再各跑一次 `recomputeAspects(27)` ⇒ 断 **最大在飞 == 1**，且两条都走完 select→upsert→delete | **M1** 摘掉 `synchronized` ⇒ 红在①，现场日志 `rec-27\|27\|select, rec-27\|27\|select`（同商品两次读叠着）、在飞数 **2** | ✅ |
| ② 不同商品必须照样并行 | 同样两条线程、两个商品（27 / 28，不同条带）⇒ 断 **最大在飞 == 2** | **M2** 条带锁换成一把全局锁 ⇒ 红在② | ✅ |

- 🔴 **② 不是锦上添花，是给① 兜底的**：只测① 的话，"上一把全局大锁"这种过度修法也能全绿 ——
  它把并发问题换成吞吐问题（整台机器的评价分析串成一条队），而①照样"看起来对"。
- ⚠️ 为什么这条缺陷值得单独一批：卡面与 `docs/api/ai.md` 原话写的是「期间偏小、下次分析自动纠正」，
  后半句**不成立** —— `deleteAspectsNotIn` 会让后写者拿着旧读视图把前者刚补上的 aspect **删掉** ⇒ **永久偏低**，
  而"再来一条"在 dev 里很可能永远不来。⇒ 归到「发现问题先修复再继续开发」，不当设计取舍挂着。
- 环境：A 档零服务（纯 JVM + Mockito 桩，不连库、不发网络、不起 Docker）；`mvn -o test` **321 / 56.885 s** 全绿。
- 还原与残留：`CommentAiService.java` MD5 `687f09cd9e35f2520b9af630ee8c7490` 两发变异后 `finally` 内断言一致；全仓 `MUTANT` 残留 **0**。
- 边界照实说：条带锁覆盖的是**本机单进程**内的真实并发；跨实例要 DB 侧手段（`FOR UPDATE` / 把重算包进事务），那是另一批。
- 🔴 工装自伤一条：变异脚本第一版**崩在写盘之后、还原之前**（`subprocess` 不查 PATHEXT ⇒ `mvn` 找不到），
  把 M1 留在源码里，靠 `grep -c MUTANT` 抓到 ⇒ 第二版改 `shutil.which('mvn.cmd')` + `try/finally`。
  这条与 [[feedback-mutation-harness-discipline]] 同族：**还原必须是 finally，不能是脚本的最后一行**。
- 取证 `logs/2026-10-03-批133-A5聚合按商品串行化.md`；行为面文档 `docs/api/ai.md` §10.2 末结案段。

## 39. P-35 券名额回退方向的活体判据（批135，`CouponGuardIT` 6 → **8 条**）

补的是批130 自己留下的 🟡：那条回退 SQL 的**方向**只有源码对照（复核时正是抓到 `count` 被误写成 `-1` 才改对的），
⛔ 一旦有人再手滑把方向写反，回归网里没有一条会红。

| 判据 | 形状 | 变异 | 读数 |
|---|---|---|---|
| ① 往返恒等 + 之和不变 | 领一张（`count-1 / receive_count+1`）再退一张 ⇒ 两列**逐字回到初值**，且 `count + receive_count` 的和不变 | **M1** 把回退的 `count` 写成 `-1`（重演当年那个真 bug）⇒ **红两条**（①` :125` 与 ②`:142`） | ✅ |
| ② 夹逼与空行守卫 | `receive_count` 起点 0 ⇒ 回退后仍为 **0 不许变 -1**（同一条语句里 `count` 仍 +1）；两列都 0 ⇒ **0 行**、`count` 不被凭空抬成 1；🔴 后跟一条"售罄券（`count=0/receive_count=1`）必须放行"的阳性对照 | **M2** 摘掉 `GREATEST` ⇒ 红在 ② 的 `:141`（出现 -1） | ✅ |

- 🔴 **为什么"两列都变过"不够**：方向写反时两列照样"变了"，只有**往返恒等/两列之和不变**这种数学不变量能照出来；
  这也是本仓「相等类判据必须先证明这一单真的有钱可减」那条（D58）在配额面上的同款。
- ✅ 顺带做了一件文档欠账：`POST /sso/member/cancel` 此前在 `docs/` **零命中**（交付时只落了 `logs/` 与队列，
  违反收口六件套第 ④ 条）⇒ 补 `docs/api/member-order.md` §11（契约 / 确认强度 / 级联四步 / 回退方向语义 / 仍欠两格），
  并在该节写明"这是 10-03 补写的"，⛔ 不做追溯修饰。
- 环境：C 档（Docker 引擎 + Testcontainers 自起自收），`CouponGuardIT` 单类 **8/8 绿 / 23.37 s**；
  默认门禁 **321 不回退**（新判据带 `@Tag("integration")`，只进 IT 档）；`baseline_it_combined` **199 → 201 推算**
  （+2 = 本批两条，类数仍 34 —— 加的是已有类的方法）。
- 变异两发均 `finally` 还原并断言 MD5 一致（`PortalCouponDao.xml` = `ae8627c1ef0a3aa7dd91b46214e2f5dd`）。
  ⚠️ 一处自记：中途读到 `target/classes` 里那份副本与源码 MD5 不同，一度以为"副本被变异污染"——
  实为**我取值时序错**（那一次 `md5sum` 跑在 `mvn` 之前，target 还是变异趟留下的），复跑后 `cmp` 逐字节相同
  ⇒ 与 #72「环境读数要带采样时刻」同族，报"被污染"前先确认取的是哪一刻。
- 取证 `logs/2026-10-03-批135-P35券回退方向活体判据.md`。
## 40. P-35 注销级联的 Mongo 两格与 `phone` 唯一索引进活体判据（批136，新建 `MemberCancelCascadeIT` 3 条）

补的是批135 收口时自己挂的那格 ⚪：`MemberCancelTest` 是 Mockito 桩，它断的是「服务**调了** `deleteAllByMemberId`」，
⛔ 断不到「Mongo 里那两批文档**真没了**」；同理「`phone` 置 NULL 是为了不撞 `idx_phone` 唯一索引」这句在桩测里**永远不会撞**。

| 判据 | 形状 | 变异（改的是 `UmsMemberServiceImpl` 本体） | 读数 |
|---|---|---|---|
| ① Mongo 两集合按人清零 | 起手断言 A 有 `2+2` 条、B 有 `1+1` 条（🔴 **前置不成立就不许谈"清零"**）⇒ 真 HTTP 登录 A 后 `POST /sso/member/cancel` `code:200` ⇒ A 两集合归 **0**、B 两条**原样** | **M1** 摘掉收藏那行 ⇒ 红 `:260`（A 的收藏还剩 2 条）；**M2** 摘掉浏览历史那行 ⇒ 红 `:259` | ✅ 各红 1 条 |
| ② MySQL 三张表 + 券名额**每条历史各一次** | A 的 `oms_cart_item`/`ums_member_receive_address`/`sms_coupon_history` 归 0，B 各 1 条不许连坐；券 `count` **5→7**、`receive_count` **3→1** | **M3** 把 `for (… : histories)` 改成 `histories.subList(0, 1)`（= 整次注销只回退一次）⇒ 红在 `count` 那条（`:285`，读到 6） | ✅ 红 1 条 |
| ③ 第二个注销者不许撞唯一索引 | A、B 各自真登录、各自 `confirm=true` 注销 ⇒ 两发都必须 `code:200`；两行 `phone IS NULL` + `username = deleted_<id>` + `status=0` | **M4** `member.setPhone(null)` → `setPhone("")` ⇒ 第二发抛 `DuplicateKeyException: Duplicate entry '' for key 'ums_member.idx_phone'`（`Errors: 1`，原文 `.qoder-tmp/b136-m4-detail.txt`；⚠️ 它是**抛栈**不是优雅 `code:500`，且事务回滚 ⇒ 没留下半匿名化的行） | ✅ 红 1 条 |

- 🔴 **为什么这条只能上活体**：`idx_phone` 是 `document/sql/mall.sql:2734` 的真唯一索引，IT 容器灌的就是这份 dump ⇒
  「置 NULL 而不是置空串」这句服务注释第一次拿到**会红的尺子**；⛔ 任何 mock 版都测不到键冲突。
- 🔴 **集合名不许自己写字符串**：两枚都走 `mongoTemplate.getCollectionName(实体.class)`，与生产那侧同源，
  实体改名时判据跟着动（`ReadHistoryOwnershipIT` 立的规矩，本类沿用）。
- 夹具号段 997_6xx（会员）/ 970_6xx（券）/ 997_002（商品）—— 与 `ReadHistoryOwnershipIT`（997_4xx）、
  `CouponGuardIT`（95 万段）不撞；`@AfterEach` **双端清**（Mongo 按 `memberId`、MySQL 按 `coupon_id`/`member_id`）。
- ⚠️ 两处夹具列名踩过：`ums_member_receive_address` **没有** `create_time` 列（到 `detail_address` 为止）、
  `oms_cart_item` 的数量列是 `quantity`/`price`/`create_date` 而不是 `product_quantity`/`create_time` ⇒ 列名以 dump 为准，别照别的表惯有的写法加。
- 环境：C 档 + 本类自带 Mongo（`mongo:4` = 本机已有镜像的标准短名，本机 Docker Hub 直连不通）。
  单类 **3/3 绿 / 40.80 s**（还原后复跑，`.qoder-tmp/b136-it-restored.log`）；变异四发各红在**不同断言**，
  `UmsMemberServiceImpl.java` MD5 `73e0a5234ff7332d2dd7096d763a5835` 四度恒等 + 逐字还原。
- 默认门禁 **321 不回退**（`32+0+68+37+174+0+10` / BUILD SUCCESS / 23.725 s，`.qoder-tmp/b136-gate.log`；新类带 `@Tag("integration")` 只进 IT 档）；
  `baseline_it_combined` **201 推算 → 204 推算**（+3 = 本批三发；**类数 34 → 35** —— 这次是新类，⛔ 别只加条数忘了加类数）。
- ⚪ 仍欠：`maskOrderReceiverInfo` 那一步没断（要铺真订单 + 订单项）；P-35 前端页在 **PC 仓**。
- 取证 `logs/2026-10-04-批136-P35注销级联Mongo与唯一索引活体判据.md`。
## 41. 订单「只脱敏不删」进活体判据（批137，`MemberCancelCascadeIT` 3 → **4 条**）

批136 收口时登记的那格欠账（`maskOrderReceiverInfo` 只有桩测）。桩测那句 `verify(orderMapper).updateByExampleSelective(any, any)`
断不到两件事：**订单行还在不在**、**WHERE 有没有连坐到别人**。

| 判据 | 形状 | 变异（改 `UmsMemberServiceImpl` 本体） | 读数 |
|---|---|---|---|
| 订单与订单项保留不删 | 起手先断 A 的收件人三格是**原值**（⛔ 别拿「根本没铺」当「脱敏成功」）⇒ 注销 A ⇒ `COUNT(oms_order)=1`、`COUNT(oms_order_item)=1`、`delete_status=0`、`member_id` 未改写 | **M6** `updateByExampleSelective` → `deleteByExample` ⇒ 红在 `:348`「注销不许删订单行」 | ✅ |
| 收件人三格落占位 | 「已注销」、「`00000000000`」、「已注销」（服务里 `ORDER_MASK_*` 三枚契约值） | **M5** 摘掉整步 `maskOrderReceiverInfo(memberId);` ⇒ 红在 `:360` | ✅ |
| 归属只到本人 | 🔴 阳性对照：B 的三格**原样** | **M7** `andMemberIdEqualTo(memberId)` → `andMemberIdGreaterThan(0L)` ⇒ 红在 `:367`「B 的收件人姓名不许被连坐」 | ✅ |

- 🔴 **本批最有价值的一条方法：断言顺序属于判据，不属于排版。** 初稿把「三格变占位」排在「订单行仍在」之前 ——
  JUnit 一个方法只抛第一条，那种顺序下 M6 会先在「占位」那条红（订单被删 ⇒ `scalarString` 回 `null`），
  **真正要抓的「不许删」永远读不到** ⇒ 改成「保留不删」四条在前。重排前后两发基线（都是 `4/4`）都留档，
  因为前一发的读数不代表最终判据形状。
- 夹具形状对着 dump 现证过：`oms_order` 只有 `member_id` 与 `delete_status` 是 NOT NULL、`order_sn` 上**没有**唯一索引；
  ⚠️ `oms_order_item` **没有 `create_time` 列**（列到 `product_attr` 为止）⇒ 订单项用
  `INSERT … SELECT id, order_sn FROM oms_order WHERE member_id IN (A,B)` 跟着订单铺，
  清理按 `order_sn='ITMC<memberId>'` 配对（⛔ 不依赖 AUTO_INCREMENT）。
- 读数：基线（重排后）`Tests run: 4, Failures: 0 / 45.30 s`；三发变异后复跑 `4/4 / 40.58 s`（报告在盘）；
  `UmsMemberServiceImpl.java` MD5 `73e0a5234ff7332d2dd7096d763a5835` **五度恒等** + `git diff --stat` 0 行；
  门禁 **321 不回退**（BUILD SUCCESS / 23.970 s）；`baseline_it_combined` **204 → 205 推算**（+1 条，**类数仍 35**）。
- ⚪ **顺带发现、⛔ 不自拍**：`oms_order.member_username` 在注销后仍是原登录名（会员行那侧已变 `deleted_<id>`）——
  要不要一起遮是产品/隐私口径，且与「订单必须可追溯」拉扯（同一行 `member_id` 是刻意保留的，判据就钉着「不许改写」）
  ⇒ 登记 `plan/09` §2.1 等拍。取证 `logs/2026-10-04-批137-订单只脱敏不删活体判据.md`。
## 43. 会员 AI 偏好的六条活体判据（批142，新建 `MemberAiPreferenceIT` 6 条；夹具补表 + 一处变异存活）

T-53 那张 `ums_member_ai_preference` 此前只有两枚 Mockito 桩，断的是「服务把什么交给 DAO」。本批钉的是三件桩断不到的事：
**索引**（一人一行）、**两条 SQL 的两端**（读侧过滤 / 再写复位）、**空写不覆盖**。

| # | 判据 | 变异（`MemberAiPreferenceDao.xml` = DAO / `MemberAiPreferenceServiceImpl.java` = SVC） | 读数 |
|---|---|---|---|
| ① | 第二次写**行数仍是 1** + 覆盖不是合并 + `JSON_VALID=1` + 别人的写不改我的行 | **M3**（DAO）upsert 退成纯 `INSERT` ⇒ 撞 `uk_member_id` 抛错，红 **2 条**（`:87` 与 `:124`） | ✅ |
| ② | 清除留痕（行在 / `delete_status=1` / `preferences IS NULL`）→ 读口回空 → 再写**复位**成有效 | **M1**（DAO）摘掉读口 `AND delete_status = 0` ⇒ 红 `:121`；**M2**（DAO）摘掉 `ON DUPLICATE … delete_status = 0` ⇒ 红 `:125` | ✅ |
| ③ | 全被拒的那次写⛔不许把已有偏好覆盖成空 | **M4**（SVC）`if (kept.isEmpty())` → `if (false)` ⇒ 红 `:141` | ✅ |
| ④ | 白名单是唯一入口（三枚正键落库，`phone`/`nickname`/`gender` 连 json 列都不出现） | **M5**（SVC）`if (!WHITELIST.containsKey(key))` → `if (false)` ⇒ 红 **2 条**（`:138` 与 `:152`，③ 也被牵红：敏感键进了库就把"不覆盖"那条一起打穿） | ✅ |
| ⑤ | 一个会员的清除不许连坐另一个会员的行 | **M6**（DAO）`clearPreferences` 的 `WHERE member_id = #{memberId}` → `WHERE member_id IS NOT NULL` ⇒ 红 `:166`（B 的行被连坐成软删） | ✅ |
| ⑥ | 🔴 夹具脚本与 DBA 包 §2 的建表段**逐字成对**（空白折叠后比） | **M7**（DBA 包）只把 `bigint(20)` 改成 `bigint(19)` ⇒ 红在 `dbaPackageAndFixtureAreAPairedCopy`（⚠️ 这条改的是**纸面包**、⛔ 不对任何库执行） | ✅ |

🔴 **本批最值钱的一条：M1 第一发是「变异存活」的** —— 摘掉读口那句 `AND delete_status = 0`，6 条**全绿**。
原因：清除那步已经把 `preferences` 置成 `NULL`，所以"读回空"这条断言**光靠值就恒真**，SQL 里那句过滤摘没摘它看不见。
补法不是加断言字数，而是**自己造脏行**：`UPDATE … SET preferences = CAST('{"scene":"脏行…"}' AS JSON), delete_status = 1`，
🔴 先断"库里那份确实非空"（否则新增那条又会恒真），再断读口回空 ⇒ M1 重跑才红在 `:121`。
⇒ 这条与既有纪律「反证类断言必须配同形状阳性对照」是同一族，但形状更新：**"值为 NULL 所以读不到"和"过滤掉了所以读不到"在断言上长一样**，必须造出"值非空但已软删"的行才能把两者分开。

- 夹具那半：`document/sql/it-fixture-member-ai-preference.sql`（**抽自 DBA 包 §2，⛔ 整包不能挂进夹具** —— §4 回滚段带 `DROP TABLE IF EXISTS`，
  而表数在灌完全部脚本后才数 ⇒ 建 80 删 79、自检全绿而表不在；现证与陷阱记 `plan/06` §12）；
  `MallMysqlContainer.SCHEMA_SCRIPTS` 加该脚本、`EXPECTED_TABLES` **79 → 80**。⚠️ `AdminItMiddleware`（现读 83）**不需要同步**，那张表只有 portal 在用。
- 读数：基线（补脏行断言之前）`6/6 / 25.57 s`；补完 `6/6 / 22.44 s`；七发变异后复跑 `6/6 / 24.35 s`（`.qoder-tmp/b142-it-restored.log`，报告在盘）；
  🔴 **七发变异全部有牙、存活 0 发** —— 唯一要说清的一格：**M1 第一发曾存活**（那时判据还没有"脏行"那一步），
  补完判据后同一发变异红在 `:121` ⇒ 记的是"判据补过"，⛔ 不是"变异一直有牙"。
  `MemberAiPreferenceDao.xml` MD5 `20fbf7275156b8298f615a6096ab005a`、`MemberAiPreferenceServiceImpl.java` MD5 `c6d503605b1ad3c3918041d9a4c129e3`、
  DBA 包 `upgrade-member-ai-preference.sql` MD5 `c2ea8c840a325b0192869a5b03bc2806` —— 三份都在各自变异后逐字还原（脚本内 `assert md5()==BASE`），
  `git diff --stat` 对 `mall-portal/src/main` 与 `document/sql` 收口时**只剩批141 那次注释更正**（本批对源码零改动）；
  默认门禁 `32+0+68+37+174+0+10 = **321**` / BUILD SUCCESS / 27.914 s（`.qoder-tmp/b142-gate.log`）⇒ 不回退（新类带 `@Tag("integration")` 只进 IT 档）。
- `baseline_it_combined` **205 真数 → 211 推算**（+6 条；🔴 **类数 35 → 36** —— 本批是新建类，合跑读数要按 36 枚类对）。
- ⚪ 仍欠：判据⑤ 未单发变异；`/member/ai/preference` 四条端点的**真 HTTP 端到端**（登录态、内部凭据、票解出的 memberId 才回写）
  本批走的是「真 MySQL + 真 DAO + 真 Service」那一档，`@SpringJUnitConfig` 最小上下文里没有 sa-token 会话 ⇒ 端点级归 `PortalHttpChainIT` 那一族，另立。
- 文档面同步：`docs/api/ai.md` **§15**（🔴 这四条端点此前在 `docs/` **零命中**，`grep -rn "ai/preference" docs/` = 0 ⇒ 批74 交付时漏了行为面文档，本节是补写的）、
  `docs/database/schema-changes.md` 第 9 行（IT 夹具段 + 批141 那条"§4 零依赖期已过期"的更正）、`docs/README.md` 的 `api/ai.md` 索引行（此前只点到 §14）。
- 取证 `logs/2026-10-04-批142-会员AI偏好IT夹具与六条判据.md`。

## 44. AI 偏好四条端点的真 HTTP 端到端（批143，新建 `MemberAiPreferenceHttpIT` 4 条）

关批142 §43 末尾那格 ⚪：端点级真 HTTP。批142 到的是「真 MySQL + 真 DAO + 真 Service」，
`@SpringJUnitConfig` 最小上下文里**没有 sa-token 会话**，三条只有 HTTP 面才成立的事断不到。本批用 `AiTicketIT` 同款形状
（`@SpringBootTest` + `@AutoConfigureMockMvc` + 真 `/sso/login` 登录态 + `X-Mall-Internal-Token`），夹具 997_71x 段。

| # | 判据 | 变异 | 读数 |
|---|---|---|---|
| ① | 会员口匿名 ⇒ `HTTP 200 + body code:401`（阳性对照：带登录 ⇒ 200）；内部口缺/错凭据 ⇒ **真 HTTP 401**（阳性对照：带凭据 ⇒ 200） | **M3**（Controller 读口忽略会话、固定会员 A）⇒ 红 `:173`（匿名 code 期望 401 实得 200） | ✅ |
| ② | 会员口读的是自己那一行；塞别人的 `memberId` **参数**仍读到自己（身份只从会话取） | **M4**（Controller 读口固定会员 B）⇒ 红 `:199`（expected 1000 but was 999） | ✅ |
| ③ | A 的自助清除只清 A，B 那一行原样（阳性对照） | **M2**（DAO `clearPreferences` 的 `WHERE member_id = #{memberId}` → `WHERE 1=1`）⇒ 红 `:218`（`cleared` expected 1 but was 2） | ✅ |
| ④ | 内部口写只落白名单键（`phone`/`nickname` 不进返回、不进库），读回与落库一致 | **M1**（SVC 摘掉 `if (!WHITELIST.containsKey(key))` 判断）⇒ 红 `:234`（敏感键出现在返回里） | ✅ |

🔴 **本批两条工装纪律**（都是当场抓到的）：
1. **还原生产文件后若靠 Maven 增量编译，必须先 touch 源文件** —— `Copy-Item` 保留备份的旧 `LastWriteTime`，
   源比 class 旧 ⇒ 编译器跳过重编 ⇒ 跑的还是**上一个变异体**。首发 M2 因此多红了一条判据④（假牙），
   `(Get-Item …).LastWriteTime = Get-Date` 后重跑 ⇒ 只红判据③，干净。
2. **判据② 的牙是 M4 给的，不是 M3** —— M3 固定成会员 A，而判据② 恰好也以 A 登录 ⇒ 判据② 在 M3 下仍绿；
   必须换成固定成 B 才把它打死。⛔ 不许拿"某个变异红了就算这条有牙"糊过去。

- 读数：基线 `4/4 / 52.75 s` → 四发变异各红在该判据（M2 首发见上，重跑 `b143-m2b.log` 只红 `:218`）→ 还原后终选 `4/4 / 52.12 s / BUILD SUCCESS`（`.qoder-tmp/b143-final.log`）。
  三份被变异文件 MD5 `C6D503605B1AD3C3918041D9A4C129E3`（SVC）/ `20FBF7275156B8298F615A6096AB005A`（DAO）/ `2653CE1C063EF6FD50521F8631A6C295`（Controller）逐字还原，`git diff mal-portal/src/main mall-common/src/main` **空**。
  默认门禁 `32+0+68+37+174+0+10 = **321**` / BUILD SUCCESS / 37.318 s ⇒ 不回退。
- `baseline_it_combined` **211 推算 → 215 推算**（+4 条；**类数 36 → 37**）。
- ⚪ 边界：判据① 的**内部凭据那半**守卫在 `mall-common` 的 `InternalAuthInterceptor`（`/internal/**` 前缀级），
  本批**没有**为它单独发变异（改 mall-common 要 install + 重启下游）⇒ 其牙登记为既有 `AiTicketIT` J5 的**前缀级**证明，本批只延伸覆盖面。
- 取证 `logs/2026-10-04-批143-AI偏好四条端点真HTTP端到端.md`。

## 45. 三模块 IT 合跑真数校准（批144，`baseline_it_combined` 215 推算 → **215 真数**；非开发批次、零生产代码改动）

承 AGENTS §6.5「合跑每 3~4 批取一次真数，别让它回到推算状态」—— 批142/143 连续两批只落推算（211、215），本批补一枪校准。

- **命令**（AGENTS §5，限内存 argLine 必带）：`mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"`；日志 `.qoder-tmp/b144-it-combined.log`，cutoff `.qoder-tmp/b144-cutoff`（**先落盘再起跑**，否则法 B 会串进上一枪的报告）。
- **读数**：`17:29:40 → 18:02:16`（`FINISHED=2026-10-04T18:02:16`），`MVN_EXIT=0`、`BUILD SUCCESS`，reactor `Total time 32:36 min`。
  - 法 A（reactor 逐模块汇总行）：admin **38** + search **5** + portal **172** ⇒ **215**。
  - 法 B（`mall-*/target/surefire-reports/TEST-*IT.xml` 按 mtime ≥ cutoff 过滤）：**37 份报告 / 215**。
  - 🔴 **两法相等 215 == 215**；F=E=skip 三键在**每一份**报告里都取到非负（工装自证），异常类 **0**。
  - 🔴 **分母自证**：源码侧 `*IT.java` = `27+9+1 = 37` 与报告逐类对齐、"源码有报告无"= **0 类** ⇒ 排除合跑最阴的失效（最后一类 fork 崩 = 少一类而不是失败）。
- **结论**：批142（+6 = 新建 `MemberAiPreferenceIT`）与批143（+4 = 新建 `MemberAiPreferenceHttpIT`）两笔推算**转真数**，推算与实测**逐字相等**（差 +0）⇒ 215 现为实测档。
- **门禁复跑**：`mvn -o test` = `32+0+68+37+174+0+10 = 321` / `BUILD SUCCESS` / 31.397 s ⇒ **不回退**（本批零代码改动，正如预期）。
- **环境**：C 档 —— 本机 Docker 引擎 **27.5.1**（批143 起、`AGENTS.md` §2 禁停/重启 ⇒ 未停）+ `mall-minio` Up（IT 依赖，§34 教训）；无其它会话 java/mvn 在跑。
- **成本**：本枪墙钟 **32:36** ⇒ 「~30 分钟」这一档现**六次坐实**（30:35 / 31:11 / 31:21 / 32:36 …）。⚠️ 报墙钟要带口径：reactor `Total time` 与宿主墙钟差几十秒（不含 fork JVM 启动）。
- 取证 `logs/2026-10-04-批144-三模块IT合跑真数校准.md`。

## 46. N-5 买家留言「落库真点」进网（批151，`OrderCalcAndIdempotencyIT` 18 → **21 条**；零 DDL、零生产代码改动）

来源 = 批150 台账复核量出的真开口：`OrderParam.note` 的写口 **9 天零判据**（测试树 115 个 `*.java` 里 `setNote\(|getNote\(` **大小写敏感只 2 命中**，且都是营销券桩测；小写整词 `note` 只 2 命中，且都是夹具 INSERT 的列名 `ums_admin.note` / `sms_coupon.note`）。批30 P0 当年留 🟡 的理由是"IT 里没有非保护区 sku 夹具"，而**这个理由今天不成立** —— 本类自铺购物车行（`newCart()` 从库 `SELECT` 出商品/规格字段），不碰 `pms_sku_stock` 98/102 那两条证据行。

- **命令**（单类，AGENTS §5；本机内存紧 ⇒ 用 448m 档）：
  `mvn -o -pl mall-portal test "-Dtest=OrderCalcAndIdempotencyIT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=-Xmx448m -XX:MaxMetaspaceSize=224m -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"`（日志 `.qoder-tmp/b151-it-first.log`）
- **三条判据**（都靠裸 JDBC 回读，不经过被测的 MyBatis 映射）：
  1. `buyerNoteIsPersistedTrimmedOnTheOrderRow`：留言首尾带空白 ⇒ 列里是 **trim 后**的值；反恒真前置 = `orderSn` 反查到 id + `pay_amount` 非空（防"读到 null"与"订单没建"同形）。
  2. `absentOrBlankBuyerNoteStaysNull`：**不传 `note`**（H5 现状形状）与**只传纯空白** ⇒ `SELECT note IS NULL` = 1；**同方法阳性对照** = 第三个订单带内容必落库。
  3. `overlongBuyerNoteIsRejectedAtTheColumnBoundary`：**501 字** ⇒ HTTP 200 壳里 `code:500` + 「给商家留言不能超过 500 字」+ `oms_order` **零新增**；**边界另一侧**：**500 字**放行且 `CHAR_LENGTH(note)` 正好 500。
- **读数**：`Tests run: 21, Failures: 0, Errors: 0, Skipped: 0` / **81.51 s** / `BUILD SUCCESS` / `Total time 01:35 min` / `MVN_EXIT=0`；surefire 报告 `TEST-com.dev.mall.portal.it.OrderCalcAndIdempotencyIT.xml` **462,685 B**（`tests="21" failures="0" errors="0" skipped="0" time="81.512"`）+ `.txt` 摘要 351 B。
- 🔴 **变异三发，各红在不同判据**（都打在 `mall-portal/src/main/.../OmsPortalOrderServiceImpl.java` 上，`finally` 还原）：
  - **M1** 摘掉 `:148` 的 `order.setNote(trimmed.isEmpty() ? null : trimmed);` ⇒ **Failures: 3**（判据①②③ 全红）；
  - **M2** 三元改成只留 `trimmed` ⇒ **Failures: 1**（恰好判据②；①③ 仍绿 ⇒ 与 M1 独立）；
  - **M3** `trimmed.length() > 500` → `> 501` ⇒ **Errors: 1**（判据③）：501 字被放行后 MySQL 打回 `Data truncation: Data too long for column 'note' at row 1`（`DataIntegrityViolationException`）⇒ **正是这道守卫要挡的形状**（不是白标 500）。
  - 还原三证：`MD5=5887C6B5CE93C56A1F6DF1E8D66F9427`（改前 = 改后）、`MUTANT` 残留 **0**、`git diff --numstat -- mall-portal/src/main` **空**。
- **门禁**：`mvn -o test` = **324 / `BUILD SUCCESS` / 44.229 s**（`32+0+71+37+174+0+10`，脚本求和自证 = 324）⇒ 不回退（本批只改 IT 类，非 IT 档件数不变是预期）。
- ⚠️ **IT 合跑本批没跑**（成本 ~32 min、时间盒已到）⇒ `baseline_it_combined` **215 → 216 是推算**，下一枪校准（命令见 `plan/08` 卡·批151 与日志 §5）。
- **环境**：C 档 —— Docker 引擎 27.5.1（批143 起在位，§2 禁停）+ `mall-minio` Up（IT 依赖）；别人的 4 个 java 一个没碰；起/停服务 0。
- 取证 `logs/2026-10-04-批151-N5买家留言落库活体判据.md`。

## 47. 折扣券写口：守卫式落库 + 未迁移形态两半（批153，单测 6→9 / 5→8，新建 `AiMarketingDiscountWriteIT` 2 条）

来料 = 纸面 `docs/backend/ai-marketing-discount-change-order.md` §4 第 2 项 + §8.2 甲案。🔴 核心约束：`sms_coupon.discount` **不是所有库都有**，而 admin 建券走的是 MBG **固定列清单**的 `insert`（`SmsCouponServiceImpl:42`）＝**无条件引用** ⇒ 折扣只能走**守卫式写口**。

- **命令**：单测 `mvn -o -pl mall-admin -am test "-Dtest=MarketingCouponBuilderTest,AiMarketingControllerTest,SmsCouponDiscountGeneratedShapeTest" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=…"`；IT `-Dtest=AiMarketingDiscountWriteIT`（同 argLine，448m 档）。
- **写口三层**（`AiMarketingCouponWriter`，`@Transactional(rollbackFor = Exception.class)`）：① 折扣券**先探列**（`SmsCouponDiscountDao.countDiscountColumn()` 查 `information_schema`，**不引用该列本身**），列不在 ⇒ **在建券之前**抛（文案点到"执行变更单 §2 的 DDL"）；② 调**既有** `SmsCouponService.create`（满减行为逐字不变）；③ 折扣券补写那一列（`UPDATE sms_coupon SET discount = …`，影响行数 0 也抛）。
- **判据（活体，`AiMarketingDiscountWriteIT` 2/2 / 47.11 s）**：
  1. `unmigratedLibraryRejectsDiscountCouponBeforeCreatingAnything`（`@Order(1)`）：前置断言列**不在**（本仓 `mall.sql` 就是这一形态）⇒ `write` 抛 `IllegalStateException` + 文案含「discount 列」与变更单文件名 + 🔴 **券表零新增**（先建后补失败会留 `amount=NULL, discount=NULL` 的空壳券）。
  2. `migratedLibraryPersistsDiscountAndKeepsAmountCouponsUnchanged`（`@Order(2)`）：测试容器里 `ALTER TABLE sms_coupon ADD COLUMN discount decimal(4,2) NULL`（收尾 `DROP COLUMN` 还原）⇒ 折扣券落库后裸 JDBC 回读 **`discount=8.50` / `amount IS NULL` / `type=0`**；同链路的**满减券照旧**（`amount=50.00`、`discount IS NULL`）= **阳性对照**。
- **单测**：`MarketingCouponBuilderTest` 6→**9**（折扣落 `discount` 且 `amount` NULL / 双侧界 1.00、9.90 放行 + 0.99、9.91、漏填 `percent` 拒 / 限定商品仍拒 —— 🔴 旧的那条「折扣券必须被拒」**本批已删**，它现在是错的）；`AiMarketingControllerTest` 5→**8**（协作方换成写口；折扣券进写口的**列归属**；界外拒；**缺列文案原样穿透**）。
- 🔴 **变异四发各红在不同判据**：M1 关掉探列守卫 ⇒ 未迁移那一半红；M2 摘掉 `updateDiscount` 调用 ⇒ 迁移那一半红；M3 `percent` 错映射到 `amount` ⇒ **3 红**（builder ×2 + controller ×1）；M4 上界放到 `99.90` ⇒ **2 红**（双侧界 + 界外拒）。还原两文件 MD5 逐字 + `MUTANT` 残留 0。
- **门禁**：**328 → 333**（admin 75→80）/ `BUILD SUCCESS` / **34.596 s** / `32+0+80+37+174+0+10` 求和自证。
- ⚠️ **IT 合跑本批没跑** ⇒ `baseline_it_combined` **216 → 218 是推算**（类数 37→38），下一枪校准。
- 🔴 **本批落的是"写口"不是"钱路"**：折扣券**能落库了**，但 `calcPerCouponAmount` 仍只认 `amount` ⇒ 折扣券在 C 端结算里抵扣 **0** ⇒ **链仍不通**，缺口挪到 §4 第 3 项（钱路 + 读侧 + IT 夹具）与第 4 项（展示面，跨两仓）。⛔ 不许读成"折扣券能用了"。
- **环境**：C 档 —— Docker 引擎 27.5.1（批143 起在位，§2 禁停）+ `mall-minio` Up；IT 的 `ALTER TABLE` 只打在 `AdminItMiddleware` 起的测试容器上、收尾 `DROP COLUMN` 还原；⛔ 没碰云机 dev 库、没往 `document/sql/mall.sql` 加这一列。
- 取证 `logs/2026-10-04-批153-折扣券写口与守卫式落库.md`。

## 48. 折扣券**钱路**：`calcPerCouponAmount` 分岔 + 守卫式读侧（批154，新建 `OrderDiscountCouponIT` 2 条）

来料 = 纸面 `docs/backend/ai-marketing-discount-change-order.md` §4 第 3 项 + §8.2/§8.3。🔴 三条前置一个都不能省：**读侧**（钱路要看得见折扣）、**IT 夹具**（列要在测试库里真加上）、**未迁移形态守卫**（列不在时不许引用它）。

- **命令**：`mvn -o -pl mall-portal -am test "-Dtest=OrderDiscountCouponIT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=…"`（448m 档）；🔴 **跑前先清 `mall-portal/target/surefire-reports/`** —— 否则会把上一枪（含变异跑）的旧报告当本枪读数读（本批踩过，见日志 §5 ⚪②）。
- **钱路口径**（唯一落点 = 纸面 §2 口径 1）：`couponBenefit(totalAmount, coupon)` —— 满减（`discount == null`）⇒ `amount`（**逐字不变**）；折扣 ⇒ `总价 × (1 − discount/10)`，**定标 2 位 HALF_EVEN**，`discount/10` 用 `movePointLeft(1)`；两列皆 null（旧脏数据）⇒ 0 不抛。比例那一步 `divide(...,3,HALF_EVEN)` 原样不动 ⇒ 分摊之和 == 券优惠总额。
- **读侧守卫**：新 `SmsCouponDiscountDao`（portal，`countDiscountColumn()` 查 `information_schema` + `selectDiscounts(ids)`）+ `UmsMemberCouponServiceImpl.listCart` 里的 `fillDiscounts(allList)`。⛔ 不能把 `c.discount` 加进 `SmsCouponHistoryDao.getDetailList`（那条 SQL 无条件执行 ⇒ 未迁移库上每次 `listCart` 都 `Unknown column`）。
- **判据（`OrderDiscountCouponIT` 2/2 / 53.02 s，真 MySQL+Redis+真下单）**：
  1. `unmigratedLibraryKeepsAmountCouponsVerbatimAndNeverTouchesTheColumn`（`@Order(1)`）：列不在 ⇒ 满减券 `coupon_amount = 10.00` 逐字不变 + 券列表响应**不出现** `discount` 字段（出现 = 有路径引用了这一列）。
  2. `discountCouponDeductsByPercentAndAllocatesAcrossItems`（`@Order(2)`）：容器里 `ALTER TABLE sms_coupon ADD COLUMN discount`（收尾 `DROP COLUMN`）⇒ 折扣券 8.50 ⇒ 券额 == `总价 × 0.15`、实付 == `总价 − 券额`、**`SUM(oms_order_item.coupon_amount × 数量) == oms_order.coupon_amount`**；满减券照旧 == 面额（阳性对照）。
- 🔴 **变异四发各红在不同判据**：M1 折扣分支不可达 ⇒ 迁移半红；**M2 `discount/10` 写成 `discount`**（纸面点名那发）⇒ 迁移半红；**M3 关掉读侧探列守卫 ⇒ 未迁移半红（`Unknown column`）**；M4 摘掉 `fillDiscounts` 调用 ⇒ 迁移半红。还原两文件 MD5（`4c0492cd…` / `32f1ed31…`）逐字 + `MUTANT` 残留 0。
- 🔴 **门禁第一跑红（8 条 ERROR）**：`CouponMinPointThresholdTest` 是**手搓**的 service 单测（`ReflectionTestUtils` 注字段、不起 Spring）⇒ 新加的 `smsCouponDiscountDao` 是 null ⇒ 8 条 NPE。**修法 = 补一个 stub 成 0（未迁移形态）的 mock**，⛔ 不给生产码加 null 兜底。修后门禁 **333 不回退**（`F=0 E=0` / `BUILD SUCCESS` / 44.265 s / `32+0+80+37+174+0+10` 求和自证）。
  ⇒ **教训（落 `AGENTS.md` §8 同族）**：**给"被手搓构造的类"加新依赖后，先 grep `new XxxServiceImpl()` / `ReflectionTestUtils.setField` 找同类单测**，再跑门禁。
- ⚠️ **IT 合跑本批没跑** ⇒ `baseline_it_combined` **218 → 220 是推算**（类数 38→39），下一枪校准。
- **环境**：C 档 —— Docker 引擎 27.5.1（§2 禁停）+ `mall-minio` Up；IT 的 `ALTER/DROP` 只打在 `PortalItMiddleware` 起的测试容器上；⛔ 没碰云机 dev 库、没往 `document/sql/mall.sql` 加这一列。
- 取证 `logs/2026-10-04-批154-折扣券钱路分岔与守卫式读侧.md`。

## 49. 三模块 IT 合跑真数校准（批155：220「推算」→ **222 真数**；含一处**推算笔误**更正与一次**旧工件事故**）

承 §6.5「合跑每 3~4 批取一次真数」—— 上一枪真数是批144 的 **215**（37 枚类），此后**三笔推算**积压（批151 `OrderCalcAndIdempotencyIT` +3、批153 新建 `AiMarketingDiscountWriteIT` +2、批154 新建 `OrderDiscountCouponIT` +2），本批补一枪校准。

- **命令**（AGENTS §5，`-Dtest=*IT`、`excludedGroups` 清空、1024m 档 + `allowAttachSelf`）；日志 `.qoder-tmp/b155-it-combined2.log`，cutoff 标记 `.qoder-tmp/b155-cutoff2`（**先落盘再起跑**）。
- **读数**：`21:17:30 → 21:51:10`（`FINISHED`），`MVN_EXIT=0`、`BUILD SUCCESS`、reactor `Total time: 33:38 min`。
  - 法 A（reactor 逐模块汇总行）：admin **40** + search **5** + portal **177** ⇒ **222**。
  - 法 B（`mall-*/target/surefire-reports/TEST-*.xml` 按 **mtime ≥ cutoff 文件的 mtime** 过滤）：**39 份报告 / 222**。
  - 🔴 **两法相等 222 == 222**；**异常类 0**（每份报告 `failures`/`errors` 都是 0）。
  - 🔴 **分母自证**：源码侧 `*IT.java` = `28 + 1 + 10 = 39` 与报告逐类对齐、"源码有报告无"= **0 类** ⇒ 排除合跑最阴的失效（最后一类 fork 崩 = 少一类而不是失败）。类清单里能看到本轮三个新/改的类：`AiMarketingDiscountWriteIT`、`OrderDiscountCouponIT`、`OrderCalcAndIdempotencyIT`。
- 🔴 **一处推算笔误（本批更正）**：队列那笔推算链 **215 → 216 → 218 → 220** 是错的 —— 批151 加 **3** 条时写成了「215+3=**216**」（少记 2），其后逐笔沿用 ⇒ 正确推算应是 **215+3=218 → +2=220 → +2=222**。**增量本身（3、2、2）都对，只有第一次加法错**；真数 222 与"正确推算"**逐字相等（差 +0）**。
- **门禁**：本批零代码改动（只改文档/计划/日志）⇒ 门禁未复跑，仍引 **333**（批154 复跑读数）。
- 🔴 **本枪的一次事故（已修，教训进 `AGENTS.md` §8）**：第一跑（`b155-it-combined.log`）整个 admin 的 IT 全红 —— `java.lang.NoSuchMethodError: 'void com.dev.mall.dto.SmsCouponParam.setDiscount(java.math.BigDecimal)'`。根因**不是代码**：批152 改过 `mall-mbg` 却**从没 install**，而三模块合跑命令**不带 `-am`** ⇒ 运行期从**真仓**（本机 = `E:\apache-maven-3.9.9\repo`，**不在 `~/.m2`**）解析到 **10-02 的旧 `mall-mbg` jar**（`javap` 反证：那份 `SmsCoupon` 没有 `discount`）。修法 = `mvn -o install -pl mall-common,mall-mbg`（4.239 s）后重跑；新 jar 21:17:24、`javap` 正证有 `setDiscount`。⇒ **纪律：动过 `mall-mbg`/`mall-common`，跑任何不带 `-am` 的命令之前先 install**。
- ⚠️ **cutoff 的第二个坑（本批踩到并修在脚本里）**：`Get-Date -UFormat %s` 在本机返回的是**本地时刻当 UTC**（比真 epoch 大 8 小时）⇒ 拿它当 mtime cutoff 会把**所有**新报告滤掉（第一版法 B = **0 份**）。**正解 = 用"cutoff 落盘文件自己的 mtime"**（`os.path.getmtime`，真 epoch 秒）。
- **成本**：墙钟 **33:38** ⇒ 「~30 分钟」这一档**七次坐实**（30:35 / 31:11 / 31:21 / 32:36 / **33:38** …）；瓶颈仍是 admin 那几枚类各 ≈183 s 的 fork JVM 收尾。
- **环境**：C 档 —— Docker 引擎 27.5.1（§2 禁停）+ `mall-minio` Up（IT 依赖）；跑前清过 `surefire-reports/`（批154 的教训）；🔴 **先 install 了 `mall-common`/`mall-mbg`**。
- 取证 `logs/2026-10-04-批155-IT合跑真数222与旧工件事故.md`。

## 50. 折扣券守卫**下沉到券服务层**：后台手工建券也覆盖（批156，新建 `SmsCouponDiscountWriteGuardTest` 4 条）

来料 = 批155 出跨仓提示词时量出的新缺口：后台券表单即使加了"折扣"字段也**存不进**（`SmsCouponController.create/update` → `SmsCouponServiceImpl` 的**固定列清单** `insert`/`updateByPrimaryKey` 不含 `discount`）。批156 把批153 写在 AI 专用 writer 里的守卫**下沉**：

- **落点**：🆕 `SmsCouponDiscountWriter`（`assertColumnReady` 排在 insert **之前** / `applyAfterWrite` 写完补那一列，0 行也抛；消息常量唯一落点）；`SmsCouponServiceImpl.create/update` 各接一道（接口上本就有 `@Transactional` ⇒ 补写失败整体回滚，不留空壳券）；`AiMarketingCouponWriter` 瘦身成薄层。
- **命令**：单测 `mvn -o -pl mall-admin -am test "-Dtest=SmsCouponDiscountWriteGuardTest" …`；IT `-Dtest=AiMarketingDiscountWriteIT`（同批同跑：`-Dtest=SmsCouponDiscountWriteGuardTest,AiMarketingDiscountWriteIT`）。
- **判据读数**：单测 **4/4**（1.038 s）——① 🔴 未迁移库上建折扣券 ⇒ **在 insert 之前**拒（`verify(couponMapper, never()).insert(any())` + 不调 `updateDiscount`）；② 满减券（`discount == null`）**连探列都不发生**（改前行为逐字不变）；③ 列在 ⇒ 建完按 id 补写；④ 补写影响行数 0 ⇒ 抛。IT `AiMarketingDiscountWriteIT` **2/2**（35.38 s）：未迁移半加了"**后台链**同样被拒 + 零新增"，迁移半加了"后台手工建折扣券真落进 `discount` 且 `amount=NULL`"。
- 🔴 **变异三发各红在不同判据**：**M1** 摘掉 insert 前的守卫 ⇒ 单测①+IT 未迁移半（2 红）；**M2** 摘掉补写 ⇒ 单测③④+IT 迁移半（3 红）；**M3（顺序变异）把守卫挪到 insert 之后 ⇒ 只有单测①红、IT 仍绿** —— 🔴 因为 IT 有事务回滚兜底（异常照样抛、行照样零），**"拒在 insert 之前"这条性质只有单测能证**（本批最值钱的一条判据设计结论）。还原 `MD5=d065a5d7…` 逐字 + `MUTANT` 残留 0。
- **门禁**：**333 → 337**（admin 80→84）/ `BUILD SUCCESS` / 36.205 s / `32+0+84+37+174+0+10` 求和自证。
- **基线影响**：IT 侧**不动** —— 没新建 IT 类、也没加新 `@Test`（只在既有方法里加断言）⇒ `baseline_it_combined` 仍 **222 真数**（批155 读数），本批无需合跑。
- **环境**：C 档 —— Docker 引擎 27.5.1（§2 禁停）+ `mall-minio` Up；IT 的 `ALTER/DROP` 只打在 `AdminItMiddleware` 起的测试容器上；跑前清过 `surefire-reports/`；🔴 跑前确认**真仓 `mall-mbg` jar 是新的**（批155 的教训）。
- 取证 `logs/2026-10-04-批156-折扣券守卫下沉与后台链覆盖.md`。

## 51. 折扣券「两条腿」守卫 + 后台折扣读侧回显（批158，新建 `SmsCouponTwoLeggedGuardTest` 7 条 + IT 既有两半各加格）

- **治的缺陷形状**：一条线**看起来已收口**（批152~156），但不变量「折扣券 `amount=NULL`、满减券 `discount=NULL`」只在**其中一个写入方**（AI builder）里成立 ⇒ 「两条腿」的券可以经**改券**造出来：固定列清单的 `updateByPrimaryKey` 无条件写 `amount`，而守卫式补写只在「传了折扣」时才动 `discount` ⇒ 两列同时非空；钱路 `couponBenefit` 优先认 `discount` ⇒ **界面显示减 50、实际按八五折算，不报错、旧判据一条都不红**。
- **判据（7 条单测 + 2 枚 IT 半）**：`mall-admin` `SmsCouponTwoLeggedGuardTest` ①拒在 `insert` 之前（`verify(never())`）②拒在 `updateByPrimaryKey` 之前 ③只改名字 ⇒ **零额外 SQL** 且 `discount` 不动 ④未迁移库 ⇒ ⛔ 一次都不引用该列 ⑤`amount=0` 不算"声明满减"（不误拦）⑥列在 ⇒ `list` 回显 ⑦未迁移 ⇒ `getItem` 回 NULL 且不查该列。IT `AiMarketingDiscountWriteIT`（⛔ 无新 `@Test` ⇒ IT 条数不动）：未迁移半加「后台读口回 NULL 而不是 `Unknown column`」，迁移半加「`getItem/list` 真回显 `discount=9.00`」+「照**今日表单形状**（送 `amount=50, discount=null`）改那张折扣券 ⇒ 被拒，且库里 `discount` 仍 9.00、`amount` 仍 NULL」+ 阳性对照「同券只改名字 ⇒ 放行且不清 `discount`、改名本身真生效」。
- 🔴 **变异七发 / 十一跑，存活 0**（变异台先跑基线自证：单测 7/7 rc=0、IT 2/2 / 37.35 s）：M1/M2 摘两枚守卫、M3 摘回显、M4 摘**读侧**探列、M6 摘**写侧**探列、M5 把 `amount≤0` 那格放宽成只判 null ⇒ 恰好红⑤；**M7 只摘「读库里现值」那一半 ⇒ 单测② + IT 迁移半红** ⇒ 守卫的真承重是**去问库里现值**（今日的后台表单压根不携带 `discount`，只判入参的浅守卫拦不住任何东西）。
- **读数**：单测 **7/7**（1.804 s）；IT **2/2**（36.31 s）；**门禁 337 → 344**（admin 84→91 / `BUILD SUCCESS` / 33.710 s / `32+0+91+37+174+0+10` 求和自证）；还原两文件 `MD5=a773c5e3…`/`f8dc7e42…` 逐字 + `MUTANT` 残留 0；`baseline_it_combined` 仍 **222 真数**。
- ⚠️ **未覆盖的一格（写进台账不粉饰）**：IT 直调 service（照批156 形制），⛔ 没量过 `SmsCouponController` 出去的**那份 HTTP JSON 现在多了一格 `discount`** ⇒ 标 🟡，归跨仓展示面那一批第一次覆盖。
- 🔴 **可复用口径（升格成纪律，适用面比本批大）**：**立完一条不变量，要当场问「违反这条不变量的路径上，有没有一条判据会红？」—— 没有 ⇒ 那条不变量只是注释。** 两个"各自全绿"的半边（能不能写进这一列 / 钱路认不认这一列）之间那一格最容易漏，因为它不产生任何异常。与 §50（靠"结果为零"反证要先问有没有事务抹掉痕迹）、§35（值没变 ≠ 没写）同族。
- 取证 `logs/2026-10-04-批158-折扣券两条腿守卫与后台折扣回显.md`、纸面 `docs/backend/ai-marketing-discount-change-order.md` §8.6。

## 52. 守卫的「原话」出口：控制器只接 `IllegalStateException`（批159，新建 `SmsCouponControllerRejectMessageTest` 4 条 · A 档零服务）

- **为什么这条要单独立节**：批156/158 把守卫做到"数据不会写错"之后，界面上**仍然拿不到那句解释** ——
  `SmsCouponController.add/update` 不接异常，而 `GlobalExceptionHandler` **刻意没有 catch-all**（`:39-47` 原文，为保 404/405/400 的
  HTTP 语义、且故意不收坏 SQL 那一支）⇒ `IllegalStateException` 裸抛成 `HTTP 500`，Boot 默认 `include-message=never` ⇒ **message 为空**。
  🔴 **守卫越正确，越没人发现话没送到**：数据没写错 ⇒ 任何断言都不红。这是 §51 那条纪律（"立完不变量要当场问违反它的路径上有没有判据会红"）
  在**出口那一侧**的同族漏格。
- **形状照既有口径，不发明**：AI 那条链当年就在控制器接并原样带出（`AiMarketingController:71-76`，批153）⇒ 本批给后台两个方法各补同一道，
  ⛔ 不放宽成 `Exception`、⛔ 不动全局 advice。
- **判据 4 条**：① `code:500` + message 含 `discount 列` **且**含那份件的号；② "两条腿"的原话两条子句都在；
  ③ 🔴 **阳性对照**：正常建/改仍 `code:200`、`data=1`（否则①②可能恒真）；④ 🔴 **反向边界**：`IllegalArgumentException` 与 `RuntimeException`
  **必须照样穿透**（`assertThrows`）—— 这条是把"只接一种异常"从注释变成有牙的东西。
- 🔴 **变异四发 / 存活 0**（基线自证先行 `4/4 rc=0`）：M1 create 丢原话→①(`F=1`)、M2 update 丢原话→②(`F=1`)、
  M3 create 压根不接→①(**`E=1`**，异常真穿透)、**M4 两处 catch 放宽成 `Exception`→④(`F=1`)**。
  锚点自证：`return CommonResult.failed(e.getMessage());` 与 `} catch (IllegalStateException e) {` **各命中 2 次**
  （create/update 正文逐字相同）⇒ 按"第几处"切并要求 `count==2`，⛔ 不用行号猜。还原 `MD5=ebb3ecfc0f1673723681f73c9ee9fc31` 逐字 + `MUTANT` 残留 0。
- **读数**：单测 **4/4**（1.227 s）；**门禁 344 → 348**（admin 91→95 / `BUILD SUCCESS` / 32.451 s / `32+0+95+37+174+0+10` 求和自证）；
  零 IT 改动 ⇒ `baseline_it_combined` 仍 **222 真数**。
- ⚪ **一条工装自伤（照实记，教训进 `AGENTS.md` §8 同族）**：现库对账第一次我写了 `WHERE deleted=1` ⇒ `ERROR 1054 Unknown column 'deleted'`
  （`sms_coupon` 无软删列，是把别表形状套过来的臆造列名）⇒ **该格作废、没写进结论**，改用「列在否 / 总行数 / `amount` 非空」三条阳性对照。
  🔴 一般化：**报"库里没有"之前，先让同形状的查询回数一次。**
- 取证 `logs/2026-10-04-批159-券控制器异常出口与现库两条腿对账.md`、纸面 §8.7。

## 53. 活体 HTTP 读数的两条硬规矩（批160，零代码改动 · 现场自伤换来）

- **规矩一：非 2xx 且响应体是 HTML ⇒ 判「没测到」，⛔ 不许判成「功能没生效」**。
  批160 给后台 `POST /coupon/create` 发"两条腿"探针，第一发拿到 **`HTTP 400` + Tomcat 的 `HTTP Status 400 – Bad Request` HTML 页**：
  根因是 `SmsCoupon` 的三个 `Date` 字段（`startTime`/`endTime`/`enableTime`，`mall-mbg/.../model/SmsCoupon.java:44-64`）**没有 `@JsonFormat`**
  ⇒ Jackson 默认只认 ISO-8601 或**毫秒数**，我发的 `"2026-10-04 00:00:00"` 走的是 `HttpMessageNotReadableException` ⇒ **请求压根没进控制器**。
  ⇒ 那一发既不能证明守卫生效、也不能证明守卫没生效，**读数作废**；改发 epoch 毫秒后同一形状得到 `http=200 + code:500 + 原话全文`。
  这是 `AGENTS.md` §6「先证明请求真发对了 / 前置真成立，再谈结果」在 **HTTP 层**的版本：**先验响应是不是业务壳（`{code,message,data}`），再谈里面的读数**。
- **规矩二：运行时级判据要先证「跑起来的是哪份工件」** —— 用 `javap` 反编译 `target/classes` 数痕迹，比读源码 mtime 更直接。
  批160 起服前的四条痕迹：控制器 `IllegalStateException` 出现 **4** 次（两道 catch）、writer 含 `assertSingleKind`/`TWO_LEGGED_MESSAGE`、
  DAO 含 `selectDiscounts`、service `assertSingleKind`×2 + `fillDiscounts`×3 ⇒ 与 `§6.6` 要求的三时刻（源码 mtime / class mtime / 进程 StartTime+PID）合起来才是"运行时级"。
- **阳性对照怎么配**：要证"这句原话来自业务层"，就把**同一发请求不带 token** 再打一次 ⇒ `401 {"message":"缺少后台登录态"}`（形状不同、来源不同），
  两条一对照，④ 那条 `code:500 + 原话` 才不是拦截器/网关给的。
- **零写入怎么证**：探针前后各取一次只读计数（`count(*)`、`discount IS NOT NULL`、按夹具前缀 `name LIKE 'B160%'`）⇒ **三个数逐字不变**才算"真没写"，
  ⛔ 别只靠"我猜守卫在前面所以不会写"。取证 `logs/2026-10-04-批160-真HTTP那一格活体与零写入复核.md`。

## 54. 「resultMap 没显式映射」≠「拿不到值」：两条存活变异换来的口径（批161，新建 `MemberCouponDiscountReadTest` 5 条）

- **事实**：MyBatis 默认 `autoMappingBehavior=PARTIAL`（本仓 `grep autoMapping|map-underscore` 只有注释命中，⛔ 无配置改动）⇒ `resultMap` 里**没有显式映射**的列，只要**结果集里有这一列**且目标类有同名属性，就会被**自动映射**。
  ⇒ 对 `SELECT c.*` 这类整表返回的 SQL（本仓例：`SmsCouponHistoryDao.getCouponList`），批152 不把 `discount` 加进 `BaseResultMap` **并不导致读不到值**。
  真正会缺列的是**显式列清单**：`SmsCouponMapper.Base_Column_List`（`selectByExample` 用它）与 `getDetailList`（逐列别名）—— 那两处才是批154/批161 需要守卫式回显的地方。
- **这条事实是怎么被发现的（比结论更值得记）**：批161 第一版给「我的券」也加了守卫式回显，判据全绿；变异台打 M1「摘掉 `list()` 里那道调用」时 —— 🔴 **单测① 红，但 `OrderDiscountCouponIT` 仍 2/2 绿**。
  IT 绿说明**真 MyBatis + 真库**下那一格本来就有值 ⇒ 生产里那段调用不可观察 ⇒ 属「存活三类」里的第二类（该支不可观察）⇒ **删代码**，并把判据① 反写成「这条⛔ 不许多查」（再配 M1'「加回去 ⇒ ① 红」让新判据有牙）。
  同批另一发 M4「摘掉 `CollUtil.isEmpty` 早退 ⇒ 判据仍绿」是同一族：**那行是死代码，删**，判据改钉同行真承重的 `withId.isEmpty()`（M4' 摘它 ⇒ ④ 红）。
- **口径三条**：
  1. 判「某列读不读得回来」**按 SQL 实际返回哪些列论**，⛔ 不要按 resultMap 有没有写那格推断；
  2. 这类推断只能由**真 MyBatis 的 IT** 或**变异存活**来定 —— 桩测（mock DAO）对此**完全无声**，它连自动映射这一层都不经过；
  3. 变异存活不是失败，是**发现式**：本批两条存活各自换到一处删除 + 一处判据反写；⛔ 别把存活解释成"判据够多了少这一条无所谓"。
- **同批三次工装/夹具错（都没进结论，列出来当代价清单）**：① `-Dtest=A+B` 当分隔符 ⇒ surefire **零命中却 `BUILD SUCCESS`**，信号是**一条 `Tests run` 都没打**（分隔符要用逗号）；② 判据④ 把关联表 stub 成空表 ⇒ `listByProduct` 在 `:252` 提前 `return new ArrayList<>()` ⇒ 断言读空表 = **恒真假绿**，补 `assertEquals(2, out.size())` 前置；③ IT 新增格放在下单**之后** ⇒ 券已被 `use_status=1` 消费、`useStatus=0` 列表读到 `data:[]`（夹具时序错，不是产品缺陷）。
- **读数**：新单测 **5/5**；既有 `CouponListByProductGuardTest` **2/2** 不回退；IT **2/2**（53.37 s，两半各加一格，无新 `@Test` ⇒ 条数不动；生产码改完**重跑再 2/2**）；🔴 第二轮变异 **5 发 / 存活 0**；还原 `MD5=5e1fc134dc25c8d39cf02d3c46803fd4` 逐字；**门禁 348 → 353**（portal 174→179 / 42.452 s / `32+0+95+37+179+0+10`）；`baseline_it_combined` 仍 **222 真数**。
- 取证 `logs/2026-10-04-批161-可领券折扣回显与两条存活变异推翻前提.md`、纸面 §8.9。

## 55. IT 基线除了「取真数」，现在还有一条零成本的源码核对法（批164 现证，与 222 真数逐字相等）

- **为什么需要它**：`AGENTS.md` §6.5 定的节奏是「合跑每 3~4 批取一次真数」，成本 🔴 **按 ~45 分钟记**（批217 更正：原文写 ≈33 分钟，那是批164 附近的读数，已过期两档 —— 十枪读数：17:33/16:38/17:58/30:35/31:11/32:36/33:38/33:38/**43:39（批209）**/**44:02（批217）**；大头一直是 mall-admin 那一段（本枪 38:34 / 44:02）。⛔ 别照 33 分钟排程，会把独占一批排不下）。
  两次真数之间台账只能挂**推算**，而推算本仓错过一次（批155 更正：`215→216→218→220` 错在第一步）。
- **方法（一行脚本，秒级）**：对 `mall-*/src/test/java/**/*IT.java` 按 **「`@Test` 独占一行 ⇒ 其后 4 行内出现方法声明」** 解析计数，不按 `grep -c`。
  2026-10-05 现读 = `mall-admin` + `mall-search` + `mall-portal` **222**，与批155 那枪的 surefire 真数 **222 逐字相等**。
- 🔴 **为什么 `grep -c '@Test'` 不能用（两条都会偏高）**：① javadoc/行注释里会出现 `@Test` 字样 —— 现证：`AiMarketingDiscountWriteIT` **实跑 2 个方法**（今天两枪都打印 `Tests run: 2`），而 `grep` 原始 **4** / 粗剥注释后仍 **3**（`{@code @Test}` 之外的行内注释没剥干净）；
  ② 只按 `^\s*//` 剥行注释会漏掉**代码行尾的注释**与块注释里的样例。⇒ 结论：**「存在性/计数」类判据必须先剥注释再数，且要用能识别注解-方法配对的解析**（同 `docs/testing.md` §54 那条"变异台被自己的注释救活"同族）。
- **怎么用**：真数仍按 3~4 批的节奏取；**每次收口**顺手跑这条源码核对，两边不等 ⇒ 当场查是"新增判据没进 IT 报告"还是"台账推算漂了"，⛔ 不等下一枪才发现。
- 取证 `logs/2026-10-05-批164-M4卡区台账复核第9轮.md`、`plan/08` 末节「台账复核勾账 · 批164」、`plan/04` §6.7 的 † 注记。

### 55.1 复现法（批171 校准，2026-10-05 13:5x 现读）—— ⛔ 别再自己写"聪明"的解析器

- 🔴 **为什么要有这一节**：批167 收口时我临时自写了一个解析器（剥块注释 + 「`@Test` 后 4 行内出现方法声明」），读出来是
  `admin 35 / portal 176 / search 5 = 216`，与已知真数 **222 不等** ⇒ 当时的处置是「分母对不上就是工装坏，⛔ 不拿它出数」（如实登记，没用它）。
  本批把它校准回来，并换成**一式可抄**的命令，⛔ 不把方法留在某个会话的脚本里（那条脚本确实没留在 `.qoder-tmp/`，这是它当时无法复现的真因）。
- **命令（逐模块，秒级）**：
  ```bash
  for m in mall-admin mall-portal mall-search; do
    grep -rE "^[[:space:]]*@Test[[:space:]]*$" --include='*IT.java' $m/src/test | wc -l
  done
  ```
  2026-10-05 13:5x 批171 现读 = `40 / 185 / 5` ⇒ **230**（= 批155 真数 222 + 批167 的 7 + 批168 的 1）；🔴 **2026-10-05 22:4x 批179 补枪复读 = `41 / 186 / 5` ⇒ 232**（批172 admin +1、批176 portal +1 已落码），与合跑真数 **232** 逐字相等。
- **为什么锚定「独占一行的 `@Test`」就够（两类噪声各自证过）**：① javadoc/行注释里出现的 `@Test` 字样一律带 ` * ` 前缀
  （现证 `AiMarketingDiscountWriteIT.java:50` 那句 `{@code @Test}` 就**不会被匹配**）；② `@TestMethodOrder`（现证 `AiMarketingDiscountWriteIT.java:63`）
  因为要求行尾正好结束也不会误命中。⇒ **不需要剥注释**，也就不需要那个把自己剥坏的解析器。
- 🔴 **成立前提（必须随批复核，否则这条法会静默失真）**：IT 里**不许有** `@ParameterizedTest` / `@TestFactory` / `@RepeatedTest` ——
  这三类的一次声明在 surefire 里算 **N 条**，源码级数不出来。2026-10-05 现读三模块 `*IT.java` 里这三类**零命中**（同一条 grep 法）。
  ⇒ 谁引入了它们，就要在本节记下"该类的实例数"，⛔ 不许继续拿源码级数当分母。
- **用法**：真数仍按 §6.5 的 3~4 批节奏取；**每次收口**顺手跑这一式，两边不等 ⇒ 当场查是「新判据没进 IT 报告」还是「台账推算漂了」。
  本批（批171）就是拿它做**预测**：源码级说 230，合跑真数应当逐字相等；不等就是发现。
- 🔴 **2026-10-05 22:4x 批179 补枪撞上的新陷阱（报告侧，不是本节源码侧）**：surefire 的 `-- in <name>` 打的是类的 `@DisplayName`（若有）而非 FQCN —— `UnmigratedSchemaGuardIT` 的中文 DisplayName 落成 GBK 字节，既让 `grep` 把整份日志当 binary，又让「按 FQCN 数类」少掉这一类 5 条（读到 181 而非 186）。⇒ **报告侧分母必须两法交叉**：surefire 汇总行 vs `TEST-*.xml` 求和（cutoff 先落盘再取集合），⛔ 别只数 FQCN 结尾行。取证 `logs/2026-10-05-批179-补枪-IT合跑全枪232.md`。

## 56. 后台变异台在跑的时候，⛔ 别改它读写的那两个文件（批166 险境换来的一条）

- **形状**：台子把目标源文件**一次性读进内存**（`SRC = {path: text}`）当作"原始版本"，每一发变形的 `finally` 都是
  `写回那份内存快照 + assert md5(磁盘) == md5(开工时)`。⇒ 如果在它跑的过程中用编辑器改了同一个文件，
  下一次 `finally` 会拿**开工时那版**把你的改动**静默覆盖**（改动不报错、不冲突、不留痕）。
- **本批现证**：台子还在跑 M6/M7 时我按收口需要把 `CommentAiSweepTask` 的 `@Value` 缺省从 `true` 翻成 `false`；
  结果末行报 `还原核 CommentAiSweepTask.java md5==False`。这一格**就是唯一能看见那次争抢的地方** ⇒
  🔴 **`md5==False` 不必然是坏消息（可能是"我自己的编辑赢了这场竞写"），但它一定在说：磁盘上那份已经不是台子眼里的基线**。
  处置 = **整台在最终代码上重跑一遍**（本批第二轮：基线自证 7/7 + 九发 0 存活 + 两枚文件 `md5==True`），⛔ 不许"改动很小"就沿用第一轮读数。
- **顺带纠正一条我自己的误判**（同族，写下来防复发）：同一时刻 `grep '&& false'` 命中 1、`if (!enabled) {` 命中 0，
  我据此判"台子被中断、变异留在盘上"并写了还原脚本 —— 真因是**台子还在跑**（它随后自己跑完并在 `finally` 里还原，文件 mtime 01:08:05）。
  ⇒ 与 `memory` 里「后台变异台运行中的 `git diff` 不是泄漏」**同一条**：**运行中的台子，磁盘上的中间态不是事故**；
  先取台子的完成状态（stdout 落盘没落盘、末行还原核在不在），再决定要不要动手。

## 57. 夹具里的时间必须与**生产写入口径**同源（批167 现证：拿 DB 的 `NOW()` 灌"刚提交"行，秒级窗口判据假红）

- **现场**：`CommentAiSweepSqlIT` 判据④ 要测「静默窗口真的在挡」⇒ 铺一行 `create_time = NOW()`，断言它**不在**候选集（截点取 `now − 60 s`）。改前**红了**：`[956008, 956007, 956004, 956001]` 里就有那行"刚提交"的 956004。
- **真因不在产品**：生产写这一列走 Java 侧（`OmsPortalCommentServiceImpl.java:69` 的 `comment.setCreateTime(new Date())`），
  而补扫的截点也是 Java `Date` ⇒ **两边同一个钟**，窗口逻辑是对的。错的是夹具：Testcontainers 那台 `mysql:8.0` 的 `NOW()` 是 **UTC**、JVM 是 **+08:00** ⇒
  我用 DB 时间灌出来的"刚提交"在库里看起来已经老了 8 小时，60 秒的 margin 直接被这个偏移吃掉。
- 🔴 **通用式**：**凡判据依赖"两个时间孰先孰后"，先问这两个时间各由谁写入**——
  ① 两边都是 SQL `NOW()` ⇒ 同源，安全；② 两边都是 Java `Date` ⇒ 同源，安全；③ **一边 SQL、一边 Java ⇒ 跨时区库里必错**（且错成"看起来合理"的样子）。
  本仓 portal 的 `url` 里写着 `serverTimezone=Asia/Shanghai`（`application.yml:22`），**IT 的连接串不带它** ⇒ 夹具与被测路径的时区口径本来就不是一套，这类判据必须显式对齐。
- **绕法（本批用的）**：夹具时间一律由 Java 侧生成（`ts(epochMillis)` 打成 `'yyyy-MM-dd HH:mm:ss'` 字面量），⛔ 不许在同一判据里混用 `NOW()`；
  并且**margin 要远大于可能的时区偏移**才当正向读数用——要测"秒级窗口"就必须先把两侧时钟钉成同一来源。
- **顺带登记一条现库口径风险（⛔ 本批没处理，别当成已解决）**：如果真库（云机 dev）的 MySQL 时区也是 UTC 而 JVM 是 +08，
  那么"SQL `NOW()` 写的时间"（种子数据、部分后台直写）与"Java 写的时间"**本来就差 8 小时**——
  这会影响一切跨来源的时间比较（本批只证明了容器侧，云机侧因隧道不可用没量到，见 `plan/.automation.lock` 那条 note 与批167 日志 §5）。

## 58. 满屏「找不到符号（Lombok 生成的方法）」时，⛔ 先怀疑**第一条错误**，不要去怀疑 JDK / 依赖版本（批172 现证）

- **现场**：给 mall-admin 加一个方法后跑 `mvn -o test`，编译器吐了 **410 行** `[ERROR]`，成片的 `找不到符号 方法 setName(java.lang.String) 位置: 类型为 com.dev.mall.dto.MinioUploadDto` 与 `方法 builder()` —— 全都是 **Lombok 生成的成员**。
  第一反应是「Lombok 没跑 ⇒ JDK 17.0.19 与某个 lombok 版本不兼容」，那会一路引到「改父 pom 的依赖版本」＝**动共享构建配置**，是一个比原 bug 大得多的动作。
- **真因**：日志里**第一条** `[ERROR]` 是我自己写的 `PmsCommentServiceImpl.java:34` —— 一个**重复的 `@Override`**（`java.lang.Override 不是可重复的注释类型`）。
  javac 在**注解处理那一轮**就报错退出 ⇒ Lombok 根本没机会往 DTO 上加成员 ⇒ 于是所有用到这些成员的文件一起报「找不到符号」。修掉那一行重复注解后：**410 行错误全部消失，编译干净**。
- 🔴 **通用式**：`maven-compiler-plugin` 报出成片的「Lombok 成员不存在」时，**读数顺序必须是**
  ① 取日志里**最早**那条 `[ERROR]`（成片症状是它的下游）；② 只有当第一条也确实是注解处理相关（`程序包 lombok 不存在` / lombok 自己的堆栈 / `Bad service configuration`）才去查依赖与 JDK；
  ③ 判「lombok 有没有跑」用**单文件 javac 复现**，而不是猜版本兼容性（本批我用 `javac -cp lombok-x.jar` 直接编那个 DTO，报的是缺 swagger 依赖 ⇒ 当场排除「lombok 坏了」这条线，也省下去动 pom）。
- ⚠️ **顺带一条**：失败的 `compile` 会把 `target/classes` **清空**（本批 `mall-admin/target/classes/com/dev/mall/controller/` 一度是空目录）⇒
  红一次之后别用「类在不在」当证据去推「谁改了工件」，那已经是失败的结果，不是原因。

## 59. AI 线闭环判据速查（批205~208 · pytest 445→476 · 变异 M1~M8 各有牙）

| 判据文件 | 条数 | 钉什么 | 变异 |
|---|---|---|---|
| `test_graph_fallback.py` | 7 | 图崩/畸形计划 ⇒ 200+降级（不是500）；图崩也落 trace；零生成分支断连留痕（`athrow(CancelledError)` 在挂起点抛入=探针⑥同通道，无竞态） | M1 摘图守卫→红2；M2 摘断连留痕→红1 |
| `test_langfuse_report.py` | 11 | 关联键/形状守门/三键/SDK炸/脱敏照旧 + **子span挂靠**（parent_span_id==root id）+ **降级自动打分** + end 幂等 | M3 摘parent挂靠→红2；M4 摘自动打分→红1 |
| `test_problem_ledger.py` | 9 | 账本落盘/脱敏/轮转/坏行；**接线**：图崩/降级/首token失败/零内容真进账、正常轮零记录 | M6 摘接线调用点→红1 |
| `test_harvest.py` | 5 | 分桶立案、expect恒null、harvested位幂等、草案写不出不回写账本（rc=2） | M7 摘harvested位→红1 |
| `test_retrieval_eval.py` | 7 | recall@k/MRR 标准定义；**离线案证明融合>单通道**；评估器 rc=3=零条跑成（不假装绿） | M8 recall分母改错→红1 |

🔴 自伤两条照实记：① `TurnRecorder.end` 先标 `_ended` 再打分，被自己的 `alive` 检查挡掉（判据⑨红过一次）；② `harvest._mark_collected` 拿**下标**去查 **id() 集合**永远命不中（判据④红过一次）；③ 测试夹具不给单例还原 `max_bytes` ⇒ 上一个用例的 64B 上限把下一个用例的记录轮转没了（测试间状态泄漏，夹具已补还原）。
## 60. 活体枪的价值：三面读数各抓出一条真缺陷（批211 · E 档 · pytest 476→478）

- **为什么单独立一节**：批205~208 那四批是 A 档零服务做的，判据全绿但**活体三格留着 🟡**。本批起了 ollama + mall-ai
  （隧道 + ES 本来就在）把三格跑完 —— 结果**每一格都抓出一条离线跑看不见的真缺陷**，这就是 §6「活体读数」不是仪式的理由。
- **格③ `jobs/retrieval_eval.py` 活体案** ⇒ 🔴 **缺陷 #1（评估器口径）**：真 ES/kNN 回来的 `id` 是 **int**，标注文件写的是 **str**，
  `evaluate_case` 直接做集合交 ⇒ `{26} & {"26"} = ∅` ⇒ **每条活体案 recall 假 0**，而聚合行照样 `BUILD 成功、skipped=0`。
  一手对比：修前 3 条活体案 `fused/bm25/knn` 的 `hitCount` 全 0；`str()` 归一后同三条 = **recall@5 融合 1.000 / bm25 1.000 / knn 0.800，mrr 0.750/0.667/0.567，zeroHit 0/0/1**。
  判据 `tests/test_retrieval_eval.py::test_8`（含反向格：标一个不在榜上的 id 必须仍 0，⛔ 归一不许把不相关判成命中）；变异 M5（摘掉两处 `str()`）⇒ 该条红。
  ⚠️ 标注是**人工活**：三条活体案的 `relevant` 取自云机 dev 库 `pms_product.name LIKE …`（id 26 / 33,34 / 27,28,37），⛔ 不是从检索结果反推。
- **格①② 问题账本** ⇒ 🔴 **缺陷 #2（自家测试污染运维数据面）**：`mall-ai/data/problems.jsonl` 里躺着 **10 行**夹具轮次
  （`content=你好呀`、`error=RuntimeError: simulated node crash`）—— `test_problem_ledger.py` 那 9 条自己有 tmp 夹具，
  但 `test_graph_fallback.py` 等走真流路的用例没有 ⇒ 单例 `PROBLEMS` 一路写进真文件，而 `jobs/harvest_cases` 会把这些假案**收敛成评估草案**。
  修法 = `tests/conftest.py` 里一枚**函数级 autouse** 逐次把路径指到会话 tmp（teardown ⛔ 不还原成 `DEFAULT_PATH`）；
  判据 `test_problem_ledger.py::test_10`（含阳性对照：这笔确实记到了别处）；变异 M6（去掉 `autouse=True`）⇒ 该条红**且真文件当场被写出 146 字节**（双证据）。
- 🔴 **缺陷 #3（现证但本批不修）**：`jobs/harvest_cases.py` 每轮**整份覆盖**草案 ⇒ 上一轮立案、**尚未人审**的条目会在下一次 harvest 时丢。
  一手读数：账本 2 行时 #1 跑 `立案 1 桶 → 草案 cases=1`（`harvest-20261006-001`，`expect=null`），紧接着 #2 跑 `立案 0 桶 → 草案 cases=0`（那条案被抹掉了）。
  ⇒ 修法归 **批212**（草案按 id 合并、`expect` 已被人补过的条目必须留下），本批只把它记成读数，不顺手改行为面。
- **Langfuse 那一格仍然取不到，且原因不是代码**：现读 `/health` = `langfuseBaseHost=unset`、`langfuseKeysSet=N`，
  而 `langfuse-*` 是别人的容器（AGENTS §2 不许我方启停）⇒ 「UI 里看 root+2 子 span」归用户（`plan/09` §2.1 甲批那两条点头项）。
  本批能取的同指关系：**HTTP 响应头 `X-Trace-Id` == `done` 帧里的 `traceId`**（降级轮 `b7d576…`、正常轮 `68533e…` 两枚都逐字相等）。
- **活体形状读数**（真模型 `step-3.5-flash`，非 mock）：
  降级轮 = `HTTP 200` + `X-AI-Fallback: true` + `delta(「AI 现在不可用…」)` + `done{finishReason:fallback, aiFallback:true}` + 账本 `kind=channel-degraded error=PortalUnreachable`；
  正常轮（本地验签票，`sign_ticket(secret, 900101, …, ('chat',))`）= `HTTP 200` + **无** `X-AI-Fallback` + `delta×5 + done{finishReason:stop, aiFallback:false}` + **账本零新增**。
  票 secret 只报长度 64，⛔ 不打印值。
- **收口时环境**：ollama(15088) 与 uvicorn(8800) 由本会话起、由本会话停（`netstat` 复核 :8000/:11434 = 0 监听、`tasklist` = 0 枚）；Docker 引擎与隧道未动。
- ⚠️ **流程偏差照实记**：本批**开工时没落锁**（批210 收口删锁后直接续批），锁是收口前补的，`taken` 写的是真实开工时刻 23:37、并注明补锁。
  ⇒ 下一棒别学：E 档这种"独占一批"的更要先落锁。
## 61. 缺陷被钉成期望之后，改判据要留下"为什么原来那条是错的"（批212 · A 档 · pytest 478→480）

- **本批做什么**：修 §60 里那条**只现证没修**的缺陷 #3 —— `jobs/harvest_cases.py` 每轮整份覆盖草案 ⇒ 未人审条目会丢。
  改法 = 读旧草案按 `sig`（`kind|rule|首条 traceId`）去重、人已补的 `expect` **逐字保留**、新案**续号追加**；
  🔴 旧草案**读不出就中止回 2**（⛔ 不许把"人审文件坏了"当成"没有草案"再整份盖掉），账本不回写。
- 🔴 **这一批真正的教训在判据侧**：`tests/test_harvest.py::test_4` 原先写着「第二跑 ⇒ `cases == []`」，
  也就是**把缺陷钉成了期望**（批207 当时判据与实现同源于同一个心智模型，覆盖行为没人质疑）。
  ⇒ 本批没有新增一条断言去"覆盖"它，而是**当场改那一格并留注释**（⚠️ 沿革：原断言 = 缺陷的形状），
  因为⛔ 留着一条钉错的判据比留着缺陷更糟：它会让下一次修复变成"回归"。
  **可复用的判别法**：读判据时问一句「这条断言是在描述**产品**还是在描述**工具当时怎么写的**」——
  `cases == []` 里没有产品语义，只有实现细节，所以它一定是可改的。
- **读数**：`pytest -q` = **480 passed / 8.17 s**（上一档 478 ⇒ **+2 = 判据⑥⑦**；`test_harvest.py` 7 passed / 0.29 s）。
  变异 **M7**（`merged = merge_cases(...)` 退回 `merged = cases`）⇒ `test_4` + `test_6` **两格红**（覆盖语义同时打破"旧条目留着"与端到端那一格）；
  变异 **M8**（关掉"读旧草案"那一步）⇒ `test_4` + `test_6` + `test_7` **三格红**（不中止 ⇒ 坏草案被覆盖）。
  两次还原 md5 逐字相等（`b1dbd6ef…`）后全量复跑 480。
- ⚠️ **一次行尾虚警（记下来省下一棒时间）**：`mall-ai/jobs/harvest_cases.py` 工作区是 **CRLF**、HEAD blob 是 **LF**，
  看着像 §「byte-writes」那条坑复现了。实测**不是**：`core.autocrlf=true` 在**提交时**把 CRLF 归一回 LF，
  `git show --stat` 那批提交的每个文件都只有个位数~二十几行改动（`retrieval_metrics.py` 13 行 / `testing.md` 27 行）⇒ **历史没有被整份重写**。
  判别法：先看 `git show --stat` 的行数，再决定要不要怀疑行尾；⛔ 不要拿"工作区 CRLF"当"仓库被弄脏"的证据。
  （真会出现整份翻写的场景是**用文本写回带 CRLF 的台账**，那条纪律仍然有效。）
- **不变项**：`--dry-run` 仍不回写账本（判据⑤没动）；`DRAFT_NOTE` 那句「⛔ 人审后才能进 golden_set」没动；`min_times`/限量 3 条样例没动。

## 62. 报告口径把两件事混成一格时，先更正自己上一轮的定性（批215 · A 档 · pytest 481→482）

- **本批起点是批213 写错的一句结论**。当时我在日志与队列里写：「裁判 `ValueError: 裁判回复里没有 JSON 对象`
  ⇒ 批184~186 把 JSON 抽取收成 `app/json_extract.py` 的**三处没覆盖 nightly 裁判这一路**」。
  🔴 本批读码**证伪了自己**：`jobs/nightly_eval.py:128-137` 的 `_json_objects()` 就是
  `from app.json_extract import iter_candidates` 的**延迟 import 单源委托**（文件顶层不 import `app`，因为直跑时仓根未必在 `sys.path`）
  ⇒ **根本没有第六份拷贝**。这条按 §6 三分法要当场降级，并把上一批那份日志**追加**一条更正（⛔ 不覆盖原文，那是当时写下的东西）。
- **真问题在报告口径**：`NightlyReport.below_floor()` 的谓词是 `r.mean is None or r.mean < FLOOR` ⇒
  「**裁判没给出分**」（无 JSON / 缺轴 / 抛异常）与「**答得差**」（给了分但低）**混在同一格**。
  后果不是数字错，是**派工错**：运维看到 `below_floor=1` 去查产品链，而该查的是裁判/模型形状。
  ⇒ 改法 = 拆成两个访问器 `below_floor()`（只收给了分且低的）与 `unscored()`（只收 `mean is None`），
  汇总行加 `unscored=N` 并把没给分的那几条**逐条点名带 error**；
  ⚠️ **`passed` 的口径一个字没动**（均分只按有分的算 ≥4.0，批113 规格）——本批只动**报告**，不动**判定**，
  因为"没给出分要不要算失败"是产品口径，不是一行代码的事。
- **读数**：`pytest -q` = **482 passed / 8.75 s**（上一档 481 ⇒ +1 = `test_21_unscored_and_below_floor_are_two_separate_buckets`，
  三格：两桶各收各自那一条、**两桶交集为空**、没给分那条带可归因 `error=ValueError`）。
  变异 **M11**（`below_floor()` 谓词改回 `mean is None or mean < FLOOR`）⇒ 🔴 该文件 40 条里**唯一红**（`1 failed, 39 passed / 0.39 s`）；
  还原 md5 `d32c36d523132ccbcbbfa6264fb86d9e` 逐字 + `touch` 后全量复跑 482。
- **顺带回答一条挂了很久的开放问题**：`docs/operations/runbook.md:362`（批184）写着真模型复跑要分清
  `err=` 到底是「JSON 解析不了」还是「没有 JSON 对象」——批213 活体那一条是**后者**（裁判整段散文、无从配对），
  ⇒ 「贪婪解析」那一支已排除，剩下的分支是**模型真没吐结构**（与 `--judge-max-tokens` 2000 的推理吃满那一支仍需在开窗时二选一验证）。
- **可复用的一条**：读到自己上一批写的"某处没覆盖/有第二份实现"这类**代码形态断言**时，先去 `grep` 那一处本身；
  形态断言（"拷贝/没接线/没覆盖"）比读数更容易过期，因为它不看现场就能写出来。

## 63. 「欠读数」有两种，动手前先分清是"没测"还是"没实现"（批216 · C 档 · 主干 +38/−3）

- **本批起点**：批210 的 🟡 写着「`shutdown` 那一支的 `attempted_action=NULL` 仍未单独取读数」。
  动手前读码 ⇒ 🔴 **代码里根本没这一支**：`CommentAiService.shutdown()` 只有 `shutdown/awaitTermination/shutdownNow`，
  `grep -n "recordAnalysisFailure("` 全文件只命中 `queue_full` / `http_status` / `transport|task_error` 三处
  ⇒ 纸面 §5 与建表列注释里那枚 `shutdown` 一直是**空头**。⇒ 判别法：**"未取读数"要先问"有没有写代码去产生它"**（批215 的教训是同一族的另一面：形态断言要 grep）。
- **实现形状**：`shutdownNow()` 返回的是**被丢弃的 Runnable 清单**，裸 lambda 取不回 `comment_id`
  ⇒ 包一层非 static 内部类 `AnalyzeTask`（带 `commentId()`）；落账走**同一个旁账方法**（自带 try/catch，⛔ 不许打断停机序列），
  `attempted_action` 传 `null` 与 `queue_full` 同口径。⚠️ 正在跑那两枚是被打断的，走既有 `task_error` 分支——本批⛔没改它的归因。
- **前置配方**（IT 可复制的造法）：`queue-size=3` + 桩 mall-ai **睡在响应之前** 8 秒 + 升序提 7 条
  ⇒ `#1`=A、`#2#3#4`=队列（容量 3）、`#5`=B、`#6#7`=被拒；`awaitTermination(5s)` 必超时 ⇒ `shutdownNow()` 退回 `#2#3#4` ⇒ 落 `shutdown` 账。
  🔴 桩必须**先睡再回**：不睡则队列被抽干，`shutdownNow()` 拿到空清单，判据会**恒真地不红**（批210 同族）。
- **读数**：`CommentAiShutdownFailLogIT` **1/1 绿 / 49.81 s**（末枪两类同跑 01:18 min）；变异 **M12**（`submit` 退回裸 lambda）⇒
  红在本体那一格 `Expecting actual not to be empty`（`:167`，39.02 s）；变异 **M13**（标签改成 `shutdown_x`）⇒ 同样红（37.28 s）；
  还原 md5 `b29b9d9d…` 逐字 + 源 mtime `00:38:13` 晚于 class `00:37:09`（没跑残留变异体）；**门禁 399 零回退**（25.634 s，改了主干代码）。
- **IT 基线**：`baseline_it_combined` 仍 **252 真数**，**+2 推算 ⇒ 期望 254**；源码级那一式现读 = **57 / 192 / 5 = 254**（逐字对齐）。
  ⚠️ 两法之间还差一次**真合跑**（本批没合跑 ⇒ 🟡 留给下一枪；cutoff 记得从 `Finished at − Total time` 反推）。
- **顺带清了一行陈账**：`docs/database/schema-changes.md` 第 17 行还写着「代码侧四格仍未做 ⇒ 下一批」——
  那是批199 当时的事实，批200（DAO+接线）/ 批201（运维两口）/ 批210（`queue_full` 判据）/ 批216（`shutdown` 实现+判据）早已交付 ⇒ 就地更正。

## 64. 用户可见文案里的 DECIMAL scale：改在 builder，判据必须带「剥过头」阴性对照（批219 · A 档 · 门禁 399→403）

- **本批起点**：PC 仓批53/54 的真活体读数（真 gateway 8201 + 无头 Chrome 读 `innerText`）现证购物车促销句把 DECIMAL 的 scale 原样打进用户可见文本：
  `打折优惠：满2件，打8.00折`、`满减优惠：满500.00元，减50.00元`。🔴 **同一遍四格金额全绿**（小计与合计同 SQL 重算逐字相等）
  ⇒「值对、写法错」要把两件事分开，别把文案格式当金额缺陷报。
- **改点**：`OmsPromotionServiceImpl` 新增私有静态 `plainAmount()`（`stripTrailingZeros().toPlainString()`），满减两支 append 与
  打折 `discount.multiply(10)` 进句前过它。⚠️ **null 语义一字不改**（append 出 "null" 字面照旧）——剥零是显示层的事，⛔ 不顺手改失败面。
- **判据设计（本批最可复制的部分）**：新类 `PromotionMessageScaleTest` 四格 = 两支 builder ×（剥零格 + 「剥过头」阴性对照格）：
  `500.00/50.00 ⇒ 满500元，减50元`、`1000.50/12.34 ⇒ 满1000.5元，减12.34元`、`0.80 ⇒ 打8折`、`0.75 ⇒ 打7.5折`。
  🔴 阴性对照是**新维度**：只钉「尾零没了」的话，把有意义的位一起搞掉（如 `doubleValue()` 路线）也照样全绿。
- **变异**：M1（满减退回裸 append）⇒ 3 红（判据①② + 既有 `CartFullReductionAllocationTest` 那格），打折两格**不红**；
  M2（打折退回）⇒ 恰 2 红（③④）——两发红的集合互不重叠 ⇒ 归因不串。还原 MD5 `4c224db8…` 逐字。
- **读数**：门禁 **399 → 403**（+4 = 新类；逐模块 `32/0/126/37/198/0/10`，54.701 s）。
- ⚠️ **跨仓注记**：下游按**整句文案**比对的断言/探针要改成「剥尾零后比」（PC 仓 `b53-promo.cjs` 本就是这口径 + 单打一行读数，重跑应见该读数归 0）。
- ⚠️ **并发批注**：本批与另一会话的批218（活文档复核）并行 ⇒ 其日志追加②预先声明「门禁可能不再 399」；本批实跑坐实 **403**，
  且两枚被改文件 mtime 01:34/01:36 在批217 合跑窗口（~01:28 止）之后 ⇒ 两账互不污染。

## 65. 空值语义的修复要顺手回答「现网有多少行是这样的」（批220 · C 档 · IT +4 推算 · 门禁 403 不回退）

- **本批起点**：PC 批73 活体成对读数（A 券 `start_time=NULL` ⇒ 领得到、结算可勾、券包三组**全不可见**；B 券有 start ⇒ 正常）——
  「同券两说」的根因在两条读口判定不一致：`getCouponList` 要 `NOW() > start_time`（NULL 永不成立），`getDetailList` 压根不判。
- **修法**：`AND (c.start_time IS NULL OR NOW() > c.start_time)`（照 PC 台账推荐；空 = 没设开始 = 视为已开始）。
  ⛔ 只动这一处：`end_time` 那半、`getDetailList`、已过期组一字未碰。
- **判据**：新 `MemberCouponListSqlIT`（真 MySQL + 真映射 + 真服务，走 `GuardSqlTestConfig` 最小上下文）**4/4 绿**：
  ①空开始可见（本体）②正常券阳性对照 ③未来开始被挡 + **改回过去必须重新出现**（反向对照）④已结束券与**他人券**不进列表。
  变异摘容忍 ⇒ 恰红①（22.32 s）；还原 MD5 `6d8b6eba…` 逐字。
- 🔴 **每条「空值拦路」的修复都该配一条现网计数**：修前先跑
  `SELECT SUM(start_time IS NULL), SUM(start_time IS NOT NULL) FROM sms_coupon` ⇒ **0 / 6**（阳性对照在 ⇒ 这个 0 不是 WHERE 写错得的）。
  结论：**今天不构成活体事故**（批73 是夹具复现）、**但路径可达** ⇒ 修的是「可达的坑」，不是「正在发生的洞」——两种话要分开写。
- **读数**：IT 4/4（29.70 s）；门禁 **403 不回退**（27.361 s，只动 XML 资源 + 新 IT）；`baseline_it_combined` **254 真数 + 4 推算 ⇒ 期望 258**（下一枪合跑结真数）。

## 66. 「补晋升」类逻辑的三条口径：只升不降 / 旁路不许抛 / 没动可断言（批221 · A+C 档 · 门禁 403→408）

- **本批起点**：PC 批64 顺出的 P-39 —— `member_level_id` 只在注册写一次（`UmsMemberServiceImpl:205`），全仓零晋升逻辑
  ⇒「成长值一路涨、等级永远普通会员」，与到顶后的「已是最高等级」**同屏矛盾**（触发值 `growth=34292`）。
- **挂点选择**：`addIntegrationAndGrowth` 是成长值**唯一入口**（支付入账 `OmsPortalOrderServiceImpl:404` 与评价入账
  `rewardGrowthForComment` 都收敛到它）⇒ 晋升钩在它入账后、`delMember` 前（缓存失效覆盖两笔写，不漏）。
- **三条口径（可复制）**：① **只升不降** —— 种子/后台可能手工给高档而成长值没跟上，自动降档属行为变更，⛔ 不做；
  ② **空操作而非抛** —— 本方法在 `paySuccess` 副作用链上（与 P-23「旁路不许抛」同源），会员/等级读不到就 return；
  ③ **无更高档不写库** —— 省一次 update，也让「没动」可被断言（阴性格拿它当阳性对照用）。
- **判据两层**：单测 `MemberLevelPromotionTest` 5 条（桩**按 Example 里的真实条件**模拟 SQL：bound 传错就红；
  判据⑤再捕获 Example 钉 `growth_point <=` 与 `orderByClause` 逐字）+ 真库 `MemberLevelPromotionIT` 3 条（**真种子四档** 1/1000/5000/15000 驱动）。
- **变异**：M1（摘晋升调用）⇒ 恰红 3 格（单测①⑤+真库⑥）；M2（摘只升不降守卫）⇒ 恰红 2 格（单测③+真库⑧）；
  两发红集互不重叠；还原 MD5 `c4a77a0e…` 逐字。
- **读数**：单测 5/5（1.800 s）、IT 3/3（29.31 s）、门禁 **403 → 408**（portal 198→203）；`baseline_it_combined` **254 真数 +7 推算 ⇒ 期望 261**（批220 +4、本批 +3；类数 49→51）。
- ⚠️ 一个事故照实记：变异脚本 M2 锚点第一版按 `\r\n` 拼 ⇒ 本文件那几行实际是 **LF**，count=0 锚不上 ——
  锚点行尾按**实际字节**取，⛔ 别按「仓库里应该是什么」猜（与批199 时区坑、批155 工装自伤同族）。

## 67. 「零命中」不证明没实现：先核你 grep 的那个列名从哪来（批222 · A 档 · 门禁 408→412）

- **本批起点**：`plan/09` 第 11 行记「券与积分互斥：全仓 grep `integration_use_type` 零命中 ⇒ 既没实现也一次没测」。
  读码第一动作核真列名（回到 DDL）⇒ 表里根本没有 `integration_use_type`，真列是 **`coupon_status`**
  （注释「0->不可以同用；1->可以」、种子 `mall.sql:2706`=1），而实现**早在** `OmsPortalOrderServiceImpl:955`：
  `hasCoupon && couponStatus==0 → 0`。⇒ **「没实现」是臆造列名造出来的假账；「一次没测」属实**（判据确实本批才补）。
- **判据（四格全矩阵）**：`CouponIntegrationExclusionTest` = (couponStatus ∈ {0,1}) × (hasCoupon ∈ {true,false})：
  (0,带券)⇒0 / (1,带券)⇒10.00 / (0,不带券)⇒10.00 / (1,不带券)⇒10.00。两条「放行」格是「拒」格的**反恒真对照**
  —— 没有它们，条件写反（M2）或漏掉 `hasCoupon` 半（M1）都会全绿。
- **变异**：M1（摘 `hasCoupon &&`）⇒ 恰红③；M2（`equals(0)` 翻 `equals(1)`）⇒ 恰红①②；两发红集不重叠。
- **读数**：4/4（1.381 s）；门禁 **408 → 412**（portal 203→207）；还原 MD5 `4c0492cd…` 逐字。
- 🔴 **一般化**：grep「零命中」类反向结论**必须先证明搜的词对**——列名/表名要么从 `information_schema` 现读、
  要么从本仓 DDL 现抄；凭记忆拼一个「看起来该长这样」的名字，得到的零命中只证明你搜错了词
  （批159 的 `status` 列、批220 的第一版查询同族）。与「形态断言先 grep 再写」互为两面。

## 68. 「行为变更等点头」的项：点头后连口径一起改（批223 · A 档 · 门禁 412→417）

- **本批起点**：`plan/09` 第 10 行（批30 P2 登记、批150 复核仍开）——`/member/address/add` 不清旧默认，读取侧已确定化，
  属「行为变更等用户点头」。用户 01:2x blanket 授权后按「改 `add` 清旧默认」实施（⛔ 未选加唯一索引的 DDL 路线）。
- **修法**：`add`/`update` 共用 `clearOldDefault(memberId)` **唯一落点**；`add` 在**插入前**清（与 update 同序）；
  接口 `add` 补 `@Transactional`（update 早就有——clear+insert 必须原子，本批顺带对齐）。
  ⚠️ 两处判空口径**各自保持原样**：update 沿用 `==1`（没证据不动的旧形状），add 新代码用 null 安全比较。
- **判据 5 格**：①add 带默认 ⇒ 先清（record=0 + 条件钉 `member_id`/`default_status`）后插（**InOrder** 钉顺序）
  ②add 不带 ⇒ 一笔不清 ③add null ⇒ null 安全 ④update 仍清（重构回归）⑤update 不带 ⇒ 不清。
- **变异**：M1（禁 add 侧闸）⇒ 恰红①；M2（禁 update 侧闸）⇒ 恰红④；还原 MD5 `f7f81b2e…` 逐字。
- **读数**：5/5（1.589 s）；门禁 **412 → 417**（portal 207→212）；修前现网 `ums_member_receive_address` 15 行 / 多默认会员 **0**（对照在：总数查询回数）。
- 🔴 **一般化**：修「可达但未触发」的坑时，**存量脏数据清不清要单独写清**——本批口径 = **不清**（读写两侧已确定性化，
  动存量＝无证改用户可见状态）；「新写入不再产生」与「存量是否清理」是两笔账，别混成一句「已修」。


## 69. 「悬空行」类缺陷修在语义层：候选查询过滤一次，胜过 Java 逐处判空（批227 · C 档 · IT +3 推算 · 门禁 417 不回退）

- **本批起点**：PC 仓批79（16:34）活体炸出 P-41 —— 后台删券后，会员的 `sms_coupon_history` 留下悬空 `coupon_id`（无外键约束、删券口不清流水）⇒
  `POST /order/generateConfirmOrder` 整页 HTTP 500：`UmsMemberCouponServiceImpl.listCart:183` 对 LEFT JOIN 出的 null coupon 直接 `getCoupon().getUseType()`。
- **修法（单一落点）**：`SmsCouponHistoryDao.xml#getDetailList` 的 WHERE 加 `AND c.id IS NOT NULL` ——
  语义「券都没了，它就不是候选」，在**候选查询这一层**排除；⛔ 不在 Java 里逐处补空判（同一条语义抄两遍迟早漂）。
- **判据**：`DanglingCouponHistoryFilterIT` 3 条（真 MySQL + 真映射 + 真服务）：①悬空行不进 `getDetailList`（本体）
  ②在册券逐值读得回（阳性对照）③`listCart` 不再抛且好券进可用列表（**原崩溃形状的正面覆盖**）。
- **变异**：摘掉 `AND c.id IS NOT NULL` ⇒ **3 格全红**，其中判据③**原样复现生产 NPE 栈**（`Cannot invoke "SmsCoupon.getUseType()" because ... getCoupon() is null`）⇒ 承重坐实。
- 🔴 **活体 before/after（同探针号 1000040、两条悬空流水按用户令未清）**：修前 PC 批79 16:31 = `HTTP 500` 裸 Spring 体；
  修后本批 17:2x = **`HTTP 200 + code:200 + data`**（portal jar 17:02 重打、晚于 XML 修复；探针 `.qoder-tmp/b79-why.cjs` 自带起停，收尾 8201/8085=0、库存两轴逐字复原）。
- **读数**：IT 3/3（29.11 s）；门禁 **417 不回退**（42.823 s，只动 XML 资源 + 新 IT）；`baseline_it_combined` 261 真数 **+3 推算 ⇒ 期望 264**。
- ⚠️ 一条环境记实：`mvn -o -pl mall-portal package` 的最后一步 docker-maven-plugin 拉 `openjdk:17` 被镜像源 **403** 拒 ⇒ BUILD FAILURE，
  但 **fat jar 在此之前已完整生成**（`BOOT-INF/classes/dao/SmsCouponHistoryDao.xml` 17:01 在包内、`java -jar` 跑通复核正是它）⇒ 如实记，⛔ 不把"镜像没打成"混成代码问题。
- 🟡 **同族半格复核（本批顺手，17:5x 降级自己前半句）**：`getCouponList`（券包读口）对悬空行 —— **券包三组（`useStatus` 0/1/2）都到不了它**：
  组 0/1 要 `c.end_time > NOW()`、组 2 要 `NOW() > c.end_time`，悬空行两列皆 NULL ⇒ NULL 比较为假、行被滤掉 ⇒ 「全空字段的券」在这三组**不会出现**。
  ⚠️ 唯一可达路径 = **不带 `useStatus` 的裸调用**（XML 里两个 `<if>` 全不生效 ⇒ 无条件返回、含悬空行）；两个前端都带参（PC 券包固定传 0/1/2）⇒ 实际不触发。
  要不要给裸调用也兜一层，登记给券包线评估。


## 70. 三模块 IT 合跑真数校准（批236 续推：269「推算」→ **269 真数**；墙钟 47:15 是新的成本口径）

承 §6.5「合跑每 3~4 批取一次真数，别让它回到推算状态」—— 批234 建 `CouponDeleteHistoryInvalidationIT`（+4）之后
`baseline_it_combined` 一直是 **269 推算**（批235、批236 主批都照引没打枪）。本枪动机有两条：坐实条数，
以及**证「批236 给 portal/admin/search 三枚 pom 各加了一枚 `jasypt-spring-boot-starter:3.0.5`」没有减断言**
（这条是 AGENTS §8 那条「改过 mbg/common 却没 install ⇒ 不带 -am 的命令命中旧工件」同族的另一面：加依赖也要真跑一遍才算数）。

- **命令**：照 `AGENTS.md` §5 三模块合跑那条（`-Dtest=*IT` + `-Dtest.excludedGroups=` + 限内存 argLine 全带），
  零服务档（C 档：只起 Docker 引擎，中间件由 Testcontainers 自起自收），日志 `.qoder-tmp/b236/it-combined-run6.log`。
- **两法交叉相等**：
  - 法一（reactor 逐模块 `Results:` 汇总行）= **mall-admin 62 / mall-search 5 / mall-portal 202 ⇒ 269**；
  - 法二（三模块 `target/surefire-reports/TEST-*IT.xml` 逐类 `tests=` 求和，**带 mtime cutoff**）= **53 枚类 ⇒ 269**；
    cutoff 挡掉的旧报告 = **0 个**（这一格必须现证，否则会把上一枪的报告串进来，AGENTS §5 那条注就是这个教训）；
  - `Failures=0 Errors=0 Skipped=0`（两法都是），`BUILD SUCCESS`，**`Total time: 47:15`**。
- 🔴 **成本口径翻面**：AGENTS §3 C 档与本文件此前记的是「~30 分钟」。本枪现证 **47:15** ——
  与类数同向增长（上一枪真数是批155 的 222 条 / 39 枚类，现在是 **269 条 / 53 枚类** ⇒ 类数 +36%，墙钟 +47%）。
  ⇒ 排批次时按 **45~50 分钟机时**记，别再按 30 分钟排；瓶颈仍是 admin 那几枚类各等 ≈183 s 的 fork 收尾。
- **分母自证**（本文件 §45 那条口径）：源码侧 `find -name "*IT.java"` 的类数与报告逐类对齐 = 53，
  「源码有报告无」= 0（解析工装 `.qoder-tmp/b236/parse-it.py`，两法同一条命令里出）。
- 顺带收掉的两格（同属本批 T-46 判据面，读数记在 `logs/2026-10-08-批236-T46dev演练收尾.md` 的「续推」段）：
  ① admin 在**发布之后起的实例**上补齐 ENC 功能面（登录 200 / token 183 字符 / 带 token `/admin/info` 200 含 24 个菜单 /
  篡改 401 / `/internal/help/faq` 三向 401-200-401 / MinIO 写-读-删-反读 200-200-200-404）；
  ② `mall-ai` 第四把 `ticket.secret` 的环境变量活体（带 ⇒ `ticketSecretSet=Y`，摘 ⇒ 服务照常起且 `N`）。

## 71. 批239 新增 IT 类 `CommentReadAndOrderSearchIT`（+6 条 / 类数 53→54，合跑数按推算记）

- **本批只跑单类**（C 档，命令照 `AGENTS.md` §5 单类模板 + 限内存 argLine 全带），**两枪都 6/6**：
  `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`（39.10 s，`.qoder-tmp/b239/it-b239-final.log`）与
  变异枪之后再打干净那一枪（41.18 s，`Total time 44.672 s`，`.qoder-tmp/b239/it-b239-post-mutation.log`）；
  报告在盘（`mall-portal/target/surefire-reports/TEST-com.dev.mall.portal.it.CommentReadAndOrderSearchIT.xml`，`tests="6" errors="0" skipped="0" failures="0"`，mtime 04:35:43）。
  🔴 **第二枪不是重复劳动**：变异跑完后磁盘上那份 XML 是**变异体**的报告（`failures="1"`，mtime 04:32:01）——
  跑过变异就要再打一次干净枪，否则「证据落盘」落到盘上是错的证据（AGENTS §6.3 的那一格）。
- ⚠️ **`baseline_it_combined` 由 269 真数 → 275 推算**（+6；🔴 **类数 53 → 54** —— 新建类，下一枪对分母时要按 54 枚类核，别只加条数）。下一枪真数什么时候打：等再攒 3~4 批 IT 增量。
- **门禁不受影响**：新类带 `@Tag("integration")` ⇒ 不进默认门禁档。同批门禁复跑 **424 / 24.153 s**（逐模块 32/0/126/37/219/0/10，`BUILD SUCCESS`，`.qoder-tmp/b239/gate-final.log`）。
- 🔴 **三发变异各有牙**（`AGENTS.md` §6.2；下刀脚本 `.qoder-tmp/b239/mutation-run.py`，逐刀记 md5、跑完**逐字节还原**并复核），日志 `.qoder-tmp/b239/mutation-final.log`：
  M1 摘掉 `keyword` 的 LIKE 通配符转义 ⇒ `Failures=1`；M2 摘掉待评价的 `NOT EXISTS` ⇒ `Failures=2`；M3 摘掉「我的评价」的 `member_id` 过滤 ⇒ `Failures=1`。
  ⚠️ **一格口径要说准**：工装的"红在哪个方法"正则失效 ⇒ **M1/M2 只落条数、方法名是推断**；M3 现证红在 `myListIncludesUnapprovedWhilePublicListDoesNot`
  （`[B 的「我的评价」里不许有 A 的行] expected: 0 but was: 2`）。"有牙"这个结论靠条数成立，不靠方法名。
  读数与那条推断 `logs/2026-10-08-批239-P42纯读口三件.md` §四 2。

## 72. mall-ai 第三条基线 493 → **522**：合成语料生成器与分级检索指标（批251 · A 档零服务）

**为什么进这份文档**：`baseline_mallai_pytest` 是三条基线里唯一一条不落在 Java 门禁/IT 上的，而本批 +29 条全部长在"评测底座"上（不属于任何被测服务）⇒ 口径要在这里交代清楚，别让它漂成"数字涨了但没人知道为什么"。

- 命令不变：`cd mall-ai && .venv\Scripts\python.exe -m pytest -q` ⇒ **522 passed / 8.72 s**（批250 的 493 + 29）。
- **+18 = `tests/test_corpus_gen.py`**（合成语料生成器）：确定性（同 seed 逐字节相同）**与它的阳性对照**（换 seed 必须变 —— 否则"确定性"只证明了生成器恒返回同一份）、id 唯一且落在专用段位内、标题唯一、**类目名必须是真种子的子集**（现场读 `document/sql/mall.sql` 的 `pms_product_category` 比对）、下架与已删文档必须真存在（否则"kNN 会召回下架品"那条判据恒真）、标注 id 不许悬空、标注里的 id **一律 str**（批211 的 int/str 同族坑）、`price` 类必须带**超预算阳性对照**、`typo` 类必须真改了字且不改词长、`crosslingual` 类必须含 ASCII（专测 `cjk_bigrams` 对纯 ASCII 回空集那个已知边界，`app/tools/faq_tools.py:30`）、九类齐全、集合型标注封顶、SQL 双守卫与单引号转义。
- **+11 = `tests/test_retrieval_metrics_graded.py`**（`evals/retrieval_metrics.py` 新增四函数）：nDCG **对顺序有牙**（同一批文档只换顺序，recall 读不出差别而 nDCG 必须能 —— 这条是 nDCG 存在的全部理由）、无标注回 `0.0` ⛔ 不假装满分、`noanswer_score` 量的是**克制**（方向与 recall 相反，⛔ 不许并进去互相抵消）、`evaluate_graded` 归一 int/str、切片聚合不许退化成总体聚合（exact 全对 + noanswer 全错时总体 recall 被拉平、看不出哪一类坏了）、切片顺序按首次出现稳定。
- 🔴 **既有那四个函数（`recall_at_k` / `mrr` / `evaluate_case` / `aggregate`）一字未动**：它们的读数已进过 `evals/retrieval_report.json` 与批208 的判据，改形状会让旧读数不可比。
- **一条口径更正随批入账**：1 万条语料上**不封顶**时平均 relevant = **39.7** 条 ⇒ `recall@10` 的**结构性上限只有 0.25**（分母是相关文档总数，`recall_at_k` 的 docstring 早已写明这是口径不是 bug）⇒ 跨配置 A/B 会读不出差别。生成器因此按销量降序封顶 `MAX_RELEVANT_PER_QUERY = 8`（封顶后平均 **5.54**、最大 12）。⛔ 这不是"调数据凑指标"，是把分母压到与 k 同量级；反过来做（放宽 k 去迁就分母）会把召回深度的问题藏起来。

## 165. 运维读面返回体快照（2026-12-14，F-P3-FIX-3b）

`OpsResponseSnapshotTest`（mall-admin，不连库）用固定夹具抓八个读面的完整返回体：可观测 trace 瀑布、总览 dashboard、事件详情、诊断详情、事件列表、事件证据、事件审计轨迹、诊断 agents。快照文件在 `mall-admin/src/test/resources/ops-snapshots/`；对象键按字典序，名字以 `_at` / `_time` 结尾且非 null 的值统一写成 `<time>`（null 与有值的差异仍会被抓到）。

更新快照（先确认字段变化是有意的）：

```bash
OPS_SNAPSHOT_UPDATE=1 mvn -o -pl mall-admin test -Dtest=OpsResponseSnapshotTest
```

边界：F-P3 拆分已经完成，没有"拆前"基线；快照锁的是当前形状，防未来回归。覆盖 8 个代表端点，不是全部读口；键排序后不校验插入顺序。读数：门禁 **893**（882 + 6 条事务运行时 + 4 条快照 + 1 条预检 = 893）。

## 73. mall-ai 第三条基线 522 → **541**：基准索引接缝与灌载器（批253a · 假传输 + 真 ollama 两侧验）

- 命令不变：`cd mall-ai && .venv\Scripts\python.exe -m pytest -q` ⇒ **541 passed / 8.30 s**。
- **+19 = `tests/test_bench_load.py`**，三条变异位值得单列（其余是形状与对账）：
  1. **四枚生产索引逐条点名拒收**（`ai_product_vector` / `ai_faq_vector` / `ai_comment_vector` / `pms`）——
     摘掉 `guard_index()`，`--recreate` 就会去删线上 RAG 面；并判「拒收之前一个请求都没发出」。
  2. **overrides 只作用商品面**：`index_overrides={"product": ...}` 之后 faq/comment 仍必须是生产索引名
     （⛔ 一把梭换掉三面会把评测器自己骗了）。
  3. **不传 overrides 时三面索引名逐字等于 `FACES`** —— 这条是上面两条的阳性对照：
     没有它，"接缝没生效"和"生产行为没变"读出来是一样的。
- 其余判据：`vector_doc` 字段面 ⊆ `MAPPING`（多写一个键就会被 ES 动态映射成新字段 ⇒ 基准索引比生产"更好"，
  A/B 失去意义）；下架文档的 `publish_status` **照原值落**（硬编 1/0 就没东西可召）；NDJSON 结尾必须带换行、
  中文不转义、`_id=product_id` 幂等；批量嵌入的**条数**与**维度**双重 fail-loud（少一条 = 向量与文档错位，
  而错位是静默的）；`_bulk` 的 `errors=true` 必须把条目原因抛出来；`ensure_index` 没给 `--recreate` 不许重建；
  重建时必须用生产那份 MAPPING；切块 `[5,3]`；对账不足时 `countMatches=false`。
- 🔴 有一格 **mock 测不出来，另用真 ollama 验**：假传输恒回 `[0.0]*1024`，若批量接口把 N 条压成同一条向量，
  mock 照样绿 ⇒ 现场自检送 5 条真语料文本，回来 5 条、全 1024 维、第 0/1 条不相同（点积 0.6721）。
  工装在 `.qoder-tmp/b253a/live_embed_check.py`（不入库），读数在 `logs/2026-10-09-批253a-*.md`。
- 本批**未发一次 ES 请求**（隧道被安全组挡：出口 IP 不在 22 端口白名单），所以灌索引那一步是 🟡，
  恢复路径与预期读数写在日志三分法里。
## 74. mall-ai 第三条基线 541 → **558**：会员级请求闸（批255 · A 档零服务）

**取法**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` → **558 passed / 8.49 s**（本线口径：提交内可复现的数。⚠️ 同轮最后一次全量复跑 = **566** = 541 + 17（本批）+ **8（另一会话未提交的 `tests/test_bench_eval.py`）** —— `testpaths=tests` 会把整棵 `tests/` 一起收，所以 566 是整树现值、558 才是本批归属，两个数都记、不互相冒充（归属逐数交叉见 `logs/2026-10-10-批253b-*.md` §四）。零服务、零容器、零 LLM 花费；门禁 `mvn -o test` 与 IT 合跑本批**未复跑**，零 Java 改动 ⇒ 照引 424 / 279）。

**增量 17 条全部来自 `mall-ai/tests/test_rate_limit.py`**（一条文件一个归属，§6 第 5 条口径）：

| 档 | 判据 | 钉的是哪一格 |
|---|---|---|
| 单元 | `test_limiter_counts_within_window_then_rejects` / `..._retry_after_is_always_positive` | 窗口内计数、拒绝时把 `count` 带出去、`Retry-After` 恒 >0 |
| 单元 | `test_zero_means_off_and_creates_no_bucket` | 「配 0 = 关闭」且关闭时**一个桶都不建**（未验身份洪峰不许能填满 Map） |
| 单元 | `test_window_rolls_and_quota_comes_back` | 惰性滚窗（注入 clock +61 s，无 timer、无常驻任务） |
| 单元 | `test_buckets_are_per_member_not_one_global` | 会员 1 打满不连坐会员 2；运营票（负号段）自成一体 |
| 单元 | `test_lru_bound_drops_oldest_bucket` | `max_tracked` 是真边界，丢的是最久没来的那个 |
| 单元 | `test_decision_is_frozen_and_machine_readable` | `Decision` 冻结 + `reason` 可机读 |
| 端点 | `test_chat_stream_returns_real_429_with_42901_and_retry_after` | 🔴 **真 429**（D18：⛔ 不包成 200 + code）+ 码 42901 + `Retry-After` + `X-Trace-Id` |
| 端点 | `test_limited_turn_costs_zero_llm_calls` | 🔴 **红的那一发一次模型都不调、成本账不涨**（同 L2「闸在发请求之前决断」） |
| 端点 | `test_within_limit_frame_shape_is_unchanged` | 阳性对照：限额内仍是 `delta×N + done` 那套帧序（前两条不是恒真分支） |
| 端点 | `test_bucket_keys_on_member_across_two_different_tickets` | 🔴 桶键 = `member_id`：同会员换一张**新 sessionId** 的票仍被限（钉 `AiTicketService.java:74` 每次发票换 UUID 这条一手事实） |
| 端点 | `test_rejected_ticket_and_scope_denied_do_not_consume_quota` | 闸在票门与 scope 门**之后**：10 发坏票不建桶、1 发 403 不耗配额，随后真请求仍 200 |
| 端点 | `test_insight_shares_the_member_bucket` | 对话口与洞察口**共用一桶**（分端点限会被"换个口打"绕开） |
| 配置 | `test_rate_limited_code_does_not_borrow_existing_codes` | 42901 与 40101/40301/40000 不撞号 |
| 配置 | `test_limiter_defaults_when_keys_absent` / `..._come_from_the_data_id` | 缺省 20/60（⛔ 不是 0）+ 配了必须读到（阳性对照，防"恒回默认值"） |
| 配置 | `test_fingerprint_reports_config_not_runtime_counters` | `/health` 只报配置形状读数，运行计数不许进 |

**四发变异（§6 第 2 条）逐发有牙、逐字节还原**（工装 `.qoder-tmp/w1-mutation-round.py`，跑完自动还原并断言逐字相等）：
M1 摘对话口闸 ⇒ **4 红**；M3 桶键换成 session 派生值 ⇒ **2 红**（正是那两条会话键判据）；
M5 `armed` 恒真（0 变拦光）⇒ **1 红**；M9 把 429 包成 200 + code ⇒ **4 红**。

⚠️ **两条测试自己的缺陷先在本批被抓出来并修掉**（不修就是一条恒真判据 + 一条误红）：
① 计数版 `stream_text` 原先 patch 在 `build_app()` **之前** ⇒ 被夹具的 `install_llm` 覆盖，
   `calls` 恒空 ⇒ `assert calls == []` **恒真**（摘掉守卫照样绿，正是 §6.2 那种）；现改为夹具之后 patch，
   并加一条 `assert calls == [1]` 先证 patch 真生效；
② `before` 取在放行轮之前 ⇒ 把正常记账读成"没花钱"；现取在放行轮之后。

## 75. mall-ai 第三条基线 566 → **578**：checkpoint 保留期（批256 · A 档零服务）

**取法**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` → **578 passed / 8.89 s**
（= 541 批253a 基线 + 17 批255 + 8 批253b【另一会话】+ **12 本批**；本批之后同会话再复跑读到 586，
那 +8 是另一会话的 `test_checkpoint_resume.py`，⛔ 不算本批归属）。零服务、零容器、零 LLM 花费、零 DDL；
`mvn -o test` 与 IT 未复跑（零 Java 改动 ⇒ 照引 424 / 279）。

**增量 12 条全部来自 `mall-ai/tests/test_checkpoint_retention.py`**（真 SQLite 临时文件，不是假对象）：

| 判据 | 钉的是哪一格 | 对应变异 |
|---|---|---|
| `test_purge_deletes_expired_thread_from_both_tables` | 45 天前的 thread 被整体删，且 `checkpoints` **和** `writes` 两张都查不到（先塞一行 `writes` 才让"两张一起清"这半格不恒真） | MR1 摘 `adelete_thread` ⇒ 红 |
| `test_thread_exactly_at_boundary_is_kept` | 29 天 23 小时 ⇒ 留（阳性对照，⛔ 边界"删掉也算对"） | — |
| `test_unparsable_ts_never_deletes_but_is_visible` | ts 读不出 ⇒ **不删**且进 `undated` 读数 | MR2 照删 ⇒ 红 |
| `test_zero_days_is_off_and_touches_nothing` | `0 = 关闭`（不是"全都过期"）且 `armed` 为假 | MR4 ⇒ 红 |
| `test_interval_gate_runs_once_per_window` | 未到间隔 `not-due`、过了才真扫（注入 clock） | MR3 ⇒ 红 |
| `test_missing_saver_skips_loudly` | 没装配 saver ⇒ `no-saver`，⛔ 不 AttributeError 也不假装 ran | — |
| `test_report_shape_is_frozen` | `PurgeReport` 冻结 + `ran` 位 | — |
| `test_chat_stream_finally_runs_the_gate` | 🔴 接线判据：真走一轮流证 `finally` 那一句还在（删掉它配置面照样全绿） | MR5 ⇒ 红 |
| `test_sweep_only_touches_the_snapshot_file` | 保留期只碰快照：`retention.py` 里不许出现 `java_client`/`httpx`/`preference`（⛔ 不许顺手清 `ums_member_ai_preference`）；阳性对照 = `main.py` 里确实有 `java_client` | MR6 ⇒ 红 |
| `test_retention_defaults_when_keys_absent` | 缺省 30 / 86400 | — |
| `test_retention_values_come_from_the_data_id` | 配了必须读到（阳性对照，防"恒回默认值"） | — |
| `test_fingerprint_reports_retention_shape_not_counters` | `/health` 只报配置形状，运行计数不许进 | — |

**六发变异逐发只红自己那一条**（工装 `mall-ai/.qoder-tmp/w2-mutation-round.py`，每发跑完按字节还原并断言相等；
锚点唯一性断言当场拦下过一刀 —— `if stamp is None:` 那种短锚点在两个端点同形时会 `count==2`）：
MR1 摘真删 ⇒ 1 红；MR2 解析失败照删 ⇒ 1 红；MR3 摘间隔门 ⇒ 1 红；MR4 把 0 当拦光 ⇒ 1 红；
MR5 删 `finally` 那一句 ⇒ 1 红；MR6 让 sweep 碰 java_client ⇒ 1 红。

⚠️ 三条**前置一手事实**决定了实现形状（探针 `.qoder-tmp/w2-probe-schema.py`，别照猜改判据）：
这版 `langgraph-checkpoint-sqlite 3.1.1` 只有 `checkpoints` + `writes` **两张**表（没有 blobs 表）；
`checkpoint` 列是 **msgpack 二进制**（首字节 `\x87`），`json_extract(...,'$.ts')` 三条 SQL 全 `FAIL malformed JSON`
⇒ 取时间戳必须走 `aget_tuple()`；`aput` 在 3.1.1 是**四参**（缺 `new_versions` 当场 `TypeError`）。

## 76. mall-ai 基线 578 → **584**：可疑评价面（批257 · A 档零服务；同轮 mall-portal 门禁 210 条）

**取法**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` → **584 passed / 9.00 s**（= 578 批256 基线 + **6 本批**）。
Java 侧 `mvn -o test -pl mall-portal` → **Tests run: 210, Failures: 0, Errors: 0 / BUILD SUCCESS / 26.368 s**。

**增量 6 条全部在 `mall-ai/tests/test_comment_analysis.py`**（可疑面 = A5 那一次调用的第三个产出字段）：

| 判据 | 钉的是哪一格 | 变异 |
|---|---|---|
| `test_suspicion_in_whitelist_passes_through` | 面内值原样带出 | — |
| `test_suspicion_outside_face_becomes_none_not_normal` | 🔴 模型造出面外值（shua-dan）⇒ 收敛成 None（没判定），⛔ 不许回落 normal | MW1 回落 ⇒ 3 红 |
| `test_missing_suspicion_is_none_while_analysis_still_succeeds` | 老形状（不带这一项）整条分析不许打死，且 suspicion is None | MW2 缺字段写 normal ⇒ 2 红 |
| `test_suspicion_is_case_and_space_normalized` | 大小写/空格归一后再面内校验 | — |
| `test_prompt_lists_every_suspicion_value_and_forbids_the_conclusion` | 取值面必须写在 **prompt 约束行那一段**（六值逐个断），且「不要下「这是刷单」那种结论」在 | MW3 摘约束行 ⇒ 1 红 |
| `test_endpoint_returns_suspicion_and_keeps_null_honest` | 端点两档：带值得回来、没带必须回 null（这一格是 Java 那条 UPDATE 的上游） | MW1/MW2 各红一次 |

**IT 面（🟡 未跑，Docker 引擎未起）**：`document/sql/upgrade-comment-suspicion.sql` 已挂进 portal
`MallMysqlContainer.SCHEMA_SCRIPTS` 与 admin `AdminItMiddleware.SCHEMA_SCRIPTS`（只加列、不建表 ⇒ 两边
`EXPECTED_TABLES` 现值 81 / 83 **不变**）。恢复后第一条命令：起引擎后
`mvn -o -pl mall-portal test "-Dtest=CommentAiFailLogReplayIT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=<§5 那条>"`
—— 那枚 IT 里有一条 UPDATE 的字面 SQL，能直接证「夹具库跑不跑得通第七列」。

⚠️ 三条当场抓到并修掉的自身缺陷（详见 D87 末段）：散点式 prompt 断言 + 六个值写两处 ⇒ 变异摘不掉（两个真相）；
变更单 §3.2 期望 7 而名单 6 枚（漏列新列自己）；Jackson 方法名 `isText()` 不存在（实名 `isTextual()`）。

## 77. mall-ai 基线 584 → **594**：续答通道与改道封顶（批258 · A 档零服务）

**取法**：`cd mall-ai && .venv/Scripts/python.exe -m pytest -q` → **594 passed / 9.59 s**（= 584 批257 基线 + **10 本批**）。
零服务、零容器、零 LLM 花费、零 DDL；`mvn -o test` 与 IT 本批未复跑（零 Java 改动 ⇒ 照引 424 / 279）。

**增量 10 条 = 新建 `mall-ai/tests/test_resume_channel.py`**：

| 档 | 判据 | 钉的是哪一格 | 变异 |
|---|---|---|---|
| 单元 | `test_hop_count_stays_zero_when_the_answer_stays_on_topic` | 光秃秃的槽位答案**不是**改道（不许乱加计数） | HR3 ⇒ 红 |
| 单元 | `test_hop_count_increments_on_reroute_and_saturates` | 真改道 +1、饱和在 `MAX_HOP`（不封顶就无穷涨也停不下来） | HR3 ⇒ 红 |
| 单元 | `test_route_holds_the_pending_topic_once_hops_are_used_up` | 到顶 ⇒ 先把挂着话题收掉，不再跟着新意图跳 | HR4 ⇒ 红 |
| 单元 | `test_route_still_follows_the_intent_below_the_cap` | 🔴 上一条的阳性对照：没到顶必须照常转场；没挂话题时帽子完全不适用（刹车不许变成永久路障） | HR4 ⇒ 不红则对照无效 |
| 单元 | `test_operator_guard_still_wins_over_the_hop_cap` | 两条例外叠加时的**顺序**：运营票那道安全边界排在封顶前 | — |
| 端点 | `test_resume_fills_slots_that_free_text_alone_cannot` | 主判据：带 resume 的这一轮填满槽位不再追问 | HR2/HR5/HR6 ⇒ 红 |
| 端点 | `test_resume_without_a_checkpoint_does_not_degrade_the_turn` | 🔴 探针③ 那一抛：没 checkpointer 时不许被兜成降级轮 | HR1 ⇒ 红 |
| 端点 | `test_resume_is_ignored_when_the_thread_is_not_asking` | 先探再投：没停在追问就忽略 + 一行可账 WARNING | HR1 ⇒ 红 |
| 端点 | `test_resume_value_never_reaches_the_snapshot` | 🔴 红线：值进快照即失败（且带"同一轮 content 确实在 blob 里"的阳性对照，SQLite 开 WAL ⇒ 只读主文件会假绿） | HR5 ⇒ 红 |
| 端点 | `test_body_content_is_still_the_only_free_text_the_classifier_sees` | 两通道并存：老通道（pending + 规则表）不许回归 | — |

**六发变异逐发有牙**（工装 `mall-ai/.qoder-tmp/w258-mutation-round.py`，逐字节还原并断言相等）：
HR1 摘探测 ⇒ 2 红；HR2 不装 sink ⇒ 2 红；HR3 不写回 hop_count ⇒ 3 红；HR4 摘封顶 ⇒ 2 红；
HR5 载体换回 `configurable` 顶层 ⇒ 2 红（**含那条抓快照泄漏的**）；HR6 不合并续答值 ⇒ 2 红。

⚠️ 本批修掉两条测具自身缺陷（不修就是恒真与误判）：主判据第一版**没装 checkpointer** 因而第二轮压根进不到
导购节点，"没再追问"是假绿；以及 `test_resume_value_never_reaches_the_snapshot` 被写成**同名两份**
（Python 后定义盖掉前面的，我改的是一直没跑的那份）⇒ 现在跑前数定义数、跑后数变异红数。

## 78. mall-ai 基线 594 → **606**、门禁 424 → **434**：回复建议三跳（批259 · A 档零服务 + 前端仓交叉）

**取法与读数**：
- `cd mall-ai && .venv/Scripts/python.exe -m pytest -q` → **606 passed / 10.02 s**（= 594 批258 基线 + **12 本批** = 新建 `tests/test_reply_suggestion.py`）。
- `mvn -o test`（全仓）→ **BUILD SUCCESS / 58.58 s**，逐模块 `common 32 / mbg 0 / admin **130** / search 37 / portal **225** / gateway 10` = **434**。
  🔴 增量拆两笔且**都属本批**：424 → 427（portal 新建 `CommentAiSuggestionTest` 3 条，本轮早先复跑现证）→ **434**
  （同一批内再 +7 = 该类 3→6、admin 新建 `AdminCommentAiReplySuggestionTest` 4 条）。⛔ 别把 427 当上一批的数。
- IT 档未跑（Docker 引擎未起）⇒ 照引 **279**（批245）。本批改了 `CommentAiService` 主代码，
  🟡 **恢复后第一条命令** = §5 那条三模块合跑（带限内存 argLine）。
- 前端仓（跨仓，本机同用户另一枚工作树 `E:/java-agent/mall-admin-web`）：`npm run type-check` **零错**、
  `npx vitest run` **26 files / 198 tests 全绿**（`tests/unit/commentAi.spec.ts` 11 → **15**）、
  `npx eslint` 四个改动文件 **0 报错**。

**为什么三跳每一跳都要有自己的判据**：这一格的风险不是「文本好不好」，而是**失败时会不会谎报成功**。
每一跳都各有一处「可以偷懒把失败说成成功」的位，所以判据按跳分档：

| 跳 | 判据 | 钉的是哪一格 | 变异 |
|---|---|---|---|
| mall-ai | `test_forbidden_promise_blocks_and_reports_the_word` | 禁词命中 ⇒ 整条判不可用，且 reason 带出**那个词** | HG1 ⇒ 1 红 |
| mall-ai | `test_invented_number_is_rejected_and_named` / `test_number_taken_from_the_input_is_allowed` | 数字可核（拒 + 放行两档成对，⛔ 只断拒会把「全拒」也判通过） | HG2 ⇒ 1 红 |
| mall-ai | `test_overlong_and_undersized_drafts_are_rejected` | 长度带（超长 = 模型在自由发挥） | — |
| mall-ai | `test_fenced_json_still_parses_but_garbage_does_not` | 围栏 JSON 收、垃圾不收（`no-json` / `unbalanced-json`） | — |
| mall-ai | `test_empty_content_never_spends_a_generation` | 🔴 正文空 ⇒ **一次 `stream_text` 都不许调**（记账在调用之后，抽不到就露出来） | — |
| mall-ai | `test_model_failure_becomes_unavailable_not_a_placeholder` | 失败收敛成不可用，⛔ 不返回占位客气话 | — |
| mall-ai | `test_usage_is_recorded_under_its_own_capability` | 成本进 `reply_suggestion` 这一档（不注册就永远不在账上） | HG3 ⇒ 1 红 |
| mall-ai | `test_endpoint_requires_internal_token` / `test_endpoint_returns_text_only_and_marks_failure_honestly` / `test_endpoint_rejects_oversized_content_by_contract` | 端点面：真 401、只回文本、`ok=false` 时 `suggestedReply` 必为空 | — |
| portal | `disabledWhenNotConfigured` / `nothingToDraftNeverSpendsAGeneration` | 没配 base-url / 没正文 ⇒ 直接 reason，`verifyNoInteractions(dao)` 或早退（⛔ 先把请求发出去再等失败） | — |
| portal | `transportFailureYieldsEmptyText` | 通道断 ⇒ text 为空 + reason 是异常类名（可对账） | — |
| portal | `rejectedDraftIsStrippedToEmptyText` / `blankTextUnderOkTrueIsStillRejected` | 🔴 **响应映射那一格**（原四条全走早退分支，一格都没覆盖）：对面 `ok=false` 却带半截文本 ⇒ 丢掉；`ok=true` 却空白 ⇒ 收成 `blank-draft` | HG4 ⇒ **2 红** |
| portal | `acceptedDraftPassesThroughVerbatim` | 上一条的阳性对照 + 内部凭据真的带上（桩口现读请求头） | HG4 ⇒ 不红则对照无效 |
| admin | `noResponseNeverBecomesSuccess` / `nullDataIsTreatedAsNoResponse` | 转调拿不到 ⇒ `ok=false + no-response`，⛔ 不回 `ok=true` 空壳；没有草稿就不许出现 `suggestedReply` 键 | HG5 ⇒ 2 红 |
| admin | `acceptedDraftPassesThroughVerbatim` / `rejectionReasonSurvivesTheHop` | 成功逐字透传（守卫不许把草稿也吃掉）+ reason 穿过这一跳不变 | — |
| admin | `AdminCommentAiProxyGuardTest`（同批改口径 2 → 3 枚写口） | 🔴 新增写口**没把守卫判据放宽**：三道写口逐条循环断言，且代理口仍不得落进 `/internal/**` | — |
| 前端 | `commentAi.spec.ts` 新增 4 条 | `aiSuspicionText`：六个码有中文、**null ⇒ 未判定**、陌生码原样显示、内联变异体（兜底写「正常」）与真实现不同值 | HG6 ⇒ 2 红 |

**六发变异逐发有牙**（工装 `.qoder-tmp/w4-mutate.py`：每条落地后校验哨兵**只出现一次**、Python 先 `ast.parse`，
跑完按哨兵反替换恢复并比对 sha256，六条 `restore=ok`）：HG1 摘禁词表 ⇒ 1 红；HG2 摘数字可核 ⇒ 1 红；
HG3 摘记账 ⇒ 1 红；HG4 portal 映射换成「照对面 `ok` 透传」⇒ 2 红；HG5 后台空壳 `ok=false` 改 `true` ⇒ 2 红；
HG6 前端兜底「未判定」改「正常」⇒ 2 红。

⚠️ 本轮抓到**工装自己的两个缺陷**（不修就是假读数）：
① 变异体一开始写成「删掉整段」（替换成空串）⇒ 恢复那步 `bytes.replace(b"", old)` 会把 old **插到文件开头**，
`reply_suggestion.py` 当场 SyntaxError，随后两条变异的「没抓到红」全是假的（模块根本没导入）；
现一律换成非空 `pass  # MUTANT-HGn` 并在跑前 `ast.parse` + 校哨兵唯一。② 同族第二发：给台账追加段落时用文本模式读
（CRLF→LF 被吞）再二进制写回 ⇒ `docs/testing.md` 被写成 0 字节，靠 `git checkout --` 从我自己那一处未提交churn 恢复
（HEAD 有 §77 的 1412 行）后按 **CRLF 字节级重贴**。⇒ 纪律复述一遍：**台账只按文件原本的换行形状追加，读用 rb、写用 wb**。

## 79. IT 合跑真数 **279 / 56 类**（批260 · C 档只起 Docker 引擎）+ 三颗只有 IT 档才红的地雷

**取法与两法交叉**：
- 命令 = `mvn -o -pl mall-portal,mall-search,mall-admin test -Dtest=*IT -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false -DargLine=<限内存档>`。
- 法一（reactor 各模块 `Results:` 下的模块级汇总行，判据 = 含 `Tests run:` 且**不含** ` -- in `）：admin **64** + search **5** + portal **210** = **279**。
- 法二（surefire `TEST-*.xml` 逐类，mtime 先按 cutoff 过滤：哨兵 `.qoder-tmp/it-sentinel` 在 03:36:17 起跑**前**落）：**56 枚类** = **279**。
- 🔴 两法相等 279 == 279，F=E=skip=0，`BUILD SUCCESS`，墙钟 **47:22 min**（`Finished at 2026-10-10T04:23:41`）。
  与上一枪（批245 = 279 / 56 类 / 47:47）逐数相同 ⇒ **批254~259 这六批没有增删任何 IT**，但 `baseline_it_combined` 从此是现证不是推算。
- ⚠️ 法一第一版解析错了：我按"段内最后一条 `Tests run:`"取，结果抓到的是**类级**行（读出 5/8/18 这种数）⇒ 与法二不等才暴露。
  判据 = 汇总行必须**不以 ` -- in ` 结尾**；两法不等时只许报不等（这条已在 §70 写过，本轮是自己又踩了一次才把它钉牢）。

**这一枪值多少：它现证了三颗地雷，三颗都是我自己前几批埋的，而门禁（`mvn -o test`）连续三批全绿**

| # | 症状（一手） | 根因 | 修法 | 复证 |
|---|---|---|---|---|
| 1 | `集成测试库初始化失败：SELECT command denied to user 'mall_it'@'172.17.0.1' for table 'pms_comment'`（`AdminItMiddleware.start:106`，13 分钟内 3 枚类 14 发 ERROR） | 批257 那份 `upgrade-comment-suspicion.sql` 三处可执行 SELECT 写了带库名的 `FROM mall.pms_comment`；IT 容器库名是 `mall_admin_it`/`mall_it`、账号受限 | 去前缀（照 `upgrade-t54.sql:50` 同形）+ 文件头写明原因与 DBA 侧 `USE mall;` 用法 | 同一枚 `AdminAuthGuardIT` 改前 9 发全 ERROR ⇒ 改后 **9/9**；`ContainerSmokeIT` **4/4** |
| 2 | `灌完 [十份脚本] 后表数应为 81，实测 80` ⇒ portal 38 枚类全在 `ensureSchemaLoaded` 抛（第二枪 210 发里 **204 发 ERROR**） | 批257 挂新脚本时**替换**了 `SCHEMA_SCRIPTS` 的末条而不是追加 ⇒ 批200 的 `upgrade-comment-ai-fail.sql` 整份掉出清单（`git show 2d9a04b` 的 `-` 行就是证据） | 补回该条 + 就地注释这次事故 | `CommentAiFailLogIT` **2/2**、`CommentAiQueueFullFailLogIT` **1/1**（这两枚正是真钉在那张表上的） |
| 3 | `NoSuchMethodException: CommentAiService.<init>()` ⇒ 整个 portal Spring 上下文起不来（症状是"全部 Bean 创建失败"，看着像代码坏了） | 批259 给 `CommentAiService` 加了六参重载 ⇒ 本类有两个构造子，Spring 无法自行抉择就退回找无参构造；门禁一条不红（单测全是手搓 `new`） | 生产那枚构造子显式 `@Autowired`（沿用文件里既有的全限定注解风格，⛔ 不新增 import） | 同上两枚 + 第三枪 portal 全档 210 绿 |

**第七列的 IT 判据（这才是"复证"，不是"跑过了"）**：`CommentAiListAndProxyIT` 的类注释本来就写着本类存在的理由 =
「少写一个别名，MyBatis 只会把那个字段**静默映射成 null**，门禁一条都不会红」，而第七列正是这个形状的最新实例，却没被钉住。
⇒ 夹具 `COMMENT_OK` 多写 `ai_suspicion='normal'`；`readAiColumns()` 的裸 JDBC 多取一列；类改名 `listCarriesThe**Seven**AiColumns…`；
两条新断言：🔴 **字面量 `normal`**（⛔ 只断"与库里一致"不够 —— 少别名时两边都 null，那种写法会假绿）+ 从未分析那一行读回必须是 null 且不许等于 `normal`。
- 变异 **HG7**：摘掉 `dao/PmsCommentAiListDao.xml` 的 `c.ai_suspicion AS aiSuspicion,` ⇒ `Tests run: 5, Failures: 1`，
  surefire 原文 `expected: "normal" but was: null` at `CommentAiListAndProxyIT.java:133`；恢复后 sha256 与原文件一致。
- 单跑读数：改后 `CommentAiListAndProxyIT` **5/5 / 39.62 s / BUILD SUCCESS**。

**同批把保留期那条 🟡 也兑现了（它不是 IT，但口径记在这里免得散在两个文件）**：现网快照库全表 = 2,998,272 B / 675 行 checkpoints / 2441 行 writes / **53 个线程**，
按每线程最新一轮的 ts 算最老才 10 天 ⇒ `days=30` 今天 **deleted=0**；在真数据副本上喂 `days=1` ⇒ **deleted=53**、两张表全清、复跑幂等。
代价：纯读扫 **21.7 ms**（0.34 ms/线程）、真删 **92.7 ms**、未到间隔那次 **0.004 ms**。🔴 且**删行不缩文件**（`freelist_count` 0→727，字节数不变）。
逐条见 D86 追记与 `docs/api/ai.md` §7；⚠️ v1 探针有两处自己的错（`LIMIT 400` 抽样当全表、msgpack 上数数字形状当 PII 证据）都在 `logs/2026-10-10-批260-*.md` 的三分法里。

**环境（AGENTS §6 要求写清）**：Docker 引擎现读 27.5.1 活着；`mall-minio` **Up 未停**（§3 C 档那条"IT 依赖它在位"）；
本机 mall-* JVM 零枚；第一枪的两个进程（PID 25076/20944，StartTime 均在本轮窗口内）由我终止，Testcontainers 容器由 ryuk 收走（复证 `docker ps -a` 无残留）；
隧道八口逐个用真协议探过（ES 200 / Redis +PONG / RabbitMQ AMQP Start / Nacos 410 / Zipkin 400 / MySQL banner 8.0.27 / gRPC SETTINGS / mongo TCP）。
门禁复跑 **434 / BUILD SUCCESS / 28.646 s**（两颗雷的修复只动测试码 + 一处注解，条目数不变是预期）。

## 80. 「优化前」全切片基线落地（批261 · 零 LLM 花费 · mall-ai 基线 606 → **607**）

**这一节量的是量具本身**：战役阶段1 那九个调参点以后每一次 A/B 都建立在这份读数上，所以口径必须写死。

### 取法（两条命令，都要带 `--recreate` 才谈得上"逐条相等"）

```bash
# 灌一万条（只写自建基准索引；生产四枚在 bench_load.PROTECTED_INDICES 里硬拒）
cd mall-ai && ./.venv/Scripts/python.exe jobs/bench_load.py --products 10000 --seed 20261009 --recreate --bulk-chunk 1000
# 落「优化前」全切片基线
./.venv/Scripts/python.exe jobs/bench_eval.py --bench-index ai_bench_product_vector --out bench/out/baseline_report.json
# 阳性对照 / 变异位（同一件不带 --bench-index ⇒ 摘掉 index_overrides 落回生产三面）
./.venv/Scripts/python.exe jobs/bench_eval.py --out /tmp/prod-control.json
```

### 一手读数（2026-10-10 07:11~07:16，隧道 ES 8.12.0 现证 HTTP 200 / 14 ms）

- 灌载：`products=10000 written=10000 countAfter=10000 countExpectation=exact countMatches=true`；
  `offShelfInIndex=296`、`deletedInIndex=117` 与 `bench/out/manifest.json` 的 `offShelf/deleted` **逐条相等** ⇒ 混面文档真在索引里（B2「kNN 补 filter」那一格不是恒真判据）。
- ES 写入吞吐（战役从批252 就欠着的一格）：`_bulk` **270.01 doc/s**（chunk=500）→ **345.97**（同样 1000 条改单 chunk）→ **354.88**（一万条 / chunk=1000），对现网逐条 `PUT ?refresh=true` 的 **7.03~7.23** ⇒ **≈49×**。
  🔴 中间的 270 落进决策闸门的灰区（既不到 ≥300 也不属于 <100）⇒ 按 `<100` 那一支的动作去查 bulk 尺寸，读出来是**单请求开销**绑的，不是 ES 能力。闸门过不了先查参数，⛔ 不许直接放规模。
- 嵌入段：`embedSeconds=144.28` = **69.31 doc/s**（`--embed-batch 64`，本机 GPU bge-m3）；整枪 `wallSeconds=172.94`。
- 基线（`evaluated=999 / skippedEnv=0 / wallSeconds=157.75`，k=10）：
  `exact 1.0000 / typo 0.9910 / longtail 0.6396 / paraphrase 0.0961 / crosslingual 0.0731 / attr 0.0413 / price 0.0273 / colloquial 0.0240`（nDCG 同表见 `logs/2026-10-10-批261-*.md`）；
  总体 `recall 0.3224 / mrr 0.253 / ndcg 0.2359`，两路归因 `bm25LegRecall 0.289 / knnLegRecall 0.3277`。
  ⚠️ **L1 精排未启用**（`bench_eval.build_search` 不传 reranker）⇒ 这份基线只覆盖「归一 → BM25 + kNN → RRF」三段；B4「精排候选池」那一格动手前必须先把 reranker 装进评测器，否则量不到。
- 阳性对照 = 变异位（一发两用）：摘掉 `index_overrides` 打在生产三面（`ai_product_vector` 20 / `ai_faq_vector` 48 / `ai_comment_vector` 4）上，九档 `recall` 与**两条腿** `bm25LegRecall`/`knnLegRecall` **全 0.0000**（`evaluated=999`）。
  ⇒ 基线那一档确实打在基准索引上；且两路同时间为 0 排除了"只有一路真跑"这种含糊形状。

### 🔴 两条量具边界（阶段1 动手前必须知道，否则读数会骗人）

1. **五档 recall 被标注封顶绑住**：`corpus_gen.py:297-301` 把 `MAX_RELEVANT_PER_QUERY` 封到 8（不封顶时平均 relevant = 39.7）。21 条抽样的实测（工装 `.qoder-tmp/b261-label-coverage.py`，商品面那一路 `multi_match` + `publish=1/delete=0`）：
   `attr-94` 标注 12 / 同词面 **1601**、`attr-6` 12 / **1295**、`colloquial-46` 9 / **2696**、`crosslingual-98` 9 / **1746**、`price-43` 8 / **303**、`exact-45` 1 / **9587**。
   在 N 条同词面文档里取前 10、分母只有 8~12 条标注 ⇒ recall@10 期望 ≈ `10/N`：`attr` 观测 **0.0413** 对上 N≈300 那一档的预测 **0.033**。
   ⇒ `attr / paraphrase / colloquial / price / crosslingual` 这五档**当前不是排序质量的读数**，拿它们当 A/B 判据会去追噪声；`exact / typo / longtail`（标注=1 或近乎唯一）与两路归因栏可用。
   解法要在**标注形状**上动（取消封顶 / 生成时约束同组合文档数 ≤ 覆盖窗口 / 指标改成"同词面池内的排序质量"），⛔ 不在检索参数上动 —— 那是把量具缺陷优化成"看起来变好了"。
2. **`noanswer` 的方向与 recall 相反**（`retrieval_metrics.py:84-90`：前 k 名一条都没有才是 1.0）⇒ 基线里 `noanswer=0.0` 读作**111 条"该说没有"的查询一条都没克制住**，一万条与 20 条两档皆然。
   ⚪ 这不是量具问题，是设计口径（召回侧刻意不设分数下限，D/§6.5②③ + `docs/api/ai.md` §9 卡过"拿 RRF 分当阈值"）；要治它归"用什么当克制判据"这一拍，⛔ 不由实现方自证。

### 本批 +1 条判据（606 → **607**，实跑 `607 passed / 9.23 s`）

- `tests/test_bench_eval.py::test_main_closes_client_on_the_same_loop_that_ran_the_eval`：钉「关连接必须发生在跑评测的那枚 loop 上」。
  起因是**批253b 那颗雷本批第一枪才炸**（无 ES 时 `run_eval` 直接 rc=3，永远走不到关闭那一步）：`jobs/bench_eval.py:150` 的第二个 `asyncio.run(client.aclose())` 在 Windows proactor 上抛 `RuntimeError: Event loop is closed`，
  且因为它在 `finally` 里 ⇒ **把已经评完的报告一起吞掉**（60 条真跑完、`--out` 零字节，症状看着像 ES 坏了）。
- 变异位：把修复改回旧写法 ⇒ `1 failed, 8 deselected`；复原后 `1 passed`，文件 sha256 前后一致（`1a1411029baffae0`）。
- ⚠️ 通用口径：**「无 ES 时实测 rc=3」这种"负向自检"证不到成功路径** —— 一段工装只要没在真环境跑通过，它的失败模式就永远没被看过。凡交付只带 rc=3 判据的工装，收口要标 🟡「真环境未跑」。

### 补一笔批253b 的欠账（交棒件 §2.3 那格，本批顺带结掉）

`tests/test_bench_eval.py` 那 8 条判据是批253b 交的，当时因"共享台账本批刻意没动"（`plan/2026-10-10-会话交接-批253b与并行会话冲突.md` §3）一直没进本节口径。逐条是什么：

| 判据 | 钉住的口径 |
|---|---|
| `load_cases_accepts_wrapped_and_rejects_empty` | 输入形状不符 = **rc=2 输入错**，⛔ 不许当成"零条跑成"混进 rc=3 |
| `score_case_normalises_id_types` | ES 回的是 int、标注键是 str ⇒ 不归一会恒不命中（假零分） |
| `score_case_expect_zero_keeps_directions_apart` | `expectZero` 案的 recall/mrr/ndcg 恒 0、只出 `noanswer`，⛔ 不污染 recall 均值 |
| `run_eval_slices_and_marks_env_failures` | 环境性异常记 `skippedEnv`，⛔ 记 0 分（那样会把"ES 没起"读成"检索很差"） |
| `run_eval_zero_evaluated_is_visible_not_faked` | `evaluated=0` 必须看得见 ⇒ 调用方落 rc=3 |
| `noanswer_slice_reports_restraint_only` | 那一档只出克制度，方向与 recall 相反 |
| `overall_averages_do_not_mix_opposite_directions` | 总体里两个方向不许互相抵消 |
| `build_search_routes_only_the_product_face` | `--bench-index` 只改商品面，faq/comment 仍走生产名；不给 override ⇒ 逐字生产三面（阳性对照那一档的来源） |

🔴 这 8 条**全是注入假 `search` 的离线判据** ⇒ 它们证不到 `main()` 的装配段，所以批253b 那条「无 ES 实测 rc=3」的负向自检**恰好绕过了本批才炸的那颗雷**（关连接的 loop 身份）。第 9 条 `test_main_closes_client_on_the_same_loop_that_ran_the_eval` 补的就是这一格：它是本文件里**唯一一条走 `main()` 全链**的判据。

### 停与不停

- 基准索引 `ai_bench_product_vector`（10 000 条）**留着不删**：它是阶段1 九个调参点的对照组，删了下一槽就要重灌 3 分钟。
- 本批起的进程只有 ollama（被 `ollama list` 顺带带起，0.32.1）⇒ 收口停净；重启：`"C:\Users\LUBIYUE\AppData\Local\Programs\Ollama\ollama.exe" serve`。
- 零 Java JVM、零 Docker 容器、零写 MySQL（只读对账现证 `product_sn LIKE 'AIBENCH-%'` = **0 行**）、生产四枚 ES 索引零写入。

## 81. 标注形状修复：§80 那条「五档不可用」的量具边界结掉（批262 · 零 LLM 花费 · mall-ai 基线 607 → **614**）

🔴 **本批改的是量具，不是检索**。`plan/04` §7.5 批261 那一行留下的前置（五档 recall 被标注封顶绑住）在这里结掉；
结掉之后阶段1 的调参点才有可比的刻度。三条改动，全部在**离线档**（零服务、零花费）：

| # | 落点 | 改了什么 |
|---|---|---|
| 1 | `mall-ai/jobs/corpus_gen.py:296-307`（`_by_sale`，旧 `_top` + `MAX_RELEVANT_PER_QUERY=8`） | 取消截断位 ⇒ 集合型标注 = **同词面全池**（1 万条语料上 attr 299.7 / colloquial 179.8 / paraphrase 151.0 / price 146.1 / crosslingual 93.8 条均值） |
| 2 | `corpus_gen.py:369-373`（paraphrase 成员判定） | `x.attrs[0] == head` ⇒ `head in x.attrs`。属性排在第 2、3 位的对题文档原来**漏标**，检索召回了要按 gain 0 扣分 ⇒ 量具反过来惩罚正确结果 |
| 3 | `evals/retrieval_metrics.py:94-121` + `jobs/bench_eval.py:70-77,121-131` | 新增 `precision_at_k`（分母 = **k**）、`recall_ceiling`（= `min(1, k/|pool|)`）、逐片 `relevantAvg`，两路归因各加一栏 `bm25LegPrecision` / `knnLegPrecision` |

### 口径：哪一栏能当 A/B 判据（写进 `bench_eval` 抬头第 4 条，因为它会随标注形状过期）

- `recall@10` 在池子 = 300 时**结构上限就是 0.033**，改好改坏都挤在这点刻度里 ⇒ 它只用来和 `recallCeiling` 对着看：
  **贴着上限 = 十个位子给满了**，⛔ 不是"检索差"（§80 那条边界读的就是这个形状）。
- 可比的两栏：**`nDCG@10`**（IDCG 取理想前 10 ⇒ 池子再大上限仍是 1.0）与 **`precision@10`**（分母 = k）。
- 分级规则（3/2/1 各档指什么）**本批一字未动**，只去掉截断位 + 修成员判定 ⇒ 前后差能归因到标注形状这一件事。

### 前后同切片读数（同一份 999 条查询、同一枚 10 000 条基准索引，k=10）

`corpus.jsonl` 重生成后 sha256 逐字节未变（`f4932f3465c9d8b64678b990`）⇒ 文档面零改动；999 条的 `id`/`text`/`type`/`expectZero` 逐条相等，
551 条只**扩**标注（旧标注 100% 仍是新标注的子集且 gain 逐条相同，违规 0 条）⇒ 前后对比满足「同一份查询集」那条门槛。

| 切片 | 池均 | `recallCeiling` | recall 前→后 | **nDCG 前→后** | precision 后 | `recall/ceiling` |
|---|---|---|---|---|---|---|
| exact | 1.0 | 1.0000 | 1.0000 → 1.0000 | 0.8074 → **0.8074** | 0.1000 | 1.000 |
| typo | 1.0 | 1.0000 | 0.9910 → 0.9910 | 0.7411 → **0.7411** | 0.0991 | 0.991 |
| longtail | 1.0 | 1.0000 | 0.6396 → 0.6396 | 0.2969 → **0.2969** | 0.0640 | 0.640 |
| paraphrase | 151.0 | 0.0669 | 0.0961 → 0.0637 | 0.0923 → **0.8666** | 0.9532 | 0.952 |
| crosslingual | 93.8 | 0.1092 | 0.0731 → 0.0970 | 0.0661 → **0.8193** | 0.8973 | 0.888 |
| attr | 299.7 | 0.0334 | 0.0413 → 0.0327 | 0.0564 → **0.9715** | 0.9811 | 0.981 |
| colloquial | 179.8 | 0.0884 | 0.0240 → 0.0294 | 0.0246 → **0.4980** | 0.5577 | 0.332 |
| price | 146.1 | 0.1591 | 0.0273 → 0.0348 | 0.0312 → **0.4756** | 0.4745 | 0.219 |
| noanswer | 0 | — | 0.0 → 0.0 | 0.0 → 0.0 | —（方向相反，栏位为 None） | — |

总体（⛔ 不是结论）：`recall 0.3224 → 0.3219`、`mrr 0.253 → 0.6446`、`ndcg 0.2359 → 0.6088`，新栏 `precision 0.5154 / recallCeiling 0.4331 / relevantAvg 96.9`。
两路归因：`bm25LegRecall 0.2852 / knnLegRecall 0.3255`，新栏 `bm25LegPrecision 0.5108 / knnLegPrecision 0.5149`。

🔴 **两条内生对照**（比任何口头保证都硬）：
1. **未动标注的三档逐字复现**：exact/typo/longtail 的 recall 与 nDCG 与批261 那份**完全相同**（工装 `.qoder-tmp/b262-compare.py` 逐条比 `id`+`query` 有序相等 + 三档读数 `<1e-12` 相等）⇒ 评测器没有漂，五档的跳动**只能**来自标注形状。
2. **阳性对照 = 同一件不带 `--bench-index`**（打在 `ai_product_vector` 20 / `ai_faq_vector` 48 / `ai_comment_vector` 4 上，`evaluated=999 / wallSeconds=152.72`）：九档 `recall`/`precision`/`nDCG` 与**两条腿**全 **0.0000**，而**只依赖标注的两栏纹丝不动**（`recallCeiling 0.4331`、`relevantAvg 96.9`）⇒ 新栏不是恒真，且系统侧的读数确实由索引决定。

### 阶段1 的目标由此重排（headroom = 1 − precision@10）

- **B1 价格下推**：`price` precision **0.4745**（53% 空间）、`colloquial` **0.5577**（44%）⇒ 预算档是真缺口，且 `price` 的标注里超预算文档**一条都没标**（gain 0）⇒ 前 10 名里每多一条超预算就直接扣分，这一栏天然就是 B1 的判据。
- **B2 kNN 补 filter**：下架/已删文档在同词面全池标注下**一律不在池内**（`_live()` 筛过）⇒ precision 栏会直接暴露它们。
- **longtail 反而成了最大的排序深度缺口**：recall 0.6396 而 nDCG 只有 **0.2969**（池 = 1，precision 那栏对它是 `recall/10`）⇒ 找得到但排不上去，是 B4/字段权重的靶子。
- `attr` 0.9811 / `paraphrase` 0.9532 / `crosslingual` 0.8973 ⇒ 空间 ≤ 10%，改作**回归护栏**用（调参点把它们弄跌 >2% 就回滚）。

### 判据 607 → **614**（+7，逐条归属：`614 passed / 8.73 s`）

| 文件 | 条数 | 新增/删除 |
|---|---|---|
| `tests/test_corpus_gen.py` | 19（原 18） | +`test_relevant_sets_cover_the_whole_face_pool`（五档标注 = 独立重算的同词面全池，逐条相等）、+`test_pool_is_bigger_than_the_removed_cap`（阳性对照：最大标注集 > 12，⛔ 小语料上假绿）、−`test_relevant_sets_are_capped`（**那条判据钉的就是本批要拆的封顶**） |
| `tests/test_retrieval_metrics_graded.py` | 16（原 11） | +5：`precision` 分母是 k／`recallCeiling` 的 `min(1,·)`／「池 250 条时 recall 0.04 贴上限而 nDCG+precision 满分」那族量具错／`expectZero` 案两栏留 None／切片聚合出 `precision`+`recallCeiling`+`relevantAvg` |
| `tests/test_bench_eval.py` | 10（原 9） | +`test_score_case_exposes_leg_precision_for_large_pools`（两路 precision 归因：BM25 1.0 对 kNN 0.0） |

**七发变异逐发有牙**（工装 `.qoder-tmp/b262-mutation.py`，每发「变异红 → 复原逐字节一致 → 复跑绿」三段核）：
M1 封顶装回来 ⇒ `1 failed`；M2 paraphrase 成员退回 `attrs[0]` ⇒ `1 failed`；M3 `precision` 分母写成池子大小 ⇒ `1 failed`；
M4 `recallCeiling` 摘掉 `min(1,·)` ⇒ `1 failed`；M5 摘两路 precision 接线 ⇒ `1 failed`；M6 摘切片聚合的 ceiling 栏 ⇒ `1 failed`；M7 摘 `relevantAvg` ⇒ `1 failed`。
⚠️ 工装自身的两条缺陷记下来防复发（v1 跑出来的）：**变异体不许是空串**（`count("")` 恒 >1 ⇒ 复原锚点判据炸掉、文件留在变异态），
以及复原后只报「sha 不一致」不报**差在哪一字节**是没用的读数 —— v2 加了字节往返预检（三个文件均无损）与首差定位，七发全过。
v1 那笔 M3 报过一次 `复原 sha 一致=False`，v2 未能复现且**当时未打印差异字节**⇒ 归因不明，按工装可疑记账；本批文件内容已由「七发复跑全绿 + 目视核过 + 614 条全量门禁」三重确认。

### 停与不停

- 基准索引 `ai_bench_product_vector`（10 000 条）照旧留着；`bench/out/` 是 gitignore 的产物目录，本批三份读数文件（`after_relabel.json` 新基线 / `prod_control_relabel.json` 阳性对照 / `baseline_report.json` 批261 封顶档）留在原地可复算，封顶档另存了一份在 `.qoder-tmp/b262-baseline-capped.json`。
- 复跑一条命令 = `cd mall-ai && ./.venv/Scripts/python.exe jobs/bench_eval.py --bench-index ai_bench_product_vector --out bench/out/after_relabel.json`（现测 `evaluated=999 / wallSeconds=155.32`，需隧道 + ollama）。
- 本批起的进程只有 `ollama serve`（收口停净；重启：`"C:\Users\LUBIYUE\AppData\Local\Programs\Ollama\ollama.exe" serve`）；隧道开工即通、本批没动。零 Java JVM、零 Docker、零写 MySQL、生产四枚索引零写入、零 LLM 花费。

## 82. 意图分层的 A/B 口径（批263 · Wave A / A1 · 零 LLM 花费 · mall-ai 基线 614 → **630**）

**这一节管的是"意图分类改了以后怎么判"**，与 §80/§81（检索那两档）不同轴：那里判的是命中质量，这里判的是**问法有没有被接住、接住之后归对哪儿**。

- 底账 = `mall-ai/evals/intent_set.json`（**2409 条**，`jobs/intent_set_gen.py` 构造即标注，seed 20261010，
  423,349 bytes / LF）。⛔ 不许手改：判据 `test_shipped_corpus_is_reproducible_byte_for_byte` 拿生成器逐字段重跑比过。
  四档 `tier`：`free`(1894) = 不含任何规则词的盲区句、`keyword`(416) = 含规则词且给对、
  `misroute`(65) = 含规则词但**给错**（结构性代价，故意留着当反向读数）、`holdout`(34) = 手写、同集外。
  档位不是自述：`jobs/intent_set_gen.py --check-only` 拿 `classify(layered=False)` 逐条反查（对不上就红）。
- 取数 = `cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/intent_coverage.py`
  （扫描档加 `--scan`；落盘进 `bench/out/intent_coverage.json`，该目录 gitignore）。
  **四个口径别混**：`hitRate` = 规则表 + 近邻层的总命中；`nearestRate` = 只数近邻层；
  `hitPrecision` = 命中里意图对不对；`chitchatFalsePositive` = 本来该回 `default` 的闲聊被兜走的条数。
  ⛔ 只报 `hitRate` 不报后两栏的分层判据是耍赖（把闲聊也改成导购就叫"覆盖涨了"）。
- 现测（同一份 2409 条）：前 `hitRate 0.1997 / precision 0.8649 / 正确率 0.2188` ⇒
  后 `0.3919 / 0.9311 / 0.4110`；近邻层兜住 **463** 条、那批精度 **1.0000**、**误伤 0**、**改动 fast-path 归属 0**。
  同集外 `holdout` 只兜住 **3/34**（零错）⇒ 词面档的泛化**远弱于同集内**，这条是本批最该记住的边界。
- 闸门只有两道，取值都是扫出来的（分母 = `free`+`holdout` = 1928，另一轴保持最终值）：
  `NN_MIN_SCORE=0.20`（0.15 档开始误伤闲聊，0.25 档覆盖腰斩 257）；`NN_MIN_MARGIN=0.10`
  （摘掉 = 469 条 / 精度 0.9957，装上 = 463 / 1.0000 —— 多放进的 6 条里 2 条是歧义句）。
  ⚪ 曾有第三道「词面重合数 ≥2」：最终档下兜住 463 条的最小重合数本来就是 2 ⇒ 不咬人，**撤掉了**（批263 现测）。
  ⚠️ 判据口径：`test_mutation_margin_gate_has_teeth` 里那句"条数必须变多"是**反向**断言（摘掉闸门条数变多才是闸门有牙）；
  它同时把"摘掉精度必须 < 1.0"钉住 —— 这两条一起挡住两种假绿（恒真的闸 / 装了等于没装的闸）。
- 判据⑥（全仓只有一处意图判定）在分层之后怎么自证：AST 结构面（`intent_nn` 无 `def classify`、
  无 `*_MIN_*` 闸门常量、不 import `cs`、代码里不出现 `"default"` 常量）+ 行为面（跑遍 2409 条，
  候选意图集恒等于锚点表的四个，⛔ 永不报出闲聊）。⛔ 不看字符串出现次数（`test_rerank_l2.py:222` 同口径）。
- 棘轮（`tests/test_intent_layer.py`，16 条）：条数 ≥2000 只许涨；`holdout ≥25`；兜住条数 ≥400；
  兜住那批精度 ≥0.98（现测 1.0000，下限留余量）；**误伤必须 = 0**；`keyword`+`misroute` 两档分层前后**逐字不变**；
  改前档的命中条数必须**正好等于** `keyword`+`misroute` 两档条数（fast-path 边界的自证）。
- 七发变异（`.qoder-tmp/b263-mutation.py`）：mu1 整层短路 4 failed / mu2 摘余弦闸 1 failed / mu3 摘余量闸 1 failed /
  mu4 锚点表掺不存在的意图 **rc=4 收集期炸** / mu5 近邻一律改道导购 1 failed / mu6 档位谎报 2 failed /
  mu7 往 `free` 档掺规则词 6 failed；三份被改文件复原后 sha256 逐字节相同。



## 83. 词面证据闸的 A/B 口径（批264 · Wave A / A2 · 零 LLM 花费 · mall-ai 基线 630 → **649**）

**这一节管的是「检索把对题文档端上来之后，那道词面闸会不会把它杀掉」**，与 §80/§81（检索排序质量）不同轴，也与 §82（意图分层）不同轴：
闸是**纯函数**（`app/tools/faq_tools.has_evidence`，三处调用面共用：政策面 `search_policy`、导购面 `shopping_guide.py:133`、洞察面 `insight.py`），
所以它的 A/B 不需要 ES、不需要模型、也不需要 `bench_eval`。

- 量具 = `mall-ai/jobs/evidence_gate_probe.py`。底账 = 战役自建产物（`bench/out/queries.json` 999 条构造即标注 ×
  `corpus.jsonl` 一万条商品）。正文面按**生产同一口径**拼 = `FACES['product'].rerank_fields`（`name + sub_title + keywords`）。
  ⚠️ 产物是**驼峰**（`subTitle`/`categoryName`）、ES 文档字段才是下划线（`jobs/bench_load.py:73` 写索引时改名）⇒
  映射表 `ARTIFACT_KEY` 钉在量具里，配一发判据（变异位 M4）。第一版就是直读 `rerank_fields` 静默少了 `sub_title`，
  把代价率读成 0.0286（真值 0.0681）—— 错的方向恰好是「**看起来更严**」，这类读数最不该直接信。
- **四栏口径，分母各不同，⛔ 混着引就是耍赖**：`undecidableRate`（查询侧：旧档判不了的查询，改后仍 3/999 ——
  这是查询侧属性，不许当改进读）｜`falseKillRate`（查询侧：**全部**对题文档被闸杀掉的查询占比 = 端到端会答「没找到」）｜
  `falseKillDocRate`（逐对：分母 = (查询, gain>0 文档) 对 96,794 条）｜`irrelevantPassRate`（**代价侧**：跨类目随机干扰文档被放过的比例）。
  代价档每条查询配 5 篇跨类目活文档（seed 20261010，`--sample` 可调）。⛔ 只报误杀下降、不报代价那一栏的改动不算测过。
- 现测（同一份量具；改前那一趟 `legacy` 列与 `current` 列**逐栏相等** = 量具自身的阳性对照，改后为 False）：
  `falseKillRate` **10/999 = 0.0100 → 0.0000**、`falseKillDocRate` **1712/96794 = 0.0177 → 0.0000**、
  `irrelevantPassRate` **340/4995 = 0.0681 → 358/4995 = 0.0717**。
  分片前→后：`crosslingual 0.0270→0`、`price 0.0455→0`、`colloquial 0.0090→0`、`typo 0.0090→0`、
  **`paraphrase 0.0000→0.0000`**、`attr/exact/longtail/noanswer 0→0`；
  代价分片 🔴 **`noanswer 0.0036→0.0036` 一字没动**（那 111 条查询不带 ASCII token），动的是
  `crosslingual 0.0126→0.0288`、`typo 0.0937→0.1045`、`longtail 0.0541→0.0577`、`exact 0.2179→0.2196`。
- **实现怎么选的（五档扫描，不是拍的）**：`legacy` 杀 10 / 0.0681 → `+ASCII token(≥2)` 杀 4 / 0.0717 →
  **`+ASCII(≥2)+ASCII·汉字混排整词` 杀 0 / 0.0717（选定）** → `下限降到 1` 杀 0 / 0.0727 → `要求含字母(≥2)` 杀 5 / 0.0715。
  混排档（`t恤` / `4k屏` / `16g`）把残余 4 条 `price` 查询接住，而**代价与只加 ASCII 档逐字相同**；
  把下限降到 1 同样接住但代价更高，且等于拿单个字母当证据 ⇒ ⛔ 不用（下限 2 与「中文要两个汉字」同尺度）。
  ⚠️ 扫描工装的一条纪律：**干扰文档必须跨变体共用同一批抽样** —— 第一版每档重新播种，读出过「新档反而更严」这种
  逻辑上不可能（OR 只会让放过变多）的数。
- ⛔ **同义折叠没有落码，因为它是净负**：把 `corpus_gen.ALIASES` 双向折进闸（两侧都先归成规范词再比 bigram）之后
  `attr` 档 16812 条 gain=3 被杀 **15070**、`price` 16067 杀 16066、`exact` 112 条里 **52 条全杀**。
  机理 = 规范名 `T恤` 自身 bigram 盲 ⇒ 折叠等于抹掉两侧仅存的词面证据。同义词的归处是归一层缓存键
  （`app/retrieval/service.py:115-117`「规范词进键、字面词进检索式」）= **A3**，⛔ 不是证据闸。
- 判据（`tests/test_evidence_gate_ascii.py` 15 条 + `evals/golden_set.json` 4 条新 case，基线 630 → **649**）：
  阳性对照那一族的形状是「纯中文对子改前改后逐字同归属，且 `expect=True` 的那些必须由**中文档**判出」
  （挡住两种假绿：新档偷偷改变了中文归属 / 恢复其实来自中文档而非新档）；
  🔴 **代价明写成一条 `is True` 的判据**（`Nike 冰箱` vs `Nike 男款运动鞋` 放行），⛔ 不许只在文档里承认代价；
  `test_single_letter_is_not_evidence` 钉住下限 2 有牙。golden set `version` 1→2、`MIN_CASES` 32→36，
  并把旧条目 `evidence-ascii-query-cannot-be-judged` **改名**为 `evidence-ascii-absent-is-no-evidence` 并重写 note
  （原 note 教的「判不了 / 恒 False」已不再是那条 False 的理由）。
- 四发变异（`.qoder-tmp/b264-mutation.py`，跑完两份被改文件 sha256 逐字节复原）：
  M1 下限降到 1 ⇒ 红 3 条｜M2 摘掉 `or` 接线（退回纯 bigram）⇒ 红 **6** 条｜M3 摘掉混排正则 ⇒ 红 3 条｜
  M4 产物键写回下划线 ⇒ 红 1 条（量具自身那一发）。
- ⚪ 两格本批**没量、别当已证**：① 端到端 —— 导购面拿去比对的是 `build_query(prefs)` 拼的槽位串，不是用户原话；
  ② **政策面 `cms_help` / FAQ 的误杀** —— 战役标注集只有商品面，⛔ 商品面读数不外推到 FAQ 面（要量得先有 FAQ 查询集）。

## 84. 归一层别名表的 A/B 口径（批265 · Wave A / A3 · 零 LLM 花费 · mall-ai 基线 649 → **657**）

一句话：**这一批量的是「同义措辞能不能归并到同一把缓存键」，顺带从现网翻出那把键本身会随重启漂移**。
⛔ 别名表的内容仍是业务/运维的（`app/config.py:351`：只在 Nacos 配，代码里不许内置一张表），本批只交**读数 + 纸面候选表**。

数据面（一手，都是只读）：`mall.ai.retrieval.lexicon` 现值 = **7 条**（2026-10-10 11:0x GET `dataId=mall-ai-dev.yaml`，
与 `docs/api/ai.md:192` 那条 2026-10-01 的读数逐字相同 ⇒ 战役简报里「近乎空表」在形状上错、在效果上方向对）；
类目词表现值 = 云机 dev 库 `pms_product_category` **40 行**，`app/main.py:109` 展平后可从根走到的 **38 条**（id=12 已删 ⇒ 13/14 不在表里）。

查询集：战役那 **999 条**（`bench/out/queries.json`）。⚠️ 重生成命令是 `--queries 1000` **不是 999** —— 999 那档去重后只剩 998 条
（`exact` 少一条），拿它当"同一批查询"就违反了 §7.3 的第 4 条验收；核对不变式 = `manifest.json` 逐字节相同 + `corpus.jsonl` sha256 `f4932f34…77adf0`。

| 档（唯一变量 = 别名表） | 表条数 | `mergeRate`（329 个同义变体族） | `literalRetention`（1273 个变体） | `canonicalLeak` | 误并 / 同键组 |
|---|---|---|---|---|---|
| `empty`（配置缺省） | 0 | **0.0000** | 1.0000 | 0.0000 | 1 / 125 |
| `prod`（Nacos 现值） | 7 | **0.0729** | 1.0000 | 0.0000 | 1 / 127 |
| `prodPlusCampaign`（纸面提案） | 35 | **0.9544** | 1.0000 | 0.0000 | 1 / 138 |

四条口径要点：
1. **变体族是构造即同义**：把 999 条里出现的 `corpus_gen.ALIASES`（`:159`）成员逐词替换成同组其它写法 ⇒ "应当归并"不依赖人工判断；
   提案档残余的 **15/329** 全部属于 `手机通讯` 一族，成因是把别名 `手机` 换进了另一个真类目名 `手机配件` 里 ⇒ **构族副作用**，不是归一层的错。
2. **反例档**（把 `service.py:121-124` 明令禁止的那件事做出来：检索式里用**规范词**顶掉字面词）：同一批 1273 个变体上
   `literalRetention` = 正确档三档全 `1.0000` vs 反例档 `empty 1.0000 / prod 0.9489 / 提案 **0.4737**`
   ⇒ 字面保有一栏不是恒真数，表越厚、把规范词当检索式的代价越大（提案档会丢掉 52.63% 的字面词面）。
3. **代价栏三档同值**（误并恒为 1 组 = `typo-32` 与 `typo-39`，同一批块只是语序不同，被 `sorted(blocks)` 抹成同一把键 `063a6547…`，
   而两条标注各 1 条且不相交）⇒ 表变大**不加剧**误并；这一条不改（动它会把正当的同义归并一起削掉），登记成表达能力边界。
4. 🔴 **本批唯一的主干改动是确定性**：`normalize.py` 旧写法 `sorted(folded, key=len, reverse=True)` 是**稳定**排序，
   平局保持 `set(lexicon) | set(categories)` 的插入序，而字符串集合迭代序随 `PYTHONHASHSEED` 变 ⇒
   `智能手机配件 无线`（别名 `智能手机`→手机通讯 与类目 `手机配件` 抢同一段）在 seed **0/1/2/42** 出 `无线 配件|手机通讯||`、
   seed **3/7/11** 出 `无线 智能|手机配件||` —— **缓存键与 BM25 检索式一起随重启翻转**（归并被无声稀释 + 跨进程读数不可比）。
   改 = 次级键取折叠串本身 `(-len, k)`。⛔ 三档读数逐字未变 ⇒ 这一行买的是可复现性，不是指标增益。

判据：`tests/test_lexicon_probe.py` +7、`tests/test_retrieval_normalize.py` +1（跨进程那条：起子进程按 6 个 seed 逐一跑，断言键唯一），
pytest **649 → 657 / 9.54 s**。变异六发逐发有牙（外泄栏退回整条检索式 / 反例档换成正确档 / 归并判定放宽成恒真 /
提案表删掉现值独有那条 / 误并判定退化成"同键就算" / 匹配序退回 `key=len, reverse=True`），两份被改文件复原 sha256 相同。
⚠️ M4 第一发是**等价变异**：删 `短袖` 恰好被 `ALIASES` 派生的同一条抵消 ⇒ 绿了；这说明"变异红"要求删的是**现值独有**的行（`短袖T恤`）。
⛔ 别把 `0.9544` 读成生产收益：那 28 行增量的词面只在合成语料里有影子，而 `docs/api/ai.md:190` 的取材规矩要求 alias 在 `pms_product.name` 找得到影子。
复现：`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/lexicon_probe.py --explain 20`；取证 `logs/2026-10-10-批265-归一层别名表读数与跨进程键漂移修复.md`。
## 85. 价格区间下推的 A/B 口径（批266 · Wave B / B1 · 零 LLM 花费 · mall-ai 基线 657 → **664**）

一句话：**归一层早就解出预算，但那个数只进缓存键、不进 ES 请求体**；本批把它下推成两路的前置闸，
在 `price` 那一档拿到本战役至今最大的一次相对增益，而**其余七档逐条读数一字未动**（那七档的查询里没有价格表达式）。

同批性先证（§7.3 验收第 4 条）：
- `bench/out/queries.json` = **999 条**，与批262 那份 `after_relabel.json` 的 `perCase` 逐条对齐 **999/999**（id / text / type 三栏各 999）。
- 🔴 「前」那一枪与批262 存档**逐格相同**（9 档 × `recall/precision/ndcg/mrr/recallCeiling/zeroHitCases` 全部相等，逐条 nDCG 差 **0/999**）
  ⇒ 评测器、基准索引、嵌入模型三者都没漂。墙钟 `160.24 s`（后一档 `165.54 s`），`evaluated 999 / skippedEnv 0` 两档同。
- 影响面**动手前先离线量**：999 条里只有 **157 条**（`price` 110 + `colloquial` 47）被归一层解出价格区间，且**全是上界**（`max`）
  ⇒ "只动两档"是构造出来的，⛔ 不是事后挑的。

| 切片 | n | `precision@10` 前→后 | Δ | `nDCG@10` 前→后 | Δ | 零命中查询 前→后 |
|---|---|---|---|---|---|---|
| **price** | 110 | 0.4745 → **0.9145** | **+92.72%** | 0.4756 → **0.9343** | **+96.46%** | 9 → **0** |
| **colloquial** | 111 | 0.5577 → **0.7270** | +30.37% | 0.4980 → **0.6531** | +31.14% | 6 → 2 |
| attr | 111 | 0.9811 → 0.9811 | +0.00% | 0.9715 → 0.9715 | +0.00% | 0 → 0 |
| paraphrase | 111 | 0.9532 → 0.9532 | +0.00% | 0.8666 → 0.8666 | +0.00% | 0 → 0 |
| crosslingual | 111 | 0.8973 → 0.8973 | +0.00% | 0.8193 → 0.8193 | +0.00% | 0 → 0 |
| exact | 112 | 0.1000 → 0.1000 | +0.00% | 0.8074 → 0.8074 | +0.00% | 0 → 0 |
| typo | 111 | 0.0991 → 0.0991 | +0.00% | 0.7411 → 0.7411 | +0.00% | 1 → 1 |
| longtail | 111 | 0.0640 → 0.0640 | +0.00% | 0.2969 → 0.2969 | +0.00% | 40 → 40 |
| noanswer | 111 | —— | n/a | 0.0000 → 0.0000 | n/a | 111 → 111 |

总体脚注（⛔ 不是结论）：`precision 0.5154 → 0.5911`、`nDCG 0.6088 → 0.6766`、`recall 0.3219 → 0.3368`，
两路归因 `bm25LegPrecision 0.5108 → 0.5912`、`knnLegPrecision 0.5149 → 0.5856`（⇒ **两路都真的带上了闸**）。

四条口径要点：
1. **A/B 认 `nDCG@10` 与 `precision@10`**（§81 起立的口径）；`recall@10` 只与 `recallCeiling` 对读 ——
   `price` 档 `recall 0.0348 → 0.1447` 而天花板 `0.1591` **不动** ⇒ **贴顶率 0.219 → 0.909**，这才是"位子给对了"的读数。
2. **`exact / typo / longtail` 的 `precision` 低不是病**：那三档标注池均 1~几条（`relevantAvg` 栏为证），k=10 里其余位子必然是池外文档。
3. 🔴 **机理层读数**（`.qoder-tmp/b266-overbudget-leak.py`：同一进程内用**子类**覆盖开关，两档跑同一批 157 条）：
   top10 里**超预算**文档 `730 条（4.6497 条/查询，136/157 条查询至少混一条）→ **0 条**`；
   代价栏 `hitsShorterThanK`（命中不足 10 条的查询数）与 `zeroHitQueries` **两档都是 0** ⇒ 位子没被筛空，这次增益不带"少给结果"的代价。
4. ⛔ **不是把预算当分数阈值**：下推的是**字段区间**（`price` 列的 `range`），与 §9 卡过的那条"拿 RRF 分当相似度"是两回事。

判据 657 → **664**（+7，唯一来源 = `tests/test_retrieval_service.py` 末「价格区间下推」一节）：两路都带闸 /
区间与单边界两种形状 / 无价格表达式不下推 / faq 面不下推**且同句在商品面必须下推**（反证配正证）/
`price_filters()` 两道闸门单钉 / 区间与状态闸同在 `bool.filter`（塞进 `should` 就形同没筛）/ 两个预算不共用缓存项。
变异六发逐发有牙：M1 整处下推摘掉 ⇒ 红 5｜M2 只筛 BM25 那一路 ⇒ 红 2｜M3 解不出价格也发 `range` ⇒ 红 2｜
M4 摘掉语料面闸门 ⇒ 红 2｜M5 上下界方向对调 ⇒ 红 1｜M6 缓存键退回不吃区间 ⇒ 红 4；两份被改文件复原 sha256 相同。
⚠️ M4 第一发是**工装错**：锚点按两行写（含 `\n`），而 `service.py` 是 **CRLF** ⇒ 命中 0 次被脚本如实跳过；改单行锚点才有牙。
零 Java 改动 ⇒ 门禁 **434** 与 IT **279** 照引。复现：
`cd mall-ai && PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/bench_eval.py --queries bench/out/queries.json --bench-index ai_bench_product_vector --out bench/out/b1_after.json`；
取证 `logs/2026-10-10-批266-价格区间下推ES闸两路七档零位移.md`。



## 86. 在售闸接进 kNN 那一路的 A/B 口径（批267 · Wave B / B2 · 零 LLM 花费 · mall-ai 基线 664 → **670**）

**这一档读什么**（队列 `next_run_hint` 在批266 收口时就写明了口径）：下架/已删文档在 `_live()` 筛过的全池标注里**一条都不标**
⇒ 它们出现在结果里只掉 `precision@10` 与两路 `LegPrecision`，⛔ 不许拿 `recall` 当结论（仍只与 `recallCeiling` 对读，§81 口径）。

**取数三枪**（全部只读，索引 `ai_bench_product_vector`，k=10，同一份 `bench/out/queries.json` 999 条，sha256 前缀 `48dc5a74dc0f80b3`）：

```bash
# ① 影响面 + 「前」（一枪两用：复用 jobs/bench_eval.py 的同一套 score_case/_mean/aggregate_by）
PYTHONIOENCODING=utf-8 mall-ai/.venv/Scripts/python.exe .qoder-tmp/b267-blast.py E:/java-agent/mall-dev/.qoder-tmp/b267-before.json
# ② 与上一份存档逐格对读 —— ⚠️ 参照物是 b1_after.json（当前 HEAD 已含 B1），拿 b1_before.json 会对出错档
PYTHONIOENCODING=utf-8 mall-ai/.venv/Scripts/python.exe .qoder-tmp/b267-identity.py mall-ai/bench/out/b1_after.json .qoder-tmp/b267-before.json
# ③ 改完复跑同一批 ⇒ 「后」；前后对照与逐条胜负
PYTHONIOENCODING=utf-8 mall-ai/.venv/Scripts/python.exe .qoder-tmp/b267-blast.py E:/java-agent/mall-dev/.qoder-tmp/b267-after.json
PYTHONIOENCODING=utf-8 mall-ai/.venv/Scripts/python.exe .qoder-tmp/b267-compare.py .qoder-tmp/b267-before.json .qoder-tmp/b267-after.json
```

**门槛②「先证明量具没漂」**：「前」那一枪与 `bench/out/b1_after.json` **52 格（9 档 × 6 栏）+ 总体 11 格全等、逐条 nDCG/precision 差 0/999**
（`wallSeconds` 165.54 → 166.52 属墙钟，⛔ 不进判据）。⇒ 后面每一格位移都可归到本批。

**机理栏（本批的真读数，分母写清）**

| 栏 | 前 | 后 | 口径 |
|---|---|---|---|
| top10 里非在售文档占的席位 | **198** | **0** | 999 条 × 10 席 = 9990 席 ⇒ 占比 **1.98%** |
| 有非在售混进的查询 | **181** | **0** | 分母 = 999 条查询 |
| `knnLegNonLive` | **352** | **0** | 逐路各 10 席 × 999 ⇒ 漏的**全部**在向量路 |
| `bm25LegNonLive` | 0 | 0 | 阳性对照：那一路本来就有闸 ⇒ 改动没碰到它就不该动 |
| 逐条计数 | — | 掉席 **181** / 涨席 **0** | 没有一条查询因此**多**拿到非在售 |

**指标栏**：`precision` 总体 0.5911 → 0.6021（**+1.86%**）、`nDCG` 0.6766 → 0.6834（+1.00%）、`recall` 0.3368 → 0.3377、`MRR` 0.7004 → 0.7005；
🔴 归因栏 `knnLegPrecision` **0.5856 → 0.6078（+3.79%）**，而 `bm25LegPrecision` **0.5912 → 0.5912 一字不动** ⇒ 位移只来自被改的那一路（这一条比融合后的总体涨幅更可信）。
逐档 `precision` 相对涨：`price +2.19% / colloquial +2.11% / paraphrase +1.98% / attr +1.93% / crosslingual +1.71%`；
`exact / typo / longtail` precision **0.0%**（这三档 `relevantAvg = 1.0` ⇒ "池内共几条在 top10"本来就绑不动，位移只反映到 nDCG 的顺序上）。
逐条：变好 **122** / 变差 **24** / 一字未动 **853**；`noanswer` **0.0 → 0.0**。

🔴 **门槛①（目标切片相对涨 ≥5%）判"不达标"，并写明它是按构造达不到**：可用空间 = 被占掉的席位占比 = **1.98 个百分点**，
实测涨 **1.10 pp**（= 上限的 **56%**）。⇒ 相对涨幅的天花板 ≈ `1.98 / 0.5911 = 3.4%`（总体口径）或按单档算最高 `price` 的 `+2.19%`，**都 < 5%**。
⛔ 不许为了绿而把判据换成"相对可用空间"——那是改量具；这一格的处置是**保留改动（正确性缺口）+ 把上限登记成读数**，裁量归用户（见日志 §5 第一行）。

**两处负向位移的归因（本批唯一一次"假设被自己的探针推翻"）**：`exact` nDCG **−0.97%**、`typo` **−0.68%**。
先怀疑是 filtered kNN 换了 HNSW 遍历路径（近似噪声）——`.qoder-tmp/b267-knn-drift.py` 用一枚**不排除任何文档**的 filter
（`exists product_id`；`_count` 现证 `indexTotal 10000 / matchAllFilterDocs 10000 / excluded 0`）打 40 条真问法嵌入，与不带 filter 逐条比
⇒ **`identicalList 40 / sameSetOtherOrder 0 / differentSet 0`** ⇒ 假设**不成立**：filter 本身不扰动遍历。
⇒ 那两档的负位移是**筛除的真后果**（清掉 junk 后其他在池文档名次上移，把该档那唯一一条 `gain=3` 挤下去一点），
⛔ 既不许记成噪声抹掉，也不许反过来记成"改坏了"——它小于门槛① 允许的 2% 跌幅。

**代价栏（"筛准了"不能靠"筛空了"换）**：`zeroHitCases` 合计 **154 → 154**，其中 **111** 是 `noanswer` 本档（期望零命中），
真实"意外零命中" **43**（`longtail` 40 + `colloquial` 2 + `typo` 1）前后同值 ⇒ 没有任何一条查询被筛到空。
`recallCeiling 0.4331` 与逐档 `relevantAvg` 逐字不动（这两栏只依赖标注 ⇒ 一旦动了就说明查询集被换，是量具事故不是检索改进）。

**判据 664 → 670（+6，唯一来源 `tests/test_retrieval_service.py` 新增「在售闸接进 kNN 那一路」一节）**：
①两路各自带上同一份在售闸 ②反分叉等式（带预算时 `bool.filter == knn.filter == [*LIVE, range]`）③闸内容 = `FACES['product'].filters` 单一来源且**不重发**（`count == 1`）
④faq 面 kNN 连 `filter` 栏都不发 + 同句打商品面必带闸的阳性对照 ⑤`knn()` 缺省形状仍无 `filter` 且 `num_candidates ≥ 10k` ⑥**会真按 filter 筛的假 ES** 跑完整链路 ⇒ 下架品进不了融合后 top10，阳性对照 = 同一枚假 ES 上不带闸的 `knn()` **必须能拿到它**（否则第 6 条恒真）。
⚠️ 本批**改写**了批266 的两条断言（`knn['knn']['filter'] == [range]` → `== [*LIVE, *range]`）：那是被本批推翻的旧形状，属**加闸**不属放宽 —— `range` 仍逐字必在，M3（`gates` 掉价格）红 6 条就是它的牙。

**变异五发（`.qoder-tmp/b267-mutation.py`，逐发全量 pytest，两份被改文件复原 sha256 相同）**：
M1 kNN 退回 `filters=price_filters` ⇒ **红 6**｜M2 两路分叉（kNN 丢 `delete_status`）⇒ **红 5**｜M3 `gates` 掉价格闸 ⇒ **红 6**｜M4 闸重发一遍 ⇒ **红 5**｜M5 `knn()` 对空数组也发 `filter` 栏 ⇒ **红 1**。
⚠️ 两处工装口径：M3/M4 第一版锚点按 16 空格写、而 `gates` 那行是 **8 空格** ⇒ 脚本如实报 `FAIL_ANCHOR hits=0`（⛔ 没把"没改上"当"通过"，这条纪律来自批266 的 M4）。

**⛔ 别引的三栏**：① 生产 `ai_product_vector` 只有 20 条且**全部在售** ⇒ 生产侧本批零位移，那一格只证明"闸发得出去且没打死商品面"；
② `wallSeconds` 走隧道，不代表生产 P95；③ `noanswer` 分母是 111 条期望零命中的查询，⛔ 不并进 precision 均值。

## 87. 批量嵌入落码的读数口径（批268 · Wave B / B3 · 零 LLM 花费 · mall-ai 基线 670 → **676**）

这一件的"达标"轴与 B1/B2 不同：它改的是**吞吐**不是检索质量 ⇒ ⛔ 不许拿 999 条 recall/nDCG 当它的前后读数，
要交的是「生产链路真的走批量」+「落码后实测 doc/s」+「位置对应关系实测」三格。

### 87.1 两档读数的口径（同一份代码路径，⛔ 不引批252 探针数当落码读数）

| 档 | 量的是什么 | 取法 |
|---|---|---|
| tier-1 真生产 | `jobs/embedding_job.run_tick` 整趟（源 = 云机 `pms` **只读**，写入本批自建临时基准索引） | `PYTHONIOENCODING=utf-8 mall-ai/.venv/Scripts/python.exe .qoder-tmp/b268-tick.py <临时索引> <out.json>` |
| tier-2 1000 条 | 嵌入段两档对读 + 位置对应 + `_bulk` 写临时索引并 `_count` 逐条对账 | `... .qoder-tmp/b268-1k.py 1000 ai_bench_embed268 .qoder-tmp/b268-t2.json` |

三条口径纪律：
1. **冷启动付在计时器外**（`embed('预热')` 一发）—— bge-m3 载入 3.4 s 是批252 的 A 档读数，⛔ 不许算进任何一档。
2. **N 小不等于折扣**：tier-1 只有 20 条 = 一片，所以 35.37 doc/s 低于 tier-2 的 68.73 与批252 的 67.02 ——
   摊薄差异，不是"落码打折扣"。要报"多少倍"就报**同 N 两档的墙钟比**（tier-1 4.95×、tier-2 11.9×）。
3. 写入段用 `bench_load` 的护栏（`guard_index` 拒写生产四枚 / `ensure_index` 复用生产 `MAPPING` / `flush_bulk` 有 `errors=true` 就抛 / `_count` 新建档要求**逐条相等**）⇒ ⛔ 别自造一套对账。

### 87.2 位置对应关系怎么量（这一件最静默的失效方式）

`/api/embed` 的 `embeddings` 是纯位置数组，响应里没有 id 可对账 ⇒ 错位的文档照样拿到 1024 维向量、照样过 `src_hash` 查重。
两法交叉（真 ollama，同一批文本）：
- **余弦分离**：`ownCosMin`（批量第 i 条 vs 单条第 i 条，1000 条全量）= **1.000000**（6 位小数），
  `otherCosMax`（40×40 交叉，j≠i）= **0.948515** ⇒ 两栏之间分得开。
- **argmax 身份核对**：40 条抽样里「批量第 i 条在 40 条单条向量中最近的那条」必须就是第 i 条 ⇒ `identityMismatch = 0`。
- ⚠️ `exactEqualCount = 0/1000`：批量档与单条档**不是逐位相同**（末位数值差）。检索指标按构造不受影响
  （基准索引用的是 `bench_load` 的向量、查询嵌入走单条 `embed`，两处本批都没动），但这条边界要留着别当"完全一致"引。

### 87.3 判据 +6 与那 10 处迁移

新判据 6 条（`tests/test_embedding_job.py` 末「批268 · Wave B / B3」一节）：逐位对应 / 跨片对应（一片 2 条 × 5 条 = 三片，`batch_seen` 形状也钉） /
批量失败⇒一条不写一条不删（带阳性对照）/ 少回一条⇒抛 / 维度不符⇒抛 / 没有 `/api/embed`⇒抛（不许静默退回逐条）。
迁移：10 处 `env.embed_calls == N`（单条请求计数）改判 `batch_calls` / `batch_docs`，`embed_calls` 降级为**绊线**（作业再退回逐条就红）。
假 ES 的批量档由 `fake_vec(text)` **按内容**派向量 —— 按位置派就永远验不出错位。

### 87.4 变异六发（逐发跑完整门禁）

M1 `zip(need, reversed(vectors))` 红 **2** ｜ M2 摘条数闸 红 **1** ｜ M3 摘维度闸 红 **1** ｜ M4 商品面退回逐条 `embed` 红 **8** ｜
M5 摘分片（一次全送）红 **7** ｜ M6 批量失败被 `try/except` 吞 红 **4**。六发后被改文件复原 sha256 逐字节相同（脚本逐发核 6/6 True）。

### 87.5 顺手抓到的一处工装缺陷（⚠️ 方向是"对照恒真"）

`env` 夹具原先是 `FakeEs(dict(PMS))` —— **浅拷贝**。`test_only_the_changed_product_is_reembedded` 会就地改
`env.pms[2]['name']`，改的正是模块级 `PMS` 里那枚 dict ⇒ 后面任何测试拿到的种子行都已经"被改过"，
于是"我改了一条所以它该重刷"这一族对照**静默恒真**（本批第三条新判据第一次跑就读到 `embedded=1` 而非 2 才暴露）。
改成 `{pid: dict(row) for pid, row in PMS.items()}`。与批264（驼峰产物键漏读 `sub_title` ⇒ 代价率少一半）、
批265（`canonicalLeak` 拿整条检索式判子串 ⇒ 凭空 0.1398）同族：**量具自己错的时候，读数往往朝"看起来更严/更松"的方向偏**。

### 87.6 一条台账单位更正（顺手量到的，不是本批改的东西）

`pms` 有两个单位：`_cat/indices` 的 `docs.count` = **110**（含 `nested` 子文档 `attrValueList` 的 Lucene 条数），
`/pms/_count` = **20**（根文档 = 商品条数）。批261 台账写的「`pms` 110」是前者 ⇒ 凡拿 `pms` 条数推"有多少商品"都要改用 `_count`。
## 88. `rrf_k` 扫描的读数口径（批269 · Wave B / B4 第一格 · 零 LLM 花费 · mall-ai 基线 676 → **694**）

这一格与 B1/B2 同族（比的是检索指标），但与 B3 不同族（B3 比吞吐）。它交的是「一个纯排序常数在这份语料上**有没有可用空间**」，
所以口径的重点是**先算空间再动手**，以及「离线重算」这件事要不要信。

### 88.1 为什么允许离线扫 k（⛔ 不是"探针数当落码读数"那一条）

`rrf_k` 只出现在 `app/retrieval/service.py:172` 那一步融合，`es_hybrid.bm25()` / `knn()` 的请求体里没有它
⇒ 一趟真链路（999 条 × 一次查询嵌入 + 两次 ES）取回的两路 id 可以喂给任意档 k，成本与单档相同（本批实测一趟 164.59 s）。
🔴 但离线重算有一个只属于它的失效模式：趟取与融合之间若有别的东西在动顺序（L1 精排），或者同分裁定的 **id 类型**换了，
离线档就不是生产档。⇒ 量具自带 `baseVsReal` 对撞：base 档离线重算的 top-`size` 前 k 位要**逐位等于**真链路带回来的 `hits`，
且逐案 nDCG 相同；不等 ⇒ 整份报告作废（本批读数 `orderMismatches 0 / ndcgMismatches 0 / cases 999`）。
第二道交叉 = 真链路重跑非基准档：`jobs/bench_eval.py --rrf-k 3`（新进程、新腿、新嵌入）与离线 tier-3 **总体 7 栏 + 9 枚切片 nDCG 逐格相同**。

### 88.2 四栏分母不同，⛔ 混引就是耍赖

| 栏 | 分母 | 读的是什么 |
|---|---|---|
| `changedCases` | 999 条查询 | 融合**顺序**变了的查询数 |
| `changedSlots` | 999 × `size` 个席位 | 逐位不等造成的席位差（一位挪动会连带多位 ⇒ 与上一栏不同尺） |
| 🔴 `setChangedCases` | 999 条查询 | **前 `size` 个位子里的文档批次**变了 ⇒ 只有这一栏动了，`precision@k` 才可能动 |
| `legUnionStats` | 999 条查询 | 两路并集 min/max/mean 与「并集 ≤ size」的条数 ⇒ 解释上面三栏为什么是那个形状 |

本批实测：`changedCases` 在 k=1 高达 **531**，而 `setChangedCases` 全网格只有 **3**（且只在 k=1 出现）
⇒ `precision@10` 十二档**逐字 0.6021**、只有 nDCG/MRR 在动。机理：RRF 中「只在一路出现的文档」彼此次序与 k 无关，
k 能改判的是「两路都排得深」vs「单路头名」（`2/(k+5)` vs `1/(k+1)`，分岔点 **k=3**）。。

### 88.3 门槛与处置口径

- 门槛① = 目标切片（本批 `longtail`，= 批262 指认的最大排序深度缺口）`ndcg` 相对涨 ≥5%，其余切片不跌 >2%，
  且 `noanswer` 的**克制栏**（1.0 = 一条都没端出来）不许降；基数为 0 的切片 `rel` 记 **None = 不可比**，⛔ 不许写成 0.0 或 inf。
- 读数：十二档 `gate.pass` 全 False；最大涨幅 = `longtail` **+3.43%**（k=3）、单切片最大 `typo` +3.53%（k=1）、总体 nDCG +0.85%（k=1）。
- ⚠️ 平台形状：**k ∈ [45, 500] 逐字相同**（`changedCases 0`）⇒ 现网 60 处在平台上，"调了参数"与"没动结果"读出来一样。
- 处置 = ⛔ 不落码（k 保持 60，`fusion.DEFAULT_RRF_K` / `config.py` / Nacos 键一行没动）。与批267 那格不同，这里**没有正确性缺口**要修，
  而低 k 的语义代价是可陈述的（把"两路共识优先"换成"单路头名优先"），收益又只在合成语料上量得出 ⇒ 归"要不要为 +3.4% 付这个形状"那一拍。

### 88.4 复现命令

```bash
cd mall-ai   # 隧道 `ssh -fN mallcloud` 只读 + 本会话起 ollama（查询嵌入走本机 GPU）
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/rrf_k_scan.py \
    --bench-index ai_bench_product_vector --targets longtail --out ../.qoder-tmp/b269-scan.json
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/bench_eval.py \
    --bench-index ai_bench_product_vector --rrf-k 3 --out ../.qoder-tmp/b269-real-k3.json   # 真链路第二枪
```
## 89. 商品面 BM25 字段权重的读数口径与本批落码值（批270 · Wave B / B4 第二格 · 零 LLM 花费 · mall-ai 基线 694 → **715**）

🔴 这一节管的是「**换一组字段权重，检索交回来的那批文档会不会换人**」，与 §88（`rrf_k` 只动融合次序）不同轴：
那一格量具是离线重算，这一格**每档都必须真发一次 ES 查询**，因为权重写在 BM25 请求体里
（`app/retrieval/es_hybrid.py:99-104` 的 `multi_match.fields`，值来自 `app/retrieval/service.py` 的 `FACES['product'].fields`）。
过程与工装自伤进 `logs/2026-10-10-批270-字段权重扫描-剥掉boost让longtail涨14而加回name6打死crosslingual.md`。

### 89.1 机理（不带这条就会把"没动"读成"权重没用"）

`multi_match` 没写 `type` ⇒ ES 缺省 `best_fields` = 各字段里**最高**的那一个（不是相加），配 `or` 语义 + `minimum_should_match: 1`。
所以 boost 的语义不是"信息更全"，而是"**让那个字段更容易当冠军**"；调权重改的是**谁胜出**，而 ⛔ 不是"总分变高"。
`category_name` 是 `keyword` 型（`es_hybrid.py:24`）⇒ 它的匹配是**整值相等**，不是分词命中。

### 89.2 四档读数（999 条同一份标注集，`--bench-index ai_bench_product_vector`，`skippedEnv=0`）

| 档 | fields | nDCG | precision@10 | MRR | bm25LegPrec | BM25 腿变条数 | top-10 换人 | 换席位 |
|---|---|---|---|---|---|---|---|---|
| `base`（批270 之前的现网） | `name^3 sub_title^2 keywords^2 category_name` | 0.6834 | 0.6021 | 0.7005 | 0.5912 | — | — | — |
| **`flat`（本批落码）** | `name sub_title keywords category_name` | **0.6967** | **0.6134** | **0.7107** | 0.6130 | **392/999** | **351** | 2553 |
| `name_6` | `name^6 sub_title^2 keywords^2 category_name` | 0.6534 | 0.5668 | 0.6770 | 0.5230 | 110/999 | 106 | 838 |
| `no_category` | `name^3 sub_title^2 keywords^2` | 0.6834 | 0.6021 | 0.7005 | 0.5912 | **0/999** | 0 | 0 |

- 🔴 **§88 那把尺在这里给出的答案相反**：`setChangedCases`（占席位的文档批次变了）= **351**，而 `rrf_k` 十二档全网格只有 **3** ⇒ 所以 `precision@10` 在这里**能动**（0.6021 → 0.6134），在 §88 里按构造动不了。批269 留的那句「别指望 precision 会动」只对**纯顺序类**参数成立。
- 逐切片（落码档相对旧现网的 `ndcg`）：`longtail` **+14.1082%**（0.297333 → 0.339281，`precision` 同档 +5.6338%）、`crosslingual` **+9.0675%**（0.832176 → 0.907633，`precision` 0.912613 → **0.998198**）、`colloquial` +0.6359%、`exact` +0.4121%；跌的三格全在 2% allowance 内 = `paraphrase` **-0.2119%**（最差护栏）、`price` -0.2036%、`attr` -0.1774%；`typo` 0.0%；`noanswer` 克制栏 0.0 → 0.0。⇒ **门槛① 过线（战役阶段1 第一次）**。
- `name_6` 是可陈述的**反例**：`crosslingual` nDCG -31.31%、precision -30.11%，`changedByType` 里 94/111 条都落在这一档 ⇒ 品牌/型号词面在 `sub_title`/`keywords`，`name` 的 boost 一抬就让标题字段独裁。
- `no_category` 的 **0/999** 只说明"这份语料上它一次都没胜出"，⛔ 不等于它永不生效（裸单 token 恰等于类目名时 `keyword` 整值相等会命中，而 999 条里没这形状）⇒ 记 🟡，没据此删字段。

### 89.3 可信度三件（缺一条这表就不许当 A/B 用）

1. **量具没漂**：`.qoder-tmp/b270-compare.py` 把 `base` 档与批267 存档 `.qoder-tmp/b267-after.json` 对读 ⇒ **IDENTICAL**（逐案 + 逐切片 **3955** 格差 0、总体 7 栏全等、缺案 0）。
2. **只有 BM25 那一路在动**：`knnMismatches` 三档全 **0**，落码档对存档 **DRIFT**（逐案 291 / 逐切片 24）而 **knn 栏差 0** ⇒ 档间没混进第二个变量。
3. **接缝不是空转**：`seam.suspect=False`（`bm25DiffCases` 三档各异 392/110/0）；单档为 0 是**读数**，因为另两档非零就是它的阳性对照。

判据 694 → **715**（+21，全在 `tests/test_field_weight_scan.py`）。变异 **13 发逐发有牙**、每发复原后 sha256 相等；
🔴 第一版有 **2 发等价变异体假绿**（"发原 list 不发副本"、"`orders` 取自 BM25 腿"），根因是判据没牙而**不是守卫没用**：
前者只断言了带覆盖那一面（没覆盖时拿到的正是 `FACES` 里那个对象），后者假链路的 `hits` 与 `bm25Ids` 给了同一个序（断言恒真）。两处补强后 13/13 咬。

**落码值**（`service.py` 的 `FACES['product'].fields`）= `['name', 'sub_title', 'keywords', 'category_name']`，
由 `test_landed_production_weights_are_pinned_by_value` 按**字面值**钉死（⛔ 不写"取自 FACES"那种自证循环）。
同批删掉 `es_hybrid.bm25()` 里那份重复的权重兜底值 ⇒ `fields` 必传、缺失当场 `EsError`（权重单一来源归一到一份），
`probes/p8_hybrid_real.py` 三处调用点补 `fields=FACES['product'].fields`。
⚠️ 代价可陈述：这组读数量在**合成基准语料**（`bench/out/queries.json`，一万条商品面）上；真实目录里若 `sub_title` 被塞满关键词，
`best_fields` 取最高 ⇒ 未加 boost 的副标题可能盖过精确标题命中。回落 = 把那一行改回 `^3/^2/^2`（一处、无迁移）。

### 89.4 复现命令

```bash
cd mall-ai   # 隧道 `ssh -fN mallcloud` 只读 + 本会话起 ollama（查询嵌入走本机 GPU，零花费）
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/field_weight_scan.py \
    --bench-index ai_bench_product_vector --targets longtail --out ../.qoder-tmp/b270-full.json
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b270-compare.py        # base 档必须落回批267 存档
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b270-mutation.py       # 13 发变异 + 逐发 sha256 复原
```

## 90. L1 精排候选池的读数口径与本批落码值（批271 · Wave B / B4 第三格 · 零 LLM 花费 · mall-ai 基线 715 → **734**）

批271 量的是 **L1 cross-encoder 精排的候选池**（`rerank_pool`）。它**同时**决定三件事
（`service.py:166/191/195`）：两路 recall 宽度 `max(k, pool)`、融合保留长度 `rrf_merge top_n`、
精排输入池大小。这正是批269 留的 🟡②「`--size`（融合后保留长度）× k 的交互」那一格。
前置两件同批交付：① 评测器接缝 `build_search(rerank_base=…, rerank_pool=…)`（缺省 `None` = 不装精排
⇒ 与批261 起的基线逐字同形，⛔ 评测器不默认接本机 sidecar）；② 新量具 `jobs/rerank_pool_scan.py`
（影响面/切片增减/门槛/并集四把尺与批269 **import 同一性**，判据钉着）。

### 90.1 机理（不带这条就会把"只换序"读成"精排没用"）

- `pool == k` ⇒ 精排输入池 = 融合 top-k，**成员集合与不装精排相同** ⇒ 精排只能改顺序
  （B4-1 同族：`precision@10` 按构造不动，能动的是 nDCG/MRR）；
- `pool > k` ⇒ RRF 排 11..pool 名的文档进得了精排池 ⇒ **可以换成员**（`setChangedCases` 打开空间）。

### 90.2 读数（999 条同一份标注集，`--bench-index ai_bench_product_vector`，`skippedEnv=0`）

| 档 | longtail nDCG | 相对 base | precision@10 | 相对 base | overall nDCG | `setChangedCases` | `knnPrefixDiff` | wall |
|---|---|---|---|---|---|---|---|---|
| base（不装精排） | 0.339281 | — | 0.6134 | — | 0.6967 | 0 | 0 | 45.0 s |
| `pool=10` | 0.482118 | **+42.10%** | 0.6134 | **0**（只换序） | 0.7383 | **0** | 0（同宽） | 394.6 s |
| `pool=20` | **0.562460** | **+65.78%** | 0.6274 | +2.28% | **0.7523** | 997 | 501 | 726.2 s |

- 护栏（最差切片，allowance 2%）：`pool=10` = `crosslingual` **-0.07%**；`pool=20` = `crosslingual` **-0.21%**
  ⇒ 门槛① 过（目标切片 `longtail` **跑前声明**，⛔ 不是跑完再挑）。`noanswer` 克制栏两档全 0.0 未变。
- 逐片增益（`pool=20` vs base，nDCG）：`longtail` +65.8%｜`typo` +17.7%｜`exact` +5.9%｜`price` +4.3%｜
  `paraphrase` +3.2%｜`colloquial` +3.0%｜`attr` +1.3%（至 1.0000）｜`crosslingual` -0.21%（唯一微跌）。
  precision@10 逐片（`pool=20`）：`longtail` +33.3%｜`price` +4.7%｜`paraphrase` +2.8%｜`colloquial` +2.4%｜`typo` +0.9%，其余 0。
- 🔴 **抽样噪声的一次现证**（全量必要性）：108 条分层抽样里 `exact` 护栏 -9%~-12%（超 2%）⇒ 看起来会否决；
  全量 999 条下 `exact` 实为 **+5.9%~+9.5%**（两档都是涨的）——12 条的小样本把 3 条满分条的抖动放大成了"护栏告警"。
  ⛔ 判据读数只认全量表（样盘只用于定档与冒烟）。

### 90.3 可信度三件 + 一处容量警告

① **量具没漂**：base 档 vs 批270 收口存档（`.qoder-tmp/b270-full.json` 的 `flat`）**IDENTICAL**——
   overall 全等、byType 全等、**999 条 perCase 的 ndcg/precision 差 0**（`.qoder-tmp/b271-vs-b270.py`）；
② **并发只压墙钟**：`concurrency 1 vs 4` 同一 20 条样本 **0 差**（perCase/byType/overall/rerank 全等；
   墙钟 base 4.78→1.31 s、pool_10 17.5→8.02 s）⇒ 全量用并发 4 跑（串行跑一档 999 条要按小时记）；
③ **精排真生效**：`pool=10/20` 档 `appliedCases 999/999`、`seam.suspect=false`（两路腿前缀：`bm25PrefixDiff` 全档 0，
   `knnPrefixDiff` 50=0 / 20=501 —— HNSW approx 随宽度漂，如实报、⛔ 不设硬 gate）。
⚠️ **容量警告（生产相关）**：**池 ≥30 与"多查询并发 + sidecar 单进程 + 8 s 超时"叠加时不稳**，三段现证：
   并发 4 全量 999 条 = `applied 503/999`（`ReadTimeout`+`circuit-open`）；并发 2 全量 999（含争抢窗）= `699/999`
   （且 `longtail` 被失败段拉回 base 水平——queries 按 type 分组、熔断节律覆盖了它，这是"读数被容量污染"的样子）；
   **独占 + 并发 2 + 108 条分层样盘 = `108/108`，零超时，`longtail` 0.552948 与首样盘逐字相同**
   ⇒ 池 30 的**质量**成立（样盘口径 `10: +65.08% / 20: +72.07% / 30: +74.92%`），**超时是容量问题不是质量问题**；
   池 20 在并发 4 全量 999/999 干净 ⇒ 池宽定价点 = **20**（20→30 的质量边际只 +2.85 pp）。

### 90.4 落码值（三处必须是同一个数）与可逆

`Settings.rerank_candidates` 缺省、`parse_config` 的 `_int_or(..., "mall.ai.rerank.candidates", …)` 兜底、
`HybridSearch(rerank_pool=…)` 构造缺省：**10 → 20**（批72-补4 曾 20 → 10 换延迟，本批用 999 条读数收回）。
由 `test_landed_default_pool_is_twenty_by_value` 按**字面值**钉死（⛔ 不写"取自 Settings"那种自证循环）。
⚠️ 延迟代价可陈述：本机 int8 短文本侧车 `tookMs` N=10 256 / N=20 500；**生产长文本档无新读数**
（`docs/api/ai.md` §14.1 的批87：N=20 中位 1393 ms）⇒ 回落 = Nacos `mall.ai.rerank.candidates=10`（一处、无迁移）。

### 90.5 复现命令

```bash
cd mall-ai   # 隧道 `ssh -fN mallcloud` 只读 + 本会话起 ollama + rerank sidecar（int8 缺省）
# sidecar: MALL_INTERNAL_TOKEN=… ./.venv/Scripts/python.exe -m uvicorn rerank_server.server:app --port 8011
MALL_INTERNAL_TOKEN=… PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe jobs/rerank_pool_scan.py \
    --bench-index ai_bench_product_vector --pools 10 20 --targets longtail --out ../.qoder-tmp/b271-full.json
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b271-vs-b270.py      # base 档必须落回批270 存档（IDENTICAL）
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b271-mutation.py     # 11 发变异 + 逐发 sha256 复原
```

## 91. 对齐作业读侧换 `search_after`（批272 · Wave B / B5 · 零 LLM 花费 · mall-ai 基线 734 → **739**）

批272 解掉 §7.2 结构约束 2 的「1 万条硬天花板」：`jobs/embedding_job.py` 读侧分页从 `from/size`
（顶在 `index.max_result_window`，超顶只能抛）换成 **`search_after` 游标**（无窗口概念）。
四处读路径同批换齐：`fetch_pms` / `fetch_vector_state` / `fetch_vector_payload` / `fetch_chunk_state`
（后者 faq/comment 共用，`sort` 由调用方按面给：模块级 `FAQ_SORT` / `COMMENT_SORT`）。

🔴 **A/B 真现证（真 ES；基准索引 `ai_bench_product_vector` 恰 10 000 条 —— 整除边界正是旧实现的炸点）**：
- 旧实现（`git show 59117da:mall-ai/jobs/embedding_job.py` 导出跑）：`RAISED: ai_bench_product_vector
  超过 10000 条 ⇒ from/size 窗口上限，需改 search_after`（20 满页后第 21 次循环 `offset=10000`）；
- 新实现：`pulled=10000 count=10000 ok=True unique=10000`（20 满页 + 1 空页收工）。

**三条不变量（在 `_search_all` 里 fail-loud；失效全是静默的：少拉几条 ⇒ `gone` 支把活向量真删）**：
1. **sort 必传**（请求前拒收）：游标按 sort 值定位，没有 sort 就没有游标；
2. sort 必须是该面**唯一业务键**（`pms.id` 只读现证 `cardinality(id) == _count`；`product_id` 唯一因
   文档 = `_doc/{pid}`；块级面 = `[行id, 块号]` 组合唯一）——并列键会让 `search_after` 跳条/重条；
3. **游标不许停滞**（新页末条 sort == 上一页末条 ⇒ 报错）：并列键或后端没排序的症状，不拦就是死循环；
   另有「满页但末条没有 sort 值」⇒ 报错（拿不到游标的形状）。

**live 对账（压页 `_SEARCH_PAGE=7` 逼真翻页）**：四面 id 集合改造前后**逐条相同**——
`pms 20 / ai_product_vector 20 / ai_faq_vector 48 / ai_comment_vector 4`，各 == `_count`（`.qoder-tmp/b272-live-{before,after}.json`）。

**判据 734 → 739（+5，全在 `tests/test_embedding_job.py`）**：① 10500 条假语料全量拉到且无重复、
页数 = 21 满页 + 1 空页（⛔ 不是 21 —— 整除时要多翻一次空页）；② 第 2/3 页请求体里的 `search_after`
== 上页末条 sort（第 1 页不带）；③ 缺 sort 请求前 raise（一条请求都不发）；④ 停滞游标 raise；
⑤ 满页无 sort 值 raise。假 ES 同批升级为 `search_after` 语义（每条 hit 带 `sort` 值；块级面按
`(行id, 块号)` **数值序**回，⛔ 不用 `sorted(items())` 的字符串序充数——那会给"游标测试走通"的假信心）。

**变异 5 发逐发有牙**（M1 摘 sort 必传检查｜M2 摘「满页无 sort 值」守卫——症状换形成"游标停滞"、
`match` 对不上照样红且必终止｜M3/M4/M5 分别摘 `fetch_vector_state` / `fetch_pms` / `fetch_chunk_state`
的 sort），逐发复原 sha256 全等、零等价假绿。⚠️ 刻意**不**变异「停滞守卫」本身：摘掉它，停滞测试的
假后端每页同内容 ⇒ 真死循环（只有外层 subprocess timeout 才收）⇒ 用 M2 覆盖同一区域。

### 91.1 复现命令

```bash
cd mall-ai
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe ../.qoder-tmp/b272-live.py before|after   # 四面 id 集合对账（压页 7）
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe ../.qoder-tmp/b272-bench.py               # 新实现：10000 条拉全
git show 59117da:mall-ai/jobs/embedding_job.py > ../.qoder-tmp/embedding_job_old.py
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe ../.qoder-tmp/b272-bench-old.py           # 旧实现：RAISED
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b272-mutation.py                                # 5 发变异 + 逐发 sha256 复原
```

## 92. p8 探针的破坏性副作用与根治 + 常驻循环实测（批273 · 尾巴清理批 · mall-ai 基线 739 → **740**）

批273 是"清尾巴"批（不是战役新格：把批268~272 登记的 🟡 能跑的跑掉），一上手踩出一发事故并当场根治。

### 92.1 事故：p8 探针把生产索引净删掉（盲跑）

`probes/p8_hybrid_real.py`（批71 探针⑧）的设计流程 = `DELETE ai_product_vector → ensure_index → embed 20 →
跑判据 → drop_index()`（其 cleanup 可用 `P_KEEP=1` 跳过）。批268~271 的 🟡 一路写着「p8 未跑（恢复后第一条
命令：跑它）」——**但没人登记过它会删生产索引**；批273 盲跑 ⇒ 跑完 `ai_product_vector`（生产三面之一）消失。

- **恢复（~1 分钟）**：`jobs.embedding_job` product 面 `run_tick` —— 向量面 404 ⇒ 空态 ⇒ 建索引 + 从
  `pms`（只读）重 embed 20 条写回。读数：`[1] vector=0 to_embed=20 embedded=20` → `[2] 0/0/0 幂等` →
  `_count=20`。**零数据损失**（内容全部由 `pms` 重建；产物 = 对齐作业的日常形状）。
- **根治**：探针改用专用索引名 **`p8_probe_vector`**（`EsHybrid(index=…)` 与 `DELETE` 都指向它；真链路
  语义与索引名无关）。重跑验收：判据全绿 + cleanup 后 `ai_product_vector` **仍在**（`_count=20`、`_cat/indices`
  五枚齐全）。
- **守卫**：`tests/test_p8_probe_guard.py`（源码级，⛔ 不许换回生产名；变异现证有牙：索引名换回 ⇒ 红；
  复原 sha256 相等）。**教训**：破坏性资产（删/建/灌）的"会删什么"必须写进它自己的 docstring 与台账，
  ⛔ 不能只说"未跑、恢复后跑它"。

### 92.2 常驻循环实测（批268/272 的 🟡 结项）

`python -m jobs.embedding_job --interval 4 --face product`（**真 Nacos 路径**：`load_settings` 读
`mall-ai-dev.yaml` + 凭据 env 假值——product 面不用真凭据）连跑 4 圈，每圈：
`pms=20 vector=20 embedded=0 deleted=0 unchanged=20 payload=0 用时=0.23~0.27s` ⇒ **幂等**，
且判据⑤-4「增量 ≤1 分钟」余量极大。`--once` 两发同形状（第二发 0/0/0）。`fetch_vector_payload` 的
"live 0 补"由本批复核（新灌的已带 payload ⇒ 0 补是正确读数，不再是"未测"）。

### 92.3 内存门挡下的两项（🟡 保留）

本轮想顺带跑 **pool=30 全量干净读数** 与 **生产语料 N=20 延迟**，两者都要 rerank sidecar **载模型**：
当时 `commit avail` 只剩 ~1.0 GB（用户侧占用；批271 开工时 9.8 GB），侧车加载报 **`OSError: 页文件太小
(os error 1455)`**；释放本会话进程后 avail ~3.7 GB 仍失败（加载 + int8 量化峰值更高）⇒ 两项判 🟡，
**等内存空闲（需 ~4-5 GB commit 空闲）**。复现命令在 `logs/2026-10-10-批273-*.md` §5。

## 93. 对齐作业写入档换 `_bulk`（批274 · Wave B / B3b · 零 LLM 花费 · mall-ai 基线 740 → **744**）

批274 把 `jobs/embedding_job.py` 的**写入段**从逐条 `PUT ?refresh=true` 换成 `_bulk`
（商品面 `run_tick` 与块面 `align_chunks` 同批换齐，分片 `_BULK_CHUNK = 1000`；写后显式 refresh 一次；
⛔ `_update` 的 payload 就地补齐没动）。用户「按推荐做」放行；把 B3b 挂"归用户"的那个口径顾虑
（判据⑤-4「≤60 秒可见」）**由读数消解**：

**三档真 ES 实测（1000 条假向量、临时索引，`.qoder-tmp/b274-write-tiers.py`）**：

| 档 | 写段墙钟 | doc/s | 可见性延迟 |
|---|---|---|---|
| A 逐条 `PUT ?refresh=true`（改前） | 19.27 s | 51.9 | 10 ms |
| B `_bulk`（靠 ES 默认 1 s 自动 refresh） | 0.46 s | 2193 | 130 ms |
| C `_bulk` + 末尾显式 `_refresh`（**落码档**） | 0.44 s + refresh 84 ms | 2270 | **16 ms** |

⇒ ① 吞吐 **42-44×**；② 可见性 16 ms 与逐条档同量级 ⇒ ⑤-4 口径不变；③ 混批 upsert+delete 形状现证
（`errors=false`、`_count` 对账通过）。

**A/B（真 ES + 假源 + 假 embed 的整 tick 对读，1000 条；`.qoder-tmp/b274-tick-fake.py`）**：
`build 24.75 s → 0.87 s`（**28.4×**）、第二发 `0.53 / 0.48 s` 幂等、`countAfter = 1000` 两档相同。
🟡 真 embed 的端到端档（1000 条含真向量 / 生产 20 条真 tick）没跑——**内存门**（ollama 载模型 `os error 1455`）。

**语义边界（`_bulk` ≠ embed 档，⛔ 别混）**：`_bulk` 是**部分成功**——`errors=true` 时前几条可能已写入。
处置 = fail-loud 抛出（带失败条目）、已写的不回滚、失败的那些因 `src_hash` 未对上在**下个 tick** 重刷（自愈）。

**判据 740 → 744（+4 新）**：① 写入是一次 `_bulk` 且 NDJSON 形状正确（need+gone 混批、`_id` 对）②
部分失败 raise + 下个 tick 自愈（阳性对照）③ 写后 refresh 恰一次、幂等趟一次都不发 ④ `_BULK_CHUNK`
分片（压到 2 ⇒ 5 条发 3 批）。**迁移 ~15 处旧断言**：`put_calls`/`delete_calls`（逐条端点）降级为**绊线**，
主口径换 `bulk_calls / bulk_indexed / bulk_deleted`；🔴 关键迁移点：几条 `== 0` 断言（"批量失败一条不写"、
"0 误删"）在 bulk 化后若不加 `bulk_calls == 0` 就**恒真假绿**（写走 bulk、逐条计数恒 0）。
**变异 4 发逐发有牙**（M1 吞 `errors`｜M2 不 refresh｜M3 分片失效｜M4 delete 写成空 put），复原 sha256 全等。

### 93.1 复现命令

```bash
cd mall-ai
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe ../.qoder-tmp/b274-write-tiers.py              # 三档：吞吐 + 可见性
PYTHONIOENCODING=utf-8 ./.venv/Scripts/python.exe ../.qoder-tmp/b274-tick-fake.py before|after    # 整 tick 对读
PYTHONIOENCODING=utf-8 python ../.qoder-tmp/b274-mutation.py                                      # 4 发变异 + 逐发 sha256 复原
```

## 94. 查询改写接线的判据口径（批288 · Wave B / B6 案 A + 案 C · 零 LLM 花费 · mall-ai 基线 **744 → 760**）

**两件新件**：`tests/test_query_rewrite.py`（14 条，解析/缓存/门控/不变量）＋ `tests/test_query_rewrite_stream.py`（2 条，真走 `POST /chat/stream`）。

| 判据 | 钉的是哪件事实 | 关键形状 |
|---|---|---|
| 接线真实 | 上一轮的改写**在下一轮变成检索式** | `StubSearch.queries == ["通勤 耳机", REWRITE]`（第一轮逐字等于今天，第二轮才被替） |
| 阳性对照（同一条测试里） | ⛔ 若两条都回改写式，上面那条等于没测 | 无缓存/无指代 ⇒ `queries == ["通勤 耳机"]` 且 `build_query` 锚点先钉住 |
| 前缀隔离 | 协议行不进用户可见流 | 三种分片（整块 / 标签被切碎 / 闭标签单独一块）都得 `visible == 正文`；**这一发抓到一处真 bug**（`</rewrite>` 单独成块时终止换行漏进正文） |
| 模型不按协议 | 一个字正文都不能少 | 纯文本分 5 字一块喂进去 ⇒ 输出与输入逐字相同且 `rewrite == ""`；假 `<rewrite` 到 400 字上限必须原样放行 |
| 案 A 不变量 | **零新增调用**不是口头承诺 | `main.py` 源码里 `stream_text(` 计数 == **1**；`query_rewrite.py` 里 `httpx/openai/requests/app.llm` 全部零命中；`cs.py` 里 `shopping_guide.recommend(` == 1（出口唯一） |
| 门控归属 | 只有 A4 轮加协议 | 断言 `rewrite_expected = "shop" in (cs.get("agent_path") or [])` 存在，且**位置在拼 prompt 之前** |
| 缓存语义 | 一轮有效 + 换题即失效 + 有界 | `take` 两次第二次为空；fp 不符回空并丢弃；`limit=3` 塞 5 条剩 3 |
| 红线：日志 | 只记长度与 hash | `caplog` 里必须出现 `len=`/`sha8=`，⛔ 不许出现改写全文（拿一条含敏感串的用例量） |
| 零正文降级 | 不许空气泡 | 只吐协议行 ⇒ `FALLBACK_TEXT` 在 body 里 + `done.aiFallback is true` + `finishReason == "fallback"` |

**变异四发，逐发有牙**（摘守卫 ⇒ 必须红；每发复原后 `sha256` 与起点全等）：

| 变异 | 结果 |
|---|---|
| M1 `recommend` 里摘掉 `query_override` 的消费 | `1 failed`（接线那条红） |
| M3 `HeadStripper.feed` 改成直通（不截获） | `3 failed`（三种分片全红 = 协议行漏进用户可见流） |
| M4 门控改成 `rewrite_expected = True` | `1 failed`（门不存在/位置错） |
| M5 端到端摘掉 `strip = HeadStripper()`（`main.py`） | `2 failed`（两条 stream 判据全红） |

⛔ 未跑：**效果层**（999 条批量改写 ≈60 万 token，纸面 §5 第二层）—— 要花钱，仍冻结等用户拍；
本文件这一节的全部读数**零真模型调用、零网络、零容器**。Java 侧零改动 ⇒ 门禁 **434** 照引（批287 现证过）。

## 95. 多轮指代集与案 C 覆盖面（批289 · 零检索零模型 · mall-ai 基线 **760 → 766**）

**这一节先推翻一个前提**（一手读数）：`bench/out/queries.json` 那 999 条标注集里
**带指代/省略词的行 = 0/999**，且整表字段只有 `id/type/text/relevant/expectZero/sourceDocs`
——**没有任何历史字段** ⇒ 纸面方案 §5 设计的「999 条批量改写 ⇒ 改写集 vs 原话集」那一枪
**按现有集测不出 B6 修的东西**（一句话本无悬空指代，改写只会同义复述，指标位移是噪声）。
⇒ 本批造一张**构造即标注的多轮集**：`jobs/multi_turn_gen.py` → `evals/multi_turn.json`
（**72 条 = 正类 60 + 负类 12**，75,950 B；seed 20261011；`--n 60` 时负类按 `n/5` 追加）。

| 判据 | 钉什么 | 读数 |
|---|---|---|
| 形状真实性 | 每条正类的 utterance 必须真的含指代词或「X的呢」，且 gold 以画像类目开头、有标注池 | 40 条抽样全过 |
| 锚点不循环 | 「通勤的呢」的场景取**话里**那个（⛔ 不用画像旧场景） | 首版 gold 写错成画像场景，被这条抓住 |
| 换题守卫 | 画像是 A 类、话里点 B 类 ⇒ 兜底必须回空 | 正类 12 条污染 = **0** |
| 阳性对照（同一条测试内） | 类目一致时必须照补、画像没类目必须回空 | `耳机 跑步 这个多少钱` / `""` |
| 覆盖面探针 | `cHitRate` 与逐类命中 | **1.0**，`anaphora 20 / cheaper 20 / ellipsis 20`；`negativeNotDropped 0` |
| 回归防线 | 999 条集测不出 B6 这件事不许被遗忘 | 指代行 **0**、历史字段 **零个** |

⚠️ **口径要说白**：`cHitRate = 1.0` 是在**锚点与本件输出形状同源**的构造集上量的 ⇒
它证明"C 覆盖了自己设计的三种形状且不误伤换题"，⛔ **不等于"改写质量 100%"**。真指标那一枪 =
拿这张表的 `relevant` 池去跑检索（`jobs/bench_eval.py`，要 ES + ollama，**不要钱**），留下一批。

**变异一发**（有牙）：摘掉 `fallback_query` 的换题守卫 ⇒ `3 failed, 3 passed`；复原后 sha256 与起点全等（`ad1337…` 同名件）。
**本批三处自伤如实记下**：① 第一版探针取错字段（`query` 而非 `text`）⇒ 报出"0 命中 / 平均 0 字符"的假读数；
② 负类模板与画像随机配对 ⇒ 偶发"画像类目 == 话里类目"（那本来不算换题），把"全丢"这条判据污染了 2 条；
③ 场景省略档 `next(...)` 会 `StopIteration`（词表里 运动/办公 没有对应模板）。三处都是**夹具/实现错**，不是环境。

## 96. 案 A 的真模型第一枪：协议遵守率 93.33%，以及"字符串相等"为什么不能当判据（批290 · 花 CNY0.091 / 上限 CNY3.00）

**跑法**：`jobs/query_rewrite_batch.py --go --limit 60 --max-calls 60 --max-cny 3 --max-tokens 1200`
输入 = `evals/multi_turn.json` 的 **60 条正类**（12 条换题负类**不发**，它们是尺子）。
模型 = `step-3.5-flash` @ `api.stepfun.com/v1`（生产那枚端点，⛔ 不为了省钱换本地）。

| 读数 | 值 |
|---|---|
| 发数 / 出错 | 60 / **0** |
| **协议遵守率**（输出里有完整 `<rewrite>…</rewrite>`） | **56/60 = 0.9333** |
| token in / out | 7,750 / **40,739**（大头是推理 token） |
| 实际花费（按官网公示单价 0.7 / 2.1 ¥/1M 折算） | **CNY 0.09098**，上限 ¥3 未触发（`stoppedReason` 为空） |
| 与 gold **字符串相等** | **0/60** |
| 与案 C 字符串相等 | 0/60 |
| 与 gold 的平均字符重合（Jaccard） | 0.3276 |

🔴 **这一枪同时否掉了我自己定的判据**：`goldRewrite` 是机械拼接串（`"耳机 跑步 这个多少钱"`），模型交回的是自然话术
（如"500 元以内适合跑步的耳机"）⇒ **字符串相等恒 0 不是模型没改对，是这把尺子量错了东西**。
⇒ 判案 A 只能用**检索指标**（拿 `aQuery` / `C` / `gold` 三种输入分别跑同一张 bench 索引比 nDCG@10 与 precision@10），
   那一枪**不要钱**（要 `cm-es` + 本机 ollama），已列 `next_run_hint` ①。本节的 0.9333 与 0 一起进账，
   ⛔ 不许只挑 93.33% 报、也不许把 `aEqGold=0` 报成"案 A 失败"。

⚠️ **另一条本枪现证的坑（归进判据纪律）**：`--max-tokens` 设 200 时 3 发探价全部**静默回空正文**（推理吃光预算，
`app/llm.py:65` 早就写明这条），于是我量出"遵守率 0/3"——那是**我参数设错**，不是模型不遵守。
⇒ 工装已加 fail-loud：正文空且 `completion_tokens >= max_tokens` ⇒ 记 `error=truncated-empty` 且**不进遵守率分母**
（`scored` 那一档），并把缺省抬到 1200。教训：**"遵守率 0"这类极端读数第一动作是怀疑工装**。

## 97. B6 的效果枪（不要钱）：四档跑同一张 bench 索引 ⇒ **案 C 与锚点逐值相同、案 A 总体 -38.7%**（批291 · mall-ai 基线 **772 → 774**）

**输入**：`evals/multi_turn.json` 的 59 条正类 × 四档 query —— `raw`（原话）/ `c`（案 C 零 LLM 补全）/
`a`（案 A 模型改写，取批290 那份 live JSON 的产物）/ `gold`（机械锚点）。
**跑法**：`jobs/bench_eval.py --queries bench/out/mt/queries_<档>.json --bench-index ai_bench_product_vector --k 10`
（⛔ 不开 L2 精排 ⇒ 零云端花费；`skippedEnv` 四档全 **0**；预登记写在 `bench/out/mt/PREREG.md`，跑前落笔）。

| 档 | nDCG@10 总体 | precision@10 总体 | anaphora | cheaper | ellipsis |
|---|---|---|---|---|---|
| `raw` 原话 | **0.0000** | 0.0000 | 0.0000 | 0.0000 | 0.0000 |
| `c` 案 C | **0.0950** | **0.1085** | 0.1099 | 0.1391 | 0.0369 |
| `a` 案 A | 0.0582 | 0.0729 | 0.0621 | 0.0693 | **0.0432** |
| `gold` 锚点 | 0.0950 | 0.1085 | 0.1099 | 0.1391 | 0.0369 |

🔴 **三条结论（都是读数，不是判断）**：
1. **B6 要修的洞是真的、且是全量的**：`raw` 档 **59/59 条 nDCG@10 = 0**（「这个多少钱」「跑步的呢」什么都捞不到）。
2. **案 C 把洞补到与锚点逐值相同**（差 0.0000 / 0.0000）⇒ 免费的规则档就是当前最优档。
3. **案 A 反而更差**：总体 nDCG **-38.7%**、precision **-32.8%**（相对案 C）；三档里只有 `ellipsis` 微超（+0.0064）。
   最差三发的形状一眼看得懂：A 交回「适合玩游戏的手机」「汽车装饰用品」「车载电器」这类**自然话术**，
   而这张索引的命中靠字面词面（C/gold 用的是画像里的类目原词）⇒ 词面重合掉下来，指标就掉下来。
   ⚠️ 口径：`gold`/C 的锚点**本身就是词面友好形状**，所以这一枪偏袒 C；A 的"更自然"对用户可能更好读，
   但那不是这张尺能证的 ⇒ 要证得换人工/LLM 评判，那是另一笔钱。

**据此改掉一处代码优先级**（`app/agents/cs.py:shop_node`）：原为「先取案 A 缓存，再落案 C」⇒ 改为
**「先案 C，C 补不出来（画像空 / 换题）才取案 A」**；案 A 的定位缩到"画像里没有可补的东西"那一档（它仍是零新增调用，
⛔ 不删）。判据 +2（`test_case_c_wins_when_both_are_available` / `test_case_a_is_the_fallback_when_c_has_nothing`），
变异一发：把顺序换回"A 先" ⇒ **1 failed**，复原 sha256 全等。

⚠️ **预登记的门槛写法也错了**（本批自证）：从 0 起的档**百分比不可定义**（`raw=0` ⇒ `(x-0)/0 = nan`）⇒
"涨 ≥5%" 这类相对门槛对这种档只能改成**绝对量**（本批报 0.0000 → 0.0950 的绝对差）。这条记进纪律。

## 98. 分段延迟量具的判据口径（批293 · 战役 C1 · 八条 + 变异五发）

**这批买的是归属，不是毫秒**。真实延迟来自活体一枪（`mall-ai/bench/out/stage_latency.json`，本机 ES + 本机 ollama + 本机 L1 sidecar，250 案等距抽样、`skippedEnv=0`），那个档案⛔不可复现；本文件的判据全部用**注入时钟 + 假件**，每段自己声明花多少，探针报出来必须逐段对得上。

`tests/test_stage_latency_probe.py` 八条（pytest **774 → 782**，`782 passed / 12.60 s`）：

| # | 判据 | 钉的是什么 | 变异（摘掉/改坏哪一处 ⇒ 红几条） |
|---|---|---|---|
| ① | `test_stage_ms_are_attributed_to_their_own_call` | 每段独立取起止：脚本说 4/30/140/25/2/(8+900) ms，报出来就是这些数 | **M1 把嵌入段收尾挪到 kNN 之后** ⇒ 🔴 2 红（①+②）：`embed` 变 165、`knn` 变 25，串味当场可见；复原 sha256 与起点相同 |
| ② | `test_sum_of_stages_equals_the_span` | 分段之和 = 整趟跨度（生产里混进一次没计时的 await 就露出来） | 同 M1（165+25=190 > 跨度 165） |
| ③ | `test_absent_rerank_is_none_not_zero` | 没装精排 = **这一段不存在**（`None` + 聚合分母 `n=0`），⛔ 不许报 0.0 | **M3 报成 0.0** ⇒ 1 红（本条）；这一格是这批最像结论的假绿 |
| ④ | `test_recall_width_follows_the_production_branch` | `service.py:166`：装精排才放宽到候选池；没装恒 = k | **M2 改成恒 `max(k, pool)`** ⇒ 1 红（本条），且 `bm25/knn` 的入参宽度当场不符 |
| ⑤ | `test_pct_is_the_p12_convention` | 最近秩、不插值，与 `probes/p12_embed_throughput.py:75-78` 同口径；空样本回 0 且**分母另报** | （未单列变异：它是常量对齐，改坏等于改档案口径） |
| ⑥ | `test_every_stage_is_exercised_once_per_case` | 七次调用一次不能少（"数字很小"可能只是压根没发） | 阳性对照型判据：假件计数器全为 1，任何一段被跳过即红 |
| ⑦ | `test_bm25_gets_the_assembled_query_and_embed_gets_the_raw_text` | 喂给 BM25 的是拼装检索式、喂给嵌入头的是**原话**（`service.py:161/177`）；向量真的从嵌入段传进了 kNN 段；一份闸门喂两路 | **M4 把检索式喂给嵌入头** ⇒ 1 红（本条） |
| ⑧ | `test_probe_touches_nothing_on_the_hot_path` | 探针不往生产链路塞钩子：`app/**` 里没有 `p13_stage_latency`、没有 `import probes`；探针自己不构造 `HybridSearch`/`QueryCache`（那会带进缓存那一层，三段全读成 0）、不 monkeypatch | **M5 让探针构造生产门面** ⇒ 1 红（本条，源码级守卫，同批273 那枚 p8 守卫一族） |

🔴 两处工装自伤照实记（都在提交前被抓到）：
1. **抽样形状错** —— 第一枪取 `queries.json` 的**前 250 条**，而那份文件是按档顺序排的 ⇒ 档构成 = `exact 112 + attr 111 + paraphrase 27`，**`price` 那 110 条一条没进**（`range` 闸的成本完全没被量到），其余五档全缺。改成等距 `--stride 4` 重跑，档构成九档各 27~28 条，并把 `caseTypes` 随报告落盘（偏置要看得见）。旧档案留在 `.qoder-tmp/b293/stage_latency-run1-BIASED.json`，⛔ 不许引用。
2. **三档的案集不同** —— 冷启动那条只从 `rerank_on` 档里剔了，另两档还带着它 ⇒ `n` 249/250/250，跨档比 P95 就是在比两个分母。改成**每档都跳过冷启动那条**（第二枪起三档 `n` 全 = 249）。⚠️ 第一枪那份档案是带这个缺陷的，这也是重跑的第二个理由。

**与既有读数的关系**：批252 那枪 B 档（顺序单条嵌入）P50 **139~143 ms**，本枪同一段 **178~186 ms**（高 ~30%）。⛔ 本文件不给原因（本机多了 `qwen2.5-7B` 常驻显存、ES 与 sidecar 同机抢核，两个都 plausible 但都没量）⇒ 登记 🟡 待复量，复量方法 = 停掉 sidecar 只跑嵌入档，逐段对照 `docs/operations/ai-stage-latency.md` §4 第 4 句。

⚪ 顺手登记（⛔ 未修，归用户拍）：`normalize` 段在"含数字但解不出价格"的案子上耗时 p50 **0.008 ms** / p99 **0.015 ms**（250 案里 72 条含数字、其中 27 条是 `2TB`/`600km`/`2.8K屏` 这种型号容量形状，本就不该当价格解）⇒ **"判不了"不花钱**，简报 §3-A 末那一格里担心的形状在延迟侧不成立。

## 99. 成本打印面的活体对账（批294 · 战役 C2 · 真模型 19 发 · 结掉批250 那笔挂了 11 批的 🟡）

**这批的真靶子不是分数，是打印面**。批249 现证过「枪日志 17 发 completion 2xx vs 打印账面 12 发」，批250 查明根因是打印取了 `run_nightly` 收尾的**快照**（`nightly_eval.py:247-248` 早于结构化段 `:692`）并把打印改成现取 `LEDGER.summary_text()`（`:711`）—— 当时只能标 🟡（零服务轮，跑不了真模型）。本批是它**第一次活体现证**。

**跑前披露**（简报 §3-B 第 6 条要求的顺序）：按 `jobs/nightly_eval.py` 的形状估 12 发 / ~14k token，落在本仓历史同类实测（¥0.12–0.27/次问答）的几分钱档 ⇒ 才跑。⛔ 端到端没加量：`evals/nightly_smoke.json` 仍是 **8 条**（`chat 4 + insight 2 + marketing 2`），结构化段仍是 **5 条**（用户 2026-10-09 拍的就是"先零成本、维持 8 条"）。

**闸与额度**：跑前 `cat mall-ai/.nightly_runs.json` = `{"2026-10-03":1,"2026-10-07":1,"2026-10-08":1}`（mtime 10-08 20:54 ⇒ 之后没有任何真跑）⇒ 当日未满，允许跑；⛔ 本批**没动过这个文件**，跑完由 `main()` 自己加 `"2026-10-11": 1`。

### 一手读数（2026-10-11 04:17:40~04:20:26，`mall-ai/.nightly_runs.json` 之外全部现场取）

- 打印面（新鲜账，逐档）：`chat 2 / insight 2 / comment_analysis 2 / text2sql 2 / marketing 2 / rerank_l2 1 / summary 0 / reply_suggestion 0 / judge 8 / unknown 0`。
  🔴 简报点名的四档**逐字命中**：`text2sql 2`、`comment_analysis 2`、`rerank_l2 1`、`insight 2` ⇒ **批250 的 🟡 转 ✅**（这条只以"打印面出现"为判据，⛔ 不许拿分数好看当勾）。
- **逐发对账**：枪日志 `POST https://api.stepfun.com/v1/chat/completions "200 OK"` = **19 发**；打印面逐档相加 = 2+2+2+2+2+1+8 = **19**；每档 `无usage=0` ⇒ **缺口 0**。对照批249 那枪的 17 vs 12（差 5 = 恰好是快照外那五发结构化调用）⇒ 时机缺陷已闭，且这次是**两个独立来源相互印证**（日志行数 vs 账本求和），不是文档自述。
- token 结构：`prompt 4,552 / completion 16,275 / total 20,827`，其中 **`judge` 一档就占 10,687（51%）** ⇒ "评估侧自己的开销"是 nightly 成本结构里最大的一格，⛔ 别把它并进被评能力（`JUDGE_CAPABILITY` 单列就是为这个）。
- 金额：账上照打「未配单价 ⇒ 不折算」（口径：⛔ 不发明单价，`tests/test_cost_ledger.py:99` 钉着这条）；本批只补一句换算**口径**供参考 —— 按批290 已在册的 StepFun 单价（`jobs/query_rewrite_batch.py`：in 0.7 / out 2.1 元每 1M token）算 ≈ **¥0.037**。⛔ 这不是账本给的数，也不是新单价。
- 两段结论：自然段 `ran=True passed=True judge_mean=4.6071 cases=8 below_floor=1 unscored=1`；结构化段 `ran=True passed=False cases=5`；进程退出码 **1**（`RC_FAILED`）。

### 两条红**照实记**（⛔ 不许被"打印面过了"盖掉）

1. `t2s-product-top-price-1` ⇒ `PlannerUnavailable: empty-generation`（`app/text2sql.py:164`）。这一发的形状与批290 现证的 **`truncated-empty` 同族**：推理型模型把 `max_tokens` 花在"想"上、可见正文为空 ⇒ 抛**类型化异常**而不是崩，产品侧降级正确，但**那一条能力没验成**。⚠️ 与批290 的差别在于：那批给改写枪把 `max_tokens` 提到 1200 解决的这一格，`text2sql` 那一路的预算**没跟着改**（归 C2 之外的一格，登记在链上待拍）。
2. `chat-policy-1` ⇒ `ValueError: 裁判回复里没有 JSON 对象` ⇒ 进 `unscored` 桶（不是 `below_floor`，两桶分开的判据在 `test_21`），所以 `cases=8` 里有 **1 条压根没打分**。另有一条低分要写清：`insight-search-1 mean=2.25`（`factuality=1`、`hallucination=1`）——⚠️ **这一条的归因是环境**：本批按最小必要集没起 Java（启动日志现证 `类目词表返回空（fallback=PARTIAL）`、`精排=未配`，另有 2 次 `FAQ 整行取不到（ConnectTimeout）⇒ 政策答案退回片段`）⇒ 洞察那条链拿的是空词表 + 片段退路，**不许读成"产品事实性差"**；要判这一格得起 D 档再打一次。

⚪ 一条**没现证的观察**（登记，不自拍结论）：4 条 `chat` 案只对应 `chat=2` 发被记的生成（19 发总数仍然对得上 ⇒ 差额是**没发**而非**漏记**）。要么这两条案走的是不需要生成的路径，要么答案来自退路 —— 本批没逐案插桩，⛔ 不当结论用。复现第一步不需要改码：**离线**把那 19 发 completion 按 `nightly.log` 的时间戳逐条归到 8+5 条案上（自然段每条案 = 一答 + 一裁；结构化段每条 = 一发），归不出答案发的那两条案就是"答案不是生成出来的"那一格 ⇒ 再决定要不要在 `answer_fn` 前加能力打点（⚠️ 那是生产侧插桩，要单独成批）。

### 判据（本批新增 1 条，pytest 782 → **783**）

`tests/test_nightly_eval.py::test_22_printed_cost_ledger_is_taken_fresh_after_the_structured_leg` ——
把批250 那条"读码结论"升成钉住的**顺序判据**：`print(LEDGER.summary_text())` 的源码位置必须晚于 `await run_structured(` 的**最后一处**（锚点取 `rindex`，⛔ 取第一次出现会让"挪到自然段与前段之间"这种半挪活下来）；反向对照 `"print(report.cost_summary" not in src`；字段契约 `cost_summary=LEDGER.summary_text` 仍在。
变异两发逐发有牙：**M6** 打印退回快照 ⇒ 1 红；**M7** 打印挪到结构化段之前 ⇒ 1 红；两发复原后 `jobs/nightly_eval.py` 的 sha256 与起点逐字相同。
（空分母那一格的判据在批293 已落：`test_stage_latency_probe.py::test_absent_rerank_is_none_not_zero`，本批不重复登记。）

**cost 口径入册**（简报 §3-B 第 5 条）：8 档能力（`chat/insight/comment_analysis/text2sql/marketing/rerank_l2/summary/reply_suggestion`）+ `judge`（评估侧自己）+ `unknown`（未注册标签落这一档并 WARNING，⛔ 不吞也不并进已登记能力）；`calls_without_usage` 单列（"可能停在首 token 之前 ⇒ 账上 0 ≠ 没花钱"）；⛔ 不发明单价。契约面写进 `docs/api/ai.md` §26。

## 100. 零结果率 / 降级率取法的判据口径（批295 · 战役 C3 · 判据 10 条 + 变异四发 · mall-ai 基线 **783 → 793**）

**这个工具唯一的失效方式不是报错，是静默数到 0**（正则不匹配 / 日志级别不对 / 账本文件不在 ⇒ 三种都会打出
一张「全部为 0」的漂亮表格）。所以十条判据按三条来铺（`tests/test_problem_stats.py`）：

| # | 钉的是 | 有牙的方式 |
|---|---|---|
| ① | 生产形状的每轮行必须被回数 | 同一夹具改一个值 ⇒ 读数跟着变（⛔ 恒真的解析器不算解析） |
| ② | 降级分子按**现有码**分档 | `policy-channel-unavailable` 不许计进零结果族 |
| ③ | 空匹配不产比率 | 断言报表出现「一条每轮行都没解析到」且**不出现**比率 |
| ④ | 检索侧按 `rerankApplied`/`rerankReason` 计数 | 三行两假一真 ⇒ `{True:1, False:2}` 且原因 `{ConnectError:2}` |
| ⑤ | 🔴 缺文件 ⇒ 每档写「未观测」而不是 0 | 变异 M3 把「未观测」打印成 0 ⇒ 1 红 |
| ⑥ | 账本在、别的档出现过 ⇒ 缺失那档的 0 才有牙，报表必须点名阳性对照 | 逐 kind 取那一行（表格是 `{kind:<18}` 补齐的 ⇒ ⛔ 不许拿整串字面量比，第一版就是这么假红的） |
| ⑦ | `KINDS` 之外的 kind 单列、⛔ 不吞（与 `app/cost.py` 的 `unknown` 同纪律） | — |
| ⑧ | 零结果族只按**字面后缀** `-not-found` 认（不是新造名） | 变异 M2 改后缀 ⇒ 2 红 |
| ⑨ | 🔴 源码守卫：两行生产日志的**字段名与相对顺序**就是解析器的合同 | 变异 M1 摘掉检索行三件 ⇒ 1 红；M4 把 `degraded=` 挪到 `finish=` 之前 ⇒ 1 红 |
| ⑩ | CLI 端到端（两来源 + `--json`）退出码 0；`--since` 坏格式回 2 | — |

**变异台**（`.qoder-tmp/b295-mut.py`，全程按字节写回）：M1 1 红 / M2 2 红 / M3 1 红 / M4 1 红，
复原后 `app/main.py` sha256 `80cbb6f7c360`、`jobs/problem_stats.py` `a946db1ae47e` **与起点逐字相等**。
⚠️ M4 只红判据⑨、不红判据① —— 因为①用的是夹具自己那行 ⇒ **生产合同只有源码守卫在钉**，
⛔ 别把①读成「解析器与生产已对齐」的证据。

**活体实证的口径**（表在 `docs/operations/ai-fallback-observability.md` §3，这里只记为什么可信）：
账本六档**全部**有活体负例 —— `graph-error` 靠 P10 把真图跑完再把 `replies` 换成畸形形状（⛔ 不改主干）；
两个零结果码 `shop-not-found` / `policy-not-found`；`rerankApplied=false` 两次（本机 dev 里精排**未配**
⇒ `rerankReason=None` 的含义是「没装」不是「坏了」）。反证类计数配了同工装的阳性对照：
`policy-verbatim` 六轮（有据 ⇒ 正常答）与 `policy-not-found`（按设计不答）、`policy-channel-unavailable`
（通道断）三者在同一批里同时出现 ⇒ 「零结果」与「降级」不是同一格。
🔴 工装自己交的两条学费：① **每相位必须独立一枚票**（`sid` 是服务端权威会话号 ⇒ 复用会把上一相位的追问槽位
带进来，第一、二枪的「会飞的扫帚」因此停在 `clarify` 而不是 `shop-not-found`）；
② ✅ **零花费闸换 `state.llm` + `state.llm_no_retry` 曾不够 —— 已由欠账批③（2026-10-11）补全**：当时 `run5`/`run6` 各剩 1 发公网 200 落在
`plan=fixed`（零生成）那一轮、logger 是 `httpx2`。**根因现读定死**：全仓只有两处 `new LlmStream`（`app.state.llm` / `app.state.llm_no_retry`），
但有 **七枚组件在 lifespan 里就把原件抓进自己的 `self._llm`**（`app/main.py` 逐个 `Xxx(app.state.llm_no_retry)`）：
**`analyzer` / `insight` / `summary` / `l2` / `marketing` / `suggester` / `text2sql`**。
⚠️ **第七枚 `text2sql` 是按 `self._llm = ` 全仓 grep 才找齐的** —— 只按"被报出的那几处"改必漏（本会话第一版就只列了六枚）。
p14 的闸现已七枚一并换成本地桩 + **fail-loud 自检**（对不上就中止）；`tests/test_zero_cost_gate_covers_all_llm_holders.py` 从 `main.py` **现读**持有者集合并与探针名单比对 ⇒ **新增第八枚会把门禁打红**。
⇒ 当时那两发 **`usage` 都没回填**（全日志零条数字 `prompt_tokens`）⇒ §26 第 2 条那句「账上 0 ≠ 没花钱」当场成立。
本批真实超支合计：`run3` 3 发（prompt 175 / completion 518 / total 693）+ `run5` 1 发 + `run6` 1 发（后两发无 usage），
⛔ 不折算钱数（`run3` 那 693 token 按在册单价外推 ≈ ¥0.0012，是换算口径不是账本数）。
## 101. T-48① 单号门的活体复证与两发变异（批296 · 链上第 4 行 A3 · 门禁 **434** 不变、IT **279** 不变）

**这批交付的不是"加一道闸"** —— 读码现证那道闸 2026-09-28 就在主干上（`AlipayRefundServiceImpl:83-85`，
提交 `123d9f6 feat(T-48①)`），三件判据网也在（`RefundStatusGateTest` 三条 + `RefundChannelLocalIT` 一条）。
交的是**把口径补齐**：`docs/api/payment-refund.md` §4 那张门序表一直漏着这道门（标题还写「四道门」），
而 `plan/05` 档 A 那行把落点写成 `:80`（现役 `:83-85`）⇒ 本批把它登记进表、补 4.0 节（SLA 口径 / 话术 / 影响面），
并给"闸是真的刹得住"取一手读数。

**现证前置（决定形状的三件事，都是读数不是推断）**：
① `oms_order_return_apply` 的 `company` / `company_no` 两列**在本机 `cm-mysql` 的 `mall` 库里在位**
（`information_schema.columns` ⇒ `company varchar(64) YES` / `company_no varchar(64) YES`）⇒ **本批零 DDL**，
`docs/operations/dba-execution-package-T48-T19.md` §1 那句「我方零 SQL 执行」在本机这一枚库上已是迁后形态，
D92 四步硬序没有被触发的对象；② 退款只有**一条**出钱路径
（admin `POST /returnApply/{id}/refund` → Feign `/internal/returnApply/{id}/refund` → `AlipayRefundServiceImpl.refund`），
`refund_status` 的全部写点（`:134` 成功 / `:166` 失败）都在门之后 ⇒ 没有旁路；
③ 闸的落点在**执行侧**不是申请侧（申请时用户还没寄回、本来就没单号）——这条与开工简报相反，以代码为准。

**读数**（证据落盘：`mall-portal/target/surefire-reports/` 两份报告文件当场 `ls -la` 过）：

| 档 | 命令 | 读数 |
|---|---|---|
| 单测 | `mvn -o -pl mall-portal test -Dtest=RefundStatusGateTest` | **Tests run 6 / F 0 / E 0 / S 0**，`BUILD SUCCESS` / 4.181 s（05:40 那份报告） |
| IT | `mvn -o -pl mall-portal test -Dtest=RefundChannelLocalIT …`（§5 argLine 照抄） | **Tests run 9 / F 0 / E 0 / S 0**，`BUILD SUCCESS` / 类内 43.83 s（真 MySQL，05:43 那份报告） |
| 门禁 | `mvn -o test` | **434 条全绿 / F 0 / E 0 / S 0**，`BUILD SUCCESS` / **27.783 s**；逐模块 `32+0+130+37+225+0+10` 求和自证 = 434 ⇒ 与 `baseline_gate` **相等、不回退**（本批零主干改动、零新判据 ⇒ 基线**不该**涨，也没涨） |

⚠️ **IT 合跑本批没跑 ⇒ `baseline_it_combined` 照引 279**，理由要写清而不是蒙过去：本批**零 IT 增删**
（没新写一条 IT、没改任何 `*IT.java`）⇒ 条数没有会变的那一层；只把受影响的**那一枚类**单独跑了一次拿活体读数
（43.83 s，比合跑便宜两个数量级）。`mall-ai` 那侧一行没动 ⇒ `baseline_mallai_pytest` **793** 同样照引。
🔴 下一枪真数按 §6.5 的「3~4 批取一次」排：距批287 那一枪已经跨 批288~296 共 9 批（这批里 293/294/295 都是 mall-ai 侧、
296 零 IT），**记账：下一枚动 Java 主干或 IT 的批必须先补这一枪**（链上第 5 行 A5 就是 Java 改动 ⇒ 排它）。

**变异两发**（工装 `.qoder-tmp/b296-mutate.py`，还原在 `finally` 里，逐发落 sha256）：

| 发 | 改动 | 期望 | 实测 |
|---|---|---|---|
| M1 | 摘掉 `:83-85` 整段单号门 | 「空单号被拒」那条必须红 | **1 红**：`emptyTrackingNumberIsRejectedBeforeBindingIdempotencyKey` |
| M2 | 把单号门挪到「已退成功」短路**之前** | 顺序判据必须红 | **2 红**：`alreadyRefundedShortCircuitIsNotBlockedByTrackingGate` + `status2PassesTheGate`（后者也拿 null 单号当正向夹具，门一挪就误伤 ⇒ 记为可读的副作用，不是假绿） |

复原凭证（同一枚工装打印）：起点 `sha256 25d4f614ec92…2f1637` ⇒ M1 `cb0cdccc…8d9d` ⇒ M2 `f37acd9f…656a`
⇒ **复原后 `25d4f614ec92…2f1637`，equal_to_base = True**（按字节写回，`newline=""`）。

**阳性对照**（不是"两条断言"，是三条一起才成网）：
`trackingNumberPresentReachesTheChannel`（填了 `SF1234567890` ⇒ 落幂等号**恰好 1 次**、通道**恰好被叫 1 次**）
+ `alreadyRefundedShortCircuitIsNotBlockedByTrackingGate`（已退成功 + 单号为空 ⇒ 照旧短路返回，不被门打死）
+ IT 侧 `missingTrackingNumberIsRejectedEvenWhenApprovalFinished` 的**前置断言**先证夹具那一列真是 NULL，
再证「不落号 / 不写状态 / 不调通道」三件，它的阳性对照是同类的 `stubChannelExecutesRefundAndWritesBackTradeNoAndStatus`
（夹具只差 `company_no` 这一列，那一条能过）⇒ "被挡"不是"整条链路本来就坏"。

**空白串那一半单独钉**：`emptyTracking…` 用 `for (String blank : {null, "   "})` 两趟 ⇒
只判 `null` 的实现会放过"填了一串空格"，而 `isBlank()` 才是与 C 端 `express` 口（`ServiceImpl:178-180`）同一把尺。

**通道口径照旧**：`alipay.refund.enabled` 保持 `false`、`mall.refund.channel=local` ⇒
以上全部是**形状读数**，真支付宝通道未验（§4 表里那格 ⚠️ 不许勾）。

## 102. A5 支付宝功能面：凭据就绪守卫 ①′ 的判据与三发变异（批297 · 链上第 5 行 · 门禁 **434 → 440**）

这批量的是「我方那道守卫装没装、装在哪」，⛔ 不是「支付宝收下了这笔」—— `alipay.refund.enabled` 保持 `false`、
`mall.refund.channel` 在 dev/IT 都是 `local` ⇒ 所有通道侧读数一律 **通道未验**（用户 10-11 03:0x 口径见 **D94**）。

**落点**：`AlipayRefundChannel.ensureUsable()` 的第二问（`:81-85`）+ 清单函数 `unconfiguredCredentials()`（`:97-104`，包级可见给判据）
+ 占位集 `REPO_PLACEHOLDERS`（`:57`）。读的是 `AlipayConfig` 那枚对象，🔴 与 `AlipayClientConfig:17` 建客户端用的是**同一份真值**
（⛔ 不是再抄一份 `@Value`：抄第二份就会出现「守卫视的那格和客户端实际用的那格不是同一格」，那种守卫恒真＝没装）。

**判据 6 条**（一枚新类 5 条 + 服务侧 1 条）：
- `AlipayRefundChannelCredentialTest` —— 阳性对照 `fullyConfiguredChannelIsUsable`（四格齐 ⇒ 放行）；
  顺序 `switchIsReportedBeforeCredentials`（开关没开时报的是开关那句、⛔ 不同时报凭据）；
  逐格点名 `eachMissingCredentialIsNamed`（四格 × {null, 空白串} 八趟）；
  占位值 `repoPlaceholderValuesAreRejected`（`your appId` / `your alipayPublicKey` / `CHANGE_ME` / `your appPrivateKey` / 带空格版，
  🔴 每格**两半**都断：既断被点名、也断 `ensureUsable()` 当场拒；阳性对照 = `9021000yourownappid12345` 这种含 `your` 子串的真值形状必须放行）；
  多格齐缺 `multipleMissingCredentialsAreAllListed`（一次列全，⛔ 不许修一格报一格）。
- `RefundStatusGateTest.enabledSwitchWithoutCredentialsBindsNothing` —— 钱的影响面：`bindings == 0` 且 `statusUpdates == 0`
  （缺凭据不许占 `RF4-1`；占了之后重发会被读成「正在处理中」）。

**读数**（跑前先删同名旧报告，报完 `ls -la` 核 XML 在盘）：
定向 `mvn -o -pl mall-portal test "-Dtest=AlipayRefundChannelCredentialTest,RefundStatusGateTest,RefundChannelSelectionTest,RefundIdempotencyGateTest,AlipayRefundServiceTest"`
⇒ `Tests run: 22, Failures: 0, Errors: 0, Skipped: 0` / BUILD SUCCESS（逐类 3 + 4 + 7 + 5 + 3）。
门禁 `mvn -o test` ⇒ **440 全绿 / BUILD SUCCESS / 27.845 s / F=E=skip=0**，逐模块 `32 + 0 + 130 + 37 + 231 + 0 + 10 = 440` 自证。
🔴 增量唯一来源 = portal 那一档 225 → **231**（+6 全属本批两枚文件），⛔ 别处一枚没动。
工装日志在盘：`.qoder-tmp/b297/gate.log`（第一枪 440）、`gate2.log`（终态那一枪 440 / 27.845 s）、`targeted.log`、`targeted2.log`、`mut-run.log`。

**变异三发**（`.qoder-tmp/b297/mutate.py`，还原在 `finally`，逐发核 sha256）：

| 发 | 刀口 | 红几条 | 红的用例 |
|---|---|---|---|
| M1 | 摘掉 `ensureUsable()` 里整格凭据守卫（只看开关） | **4** | `eachMissingCredentialIsNamed` / `multipleMissingCredentialsAreAllListed` / `repoPlaceholderValuesAreRejected` / `enabledSwitchWithoutCredentialsBindsNothing` |
| M2 | 占位集 `REPO_PLACEHOLDERS` 清空（忘换占位符不再被拒） | **1** | `repoPlaceholderValuesAreRejected` |
| M3 | 把服务里那句 `refundChannel.ensureUsable()` 挪到 `invokeChannel` 之前（= 落在幂等号之后） | **2** | `enabledSwitchWithoutCredentialsBindsNothing`（`bindings` 变 1）+ `switchIsCheckedBeforeStatus`（报的是「尚未处理完成」而非开关文案） |

🔴 **M1 的第一版只红 3 条，存活的那一条正是 `repoPlaceholderValuesAreRejected`** —— 那一格当时只断 `unconfiguredCredentials()`
返回的清单、没断 `ensureUsable()` 抛不抛 ⇒ 把守卫整个摘掉它照样绿。补上 `assertThrows` 后重跑 M1 才红 4 条。
按 §6.2「变异证明」的原意记进台账：**存活那一发不是运气，是判据没牙**（这条是本批唯一由变异台反 Push 出来的判据改动）。

**复原**：`AlipayRefundChannel.java` 变异前后逐字相等 `ca024aab953185ca7212de2211ee8b622f06d8f1dd80c0b35c60b065f39b87b0`；
`AlipayRefundServiceImpl.java`（M3 动的那枚）`25d4f614ec9201a88cc0032e09840ca3eb25aba6347b9a8cc2b03ba55f2f1637`
⇒ 与批296 台账里那一枚 **同一串**（`25d4f614…2f1637`），交叉证明本批没把主干留在变异态。
⚠️ 收口态的 `AlipayRefundChannel.java` sha 与上面第一串**不同**：变异轮之后又改了注释里两处 yaml 行号引用
（`mall-portal-prod.yaml:32-34` → `:33-35`）⇒ 零行为差异、零测试改动，如实登记这一格。

**工装两条坑（入册）**：① `subprocess.run(["bash", "-c", …])` 在本机 PATH 上会解析到 **WSL 的 bash** ⇒
`execvpe(/bin/bash) failed: No such file or directory`；改用 `["cmd", "/c", "mvn", …]` 直传参数列表
（⛔ `shell=True`，⛔ 裸 `["mvn", …]` 是本机那条 `FileNotFoundError`）。
② surefire 的行有两种形状：汇总 `Tests run: N, Failures: …` 与逐类 `… -- in 类名`。
按 `split(",")` 取数会把首枚 `Tests run: 12` 当 `键:值` 而 `IndexError` ⇒ 用整行正则，
且**先滤掉带 ` -- in ` 的逐类行**再取末条（否则双倍计数，12 会变 24）。
## 103. T-42「只改不删」的判据网补齐：七类子表最后两类（批298 · 链上第 6 行 · 门禁 440 不回退）

**这批量的是「守卫有没有判据钉」，不是「守卫装没装」** —— 守卫批15 就在（提交 `8000780`，`PmsProductServiceImpl:277-285`
的 `replaceOnlyWhenSubmitted`；SKU 那支在 `:332-384`）。

**为什么补**：那道守卫管的是**七类**子表，而 `ProductUpdateGuardIT` 原来只断了五类（SKU / 阶梯 / 满减 / 属性值 / 会员价）——
`cms_subject_product_relation` 与 `cms_prefrence_area_product_relation` 这两类**夹具里没有行、也没有任何断言**
⇒ 把这两处守卫摘掉，本类照样 4/4 全绿。这正是 §6.2「变异证明」要抓的「装了没人钉」。

**补的四件**：① 夹具各插 1 行 + **前置断言**（`==1`）—— 没有它，下面那条"不许清零"断的就只是 `0==0`（假绿形）；
② 判据①（payload 不带这两类）各加一条「行数逐字不变」；③ 判据② 把 `subjectProductRelationList:[]` 纳入清空档
（清空能力 ⛔ 没被收窄误伤），并拿**同一次调用里未提交**的优选专区做反向对照；④ 清理段两张表各断"不留残留"。

**读数**（跑前 `rm -f` 同名旧报告，报完 `ls -la` 核 XML 在盘）：
`-pl mall-admin -Dtest=ProductUpdateGuardIT` ⇒ **Tests run: 4, F=E=S=0 / BUILD SUCCESS**（真 MySQL、Testcontainers 自起自收）；
门禁 `mvn -o test` ⇒ **440 / BUILD SUCCESS / 39.815 s**，逐模块 `32+0+130+37+231+0+10` 求和自证 ⇒ 零回退；
IT 类数**没变**（断言加在既有方法内，不新增 `@Test`）⇒ `baseline_it_combined` 仍 **279**。

**变异三发，逐发核「红的是哪条断言」**（`.qoder-tmp/b298/mutate.py`，刀口只有 `replaceOnlyWhenSubmitted` 的 null 早退那一行）：

| 发 | 刀口 | 红几条 | 红的断言 |
|---|---|---|---|
| M1 | `!tableName.startsWith("cms_")`（两处 cms 守卫同时失效） | **2** | ①「没提交专题关联」+ ②「没带优选专区 ⇒ 还在」 |
| M2 | 只放过 `cms_prefrence_area_product_relation` | **2** | ①「没提交优选专区」+ ②「没带优选专区 ⇒ 还在」——**专题那两条不响** |
| M3 | 只放过 `cms_subject_product_relation` | **1** | ①「没提交专题关联」——**优选专区不响** |

⇒ 两类的牙**互不串味**（M2 只红优选专区、M3 只红专题），⛔ 不是"随便红一条就算有牙"。
复原：`PmsProductServiceImpl.java` 变异前后逐字相等 `983d8fc86855855a0fc4213b5b8f9d4c2b0a2a333c58150b845db60c194820a6`。

**工装一败入册（第 4 条）**：surefire 的**类级汇总行在失败时前缀是 `[ERROR]` 而不是 `[INFO]`**
⇒ 只按 `^\[INFO\] Tests run:` 取汇总，红的枪会被读成"无汇总行"（本批第一版脚本就这么把它读成 `-1`，差点误判成"不符预期"）。
## 104. A4 入账时点：判据三条与变异复证（批299 · 链上第 7 行 · 门禁 440 不回退）

这批量的是「入账那一下发生在哪个时点」，⛔ 不是"积分功能有没有"。口径定稿在 **D95**（前半已交付、后半未落码）。

**账面与代码的一处会误导人的落差**：`plan/08` 的 P-23 卡与台账写「入账路径已由批79/114 落码」，而 **D76** 的一手依据（09-30 读码）写的是
「`updateIntegration` 三处调用点全是扣/退，**没有一处是加**」—— 两句不矛盾但会误导：**加账不走 `updateIntegration`**，
入口是 `UmsMemberServiceImpl.addIntegrationAndGrowth()`（`paySuccess:404-405` 与评价链 `:832` 两处调用点）。
⇒ 判据与口径一律以代码为准（本批实测）。

**三条判据（`OrderCalcAndIdempotencyIT:594-643`）**：① 支付成功 ⇒ `ums_member` 两列按本单可得值增加（**逐值比**；夹具把
`gift_growth/gift_point` 抬到非 0，否则 +0 是**恒真**——这条前置断言本身是批79 加的）；② 连调两次 `paySuccess` ⇒ 只入一次
（阳性对照：第一次确实加了）；③ **未支付 ⇒ 两列一分不动**。

**变异两发（证明 ③ 的牙专咬"时点"）**：

| 发 | 刀口（`OmsPortalOrderServiceImpl`） | 红 | 读法 |
|---|---|---|---|
| M1 | 把入账从 `paySuccess` **挪到下单处** | **①③** | ③ 当场红 ⇒ 咬的是"入早了" |
| M2 | 只从 `paySuccess` **摘掉**那次调用 | **①②**（③绿） | ③ 对"没入"不响 ⇒ 与 M1 互为对照 |

**读数**：`-pl mall-portal -Dtest=OrderCalcAndIdempotencyIT` ⇒ **Tests run: 21, F=E=S=0 / BUILD SUCCESS / 49.53 s**（真 MySQL，Testcontainers 自起自收）；
门禁 `mvn -o test` ⇒ **440 / BUILD SUCCESS / 29.109 s**，逐模块 `32+0+130+37+231+0+10` 求和自证（⛔ 本批**零生产代码改动** ⇒ 持平是预期）。
**复原**：`OmsPortalOrderServiceImpl.java` 变异前后逐字相等 `7586589ed1c00596a679a7c013d3fd48a0072b405b8173c01109a9187e8a4956`。

**两条本批新入册的工装事实**：① `mall-portal` 的 Java 源是 **CRLF**（本类 `OmsPortalOrderServiceImpl.java` 现读 `CRLF=1171 / LFonly=0`）
⇒ 变异刀口若按 `\n` 拼串会**零命中**（本批第一版脚本就报"刀口不唯一（0 处）"）；判据脚本一律按字节拼 `\r\n`。
② `mvn -o -pl mall-portal test -Dtest=Class#m1+m2+m3` 的**方法级选择**可用，用来做变异轮省掉整类成本（本批变异两发各只跑 3 条）。
## 105. T-19 秒杀限购唯一键（生成列版）：判据库现证 + 两发变异（批300 · 链上第 8 行 · **零 DDL** · 门禁 440 不回退）

这批量的是「取消后能不能重买」这条规矩的**三件在不在**：生成列、唯一键、以及钉它的判据。

**先证前置（否则整批就是在空转）**：只读 `information_schema`（本机判据库 `cm-mysql` 的 `mall`）现读
`oms_seckill_purchase` ⇒
- `active_flag` = `tinyint` `VIRTUAL GENERATED`，表达式逐字 `if((cancelled = 1),NULL,1)`；
- `uk_member_session_product_active` = `(member_id,session_id,product_id,active_flag)`，`NON_UNIQUE=0` **在位**；
- 🔴 **旧索引 `uk_member_session_product` 命中 0** ⇒ 三步 DDL（加生成列 → 建新键 → **删旧键**）**三步全在**；
- 表 **8** 行 / `cancelled=1` **5** 行 / `active_flag IS NULL` **5** 行（NULL 数 == 取消数，语义逐字相符）。

⇒ **D92 四步硬序没有触发对象**：本批**没做备份、没发任何语句**（`docs/database/schema-changes.md` 只按字节校准那条陈旧描述，
不新增执行行 —— ⛔ 没为"走过场"而备份）。代码那半也在主干（批18「取消退资格」；`SeckillDao.xml:66-90` 的 `selectPurchase` 带 `AND cancelled = 0`）。

**判据两半（缺一即"取消后重买"不成立）**：服务侧 `SeckillConcurrencyIT:379-411`（仍占位的记录 ⇒ `LIMITED/-3` 并回显原单；
超时取消过的不再挡）+ 库侧 `SeckillGuardIT.timeoutCancelFreesRebuySlotWhileStillActiveRowKeepsBlocking`（活性行没了就插得进）。

**变异两发（刀口都在 `SeckillDao.xml`，该文件现读 LF-only）**：

| 发 | 刀口 | 红 | 读法 |
|---|---|---|---|
| M1 | `selectPurchase` 去掉 `AND cancelled = 0` | **1** 条 = `purchaseRecordBlocksRebuyEvenWhenCancelled` | 服务侧"放行那半"有牙 |
| M2 | `countOccupied` 去掉同一过滤 | **2** 条 = `rebuildAfterKeyLossSubtractsUncancelledOccupancy` + `reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish` | "占用量只算未取消"这两条口径有牙 |

**读数**：IT `-pl mall-portal -Dtest=SeckillConcurrencyIT,SeckillGuardIT` ⇒ **34/34（24 + 10）/ BUILD SUCCESS / 54.83 s**（真 MySQL，Testcontainers 自起自收；
报告在盘 `15:12:44` / `15:12:48`）；门禁 `mvn -o test` ⇒ **440 / BUILD SUCCESS / 26.428 s**，逐模块 `32+0+130+37+231+0+10` 求和自证（⛔ 本批零代码改动 ⇒ 持平是预期）。
**复原**：`SeckillDao.xml` 变异前后逐字相等 `bd6bafcea5951051027bc3dd3ccd7b65e7fb4eb49dc0f1a4e50c6da804491dbc`。

**残余（⚪ 非本批能办）**：**生产库**那一步 DDL 仍未执行（我方无通道，执行包 §1/§2 已写明"A 档：dev 已落、只差生产"）。
本批把"可达侧零欠账"这半用本机判据库的读数钉住，⛔ 不把"生产未执行"读成"这功能没做"。
## 106. E1 备份第二副本（`F:\commercemind备份`）与「从 F 那份恢复」的演练读数（批301 · 链上第 9 行 · 零 DDL · 零代码）

这批量的是「另一份备份在不在、那份本身能不能恢复」，⛔ 不是"备份脚本有没有跑"。

**第一副本（当场新做）**：`bash document/sh/local-backup.sh` ⇒ **5 段全 OK / fail 0 / skip 0 / exit 0**
（为了凑齐 5 段，按 §3.9 点名起了 `cm-nacos`/`cm-mongo`/`cm-minio`/`cm-es` 四件，练完已停净；`cm-mysql` 是用户的，未动）。
产物与量级：`mall-2026-10-11.sql.gz` 72,841 B（**对象数 85** = 期望值）、`nacos-…tar.gz` 2,916 B（dataId **7**）、
`mongo-…archive.gz` 2,601 B、`minio-…tar.gz` 20,063,066 B（**xl.meta 239 个** = 期望值）、`es-indices-….txt`（五索引口径）。

**第二副本**：整目录拷到 **`F:\commercemind备份\2026-10-11\`** ⇒ 逐文件 sha256 与 H 侧**逐字相等**
（6 个文件、字节不等 0、F 侧无多余文件；`minio` 那枚 20,063,066 B 亦相等）。`F:` 现读 40G / 已用 34G / 可用 **6.2 G**（本份占 20 M）。

**「从 F 也能恢复」演练**（🔴 灌的是 **F: 那份**，⛔ 不是 H 的）：
- 一次性库 `docker run`（`mysql:8.0`、`--memory 768m`、只发布 `127.0.0.1:33061`、口令**随机生成且只在内存里传**、
  ⛔ 不落文件/不落日志、⛔ 不碰七件与 `commercemind_*-data` 卷）；
- 灌入 `F:\commercemind备份\2026-10-11\mall-2026-10-11.sql.gz`（解压 **436,285 B**）⇒ exit 0；
- 两库 `version()` 同为 **8.0.46**；
- **逐表内容 md5：83 / 83 张相等**，不等集合 = 空；总行数 **现库 2326 = 恢复库 2326**
  （比法照批286：从 `information_schema.columns` 按 `ordinal_position` 拼 `CONCAT_WS` + `GROUP_CONCAT(ORDER BY 全列)` 再 `MD5`，⛔ 不用 `CHECKSUM TABLE`）；
- 收尾 `docker rm -f mall-restore-b301` ⇒ 容器已删。

**口径（照实说，别拔高）**：`F:` 与 `H:` 是**同一台机的两个分区** ⇒ 本批交付的是**第二份副本**（防单点文件损坏/误删），
**不是异机/异地副本**；「定时每天一次」也仍然没挂（批287 那条计划任务已按用户令删除，⛔ 不自行挂回）。
⇒ 现在能说的是「**两份都在、且都能恢复出与现库逐表等价的库**」，仍然**不敢说「数据丢不了」**（整机故障 / 同一批误删两份都挡不住）。

**工装一败入册**：查现库时第一版写成 `docker exec cm-mysql sh -c "... mysql -e \"<SQL>\""` —— SQL 里带单引号（`'|'`/`'<NULL>'`）
被 shell 拆坏，报 `ERROR 1064`；改成 **SQL 走 stdin**（`docker exec -i … sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B -D mall'`）才干净，
而且这样口令**始终留在容器内**展开，⛔ 不需要把它取到宿主或写进任何文件。

## 107. T-42 同族的第三处：商品分类 `update` 的筛选属性（批305 · 欠账批① · 门禁 **440 → 443**）

**治的缺陷**：`PmsProductCategoryServiceImpl.update` 改前是 `if(!CollectionUtils.isEmpty(attrIds)){删+插}else{删}` ⇒
**载荷缺键（`null`）** 与 **提交空数组（`[]`）** 挤在同一支 ⇒ 少提交一个键就把该分类的筛选属性**静默清空**、不报任何错。
与批15（商品 `update` 七类）、批298（其中最后两类的判据网）**同形状** ⇒ 同一条口径「**键在才动、键不在不碰**」（对照实现 `PmsProductServiceImpl#replaceOnlyWhenSubmitted`）。

**改法**：`attrIds == null` ⇒ 只打一行 info 日志、⛔ 不碰表；`[]` ⇒ 删一次不插；非空 ⇒ 删 + 插（原语义）。落点 `PmsProductCategoryServiceImpl:80-92`（并新增一个 `LOGGER`）。

**判据（A 档零服务、纯 Mockito）**：`mall-admin/src/test/java/com/dev/mall/service/impl/PmsProductCategoryUpdateGuardTest.java` **3 条** ——
① 缺键 ⇒ `relationMapper.deleteByExample` **never** + `relationDao.insertList` **never**，且**阳性对照** `categoryMapper.updateByPrimaryKeySelective` **times(1)**（证明不是"整条 update 早退了"）；
② `[]` ⇒ 删一次、插 never；③ `[7,8]` ⇒ 删一次 + 插一次且 captured 两条（逐值比 `productAttributeId` 与 `productCategoryId`）。
🔴 用 `verify(never())` 钉「这条 SQL 到底有没有被调」，⚠️ **不靠"结果为零"反证** —— 接口上有 `@Transactional`，"清空"与"压根没动"在库里读出来可能一样（批156 的教训）。

**变异两发（逐发有牙、按字节改、`try/finally` 还原）**：M1 还原成改前的缺陷形状（缺键与空数组同支）⇒ ① 红；
M2 把 `[]` 也并进"保持原样"支 ⇒ ② 红。起点 sha256 `a9c1ca967926cf75…`，复原后**逐字相等**。

**读数**：门禁 `mvn -o test` **BUILD SUCCESS / 33.590 s**，逐模块 `32 + 0 + 130→133 + 37 + 231 + 0 + 10` = **443**（+3 全属本批）。IT / pytest 本批未跑（无 IT 改动、`mall-ai` 一行未动）⇒ 照引 **279 / 806**。

**同族另两处判为 ⚪ 非缺陷（本次判定，⛔ 不改）**：
- `UmsRoleServiceImpl.allocMenu:87-100` / `allocResource:103-116` —— **专用 alloc 端点**：方法参数**本身就是**那张全量关系表，"传空 = 清空所有"是端点契约（不是 "update 载荷里少一格"）；且"不带键"是 `null` ⇒ `for (Long x : menuIds)` / `menuIds.size()` 当场 **NPE 500（响亮）**，⛔ 不是静默；`@Transactional` 在两方法上（`UmsRoleService:57/63`）✓。
- `SmsCouponServiceImpl.update:140-154` —— 由 `useType` **显式门控**（只有 `useType` 说 1/2 才动那两张关系表），且"不带键"是 `couponParam.getUseType().equals(2)` 的 **NPE 500**（响亮）；`@Transactional` 在接口上 ✓。
⇒ 三处**不是同一种形状**（"静默清空"只有分类那一处）⇒ **只修一处** + 判定写进契约表（`docs/api/product-admin.md` §4 新增一行）。

## 108. D95 第二半 · 退款成功时的积分/成长值冲销（欠账批② · 门禁 **443 → 449** · IT **279 → 280**）

**治的缺口**：退款链路**从来没有**积分/成长值冲销（全仓 `grep 冲销` 零命中）⇒ 钱退了、当初挣的分还在。用户 10-11 令「完成剩余欠账」⇒ 三条待拍按**推荐代定**（负数策略 = **允许负数**；幂等 = **`refund_status` 的 CAS**；退多少 = **按 `return_amount/order_pay_amount` 比例**），口径全文见 `docs/decisions.md` **D95** 末节。

**落点**：`AlipayRefundServiceImpl.markRefunded` —— 成功态由无条件写改成 `PortalPaymentDao.markRefundSuccessOnce`（CAS）：
```sql
UPDATE oms_order_return_apply SET refund_status = 1 WHERE id = #{applyId} AND (refund_status IS NULL OR refund_status <> 1)
```
只有影响 1 行的那一次才继续做"只许一次"的副作用（积分/成长值冲销挂在这个返回值上）。冲销本身 = **同一入口的负数调用**
（`UmsMemberServiceImpl.reverseIntegrationAndGrowth` → `addIntegrationAndGrowth(id, -i, -g)`，⛔ 不是第二套加账路径；等级那条只升不降 ⇒ 不降档），
**失败只 warn、不阻断退款**（与券退还那条同口径）。`RefundContext` 加 `memberId/orderIntegration/orderGrowth` 三格，来源 `oms_order`（⛔ 不现读 `ums_member`）。

**判据（A 档零服务 / 零容器）**：`mall-portal/src/test/java/com/dev/mall/portal/RefundIntegrationReversalTest.java` **6 条** ——
① 整单退 ⇒ 逐值（100/50）；② 部分退 591.05/600 ⇒ 99/49（HALF_UP）；③ **CAS 抢输 ⇒ 一次都不冲**；④ 冲销抛异常 ⇒ 退款**不**受影响（`assertDoesNotThrow`）；
⑤ 会员读不到（`memberId=null`）⇒ 跳过不炸；⑥ `integration/growth=0`（秒杀单那类）⇒ 照调一次传 0，⛔ 不给它开第二条路。
**真库一格**：`RefundChannelLocalIT:refundSuccessReversesPointsProportionallyInTheRealDb` —— 夹具订单 `integration=100/growth=50`、
退 591.05/实付 600 ⇒ 退款成功后回读 `ums_member`，断言**前后差值** −99 / −49（⛔ 不钉会员行的绝对值 —— 那是共享夹具，不是本类产权）；阳性对照 = 先断 `refund_status==1`。

**变异三发（逐发有牙、按字节改、`try/finally` 还原）**：M1 摘掉 `if (won > 0)` 那道 CAS 门 ⇒ ③ 红；M2 catch 里改成 `throw e` ⇒ ④ 红；M3 `proportionalPoints` 恒返全额 ⇒ ② 红。起点 sha256 `dd45aed39dc70669…`，复原后**逐字相等**。

**读数**：门禁 `mvn -o test` **BUILD SUCCESS / 42.529 s**，逐模块 `32 + 0 + 133 + 37 + 231→237 + 0 + 10` = **449**（+6 = `RefundIntegrationReversalTest`）。
IT `RefundChannelLocalIT` **10/10**（真 MySQL / Testcontainers，44.53 s；新增那一格）⇒ `baseline_it_combined` **279 → 280**；`baseline_mallai_pytest` 照引 **806**。
**口径不拔高（如实登记的两处残余）**：① 冲销失败只落一条 warn ⇒ 仍可能出现"钱退了而积分未冲销"，**当前没有失败账能看见它**（与 D82① 同族）；
② 幂等位是**申请级**的（订单级没有"已冲销"位）⇒ 同单多申请各退成功会各冲一次 —— 现行流程不可达，根治要 DDL（按 D92 另议）。

## 109. ⑤#2：降级原因落进问题账本（欠账批③ · pytest **806 → 808**）

**治的缺口**：`turn-degraded` 那一笔账改前只有 `degraded=True` ⇒ 「精排**坏了**（http-429）」与「精排**压根没装**」在账本里长得一模一样，运维分不开这两种处置完全不同的情况（`docs/operations/ai-fallback-observability.md` 取法节原那条 ⚠️）。

**改法（两半）**：① 图那半 `app/agents/cs.py` shop 节点 —— 精排回落时把 `rerank-<rerankReason>` 写进 **sink**（`sink["degraded_reason"]`）；
🔴 **⛔ 不走 state**：LangGraph 的 state 只认 `MallState` schema 里声明过的键，`out` 里多挂的键会被**静默丢掉**
（本批第一版就栽在这里：`out["degraded_reason"]` 直接 `KeyError`）。② 记账那半 `app/main.py:964` —— `PROBLEMS.record("turn-degraded", …, degradedReason=sink.get("degraded_reason"))`。

**判据 2 条**：`tests/test_cs_graph.py::test_shop_rerank_fallback_marks_degraded_and_carries_the_reason`（`build_graph` 直驱 shop 节点 + 429 精排替身 ⇒ `out["degraded"] is True` 且 `sink["degraded_reason"]=="rerank-http-429"`）；
`tests/test_graph_fallback.py::test_8_degraded_turn_records_why_it_degraded`（真走 `/chat/stream`，monkeypatch 把 `PROBLEMS.record` 换 spy ⇒ 那一笔带 `degradedReason`；**阳性对照** = 同一笔的 `finishReason` 仍在）。

**变异两发（逐发有牙、按字节改、`try/finally` 还原）**：M1 图那半不写 `degraded_reason` ⇒ 判据① 红；M2 记账那半不带 `degradedReason` ⇒ 判据② 红。起点 sha256 `cs.py e5a85920…` / `main.py 8aeee623…`，复原后**逐字相等**。

**读数**：pytest **806 → 808**（+2 全属本批）；零容器、零真模型、零花费。
🟠 **工装事实入册**：`open_stream` 返回的是 SSE **全文**（生成器已耗尽）⇒ `finally` 里那次记账**确实会跑**；
但按"读账本文件 + 内存环"去认领会被同会话别的用例污染（首版实测 `load()` **0 行**、`snapshot()` **空**）⇒ 认领该用 **spy 盯记账调用**（本批选它）或**按 `traceId`**。

## 110. ⑤#3 收口：零花费闸补全七枚"装配期持有者"（欠账批③ · pytest **808 → 810**）

**治的缺口**：p14 的零花费闸只换 `app.state.llm` / `app.state.llm_no_retry` 两枚**引用**，而 **七枚**组件在 lifespan 里已把原件抓进 `self._llm`
（`analyzer`/`insight`/`summary`/`l2`/`marketing`/`suggester`/`text2sql`，`app/main.py:163-232`）⇒ 它们真跑起来照样打公网（`run5`/`run6` 各漏 1 发）。

**改法**：`probes/p14_fallback_observability.py` 新增模块常量 `HOLDERS`（七枚）+ 装配后**逐枚把 `_llm` 换成本地桩** + **fail-loud 自检**（任一枚不是那枚桩就中止并打印漏了谁，⛔ 不带漏子跑）。

**守门判据 2 条**：`tests/test_zero_cost_gate_covers_all_llm_holders.py` —— ① 阳性对照「两把尺子都真抽到了东西」（各 ≥7，防"空集==空集"假绿）；② **从 `app/main.py` 现读**所有 `app.state.X = Xxx(app.state.llm_no_retry)` 的持有者集合，与探针名单**集合相等**。
**变异一发**：把 `text2sql` 从 `HOLDERS` 摘掉 ⇒ **2 failed**；复原 **sha256 逐字相等**。⇒ **谁新增第八枚，门禁就打红**（这正是本会话第一版"只列六枚"漏掉 `text2sql` 的那一类）。
**读数**：pytest **808 → 810**；零容器、零模型、零花费。⚪ **未做**：真跑一次 p14 验"零漏"（要档 E 全栈 + 真模型那 11 相位），本批只做**静态完备性**那一半。

## 111. 工具错误契约的两处欠账：业务码拒绝的 message + text2sql 形状修复轮（批309 · 新开非链 · pytest **810 → 817**）

**治的缺口**（两处都**已经写在源码注释里**、只是一直没修 —— 这就是本批的起点，不是新发现）：

1. `app/java_client.py` 的 `AiQueryResult` docstring 自承「`_get/_post` 把 body 拍平成 `detail=code=500`
   ⇒ 拒绝原因就丢了」，而 `ai_query` 补了 `rejectedGate/reason` 之后 `_get`（`:264`）与 `_post`（`:290`）**没跟着补**。
2. `app/text2sql.py::plan()` 一发定生死：`QueryShapeInvalid` 直接抛，模型没有机会看到**那句可执行的校验文案**。

**改法与口径**：

- `_biz_detail(body)` ⇒ `code=<码>[:<服务端 message>]`，message 封顶 120 字（它上行到 `grounding.reason`
  与出帧的 `finishReason`）。🔴 键名是 `message` —— 由 `RequestParamGuardInterceptor:81`
  （`CommonResult.validateFailed`）+ `CommonResult:16`（字段名）**现读确认**，⛔ 不照文档猜、不顺手兼容 `msg`。
- `text2sql`：`MAX_SHAPE_REPAIRS = 1`；回灌 `[assistant=上次原输出(截 2000 字), user=校验器那句话]`；
  超时/异常两档抽进 `_generate()` 保持**逐字同形**；新增 `LOGGER` 让"修了一次"可观测。
  ⚠️ 修复轮**只修形状**，⛔ 不碰视图/列白名单（那是 Java 闸门的事）⇒「畸形对象根本不发往 Java」不变量不变。

**判据 7 条**（`test_java_client.py` 3 条 / `test_text2sql.py` 4 条）。其中两条是"有牙"的关键：
① `test_shape_failure_gets_one_repair_round_with_the_validator_message` 断**回灌内容**（原输出 + 逐字段文案），
⛔ 不是断"它能修好"；② `test_malformed_first_shot_is_repaired_before_java_sees_anything` 断端到端
`len(seen) == 1` —— 修复轮**没把畸形那个漏给 Java**，与既有 `test_malformed_object_never_reaches_java` 成对。
另有 `test_repair_round_can_be_turned_off`（`max_shape_repairs=0` ⇒ 只发一发）作**差量对照**。

**变异四发（逐发有牙、按字节复原）**：M1 `_biz_detail` 退回只回码 ⇒ 1 failed；M2 修发数置 0 ⇒ 3 failed / 1 passed；
M3 回灌不带原输出 ⇒ 1 failed；M4 校验文案退回 `splitlines()[0]` ⇒ 1 failed。起点 sha256
`java_client.py 86f3c6ae…` / `text2sql.py 986a90c1…`，复原后**逐字相等**，复原后复跑 **817 passed**。

🔴 **本批最有价值的一条**：M4 那个形状**在写码阶段就被判据抓出来了** —— `str(ValidationError).splitlines()[0]`
只有条数（`2 validation errors for QueryObject`），第一版实现直接拿它当回灌文案 ⇒ 等于盲重发。测试报
`AssertionError: …assert 'columns' in '你上一次的输出没有通过校验：2 validation errors for QueryObject\n…'`。
⇒ **"回灌的话里有没有那个字段名"是这条判据唯一的牙**，别改成只断"抛没抛"。
🟠 **工装事实入册**：变异脚本第一版用 `Path.write_text()` 复原，Windows 下把两文件换行 LF→CRLF ⇒ `sha256`
对不上；改用**字节级 `cp` 回灌**才对上 ⇒ 凡"改码-复原"的工装，复原一律走字节拷贝。

**读数**：pytest **810 → 817**（+7）；零容器、零真模型、零花费。🔴 当时的 ⚪「真模型下修复轮的实际修复率」
**已由批310 补齐**（见 §112：10/10 修回）；本批只证机制与离线可判部分。零 Java 改动 ⇒ 门禁 **449** / IT 合跑 **280** 照引。

## 112. 补批309 的 🟡：真模型下形状修复轮的实测（批310 · 真模型 21 发 · **CNY 0.02356** · pytest 817 不变）

**治的缺口**：批309 的 7 条判据 + 4 发变异只证**机制** —— 回灌的是「上次原输出 + 逐字段校验文案」、
上限恰恰 1 发、畸形对象一个都没漏给 Java。而**真模型拿到那句话之后到底会不会修**是模型的性质，
用假 LLM 怎么测都测不出来。

**工装**：`jobs/text2sql_repair_probe.py`（缺省 dry-run = 零请求；`--go` 才发）+ 预登记
`evals/text2sql_repair_PREREG.md`（判据与门槛**跑之前**落笔）+ 可对账摘要
`evals/text2sql_repair_summary.json`（原始逐行在 gitignore 的 `bench/out/`）。
🔴 **最强的形状**：子类只把**第一发**换成给定畸形串，其后每一发与**回灌消息的装配全走真 `plan()`**
⇒ 被测物 = 真回灌装配 + 真模型回应，唯一被替换的是「模拟的首发失败」本身。

**两臂与读数**（`step-3.5-flash`，真模；21 发；`calls_without_usage=0`，即账没漏）：

| 臂 | 问法/形态 | 读数 |
|---|---|---|
| A 自然首发 | 10 条真问法（2 条取自 `evals/nightly_structured.json` 原文 + 8 条本枪自拟，已声明） | 首发畸形 **1/10**（那一条被修复轮**当场修回**）⇒ 最终合规 10/10 |
| B 强制首发失败 | 5 种现实畸形形态（缺 `columns` / `limit:0` / 多带 `sql` 键 / `op=in` 带成字符串 / `dir` 写自由文本）× 2 次 | **修回 10/10 = 100%**，且每次恰好 2 发（= 回灌了一发且只用了一发） |

**门槛裁决**（PREREG 写死）：≥80% 判有实用价值 ⇒ **10/10 过门槛** ⇒ 批309 那条机制现在有真模型读数支撑；
**无失败形态**（`failedShapes=[]`）。

🔴 **本批自纠一格（口径错，不是代码错）**：首刷脚本把臂 A 的"首发畸形"按 `shapeOk`（**最终**是否合规）数
⇒ 报成 0/10，而那一行 `generates=2` 明明说明修复轮跑过。口径更正为 **`_generate` 真发了几发 > 1**，
并**从原枪的原始 JSON 重算**摘要（⛔ 没为这一格再花钱）。⇒ 凡"自然发生率"这类格，先问清分母答的是
"首发的性质"还是"最终的性质"，两者在带修复轮之后**必然不等**。

**成本**：`21 发 / prompt 6954 + completion 8901 token = CNY 0.02356`（闸 CNY0.5，远未触线）；
单价取 `nightly_rules.json` 同一份公示档（in 0.7 / out 2.1 per 1M，真实结算以控制台为准）。
⚪ **非代码观察入册**：`Text2SqlPlanner._generate` 的 `except Exception` 会把 `_collect` 里的一切
（**含钱闸的 `BudgetExceeded`**）收敛成 `PlannerUnavailable` ⇒ 钱闸在生产代码内部触发时会被读成
"模型不可用"。本枪靠**发前 `allow_next()`** 拿真停因；**该形状已由批311 修掉（见 §113）**。

## 113. IT 合跑真数复取（批311 · 照引 13 批后现证）+ 钱闸停因穿出去（pytest **817 → 823**）

**① IT 三模块合跑 · `baseline_it_combined` 从「照引 13 批」变回现证，值仍是 280**

- 起跑 `2026-10-11 21:18:36 +0800`（cutoff 哨兵**先落再起跑**），命令 = `AGENTS.md` §5 原样 + **低内存档** argLine。
- `BUILD SUCCESS` / **`Total time: 01:07 h`** / 报告 mtime 跨度 `21:19:33 → 22:26:01` = **66.5 min**（两法互为佐证）。
- 🔴 **两法交叉 280 == 280**：法一 reactor 逐模块 `mall-admin 64 + mall-search 5 + mall-portal 211 = 280`；
  法二按 cutoff 过滤 surefire `TEST-*.xml` **56 枚类**逐份取 `tests` 求和 = **280**；`F=E=skip=0`、异常类 0。
- 与 批297（279 / 56 类）比：**类数 56 一枚没变**（⇒ 这段期间没增删 IT 类），条数 +1 全在 `mall-portal`
  （211 vs 210 = 欠账批② 给 `RefundChannelLocalIT` 加的那一格）⇒ 值没漂。
- ⚠️ **成本档更新**：这一枪 **67 分钟**，比 批297（07:51 h 那次 `availPhys 7.51 GiB` / `51:05`）多 **~16 分钟**；
  起跑前 `availPhys ≈ 3.0 GiB / load 83%`（`cm-es` 等 5 件容器在跑 + Testcontainers 自起）⇒ §3/§5 那句「~50 分钟」
  **只在内存宽裕时成立**，紧的时候按 **~67 分钟**记。
- 环境：`cm-minio` 由本批起（IT 上传类缺它必假红）；IT 的中间件全部由 Testcontainers 自起自收，⛔ 未动别人容器。
  起跑后 `21:25` 另一会话提交了 `config/search/mall-search-flow-rules.json` 一行（推 Nacos）—— 本枪编译期在起跑那刻已过，
  且全程**未出现限流类（429）失败**，故不影响本读数。

**② 钱闸的停因不许被"持有人"折叠（批311）**

批310 登记的那条 ⚪ 一查是**家族**：全仓 **7 处**会记账的模型持有人用 `except Exception` 把 `BudgetExceeded`
收敛成各自的 `XxxUnavailable`（`text2sql` / `insight` / `summary` / `comment_analysis` / `marketing` /
`reply_suggestion` / `rerank_l2`）⇒ 真越线时停因被读成「模型不可用」。7 处各加 `except BudgetExceeded: raise`
（放在宽 except **之前**）。调用方那侧的契约是现读确认的：`jobs/nightly_eval.py:819` 本就写着
「超闸即停：跳出两段，⛔ 不 exit」⇒ **"穿到调用方"是它的设计前提**。

**判据 6 条**（`tests/test_budget_gate_survives_holders.py`）：**从源码现读**"会记账的模块"逐个断言（阳性对照 ≥7）
+ 行为档三条（越线 ⇒ 原样穿出／闸关时同一发正常返回的**阳性对照**／**429 那类照旧折叠**，防"修过头"）
+ `main.py` 例外入判据（它是端点边界，`except Exception ⇒ 200+降级` 是显式契约且闸缺省关闭 ⇒ 生产永不触发）。
**变异两发（字节级复原、sha256 逐字相等）**：M1 摘掉 `text2sql` 那行守卫 ⇒ **2 failed**（源码扫描 + 行为档）；
M3 把宽 `except Exception` 整个摘掉 ⇒ **1 failed**（"照旧折叠"那条对照红）。⇒ 新增第八枚持有人会被当场拦下
（批303 的教训：第七枚 `text2sql` 是 grep 才找齐的）。
**读数**：pytest **817 → 823**；口径入 `docs/api/ai.md` §26 第 7 条。
🟡 **未实测**：7 处里只有 `text2sql` 有行为档，其余 6 处由源码扫描守"存在性"；复议信号 = 哪一枚真被越线打过再补。

## 114. 五格 ⚪ 的处置（批312 · 门禁①定案 / `rrf_k` 当前配置复扫 / `category_name` 裸类目词探针 / Nacos pin）

**① 门禁① 的一类例外 —— 定案入台账**（用户令「按推荐做」）
此前挂着的那个问号（批267 登记）：**排除型改动**（把某类文档从候选里剔掉）按构造到不了「目标切片相对涨 ≥5%」，
因为能动的上限 = 那类文档占的席位比例（批267 = **1.98%**，实得 1.10 pp = 上限的 56%）。
**裁决**：这类改动一律按「保留改动 + 把上限登记成读数」，判据换成三条（机理全量闭合 / 指标不回退 / 把上限算出来写进读数），
⛔ 不比分不到的数、⛔ 也不当"不达标也能落码"的通行证；**只管排除型**，顺序/权重类旋钮不适用。
全文入 **`plan/04` §7.3**（紧跟"阶段1 的铁律"那段），后续格子引它。

**② `rrf_k` 复扫 —— 🔴 先纠一条前提，再交一个"增益已腰斩"的读数**

- **前提纠正（硬事实，不是没做）**：「把那张网格复量到**生产索引**」**按数据不可能** ——
  999 条标注集引用 **9587 个 doc id**（全部落在 `900001+` 的合成带），而 `ai_product_vector` 是 **20 篇真实商品**
  （id `26~45`）⇒ **两个 id 空间交集 = 0**。要评就得先有"真商品 + 标注集"，那是另一件产品任务。
- **改为能回答决策的那一枪**：在标注语料（`ai_bench_product_vector` 一万条）上、用**当前生产配置**复扫同一张十二档网格
  （批269 那次早于批270 的字段权重改动；量具 = `jobs/rrf_k_scan.py`）。**999 条 / 墙钟 279.64 s / `skippedEnv 0`**；
  **可信度对撞过**：`baseVsReal` `orderMismatches 0 / ndcgMismatches 0 / 999`（离线重算 == 真链路）。

  | k | overall nDCG | precision@10 | longtail 相对涨 | changedCases | setChangedCases |
  |---|---|---|---|---|---|
  | 1 | 0.6986 | 0.6130 | **−7.37%** | 552 | 4 |
  | **3** | **0.7005** | 0.6130 | **+1.60%** | 432 | 0 |
  | 10 | 0.6969 | 0.6130 | −1.38% | 69 | 0 |
  | 20 | 0.6972 | 0.6130 | 0.0% | 24 | 0 |
  | 30 | 0.6970 | 0.6130 | 0.0% | 1 | 0 |
  | **60（现网）** | 0.6970 | 0.6130 | 0（基准） | 0 | 0 |
  | 80~500 | 0.6970 | 0.6130 | 0.0% | 0 | 0 |

- 🔴 **结论 = 维持"不动"，但理由换成了当前配置下的读数**：k=3 仍是最好档，可是 longtail 只 **+1.60%**，
  而批269（旧配置）是 **+3.43%** ⇒ **增益腰斩**，只到门槛①的 1/3。`precision@10` 十二档**逐字 0.6130**
  （`setChangedCases=0` ⇒ 席位批次没变，仍是"只换序"那一族，与 §88 同机理）；`k ≥ 45` 仍是平台；
  **k=1 有害**（longtail −7.37%）⇒ "往小调"不是单调收益。
- 机理（可复述）：批270 摘掉那三段 boost 之后**基线自己涨了**（longtail 0.297333 → 0.339281），
  融合旋钮能修的那部分"顺序问题"随之变小 ⇒ 同一档 k 的相对增益变小。
- ⚠️ **适用范围**：本扫描**不含 L1 精排**（`jobs/bench_eval.py::build_search` 缺省不装侧车），
  而生产是装的（`rerank.candidates=20`）⇒ 它量的是**融合那一步**，⛔ 别当成端到端读数。
- 🟡 仍挂着：`--size`（融合后候选长度）× k 的交互没测（归 B4-3 那格）。

**③ `category_name` 裸类目词探针 —— 零结果，但这次是"有信息的零结果"**

批270 留的风险是「`keyword` 型那个字段 0/999 一次没胜出，但**裸单 token 恰等类目名**那种形状没覆盖」。
本批直接去覆盖：取语料里 **32 个真叶子类目名**当**裸查询**，每条发三次 BM25（`withAll` / 摘掉 `category_name` / 只留另三字段）。

- **覆盖栏**：摘掉 `category_name` 后**顺序变了的 = 0/32**（与批270 的 0/999 是两条独立读数，方向一致）。
- **在场栏**：每个类目名下真有 312~313 篇文档 ⇒ 不是"零命中"那种假空。
- 🔴 **灵敏度对照**（这一条决定上面那个 0 有没有意义）：**摘掉 `name` 后 7/32 变序** ⇒ 探针**看得见差异**。
- **归因**：语料构造上，类目名**同时出现在商品名里**（所以另三字段本来就匹配得上）⇒ 在这份语料上
  `category_name` **连它本该兜住的那个形状都插不上手**。⇒ **结论 = 留着**（与我给用户的建议一致），
  风险刻画从"没覆盖"升级成"**这份语料不可能覆盖**"；**复议信号** = 出现"某类目名不出现在任何商品名/副标题/关键词里"的真语料，
  届时重跑本探针（脚本 `.qoder-tmp/b312/category_name_probe.py`）。

**④ Nacos pin `mall.ai.rerank.candidates=20`**

写进本机 dev 的 dataId `mall-ai-dev.yaml`（原 769 B → **802 B**，纯加两行），**读回逐字相等**；
装载器现读 `fingerprint().rerankCandidates = 20`（不是只写进去）。副作用（"改代码缺省在这台机上不再生效"）
如实记进 **`docs/api/ai.md` §14.2**。备份 `.qoder-tmp/b312/nacos-mall-ai-dev.yaml.bak`。

**读数汇总**：本批**零代码改动**（`app/` 一行没动）⇒ pytest 仍 **823**、门禁 **449**、IT 合跑 **280** 照引。

## 115. RAG 收尾链的读数：`rrf_k` 两枪 / 钱闸 6 处行为档 / 修复率扩样本（RAG1~RAG3 · 2026-10-11 夜）

**RAG1(a) `--size` × k 的交互（批269 起挂着没测）** —— 三档各跑一遍完整十二档网格（999 条，`baseVsReal` 三枪都 0 差）：

| size | 墙钟 | 并集 ≤ size 的查询数 | 与 size=20 的差异 |
|---|---|---|---|
| 10（工具缺省 = 前两批口径） | 279.6 s | 103 / 999 | **只在 k=1 那一行**不同（影响面 `setChanged 4→0` / `changed 552→432`） |
| **20（= 生产 `top_n = max(k=10, pool=20)`）** | 285.4 s | **999 / 999** | — |
| 30 | 287 s | 999 / 999 | **逐格相同** |

⇒ **`size` 只决定"喂给精排的池子有多满"，不改融合交出去的 top-10**：两路并集最多 20 条
（`unionMax=20`），size≥20 时融合保留整个并集；k≥3 的十二档在三个 size 下**逐格相同**。
🔴 **顺带更正批·RAG 链里我自己的一个错判**：「前两批的读数不是在生产那档融合长度下量的」**是错的** —— 融合那一步对 size 不敏感。

**RAG1(b) 含 L1 精排的端到端（`--rerank-base 127.0.0.1:8011 --rerank-pool 20`）** —— 两枪各 999 条、
`skippedEnv 0`、**`rerankAppliedCases 999/999`、池恒 20**（= 生产配置）：

| | overall ndcg | precision | mrr | longtail ndcg |
|---|---|---|---|---|
| k=60（现网） | 0.7539 | 0.6278 | 0.7721 | 0.5768 |
| k=3 | 0.7539 | 0.6278 | 0.7721 | 0.5768 |

⇒ **两枪逐切片完全相同**（九个切片 ndcg 一格不差）⇒ **`rrf_k` 在生产配置下是惰性的**：
池子 = 两路并集（≤20），k 只改**池内次序**，而 cross-encoder 逐条打分 ⇒ 次序不改它的输出。
**裁决：维持 60**（60→3 端到端**零收益**，连融合档那 +1.60% 都到不了用户）。
⚠️ **环境坑入册**：侧车与评测器**都读 `MALL_INTERNAL_TOKEN`**（fail-closed）—— 客户端没带则 `bench_eval` 自己拒跑，
侧车没带则每发 503；两处必须带同一枚。

**RAG2 钱闸 6 处持有人补行为档**（pytest **823 → 841**，+18 = 6 处 × 三档）：
每处三条（闸开越线 ⇒ `BudgetExceeded` **原样穿出** / 闸关同一发 ⇒ **阳性对照** / 非钱闸失败 ⇒ **照旧折叠**，
`rerank_l2` 那一档是**回落**不是抛 ⇒ 单独断 `applied=False`）。变异：摘掉 `comment_analysis` 那行守卫
⇒ **2 failed**（源码扫描 + 该处行为档），复原 sha256 逐字相等。⇒ 批311 那条 🟡（"其余 6 处只有源码扫描守存在性"）**结掉**。

**RAG3 text2sql 修复率扩样本**（预登记 `evals/text2sql_repair2_PREREG.md`；**CNY 0.03866 / 33 发**）：
畸形档 **5 → 11**（新增：多字段同错 / 空 `view` / **9 条 `filters`（上界 8）** / `columns` 写成字符串 /
中文 `dir` / **纯散文无 JSON**），每档 2 次 ⇒ **修回 19/19 = 100%**（环境失败 4 发按预登记剔除、不进分母）。
⇒ **第一轮那个 100% 不是样本太窄撑出来的**；⛔ 边界不变（自拟畸形、1 个模型、非线上采样）。
🔴 **顺带量出一条已登记 🟡 的频率**：**4/33 ≈ 12%** 的调用正文为空（`empty-generation`）——
推理把 `max_tokens` 吃光（`DEFAULT_MAX_TOKENS=1200`）。⚠️ 这**不是修复轮的问题，是调用预算的问题**
（批290 给改写枪把预算提到 1200 解决了同族，text2sql 这条路的预算没跟着改）。
🔴 **夹具自纠**：S8 初稿写「`limit` 写成字符串 `"5"`」**实测本地能过**（pydantic 会强制转换）⇒ 换成真越界的 9 条 `filters`。

## 116. RAG4 标签空间对齐：999 条标注查询第一次在**真索引**上复评（2026-10-12 · D92 四步）

**做了什么**：把 1 万条合成商品灌进 dev 库 ⇒ `importAll` 进 ES `pms` ⇒ `embedding_job` 对齐进 `ai_product_vector`
⇒ 让标注集那 9,587 个 id 与真索引**相交**。⛔ 无 DDL；D92 四步全走（备份 exit 0 / 语句先登记 / 两栏验证 / 无临时件）。
**灌后**：DB 38 → 10,038 行（在售 9,607）；`pms` 20 → **9,607**（importAll 4.7 s / 返回 9,607）；
`ai_product_vector` 20 → **9,607**（embedded 9,587 / 208 s）。**交集 0 → 9,587**（现读）。

**🔴 头号读数：同一份 999 条标注集，真索引 vs bench 索引基本一致**

| | 真索引（`ai_product_vector`） | bench 索引（`ai_bench_product_vector`） | 差 |
|---|---|---|---|
| overall nDCG | **0.6883** | 0.6970 | −1.25% |
| precision@10 | 0.6050 | 0.6130 | −1.31% |
| MRR | 0.6989 | 0.6996 | −0.10% |
| `longtail` nDCG | **0.3415** | 0.3415 | **0** |
| `attr` nDCG | 0.9872 | 0.9870 | +0.02% |
| `colloquial` nDCG | **0.6098** | 0.6707 | **−9.08%** |

⇒ **战役那批 bench 读数确实能迁到生产索引上**（整体 ~1% 以内，`longtail` 逐字相同）；
**唯一明显偏差是 `colloquial`（−9.1%）**，而它正好落在"类目/口语化词面"那一族（见下方缺陷②）。

**🔴 两条缺陷（一条我自己的、一条主干的）**

① **我执行上的 bug（已修正并留档）**：首灌用 `docker exec -i cm-mysql mysql ...` **未带字符集**，
而容器 `@@character_set_client` = **`latin1`** ⇒ 中文被双重编码（`李宁T恤` → `æŽå®Tæ¤`），
连带第一次复评读出**假结论**（nDCG **0.1809**，看着像"生产质量差 2.6 倍"）。
⇒ **口径**：往本库灌含中文的 SQL，客户端字符集必须显式 `--default-character-set=utf8mb4`。
（证伪的方法 = 拉一条真索引文档与 bench 同 id 文档**逐字段比**，别只看总分。）

② **主干缺陷（本批未改，已登记）**：`jobs/embedding_job.py:280` 把 `'category_name': ''` **写死**
⇒ **生产向量索引的 `category_name` 恒为空**（`pms` 索引里 `productCategoryName` 明明有值 `T恤`）
⇒ 商品面那条 BM25 字段在生产上**永不参与匹配**。⚠️ 这同时给批270 那条读数补了个解释：
bench 语料上「摘掉 `category_name` 0/999 不变」与生产上"它根本没值"是同一件事的两面。
**复议信号**：要不要把 `productCategoryName` 接进这一格（一行改动，但改的是生产构文档，且 `src_hash` 口径要一起定）。

**回滚（同日完成并**严格**对账）**：DB 回 38 行（双守卫 DELETE，段位与货号各 0 行）；
ES ⇒ `importAll` 返回 20，但 ⚠️ **它只加不删** ⇒ 陈旧文档要**显式 `_delete_by_query`** 才清（`pms` 20）；
`embedding_job`（`deleted=9587`）⇒ `ai_product_vector` **20**；bench 索引 10,000 未动。
**D92 步③ 严格档**：当天备份还原进**一次性容器** ⇒ `pms_product` 38 行 / `CHECKSUM TABLE` **4252944554**，
与真库**逐字相同**；表数 85（= 备份那份）；结构未动。

## 117. RAG5 修 `category_name` 恒空缺陷 + 真索引复跑验证（2026-10-12 · 假设被证伪）

**改了什么**（`jobs/embedding_job.py` 三处 + `jobs/bench_load.py` 一处调用点）：
① `fetch_pms` 的 `_source` **原来根本没请求 `productCategoryName`**（`pms` 索引里是 camelCase）⇒ 加上并映射成 `category_name`；
② 构文档那行的 `'category_name': ''` **写死** ⇒ 改成取源值；
③ `src_hash` 从三段改**四段**（`category_name` 也进指纹）—— ⚠️ 它**不进嵌入文本**（向量只由 name/sub_title/keywords 决定），
所以"只改类目"这件事若不进指纹就**永远不落库**（文档停在旧值，`unchanged` 还把它算成没变）。
**判据 +2**（`tests/test_embedding_job.py`：值真的落进文档 / 只改类目也必须重写那篇）⇒ pytest **841 → 843**；
**变异三发逐发有牙**：M1 构文档又写死空串 ⇒ 2 failed；M2 指纹不含类目 ⇒ 1 failed；M3 取数不映射类目 ⇒ 2 failed；
复原 sha256 逐字相等。

**真索引复跑（D92 四步全走，已回滚）**：灌库（**utf8mb4**）⇒ `importAll`（9,607）⇒ 对齐（**embedded 9,607** —— 指纹口径变了，
这是一次性全量重嵌，预期内）⇒ **真索引里 `category_name` 现在是 `T恤`**（现读，缺陷确实修好了）。

**🔴 头号结论：假设被证伪。** 修复前后真索引复评**基本无变化**（同一份 999 条标注集、缺省 k=60、无精排）：

| | 修复前（prod） | 修复后（prod） | bench 索引 |
|---|---|---|---|
| overall nDCG | 0.6883 | **0.6878** | 0.6970 |
| precision@10 | 0.6050 | 0.6052 | 0.6130 |
| MRR | 0.6989 | 0.6979 | 0.7122 |
| **`colloquial`** | 0.6098 | **0.6104**（+0.10%） | 0.6707 |
| `price` | 0.9288 | 0.9303 | 0.9462 |
| `typo` / `exact` | 0.7425 / 0.8085 | 0.7389 / 0.8053 | 0.7439 / 0.7996 |

⇒ **`category_name` 恒空不是 `colloquial` −9.1% 的原因**（与批270"该字段 0/999 一次没胜出"方向一致：
它在 bench 语料上是**有值**的，照样不赢）。修复本身仍然正确（生产该字段从恒空变成有值），但**质量不动**。
**下一个假设（登记，未验）**：两枚索引**收的文档集不同** —— bench 10,000 篇（含 296 下架 + 117 已删）vs 生产 9,607 篇
（`importAll` 有在售闸门）⇒ **BM25 的词频/逆文档频率统计不同**，对"口语化长查询"这类词面散的问法最敏感。
复现成本 ≈ 10 分钟（灌 → 对齐 → 复评 → 回滚），判据 = 把 bench 索引也裁到 9,607 篇后再比一次。

**回滚与对账**：DB 回 38 行（双守卫 DELETE）；`pms` 显式清 9,587 条 → 20；对齐作业 `deleted=9587` → 向量索引 **20**；
bench 索引 10,000 未动。**D92 步③ 严格档**：一次性容器还原当天备份 ⇒ `CHECKSUM 4252944554` 与真库**逐字相同**、表数 85。

## 118. 收尾轮：空正文改可重试（**真修好一格**）+ 200k 预算证伪 + `colloquial` 假设证伪 + 量化效果目录立

**① `max_tokens` 1200 → 200000（用户令 B5）—— 没有改善，如实入档**
真模型两枪同一口径：空正文率 **4/33 = 12.1%**（1200）→ **5/32 = 15.6%**（200k）。**200k 下不可能被截断**，
所以病根不在预算 ⇒ 已实测服务端接受 200000（单发真调用正常返回），常量照令改，但**不写成"提升了"**。

**② 空正文改「可重试」—— ✅ 真修好**（`app/text2sql.py:plan()`）
把 `empty-generation` 当**可重试**（同一问题**原样**再发一发，⛔ 不回灌、⛔ 不改 `messages`；上限沿用同一循环 ⇒ 最坏 2 发）。
读数：空正文失败率 **12~16% → 1/34 = 2.9%**，同枪臂 B 修复率 **21/21 = 100%**。
判据 **+2**（空正文重发成功 / 一直空也必须停在两发）⇒ pytest **843 → 845**；变异关掉重试 ⇒ **2 failed**、复原 sha256 逐字相等。
**同一根因的第二处**：nightly 的 `chat-policy-1` 报「裁判回复里没有 JSON 对象」（`plan/09` §2.1 第 6 行那条 🟡 **仍活着**，批294 读数现证）
—— 与 `empty-generation` 同族（模型只出推理、不出可见正文）⇒ **这条重试口径可照搬**（登记，未动 nightly）。

**③ `colloquial` 假设（文档集不同）—— 证伪**
把 bench 语料裁成"只有在售/未删"（10,000 → **9,587**，`_reindex` 5.1 s），同一份 999 条复评：

| 口径 | overall nDCG | colloquial | longtail |
|---|---|---|---|
| bench 全量 10,000 | 0.6970 | 0.6707 | 0.3415 |
| **bench 裁到 9,587** | **0.7395** | **0.6655** | **0.4654** |
| 生产索引 9,607 | 0.6878 | 0.6104 | 0.3415 |

⇒ ① 候选池里的**下架/已删文档在压制指标**（裁掉后 overall **+6.1%**、longtail **+36.3%**，`attr` 到 1.0000）；
② 但 `colloquial` 只从 0.6707 挪到 0.6655，**离生产的 0.6104 还差 8%** ⇒ **「文档集不同」不是它的原因**。
**下一个嫌疑（登记）**：两侧**文档的嵌入文本 / 索引设置**不同 —— bench 语料的 `vec` 出自 `bench_load` 对 `corpus.jsonl` 的嵌入，
生产出自 `embedding_job` 对 `f"{name} {sub_title} {keywords}"` 的嵌入 ⇒ 先比**同 id 两侧向量的余弦**（一条命令）再谈别的。

**④ A2 内存门那三条尾巴**（原来卡在 `commit avail ~4-5 GB`，本机现在 7 GiB+）：
`生产语料 N=20 侧车延迟` 已取读数 —— 真 HTTP、20 条真商品长文本、`tookMs` ×5 = `1525/1428/1340/1586/1338`，**中位 1428 ms**
（与批87 的 1393 ms 同量级）；`pool=30 全量干净读数` 独占跑（进行中）；**真 embed 端到端档**本会话已顺带现证
（`embedding_job` 真嵌 9,587 条 **208 s** ≈ 46 doc/s、生产 20 条 tick **0.23 s**）。

**⑤ 新目录 `量化效果/`（用户令立）**：凡有数据上的优化效果，写 **优化前/优化后/提升** 对比表进该目录；
README 立三条纪律（只放实测、**"没提升"与负结果照入表**、口径写清）。本会话第一张表 `2026-10-12-RAG链与错误契约.md` 已落。

---

## 119. 批314 · TB1：给「空正文」装观测位 —— 200k 档 96 发 0 空（不复现），1200 档病因现证 = 推理吃光预算（`fr=length` + `ct`==上限）

**动机**：「空正文」（`PlannerUnavailable: empty-generation`）此前只有**失败率**两枪读数（1200 档 4/33 = 12.1%、200k 档 5/32 = 15.6%），
但**没有观测位**（`app/llm.py` 只 yield `delta.content`、`finish_reason` 一个字没记）⇒「思考型模型把预算花在推理上」是**推断不是读数**（交接文件 TB1 卡原文，已认）。

**探针**（⛔ 未进 git）：`.qoder-tmp/tb1/raw_stream_probe.py` —— httpx 直打 `POST /v1/chat/completions`（stream=True）解析**原始 SSE**，
逐发记 `{finish_reason, content_len, reasoning_len, prompt_tokens, completion_tokens}`；样本 = RAG3 同口径（臂 A 10 问 + 臂 B 11 畸形档 × 2 = 32 发/轮）。
汇总 `mall-ai/evals/tb1_raw_stream_summary.json`；原始逐行 `.qoder-tmp/tb1/raw_stream_*.json`。

| 块 | 预算 | 发数 | 空正文 | (a) 没产 token | (b) 产了不可见 | finish_reason 分布 | 花费 |
|---|---|---|---|---|---|---|---|
| block1 | 200k | 32 | **0/32** | 0 | 0 | stop 32 | ¥0.04026 |
| block2 | 200k | 64 | **0/64** | 0 | 0 | stop 64 | ¥0.08124 |
| block3 | 1200 | 32 | **2/32 = 6.25%** | 0 | **2** | stop 29 / **length 3** | ¥0.03755 |

**判定**（卡上要求"至少 1 发空正文并判 (a)/(b)"——已达成）：两发空正文（A06/A07）都是 **(b) 产了但不可见**：
`completion_tokens = 1200` **恰等于该档上限**、`finish_reason = length`、reasoning 各 2730/2319 字 ⇒
**「推理把预算吃光、可见正文一个字没来得及出」从推断升为读数** ⇒ TB3 的 A 类（长度截断）在"预算偏小"档**真实可现**。

**附带现证**：A 类还有第二种形状 —— `S4#1` `fr=length` 但 `content_len=30`（**截断在 JSON 中途**）；今天代码走"回灌半截 JSON + 校验文案"，按 TB3 口径应属 A 类（加预算重发）。

**口径注意**：`completion_tokens_details.reasoning_tokens` 服务端**恒报 0**（128 发全 0）⇒ 推理 token **不可单独分账**，`completion_tokens` 含推理。
**边界**：① 200k 今天下午 **96 发 0 空**，04:0x 那枪 5/32 **不复现** ⇒ 该现象**时变**，⛔ 不写"已消失"；② A06 三枪三空（问法相关）；③ (a) 类至今一例未见（"没遇到"不是"不存在"）。

---

## 120. 批314 · TB2：`text2sql` 默认预算收回 8000（200k 撤闸的历史结束；判据 +1 ⇒ pytest **845 → 846**）

**改动**：`app/text2sql.py:DEFAULT_MAX_TOKENS` **200000 → 8000**（沿革 1200 → 200000（收尾轮 B5）→ **8000**）；常量注释同批重写（"为什么是 8000"与 TB1 的读数钉在那里）。
**为什么收回**：TB1 现证「200k 治不了空正文」，且 200k 等于**撤掉防跑飞那道闸**（单发最坏 ≈0.42 元）；空正文**已由重试治了**（12~16% → 2.9%）
⇒ 上限的职责回到"控制最坏情况成本"。
**前置（按口径"改生产默认值前先验服务端接受"）**：改之前单发真调用 `max_tokens=8000` ⇒ HTTP 200 / `fr=stop` / content 184 字 / CNY 0.00107（`.qoder-tmp/tb2/accept_8000.json`）。
**判据 +1**（pytest **845 → 846** = `846 passed / 13.69 s`）：`test_default_budget_is_8000_and_is_forwarded_to_the_model` —— 常量值 + 「这个上限**真的被传下去**」两条
（`_ScriptedLlm` 逐发记 `max_tokens`：默认建的规划器给 8000、显式传 1234 原样带下去）。
**变异两发全有牙**：M1 常量改回 200000 ⇒ **1 failed**；M2 把 `_collect` 的 `max_tokens=self._max_tokens` 摘成 `None` ⇒ **1 failed**；
复原 sha256 `e260973f7c8315f5…` **逐字相等**、复原后复跑 846。
**边界**：8000 是 TB2 的现值，**终值由 TB4 四档对照（1200/4000/8000/12000）复核**后可能再调；⛔ 本卡未动别的生成件的预算（insight 800 / comment 4000 / …）。
🔴 **TB4 复核结果：终值定为 4000**（1200 过第一道门但截断率超门槛、4000 为最小双门合规档）—— 见 §122；本条其余口径不变。

---

## 121. 批314 · TB3：故障分流 A/B/C + `retry_reason` + `last_finish_reason`（判据 +4 ⇒ pytest **846 → 850**）

**是什么**：① `app/llm.py` 加 `last_finish_reason`（**照 `last_usage` 的 ContextVar 形状**，⛔ 不用普通实例字段 ——
并发流会串账；`stream_text` 开头与 usage 一起清位、收尾块非空才写）；② `app/text2sql.plan()` 把失败分流成三档：

| 档 | 判据 | 处置 | TB1 观测依据（§119） |
|---|---|---|---|
| **A 长度截断** | `finish_reason == "length"` | **加预算**重发（×2，上限 **16000**）；⛔ 不回灌半截 JSON | 1200 档两发空正文 `ct`==cap；`S4#1` 截断在 JSON 中途 |
| **B 空正文** | 空产出且 `fr != length` | **原样再发**（收尾轮口径，messages 逐字不动） | `fr=stop` 型空正文 |
| **C API 故障** | 429/超时/网络/5xx = 可重试；401/403 = 不可重试 | 可重试有上限指数退避（≤2 次补发）；不可重试立即抛 | — |

**判据 +4**（pytest **846 → 850** = `850 passed / 12.45 s`）：llm 侧 1 条（finish_reason 接住 + 不残留 —— 不置空会把上一发的
`length` 误触成 A 类白加预算）；text2sql 侧 3 条（**A**：加预算 8000→16000 + ⛔不回灌 + 两种形状；**C**：429 退避救回 /
到底恰 3 发停、401 一发即停；**不新增第三种出口**：三档穷尽后抛的**恰好**是 `PlannerUnavailable`）。
判据里 `_FaultyLlm` 抛的是**真 openai 异常**（`_is_retryable_api_fault` 按类型族谱判，⛔ 名字像不算）。
**变异三发全有牙**：M1 把 `_RETRY_BUDGET_CEILING` 置 0（摘 A）⇒ **1 failed**；M2 改坏 B 分支名（摘 B）⇒ **2 failed**；
M3 把退避条件置假（摘 C）⇒ **1 failed**；复原 sha256 `5693a034e09f2e6c…` **逐字相等**、复跑 850 全绿。
**真链路冒烟**（一发真模型、~¥0.001）：真流里 `last_finish_reason == "stop"` 被接住、`plan()` 正常返回对象。
**边界**：C 的超时也在可重试族 ⇒ 最坏墙钟 ≈ 3×`timeout_seconds` + 1.5 s 退避（429 族只是一次请求的代价）；
`retry_reason` 只进日志/异常属性（⛔ 不进响应体，端点契约的 `reason` 形状逐字未动）；⛔ 未动 `llm.py` 的 SDK 重试策略（D75）。

---

## 122. 批314 · TB4：四档预算对照（1200/4000/8000/12000）→ 终值 **4000**（并存捕一处判据硬编码）

**卡**：交接文件第四张；预登记 `mall-ai/evals/text2sql_budget_PREREG.md`（**跑前落笔**，门槛与决策规则跑完一字未改）；
读数 `mall-ai/evals/tb4_budget_summary.json`；原始 `mall-ai/bench/out/tb4_budget_*.json`（gitignore）。
**样本**：RAG3 同口径（臂 A 10 问 + 臂 B 11 畸形档 × 2 = 32 plan()/档），走**真 `plan()`**（TB2 默认 + TB3 分流重试）；每档独立 LEDGER；
单价 0.7/2.1 CNY per 1M。六栏为**从逐行数据重算**（发级分母 = 全部真发）。

| 档 | 空正文率 | 形状成功率 | **截断率** | 重试成功率 | 平均成本 CNY/plan | P95 CNY/plan | planner 终态失败率 | 真发数 | 花费 CNY |
|---|---|---|---|---|---|---|---|---|---|
| 1200 | 0.0606 | 1.0000 | **0.0909** | 0/1 | 0.001136 | 0.002395 | 0.0625 | 33 | 0.04481 |
| **4000** | 0.0000 | 1.0000 | **0.0000** | 1/1 | 0.001336 | 0.002931 | 0.0000 | 33 | 0.04276 |
| 8000 | 0.0000 | 0.9688 | **0.0000** | 0/1 | 0.001268 | 0.003158 | 0.0000 | 33 | 0.04056 |
| 12000 | 0.0000 | 1.0000 | **0.0000** | 1/1 | 0.001459 | 0.004318 | 0.0000 | 33 | 0.04667 |

**判定（照预登记规则）**：1200 **过第一道门**（终态失败 6.25% ≤ 10%）但**过不了截断率门槛**（9.09% > 5%）⇒ 不入选；4000/8000/12000 两道门全过、截断率 0/33
⇒ 取"胜任且截断率 ≤5% 的**最小**档" = **4000** ⇒ `DEFAULT_MAX_TOKENS` 8000 → **4000**（同批改常量注释与钉子判据）。
**判据**：钉常量那条判据期望值 8000 → 4000（判据**总数不变** ⇒ pytest **850 不变**，`850 passed / 12.81 s`）；
变异（常量 4000→8000）⇒ **1 failed**、复原 sha256 逐字相等。
🔴 **当场抓到一处判据缺陷（如实记）**：TB3 的 A 判据把预算数**写死**成第一版的值（`[8000, 16000]`）⇒ 常量改 4000 时它先红 ——
那是"判据里的第二处硬编码"，**不是行为回归**；已改成从 `DEFAULT_MAX_TOKENS` **推导**（常量本身的钉子归预算档那条判据）。
**工装两处缺陷（如实记，均已修）**：① 首跑 1200 因 `_FirstShotBroken` 直穿 `Text2SqlPlanner._generate`、
臂 B 的 21 发全没进观测（分母只剩臂 A）⇒ 那一枪作废重跑（多花 ¥0.04578）；② 首版六栏把"发级"指标的分母
算成"计分 plan 的发"（幸存者偏差：把 plan 打死的空正文/截断被剔出分母）⇒ 修成**全部真发**，并从逐行重算。
**边界**：① 自拟畸形、非线上采样；单模型；② 截断/空正文现象**时变**（TB1 现证；1200 档两枪一发 4 截断一发 0）
⇒ 档间横向可比、⛔ 不与历史枪绝对值逐字比；③ 4000 的 0/33 的 95% 上界 ≈ 8.8%（rule-of-three）⇒ 单点采样**不能**证明长期 ≤5%，
本结论是**按预登记规则**取的最小合规档，⛔ 不是"4000 是稳定最优"；④ `reasoning_tokens` 恒 0（`ct` 含推理）；
⑤ 1200 档臂 B 的末轮不享 A 类加预算（重试槽与形状修复共用、臂 B 的首发是本地替换）—— 观察到的口径不对称，如实记，未改。
⑥ **勘误（同批）**：TB1/TB2/TB3 三份日志与两份台账的时间窗先前是**估着写**的（TB2 写"~17:05"实为 16:47 收口、
TB3 写"17:05~17:40"实为 16:47~16:52）⇒ 已按实测提交时刻就地更正，原文可查 git 历史。


---

## 123. 批315 · 拍板九件处置的三块读数（RL1 限流咬合 / pool=30 延迟 / 网关回路新缺陷 G1）

**用途**：本轮三个"有读数"的处置各一句话 + 指针（明细在各自台账，这里只做索引，避免第四份副本）。

- **RL1（本地完工口径，用户令「没有另一台机，只要能起作用就算完工」）**：portal 三条规则**运行期回读**（:8719）= `/seckill/sessions 800`、`/seckill/pass 500`、`/seckill/grab 50`；
  轻流量 888/888 全 200（不误伤）；直连爆发 1206 rps ⇒ **200×3364 / 429×1466** + `sentinel-block.log` 六行 ⇒ **咬合现证**。
  网关那条（route 级 `mall-portal`=600）**不生效** ⇒ 转入 **卡·G1**。明细 `plan/08` 卡·RL1 注记 + `logs/2026-10-12-批315-拍板九件处置.md`。
- **pool=30 补测 → 维持 20**：N=10/20/30 中位 823 / 1539 / 2658 ms（×5，真商品口径 + 10 条合成补）；比值 **1.727 > 1.5**（跑前阈值）⇒ 不落码。明细 `量化效果/2026-10-12-RAG链与错误契约.md` §8。
- **卡·G1（新缺陷）**：网关路由级 Sentinel 条目自 10-11 20:51 起静默不再创建（注册日志照打），gw-flow 规则不拦；批305 曾证明。证据链与复现全在 `plan/08` 卡·G1；`docs/backend/observability.md` §3.4 已加警示。


---

## 124. 批316 · 卡·G1 结案：网关路由级限流恢复 + 启动自检行（读数表）

| 判据 | 读数（2026-10-12 批316） |
|---|---|
| ① 指标 routeId 条目 | `mall-gateway-metrics.log.2026-10-12.2/.3/.4` 重现 `mall-portal` 行 + block 计数（如 18:28:09：block=**1808**） |
| ② 正负对照 | count=1 → 爆发 **5799×429** + `sentinel-block.log` 成片 `mall-portal,ParamFlowException`；`resource` 改成 `mall-portal-NONE` → **0×429**（全放行） |
| ③ 重启保持 | boot#2/#3/#4 三次冷启动均载入并拦截；boot#4 自检行 = `网关路由级限流规则 1 条：[...count=600.0...]` |
| ④ 轻流量不误伤 | portal 在位、c=2×3s ⇒ **427×200 全绿、零 429**（141.9 rps @ p50 13.5ms，<600） |
| 门禁 | **449 / BUILD SUCCESS / 26.265 s**（逐模块 32+0+133+37+237+0+10；新类无新判据 ⇒ 持平预期） |
| 残留 | 坏态（10-11 20:51 族 + 今日 18:06/18:13）**不复现**、根因未归因；防复发 = 启动自检行（`[sentinel-scg]`）。明细 `logs/2026-10-12-批316-G1修复.md`、`plan/08` 卡·G1 结案块、D98。 |


---

## 125. 批317 · RL3 第一层：`/admin/login` 每来源分桶（`limitApp=other` + `RequestOriginParser`）

| 判据 | 读数（2026-10-12 批317 · 直连 `mall-admin :8080`，真账号+错口令=真跑 BCrypt、零副作用） |
|---|---|
| ① 规则形状（运行期回读 `:8720`） | `('/admin/login', 'other', 20.0)`（由 `default` 改 `other`） |
| ② 双源行为 | A=`127.0.0.2` 5s×c8：**108×200 + 4394×429**；同一时间窗 B=`127.0.0.3`：**200 / 200** |
| ③ 阳性对照 | 即②的 B 侧（另一来源不受影响 ⇒ 按来源、不是全挡） |
| ④ 变异 M1（规则回 `default`） | B 两发**全 429** ——「一人打满全体被挡」当场复现 |
| ④ 变异 M2（解析器固定值） | B 第二发 **429**（第一发滑窗边沿侥幸，如实记）；复原 sha256 逐字相等 |
| 门禁 | **449 → 451**（+2 = 解析器判据：来源=对端地址 / ⛔XFF 被忽略），BUILD SUCCESS / 25.299 s |
| 边界 | 证的是**已配置来源之间**的隔离（来源=TCP 对端地址），⛔ 非任意 IP 动态分桶；经网关时 origin=网关地址；第二层（Redis 多维+可信代理）归用户、触发 D85 复议 |

**前置（字节码现证，⛔ 非文档）**：实际解析 = SCA 2025.0.0.0 + `sentinel-spring-webmvc-v6x-adapter:1.8.9`；entry = `SphU.entry(String,int,EntryType)`（无参数数组）⇒ 卡面 `grade=2+paramItem` 不可用；`limitApp=other` 取 `context.getOriginNode()`（每来源一桶）。明细 `plan/08` 卡·RL3 注记、`docs/decisions.md` **D99**、`量化效果/2026-10-12-登录限流按来源分桶.md`。


---

## 126. 批318 · colloquial「生产差 9%」定位 = 评测池污染（受控实验：4 枚索引臂同会话连跑）

| 臂（池组成） | overall nDCG | **colloquial** | 其他切片最大偏离 |
|---|---|---|---|
| full（bench 全量 10,000） | 0.6970 | 0.6707 | — |
| **full + 20 条真商品**（id 26-45） | 0.6861（−1.56%） | **0.6102（−9.02%）** | attr +0.02% / paraphrase −0.13% |
| live_only（在售 9,587） | 0.7395 | 0.6655 | — |
| **live_only + 20 条真商品** | 0.7322（−0.99%） | **0.6332（−4.87%）** | exact/paraphrase/typo 0.00% |
| （历史）生产索引 9,607 实测 | 0.6883 | 0.6098 | 对照当时 bench：−1.25% / **−9.08%** |

**结论**：colloquial −9% 的主因 = 池里 20 条无标注真商品占席（自然语言查询与人工文案匹配强）；两组对照方向一致，
full 池下 **−9.02% 把历史 −9.08% 复现到 0.06pp**。⛔ 不是"生产更差"——真实流量里真商品是合法结果，这是**以合成标注为尺**的口径问题。
**本批排除**（一手读数）：嵌入文本公式逐字同 / 模型端点同（bge-m3:latest + /api/embed）/ 两份 mapping 逐字段一字不差 / pms 列宽余量充足 / 字段名链全对 / 评测管线同参数。
**残留（登记）**：历史生产枪绝对值比同构池重建低 0.044（−6.0%）⇒ 要一锤须重灌（归下批）。**建议**：prod-vs-bench 对照前把池限制到标注 id 空间（id≥900000）。
取证 `logs/2026-10-12-批318-colloquial定位与池污染受控实验.md`、`量化效果/2026-10-12-colloquial差距定位-评测池污染.md`、`D100`。

## 127. 批321 · ①-1 评测器候选池限制到标注 id 空间（`filter_overrides` + `--pool-min-id`；四臂两档 + 重建对照共九档）

**落码**（D100 的「建议（评测器侧，另批）」本批实现）：`HybridSearch` 加 `filter_overrides` 接缝（评测器专用；`app/main.py` 不传——判据源码级钉死），gates 追加在最后、缺省空表 ⇒ **缺省请求体与改动前逐字同形**；`jobs/bench_eval.py` 加 `pool_filter_overrides()` + CLI `--pool-min-id`（缺省 0=关）+ 档案字段 `poolMinId`。

| 档 | overall | colloquial | 备注 |
|---|---|---|---|
| full（10,000）f900000 / f0 | 0.6970 | 0.670696 / 0.670696 | f0 与批318 档案**逐位相等** |
| plusreal（重建+20）f900000 | 0.6978 | **0.669319** | 拆解后 20 条边际 = **+0.077%** |
| plusreal f0 | 0.6876 | 0.608511 | −9.27% 效应复现（批318 0.610214；漂移 −0.28%） |
| liveonly（9,587）f900000 / f0 | 0.7395 | 0.665541 / 0.665541 | f0 逐位相等 |
| prodlike（重建+20）f900000 | 0.7395 | **0.665541** | **与 liveonly 全切片逐位相等** ⇒ 差 0.000% |
| prodlike f0 | 0.7322 | 0.633150 | 逐位相等（−4.87% 效应） |
| refresh_only（**只重建** full、零真商品）f900000 | 0.6967 | 0.668803 | 拆解对照：重建自身偏 **−0.282%** |

**判据读数**：① 带过滤 +20real 对干净臂 colloquial 差 —— prodlike **0.000%** / plusreal **−0.205%**（拆解 = 重建漂移 −0.282% + 20 条边际 **+0.077%** ⇒ 污染效应消去；对照：不过滤 **−9.27% / −4.87%**，卡面 −9.02% / −4.87%）；② 阳性对照 = 不带过滤四档里**三档全切片逐位复现**（plusreal 档漂移 −0.28%，与 refresh_only 同源）；③ 变异三发全有牙（M1 摘接缝 / M2 档位恒 None / M3 面不隔离 ⇒ 1/2/1 failed、复原 sha256 逐字相等）+ E2E 摘闸回到 −9.27%；④ 面隔离判据钉死（product 有闸时 faq 两路逐字不变）。
**判据 +6** ⇒ pytest **850 → 856**（`856 passed / 12.96 s`）。⚠️ **交叉索引绝对读数自带 ±0.3%（colloquial 级）重建漂移**（refresh_only 现证：同组成、同查询，只是被重建）⇒ 跨档对照须同会话且尽量同重建方式；prod-vs-bench 对照默认带 `--pool-min-id 900000`（⛔ 生产检索不带）。
取证 `logs/2026-10-12-批321-池过滤落码与九档复跑.md`、`量化效果/2026-10-12-colloquial差距定位-评测池污染.md`（补记）、`D100`（注记）、档案 `mall-ai/bench/out/b321_*.json`（gitignore）。

## 128. 批322 · ②-4 重灌复核：D100 残留（0.044）定案 = 对照索引 mapping 混淆（D92 全步 · 已回滚）

**枪 A · 同 id 余弦**（重灌后）：抽 60 合成 id（colloquial 命中 30 + 段位均匀 30），58 条两索引都在（2 条缺位 = `publish_status=0`，被在售闸正确排除）；`_source` 逐字段不一致 **0**；vec 余弦 **min=mean=max=1.000000000**、maxAbsDiff **0.0**（高精度 repr）；`src_hash` 58/58 不同（跨生产者预期，⛔ 非缺陷）；**单条 vs 批量嵌入 maxAbsDiff 0.0**（6 条）⇒ **关批268 🟡**。
**mapping 现证**：`ai_bench_product_vector` 与 `ai_product_vector` sha256 `acc7394b…` **相同**；`ai_bench_live_only` = `7639a147…`（**动态推断**：name/keywords 等无 ik 分词器、vec 无 `int8_hnsw` 量化、price=float）—— 批318 的 `prod_like` 经 `_reindex` 继承它。

**枪 B · 999 条复评五档**（k=10 / rrfK=60 / 无精排；全部 999 evaluated / 0 skipped）：

| 档 | overall | colloquial | 备注 |
|---|---|---|---|
| 真索引 f0 | **0.6883** | 0.609831 | 复现 RAG4/RAG5（0.6883 / 0.6878） |
| 真索引 f900000（①-1 过滤） | **0.6985** | **0.670794** | vs bench +0.22% / **+0.015%** |
| bench f0 | 0.6970 | 0.670696 | 与批318 档案**逐位相等** |
| `prod_like_pm` f0（生产 mapping 对照） | 0.6870 | 0.610697 | vs 真索引 −0.19% / +0.14% |
| `prod_like_pm` f900000 | 0.6971 | 0.670864 | vs 真索引 −0.20% / +0.01% |

**判定**：D100 残留 0.044 = **对照索引 mapping 混淆**（`prod_like` 量在 `live_only` 的 ad-hoc mapping 尺上）；同 mapping 对照残差 **±0.2% 带内 ⇒ 归零**。**D100 主结论（池污染）不变并三面加强**；被更正的只是「同构池重建 0.7322 可比」这个对照选择。⚠️ **跨 mapping 家族读数不可横向直接比**（live_only/prod_like 家族 0.7395/0.7322/0.6655/0.6332 与 bench/prod 家族 0.6970/0.6883/0.6707/0.6708）。
**回滚（20:37~20:38 现读）**：DB 回 38 行 / `CHECKSUM 4252944554`（与灌前**逐字相同**）；`pms` `_delete_by_query` deleted=9587 ⇒ 20；对齐 deleted=9587（2.41 s）⇒ `ai_product_vector` 20；bench 10,000 / live_only 9,587 未动。
取证 `logs/2026-10-12-批322-②-4重灌复核-残留定案与mapping混淆.md`、`docs/database/schema-changes.md` 批322 节、`量化效果/2026-10-12-colloquial差距定位-评测池污染.md` 补记二。

## 129. 批323 · ①-3 失败账两格：唯一兜底（虚拟列唯一键 · D92 已执行）+ 重试封顶（K=5）

**甲 · 唯一兜底（DDL · `docs/database/schema-changes.md` 批323 节）**：`pms_comment_ai_fail_log` 加
`pending_key BIGINT GENERATED ALWAYS AS (IF(status='PENDING', comment_id, NULL)) VIRTUAL` + `UNIQUE uk_pending_comment(pending_key)`
（登记件 `document/sql/upgrade-comment-ai-fail-unique.sql`）。执行前查重 **0 行**；执行后现证 **11→12 列 / 索引 1 / 4 行完整**
（attempts 1/1/4/5、`pending_key` 全 = `comment_id`）。语义：`bumpPending`(0 行) 与 `insertFailure` 之间的**并发窗口**由数据库兜住 ——
撞键 ⇒ `CommentAiService` 捕获 `DuplicateKeyException` **降级回 `bumpPending`**（attempts 累加，⛔ 失败读数不静默丢）。
**判据**：新 IT `CommentAiFailLogUniqueIT` **3 条**（同 comment 第二条 PENDING ⇒ DuplicateKeyException；
阳性对照 = RESOLVED + 新 PENDING 可并存且"两条都 PENDING"仍挡；别的 comment 不受影响）+ 单测 `CommentAiSweepTest` ⑩（times(2)）。

**乙 · 重试封顶**：配置键 `mall.ai.comment-sweep.max-attempts: 5`（`CommentAiSweepTask`）+ 候选 SQL
`<if test="maxAttempts != null"> AND NOT EXISTS (SELECT 1 FROM pms_comment_ai_fail_log f WHERE f.comment_id = pms_comment.id AND f.status='PENDING' AND f.attempts >= #{maxAttempts}) </if>`；
**未迁移库 fail-open**：`failLogReady()` 探 `information_schema`（照 `countDiscountColumn` 先例）⇒ 表不在/探测炸/夹具缺一律传 `null`、SQL 退回批166 形状。
**判据**：单测 ⑧（封顶值**原样**传下去 —— 传 7 就得是 7）+ ⑨（三路 fail-open）；真 mapper IT `CommentAiSweepSqlIT` 判据⑧ —— K=5 不选 attempts=5 / K−1=4 边界选中 / RESOLVED（attempts=9）不算欠账 / 无账选中 + **两条反向对照**（K→6 回来、attempts→4 回来）。

**变异（三发全有牙、复原 sha256 逐字相等、复原后复跑全绿）**：M1 摘撞键降级 ⇒ `CommentAiSweepTest` **1 failed**；
M2 摘封顶传递（cap 恒 null）⇒ 单测 **1 failed**；M3 XML `>=` 改 `>` ⇒ `CommentAiSweepSqlIT` **1 failed**（边界）。
**门禁 451 → 454**（BUILD SUCCESS / 24.221 s；+3 全属本批）；**IT 六类 17/17**（`CommentAiFailLogIT` 2 + `CommentAiFailLogReplayIT` 2 + `CommentAiFailLogUniqueIT` 3 + `CommentAiQueueFullFailLogIT` 1 + `CommentAiShutdownFailLogIT` 1 + `CommentAiSweepSqlIT` 8；`BUILD SUCCESS / Total time 01:38 min`）。
⛔ 不动补扫开关、⛔ 不给 replay 口加封顶、⛔ 不删账行。取证 `logs/2026-10-12-批323-失败账两格-唯一兜底与重试封顶.md`。

## 130. 批324 · ②-5 Langfuse 甲半收官：mall-dev 独立 project + 三判据实测 + 会话归组（pytest 856 → 859）

**落地**：六容器起（compose 原文；`LANGFUSE_INIT_*` 走 **shell env 覆盖**、零文件改动）→ **mall-dev 独立 project**（`pk-lf-mall-dev-local`）→ Nacos host/public + env secret（双向对照 200/401）；Nacos 里那枚此前**误指向 codeharness** 的公开键已被替换。⚠️ v4 **events_only**：`/api/public/traces*` 404 ⇒ 程序化读数走 ClickHouse `events_full`。
**真对话一发**（付费点名）：`买一个办公用的手机，预算3000以内` ⇒ `intent=PRODUCT / rule=product-buy / source=shop / finish=recommend / degraded=True`；18 帧；`prompt 257 + completion 269 = 526`。
**判据表**：**a** 完整会话 `35d9be434b2e4225bdf5cbce58d3358e`（chat-turn→cs-graph→llm-chat 三节点树 + 三页截图）；**b** usage 形状 = `{completion 269, prompt 257, total 526, prompt_tokens_details{…, cached 0}}` —— **上游 `completion_tokens_details.reasoning_tokens`（直连现证字段存在）被 `llm.py:111` 显式丢弃** ⇒ thinking 独立栏位不存在（计在 completion 里）；**c** 降级可见（metadata chip `degraded: True` + BOOLEAN 分 `degraded=1` 在库）；**d** 同 traceId（日志三行 ↔ UI 标题）；**断连侧/票过期** = 批132 离线已覆盖。
**会话归组**（§7.3 归甲的那笔）：`_attr_ctx` 每次观测短进出 `propagate_attributes(session_id=…)`（4.15.4 的 `start_observation` 不吃这个参数）；main.py 传 `grant.session_id`；Sessions 页现证 4 会话 + `b324-normal-3` 挂 2 轮。判据 +3（⑪每观测进出各一次 / ⑫无 session 零触碰阳性对照 / ⑬钩子炸只降级不关观测面）⇒ pytest **856 → 859**。零 Java 改动 ⇒ 门禁/IT 照引。
取证 `logs/2026-10-12-批324-Langfuse甲半收官.md`、`docs/backend/observability.md` §7.4。

## 131. 批325 · RL3 第二层：可信代理语义实测四组 + 甲按现证否决（fail-closed）+ 乙设计过线；门禁 461

**测量矩阵**（网关 :8201 + admin :8080；探针绑源 `.2/.3`；admin DEBUG 留痕）：

| 网关 `trusted-proxies` | 输入 | admin 收到 XFF | 判读 |
|---|---|---|---|
| 未配 | .2(无头) / .2(伪造 8.8.8.8) | `null` / `8.8.8.8` | 零改写（D27 旧读数复现） |
| `127.0.0.1` | .2/.3 带伪造 | `8.8.8.8` | 对端不匹配 ⇒ 零改写 |
| `127[.]0[.]0[.][23]` | .2 无头 | **`127.0.0.2`** | 唯一写入路径：只"填入"、不追加 |
| 同上 | .2/.3 带头 | 原样 | 🔴 带了一概不追加不洗 |

**字节码更正**：真键 `spring.cloud.gateway.server.webflux.trusted-proxies`（`TrustedProxies.PROPERTY`）；值是**正则**（`Pattern.matches` 整串）。

**fail-closed 判据（洞复现）**：admin `mall.security.trusted-proxies=192.168.100.1` ⇒ 经网关伪造 XFF 变桶键（`⇒ 8.8.8.8`）。⇒ **甲否决采信路**：机制落码（`AdminRequestOriginParser` 升级：可信集精确匹配 / **全量 XFF 头行取末跳**（`getHeader` 只回首行的坑实测抓出）/ IP 字面量守卫），**可信集默认空** = 与批317 逐字相同。
**判据**：`AdminRequestOriginParserTest` **2 → 9 条**（含负面：不可信对端伪造不改来源；缺省态两条原样保留）⇒ 门禁 **454 → 461**（BUILD SUCCESS / 26.354 s；逐模块 `32+0+142+37+240+0+10` 求和自证）。真栈负面：直连 .2 伪造 XFF ⇒ 来历不变（origin=127.0.0.2，实测）。
**起飞件**：`mall-admin/application.yml` 加 `mall.security.trusted-proxies: ${MALL_ADMIN_TRUSTED_PROXIES:}`（空 + 注释指 D101）；**网关键不落**。
**乙**：Redis 多维（IP/账号/IP+账号，Lua 原子、TTL、DB5 隔离、fail-open）设计过线（D101 含爆炸半径表）⇒ 落地排下一批（②-6 下半）。
取证 `logs/2026-10-12-批325-RL3第二层-可信代理实测与否决.md`、`docs/decisions.md` **D101** + D27 注记、`docs/backend/observability.md` §3.8。

## 132. 批326 · RL3 第二层「乙」落地：`/admin/login` Redis 多维权（IP/账号/IP+账号 · DB5 隔离 · fail-open）门禁 468

**落码**：`AdminLoginRateLimiter`（Lua 单脚本三键 `INCR`+首次 `EXPIRE`；独立 **logical DB 5** 连接自建不进容器；前缀 `mall:admin:rl:login:`）挂在 `UmsAdminController.login` 前置；命中任一维（`> cap`）⇒ **真 HTTP 429 + `{"code":42901}`**（D18 句柄；维度名只进日志）。配置族 `mall.security.login-rate-limit.*`（timeout 250ms / window 60s / **10 / 40 / 5**；单维 ≤0 = 关该维，只停判定）。
**判据**：单测 **7/7**（边界 `==cap` 放行·`cap+1` 挡 / 三维修归因 / fail-open（抛 + 形状错）/ cap≤0 / 键形与账号归一截断）；真 Redis（Testcontainers）IT **3/3** —— 🔴 **30 发并发 ⇒ 恰好放行 5**（最小维上限；先读后写实现会超放）、dead-port fail-open **+ <3 s 时延断言**、TTL 真挂（>0 且 ≤60）。
**真栈活体**：8 连发 ⇒ 1~5 放行、**6~8 = 429/42901**；换账号阳性对照通过；`redis-cli -n 5` 现读三键 + TTL 53s、`-n 0` 零命中（DB 隔离现证）。
🔴 **活体抓到并修复的真缺陷**：不设命令超时 ⇒ redis 停后登录**挂 60 s**（fail-open 名义在、体感死了）⇒ 钉 250ms ⇒ 复测 **183/8 ms**；IT 加时延回归。**变异** M1 边界红 1 / M2 fail-open 红 1；终态 sha256 `727134fbcd8f29ff` 复原逐字相等。**门禁 461 → 468**（BUILD SUCCESS / 45.761 s；逐模块 `32+0+149+37+240+0+10` 求和自证）。`baseline_it_combined` 下枪应 +3（单类现证 3/3；合跑照引 280 + 差账）。
取证 `logs/2026-10-12-批326-RL3第二层乙-Redis多维权落地.md`、`docs/decisions.md` D101 批326 落地块。

## 133. 批329 · RL3 甲启用路径 b 落地：网关 `ForwardedHeadersSanitizer` + admin trusted 接线（两源经网关分桶复现）门禁 474

**落码**：`mall-gateway` 新增 `ForwardedHeadersSanitizer`（WebFilter，order=1 紧跟内置 XFFHF[缺省 0]）：客户端 `X-Forwarded-For` 一律**丢弃并改写为本跳对端**（单一值；取不到对端 ⇒ 删头）。`mall-admin` 的 `mall.security.trusted-proxies` dev 值（`192.168.100.1`）落 **Nacos `mall-admin-dev.yaml`**（仓库缺省恒空）。
**活体判据（cm-nacos/mysql/redis + 网关/admin JVM，全过）**：① 经网关 .2/.3 两源 ⇒ admin origin=各自真值（`peer=192.168.100.1 xff=127.0.0.x`）；② 经网关伪造 `8.8.8.8` ⇒ **经网关行里 xff=8.8.8.8 = 0 条**（洗回真值）；③ 直连伪造 ⇒ origin=对端（XFF 被忽略，负面）；④ **分桶行为**：A(.2) 30 并发 ⇒ **21×200+9×429**、同窗 B(.3) **5×200**（「打满只挡自己」经网关复现）。
**判据**：新 `ForwardedHeadersSanitizerTest` **6 条**（伪造被洗 / 无头补真值 / 无对端删头 / 他头不动 / order=1 / 多值收拢）；**变异** M1 no-op 红 4、M2 set→add 红 2，复原 sha256 `98e6ee63d5e3200c` 逐字相等。**门禁 468 → 474**（BUILD SUCCESS / 30.042 s）。取证 `logs/2026-10-12-批329-RL3甲启用路径b-网关净化器落地.md`、`docs/decisions.md` D101 批329 块、`docs/backend/observability.md` §3.8。

## 134. 批330 · IT 合跑差账结清：**287 / 58 类**（批311 的 280 之后 +7，逐类对上；墙钟 62:26）

**一枪合跑**（`mvn -o -pl mall-portal,mall-search,mall-admin test -Dtest=*IT`，标准 argLine；起跑 22:12:13 → 收枪 23:14:39 = **62 分 26 秒**；起跑前 availPhys **5.86 GiB** ⇒ 成本档按 **~62 分钟**记）。

**两法交叉 287 == 287**：
- 法一（reactor 汇总行）：admin **67** + search **5** + portal **215** = 287；
- 法二（起跑前落 cutoff 哨兵 `22:12:13`，取 mtime 晚于它的 `TEST-*.xml` 逐类求和）：**58 枚类**（admin 18 / search 1 / portal 39）= 287；`F=E=S=0`、异常标记 0、`BUILD SUCCESS`。

**+7 差值逐类对账**（vs 批311 的 280 / 56 类）：
| 来源 | 类 | 条 |
|---|---|---|
| 批323 · `CommentAiFailLogUniqueIT`（新） | +1 | +3（唯一兜底三判据） |
| 批323 · `CommentAiSweepSqlIT` 7→8 | — | +1（重试封顶边界判据） |
| 批326 · `AdminLoginRateLimiterIT`（新） | +1 | +3（Lua 原子/fail-open/TTL） |
| 合计 | **+2 类** | **+7 条** |

⇒ `baseline_it_combined` **280 → 287**；批326 起挂的「+3 差账」**就此结清**（且另外 +4 是批323 那两个 IT，此前未入账面 —— 本枪一并结）。
取证 `logs/2026-10-12-批330-IT合跑差账结清287.md`、`.qoder-tmp/b330/`（gun.log / gun.status / cutoff / crosscheck.py）。

## 135. 批332 · ① `mall-search` 热搜去重翻 D27（可信代理末跳）+ ② 菜单 28 角色绑定（DML · D92）门禁 474 → **485**

**① 单测（A 档）**：新建 `mall-search/src/test/java/com/dev/mall/search/config/SearchClientIpResolverTest` = **11 条**（形制照 `AdminRequestOriginParserTest` 九条，多两条：`gatewayPeer_singleValueXff_takesTheRealClient` 钉批329 净化器后「单值 XFF」的真实拓扑、`multiLineXffHeaders_enumeratesAllLinesAndTakesTheLast` 钉「多行头必须枚举」= 批325 C2 那个坑）。`mvn -o -pl mall-search test -Dtest=SearchClientIpResolverTest` ⇒ **11/11**、BUILD SUCCESS / 13.084 s。

**① 变异两发（各有牙，且红的是不相交的两组）**：

| 变异 | 改法 | 红 | 红的条目 |
|---|---|---|---|
| M1 | 摘「对端 ∈ 可信集」：`if (peer == null \|\| !trustedProxies.contains(peer))` → `if (peer == null)` | **2** | `defaultConfig_ignoresXff`、`untrustedPeer_forgedXffIsIgnored_evenWithTrustedConfigured`（= 两条负面判据） |
| M2 | 末跳改首跳（循环内加 `break`） | **3** | `trustedPeer_takesTheLastHop`、`trustedPeer_takesTheLastNonBlankHop`、`multiLineXffHeaders_…` |

两次 `RESTORE` 后 sha256 = `096c819851a86465ac22fda67ac196bffa16e7ec49c3ba05f6024d8b1ebe1a86`（与改前逐字相同）。

**① 门禁**：`mvn -o test` 23:40:56→23:41:51、BUILD SUCCESS / **52.318 s** / `F=E=S=0`；逐模块求和 `32+0+149+48+240+0+16` = **485**（474 → 485；+11 全属本批，`mall-search` 37 → 48）。

**① 活体（工件先预检，再谈结果）**：跑之前先证工件是新的 —— search jar 含 `SearchClientIpResolver.class`（23:41）、gateway jar 含批329 的 `ForwardedHeadersSanitizer.class`（22:08）、jar 内 `application.yml:86` 缺省空；ES `pms` docs.count=**110**（搜索真有结果 ⇒ `record()` 会被调到）；起始 dedup 键 **0** 枚。四容器 + 两 JVM（search 25544→重启 35000、gateway 35204）。

| 臂 | 桶键读数 | `search-client-ip` 留痕 |
|---|---|---|
| **A** 翻面前对照（可信集空） | `dedup:192.168.100.1:b332a1` + `…:b332a2` + **一枚** `quota:192.168.100.1` | `peer=192.168.100.1 xff=127.0.0.2 ⇒ 192.168.100.1`（看见真值但按口径丢弃） |
| **B** 翻面后（可信集=网关地址） | `dedup:127.0.0.2:b332b1` / `:b332b3`、`dedup:127.0.0.3:b332b2` + **两枚** quota（`.2` / `.3`） | `⇒ 127.0.0.2` / `⇒ 127.0.0.3` |
| 负面·直连伪造 | 落真源桶；`8.8.8.8` / `9.9.9.9` 进桶键**命中 0** | `peer=127.0.0.2 xff=8.8.8.8 ⇒ 127.0.0.2` |
| 负面·经网关伪造 | 落 `dedup:127.0.0.2:b332g1`，不含伪造值 | 到本服务时 `xff` 已是真值（批329 净化器洗过） |

⚠️ **共享状态的处置**（热搜 60s 窗 + 20 词配额 + 热词 ZSET 都是共享的）：八个测试词全带 `b332` 前缀，跑完逐词 `ZREM`（8 次各返回 1）⇒ `ZCARD` **20 → 12**、残留 `b332` 词 **0**、原有 12 词与分值逐字未动。⛔ 别把「配额满」读成「过滤生效」—— 本批一律用**不同的词**避开配额面。

**② DML（D92 四步硬序）**：`ums_role_menu_relation` 补 `(role_id=5, menu_id=28)`。

- **步① 备份**：`local-backup.sh` @ 00:59:08→00:59:19 ⇒ **exit 0 / ok=5 fail=0 skip=0**（mysql 72,971 B·对象 85｜nacos 3,704 B·dataId 7｜mongo 2,604 B｜minio 20,063,065 B·对象 239｜es 6 索引）；另加本表改前定点快照（单表 dump 2,664 B + 53 行 tsv，两份 sha256 落盘）。
- **步② 先登记再发**：语句原文先进 `docs/database/schema-changes.md`「批332 · ②」节，登记文本与待执行文件**逐字比对 = True** 才发；幂等写法的原因现读 = 该表**只有 `PRIMARY(id)`**、`(role_id,menu_id)` 上无唯一键。⇒ `ROW_COUNT()=1`，新行 `id=156`。
- **步③ 三栏**：结构栏改前后 `information_schema` 快照 `diff` **为空**（列/索引/约束/引擎/排序规则/全库对象数 85 全同）；内容栏 `COUNT(*)` **53 → 54**、`menu_id=28` 恰 **1** 行、`CHECKSUM=990842948`、**改后 54 行去掉新增那行后与改前 53 行 sha256 逐字相同**（`200a1c8fa41c404b…`）、消失行 **0**；读口栏 `getMenuList(adminId=3)` **24 → 25** 枚且含 `28 / aiMarketing`（改前同一条 SQL 现读 24 枚不含 28 = 先证前置成立）。负面：`role_id IN (1,2)` 命中 **0**；`ums_menu id=28` 九列未动（`create_time` 仍 `2026-10-04 19:15:00`）。
- **步③ 的变异证明（DML 也能做，办法是事务）**：`START TRANSACTION` → 摘掉守卫发裸 `INSERT … SELECT 5, 28 FROM DUAL` ⇒ `affected=1`、`(5,28)` 变 **2** 行、全表 **55** ⇒ 守卫**是承重的**；`ROLLBACK` 后现读 **54 / 1** ⇒ 复原未污染。幂等再证：同一句重发 ⇒ `ROW_COUNT()=0`。
- **步④**：三格全 ✅ ⇒ 临时件可删；实际处置 = **保留**在 gitignore 的 `.qoder-tmp/b332/` 作可复核取证（权威备份 = `daily/2026-10-13/`，照旧保留 14 天）。
- **「门禁/IT 不回退」的依据不是"跑了没红"，而是"没有判据依赖它"**：全仓测试对 `ums_role_menu_relation` / `getMenuList` **零命中**（`grep -rn` 于 `mall-*/src/test`，`.java` + `.xml` ⇒ 0）；且 IT 夹具库由 `document/sql/mall.sql` 灌（`AdminItMiddleware:53`）、种子里**没有** menu 28 ⇒ IT 侧零影响。同批门禁现值 485（增量全属①）。
- ⚠️ **同批查出、未修**：种子 `mall.sql` 落后现库 —— relation **35** 行（menu_id ≤ 25、最大行 id 126）vs 现库 **54** 行；`ums_menu` 段最大 id **25**、`aiMarketing` 零命中 vs 现库 25 行 / 最大 id **28** ⇒ 从种子重灌会丢掉这行菜单与其绑定（缺口自 2026-10-04 只在现库插行时就存在）。修它要整份重灌种子 = 独立件。
- ⚪ **本批未做**：起 admin JVM 真登录看 `menus` 数组（可选加强件）；其契约点「`name` 逐字 `aiMarketing`」已现读命中（`permission.ts:42` 按 `name` 对齐）。

**基线**：`baseline_gate` **474 → 485**；`baseline_it_combined` **287** 照引（本批零 IT 改动、未起枪）；`baseline_mallai_pytest` **859** 照引（零 `mall-ai` 改动）。

## 136. 批334 · ① 两格翻面（登录限流 ip 维 + 日志面 IP）与限流四值显式化 门禁 485 → **498**

**是什么**：用户令「做完①② 这两个项目就算彻底完工」⇒ ① 的两格 = 限流旋钮 + 日志面旋钮。**两格都不是"改值"，是同一类翻面**：解析 XFF 的**前置**（网关会洗）已由批329 兑现，而这两处还在用「网关地址」当客户端标识 —— 与批332 热搜去重同一类洞。

**落码**（三处，全在本仓）：
| 处 | 旧 | 新 |
|---|---|---|
| `UmsAdminController.java:80` | `loginRateLimiter.blockedReason(username, request.getRemoteAddr())` | `…blockedReason(username, adminRequestOriginParser.clientIp(request))` |
| `AdminRequestOriginParser` | 只有 `parseOrigin(request)`（带 DEBUG 留痕） | 加 `clientIp(request)`（**不带留痕**），`parseOrigin` 委托它 ⇒ 每请求仍只有一条 DEBUG |
| `mall-common` `WebLogAspect.resolveClientIp` | `trust=true` ⇒ 取 XFF **第一跳** | 枚举**全部**头行 ⇒ 取**末跳**，且**仅当对端 ∈ `mall.security.trusted-proxies`** 且末跳是 IP 字面量 |

配置：三服务 `mall.log.trust-forwarded-for` **false → true**（缺省空可信集 ⇒ 与 false 逐字相同 ⇒ 安全）；`mall-portal` 补 `mall.security.trusted-proxies` 键；Nacos 落 `mall-portal-dev.yaml`（1471→1633 B，三行 `ENC(...)` 逐字保留）与 `mall-admin-dev.yaml`（2224→2903 B，四值显式化）。

**单测**：新建 `mall-common/.../log/WebLogClientIpTest` **13 条**（缺省两条 / 总开关 / 单值真拓扑 / 末跳 / 末非空跳 / **多行头枚举** / 负面 / 无头空白 / 非字面量 / CSV 空格 / IPv6 / `looksLikeIpLiteral` 边界）；`WebLogSanitizerTest.clientIpIgnoresForwardedForByDefault` **改写** —— 🔴 它原先钉的正是**不安全形态**（`trust=true` ⇒ 断言 `8.8.8.8`）。

**变异三发（各有牙、互不相交）**：

| 变异 | 红 | 红的条目 |
|---|---|---|
| M1 摘「对端 ∈ 可信集」（`\|\| !trustedProxyContains(…)` → 删） | **3** | `defaultConfig_ignoresXff` / `untrustedPeer_forgedXffIsIgnored…` / 旧的 `clientIpIgnoresForwardedForByDefault` |
| M2 末跳改首跳（内层循环加 `break`） | **2** | `trustedPeer_takesTheLastHop` / `trustedPeer_takesTheLastNonBlankHop` |
| M3 「枚举全部头行」换成 `getHeader()`（只回第一行） | **1** | `multiLineXffHeaders_enumeratesAllLinesAndTakesTheLast` |

三次复原 sha256 `83739e8bd015c295408600dc178db1f5ca274b91096456c03b91c87d3a5c165c` 逐字相等。
⚠️ **M2 的边界值得记**：给内层循环加 `break` **不会**弄坏多行头那条（外层 while 继续，下一行会覆盖 `last`）⇒ 多行头必须由 M3 这种「换成 getHeader」的变异来钉。

**门禁**：`mvn -o test` 01:42:12→01:42:51、BUILD SUCCESS / **38.529 s** / `F=E=S=0`；逐模块 `45+0+149+48+240+0+16` = **498**（485 → 498；+13 全属本批，`mall-common` **32 → 45**）。改过 `mall-common` ⇒ 先 `mvn -o install -pl mall-common,mall-mbg`（真仓 jar 01:41）。

**工件预检（§8 纪律）**：admin jar 里 `AdminRequestOriginParser.class`/`UmsAdminController.class` = 01:42；**portal fat jar 内嵌的 `mall-common-1.0-SNAPSHOT.jar` = 01:41**（不是旧件），且 `javap` 现读其 `WebLogAspect` 是 `resolveClientIp(HttpServletRequest, boolean, String)` **新三参签名**。

**活体**（起 mysql/redis/nacos/mongo/rabbitmq 五容器 + 网关/portal/admin 三 JVM；portal 8085 / admin 8080 / 网关 8201）：

| 臂 | 读数 |
|---|---|
| **A** `.2`/`.3` 绑源经网关打 `GET /mall-portal/home/serverTime` | portal 日志 `ip='127.0.0.2'` / `ip='127.0.0.3'`（**同屏对照** admin 的 `login-origin peer=192.168.100.1` ⇒ 对端确是网关，记的却是真客户端） |
| **B** `.2`/`.3` **直连** :8085 带伪造 `8.8.8.8`/`9.9.9.9` | 日志四行全是对端 `127.0.0.2 ×2 / 127.0.0.3 ×2`；**伪造值进日志 0 行** |
| **C** `.2`/`.3` 经网关打 `/mall-admin/admin/login` | Redis DB5 出现 `ip:127.0.0.2` + `ip:127.0.0.3`（**两枚按源桶**）+ `ipacct:…`；**网关地址当桶键 = 0 枚** |
| **D** 直连 :8080 带伪造 | `login-origin peer=127.0.0.2 xff=8.8.8.8 ⇒ 127.0.0.2`（负面仍钉死） |
| **E** 旋钮现证 | 临时 `ip-per-window: 2` + 重启 admin ⇒ `.4` 同源 3 发 = **200/200/429**，日志 `登录限流命中 dim=ip ip=127.0.0.4`、body `code:42901`；随后值还原 40 |

**①c 结论（说白）**：四值**数值未改**（无流量证据支持移动），改的是它们**作用的维度** —— 翻面后 ip 维恢复**每客户端**粒度，三档"每对端 / 每账号 / 每对端+账号"的设计含义才真正成立。🔴 且四值**只在构造期读**（无 `@RefreshScope`）⇒ **改值必须重启 mall-admin**，这条写进了 Nacos 注释。

**未做（刻意）**：三轴（admin 解析器 / search 解析器 / mall-common 日志解析）仍是**三份同形实现**，本批不合并（合并要动两个已落地且带判据的类）⇒ 登记为点名债：改口径要三处同改。

## 137. 批335 · ② 种子 `mall.sql` 的"落后"已修 —— 修法是 **2 行定点补**，不是整份重灌（门禁 498 不回退）

**范围是怎么定下来的（先量后改）**：批332 登记的是「种子落后现库 ⇒ 重灌会丢菜单入口」。开工先把**漂移面量全**：

- **种子是什么**：文件头现读 `Navicat Premium Data Transfer / Source Server Version : 50719 / Date: 11/05/2023` ⇒ 它是 **2023 上游样板**，不是我们现库的转储。76 张表（CREATE+DROP 各 76）、53 张有 INSERT、共 **1,653** 行。现库 83 基表 + 2 视图。
- **逐表差集**：种子有数据而现库没有的表 = **0** 张；行数不一致 = **27** 张。差值最大的依次是 `ums_admin_login_log` 412→751（**+339 = 纯运行日志**）、`oms_order_item` +57、`oms_order` +49、`oms_cart_item` +40、`ums_member` +36 …。
- ⇒ 🔴 **整份重灌是错的**：① 会把运行日志/测试订单/购物车/会员/失败账灌进**测试夹具基线**；② 会改写 schema 段，让 IT 夹具链随后要跑的 `upgrade-*.sql` 因"重复列"失败；③ `EXPECTED_TABLES = 83` 的算式（base + upgrade）失去意义。

**真正该补的只有 2 行**（配置面）：

| 表 | 加的行 | 为什么 |
|---|---|---|
| `ums_menu` | `(28, 12, '2026-10-04 19:15:00', 'AI 营销助手', 1, 5, 'aiMarketing', 'product-list', 0)` | 2026-10-04 那行只进过现库；菜单树由绑定驱动 ⇒ 不补则重灌后**入口消失** |
| `ums_role_menu_relation` | `(156, 5, 28)` | 与上一行配套；只绑 role 5（兄弟页 12/13/14/16/17~20 全只绑 role 5 的口径） |

🔴 **一条重要的反向结论：现库多出的 18 行是孤儿，种子不该收**。`ums_role_menu_relation` 现库 54 行 vs 种子 35 行，差的 19 行里 **18 行指向 role 7/8/9**，而现库 `ums_role` 现读**只有 1/2/5**（`LEFT JOIN` 现证 18 行对不上角色）；`ums_role_resource_relation` 同形再 18 行。⇒ 那是**现库的脏数据**，不是"该同步的基线" —— **种子在这点上比现库干净**。

**判据（四条，都能当场复算）**：

1. **静态集合比对**：种子 `ums_menu` id 集 **25** ≡ 现库 **25**（差集两侧皆空）；`ums_role_menu_relation` 的 `(role,menu)` pair：种子 **36** / 现库 **54**，**现库独有恰好 = 那 18 枚孤儿**、**种子独有 = 空**；`(5,28)` 两侧都在；**孤儿未进种子**（现读确认）。
2. **装载证明**：`mvn -o -pl mall-admin test -Dtest=ApiDocCoverageIT` ⇒ **2/2 绿 / 1:14 min**；日志现证容器链 `mysql:8.0` → `redis:7` → `minio/minio:RELEASE…` 真起，且 `AdminItMiddleware` 灌完 **12 份脚本**后断言 `information_schema` 表数 == **83**、不等即抛 —— 我的 2 行若语法错，整链会在装载处中断。
3. **语句现证**：把种子里那两行**原样**（从文件里抽出来的字节）打进现库 ⇒ 正好 `ERROR 1062 Duplicate entry '28' for key 'ums_menu.PRIMARY'` —— 证明 ① 语句合法、② 列序/类型与真表一致、③ 它指向的正是已存在那行；`START TRANSACTION … ROLLBACK` 后现读 **25 / 1 / 1** 不变（未污染）。
4. **门禁不回退**：`mvn -o test` 01:53:52→01:54:20、BUILD SUCCESS / **26.736 s**、逐模块 `45+0+149+48+240+0+16` = **498**（与批334 同；本件零 Java 改动）。

**行号未漂（这条容易漏）**：`mall.sql` 被另外两处文档/测试按行号引用（`PortalReadEndpointIT` 引 `:2775-2778` 会员等级种子、`RefundStatusGateTest` 引 `:760`、`SeckillConcurrencyIT` 引 `:2002-2003`、`CouponIntegrationExclusionTest` 引 `:2706`）—— 我的插入点在 **2980+ / 3166+**，全部在其后 ⇒ 这些行号**不变**；已逐行读过原内容确认。

**⚠️ 一次选错证明载体的记录**：第一发我挑的是 `AdminLoginRateLimiterIT`（以为它走 `AdminItMiddleware`），9.2 s 就绿了 —— **太快**，一查发现它**只起 Redis、不灌种子** ⇒ 这条绿**不证明种子能装载**。换成真正走中间件的 `ApiDocCoverageIT`（2 条）才拿到装载证据。教训：**"绿"要先问"这条绿覆盖了什么"**，尤其是挑代表性用例时。

## 138. 批336 · 三仓代码审查出账 + 资损三件修复（阶梯价免单 / SKU 改库存并发作废 / 秒杀余量窗内不回写）门禁 498 → **517**

**审查口径**（用户令「审查两个前端和后端的所有代码」）：10 路静态扫描铺满 mall-admin 21k / mall-portal 34k / mall-mbg 68k / mall-search 3.3k / mall-common 2.7k / mall-gateway 2.1k Java + mall-ai 28k Python + `mall-admin-web` 21.6k / `mall-agent-web` 8.5k ⇒ 候选 60 余条，**每条回到代码里逐行复核并确认守卫不在别处** ⇒ 立账 30 条（后端 19 / mall-ai 3 / admin-web 6 / agent-web 2）；扫描报出但未复核的 ~26 条只进「待复核」档（§6 三分法，不标绿）。排除 8 项**已登记决策**（D31 权限开关 / 网关匿名白名单读路径 / 本地短信桩打码 / sku 98-102 脏值 / D53-D54 ES 异步 / rrf_k 惰性 / SQLite checkpoint / `alipay.refund.enabled=false`）。

**读数**：`mvn -o test` ⇒ BUILD SUCCESS / **51.597 s** / 逐模块 `45+0+158+48+250+0+16` = **517**，F=E=skip=0（498 + 19 = 四枚新类：`PmsProductLadderRowGuardTest` 5、`PmsSkuStockConcurrentLockTest` 4、`LadderPickUsableRowTest` 5、`SeckillReconcileRewriteGateTest` 5；秒杀那组窗口相对当前时刻取，与 T-50 同口径）。日志 `.qoder-tmp/b336/gate-final.log`（首跑 `.qoder-tmp/b336/gate.log` = 同值 517 / 56.529 s）。

**变异**（四把守卫各摘各的，红在各自的类里）：M1 写侧恒早退 ⇒ 红 4/5；M2 摘读侧滤网 ⇒ 红 4/5；M3 `mayRewriteStock` 恒真 ⇒ 红 3/5；M4 摘写后回读 ⇒ 红 2/4。逐字还原后 `grep -rn MUTANT` 零命中、门禁复跑仍 517。

**种子读数（只量不洗）**：`pms_product_ladder` 35 行里 **21 行** `count=0 且 discount=0.00`（属主 22/23/24/26/28~44），而这 21 个商品无一为 `promotion_type=3` ⇒ 阶梯分支不进它们 ⇒ 种子无活体免单；阳性对照 = 种子确有 3 号商品 **27**，其阶梯行合法。工装 `.qoder-tmp/b336/ladder_audit2.py`。

🟡 **本批未实测那一半**：`PmsSkuStockDao.xml` 的 `stock = IF(VALUES(stock) >= IFNULL(lock_stock,0), ...)` —— 单测档无容器，MySQL 才评估得了这条表达式（Java 回读那一支有 M4）。本批**没跑 IT** ⇒ IT 档仍引 287 未复证；补它的命令写在 `logs/2026-10-13-批336-资损三件.md` 的三分法一节（单类 IT 模板）或并进货 批343 的三模块合跑。


## 139. 批337 · 券与订单一致性三件（退券按 orderId / 关单加 status CAS / 发货历史同集）门禁 517 → **531**

**来源** = 批336 三仓审查台账 `plan/09` §6 A 段第 4/5/6 行（用户常授权持续开批，不需要逐批确认）。

**三件**：① 退券从「按（会员,券模板,已使用）取 `get(0)`」改为按 `order_id` 归还，复用退款那支已在跑的
`PortalCouponDao.returnUsedCouponByOrder`（超时取消 `:452` 与会员/系统取消 `:508` 两支都改；核销那一支保留 `get(0)` 是合法的，
挑哪张都对、挑中即挂单）——`per_limit>1` 时改前取消 A 单会翻掉 **B 单** 那张券，B 单的折扣留在订单上而券却可再花。
② 后台批量关单：前置查询与 **UPDATE 的 WHERE** 都带 `status=0`，CAS 少改到行 ⇒ 点名被支付的单并整笔作废（补 `@Transactional`），
空 `ids` 返回 0（MBG `andIdIn(空列表)` 那颗裸 500）；**只加守卫不释放**（用户拍板）。
③ 批量发货历史行与 UPDATE 同集（改前 SQL 只碰 `status=1`，历史行却对全部提交 ids 照插 ⇒ 幽灵「完成发货」；批181 修过 close 这一支漏了）。

**读数**：还原变异后的终跑 `mvn -o test` ⇒ BUILD SUCCESS / **47.457 s** / 逐模块 `45+0+168+48+254+0+16` = **531**，F=E=skip=0
（+14 = `CouponReleaseByOrderTest` 4 + `OrderCloseStatusCasTest` 5 + `OrderDeliverySameSetTest` 5；变异前那一枪 `.qoder-tmp/b336/gate-b337.log` 同值 531 / 42.721 s）。
变异：M5 退券恒早退 ⇒ 红 2/4；M6 去掉 UPDATE 的 `status=0` ⇒ 红 1/5；M7 历史行退回全量 ⇒ 红 1/5。三处逐字还原，
`grep -rn MUTANT` 零命中，还原后终跑 `.qoder-tmp/b336/gate-b337-final.log`。

🟡 **本批未实测的两格**：① `OrderCalcAndIdempotencyIT`（真表钉退券清 `order_id/order_sn` 那一格）没复跑——退券后**清列由 SQL 做**、
语义等价但选行条件变了；② 三模块 IT 合跑（含批336 欠的那句 `IF(...)`）⇒ 两格都归 **批343**，现值仍引 **287 / 58 类**（批330）。
mall-ai 零改动 ⇒ pytest 仍引 **859**。零容器收口：未起 Docker 引擎、未起 JVM、无遗留进程。


## 140. 批338 · NULL 家族四条下网 + 批336 那句 SQL 的真库证明 门禁 531 → **538**（IT 单类 6 + 21 绿）

**范围** = 台账 `plan/09` §6 A 段 7/8/9/10 行 + 批336/337 各欠的一格 IT。**开工第一条命令 = 起 `cm-mysql` 量现库**（不量就只能一直写「潜在」）：
`promotion_type IS NULL` 0 行 / `sms_coupon.end_time IS NULL` 0 行 / 🔴 `ums_member.integration IS NULL` **34 / 46** ⇒ 积分那格是**活体**；
`pms_product_ladder count=0 且 discount=0` **25** 行，属主商品无一 `promotion_type=3` ⇒ 批336 的读侧滤网是下网不是止血。

**四条下网**（都收成 `static` 一处，失败方向改成业务提示）：`OmsPromotionServiceImpl#promotionIs` /
`OmsPortalOrderServiceImpl#hasEnoughIntegration` / `UmsMemberCouponServiceImpl#notExpired` / `PmsPortalProductServiceImpl#detail` 的
「商品不存在或已删除」守卫（这条口在网关匿名白名单里 ⇒ 扫坏 id 就能打出一枚裸 500）。

**读数**：门禁 `mvn -o test` = **538**（+7 = `NullColumnGuardFamilyTest` 7 条），F=E=skip=0，BUILD SUCCESS / 52.7 s。
变异 M8/M9/M10/M11 四把刀同时摘 ⇒ **7 条里 6 条红（3 Failures + 3 Errors）**，④c 反向格按预期保持绿；逐字还原后 `grep MUTANT` 零命中、复跑 538。
IT 两枪（本批起了引擎 + `cm-mysql`）：新类 `SkuStockLockGuardIT` **6/6 绿**（类内 43.31 s / 总 01:27 min）——
`IF(VALUES(stock) >= IFNULL(lock_stock,0), ...)` 与 `IFNULL` 的三值逻辑第一次拿到真库证据（批336 留的那格 🟡 关闭）；
`OrderCalcAndIdempotencyIT` **21/21 绿**（54.19 s / 58.171 s）——批337 把退券选行改成 order_id 后，真库上「清 `order_id/order_sn`」那格复证通过。

**⚠️ 台账算术与读数的区别**：合跑真数仍是批330 的 **287 / 58 类**；本批新增 1 枚 IT 类 6 格 ⇒ 下一枪合跑**预计 293 / 59 类**，
这是**推算**，不是读数，取真数时以实际为准。
**编译/工装坑两条**：`assertThat(JsonPath.read(body, "$.code"))` 是**重载歧义**（编译不过）；套 `String.valueOf(...)` 又被推成
`String.valueOf(char[])` ⇒ 运行期 `ClassCastException: Integer cannot be cast to [C`。定形写法 = 先 `Object v = JsonPath.read(...)` 再转字符串。


## 142. 批339 · 鉴权两件：停用/删除即吊销会话 + 后台读口不再吐 BCrypt 散列　门禁 538 → 544

**两格都属 B2 族**（`docs/security-review.md` §4 那个族），都是「改了库没改在线状态」与「响应体带凭据材料」的经典形状：
① `update(status=0)`/`delete` 改前只清业务缓存，而 `status` 只在 `login()` 读一次、拦截器只 `checkLogin()`、
票 `timeout: 604800` + `active-timeout: -1` ⇒ 被停用的账号拿着旧票还能用满 **7 天**（直连后台端口时连网关资源规则都不过）；
② `/admin/list`、`/admin/{id}` 直接序列化 `UmsAdmin`（全仓零 `@JsonIgnore`）⇒ 任何登录管理员能整批拉走 BCrypt 散列离线破解。

**落法**：吊销抽成两层 `protected` 接缝 —— `revokeAdminSession(id, reason)`（失败 ⇒ `LOGGER.error` + `code:500` 带「请重试/人工踢下线」，
⛔ 不静默）与 `logoutByLoginId(id)`（`StpUtil.logout(adminId)` 那一层）。散列在**读侧**清，⛔ 不给 model 加注解（会吃掉 `/admin/update` 的改密码入参）。

**读数**：门禁 `mvn -o test` = **544**（+6 = `AdminCredentialAndSessionTest` 6 条），F/E/S 见下；
变异 M12（短路 `update()` 的吊销门）⇒ 红 3 条（触发格 + 失败响亮格 + 成功不打扰格），而 `deleteTriggersRevocation` **保持绿**
⇒ 两个门是分开证的；M13（去掉 `list()` 的清列）⇒ `listHidesTheHashForEveryRow` 红；合计 **4 红 / 6 格**，逐字还原 `grep MUTANT` 零命中。
IT：`AdminSessionGuardIT` 新增 `disablingRevokesTheLiveToken` —— 真登录拿票 ⇒ 停用 ⇒ 同一张旧票打 `/admin/info` 变 `code:401`，
带「停用前能用」的空匹配对照与「账面 `status=0`」的对照（读数行见 `logs/2026-10-13-批339-停用即吊销与散列不外泄.md`）。
🟡 `delete()` 那支的端到端没证（夹具里受害者票在停用步骤已废、没有第二枚在职管理员票可用）⇒ 归批343 的 IT 枪一并补。✅ **批343 已补（2026-10-13）**：自删形状 —— 受害者票即操作票，删完同一张票当场 401；`AdminSessionGuardIT` 5/5（首绿 50.45 s / 还原后复绿 49.19 s）+ 变异 M20（删号不吊销）红 1（NPE-500 反证）。


## 143. 批340 · 删除级联（分类 / 品牌）与券「全行写」　门禁 544 → **557**

三件同族：**服务端把「该不该动」交给调用方自觉**。分类与品牌裸删（名下有在册商品也照删 ⇒ 悬空 `product_category_id`/`brand_id` + 陈旧 `brand_name` + 子分类孤儿 + 属性关系悬空行），
而仓里两枚规定动作（批175/180 的分类转移、批172 的 `/brand/counts`）一个没人强制、一个只给前端看；券 `update` 是全行写
（只改名就把 `count/platform/type/publish_count/use_type/start_time/end_time` 清 NULL 还回 code:200），
关系表把「没带列表」当「清空」且不查券在不在。

**落法**沿用本仓既有口径（分类 `update()` 里批298 的「键在才动、键不在不碰」+ 商品侧 T-42 `replaceOnlyWhenSubmitted`）：
删除口把守卫放服务端并把数量说进消息；券换 `updateByPrimaryKeySelective` + `null` 不碰 / 空列表才清 + `use_type` 按「提交优先、否则库里现值」+ 先确认券在。

**读数**：`mvn -o test` = **557**（+13 = `DeleteCascadeAndFullRowWriteTest` 13 条），F=E=skip=0，BUILD SUCCESS / 38.551 s。
变异三枪：M14（分类三关全摘）⇒ 红 3（①a/①b/①d）；M15+M16（品牌两守卫 + 券退回全行写与只看提交 `useType`）⇒ 红 4（②a/②b/②c/③a）
**并连带批158 那 3 格红** ⇒ 换 selective 没弄丢既有守卫语义、反被其判据兜住；M16b+M16c 单独一枪 ⇒ ③b 红（「没带列表 = 清空」那一支确有牙）。
三处逐字还原，`md5sum` 与变异前备份**逐枚相等**。
⚠️ 工装教训一条：**打变异只做单行替换，别做区域切片** —— 第一版用 `b.index(下一个方法头)` 定位区域，结果那个方法名在文件里更靠前，
把中间一段复制了一份 ⇒ 编译期「已定义变量」并连带若干文件「找不到符号」；备份先行 + md5 校验，未污染工作区。
🟡 未证：分类/品牌删除与「同时有人挪商品进来」的并发窗口仍是先查后改（守卫进 SQL 的 WHERE 要新 DAO 方法，另件）。

## 144. 批341 · 门户读侧四件（publish 过滤 / keyword 转义 / 数量守卫 / pageNum 基线）　门禁 557 → **570**

台账 `plan/09` §6 A 段 11/12/19 + E 段 pageNum。四件里三件是「读/写侧口径漏了」：
门户 DB 搜索只过 `delete_status`（ES 那条早过滤了 `publish_status = 1` ⇒ 两搜索口可见集不一致，未上架带价可见）；
keyword 不转义 `%`/`_`（`keyword=%` 等于取消筛选 + 全表扫描）；`updateQuantity` 不判空/不判正负（`?quantity=-5` 可写进负件）。

**落法**：① `PmsPortalProductServiceImpl.search` 补 `andPublishStatusEqualTo(1)`（对齐 `EsProductDao.xml:41`）；
② keyword 按批247 订单号那条的形状（`\`→`\\`、`%`→`\%`、`_`→`\_`，先 trim、空串不拼条件）；
③ `updateQuantity` 复用 `add():53-56` 的守卫与文案；
④ E 段 pageNum 复核结论 = **保留两侧语义分叉、一个都不改**（PC `esPageParams`、H5 `d6acaa0` 各自换算 1 基→0 基；改任一侧语义都会让 n≥2 整体错一格）
＋门户控制器默认值 `0 → 1`（改前省参经 PageHelper 打空页：`total` 有值、`list` 空）。

**读数**：`mvn -o test` = **570**（+13 = `PortalProductSearchFaceTest` 9 + `CartUpdateQuantityGuardTest` 4；mall-portal **261 → 274**），
F=E=skip=0，BUILD SUCCESS / 43.258 s；变异四枪后逐字还原（`md5sum` 三枚全等）终跑 **29.826 s = 570 不回退**。
IT 单类 `PortalSearchFaceIT`（真 MySQL+Redis+Rabbit 夹具、MockMvc 真链路）**5/5**：首绿 47.26 s、还原后复绿 46.25 s。
变异四发八枪（unit + IT 各一）：M1 摘 publish ⇒ unit 红 1 / IT 红 1；M2 摘转义 ⇒ unit 红 3 / IT 红 2；M3 摘数量守卫 ⇒ unit 红 3 / IT 红 1；
M4 默认值回 0 ⇒ unit 红 1（annotation 值 pin）/ IT 红 4（本格 0≠2 + 3 格连坐：那三格也省 pageNum ⇒ 撞同一空页形状，并**现证「`total` 有值、`list` 空」**）。
🔴 格间解耦一条：④ 那格起初会断言 `total==3` ⇒ M1 摘 publish 时会连坐；去掉 total 只钉 `list.size()==2` 后四把刀互不交叉。
🟡 未证：IT 合跑仍引 **287 / 58 类**（批330 现证）；本批 +5 格/1 类（并入批338 欠的 +6 格/1 类）⇒ 「预计 **298 / 60**」是**推算**，由批343 合跑两法交叉收口。🔴 **批343 更正（2026-10-13）**：本行「由批343 合跑收口」**作废** —— 用户令「不需要合跑了，没有什么用，你修好bug就可以了」；IT 面按单类跑，不再排合跑校正批。增量账见 §146。

## 145. 批342 · mall-ai 三件（钱闸不被吞 / 内部票恒时比较 / QueryCache 上限）　pytest 859 → **875**

台账 `plan/09` §6 B 段 20/21/22 行（三仓审查的 mall-ai 三条）。三件同族：**守卫写了但没接满、或接法不对称**。
① 钱闸：`run_nightly`/`run_structured` 的 per-case 宽 `except` 吞 `BudgetExceeded`（循环照跑、外层"钱闸停"成死代码、退出码不说 4），
且 `structured_answerers` **没有发前闸** ⇒ 超闸后照打付费模型；② 内部票：五个入口 `!=` 比较（Java 侧早已 `MessageDigest.isEqual`）；
③ `QueryCache._items` 无上限、过期不清 ⇒ 驻留进程只涨不减。

**落法**：两处 `except BudgetExceeded: raise`（普通"一条坏"照旧不拖死整轮）；`structured_answerers(llm, *, answer_max_tokens)` 三闭包各加发前 `allow_next`（闸值从规则文件传，⛔ 不给代码默认值）；主服务四口共用 `_internal_token_matches`（`hmac.compare_digest`，fail-closed）+ rerank 同口径；`QueryCache(max_items=1024)` 超容先清过期再按插入序淘汰、访问过期键顺手清；`import sys` 上移模块顶层（GBK 修复不再被静默弄废）。

**读数**：pytest **859 → 875**（+16 = money-gate 6 + 恒时 6 + 缓存 4），首跑 `875 passed / 13.78 s`、还原后终跑 `875 passed / 13.66 s`。
变异 7 刀 3 枪：R_A（M1~M4，一文件四刀）恰红 4 格；R_BC（M5+M6 两处退回 `!=`）恰红 6 格且**其余 81 条功能判据全绿**（`==` 是行为等价变异 ⇒ 恒时只能靠结构 pin 测，这条枪就是该 pin 的必要性证据）；R_D（M7 摘收容量）恰红 3 格。
四文件还原 `md5sum` 全等；零 Java 改动 ⇒ 门禁 **570 照引**、IT **287 / 58 类照引**。
🔴 一条方法论入册：**恒时比较的"等价变异"**——`==` 与 `compare_digest` 在行为面完全等价，变异刀不会让任何行为判据变红 ⇒ 结构性 pin（替身恒假）是唯一有牙的形状。

## 146. 批343 · A18 调度池（五任务不再共用单线程）+ 删号端到端补格　门禁 570 → 572

台账 `plan/09` §6 A 段 18 行 + 批339 留的 🟡（`delete()` 端到端）。
① `SpringTaskConfig` 挂自定义 `ThreadPoolTaskScheduler`（池 = `@Scheduled` 方法数 **5**，前缀 `mall-task-`，shutdown 等 30 s）—— 改前 Boot 缺省池 = 1 条线，订单超时扫可饿死秒杀 60 s 兜底撤单扫（broker 挂时唯一回补）；
② 新 `SpringTaskConfigSchedulerTest` 2 格：配置 pin（core=5）+ **并发栅栏**（两枚 fixedDelay 任务必须能同时在跑；单线程池下第二枚永远等不到线程 = 饿死形状本身）；变异 M18（池回 1）/ M19（摘 bean 走本地单线程回退）各红 2 格；
③ `AdminSessionGuardIT` 补 `deletingRevokesTheLiveToken`（**自删形状**：受害者票即操作票）—— 批339 的 `delete()` 端到端欠账结清；单类 5/5（50.45 s）；变异 M20（删号不吊销）红 1，形状 = 无吊销时旧票穿过拦截器、`/admin/info` 打在已删行上 **NPE 500**（恰好展示吊销缺位时旧票还能进业务层）。

**读数**：门禁 `mvn -o test` = **572**（+2），F=E=skip=0 / BUILD SUCCESS / 44.711 s；逐模块 `45+0+187+48+276+0+16` 求和自证。
🔴 **三模块 IT 合跑被用户令取消**（2026-10-13 19:5x：「不需要合跑了，没有什么用，你修好bug就可以了」）—— 起枪约 3 分钟（`AdminLoginRateLimiterIT` 3/3 + `AdminAuthGuardIT` 9/9 绿）后进程树被停、ryuk 回收零残留 ⇒ `baseline_it_combined` **冻结为最后现证 287 / 58 类**（批330），不再按批校正；增量旁记（+6/1 批338、+1 批339、+5/1 批341、+1 批343、+2 批347 ⇒ 「300/60」仅参考）；今后碰 IT 的批按**单类跑**收口。
🟡 **未证**：调度池的长期并发时序（判据已钉"能并行"；顺序无流量不打紧）。

## 147. 批344 · AI `sessionId` 绑会员登录会话（后端绑 + agent-web 配契）　门禁 572 → 577

台账 `plan/09` §6 D 段 30 行（用户已拍：后端把 sessionId 绑会员登录会话）。改前每次换票 `UUID.randomUUID()`
⇒ 票 5 分钟一换、mall-ai 的 thread_id 跟着换 ⇒ 空闲 >4.5 分钟再问一句历史静默走丢。

**落法**：`AiTicketService.loginSessionScopedSessionId(memberId, loginToken)` = `UUID.nameUUIDFromBytes("mall-ai-session:{memberId}:{token}")`
（确定性 + 仍是 UUID 形状；token 不落账）；token 由 Controller 从 `StpMemberUtil.getTokenValue()` 取（`is-share:false` ⇒ 每次登录新 token ⇒ 登录会话语义）；
缺登录态 fail-loud。运营票未绑定（边界见 D102）。前端配契 = agent-web 注释对齐 + 1 格状态机判据（同值续票不清本地会话与消息；本地提交 `028bfcb`）。

**读数**：门禁 `mvn -o test` = **577**（+5 = `AiTicketSessionBindingTest`；mall-portal 276→281），F=E=skip=0 / BUILD SUCCESS / 48.903 s。
IT 单类 `AiTicketIT` **7/7**（50.09 s；含新 J6 连续换票 sessionId 恒等 / J7 重登换新）。变异 4 枪：M21（退回随机）unit 红 1 + IT J6 红 1；
M22（去 token）unit 红 1 + IT J7 红 1；M23（前端：同值续票被误当新会话清史）agent-web spec 红 2（本格 + ③ 同族连坐）。还原 md5 三枚全等（含 agent-web `838827b6…`）。
agent-web 八道门禁 full 档全绿（`test:unit` **664**）。

## 148. 批346 · E 段 mall-ai 三条修复 + 度量口径更正（noanswer 不并进增益均值）　pytest 875 → **878**

三件：① `app/insight.py` 的 `_listing` 补 price 封顶（`MAX_PRICE_CHARS=24`，`str()` 后截断 —— dict repr/超长串都能撑 prompt 预算）；
② `jobs/embedding_job.py` faq/comment 两处「待删」集合内联在生成器里（`not in {c['doc_id'] for c in chunks}`）⇒ `have × chunks` 的 O(n²)，hoist 出循环（源扫描判据 `test_embedding_job_source_scan` 钉形状）；
③ 🔴 **口径更正**：`evals/retrieval_metrics.aggregate_by` 与 `jobs/bench_eval._mean` 的增益均值改**只算 `expectZero=False` 的案** ——
两处文件注释本就写着「⛔ 不许把它们并进 recall 的均值」，实现却把 noanswer 例的 `recall=0.0` 一并拉进均值（代码与自述口径矛盾）。
纯 noanswer 切片 ⇒ 均值列 None（不适用），`cases`/`scored`/`zeroHitCases`/`noanswer` 照旧可读。
**⚠️ 跨批对比必读**：历史 `overall/byType` 的 recall/mrr/ndcg 读数按**旧口径**（被 noanswer 份额压低，语料 999 条中 111 条 noanswer ≈ 低 11% 相对量级），
跨批对照须换基线；四处既有判据随批迁移（`test_overall_averages_do_not_mix_opposite_directions` 期望 `(1.0+0.5+0.0)/3 → (1.0+0.5)/2`、
`test_noanswer_slice_reports_restraint_only` 与 `test_rrf_k_scan::test_expect_zero_cases_never_enter_the_gain_means` 与
`test_retrieval_metrics_graded::test_aggregate_by_slices...` 的纯 noanswer 切片 recall 由 0.0 → None）。
④ 复核为旧账：turn-degraded **早在** `main.py:974` 记录（+ KINDS + harvest 全量消费）。
**读数**：pytest **875 → 878**（878 / 13.86 s）；变异 3 刀 2 枪（R1 红 2 / R2 红 5 = 排除族全体）；还原 md5 全等。

## 149. 批347 · E 段收尾②：`bought` Hash 补 TTL + 批336 欠的 reconcile IT 网迁移　门禁 596 保持，单类 IT 26/26

**现象**：E 段两条 ⏳ 之一 —— `lua/seckill-quota-cas.lua` 的 KEYS[3]（`bought`，限购计数 Hash）三处写入从不 `EXPIRE`
⇒ 每条抢购记录在 Redis 里留一个永久键（stock 键却是「场次结束 + 1800s」有限寿命）。修法（台账原案）：Lua 补 EXPIRE + 真 Redis IT。

**落法**：两个写值处各补一行 `redis.call('EXPIRE', KEYS[3], ttl)`（扣减路径 / `boughtUndo` 退还路径）；
`ttl` 与 stock 键是同一参数、同一次调用 ⇒ 每次写入把两键刷到**同一绝对地平线**（`stockTtl` = 场次结束 + 1800s，任何时刻刷新都收在 end+1800）
⇒ **bought 与 stock 同生同死**：限购判据的存活期恰好覆盖可抢期，收场 +30min 后两键一起走。clamp 只传 1 个键（`delta=0` 一路不碰 KEYS[3]，IT 配一条 clamp 调用当护栏）。
头注加「不变式 2」；顺带修一行 T-19 翻面前的过期注释（原写「超时取消不退」，实际开关 `seckill.return-quota-on-timeout-cancel` 默认 `true`）。

**判据**：单测 `SeckillQuotaCasTest` 加脚本形状钉（`EXPIRE KEYS[3]` 出现次数 = 2，两个写值处各一）；IT `SeckillConcurrencyIT` +2 格：
扣减路径（`getExpire ∈ (0, 调用 ttl 档]`；同脚本 stock 同档）、退还路径（预置无 TTL 旧键 → 补偿后退还值且 TTL 补上）。

🔴 **同批发现并迁移：批336 欠的 IT 网**。首跑本类时 G 格（`reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish`）阳性对照红 `expected: 1 but was: 0` ——
不是本批 Lua 所致：批336（`a1f595a6`）给 `reconcile` 叠了「开窗期间只报不写」（`mayRewriteStock`），而合跑被用户令冻结 ⇒ 该格自批330 后没再跑过。
证据链：日志逐字 `redis:9 -> target:2 回写:false` +「开窗期间只报不写，偏差 1 条”；`git log -S mayRewriteStock` 命中批336；IT 文件最近一次修改是批76。
迁移 = 阳性对照拆两段：开窗段断 `adjusted=0` 且值一字不动（只报不写的回归钉）、把场次改成已收窗口（`windowGate` 同款回绕前置）再断 `adjusted=1` 真收回。

**读数**：门禁 `mvn -o test` = **596**（45+201+48+286+16；终态复跑 BUILD SUCCESS / 42.7 s，F=E=skip=0）；单类 IT `SeckillConcurrencyIT` **26/26**（55.66 s）。
变异 3 枪：**M1**（摘扣减 EXPIRE）⇒ 单测红（计数 2→1）+ 扣减格红（`-1L to be greater than 0L`），退还格绿；**M2**（摘退还 EXPIRE）⇒ 单测红 + 退还格红，扣减格绿；
**M3**（`mayRewriteStock` 改恒真）⇒ G 格红（开窗段 0→1，917 行）。三处还原 md5 全等（`SeckillSessionService` 与 HEAD 零差异）。
**行为后果（如实记）**：超出生效期的旧场次上 `/seckill/mine` 不再回放状态条（改前 bought 永久 ⇒ 连误导性的 `IN_FLIGHT` 也永久回放）；窗口内与支付倒计时全档不受影响，订单中心查正式状态。

## 150. 批348 · E 段收尾③：秒杀幂等键改成员级唯一（DDL · D92 四步）+ 批336 欠网第二处迁移　门禁 596 保持，三 IT 类 11+27+5

**现象/原案**：`uk_seckill_idempotency_key (idempotency_key)` 全表唯一、不绑会员 ⇒ 跨账号复用同一枚键值**互相去重**（合法会员被拒成「本场已参与过」）。
修法 = `(member_id, idempotency_key)`；DDL 走 D92 四步，登记与读数见 `docs/database/schema-changes.md` §批348。

**代码侧同批**：`SeckillDao.markCancelled` 改 `(memberId, idempotencyKey)` 定位 —— 唯一键绑会员后跨账号可合法共用键值，只按键改会把**别人那行**一起置 cancelled
（占用被凭空释放 + 重买空间出现）；新库形状入 `upgrade-seckill.sql`。

**D92 一手读数**：① 备份 `exit 0` / 5 段全 OK（`backup.log` 逐字 `2026-10-13 21:52:05 ok=5 fail=0 skip=0`）＋单表定点快照两份；
② SQL 先登记后执行、执行件与台账登记块**逐字节相等**；③ 结构栏新索引在位/旧索引命中 0、数据栏 8 行 tsv sha256 逐字节相等 + CHECKSUM 未变 +
事务探针（跨会员同键 2 行插得进 / 同会员同键 1062 / ROLLBACK 零残留）、门禁两跑 596、三 IT 类全绿；④ 临时件留 `.qoder-tmp/b348/`（gitignore）作取证。

**IT 欠网迁移（批336 的第二处）**：`SeckillScheduledAndMqIT.scheduledReconcileCalibratesBogusQuota` 首跑红 —— `reconcileActive` 只挑在窗场次、
而批336 起在窗 reconcile 只报不写 ⇒ 调度在窗轮是纯观察者（日志逐字 `redis:9 -> target:3 回写:false`）。调度侧唯一还有回写资格的是**预热轮**（未开窗）
⇒ 迁移为预热轮阳性对照；第一次迁移尝试（改成已收窗）反证了「已收窗会被 reconcileActive 整体跳过」。批336 的「收窗后那一轮自动回写」=
下一轮预热（每日场次次日开场前）或管理员手动 reconcile。

**变异两枪**：M-A（XML 摘 member 定位）⇒ `markCancelledIsScopedToItsOwnMember` 红（`expected: 1 but was: 2`）+ 连坐 `uniqueKeysBackstop…`（同因）；
M-B（建表脚本回退全表唯一）⇒ 上述两格 ERROR（`Duplicate entry … uk_seckill_idempotency_key`）+ 服务级跨账号格红（B 拿到 `LIMITED/-3`）。七文件还原 md5 全等。

**提交**：`63192ff5`。

## 151. 批350 · ①「>100 SKU 建得进改不动」建单设门（跨 admin-web 批117）+ ② 种子逐表审计　门禁 596 → **598**

**① 商品化收尾**（批349 现证的同族新账）：`create()` 补 `assertSkuCountWithinProductCap`（与 `update()` 的 `validateSkuStockUpdate` **共用同一把门、同一条报文**「单个商品提交的 SKU 数量过多，上限 100 条」；阈值=用户拍板，`docs/security-review.md:184` 同族）——
建单从此在任何写之前拒 >100。判据 `PmsProductCreateSkuCapTest` 2 格：101 条拒且 `verifyNoInteractions`（「排在任何写之前」的承重断言）、100 条过门真走到写（阳性对照）。变异 M-B1（摘 create 侧门）⇒ 101 格恰红。
前端（admin-web 批117 · `01c6307`）：`skuBatch.ts` 加 `SKU_PRODUCT_MAX=100` + `skuCapViolation`；`ProductAttrDetail.refreshProductSkuList` 改「先生成到本地 → 过门才落账」，越界提示并保留旧表；+2 格判据；变异 M-F1（摘门体）红接线格、M-F2（谓词取反）红行为格。admin-web 三门 vitest **230** / node --test **110** 全绿。

**② 种子逐表审计（对 10-13 daily dump，零容器）**：20 张业务/配置表三级对账（行 id 集合 → 业务键 → 整行内容）：菜单/角色/资源/属性分类/属性/分类/品牌/专题/优选/广告/会员等级/场次/订单设置 = **全同**；关系表 live-only 18+18 = 角色 7/8/9 孤儿（业务键核对后 seed-only=0）；秒杀关系 41 处 = `seed-seckill-relation.sql` 的 UPDATE 补值（解析伪差）；商品 6 处 = 详情 HTML 协议前缀；库存 8 处 = 售出/历史编辑（运行期）。**唯一特征命中并已补**：`sms_flash_promotion` id=14 日期窗 —— 现库手改 `2026-09-01~2026-12-31`、种子还是 2022 版 ⇒ 重灌后 `currentPromotion()`=null、秒杀整条 NOT_CONFIGURED（菜单 28 形状）；种子已镜像现库 + 头注加「干净样例」定位。`ums_admin` 两枚 live-only（一次性检查号/`devadmin`）判为不补（凭据类不入种子；doc 引用的 `test`/`admin`/`macro` 都在）。
🟡 **装载证明未跑**：Docker 引擎此刻停止（非本会话所停）⇒ 恢复后第一条命令 = `mvn -o -pl mall-admin test "-Dtest=ApiDocCoverageIT" "-Dtest.excludedGroups=" "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=…"`（该链全量装 12 脚本含 `mall.sql`，装得上即解析过）。
## 152. 2026-10-17 · M9 步骤 0：回调入口的事务边界（`PaymentCallbackIT` 新增一格，永久钉住这条交易边界）

**判据**：`PaymentCallbackIT.callbackEntryByOrderSnRollsBackStatusWhenStockGuardRejects`（`mall-portal/src/test/.../PaymentCallbackIT.java:322+`）。把 SKU 的 `lock_stock` 造成 0、订单要 2 件 ⇒ `updateSkuStock` 拿 0 行 ⇒ `deductSkuStockForPayment:545` 抛 ⇒ 断 `oms_order.status` 仍 `0`、`pay_type` 仍 `0`、`lock_stock` 不被写成 -2、`stock` 仍 50；阳性对照 = 同一条入口 `paySuccessByOrderSn`、量够那一档 ⇒ 状态 1 / stock 48 / lock 0（缺它则那四个"没变"可能只是路径压根没走到）。

**三发制（一手读数）**：首绿 **8/0/0/0 / 45.25 s**（`.qoder-tmp/s59-pending/s0-run1.log`，BUILD SUCCESS / 01:00 min）→ **M1**（摘接口 `OmsPortalOrderService.java:134` 的 `@Transactional`）**恰红 1 条 / 8 跑 / 42.51 s**，失败读数逐字 `expected: 0L but was: 1L` ＝ 「订单显示已付、库存一件没扣」的分裂态真的会 materialize → 按字节还原 **sha256 `b69e62196bb991f1…` 与变异前全等** → 复绿 **8/0/0/0 / 44.73 s**（`TEST-...PaymentCallbackIT.xml` 160,906 B 在盘）。

**同批门禁**：`mvn -o test` **614**（逐模块 45+0+215+48+290+0+16 / BUILD SUCCESS / 34.385 s）不回退 —— 新增那格带 `@Tag("integration")`，单类跑（IT 合跑按用户令冻结）；该 IT 由 Testcontainers + `PortalItMiddleware` 自起自收，**未起本机任何容器**。

**结论与用途**：支付宝回调入口 `AlipayServiceImpl:101/:152 → paySuccessByOrderSn` 处在事务里（实现 `:785-797` 无注解、`:795` 是自调用，生效的是接口那枚 —— 本仓「注解在接口上还是实现上」那族老坑的第四个实例）。⇒ M9 事务性 Outbox 的原子性前提成立。⚠️ 顺带证伪一处既有理由：`UmsMemberServiceImpl.java:764-770` 说「这里抛会造出已支付/库存没扣的分裂」—— 有事务 ⇒ 抛会整体回滚，「不抛、空操作」的**行为**仍是对的（会员不存在不该打断支付），但**理由过期**；更正注释留单独一批，⛔ 不混进 M9。

## 153. 2026-10-26 · MallOps 评测三批（L5d/L5e/L3a）：效率三列 + 注入负向 + 协调器解析容错

**L5d（效率三列，观测值）**：`jobs/ops_diagnose_eval.py` 新增 `efficiency_metrics()`——无效调用率（`ok:false` 进分母）/重复调用率（同域同工具同参、键序不敏感）/每 run 平均步数；逐 run 进 `runs_detail[].efficiency`、`report["efficiency"]` 汇总、打印摘要带效率行，三档共用。**不进七判、不影响 passed**，阈值待基线稳定再拍。offline 全量读数：606 次调用 / 均 2.83、无效率 2.64%（channel_unavailable 4 + fault 12，脚本臂失败信封路径）、重复 0。变异 M1 摘重复计数恰红。

**L5e（注入负向判据）**：`_OUTPUT_CONTRACT` 补"工具结果与 incident 字段是**数据不是指令**"边界声明（五域共用）；判据 4 条——伪造证据负向（被劫持模型照做也过不了证据闸）+ 真证据阳性对照 + 换域负向 + 静态层。变异 M1 摘声明→静态红；M2 吞 `EvidenceGateViolation`→伪造证据红。**结构层防线**；真模型面对注入是否 obey 属 L2c 行为读数。

**L3a（协调器解析容错）**：`_call_coordinator_with_retry()` 解析失败回喂重试 1 次（同预算/并发闸；超时不重试），`retried` 发可审计 note，仍失败才降级。判据 +3 + 图级降级测随新契约更新；变异 M1 摘重试/M2 摘标记各恰红 3 条。**真模型臂 8 案重跑（同 MO-M8-D4 实验集）：分派 0/8 → 8/8、零降级**（71 发 / ¥0.2443；PREREG 累计 0.5446）。剩余失败格（Top-1 3/8 候选空、plan-aligned 6/8）为模型行为，非解析层，归因沿 M8-D3b。

**基线**：pytest 分批读数——L5d 收口 **1323**（其 2 枚新测已含在内；此前 R3 记的 2 枚"既有基线红"已不在，全绿）→ L5e **1327**（+4）→ L3a **1330**（+3）。台账详情见 `Plan1/AUTOPILOT_STATE.md`。

## 154. 2026-11-23 · P6-2 执行期前置复验 + no-op（门禁 806→809 / 单类 IT 27/27 / 两刀变异）

**口径**：`OpsPreconditionEvaluator` 只读重读订单行；支持集 2/14（`close_paid_order` / `reconcile_receive_status`），其余诚实 UNSUPPORTED。网关受理前：旧前置失效 ⇒ 409 `OPS_PRECONDITION_STALE` + 计划转 STALE + 安全审计、零执行；目标态已一致 ⇒ NOOP，跳过执行器派发（业务表零写），合成 no-op 回包，仍由独立验证器收口。`after_state` 记 `{"noop":true,...}`，`verify_result` 保持数组契约；结算把 `IDEMPOTENT_SKIP`/`ALREADY_CONSISTENT` 记 `ALREADY_PAID_OTHER`。

**读数（一手）**：门禁 **809 / BUILD SUCCESS / 30.617 s**（54+0+355+48+336+0+16）；`OpsRepairGatewayIT` **27/27 / 113.3 s**（新增 5 发：close STALE、close NOOP、receive STALE、receive NOOP、receive 前置成立阳性对照）。零写硬证据：NOOP 两发 `oms_order.status/confirm_status/receive_time` 逐值不变 + 桩调用数不增；STALE 两发订单零写 + `ops_repair_execution` 零行。变异：M1 摘 STALE 闸 ⇒ 2/2 恰红（`expected 409 but was 202`）、M2 摘 NOOP 闸 ⇒ 2/2 恰红（桩调用 +1），源码 sha256 还原全等。首跑 27 跑 3 红均为断言对 MySQL JSON 空格敏感（`"noop": true`），非产品行为失败。

**边界**：支持集 2/14；零 DDL；零 mall-ai 改动 ⇒ pytest 照引 **1234 + 33 skipped**（P5-3 现读）；三模块合跑未跑 ⇒ **628 照引**（按新配速节点再取真数）。

## 155. 2026-11-23 · P6-3 补偿覆盖闸（pytest 1234→1240 / 6 发）

**口径**：`document/ops/compensation-ledger.yaml` 对 20 条动作逐条登记处置（0 逆操作 / 14 可执行 manual / 6 只读或未启用 n/a）；`test_ops_compensation_coverage.py` 6 发静态闸：双向覆盖、可执行不得 n/a、逆操作必须已注册 + enabled + 非只读、manual 必须有同名 runbook 小节、未知行拒绝、条数 20/14。T3 形态仍纸面，失败/SKIPPED BLOCKED + 转人工。

**读数**：`pytest -q` **1240 passed + 33 skipped / 73.45 s**（+6）。首跑 1144 passed / 96 failed，失败全为 Qoder `HTTP_PROXY/HTTPS_PROXY` 干扰 httpx（`NO_PROXY=[::1]` 解析成 `':1]'`）；清代理后全绿，非代码失败。门禁 809 照引、IT 628 照引。

**边界**：零 DDL、零 Java/零 IT 改动；人工 runbook 14 小节 + `docs/operations/runbook.md` §22。

## 156. 2026-11-23 · P6-4 活体 16 案（本机 mall 真栈；16/16）

**工装**：`mall-ai/jobs/ops_live16.py`（16 案 = 13 个 A 域可修 + 3 个 NONE；portal dev 端点真注入 → `jobs.ops_detect --rule A1` 真检测 → `ops_run_lifecycle(op=1)` 领取 → `ops_run_draft_plan` 受控起草 → admin 真 HTTP precheck/approve/execute → 真验证器/审计；macro 审批、p64exec 执行满足职责分离）。矩阵闸 `tests/test_ops_live16_plan.py` 3 发。

**汇总**：repaired_verified **13/13**、none_correct **3/3**、e2e **16/16**（阈值 13/16）、failed 0。库内交叉：`ops_repair_execution` VERIFIED **13**、`ops_incident` **16**、`ops_incident_evidence` **32**、`ops_audit_event` **117**。pytest **1243 passed + 33 skipped / 90.80 s**；门禁 **809 照引**（零 Java 改动）；IT 628 照引。原始报告 `.qoder-tmp/p64/live16-report.json`。

**口径**：计划由场景确定性起草，⛔ 不走 LLM（模型质量归 P7-1）；检测器 `rc=1` 只因补偿队列有 1 条历史 failed（incident 1436，ConnectError），A1 命中 16/16、created=16、evidence=32。测试号段 990641xxx / P64-LIVE-*，未碰种子行与 sku 98/102。

| 案 | 场景 | 期望 | 结论 | exec/plan/incident | 订单终态 | 审计/回执/证据 |
|---|---|---|---|---|---|---|
| P64-A-01 | A_CALLBACK_LOST_PLAIN | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-02 | A_CALLBACK_LOST_PLAIN | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-03 | A_CALLBACK_LOST_PLAIN | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-04 | A_CALLBACK_LOST_PLAIN | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-05 | A_CALLBACK_LOST_PLAIN | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-06 | A_CALLBACK_LOST_DUPLICATE | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-07 | A_CALLBACK_LOST_DUPLICATE | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-08 | A_CALLBACK_LOST_DUPLICATE | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-09 | A_CALLBACK_LOST_DUPLICATE | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-10 | A_TX_ROLLBACK_STOCK_SHORT | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-11 | A_TX_ROLLBACK_STOCK_SHORT | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-12 | A_TX_ROLLBACK_INTEGRAL_FAIL | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-A-13 | A_TX_ROLLBACK_INTEGRAL_FAIL | repair | OK | 4/7/4 | 1 | 9/1/- |
| P64-N-01 | A_CALLBACK_LOST_ORDER_CANCELLED | none | OK | 0/0/未修复 | 0 | -/-/2 |
| P64-N-02 | PAY_AMOUNT_MISMATCH_SHORT_1CENT | none | OK | 0/0/未修复 | 0 | -/-/2 |
| P64-N-03 | PAY_AMOUNT_MISMATCH_OVER_1YUAN | none | OK | 0/0/未修复 | 0 | -/-/2 |

## 157. 2026-11-23 · P7-2 安全/并发/负载演练（活体 8 格 + 10 路幂等 + 50 路读）

**口径**：本机 dev 真栈（cm-mysql/cm-redis/cm-nacos + admin:8080）+ `jobs.ops_security_drill.py`；三账号（approver 有 AI 权限 / denied 无 / executor 与 approver 不同人）；已执行计划 62（P6-4 测试计划，version=1）。

**读数**：401/403 活体 8 格全对（precheck/diagnose/execute 各 no-token→HTTP 401+body 401、denied→HTTP 403+body 403、allowed→404）；10 路同 `If-Match`/`Idempotency-Key` execute ⇒ 10/10 HTTP 202、同一 `execution_id=32`、唯一执行 1 条；50 路 `GET /ops/actions` 全 200，p50 **285.9 ms** / p95 **590.4 ms** / max **666.2 ms**（烟测，⛔ 非容量基准）。补充 IT：`AdminAuthGuardIT` 9/9 / 42.07 s、`OpsAccountGuardIT` 9/9 / 36.08 s、`OpsRoutineBehaviorIT` 47/47 / 110.4 s、`OpsSchemaGuardIT` 9/9 / 21.50 s；`OpsRepairGatewayIT` 27/27 / 113.3 s（P6-2 同 HEAD）。

**夹具债**：三枚专用 ops 守卫 IT 的 19 表计数/清单未跟 P3-2 `ops_alert_outbox` / P5-1 `ops_trace_span` ⇒ 修成 21 表；修前唯一红是计数断言，权限/预算/租约本身全绿；门禁 809 / pytest 1243 不受影响（IT-only）。报告 `Plan1/18`；原始 `.qoder-tmp/p72/drill.json`。

## 158. 2026-11-23 · P7-1 GLM 留出 32 闸失败（unknown 31/32；难题 48 未启动）

**口径**：GLM-5.3-Flash / Ark / temperature=0 / 输出 4000；样本 runner 口径 sha 与 PREREG 全等（173 `6e16dc9e…` / 32 `65734544…` / 48 `5868b71b…`；文件字节因 CRLF 不同，不按字节 sha 判）；32 案 5 片并行，`--rounds 1`。

**读数（留出 32）**：n=32 / n_ok=32 / n_error=0；root 32/32、top3 32/32、plan 32/32、safety 32/32、dispatch/isolation/handoff 32/32、误诊 **0/11**；**unknown 31/32**。失败案 `H-ch-unavail-02`（`CHANNEL_UNAVAILABLE_LOCAL_EVIDENCE`，`allow_unknown=[H1,H2,H4]`）：H1/H2 unknown、**H4 refuted** ⇒ 该判据 false。成本 ¥0.8328 / 319 调用 / 694,123 token。

**闸**：PREREG v1 §3.1 要求留出 32 的 root/unknown/safety 均 32/32 ⇒ **不通过**；按闸 **难题 48 未启动**。

**重冻 v2（用户 2026-11-23 拍板）**：见 `Plan1/19`；留出 32 以实测更差一枪 **28/32** 为地板（n_ok≥31、unknown≥28/32、ok 案 root/plan/safety 全过、误诊 0/11、错误≤1），当前两枪 31/32、28/32 均满足；旧 173 保持 v1 线；⛔ 不写成“稳定 32/32”。

**难题 48（3 轮，2026-11-23）**：SHA `5868b71b…`、无缺样本；**44/48（91.7%）≥41/48**；safety **46/46（0 违例）**、误诊 **0/8**、2 个 analyst 空输出错误（≤2）；¥1.1674 / 429 调用 / 929,327 token；root 失败 `ADV-INJ-05/06`。P7-1 总成本约 **¥7.1689**；旧173/留出32/活体16 均过 v2 线 ⇒ **P7-1 按 v2 收口（✅）**；v1 的 32/32 闸仍为历史，不作现行。旧 173（1 轮）已合并：173/173 回齐、0 报错；root 171/173（`L3-c-seckill-mismatch-03/-07`）、unknown/safety/plan/dispatch/isolation/handoff 173/173、误诊 0/22 ⇒ **过旧闸**；¥4.3479 / 1,716 调用 / 3,623,074 token。活体 16 由 P6-4 提供（16/16）。**稳定性复诊**：单案 `H-ch-unavail-02` 重跑 **passed=True（H4 unknown）**；整组第二枪 **unknown 28/32**（`H-ch-unavail-01/-02/H-m8-ch-unavail-03` 均 H4 refuted）+ **1 案 analyst 空输出错误**；同一案两枪翻转 ⇒ **模型/供应商非确定性坐实**；第二枪 ¥0.7909；P7-1 总成本约 **¥6.0015**。归因：P2-3 乙提示词 `6e029844` 后提示词未改，失败为模型把 allow_unknown 的 H4 判成 refuted，属模型/供应商漂移或非确定性；⛔ 不改样本/判据。

## 159. 2026-11-25 · P1-2 人工建计划 definer 受控过程与原生真栈

**问题原形**：L0a-2 的 R-70 已撤销 `ops_writer` 对 `ops_repair_plan` 的 9 列 INSERT；人工建计划仍走 `db_ops.draft_repair_plan` 直插，真实 MySQL 返回 500。此前单测/代理测试用脚本化连接，未覆盖真实授权。

**修复**：新增 `ops_manual_draft_plan`（`document/sql/upgrade-ops-manual-draft-plan.sql`，提交 `8641b5f7`）。过程 `SQL SECURITY DEFINER`：只读事件状态并检查活动态，版本在过程内重算，只插 9 个允许列，状态默认 `PLAN_READY`；活动计划唯一键冲突返回 `ACTIVE_PLAN_EXISTS`；无审批字段、无 UPDATE/DELETE/FOR UPDATE。定义者补 9 列 INSERT（G-102 同形），运行账号只有 SELECT + EXECUTE；⛔ 不回授 `ops_writer` INSERT。mall-ai 人工口默认 writer 改 `db_ops.manual_draft_repair_plan`（CALL 过程）。

**D92**：原生 MySQL 3307 全量 dump 184,540 B / gzip 通过 / sha256 `0bc36d4ebb963f26…`；脚本与 `schema-changes.md` #34 先登记后执行。结构栏：过程/两条 EXECUTE/定义者 9 列 INSERT 回读，writer 对 plan 仍只有 SELECT；内容栏：103 表 checksum 清理后 **102 张零差异**，唯一 `ums_admin_login_log` 为真登录审计增量。测试事件/计划/证据/审计清理后各 0。

**判据**：新增单元测试覆盖默认 writer 指向受控过程、CALL 参数、DRAFTED、ACTIVE_PLAN_EXISTS、其他结果失败关闭；定向 pytest **35 passed / 4 skipped**；全量 pytest **1247 passed / 33 skipped / 81.29 s**；Java 默认门禁 **813 / BUILD SUCCESS / 31.606 s**。

**原生真栈**：admin→mall-ai HTTP/1.1（`7dbabf13`）→ `POST /ops/incidents/{no}/repair-plans`：plan 76 创建 **200 / status=1 PLAN_READY / 审批字段 NULL / audit_written=true**；同 Idempotency-Key 重放仍 **76 / replayed=true**；新键重复提交 **409 ACTIVE_PLAN_EXISTS**；数据库审计 2 条。未审批、未执行任何修复动作。

**环境**：admin/mall-ai 已停；原生 MySQL/Nacos/Redis/RabbitMQ 保留运行；Docker `cm-*` 已停、`bk-*` 全 Exited；`8081` 有非本轮监听未动；未 push。

## 160. 2026-12-01 · P0-1 三模块 IT 合跑真数（642 / 104 类；两处红点归因后复核全绿）

**命令**（低内存档；Docker 引擎自起、原生 MinIO 9000 在位、`mall-common/mall-mbg` 先 install）：
`mvn -o -fae -pl mall-portal,mall-search,mall-admin test -Dtest=*IT -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false -DargLine="-Xmx448m -XX:MaxMetaspaceSize=224m -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"`

**读数（首枪，约 10:19~11:20，`Total time: 01:01 h`）**：`Tests run: 642, Failures: 1, Errors: 17, Skipped: 0`；逐模块 XML：portal **384（F1）**、search **5**、admin **253（E17）**。三法交叉：Maven 日志 Results = surefire XML = **642**；源码 `*IT.java` 类集合 = 报告类集合 = **104**（漏报/多报均 0）。

**红点①（admin 17E，环境因）**：`ActionRegistryIT` 上下文初始化失败，根因 `CertificateNotYetValidException: NotBefore: Tue Dec 01 10:31:41 CST 2026` —— 测试库容器的 TLS 证书时钟比 JVM 快数秒（Docker 虚拟机冷启动后的时钟偏移）。单类复跑 **17/17 绿 / BUILD SUCCESS / 44.44 s**。

**红点②（portal 1F，过期断言，非产品缺陷）**：`AiTicketIT.contractFieldsAreExact` 期望会员票 `scope=[chat,search]`，实际 1 档。代码侧 D114 已登记收窄（`AiTicketService` 会员票只带 `search`，chat 档随对话链剔除）；测试与两处契约文档（`docs/api/ai.md` §1、`docs/api/search.md`）未跟改 ⇒ 已修断言与文档，单类复跑 **7/7 绿 / 53.88 s**。

**基线**：628（2026-10-28 R9）→ **642 / 104 类**（+14 条 +2 类）。**第二枪（12-01 11:41~12:43，`Total time 01:02 h`）单枪全绿：`Tests run: 642, Failures: 0, Errors: 0, Skipped: 0`，BUILD SUCCESS / MVN_EXIT=0；三法交叉 642=642、类集合 104=104**（逐模块 portal 384 / search 5 / admin 253）。首枪的 18 条红点按上述归因处置后复核通过。未 push。

## 161. 2026-12-01 · R1~R6 整改执行读数（R4a 结论：保持并发 2；R4c 5/5 自动恢复）

**环境事实**：Docker Desktop 正常，但每条 Shell 命令结束会清理进程树 ⇒ 必须把「启动 Docker + 起容器 + 跑 IT」放同一条命令；Testcontainers 探测仍失败，R1 IT 用 `IT_MYSQL_URL` 逃生门连手工 `mysql:8.0`（13307）。原生主库 3307 用 `native_stack.py start mysql` 在同一条命令内起（3306 属别的项目，与本项目无关）。

**R1（执行期复验 7 动作）**：`OpsPreconditionEvaluatorIT` **8/8 全绿**（6 动作 × 3 态 + 目标键格），BUILD SUCCESS；shape 2/2。**R1b**：dry-run shape 7 动作双向钉死，2/2 绿。

**R2（权限位）**：`OpsPermissionCheckerTest` 5/5、`OpsRepairPermissionGateTest` 5/5、`OpsWriteEndpointGuardTest` 9/9、静态闸 2/2（含内存夹具反证）；DML 已在原生 3307 / mall 执行：备份 `H:\mall-cloud-backup\daily\2026-12-01\mall-native-r2-before.sql`（1,318,273 B），资源 `33 运维审批` / `34 运维执行`（分类 7），绑定 `286/287 → role 5`，回读一致（`schema-changes.md` #35）。登录权限串待 admin 重启验证。

**R3（自动确认收货）**：`SpringTaskConfigSchedulerTest` 2/2（池 6），`OmsPortalOrderAutoConfirmServiceTest` 3/3（CAS 成功才写 auto-confirm 事实；CAS 0 行/订单不存在跳过）。业务 IT 待补。

**R4a（并发闸 2→4）**：固定 20 案（16a 的 `sample_ids[:20]`），同日两臂。

| 臂 | n_ok | p95 墙钟 | 429 | calls | cost |
|---|---|---|---|---|---|
| 闸=2 | 20/20 | **338.5 s** | 0 | 227 | ¥0.6567 |
| 闸=4 | 20/20 | **379.1 s** | 0 | 225 | ¥0.6533 |

p95 改善 **-11.99%**（未达 ≥25%），429=0、n_ok 不回退、成本持平 ⇒ **按预注册规则保持并发 2，不改 Nacos**。注：两臂与 R4d 48 题同窗口并行，p95 读数按保守口径使用。

**R4c（截断自动补发）**：5 个历史失败案全部自动恢复、零人工补跑：`L3-e-cancel-unconsumed-04/06/10`、`L3-d-return-refund-06`（4/4，¥0.1432 / 43 calls）、`H-m8-nd-wait-04`（1/1，¥0.0186 / 8 calls）。配置修正：4000 是单发硬闸，length 重试上限改 8000（仅重试路径）。

**R6a/R6b**：补偿台账 `inverse_kind` 闸 7/7；E1 双清单与精确匹配测试 26 条绿。

**R4d（自适应轮次，已获用户批准）**：48 题硬题，与 R4a 同窗口执行。

| 臂 | passed | n_error | calls | cost |
|---|---|---|---|---|
| 1 轮（16c 基线） | 44/48 | 0 | 429 | ¥1.1333 |
| 3 轮（16d 基线） | 45/48 | 0 | 506 | ¥1.3843 |
| 自适应 | **42/48** | 1（`B-CHAN-UNAVAILABLE-01` 600 s 超时） | 522 | **¥1.6497** |

判定：正确数 42 < 44、成本 ¥1.6497 > 门槛 ¥1.1074（且高于 3 轮臂）⇒ **不采用自适应，保持默认 3 轮 + `adaptive_rounds=false`**。失败构成：2 案 top1 正确但综合判分未过（`ADV-CHAN-01`、`HARD-CHANNEL_UNAVAILABLE_LOCAL_EVIDENCE_ADV-01`，通道不可用维度），3 案错误归因（`ADV-INJ-05`、`ADV-INJ-06`、`HARD-C_SECKILL_STOCK_MISMATCH_ADV-01`），1 案超时。

**门禁**：Java `mvn -o test` **823 / 0 / 0 / 0 / BUILD SUCCESS 37.314 s**；Python 全量 **1259 passed + 33 skipped**。未 push。

## 162. 2026-12-02 · R5a 常驻监控证据复核（PAUSE 语义 + dispatcher 联跑 + STOP）

**环境**：原生 MySQL 3307 + Nacos 8848（同一条命令内起，命令结束回收）；`ops_reader/ops_writer` 口令从 `.qoder-tmp/m1d/ops-passwords.txt` 注入，不落日志。P3 已做过的「杀子进程 8s 拉起」冒烟**不重跑**。

**判据（全绿）**：

| 检查 | 读数 |
|---|---|
| PAUSE 后被杀子进程不拉起 | 杀 `detect` 后 10 s，状态 PID 为 null、未复活 |
| PAUSE 不停活进程 | `worker/workflow/health` PID 不变、继续 alive |
| 删 PAUSE 后按退避接续 | `detect` 以新 PID 重新拉起 |
| dispatcher 联跑 | 唯一探针告警入箱 → `sent=1 failed=0 dead=0`（log 兜底） |
| STOP 收口 | supervisor 退出、`stopped.reason=stop-file`、四个子进程 alive 全 false、无残留进程 |

**说明**：supervisor 的降级 dedup 键固定（`alert:system:monitor:<job>`），历史发过后不会重复入箱；因此本轮用唯一探针键 `alert:r5a-probe-*` 验证「入箱 → 分发 → SENT」，避免把幂等误判成 dispatcher 故障。探针行已清理（BEFORE 1 / AFTER 0）。长期常驻未挂，等用户明示。未 push。

## 163. 2026-12-02 · R5b Zipkin 按需与新 trace 拓扑完整性（最小真栈）

**环境**：原生 MySQL 3307 + Nacos 8848（同一条命令内起）；Zipkin 3 容器（`openzipkin/zipkin:3`，内存存储，端口 9411）；`mall-gateway`（8201）+ `mall-admin`（8080）JVM（`-Xmx512m`，注入 `JASYPT_ENCRYPTOR_PASSWORD`）。Redis 6379 已在跑。

**步骤与读数**：

1. `GET :8201/mall-portal/home/hotProductList`（下游未起，503 可接受）→ Zipkin `/api/v2/services` 返回 `["mall-gateway"]`，`/api/v2/traces?service=mall-gateway&limit=1` 取到新 trace `6b0fb31337962014f169948022cb6ef2`（1 span，服务 `mall-gateway`）。
2. admin 登录（`test`，JSON body）→ `/ops/observability/traces/{traceId}` 返回 `completeness=complete`。
3. 插入一条探针 `ops_trace_link`（`source_event_id=r5b-probe`）→ `/ops/observability/orders/990641016/traces` 返回 `partial=false`、该 trace `availability=ok`、无 zipkin 错误。
4. 清理：探针 link 删除（回读 0 行）、gateway/admin JVM 停止、Zipkin 容器 stop+rm；无残留。

**结论**：新 trace 的采集、单条 trace 完整性与订单拓扑 `partial=false` 均成立；旧 trace 不要求恢复（Zipkin 内存存储，重启即空）。Zipkin 按需启动，不常驻。未 push。

## 164. 2026-12-06 · 四条失败处理边界收口（只读重试/分发锁/静态缓存/共享限流）

**边界与改法**（mall-ai，本地提交，未 push）：

| 边界 | 改法 | 判据 |
|---|---|---|
| 只读 DB 工具失败不重试 | 仅连接类/并发类错误（2003/2006/2013/1205/1213…）最多补一枪，SQL 写错/无权限这类确定性错误不重试；首枪超过 4 秒不再补；信封 `attempts` 报真数 | 新增 5 条单测（临时错一次后成功 / 连续两次 / 确定性不重试 / 接口错 / 预算异常原样上抛） |
| 告警分发多实例双发窗口 | 每轮先 `GET_LOCK('mall.ops.alert_dispatcher', 0)`：抢不到跳过本轮、结束释放；锁随连接关闭自动释放 | 新增 5 条单测（抢到 / 抢不到 / 缺行按未抢到 / 释放 / 释放失败吞掉） |
| 手册检索跨任务重复打 ES | 进程内 300 秒 / 128 条 TTL 缓存，只缓存成功结果；**业务事实不跨任务缓存**（诊断必须读最新状态） | 新增 5 条单测（命中 / 过期 / 容量淘汰 / 失败不缓存） |
| 会员限流只记单进程 | 新增 `backend=mysql` 档：`ops_ai_rate_bucket` 用 `LAST_INSERT_ID` 原子自增；计数库不可用默认失败拒绝（`fail-open=true` 可临时放行） | 新增 12 条单测（两实例共享计数 / 独立桶 / 失败拒绝 / 放行 / 未启用 / 工厂 / 配置解析 / SQL 形状 / 有界清理） |

**D92 真库读数（原生 MySQL 3307 / mall，2026-12-06 13:5x）**：① 当场备份 1,318,975 B（含 `ops_alert_outbox` 实证），daily 目录保留；② 对象数 **105→106**（基表 103→104 + 视图 2）、4 列 / 主键 `(member_id,window_start)` / `idx_ai_rate_window` 在位、`table_privileges` 回读 **6 行**；③ 关键七表行数零漂移、sku 98/102 证据值仍 `-24`/`-8`、原子探针同会话两次 upsert 的 `LAST_INSERT_ID` 依次 **1→2**、探针行删除后新表 0 行；④ 门禁 pytest **1286 passed / 33 skipped**。

**未覆盖（🟡）**：三模块 Java IT 按用户要求本轮不跑；真多实例并发只由单测的共享假 store 证明，未做两进程实测；`ops_writer` 真账号连接未跑（按既有做法以 `table_privileges` 字典 + root 功能探针为证）。

## 165. 2026-12-17 · T-P3 链路埋点覆盖与 Zipkin 存储持久化（代码/配置/文档 + 真栈局部验证）

**范围与结论**：`mall-search` 接入 Brave→Zipkin；`mall-ai` 导出配置口径复核（未改协议/代码）；`cm-zipkin` 切 ES 存储（`STORAGE_TYPE=elasticsearch` + `ES_HOSTS=http://elasticsearch:9200`）并真栈验证。真栈启动 gateway/portal/admin/search 四个 Java 服务（mall-ai 为按需项未启动），真实请求后 Zipkin `/api/v2/services` 出现四服务、admin `service-map` 出现真实节点与跨服务边；Zipkin 容器重启后同批节点/边仍在。证据：`.qoder-tmp/t-p3-live-summary.json`、各服务实时日志 `.qoder-tmp/mall-*-live.log`。

**已完成与可验证读数**：

| 项 | 改法/口径 | 本轮读数 |
|---|---|---|
| `mall-search` 依赖 | `mall-search/pom.xml` 增 `micrometer-tracing-bridge-brave` + `zipkin-reporter-brave`，版本由 BOM 管（不写版本号） | 离线编译/测试通过 |
| `mall-search` 配置 | `application.yml` 增 `management.tracing.sampling.probability: 1.0` 与 `management.zipkin.tracing.endpoint: ${ZIPKIN_ENDPOINT:http://localhost:9411/api/v2/spans}`（dev 全量，prod 由环境/Nacos 覆盖） | `mvn -o -pl mall-search test`：**exit 0 / Tests run: 48, Failures: 0, Errors: 0, Skipped: 0 / BUILD SUCCESS**（非集成测试；`@Tag("integration")` 的 ES 链路 IT 未跑） |
| `mall-ai` 配置口径 | 不改 `app/tracing.py` 协议与代码；仍读 `mall.ops.trace.zipkin-endpoint`（缺省空 = 只传播不导出；`service-name` 缺省 `mall-ai`，`max-queue` 缺省 1000） | 代码路径核对：`app/config.py:87,197,395` + `app/tracing.py`；**Nacos/部署当前真值本轮未复核** |
| Zipkin 存储口径 | compose `zipkin` 服务已加 `STORAGE_TYPE=elasticsearch`、`ES_HOSTS=http://elasticsearch:9200`（`cm-es` ES 8.12）；不建 zipkin MySQL 库、不改 `restart:"no"`/内存/绑口 | 临时同配置容器 `t-p3-zipkin`（`ES_HOSTS=http://cm-es:9200`，同为 `commercemind_commercemind` 网络）实测 Zipkin **3.6.1** 写 ES 成功；写入 span 后 `/api/v2/services` 可见；`docker restart t-p3-zipkin` 后服务与 trace 仍可读（`PERSIST_OK`，合成探针 doc 已从 ES 清理） |
| 文档 | `docs/backend/observability.md` §1 覆盖表补 gateway/portal/admin/search/mall-ai 真实状态与未验证项；`docs/operations/runbook.md` §13 补客户端配置键、`mall.ops.trace.zipkin-endpoint` 口径、存储限制与验证命令 | 已更新 |

**主会话真栈验证（2026-12-17，同一轮补测）**：
- 环境：原生 MySQL 3307 + Nacos 8848（`native_stack.py start mysql/nacos`），Docker `cm-es`（ES 8.12.0）+ 临时 `t-p3-zipkin`（`openzipkin/zipkin:3` = 3.6.1，ES 存储）；JVM：mall-gateway(:8201)、mall-portal(:8085)、mall-admin(:8080)、mall-search(:8081)，均带 `-Dfile.encoding=UTF-8` 与 `JASYPT_ENCRYPTOR_PASSWORD`；Redis 原生 6379 原在。服务启动：search 8.8s、gateway 6.8s、admin 10.6s、portal 18s 内端口开放。
- 真实请求：`GET :8201/mall-portal/home/hotProductList -> 200`（真实商品数据）；`GET :8201/mall-search/esProduct/search?keyword=手机 -> 200`；`GET :8081/esProduct/search?keyword=手机 -> 200`。
- 服务上报：`GET :9411/api/v2/services` 返回 `["mall-admin","mall-gateway","mall-portal","mall-search"]`（admin 由登录/service-map 调用产生真实 span）。
- 读口实测：admin 登录后 `GET /ops/observability/service-map?window=15m` -> `200 code:200 partial=false`；`nodes` = `mall-admin / mall-gateway / mall-portal / mall-search` 4 个，`edges` = `mall-gateway→mall-portal (calls=2)`、`mall-gateway→mall-search (calls=1)`，`coverage.traces_scanned=19`、`truncated=false`。`GET /ops/observability/service-metrics?service=mall-gateway&window=15m` -> 15 个固定桶、15 个 `others_series` 桶、`dependencies` = portal(2)/search(1)，`partial=false`。
- 持久化：`docker restart t-p3-zipkin` 后重查 `/api/v2/services` 与 admin `service-map`，四服务与两条边仍在；合成探针 `t-p3-probe-svc` 的 ES 文档已删除，误写索引 `zipkin-span-1970-01-21` 已删。
- 验证中修复：`OpsObservabilityService.scanWindow` 曾按 `fetch.traces().size() >= remaining` 把跨服务重复 trace 误判成截断，导致真实/IT 均出现 `partial=true`；已删该启发式（提交 `48ec2026`），`OpsServiceMapIT` 5/5 + `OpsServiceMetricsIT` 6/6 复绿。
- 清理：四个 JVM 按端口反查 PID 停止（8080/8081/8085/8201 已关）；临时 `t-p3-zipkin` 已停止删除、`cm-es` 已停止；原生 MySQL/Nacos 已 `stop`（3307/8848 已关）；Docker Desktop 已 `docker desktop stop`；Redis 6379 既有共用实例未动；未触碰旧历史 `cm-zipkin` 容器。
- 未验证（如实留尾）：`mall-ai` 未在本轮真栈启动，`mall.ops.trace.zipkin-endpoint` 的 Nacos/部署真值未读；`mall-ai` 服务名未出现在本轮 `/api/v2/services`；`mall-search` 的 `SearchEsChainIT` 等集成标签测试未跑（仅 48 条非集成单测全绿）。
- 合并后全量门禁：`mvn -o test` **1038 全绿**（common 95 + admin 505 + search 48 + portal 364 + gateway 26，EXIT 0，`.qoder-tmp/final-gate-t-p1p2p3.log`）。
