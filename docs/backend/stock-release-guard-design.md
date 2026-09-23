# 库存释放与扣减的 SQL 守卫（M-REG 网外⑤）—— ✅ **已按「丙」实施（2026-09-23 批11）**

> 状态：**已落地**（用户 09-23 14:4x 拍板取丙、15:5x 复确认「按推荐的做」；实施轮 = 批11 手工会话 16:1x~16:4x）。
> 本文件先作为设计稿出（批9），下面 §1~§4 的取证与判据形状**全部沿用**，实际改动与判据落点见 §6。
> 为什么当时只出设计：给已有语句加 WHERE 守卫 = 功能语义变更（把「静默写负数」改成「拒绝取消/回滚」），
> 且 `T-24附带` 当初就是**有意未改**（顾虑已在本文件 §2 被现证推翻：重复释放根本不成立）。


## 1 三条语句的现状（逐字对照 `mall-portal/src/main/resources/dao/PortalOrderDao.xml`）

| 语句 | 行 | 形状 | 有没有守卫 |
|---|---|---|---|
| `lockSkuStock`（下单锁定） | `:71-76` | `SET lock_stock = lock_stock + #{count} WHERE id = #{skuId} AND stock - lock_stock >= #{count}` | ✅ 有，且是**逐行相对更新** ⇒ 不足时 0 行 |
| `updateSkuStock`（支付实扣） | `:50-68` | `SET stock = CASE id WHEN … THEN stock - qty END, lock_stock = CASE … END WHERE id IN (…)` | ❌ 无 `stock >= qty`、无 `lock_stock >= qty` |
| `releaseSkuStockLock`（取消释放） | `:89-102` | `SET lock_stock = CASE id WHEN … THEN lock_stock - qty END WHERE id IN (…)` | ❌ 无 `lock_stock >= qty` |
| `releaseSeckillStock`（秒杀取消回退） | `dao/SeckillDao.xml:46-52` | `SET lock_stock = lock_stock - #{count} WHERE id = #{skuId} AND lock_stock >= #{count}` | ✅ **已经有守卫** —— 丙 要的形状在本仓不是新发明，是把这条搬过去 |

调用点（`OmsPortalOrderServiceImpl.java`）：

- `paySuccess` → 闸门 `:277`（`PaymentIdempotentGuard.markPaidById`，`service/PaymentIdempotentGuard.java:22-23` 靠受影响行数）→ 释放/扣减 `:285`。
- `cancelTimeOutOrder` → 闸门 `:303`（`updateOrderStatus(id, 4, 0)` 状态 CAS）→ 释放 `:308`。
- `cancelOrder(memberId)` → 闸门 `:351`（`updateByExampleSelective(status=4, example 含 status=0)`）→ 释放 `:359`；MQ 消费端 `component/CancelOrderReceiver.java:22` 走的也是这一条。

## 2 由此得到的两个结论（本批取证的关键，别重复发现）

1. **「重复释放」这一条已经被订单状态 CAS 挡住了**，而且三个入口都挡住了 —— 所以 `releaseSkuStockLock` 的无守卫**不是**幂等缺口。
   这也解释了 `T-24附带` 那句顾虑为什么当时不能直接加守卫：加 `lock_stock >= qty` 并不会挡住「同一订单释放两次」（那本来就不会发生）。
2. 守卫要挡的是**「释放的量根本不在这行上」**：`itemList` 与真实 `lock_stock` 不符时（后台改过库存、手工修过数据、多行 CASE 里有一行 sku 被删、老数据遗留），
   现在的写法会把 `lock_stock` 写成**负数**。可卖量 = `stock - lock_stock` ⇒ **负 lock 等于凭空多出库存**，方向是超卖，不是少卖。
   本仓真实出现过：`logs/2026-09-20-seckill-comment-payment.md:98` 的读数「第二次回调 `data:0` 且 SKU98 `lock_stock -23→-24`」；
   那几行脏值（98/102 的 `-24`/`-8`）按 09-21 的口径**刻意留着当证据不清理**（驱动器规则「别顺手修数据」）。
3. `updateSkuStock` 同形：`stock` 一侧也没有下限守卫，锁定与真实库存不符时能把 `stock` 写成负数（两个 CASE 在同一行里，任一不符都静默过）。
4. 多行 CASE 的第三个毛病：**看不出哪一行没改**。返回行数只说明「有几行匹配上 `id IN`」，不区分「量对不对」。
5. ⚠️ 顺手现证到一条**同一片地上的小口子**（本批不改，登记给实施那一轮一起处理）：秒杀侧 `releaseSeckillStock` 虽然带守卫，
   调用方 `seckill/SeckillOrderWriter.java:80` **吞掉了受影响行数** ⇒ 量不符时是静默跳过。同一个方法的**上一行** `:74-77`
   却是对的写法（`cancelSeckillOrder()` 拿 0 行就 `throw IllegalStateException` 让 MQ 重投）。
   也就是说「0 行 ⇒ 抛、让重投有机会」这个模式在本仓同一方法里已有实现，丙 只是把它套到释放那一行上。

## 3 三档改法

| 档 | 做法 | 失败方向 | 代价 | 要不要授权 |
|---|---|---|---|---|
| 甲 钳位 | CASE 里写 `GREATEST(lock_stock - qty, 0)` | 「写负」变「写到 0」 | **静默丢量**：释放不出来没人知道，库存被永久吃掉一块，且不报错、不可重试 | 只改 XML，但语义变 → 仍属 (乙) 档 |
| 乙 释放记录 | 新增释放流水表/列，幂等靠记录、守卫只挡量不符 | 可查、可对账 | **新 DDL**（禁区）＋ 一处写放大；`T-24` 原话「须与 `paymentIdempotentGuard` 一起设计成带释放记录的 CAS」指的就是这档 | ✅ 必须先批 DDL |
| 丙 逐行守卫 + 抛（推荐） | `releaseSkuStockLock` / `updateSkuStock` 改成**按 (skuId, qty) 单行**更新：`SET lock_stock = lock_stock - #{qty} WHERE id = #{skuId} AND lock_stock >= #{qty}`；调用方在事务里逐行拿受影响行数，任一行 0 行 ⇒ **抛异常回滚整单**（订单保持 `status=0`，由下一轮超时扫描或下一次回调重试） | 「释放不出来就别取消/别置已付」 | ① 一次取消从 1 条 SQL 变成 N 条（N = 订单行数，秒杀/单行订单 N=1）；② `cancelTimeOutOrder` 整个方法只有一个 `@Transactional`（`:290`），一单脏数据会回滚**整批** ⇒ 丙 要求把它拆成**逐单事务**（把 `:302-320` 那段挪进一个 `REQUIRES_NEW` 的私有方法或 Service 自注入），这是本档真正的改动面 | 只改 XML/Java，零 DDL |

**推荐丙**，三条理由：
1. 零 DDL、零新表，不踩 (乙) 档禁区；
2. 守卫形状与已实测的 `lockSkuStock` 完全对称（同一条 `stock - lock_stock >= count` 反过来用），`OrderStockGuardIT` 现成的夹具与「阳性对照 + 反向钉」写法可直接复用（`docs/testing.md:195-201` 那四条就是这套）；
3. 失败方向是**可重试**而不是静默：宁可订单暂时没取消，也不留下一个吃不掉、查不出的负数。甲 的钳位看着温和，实际把缺陷藏进库存黑洞。

**什么情况下推翻丙**：如果业务口径要求「超时取消必须一批批往前推，坏一单不许拖累同批」，那 丙 的「抛并回滚」就要降级成「跳过 + 告警 + 落一张待人工处理的表」⇒ 落回 乙（要 DDL）。这一条是我拍不了的，也是本项停在这里的原因。

## 4 实施时必须一起进网的判据（形状已经备好，别到时候现想）

落点：`mall-portal/src/test/java/com/dev/mall/portal/it/OrderStockGuardIT.java`（带 `@Tag("integration")`，默认门禁 84 不受影响）。

1. `releaseGuardRejectsMoreThanWhatIsLocked`：`lock_stock=0` 上释放 1 件 ⇒ **0 行**、`lock_stock` 仍 0、**整单取消回滚**（`oms_order.status` 仍 0）。
   阳性对照（同形状、必须放行）：`lock_stock=2` 释放 1 件 ⇒ 1 行、变 1。🔴 没这半边这条判据就是恒真。
2. `releaseDoesNotLeaveNegativeLockRows`：跑完一批取消之后全表 `SELECT count(*) FROM pms_sku_stock WHERE lock_stock < 0` **为 0**
   （夹具里现存的 `-24`/`-8` 属脏数据 ⇒ 断言要按类前缀的 id 段统计，理由见 `docs/testing.md:201` 边界 ③）。
3. `updateSkuStockGuardRejectsInsufficientStock`：`stock=1/lock_stock=3` 上支付扣减 2 件 ⇒ 0 行 + `paySuccess` 回滚 ⇒ 订单**不是**已付。
   这一条同时是 `paySuccess` 幂等闸门的回归（现有四条 `OrderStockGuardIT` 不许被改坏）。
4. `timeOutCancelOneBadOrderDoesNotBlockTheBatch`（只有 丙 拆成逐单事务之后才存在）：同批两单，一单 `lock_stock` 不足 ⇒ 坏的单仍 `status=0`、好的单正常取消。
   🔴 这条是 丙 与「推翻条件」的分界，**跑不绿就说明 丙 选错了**，应回到 乙。

## 5 实施时留下的边界（批11 照此执行，一条都没越）

- ❌ 不加列、不清 `pms_sku_stock` 的脏值（`-24`/`-8` 是一手证据，仍留给「只读对账」那条批15 的件处理）。
- ❌ `T-42`（后台 `product/update` 部分 payload 静默删行）与本片地**无关**，没有混作「更新类守卫」一起改。
- ❌ 秒杀侧额度早已收进 Lua CAS（`docs/decisions.md` D44），本文件讲的是**普通订单**的 `pms_sku_stock`，两边不互相引用成「已覆盖」。
- ✅ 顺手清了 §2.5 记的那口同片地小口子：`SeckillOrderWriter` 的 `releaseSeckillStock` 不再吞受影响行数。

## 6 批11 的 as-built（改了什么、怎么验的、与 §3/§4 的差）

| 项 | 落地 |
|---|---|
| SQL | `PortalOrderDao.xml` 的 `releaseSkuStockLock` 与 `updateSkuStock` 从「多行 CASE + `id IN(...)`」改成**按 (skuId, qty) 单行**，守卫分别是 `AND lock_stock >= #{count}` 与 `AND stock >= #{count} AND lock_stock >= #{count}`；`PortalOrderDao.java` 两个签名跟着改成 `(Long skuId, Integer count)` |
| 调用方 | `OmsPortalOrderServiceImpl` 新增三个私有方法：`deductSkuStockForPayment`（逐行扣、任一行 0 行 ⇒ 抛 ⇒ 整单回滚）、`releaseSkuStockLockOrRollBack` / `releaseSkuStockLockOrLogOnly`（同一个带 `rollbackOnShortfall` 的核，两档处置） |
| **与 §3 丙 的差**（照实记） | §3 只按「入口是不是系统发起」分档，实施时**改成按「有没有重试者」分档**：会员主动取消与超时扫描 ⇒ 抛回滚（前者用户可重试、后者下一轮扫描还会挑到它）；MQ 消费端 ⇒ 只记 ERROR 不回滚 —— 因为本仓取消队列**没有 DLX**（`T-18` 已移交运维），抛出去会让一条**永久不成立**的消息被无限重投成热循环，那比一个可对账的账面偏差更糟 |
| 逐单事务 | `cancelTimeOutOrder` 保留外层 `@Transactional`（接口上本来也有），每单跑在 `TransactionTemplate` + `PROPAGATION_REQUIRES_NEW` 里，`RuntimeException` 在循环内 catch ⇒ **坏单只回滚自己**，同批好单照常取消（§3 丙 那一档真正的改动面） |

**判据与读数**（§4 备好的四条形状全部落地，其中 1、2 合并成一条）：
`OrderStockGuardIT.releaseGuardRejectsMoreThanWhatIsLocked`（0 行 + 列不动 + 阳性对照 + 全段无负值）、
`updateSkuStockGuardRejectsInsufficientStockOrLock`（stock / lock_stock 两道守卫各一档 + 阳性对照）、
`PaymentCallbackIT.memberCancelRollsBackWholeOrderWhenReleaseGuardRejects`（抛 ⇒ 状态 CAS 一起退回 0）、
`PaymentCallbackIT.oneBadOrderDoesNotBlockTheTimeoutBatch`（= §4 的第 4 条，丙 与推翻条件的分界，**跑绿了 ⇒ 丙 成立**）。
读数：两 IT 类连三跑 `Tests run: 11, F:0, E:0`（16:2x/16:3x/16:3x）⇒ 类内 OrderStockGuardIT 4→6、PaymentCallbackIT 3→5；
🔴 **合跑三模块 66/66**（`COMBINED_EXIT=0`，03:27，16:37）⇒ **IT 基线自本批 62 → 66**；默认门禁 **84 不回退**（15.407 s，16:39:59）。
**变异证明**：把 `releaseSkuStockLock` 的 `AND lock_stock >= #{count}` 摘掉 ⇒ 当场三条红
（`releaseGuardRejectsMoreThanWhatIsLocked:114` + `memberCancelRollsBack…:300` + `oneBadOrder…`，`.qoder-tmp/b11-mutation.log`、`MUT_EXIT=1`），
`cp` 还原后 md5 与备份一致（`5014f0a0aefd93bfb4c41e186c60f17d`）、`MUTATED` 字样 0 处 ⇒ 变异没留下。
取证日志 `logs/2026-09-23-批11网外⑤丙档实施-逐行守卫与逐单事务.md`。

**行为变化要告诉接口使用者**：会员主动取消遇到账实不符时，现在拿到的是一次失败（`IllegalStateException` ⇒ 本仓失败体
`HTTP 200 + body code:500`）而订单仍是待付款，而不是「取消成功但库存被写成负数」。这是本次改动的**目的**，不是回归。

