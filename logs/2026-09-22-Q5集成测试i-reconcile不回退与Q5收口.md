# 2026-09-22 Q5 集成测试 i：`reconcile` 不回退（步骤 3 最后一格）与 Q5 收口

- 会话/锁：`manual-session-20260922-0440-q5h`（04:40:08 认领，04:55:45 / 05:39:48 两次续期）—— **同一会话的第二个收口单位**（第一个是 Q5-h 步骤 4）
- 分支：`dev`；本项起点提交 `eb02d68`（= Q5-h 收口后）
- 工作单位：Q5 步骤 3 点名的 **G 用例：取消回补后 `reconcile` 不回退**，并据此勾 Q5 完成
- 环境：只起 Docker 引擎（27.5.1，本会话 04:40:33 起，按并发会话 `26615ec` 改过的新口径**不执行 `docker desktop stop`**）；六个业务容器与四个业务 JVM 全程未起；共享 `mall`/Redis/ES/MinIO/Nacos 一次都没连
- 生产代码改动：**零**（只动 `SeckillConcurrencyIT` 一个测试文件 + 台账/文档）

---

## 1. 现象（要收的最后一格，改前完全没测）

`SeckillSessionService.reconcile(Long):197` 是秒杀余量的**校对兜底**（`SeckillPreheatTask.reconcileActive():70` 每 5 分钟一次），
口径写在 `:193-196` 注释里：「目标余量 = 场次总量 − 未取消的已购量，按差值调整而不是回写总量」。
B3 那轮把 `ensureStock` 改成与 `reconcile` 同口径之后，这条兜底**从来没有自动化断言**：
如果 `countOccupied` 忘了排除 `cancelled=1`，超时取消刚回补的那件会被 `reconcile` 重新算成占用 ⇒ **同一件货二次扣减**，
而这类偏差在黑盒里表现为「场次余量莫名少一件」，很难归因。

## 2. 排查过程（含实际命令与证据）

### 2.1 三条断言的形状（`SeckillConcurrencyIT.reconcileAfterTimeoutCancelDoesNotRollBackTheReplenish`）

| 档 | 做什么 | 为什么必须有 |
|---|---|---|
| ① | 经 MockMvc 建一单成功（`stock=2`、`countOccupied=1`）后跑 `reconcile(sid)` ⇒ `adjusted == 0` 且余量仍是 2 | 账一致时不得改动，也不得顺手回涨成场次量 |
| ② | 🔴 **阳性对照**：把 Redis 余量凭空写成 `9` ⇒ `reconcile` 必须 `adjusted == 1` 并把余量收回到 **2** | ① 与 ③ 都是**否定式**断言；没有这一档，函数整体不跑也会全绿（本轮真的发生了，见 §2.2②） |
| ③ | `handleTimeoutCancel`（带 `idempotencyKey`）回补到 3 之后再跑 `reconcile` ⇒ `adjusted == 0`、余量**停在 3 不回退**；连跑第二次仍 0 | 这就是 G 本身：回补与校对两个机制不得互相抵消 |

前置：`reconcile` 第一行取 `currentPromotion()`（`SeckillSessionService.java:72-81`，`status=1` 且今天落在 `start_date~end_date` 的**第一条**，不带 `ORDER BY`），
所以要有一条「当天在场」的活动，并把本类夹具的 `sms_flash_promotion_product_relation.flash_promotion_id` 指过去（夹具里本来就是 `PROMOTION_ID = 990_202`）。

### 2.2 两次跑错才落到正确形状（都是我自己的错，照实记）

1. **列名笔误**：`INSERT INTO sms_flash_promotion (id, name, ...)` ⇒ `Unknown column 'name' in 'field list'`（05:42:49）。
   真列名是 `title` —— DDL 只有 `id/title/start_date/end_date/status/create_time`（`document/sql/mall.sql` 的 `sms_flash_promotion` 段）。编译期看不出来，跑起来才炸。
2. 🔴 **日期被容器时区打成空转**：改对列名后第二次跑，**② 那档当场红**：
   ```
   [阳性对照：有偏差时必须报出调整条数] expected: 1  but was: 0
   ```
   根因：`currentPromotion()` 用 JVM 的 `LocalDate.now()`（05:46 北京 = **09-22**），而我第一版把 `start_date/end_date` 写成 SQL 的 `CURRENT_DATE`
   —— **容器是 UTC，那一刻还是 09-21** ⇒ `end_date >= today` 不成立 ⇒ `currentPromotion()` 返回 null ⇒ `reconcile` 第一道 `return 0`。
   库里唯一那条种子活动 `mall.sql:1907` 是 `2022-11-09 ~ 2023-12-31`，早过期，所以确实没有任何当天活动。
   ⇒ ①③ 两条当时**已经是假绿**。修法：日期一律由 JVM 算好再拼字面量（`LocalDate.now()` 与 `plusDays(1)`，end 多给一天避开跨日边界的假红），不用 SQL 侧 `CURRENT_DATE`/`NOW()` 造日期判据。
   第三次跑（05:48:14→05:48:19）② 那档日志正常打出：`秒杀库存校对 sessionId:990001 productId:990101 redis:9 -> target:2`。
3. 另外沿用上一单位刚立的两条规矩：`@AfterEach` 里连 `oms_order`/`oms_order_item` 一起删（号段守卫的顺序依赖），
   以及合跑必须带限内存 argLine —— 本项全程照做，没有再踩。

### 2.3 本轮全部实测读数（`date` 原文）

| 项 | 命令 | 读数 |
|---|---|---|
| 第一次跑（列名错） | `mvn -o -pl mall-portal test -Dtest=SeckillConcurrencyIT -Dtest.excludedGroups= -Dsurefire.failIfNoSpecifiedTests=false` + 限内存 argLine | `Tests run: 12, Errors: 1`（05:42:03→05:42:58，`Unknown column 'name'`），其余 11 条仍绿 |
| 第二次跑（时区空转） | 同上 | `Tests run: 12, Failures: 1`（05:43:32→05:44:24，阳性对照 `expected: 1 but was: 0`） |
| 第三次跑（改对） | 同上 | **`Tests run: 12, Failures: 0, Errors: 0`**（05:46:00→05:48:23，BUILD SUCCESS） |
| 最终代码连跑 3 次 | 同上 | 12/12（05:48:37→05:49:25，42.54s）、12/12（05:49:25→05:50:14，43.23s）、12/12（05:50:14→05:51:06，46.39s）⇒ **全绿 3 次** |
| 八类合跑 | `mvn -o -pl mall-portal test "-Dtest=*IT" ...` + `-Dspring.test.context.cache.maxSize=1` | **`Tests run: 43, Failures: 0, Errors: 0, Skipped: 0`**（05:51:20~05:52:46）= 4+6+4+3+5+**12**+1+8 |
| 默认门禁 | `mvn -o test` | **50 全绿**（common 19 / admin 2 / search 10 / portal 19，05:53:17→05:53:29，BUILD SUCCESS）⇒ IT 零渗入 |
| 容器回收 | `docker ps -a --format '{{.Names}}' \| grep -ciE "ryuk\|testcontainers"` | **0**（隔 22s 再数）；`docker ps` 只剩 `codeharness-qdrant`（别的项目，未动）；`tasklist //FI "IMAGENAME eq java.exe"` → 无匹配 |

## 3. 根因

- **G 这条判据本身没有缺陷**：`reconcile` 的实现（按差值校准 + `countOccupied` 排除 `cancelled`）实测是对的，本轮只是把它固化成回归闸门。
- 本轮真正的两个根因都在**测试写法**上：① 凭印象写列名；② **在 UTC 容器上用 SQL 侧日期造「当天在场」夹具**，与 JVM 侧的 `LocalDate.now()` 不同源。
  第 ② 条值得单独强调：它让三条否定式断言全部空转，**是阳性对照把它拽红的**，不是运气。

## 4. 解决方案

1. 列名以 `mall.sql` 的 DDL 为准（`title`）；日期由 JVM `LocalDate.now()` 计算并拼字面量，`end_date` 多给一天。
2. 三条断言 + 一档阳性对照进网；`@AfterEach` 补 `DELETE FROM sms_flash_promotion WHERE id = 990202`（本类自建的当天活动）。
3. 队列 `### Q5` 段的 `- [ ] 完成` 勾上，但**把「仍在网外的三块」原文留在勾里**（MQ 真实投递→消费端回补、Redis 活动额度 CAS=移交项、`releaseSkuStockLock`/`updateSkuStock` 无 WHERE 守卫=B4 有意未改），避免「勾上=全测了」的误读。

**三分法标注**

- ✅ **已修并实测**：G 三条断言（含阳性对照）；`SeckillConcurrencyIT` 12 条整条命令连跑 3 次全绿；八类合跑 43/43；门禁 50 不变。
- 🟡 **已修未实测**：无。⚠️ 一处**未实测的推断**留给后续：`reconcileActive()` 这个 `@Scheduled` 入口本身在测试里被推到 1 小时且只跑首次，**定时链路真跑一次校对没测**（测的是 `reconcile(sessionId)` 函数本体）。
- ⚪ **不是代码问题（环境/工具造成的假异常）**：① 容器 UTC vs JVM +08 的日期差（不是 `reconcile` 坏）；② mvn 控制台仍 GBK（javac 中文报错要先落文件再按 `gbk` 解码，异常消息里的中文在控制台是乱码）；③ Mongo 驱动后台监控线程 `Connection refused` 是预期噪声；④ `spring.rabbitmq` 的 `Multiplier must be > 1.0` WARN 与本判据无关。

## 5. 解决后效果

- **Q5（阶段六集成测试）四个步骤全部有自动化覆盖**：IT 网内 **39 条**，八类合跑 **43/43**，默认门禁 **50**，回收残留 0，全程零生产代码改动、零共享库写入。
- 秒杀余量的「校对兜底」与「取消回补」从此互相牵制得住：任何把 `cancelled` 重新算成占用的改动都会红在 ③ 档，任何把 `reconcile` 改坏的改动都会红在 ② 档。
- 下一项按队列原序 = **Q6 计划文档回写**（总计划 §12 的 as-built），之后 Q7 → Q8 → Q9 → Q10；再往前是前端阶段七与 plan3 AI 能力。

相关提交：`cd5fa22` / `ba54e00` / `eb02d68`（上一单位 Q5-h）与本轮 Q5-i 那条（`git log` 首行）。
台账：`plan/automation-queue.md`（状态头 + 顶部漂移④⑤ + Q5 段勾完成 + 变更日志）、`docs/testing.md` §1/§5/§19、
`error/2026-09-22-Q5h轮-嵌套TestPropertySource不改属性.md` §4（带 ✅ 已解决段）、
`plan/2026-09-22-会话交接-Q6计划文档回写.md`。
