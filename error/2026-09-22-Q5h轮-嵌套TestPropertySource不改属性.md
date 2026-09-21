# 2026-09-22 Q5-h 轮（步骤 4 支付回调 IT）· 三条只有实测才能知道的测试基建事实

- 时间：2026-09-22 04:40~05:2x（`date` 实测：开工 04:40:08、末次读数 05:27:07）
- 阶段：阶段六 Q5 集成测试 · 步骤 4 `PaymentCallbackIT`（+ 步骤 3 剩的 `seckill.enabled` 一格）
- 会话/锁：`manual-session-20260922-0440-q5h`（04:40:08 认领、04:55:45 续期）
- **零生产代码改动**：三条全是「测试怎么写才测得到东西」与「这台机器怎么跑得完」的问题。

---

## 1. `@Nested` 测试类上的 `@TestPropertySource` 不改属性（本轮被自己的前置断言挡下）

**现象**

按上一轮交接与队列 `next_run_hint` 的做法，在 `SeckillConcurrencyIT` 里加嵌套类：

```java
@Nested
@TestPropertySource(properties = "seckill.enabled=false")
class GrabRejectedWhileDisabled { ... }
```

跑 `-Dtest=SeckillConcurrencyIT` ⇒ **12 条里 1 红**，红的正是我加在第一条断言位置的「属性真落到上下文了吗」前置检查：

```
[ERROR] Tests run: 12, Failures: 1, Errors: 0, Skipped: 0 ... in seckill.enabled=false...
org.opentest4j.AssertionFailedError:
[前置：@TestPropertySource 必须真的落到这个上下文里，否则这条等于没测]
Expecting value to be false but was true
	at com.dev.mall.portal.it.SeckillConcurrencyIT$GrabRejectedWhileDisabled.grabIsRejectedBeforeAnySideEffect(SeckillConcurrencyIT.java:518)
```

**已排除的原因（含实测命令与输出）**

1. **不是属性名/绑定前缀错**：`mall-portal/src/main/java/com/dev/mall/portal/seckill/SeckillProperties.java:9-14` 是
   `@ConfigurationProperties(prefix = "seckill")` + `private boolean enabled = true` ⇒ `seckill.enabled` 就是正确的键；
   生产代码 `SeckillTradeService.java:95` 用的也正是 `properties.isEnabled()`。
2. **不是"另一个上下文拿到了属性但 bean 拿错"**：整趟 mvn 日志里只有**一次** `Starting SeckillConcurrencyIT` / 一次上下文启动，
   嵌套用例的 `Time elapsed` 只有 0.429s（新上下文连 portal 全套 bean 不可能 0.4s）⇒ 嵌套类复用的是**外层那个已缓存的上下文**，
   `@TestPropertySource` 没参与它的 `MergedContextConfiguration`。
3. **不是 Docker/环境噪声**：同一次运行外层 11 条全绿（`docker version` = 27.5.1，04:40 起引擎）。

**当前最可能的怀疑（只到证据允许的强度）**

Spring Boot 3.5.14 / spring-test 的 `@Nested` 支持默认按 `EnclosingConfiguration.INHERIT` 组装配置：外层 `@SpringBootTest` 的
属性进了配置，而**嵌套类自己的 `@TestPropertySource` 在这一路里没有成为「另起一个上下文」的理由**（注解是声明在嵌套类上的，
不是声明在 `@SpringBootTest` 上，也没出现在 `propertySourceDescriptors` 里）。要验证得读 `TestContextAnnotationUtils`
的搜索策略——那是 Spring 内部行为，不是本仓的缺陷，**且对本项工作没有价值**：判据只需要「开关关掉时 `grab` 不产生副作用」这一件事。

**已采用的处置（不是绕过，是换形态）**：写成**独立顶层类** `SeckillDisabledIT`（自己的 `@SpringBootTest(properties = {..., "seckill.enabled=false"})`），
前置断言 `properties.isEnabled()` 这次拿到 **false**，用例 1/1 绿（05:16:20、05:19~05:20 合跑、05:20~05:23 三轮）。
**为什么不选另外两条路**：① 改外层 `@SpringBootTest` 属性会把 A/B/E 三条真并发一起打掉（它们要求开关开着）；
② 在测试里 `properties.setEnabled(false)` 是在改生产 bean 的单例状态，测完还得猜有没有污染同上下文其它用例。

**需要谁做什么**：不需要用户。后续会话**照这条办**就行 —— 属性开关类判据一律独立顶层 `@SpringBootTest` 类，别再试 `@Nested`+`@TestPropertySource`。

---

## 2. `SeckillGuardIT` 的号段守卫是**顺序依赖**的（`SeckillConcurrencyIT` 不删自己建的订单）

**现象**

八类合跑第一趟（`.qoder-tmp/it-q5h-all8b.log`，04:5x~05:0x）里 `SeckillGuardIT` **8 条全红**，且 8 条的计数**完全相同**：

```
[ERROR] Tests run: 8, Failures: 8 ... in com.dev.mall.portal.it.SeckillGuardIT
org.opentest4j.AssertionFailedError: [夹具订单未删净]
expected: 0L but was: 5L
	at com.dev.mall.portal.it.SeckillGuardIT.removeFixtures(SeckillGuardIT.java:69)
```

**已排除的原因（含实测命令与输出）**

1. **不是我的新类留下未删的夹具**：给 `PaymentCallbackIT.removeFixtures()` 加了两条号段自检
   （`SELECT GROUP_CONCAT(id) FROM oms_order / pms_sku_stock WHERE id >= 980000` 必须为 `NULL`），
   跑 `-Dtest=PaymentCallbackIT,SeckillGuardIT` ⇒ **11 条全绿**（05:15:28~05:16:20）。红的时候我的类根本没参与？不 —— 它参与了，
   只是它**自己**干净。
2. **不是数据被并行会话改**：`codeharness-qdrant` 是别的项目的容器，IT 只写 `mall_it` 容器库；同趟里外层类全绿。
3. **计数为什么恒等于 5**：A 用例 6 会员抢场次量 3 ⇒ 建 **3** 单、B ⇒ **1** 单、E ⇒ **1** 单 = **5** 条 `oms_order`，
   而 `SeckillConcurrencyIT.removeFixtures()` 原本只删 `oms_seckill_purchase`/`ums_member`/`ums_member_receive_address`/
   三张秒杀表/`pms_sku_stock`/`pms_product` —— **没有删经真 HTTP 建出来的订单**。
   守卫断言是号段级**全局**的（`oms_order WHERE id >= 980000` == 0），只要这些订单的 id 落进 98 万段以上就必然红。

**根因（本轮实测钉死）**：`oms_order` 的 AUTO_INCREMENT 被**同趟先跑的** `PaymentCallbackIT` 顶高了
（它显式插 `id = 995_101 ~ 995_104`，InnoDB 会把该表下一个自增值推到 995_105）⇒ 之后 A/B/E 建出来的 5 条订单
id 全部 ≥ 980000 ⇒ 守卫 8 条全红。**顺序依赖**：单独跑 `SeckillConcurrencyIT` 永远绿（自增值还在 77 附近，05:00:51~05:08:08 三次都是 11/11），
合跑才红 —— 04:22 那次 38/38 之所以绿，是因为当时网里没有任何类往 98 万段以上显式插过 `oms_order`。

**修法（已做，只动测试）**：`SeckillConcurrencyIT.removeFixtures()` 里按**本类自己的会员号段**补删：

```java
exec("DELETE FROM oms_order_item WHERE product_sku_id = " + SKU_ID);
exec("DELETE FROM oms_order WHERE member_id BETWEEN " + MEMBER_A + " AND " + (MEMBER_A + 9));
```

改后读数：`SeckillConcurrencyIT` **11/11 连跑 3 次全绿**（05:24:40 / 05:25:28 / 05:26:17）；八类合跑 **42/42**（05:19:02~05:20:31）。

**还留着的隐患（本轮没动，写清给后续）**：
① 号段守卫这种「全局计数 == 0」的写法天然顺序敏感 —— 更稳的形态是**只断自己创建的 id**（`createdOrderIds` 那种），
但它是 Q5-c 留下的既有资产，改动会把「别人没删净」也一起放过 ⇒ 不动，改在**每个建单的类自己删干净**（本轮已按这条补齐，
并给 `PaymentCallbackIT` 加了离段自检，`SeckillDisabledIT` 与 `SeckillGuardIT` 不建订单所以无需）。
② ⚠️ **未实测**：其它仓（`mall-admin`/`mall-search`）的 IT 若将来也显式插高 id，会撞同一个坑 —— 目前它们没有这类用例。

---

## 3. 八类合跑会把 forked JVM 跑到崩（这台 16GB + 页面文件不够）

**现象**：合跑前三类之后 JVM 直接死掉，surefire 只给

```
[ERROR] The forked VM terminated without properly saying goodbye. VM crash or System.exit called?
[ERROR] Crashed tests:
[ERROR] com.dev.mall.portal.it.SeckillGuardIT
```

崩之前的一条日志是 `os::commit_memory(0x..., 589299712, 0) failed; error='页面文件太小，无法完成操作' (errno=1455)`，
dumpstream 里是 `# There is insufficient memory for the Java Runtime Environment to continue.`
+ `# Native memory allocation (malloc) failed to allocate 1761248 bytes. Error detail: Chunk::new`
（文件：`mall-portal/target/surefire-reports/2026-09-22T05-07-22_987-jvmRun1.dumpstream`；崩溃转储 `hs_err_pid*.log` / `replay_pid*.log` 共 7 份**已从工作树移进 `.qoder-tmp/crashdumps/`**，
因为 `target/` 与仓库根都不该留这些产物 —— 引用其内容以上面两段引文为准，别去原地找）
**最坏的表现是「读数少一类但前面全是绿的」**——差点被当成通过报出去。

**已排除的原因（含命令）**

1. **不是容器泄漏**：收口时 `docker ps -a --format '{{.Names}}' | grep -ciE "ryuk|testcontainers"` = **0**，
   `docker ps` 只剩 `codeharness-qdrant`（别的项目，未动）；`tasklist //FI "IMAGENAME eq java.exe"` → 无匹配。
2. **不是 Mockito 坏了**：第一次崩的表象之一是 `Could not self-attach to current VM using external process`
   （byte-buddy 起不了外部进程），但同一份代码单独跑 `-Dtest=SeckillConcurrencyIT` 三次全绿 ⇒ 是**资源不足**不是版本问题。
3. **不是共享库/中间件**：IT 只连 Testcontainers 自己起的三台，共享 `mall`/Redis/ES/MinIO/Nacos 一次都没连
   （容器起来时本机可用内存 `GlobalMemoryStatusEx` 读数 3.78GB / memLoad 76%）。

**处置（命令级，不改 pom）**：合跑时给 forked JVM 限死 footprint ——

```
mvn -o -pl mall-portal test "-Dtest=*IT" -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1"
```

`spring.test.context.cache.maxSize` 这个名字是从 `spring-test-6.2.6.jar` 的
`org/springframework/test/context/cache/ContextCacheUtils.class` 常量池里读出来的（不是猜的，`maxSize` 与
`spring.test.context.failure.threshold` 两个字符串都在里面）。默认缓存会把 4 枚 full-boot 上下文**同时**留在堆里
（`PortalHttpChainIT`/`SeckillConcurrencyIT`/`PaymentCallbackIT`/`SeckillDisabledIT`），限成 1 之后合跑一次过：**42/42**（05:19:02~05:20:31）。
单类跑不必带（一次只有一枚上下文）。

**需要谁做什么**：不需要。但**下一棒的合跑必须带这条 argLine**（已写进队列 `next_run_hint`），
并且要记得：`-Dtest` 的**多类分隔符只认逗号**，写成 `-Dtest=A+B` 会 0 条测试仍 `BUILD SUCCESS`（本轮差点据此交假绿）。

---

## 4. ✅ 追加（同一会话的第二个单位 Q5-i，05:42~05:48）：日期夹具被容器时区打成空转

**现象**：G 用例（取消回补后 `reconcile` 不回退）第一次跑是 `Unknown column 'name'`（我的笔误，真列名 `title`，DDL `mall.sql` 里 `sms_flash_promotion` 只有 `id/title/start_date/end_date/status/create_time`）；
改成 `title` 之后第二次跑，**阳性对照那档当场变红**：

```
[ERROR] SeckillConcurrencyIT.reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish:530
[阳性对照：有偏差时必须报出调整条数] expected: 1  but was: 0
```

**已排除的原因（含实测命令与输出）**

1. **不是 `reconcile` 实现坏了**：第三次跑（日期改对之后）同一条日志打出
   `秒杀库存校对 sessionId:990001 productId:990101 redis:9 -> target:2` 且 12/12 全绿 ⇒ 函数本身按 DB 差值校准是对的。
2. **不是属性/上下文问题**（本轮 12 条里其它 11 条一直绿）。
3. **真因 = 容器时区 UTC 与 JVM +08 差一天**：`SeckillSessionService.currentPromotion()（:72-81）` 用的是
   `LocalDate.now()`（JVM 侧，05:46 北京 = 09-22），而我第一版把 `start_date/end_date` 写成 SQL 的 `CURRENT_DATE`
   （容器侧 = 09-21）⇒ `end_date >= today` 不成立 ⇒ `currentPromotion()` 返回 **null** ⇒ `reconcile` 第一道 `return 0`。
   `document/sql/mall.sql:1907` 唯一那条种子活动是 `2022-11-09 ~ 2023-12-31`（早就过期），所以库里当时没有任何「当天在场」的活动。

**为什么这一条值得单独立段**：断言的是「`adjusted` 必须为 0 / 数值不动」这种**否定式**判据 —— 空转时它**照样全绿**。
本轮是「凭空把余量写成 9，校对必须收回 2」这一档阳性对照把它拽红的。⇒ 铁律「反证类判据必须带阳性对照」在这里救了一次。

**✅ 已解决**：2026-09-22 05:47（同一会话）。根因 = 容器 UTC vs JVM +08；修法 = **日期一律由 JVM 算好再拼字面量**
（`java.time.LocalDate.now()` 与 `plusDays(1)`，并且 end 多给一天避开跑到跨日边界的假红），不用 SQL 侧的 `CURRENT_DATE`/`NOW()` 造日期判据。
提交见本轮 Q5-i 那条。`docs/testing.md` §19 与本文件 §4 互为引证。
