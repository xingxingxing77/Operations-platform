# 2026-09-20 阶段六 T0 容器冒烟门禁（队列 Q5 第一步）

时区 +08:00。会话窗口 19:5x–20:1x（`date` 实测收尾 20:18:15）。同一会话此前已完成 Q3b（`6055c3b`）、Q4（`mall-app-web e1e4b42`/`e8d0838` + 本仓 `1eb1108`/`e06a20c`/`d7e9276`）。
依据：`plan/implementation-plan-stages-1-6-v2.md` §3.6（C1/C1.3/C5/C6）与 `plan/automation-queue.md` 的 Q5 项「顺序不许改」。

---

## 1. 先做最高风险项：5.7 dump 能否灌进 MySQL 8.0（已实测）

**现象**：Q5 的可行性挂在这一条上 —— `document/sql/mall.sql` 是 Navicat 从 **MySQL 5.7.19** 导出的（文件头 `Source Server Version : 50719`），而跑测试的容器是 8.0。导不进去就得改成「dump 现库」或手写最小 schema，是另一套工作量。

**排查过程**：动手前先看了脚本会不会伤到现库。

```
grep -inE "^DELIMITER|CREATE TRIGGER|CREATE PROCEDURE" document/sql/mall.sql   # 0 命中
grep -inE "^(USE|CREATE DATABASE|DROP DATABASE)" document/sql/mall.sql         # 0 命中
grep -n "^DROP TABLE IF EXISTS" document/sql/mall.sql | head -1                # 有：每张表都带
```

🔴 **关键判断**：没有 `USE`/`CREATE DATABASE` 意味着可以灌进任意库；但**每张表都有 `DROP TABLE IF EXISTS`** → 一旦跑在共享的 `mall` 库上，秒杀场次、订单、`ums_menu` 全会被清空。所以**绝不碰现库**，另建独立 scratch 库验证：

```
docker exec mall-mysql mysql -uroot -p1234 -e "create database if not exists mall_t0 character set utf8mb4"
docker exec -i mall-mysql mysql -uroot -p1234 --default-character-set=utf8mb4 mall_t0 < document/sql/mall.sql
→ exit 0，无任何报错
表数：mall_t0 = 76，现库 mall = 78，MySQL 版本 8.0.46
```

差 2 张表 → 逐名 diff 得出差的是 `oms_seckill_purchase` 与 `oms_seckill_stock_audit`，即本计划三份 upgrade 新增的秒杀表。把 `mall.sql` + `upgrade-seckill.sql` + `upgrade-comment.sql` + `upgrade-payment.sql` 依次灌进 `mall_t0` → **78 张，与现库精确对齐**。

**根因**：无（这是可行性验证，不是缺陷）。

**解决方案**：测试夹具**直接执行仓库里的四份 SQL**，不复制副本进 `src/test/resources`（避免 411KB 的 dump 在仓库里出现两份、且避免两份之间漂移）。

**解决后效果**：`ContainerSmokeIT.repositorySchemaLoadsIntoMysql8` 在 `mysql:8.0` 容器里跑通这条链，断言表数 `== 78` 且六张关键表存在（`pms_sku_stock`/`oms_order`/`sms_flash_promotion_session`/`sms_flash_promotion_product_relation`/`oms_seckill_purchase`/`oms_seckill_stock_audit`）。**T0 的 DB 路径判定为可行，Q5 不转 blocked。**

---

## 2. 构件与镜像：我一度查错了本地仓库目录（已纠正）

**现象**：先按 `~/.m2/repository` 判断「`org.testcontainers:rabbitmq` 与 `spring-boot-testcontainers` 缺失」，与计划 §3.6 C1 的结论一致，于是准备走「联网补构件」。

**排查过程**：

```
mvn help:evaluate -Dexpression=settings.localRepository -q -DforceStdout
→ E:\apache-maven-3.9.9\repo        # 真正的本地仓库
ls E:/apache-maven-3.9.9/repo/org/testcontainers/
→ database-commons  jdbc  junit-jupiter  mysql  rabbitmq  testcontainers  testcontainers-bom
ls E:/apache-maven-3.9.9/repo/org/springframework/boot/spring-boot-testcontainers/
→ 3.5.14
docker images | grep -E "^(mysql:8.0|redis:7|rabbitmq:3.9.11-management|testcontainers/ryuk)"
→ 四个短名镜像全在本地
```

**根因**：`~/.m2/repository` 是历史残留目录，本机 Maven 的 `localRepository` 指向 `E:\apache-maven-3.9.9\repo`。**判断「构件是否离线可得」之前必须先取 `settings.localRepository`，不能假设默认路径。**

**解决方案**：构件与镜像都无需联网。另外发现 `spring-boot-starter-parent:3.5.14` 的 BOM 已把 testcontainers 统一管到 **1.21.4** → `mall-portal/pom.xml` 新增的三个 test 依赖**不写版本号**。

**解决后效果**：`mvn -o ... test`（全程 offline）能解析并运行，不需要一次联网补齐。

**顺带纠正计划里两条过期陈述**：§3.6 C1 表里「两者缺失（`E:\apache-maven-3.9.9\repo` 下无目录）」与 §附录「`ls .../spring-boot-testcontainers | grep -c` = 0 需 dependency:get 补齐」—— 现在目录都在（`rabbitmq` 是我这轮 `mvn dependency:get` 拉的，`spring-boot-testcontainers:3.5.14` 也在）。

---

## 3. 选路径：统一用 `@DynamicPropertySource`，不混用 `@ServiceConnection`

**现象**：计划推荐「路径 1 = `spring-boot-testcontainers` + `@ServiceConnection`」，但 Redis 在 Testcontainers 里**没有官方 `RedisContainer`**（本地也只有 `mysql`/`rabbitmq`/`jdbc`/`junit-jupiter` 模块），`GenericContainer("redis:7")` 配不上 `@ServiceConnection` → 走路径 1 就必然要给 Redis 单独写 `@DynamicPropertySource`，**两条写法混用**，而计划明令不许混。

**根因**：路径 1 的前提（三种中间件都有对应容器类型）在本仓不成立。

**解决方案**：整层统一走**路径 2**——`@DynamicPropertySource` 注入 mysql/redis/rabbit 三者，`spring-boot-testcontainers` 干脆**不引入 pom**（少一个依赖面）。计划里「不想联网则走免依赖路径」的措辞需要修正：选它的理由是**一致性**，不是离线。

**解决后效果**：T0 只依赖 `org.testcontainers:{junit-jupiter,mysql,rabbitmq}` 三个 test scope 构件 + 本地镜像，全程 offline 跑通。

---

## 4. T0 冒烟本身：四条判据全绿（已实测）

**现象/过程**：`ContainerSmokeIT` 刻意**不起 Spring 上下文**，只回答「容器/镜像/夹具这一层行不行」。理由：portal 有三个 `@Scheduled` 扫描任务（`SeckillPreheatTask` 的 preheat/cancel-sweep/reconcile、`OrderTimeOutCancelTask`），空库启动会刷一堆噪声，把两类失败混在一起就分不清是容器问题还是装配问题。

```
mvn -o -pl mall-portal -am -Dtest=ContainerSmokeIT -Dtest.excludedGroups= \
    -Dsurefire.failIfNoSpecifiedTests=false test
→ Tests run: 4, Failures: 0, Errors: 0, Skipped: 0  Time elapsed: 32.26 s   BUILD SUCCESS
```

| 判据 | 实现 | 结果 |
|------|------|------|
| MySQL 真实往返 | `SELECT 1`；`SELECT VERSION()` 以 `8.` 开头 | 绿 |
| Redis 真实往返 | Lettuce `PING` | `PONG`，绿 |
| RabbitMQ 真实往返 | 建连接 → `queueDeclare` → `queueDeclarePassive` 回读队列名 | 绿 |
| 仓库 SQL 灌进 8.0 | 见 §1 | 78 张表，绿 |

**回收判据**：`docker ps -a --format '{{.Names}}' | grep -ciE "ryuk|testcontainers"` → **0**（ryuk 正常回收，不需要 `ryuk.disabled` 逃生门）。同时 `docker ps` 确认 6 个业务容器一个没动。

**默认门禁未受影响**：`mvn -o test`（20:18 实测）仍是 **20 条**（mall-search 4 + mall-portal 16）全绿，新用例被 `@Tag("integration")` 正确挡住。

---

## 5. 非代码问题与本轮自纠

**不是代码问题（命令/参数造成的假失败）**：

1. `-am` 会带上 mall-common/mall-mbg，那里没有同名测试 → surefire 报 `No tests matching pattern "ContainerSmokeIT" were executed!` 并 `BUILD FAILURE`。加 `-Dsurefire.failIfNoSpecifiedTests=false` 才对。**这不是测试失败，是命令写错。**
2. `mvn -q dependency:get ... | tail -8; echo $?` 取到的是 **`tail` 的退出码**，我据此把两次「构件拉取成功」写成了结论，而实际目录里什么都没有（因为我查的还是 `~/.m2`）。重跑时把输出落文件再取 `${PIPESTATUS[0]}` 才拿到真信号。**管道后的 `$?` 不是命令的退出码**，这条在 Bash 工具里反复咬人。

**本轮自纠（自己引入的问题）**：

3. **凭猜写 API**：Lettuce 的连接类型我写成 `io.lettuce.core.api.StatelessRedisConnection`（不存在），编译报「找不到符号」。正解是 `client.connect()` 返回 `StatefulRedisConnection<String,String>`。与 Q3 那轮 `NativeQueryBuilder` 同型错误。
4. **手工拼 JDBC URL**：`MYSQL.getJdbcUrl() + "&allowMultiQueries=true"` 报 `Access denied for user 'mall_it'@'%' to database 'mall&allowMultiQueries=true'` —— `getJdbcUrl()` 不保证带 `?`，参数被当成了库名的一部分。**报错长得像权限问题，实际是拼串**；改用 `MySQLContainer.withUrlParam("allowMultiQueries","true")` 后消失。
5. 第一版 `ContainerSmokeIT` 我写成了带 `import java.sql.Connection as jdbc; // placeholder` 的残缺文件（Java 没有 `as` 别名语法），当场整文件重写。与 Q3b 那次「空骨架就往下走」是同一个毛病：**新文件落盘后要在编译前读一遍自己写的东西**。

---

## 6. 环境快照与残留

- JVM：`mall-gateway` :8201 = **PID 29704**（19:29 本会话重启，原 8828 静默消失、死因未追到）、`mall-portal` :8085 = 30200、`mall-search` :8081 = 15972。H5 dev 服务已停。
- 容器：6 个业务容器 healthy 未动；Testcontainers 起的临时容器已被 ryuk 回收（残留 0）。
- **`mall-mysql` 里留了一个 scratch 库 `mall_t0`**（本会话为验证 dump 而建，含 78 张表、无业务写入）。它不影响任何服务（portal/admin 连的是 `mall` 库），留着可作为「dump 可复现」的现场；要清就 `DROP DATABASE mall_t0`（**只删这一个库名，删前核对**）。
- 热搜键 `mall-dev:search:hotwords` 里是真实搜索产生的若干词（含本会话诊断与后台验证会话的探测请求），Q5 后续若断言热搜需先清键。
- 提交：本仓一条（`mall-portal/pom.xml` + `ContainerSmokeIT.java` + `docs/testing.md` 新建 + 地图一行 + 本日志 + `logs/README.md` 一行）。**未 push。**

---

## 7. 下一步（Q5 剩余，顺序不许改）

**B6 MockMvc 链路**（`401` / 参数非法 / `SUCCESS` / `429`）—— 这一层才第一次让 portal 上下文对着容器起来，测试 profile 要处理的清单已写进 `docs/testing.md` §5.1（vhost 改 `/`、关 nacos discovery、`redis.database` 换测试命名空间、`seckill.order-overtime-ms=1500`、hikari 32、listener concurrency 4~8，以及**把三个 `@Scheduled` 间隔推到不干扰断言的量级**——注意 `fixedDelay` 首次执行在启动后就会发生，光调大间隔挡不住第一次）。之后才是 `SeckillConcurrencyIT` A~H（连续 3 次全绿）与 `PaymentCallbackIT`。
