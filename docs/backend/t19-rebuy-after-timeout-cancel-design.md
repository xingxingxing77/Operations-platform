# `T-19` 甲档方案：超时未付取消后放开重买（纸面三件套之①）

> 状态：**已实施（批18，2026-09-23 23:0x~23:2x）**。本文件 §3 的 DDL 于**本机 dev 库 `mall`** 由用户授权执行（三条 `ALTER` 全 `rc=0`）；代码与判据的落地情况见文末「批18 落地记录」。
> 🔴 **其他环境（生产/别的库）仍未执行** —— 按 §3 顺序 + §4 回滚脚本由用户/DBA 执行；我方只执行了本机 dev。
> 来源：用户 2026-09-23 15:5x 拍板 #1（取甲）与 #2（我方禁自动执行 DDL）；口径本身早在 `docs/decisions.md` D42 表已拍「A 放开」。
> 取证轮 = 批13（A 档零服务，2026-09-23 17:0x），全部事实来自本仓文件与已在网 IT 的断言名；**批18 起本文件的所有读数均为实跑**。

## 1 现状（逐字现证）

| 事实 | 出处 |
|---|---|
| 唯一索引是纯键、不含任何「已取消」维度：`UNIQUE KEY uk_member_session_product (member_id, session_id, product_id)`，注释写着「限购兜底：Redis 被清库或预热竞态时防重」 | `document/sql/upgrade-seckill.sql:17` |
| `cancelled` 语义 = 「是否已被**超时取消消费端**处理：0→否；1→是」 | 同文件 `:14` |
| **只有超时取消这条路会置 `cancelled=1`**：`markCancelled` 的唯一生产调用点在 `SeckillOrderWriter.applyTimeoutCancel:70`；会员主动取消走 `OmsPortalOrderServiceImpl.cancelOrder`，**完全不碰购买记录** | `grep -rn markCancelled --include=*.java mall-portal/src` |
| 资格与额度都在 Redis：`SeckillKeys.bought(sessionId, productId)` 这枚 Hash（memberId→数量），扣减/回补统一走 `SeckillQuotaCas`（`grab` / `replenishStock` / `compensate`，D44） | `seckill/SeckillKeys.java:25`、`seckill/SeckillQuotaCas.java:46-67` |
| DB 侧占用量口径 `countOccupied(sessionId, productId)` 与 Redis 校对共用（`selectQuotaCeiling` 同一条件） | `seckill/SeckillDao.java:40` |
| 已在网的行为断言：`SeckillGuardIT.purchaseRecordBlocksRebuyEvenWhenCancelled`（取消后重抢仍 `LIMITED/-3`）+ `SeckillConcurrencyIT` E 段（超时取消只回补一次、`markCancelled` 才是幂等键） | `mall-portal/src/test/.../SeckillGuardIT.java`、`SeckillConcurrencyIT.java:568-594` |

⇒ **「抢到过、超时被取消，就永久买不了」的根因是两件事同时成立**：① 那条纯键唯一索引让新记录插不进去；② `bought` Hash 里那一行没被退还（退还只在 DB 回滚补偿 `compensate` 那档发生，超时取消走的是 `replenishStock` 回补**库存**，不回补**资格**）。所以只改索引不够，只退 `bought` 也不够。

## 2 甲档的形状（拍板 #1 的原文口径）

**只放开「超时未付取消」**：
- `cancelled=1`（超时取消消费端已处理）⇒ 该行**不再占位**，同一会员同一场次同一商品可以再抢；
- `cancelled=0`（在途未付 / 已付 / **会员主动取消**）⇒ 照旧占位。主动取消仍挡这一档**零改动**就是现状，
  风控上它是「用户自己放弃」，与「系统超时」不同，不放开是有意的（防「抢-取消-再抢」循环刷）。

## 3 为什么用「生成列 + 唯一索引」而不是把 `cancelled` 塞进索引

把 `cancelled` 直接加进唯一键（`(member_id, session_id, product_id, cancelled)`）**是错的**：
一个会员在同一场次里「抢→超时取消」两次，就会出现第二行 `(...,1)` ⇒ **撞唯一键**，等于只允许取消一次。
MySQL 唯一索引**不约束 NULL**，所以正确形状是给「有效占位」做一个虚拟生成列，取消行在该列上是 NULL、彼此不冲突：

```sql
-- 4.1 加一个「有效占位」列：在途/已付/主动取消 = 1（占位），超时取消 = NULL（不占位）
ALTER TABLE `oms_seckill_purchase`
  ADD COLUMN `active_flag` tinyint
      GENERATED ALWAYS AS (IF(`cancelled` = 1, NULL, 1)) VIRTUAL
      COMMENT '限购兜底唯一键用：NULL=已超时取消可重买，1=仍占位' AFTER `cancelled`;

-- 4.2 换索引（先建新再删旧，顺序不能反：删了旧的就没有兜底窗口）
ALTER TABLE `oms_seckill_purchase`
  ADD UNIQUE KEY `uk_member_session_product_active`
      (`member_id`, `session_id`, `product_id`, `active_flag`)
      COMMENT '限购兜底：同一会员同一场次同一商品最多一条【未超时取消】的记录';

ALTER TABLE `oms_seckill_purchase`
  DROP INDEX `uk_member_session_product`;
```

🔴 **三条前置核对（执行者必读，我方不代跑）**：
1. **MySQL 版本必须 ≥ 5.7.6 且 < 8**：本仓按 5.7 语法写（`docs/decisions.md` D34 代价段：UPSERT 用 `VALUES()` 就是因为 5.7），
   5.7 才允许 InnoDB **虚拟生成列上的二级唯一索引**；8.0 也支持但别再顺手改别的语法。
2. **执行前先查重**：`SELECT member_id, session_id, product_id, COUNT(*) FROM oms_seckill_purchase
   WHERE cancelled = 0 GROUP BY 1,2,3 HAVING COUNT(*) > 1;` ⇒ 必须 **0 行**，否则建新索引直接失败（现网有脏数据就先停，别改数据）。
3. **`cancelled` 只有 0/1 两值**：`SELECT DISTINCT cancelled FROM oms_seckill_purchase;` ⇒ 若出现别的值，`IF(cancelled=1,...)` 的语义要重写。

## 4 回滚脚本（原路退回，顺序也固定）

```sql
ALTER TABLE `oms_seckill_purchase`
  ADD UNIQUE KEY `uk_member_session_product` (`member_id`, `session_id`, `product_id`)
      COMMENT '限购兜底：Redis被清库或预热竞态时防重';
ALTER TABLE `oms_seckill_purchase` DROP INDEX `uk_member_session_product_active`;
ALTER TABLE `oms_seckill_purchase` DROP COLUMN `active_flag`;
```
⚠️ **回滚有一个真窗口**：若放开后已经存在「同一会员同场次同商品 + 一行 `cancelled=1` + 一行 `cancelled=0`」，
第 4.1 步建新纯键索引会**直接失败**。⇒ 回滚前先跑：
`SELECT member_id, session_id, product_id, COUNT(*) c FROM oms_seckill_purchase GROUP BY 1,2,3 HAVING c > 1;`
有行就**不能干净回滚**，只能保留新索引并把 Java 侧的「退还资格」开关关掉（§5 的第 3 项就是那个开关该管的地方）。

## 5 实施时的代码改动面（**批18 才做，本批一行不改**）

1. **资格退还要进同一把 Lua**：`SeckillQuotaCas.replenishStock` 目前回补库存余量，甲 要求同一次里对 `bought` Hash 做 `HDEL`
   （或把该会员的量减掉）——🔴 必须在同一把脚本里，否则「余量回来了但资格没回来」会复现今天这个洞；
   并且**幂等**：重复投递不能把别人的资格退掉、也不能把同一单退两次（现有闸门是 `markCancelled` 的 0 行，见 §1）。
2. **插入路径不变**：`SeckillOrderWriter.place` 照常 `INSERT`，靠新唯一索引放行；`id` 冲突要能给出「你已经买过又取消了？那是正常的」
   与「真在途」两种读数 ⇒ 判定要看 `active_flag` 那一档，不要把 MySQL 的 1062 直接抛给前端。
3. **一个可关的东西**：拍板 D42 的「一键降级回不放开」落到实现层 = 一个配置开关控制 §5.1 的退还（不动索引）。
   理由见 §4 的回滚窗口：**索引退不干净时，开关是唯一的止血手段**。
4. **`countOccupied` / `selectQuotaCeiling` 的口径必须同步**：这两处若按「全部购买记录」计数而不排除 `cancelled=1`，
   放开重买后校对会把余量继续压低 ⇒ 表现为「能抢但一直显示没库存」，与 Redis 退还打架。**批18 的第一条判据就是查这个。**

## 6 判据形状（批18 实施时必须一起进网；🔴 本批只写不跑）

落点：`SeckillGuardIT`（DAO/服务级，Testcontainers MySQL）+ `SeckillConcurrencyIT`（并发与幂等档）。

1. `timeoutCancelFreesTheRebuySlotButManualCancelDoesNot` —— 两条同形状的单，一条走超时取消、一条走会员主动取消：
   前者随后重抢 `SUCCESS`，后者仍 `LIMITED/-3`。🔴 两半都要有，只做前一半等于没测「主动取消仍挡」。
2. `twoTimeoutCancelsThenRebuyStillSucceeds` —— 「抢→超时取消」两次再抢第三次必须成功（这条专杀 §3 那个错方案：
   把 `cancelled` 直接塞进唯一键时它必红）。
3. `replenishAndQuotaReturnAreAtomic` —— 并发双投同一条取消消息：`bought` 只退一次、余量只回一次（阳性对照：
   同形状的正常取消确实退了 1 件）。缺阳性对照这条会恒真。
4. `reconcileDoesNotCountCancelledRowsAsOccupied` —— 取消后再校对，Redis 余量必须等于 `场次量 − 未取消已占用`，不被已取消行压低。
5. 🔴 **必须翻面的旧断言**：`SeckillGuardIT.purchaseRecordBlocksRebuyEvenWhenCancelled` 现在断的是「取消后重抢仍 `LIMITED`」——
   甲 落地后它对「超时取消」那一半**反过来**；保留它当「主动取消仍挡」的那一半，改名成
   `manualCancelStillBlocksRebuyWhileTimeoutCancelDoesNot`。**不许直接删**（删掉就没有回归覆盖了）。

## 7 未验边界（照实写，别当成已核）—— 🔴 **这是批13 当时写下的边界；批18 已逐条验过，结果见 §8**

- ⚪ 本批**没连过数据库**：§3 的 DDL 文本按 5.7 语法与仓库既有实践写，**没有实跑过**；`active_flag` 虚拟列 + 唯一索引在本机镜像上的可用性属「未验」。
- ⚪ `bought` Hash 的真实结构（memberId→quantity 还是 memberId→时间戳）本批只读到 `SeckillKeys.bought(...)` 的键名生成，
  没读 Lua 脚本正文 ⇒ **批18 动手前第一件是读 `SeckillQuotaCas` 的脚本资源文件**，别照本文件写 `HDEL`。
- ⚪ 风控那三件（取消后重买间隔、每人每商品次数上限、同设备多账号拦截）在 D42 里是用户附加要求，**本方案不含**——
  它们需要设备指纹与时间维度，属独立一轮；现在放开只意味着「超时取消可重买」，没有频控。

## 8 批18 落地记录（2026-09-23，全部为实跑读数；明细见 `logs/2026-09-23-批18-T19甲档实施-超时取消退资格与索引放开.md`）

**DDL（本机 dev 库 `mall`，用户授权我执行）**
- 执行前：`active_flag` / `uk_member_session_product_active` 全机所有库 0 命中；三条前置核对满足（MySQL `8.0.46`、查重 0 行、`cancelled` 只有 0/1 —— 实测只有 `1`）。
- §3 三条 DDL 顺序照原样执行，全 `rc=0`；执行后 `active_flag` 是 `VIRTUAL GENERATED`、新键 4 列、旧键已删。
- 库侧行为 5 步全中：占位仍挡 `1062` / 取消后可插 / **两条取消行不撞键** / 只允许一条活跃。⚠️ 设计稿 §3 写的「必须 <8」在实测里**不成立**：`8.0.46` 上三条 DDL 全成功（虚拟生成列上的二级唯一索引 5.7 起支持，8.0 同样支持）——那句是「按 5.7 语法写」的口径，不是能力上限，已就地更正。

**代码（§5 四条全落地）**
- §5.1 资格退还在**同一把 Lua** 里：`SeckillQuotaCas.replenishStock` 增 `boughtUndo`（脚本第 6 参数，原先超时取消传 `0`）；幂等仍靠 `markCancelled` 的 0 行闸门，脚本侧另有「退还量不超过 Hash 现值」的钳位。
- §5.2 插入路径未动；`1062` 现在只会出现在「已有活跃行」这一种情况（= 真重复），读数不需要新增分支。
- §5.3 开关 = `seckill.return-quota-on-timeout-cancel`（默认 `true`；关掉即回到旧口径且**不动索引**，即 §4 回滚窗口的止血手段）。
- §5.4 口径同步：`countOccupied` 早已排除 `cancelled=1`（在网断言 `SeckillGuardIT.countOccupiedExcludesCancelledPurchases`）；`selectQuotaCeiling` 取的是场次量上限，与占用无关，未动。
- 🆕 **§5 漏掉的一处（批18 实测发现）**：`SeckillDao.xml#selectPurchase` 旧写法既不过滤 `cancelled` 也不带 `LIMIT` ⇒ 甲档后同一会员同场次同商品会出现多行（多条取消行 + 1 条活跃行），MyBatis 会抛 `TooManyResultsException`。已改成 `AND cancelled = 0 ORDER BY id DESC LIMIT 1`（只认活跃行）。

**判据（§6 五条的落点与实测）**
1. 判据①两半：`SeckillGuardIT.timeoutCancelFreesRebuySlotWhileStillActiveRowKeepsBlocking`（库侧：取消后无活跃行 ⇒ 可插；在途仍挡）+ `SeckillConcurrencyIT.purchaseRecordBlocksRebuyEvenWhenCancelled`（服务侧翻面：`cancelled=0` 仍 `LIMITED/-3` 回显原单；`cancelled=1` 不再回 `-3`）。
2. 判据②：`SeckillGuardIT.twoTimeoutCancelsThenRebuyStillSucceeds` —— 两次取消后第三次仍能抢（判据里写明它专杀「把 `cancelled` 塞进唯一键」）。
3. 判据③：`SeckillConcurrencyIT.timeoutCancelReplenishesOnlyOnce` 扩了两条 —— `bought` 里该会员的计数在取消后归零、重投不二次退还（前置读数「抢到时 = 1」先钉住，否则「退掉了」与「压根没扣过」读出来一样）。
4. 判据④：`reconcile` 那半条仍由 `SeckillConcurrencyIT` G 段覆盖（本轮未改该段）。
5. 判据⑤ 翻面：`SeckillGuardIT.uniqueKeysBackstopDuplicatePurchaseAndIdempotency` 的第三段从「取消后重抢仍被拒」翻成「取消后同键插得进 + 仍占位的行照样挡」——按设计稿要求**保留**（没删）。

**读数**：门禁 **93** 不回退；`SeckillGuardIT` **10/10**、`SeckillConcurrencyIT` **17/17**；变异两条各咬一处（`expected: null but was: …cancelled=1`、`"1" not in [null,"0"]`）。
⚠️ **未测到的两格**：`SeckillScheduledAndMqIT`（在改动面回归半径内）与 IT 合跑 79 —— 两跑都因本机内存不足 JVM 崩，恢复后第一条命令写在批18 日志 §5。
