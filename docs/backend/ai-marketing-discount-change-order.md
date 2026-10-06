# 变更单 · AI 营销建议的「折扣券」落库（纸面件 · ⛔ 本仓不执行 DDL）

**立单**：2026-09-30（A6.2 收尾）
**执行权**：用户 / DBA（`AGENTS.md` §2 的 DDL 禁令 ⇒ 本仓只出纸面方案 + 回滚脚本）
**依据的用户裁决**：2026-09-30「**扩券模型支持折扣（触 DDL）**」

---

## 1. 现象与必要性

A6.2 的 AI 建议有两档 `discountKind`：**0 = 满减**（用 `amount`）／**1 = 折扣**（用 `percent`，如 `8.5` 表示八五折）。

批77-4 落库时查实：**本仓的券只有满减语义** ——

- `sms_coupon.type` 是**券的种类**（`0` 全场赠券／`1` 会员赠券／`2` 购物赠券／`3` 注册赠券，`document/sql/mall.sql:1781`），
  ⛔ 与"满减 / 折扣"无关（批77-1 曾把它当成满减/折扣的判别列，是**误读**，已在 `app/chains/marketing.py` 就地更正）；
- 全仓唯一用券面额的地方是 `mall-portal` 的 `OmsPortalOrderServiceImpl.calcPerCouponAmount:988`：
  拿 `coupon.getAmount()` **按比例分摊**到订单项 ⇒ 语义就是"满减"。

⇒ 落库侧（`mall-admin` 的 `MarketingCouponBuilder`）对 `discountKind=1` **明确拒**，
⛔ 没有把它错映射成 `type=1`（那会静默建出一张**会员赠券**：形状合法、语义全错、不报错）。
要让"AI 建议折扣券"这条链通，就必须给券表**补一个折扣位**。

## 2. 变更（DDL）

```sql
ALTER TABLE `sms_coupon`
  ADD COLUMN `discount` decimal(4,2) NULL DEFAULT NULL
  COMMENT '折扣（1.00~9.90，8.50 表示八五折）；NULL = 非折扣券（按 amount 满减）' AFTER `amount`;
```

**为什么这么设计（三条口径，都要写进评审记录）**

1. **单位取「折」不取「率」**：`8.50` = 八五折，与 mall-ai 的 `percent` **同一口径**，
   边界上不做换算 ⇒ 少一处 10 倍错误的可能。计算式写死为
   `优惠金额 = 可用商品总价 × (1 − discount / 10)`。
2. **用 NULL 区分两类券，不加判别列**：多一个 `benefit_type` 就多一种"两列不一致"的坏状态；
   这里 `discount IS NULL` 与 `amount` 各自无歧义。（⛔ 也不许复用 `type` —— 它已被"券的种类"占用。）
3. **可空 + 无默认值**：存量行与满减券都不带这一列，DDL 是 `NULL` 新增列，**不动任何既有行**。

## 3. 回滚

```sql
-- ⚠️ 第一步是判据不是动作：列上还有没有活数据？
SELECT COUNT(*) FROM `sms_coupon` WHERE `discount` IS NOT NULL;   -- 期望 0

-- 只有上面回 0 才允许：
ALTER TABLE `sms_coupon` DROP COLUMN `discount`;
```

- 🔴 **回滚不是无条件可逆**：一旦已有会员领到折扣券，删列就把那些券的折扣语义抹掉（而券还在会员手里）。
  ⇒ 真回滚前要先定**已发折扣券怎么办**（作废？按面额折算？）—— 这是业务裁决，不在本单里替用户定。
- 回滚**只撤列**，它不负责把已结订单的金额改回去（那要走冲正，属另一件事）。

## 4. 代码侧改动清单（**等 DDL 执行后单独成批**落，⛔ 不许与本单混做）

| # | 模块 | 改什么 | 为什么这里也要改 |
|---|---|---|---|
| 1 | `mall-mbg` | `SmsCoupon` 加字段；`SmsCouponExample` 与 `SmsCouponMapper.xml` 的列清单同步 | 生成件不同步 ⇒ `insert` 漏掉新列 ⇒ 折扣永远存不进去（静默） |
| 2 | `mall-admin` | `MarketingCouponBuilder`：`kind=1` 不再拒 ⇒ 写 `discount`（**不写** `amount`）；界 `1.00~9.90` | `kind=0` 的行为要**逐字不变**（回归对照） |
| 3 | `mall-portal` | 🔴 `OmsPortalOrderServiceImpl.calcPerCouponAmount`：按 `discount IS NULL` 分岔，折扣券先算 `总价 × (1 − d/10)` 再走**现有那套比例分摊** | ⚠️ **这是钱路**；舍入必须沿用现有口径（`divide(...,3,HALF_EVEN)`），否则对账差钱 |
| 4 | 展示面（portal / admin 前端） | 券列表、订单详情显示「八五折」而不是 `¥0.00` | 现在只认面额，折扣券会显示成 0 元 |
| 5 | 台账 | `docs/database/schema-changes.md` 加一行；`docs/api/ai.md` §13 把"只支持满减"改成两档 | 表结构变更与行为面都要留痕 |

## 5. 判据（DDL 执行后那一批按 `AGENTS.md` §6 出读数）

1. **满减券行为逐字不变** —— 既有结算单测/IT 全绿，作为**阳性对照**（不是"没红就算过"）；
2. **折扣券**：结算按 `(1 − d/10)` 打折，且**分摊到订单项之和 = 券优惠总额**（舍入口径写清、允许 ±0.01 内）；
   配**变异**（把 `discount / 10` 写成 `discount` ⇒ 该条必红）；
3. **未迁移形态守卫**：列不存在时**任何代码路径都不许引用它**（负向夹具，形制照 `UnmigratedSchemaGuardIT`）；
4. **展示面**：券以「折」显示（像素/文本判据按前端仓自己的规矩出）。

## 6. 风险

- 这是**订单结算**的改动 ⇒ 必须**单独成批、带判据**，⛔ 不许塞进别的事里顺手做（§2）。
- 折扣边界（`1.00` 表示不打折、`9.90` 表示一折）要在**双侧**校验：mall-ai 的 `parse_proposal` 与 Java 的
  `MarketingCouponBuilder` 用**同一套界**，Java 是权威。
- `discount` 与 `min_point` 的组合语义（折扣券要不要门槛）本单不替业务定，只在实现时按"两者独立生效"处理并写清。

---

## 7. 执行记录（✅ §2 的 DDL 已于 2026-10-04 19:15 执行）

- **授权**：用户 2026-10-04 19:1x 明确授权（原话见 `docs/database/schema-changes.md` 第 15 行的授权引文）。
- **执行**：云机 dev 库 `mall`（MySQL 8.0.27）执行 §2 那条 `ALTER TABLE sms_coupon ADD COLUMN discount ...`；执行前备份 `~/backups/mall.pre-b147.sql.gz`（sha256 `774f5532…af791`）。
- **回读**：`decimal(4,2)` / `is_nullable=YES` / 注释逐字 = 设计值；`SELECT COUNT(*) FROM sms_coupon WHERE discount IS NOT NULL` = **0**（存量行未动）。
- 🔴 **§4 那五项代码侧改动仍未做**（🔴 **批218 更正**：本行是批147 当时的事实；§4 的第 **1/2/3/5** 项已分别由批152 / 批153 / 批154 / 批153+161 落地 ⇒ 现只剩第 **4** 项「展示面」，且它归 portal / admin 前端两仓。逐条代码出处见 `docs/database/schema-changes.md` 表后那段「批218 复核」）（`mall-mbg` 生成件 5 处 / `MarketingCouponBuilder` 放开 `kind=1` / 钱路 `calcPerCouponAmount` 分岔 / 展示面 / 台账）⇒ **折扣券这条链今天仍走不通**（`kind=1` 仍被正确拒）；按 §4 与 §6「单独成批、带判据」。
- 执行台账：`docs/database/schema-changes.md` 第 15 行。取证 `logs/2026-10-04-批147-三件DB变更执行.md`。

---

## 8. 落地记录与下一批的设计（批152 侦察 + 第 1 项已落）

### 8.1 已落：§4 第 1 项（`mall-mbg` 生成件，2026-10-04 批152）

| 落点 | 形态 | 为什么是这个形态 |
|---|---|---|
| `SmsCoupon.java` | 加 `discount`（`BigDecimal`）字段 + 访问器 + `toString` 一行，字段上带**手写补列**注释 | `SmsCouponParam extends SmsCoupon` ⇒ builder 那边自动就能 `setDiscount`；注释写明"重跑生成器会冲掉，按本单 §4 第 1 项补回" |
| `SmsCouponExample.java` | 加 `discount` 的 12 个 criteria 方法（IsNull/IsNotNull/EqualTo/…/NotBetween） | 生成件完整性；**没人调就不会进 SQL** ⇒ 未迁移库安全 |
| `SmsCouponMapper.xml` | 🔴 **只在** `insertSelective` 与 `updateByPrimaryKeySelective` 里加 `<if test="discount != null">` 分支 | 见 8.2 —— 这两处是**条件式**引用 |
| 判据 | 新 `SmsCouponDiscountGeneratedShapeTest` **4 条**（A 档零服务）：字段往返 / criteria 打到 `discount` 列 / **未迁移形态安全（负向）** / **条件式落点（剥掉 `<if>` 后不许有残留）** | 生成件被冲掉**不报错**（`insert` 少一列 ⇒ 折扣静默存不进），必须有判据钉住 |

### 8.2 🔴 本批现证的拦路虎（下一批动手前必须知道）

1. **`Base_Column_List` 与固定列清单的 `insert`/`updateByPrimaryKey` 是「无条件引用」**：
   - ⛔ 一旦把 `discount` 加进这三处，**未迁移库**（这一列还不存在的库，包括本仓 IT 用的 `document/sql/mall.sql` 与未执行 DDL 的环境）上，**每一次券查询/建券**都会以 `Unknown column 'discount'` 失败。
   - 🔴 而 **admin 建券走的正是固定列清单那条**：`SmsCouponServiceImpl:42` = `couponMapper.insert(couponParam)`、`:86` = `updateByPrimaryKey`（**不是** selective）。⇒ §4 第 2 项（builder 放开 `kind=1`）**不能只靠"生成件同步"落地**，折扣会静默丢掉。
2. **因此 §4 第 2 项要配一条"守卫式写口"**（下一批做，二选一，倾向甲）：
   - **甲（推荐）**：写 discount 走一条**专用语句**（`mall-admin` 手写 DAO + XML：`UPDATE sms_coupon SET discount = #{discount} WHERE id = #{id}`），调用前先探一次列是否存在（`information_schema.COLUMNS` 查询**不引用该列** ⇒ 本身未迁移安全）；列不在 ⇒ **明确拒**（文案给出"先执行本单 §2 的 DDL"）且在**建券之前**拒（⛔ 不许建出一张 `amount=NULL` 的空壳券）。`AiMarketingController.confirm` 那三步（探列 → build（`kind=1` 写 `discount`、`amount` 留 null）→ `create` → 专用语句补 discount）要**同一事务**，否则第三步失败会留半成品。
   - **乙**：把 admin 建券改成 `insertSelective`（条件式 ⇒ 未迁移库安全）。⚠️ 但这会改动**既有满减券的写路径**（`insert` 显式写 NULL vs 省略取默认），要按 §5 判据① 做"逐字不变"的阳性对照，风险比甲大。
3. **§4 第 3 项（钱路）的前置也不止一行代码**：折扣值要能被钱路看见 ⇒ 读侧也得动（券详情走的是 `Base_Column_List` 那条 `selectByExample`/`selectByPrimaryKey`，看不到新列）⇒ 钱路那一批要连**读口 + IT 夹具（给 Testcontainers 的库补这一列，形制照 `it-fixture-member-ai-preference.sql`）+ 未迁移形态守卫**一起做，⛔ 不是"改一行乘法"。
4. **展示面（§4 第 4 项）**跨两仓：后端把 `discount` 带出来是一件事，后台券表单/券列表与 C 端券列表怎么显示「八五折」是另一件事（前端仓自己的判据）。

### 8.3 已落：§4 第 2 项（`MarketingCouponBuilder` 放开 `kind=1` + **守卫式写口**，2026-10-04 批153）

按 §8.2 **甲案**落地（⛔ 没走乙案：不动既有满减写路径）：

| 落点 | 形态 | 为什么 |
|---|---|---|
| `MarketingCouponBuilder` | `kind=1` **不再拒**：校验 `percent` ∈ `[1.00, 9.90]`（双侧），`param.setDiscount(percent)`、`param.setAmount(null)` | 「折」口径与 mall-ai 的 `percent` 同一套；两类券**各占一列**，另一列必须 NULL（口径 2） |
| `SmsCouponDiscountDao`（新，手写 DAO + XML） | `countDiscountColumn()`（查 `information_schema`，**不引用该列**）+ `updateDiscount(id, discount)` | 这一列**只在这一个文件里被引用**，且只在探明列存在之后 |
| `AiMarketingCouponWriter`（新，`@Component` + `@Transactional`） | ① 折扣券先探列，列不在 ⇒ **在建券之前**抛（文案点到"执行本单 §2 的 DDL"）；② 调既有 `SmsCouponService.create`（满减行为逐字不变）；③ 折扣券再补写那一列，影响行数 0 也抛 | 整段一个事务 ⇒ 第 ③ 步失败不留半成品；⛔ 不建 `amount=NULL, discount=NULL` 的空壳券 |
| `AiMarketingController` | `couponService.create` 换成 `couponWriter.write`；`IllegalStateException` 原样带出（运营看得懂缺什么） | 三道门（登录态 / 营销权限 / 服务端重建）一条没动 |

**判据与读数**（批153）：

- 单测 **21 条**（`MarketingCouponBuilderTest` 6→**9**：折扣落 `discount` 且 `amount` NULL / 双侧界（1.00、9.90 放行；0.99、9.91、漏填 percent 拒）/ 限定商品仍拒；`AiMarketingControllerTest` 5→**8**：折扣券进写口的列归属 + 界外拒 + 缺列文案原样出；`SmsCouponDiscountGeneratedShapeTest` 4 条不动）。
- **IT `AiMarketingDiscountWriteIT` 2/2**（真 MySQL，47.11 s）：① **未迁移库**（本仓 `mall.sql` 就是这一形态）⇒ 折扣券被明确拒 + **券表零新增**；② 测试容器里 `ALTER TABLE ... ADD COLUMN discount` 后 ⇒ 折扣**真落进 `discount` 列**（`8.50`）、`amount` 为 **NULL**、`type=0`，且同链路**满减券照旧**（`amount=50.00`、`discount` 保持 NULL）= 阳性对照；收尾 `DROP COLUMN` 把库还原成未迁移形态。
- **变异四发各红在不同判据**：M1 关掉探列守卫 ⇒ 未迁移那一半红（先建券、后补列失败会留空壳券）；M2 摘掉 `updateDiscount` 调用 ⇒ 迁移那一半红；M3 把 `percent` 错映射到 `amount` ⇒ 3 红（builder ×2 + controller ×1）；M4 把上界放到 `99.90` ⇒ 2 红（双侧界那条 + controller 界外拒那条）。
- **门禁 328 → 334**（admin 75→81）。

⛔ **仍未做**：§4 第 3 项（钱路 `calcPerCouponAmount` 分岔 —— 还要连**读侧 + IT 夹具 + 未迁移形态守卫**）与第 4 项（展示面，跨两仓）。⇒ **今天折扣券能落库了，但 C 端结算仍按满减算**（`amount` 为 NULL ⇒ 抵扣 0）⇒ 链还是不通，只是缺口从"写口"挪到了"钱路"。

### 8.4 已落：§4 第 3 项（**钱路分岔 + 读侧守卫**，2026-10-05 批154）

| 落点 | 形态 | 为什么 |
|---|---|---|
| `OmsPortalOrderServiceImpl.calcPerCouponAmount` | 抽出 `couponBenefit(totalAmount, coupon)`：`discount == null`（满减）⇒ `amount`（**逐字不变**）；`discount != null`（折扣）⇒ `总价 × (1 − discount/10)`，`.setScale(2, HALF_EVEN)`；两列皆 null（旧脏数据）⇒ 0，⛔ 不抛。**比例那一步（`divide(...,3,HALF_EVEN)`）原样不动** | 分摊口径不变 ⇒ 分摊之和 == 券优惠总额；折扣用 `movePointLeft(1)` 而不是 `divide(TEN)`（除以 10 只是移小数点，前者无 scale 异常面） |
| 🆕 `mall-portal/.../dao/SmsCouponDiscountDao`(+XML) | `countDiscountColumn()`（查 `information_schema`，**不引用该列**）+ `selectDiscounts(ids)` ⇒ 该列在 portal **只在这一个文件里被引用** | 与批153 的写口同形：先探列，列不在**一次都不引用**它（⛔ 不能把 `c.discount` 加进 `SmsCouponHistoryDao.getDetailList`：那条 SQL 无条件执行 ⇒ 未迁移库上每一次 `listCart` 都 `Unknown column`） |
| `UmsMemberCouponServiceImpl.listCart` | 取到 `allList` 后调 `fillDiscounts(allList)`：探列 → 列在才按券 id 批取折扣 → 填进 `detail.coupon.discount` | 钱路的券正是从这里来的（`generateOrder`/`calcAmount`/确认页共用）⇒ 单一落点让三处都看得见折扣 |

**判据与读数**（批154）：

- 🆕 **IT `OrderDiscountCouponIT` 2/2**（真 MySQL + 真 Redis + 真下单，53.02 s）：
  1. **未迁移库**（列不在）：满减券下单 `coupon_amount = 10.00` **逐字不变**，且券列表响应里**不出现 `discount` 字段**（出现即说明有路径引用了这一列）；
  2. **迁移后**（测试容器 `ALTER TABLE … ADD COLUMN discount`）：折扣券 8.50 ⇒ `coupon_amount == 总价 × 0.15`、`pay_amount == 总价 − 券额`、**`SUM(oms_order_item.coupon_amount × 数量) == oms_order.coupon_amount`**（分摊自证）；同库同链路**满减券照旧 == 面额**（阳性对照）；收尾 `DROP COLUMN` 还原形态。
- 🔴 **变异四发各红在不同判据**：M1 把折扣分支改成不可达 ⇒ 迁移那半红；**M2 `discount/10` 写成 `discount`**（纸面 §5 点名的那发）⇒ 迁移那半红；**M3 关掉读侧探列守卫 ⇒ 未迁移那半红（`Unknown column`）**；M4 摘掉 `fillDiscounts` 调用 ⇒ 迁移那半红。
- **门禁**：**333 不回退**（复跑读数见批154 日志）。

⛔ **仍未做**：§4 第 4 项（展示面：券列表/订单详情显示「八五折」而不是 `¥0.00`）—— 跨 portal / admin 两个前端仓，属**跨仓件**（本仓把 `discount` 带出来了，前端怎么显示是那两仓自己的判据）。

### 8.5 已落：**后台手工建/改折扣券**也走守卫（2026-10-04 批156）

批155 出跨仓提示词时量出一格**新缺口**：后台券表单即使加了"折扣"字段也**存不进** —— `SmsCouponController.create/update` 走的是
`SmsCouponServiceImpl.create/update`，而那里的 `couponMapper.insert` / `updateByPrimaryKey` 是**固定列清单**（不含、⛔ 也不能含 `discount`）。批156 把守卫**下沉到服务层**：

| 落点 | 形态 |
|---|---|
| 🆕 `SmsCouponDiscountWriter`（`mall-admin`，`@Component`） | `assertColumnReady(discount)`：只有折扣券才探列，列不在 ⇒ 抛（文案 = 那句"请先执行 §2 的 DDL"）；`applyAfterWrite(id, discount)`：列在才补写，影响行数 0 也抛。**消息常量的唯一落点在这里** |
| `SmsCouponServiceImpl.create` | **insert 之前** `assertColumnReady` → 原有 insert/关系表逻辑**逐字不变** → 写完后 `applyAfterWrite`。接口上本就有 `@Transactional`（批15 那条口径：注解在**接口**上）⇒ 补写失败整体回滚，⛔ 不留 `amount=NULL, discount=NULL` 的空壳券 |
| `SmsCouponServiceImpl.update` | 同一道守卫（把满减券改成折扣券也要先探列）+ 传了折扣就补写。⚠️ **边界**：本批⛔ 不做"清空折扣"那一支（那要表单先有显式的"改为满减"语义，属前端 + 语义裁决） |
| `AiMarketingCouponWriter` | **瘦身成薄层**（只剩"整段一个事务" + "影响行数 0 也算失败"）；它的守卫与补写**不再各写一遍** |

**判据与读数**（批156）：单测 `SmsCouponDiscountWriteGuardTest` **4 条**（🔴 拒在 insert **之前**：`verify(insert, never())` / 满减券**连探列都不发生** / 列在 ⇒ 建完按 id 补写 / 补写 0 行 ⇒ 抛）；IT `AiMarketingDiscountWriteIT` **2/2**（未迁移半加了"后台链同样被拒且零新增"，迁移半加了"后台手工建折扣券真落进 `discount` 且 `amount=NULL`"）。**变异三发**：M1 摘守卫 ⇒ 单测 + IT 两层红；M2 摘补写 ⇒ 两层红；**M3 把守卫挪到 insert 之后（顺序变异）⇒ 只有单测红、IT 仍绿** —— 🔴 因为 IT 有事务回滚兜底（异常照样抛、行照样零），**"拒在 insert 之前"这条性质只有单测能证**。
**门禁 333 → 337**（admin 80→84）。

### 8.6 已落：**「两条腿的券」写侧守卫 + 后台折扣读侧回显**（2026-10-04 批158）

§8.5 那句「⛔ 本批不做"清空折扣"那一支」当时只记了**裁决**（要表单先有显式语义），没记下它留下的**那一格洞**：改券这条路**没有任何守卫**。本批把它读干净并补上 —— 这不是展示面问题，**是静默算错钱**。

**形状**（一手出处逐条核过）：

| 事实 | 出处 | 后果 |
|---|---|---|
| 钱路**优先认 `discount`** | `OmsPortalOrderServiceImpl.java:1023-1029`（`discount == null` 才落到 `amount`） | `amount` 与 `discount` 同时非空时，**`amount` 被静默忽略** |
| 改券**无条件写 `amount`**、**只在传了折扣时写 `discount`** | `SmsCouponServiceImpl.update:98-101` → `SmsCouponMapper.xml:410-416`（固定列清单）+ `SmsCouponDiscountWriter.applyAfterWrite:45-48` | 给折扣券填上抵扣金额 ⇒ **两条腿**造出来 |
| 后台读口**看不见 `discount`** | `SmsCouponMapper.xml:82-83`（`Base_Column_List` 不含）+ `SmsCouponDao.xml:4-12`（`getItem` 虽 `SELECT c.*`，resultMap `extends BaseResultMap` 而后者没有那一格映射） | 运营看不出这张券是哪种 ⇒ 既显示不出折扣，也谈不上"显式改回满减" |

⇒ 界面上"减 50"、实际按八五折，⛔ 不抛不红 —— 批153~156 那六发 IT 与九发单测钉的都是「能不能落进 discount」「钱路认不认 discount」，**没有一条钉「两列不许同时非空」**。

**落点**：

| 落点 | 形态 |
|---|---|
| `SmsCouponDiscountWriter.assertSingleKind(id, amount, discount)` | 排在 `insert`/`updateByPrimaryKey` **之前**。四步：`amount` 空或 ≤0 ⇒ 放行且**零额外 SQL**；`amount>0` 且这次也传了 `discount` ⇒ 当场拒（零 SQL）；建券（`id==null`）⇒ 新行折扣恒 NULL ⇒ 放行；**未迁移库**（探列 = 0）⇒ 现值不可能是折扣券且⛔ 不许引用该列 ⇒ 放行；否则**读库里现值**，非空即拒。🔴 处置是**响亮拒绝**，⛔ 不是"没传就清"（今日表单不携带 `discount` ⇒ 清 = 改一次名字把八五折券变满减券，另一个方向的同款错钱） |
| `SmsCouponDiscountDao.selectDiscounts(ids)`(+XML) | 只 `SELECT id, discount`。配方照抄 §8.4 批154 portal 那侧的**守卫式读口**：⛔ 不走 `Base_Column_List`、不进 `getItem` 的 resultMap（那两处每次券查询都跑 ⇒ 未迁移库 `Unknown column`） |
| `SmsCouponServiceImpl.list/getItem` | 🆕 私有 `fillDiscounts(...)`：先探列 → 列在才按 id 批取 → 填回对象 ⇒ 后台**第一次看得见**这张券是折扣券 |

**判据与读数**（批158）：单测 `SmsCouponTwoLeggedGuardTest` **7/7**（1.804 s）；IT `AiMarketingDiscountWriteIT` **2/2**（36.31 s，未迁移半加"读口回 NULL 而非 `Unknown column`"，迁移半加"回显 9.00 / 照今日表单形状改券被拒且**库里一格都不许多** / 阳性对照：只改名字放行且不清折扣"）。🔴 **变异七发 / 十一跑，存活 0**，其中 **M7（只摘"读库里现值"那一半）⇒ 单测② + IT 迁移半红** ⇒ 真承重是**去问库里现值**，不是"调用方别自送两条腿"。**门禁 337 → 344**（admin 84→91）；IT 侧无新类/新方法 ⇒ `baseline_it_combined` 仍 **222 真数**。

⛔ **仍未做（口径不变，但形状变了）**：**"把折扣券改回满减"依然需要一个显式的前端控件**才能落地 —— 区别在于：改前它是**静默错钱**，现在它是**被拒 + 一句说清原因的话**；而读侧已经把 `discount` 回显出来了 ⇒ 跨仓展示面那一批（`logs/2026-10-04-跨仓提示词-折扣券展示面.md`）现在**有条件**做这个控件（表单送出 `discount=null + amount>0` 才第一次真正等于"我要改成满减"）。

### 8.7 已落：**守卫那句「原话」现在真能递到运营眼前**（admin 券控制器的异常出口，2026-10-04 批159）

§8.5/§8.6 各留了一句「消息常量唯一落点 / 话要说清缺什么、去哪儿办」，但**后台那条链的控制器当年没接**：
`SmsCouponController.add/update` 直接调 service，而 `GlobalExceptionHandler` **刻意没有 catch-all**
（该文件 `:39-47` 原文：「**没有加 catch-all**：404/405/400 由 Spring 自己发，保留 HTTP 语义」+「故意**不**收
`InvalidDataAccessResourceUsageException`…免得把真 bug 洗成『服务暂时不可用』」）⇒ `IllegalStateException` 一路裸抛成
`HTTP 500`，而 Boot 默认 `include-message=never` ⇒ 响应体里 `message` 是**空的**。
守卫本身是对的（数据确实没写错，IT 证过），但**那句为运营写的话只响亮在日志里**。

🔴 修法照**既有口径**而不是发明新形状：AI 那条链当年就接了（`AiMarketingController:71-76`，批153 落）
⇒ 本批给后台两个方法各补同一道 `catch (IllegalStateException e) → CommonResult.failed(e.getMessage())`；
⛔ **只接 `IllegalStateException`**（放宽成 `Exception` = 把真 bug 洗成 `code:500 操作失败`，正是上面那条既有口径要避免的），
⛔ **不动 `GlobalExceptionHandler`**。判据④ 专门钉这条边界，变异 M4（放宽成 `Exception`）确实红在它。

**读数**（批159，A 档零服务）：新单测 `SmsCouponControllerRejectMessageTest` **4/4**（1.227 s）；🔴 **变异四发 / 存活 0**
（M1 create 丢原话→①、M2 update 丢原话→②、M3 create 压根不接→① `Errors:1`（异常真穿透）、M4 放宽成 `Exception`→④）；
**门禁 344 → 348**（admin 91→95 / 32.451 s）；本批零 IT 改动 ⇒ `baseline_it_combined` 仍 **222 真数**。

**顺带结掉的两格账面**：

1. 🔴 **现库没有历史「两条腿」脏行**（批158 只挡住了以后，这半句当时没有读数）—— 经 `.qoder-tmp/cloud-sql.ps1` 只读问云机 `mall` 库：
   `discount` 列在否 = **1**、`sms_coupon` 总行数 = **6**、`amount IS NOT NULL` = **6**（🔴 这就是阳性对照：同形状能回数，
   所以下面的 0 不是"WHERE 写错了"）、`discount IS NOT NULL` = **0**、两列同时非空 = **0** ⇒ ⛔ **不欠一次性数据修复**；
   同时也意味着**现库一张折扣券都没有** ⇒ §8.6 那句「后台看不见折扣券」在生产数据上还没真发生过。
2. ✅ **跨仓展示面可以直接按「字段恒在、值可为 null」写**：`mall-admin` 本地 `application*.yml` 与 Nacos 侧
   `config/admin/mall-admin-dev.yaml`/`-prod.yaml` **两处都零 `jackson` 配置** ⇒ Boot 默认序列化 ⇒ `discount` 这一格
   **为 null 也会出现在 JSON 里**（静态口径；运行时那一格仍属 🟡，见下）。

⛔ **仍未实测（写明卡在哪一步，不是"忘了"）**：真 `HTTP` 那两格要起 `mall-admin`（D 档），而**值非空**那一支还必须先往**共享 dev 库**
写一张折扣券 = **DML，另一次授权**（§2 口径：DML 不是本会话能自拍的）。⇒ 归"用户放行起服务 + 允许造夹具数据"那一轮，或归跨仓展示面那批在**测试实例**上做。

### 8.8 已实测：**真 HTTP 那一格**（批160 活体读数，⛔ 一个字节都没落库）

§8.7 末那句「⛔ 仍未实测」里的**两小格**已由批160 用 `mall-admin` 一枚 JVM（D 档）当场量掉，取证 `logs/2026-10-04-批160-真HTTP那一格活体与零写入复核.md`：

| 量的是什么 | 运行时读数（23:1x，PID 3132 / StartTime 23:13:20） |
|---|---|
| 后台**列表**读口 `GET /coupon/list?pageSize=10&pageNum=1` | `http=200 code=200`、6 行、🔴 **`discount` 键 6/6 都在**、值 `null`（现库无折扣券） ⇒ §8.7 那条静态口径（"字段恒在、值可为 null"）**升级为运行时成立** |
| 后台**详情**读口 `GET /coupon/{id}` | 键在、值 `null`，且 `amount=10.0` 照旧 ⇒ 回显没有把 `amount` 挤掉（真路径是 `/{id}`，⚠️ 我一开始写成 `/coupon/item/{id}`） |
| 守卫的原话到不到调用方 | `POST /coupon/create` 送 `amount=50 + discount=8.50` ⇒ **`http=200` + `code:500` + 整句原话**（含 `已经在按折扣算钱`、`抵扣金额会被静默忽略`、指路 §8.5）；🔴 **阳性对照**：同一发**不带 token** ⇒ `401 {"message":"缺少后台登录态"}` ⇒ 那句话是**业务层**给的 |
| 「拒在建券之前」在真库上成不成立 | 只读 SQL 前后对照：`sms_coupon` **6 → 6**、`discount IS NOT NULL` **0 → 0**、`name LIKE 'B160%'` **0** ⇒ 逐字不变（IT 之外第二次在真 dev 库上成立） |

🔴 **一条现场教训（已固化进 `docs/testing.md` §53）**：`create` 探针**第一发拿到 `HTTP 400` + Tomcat 的 HTML 错误页** —— 因为 `SmsCoupon` 的三个 `Date` 字段上没有 `@JsonFormat`（`mall-mbg/.../model/SmsCoupon.java:44-64`），我发的 `"2026-10-04 00:00:00"` 走的是 `HttpMessageNotReadableException`，**请求压根没进控制器**。
⇒ **那一发读数全部作废、没写进任何结论**；改成发 epoch 毫秒才拿到上面那行。口径：**非 2xx 且响应体是 HTML ⇒ 判「没测到」，既不能判「守卫没生效」也不能判「守卫生效」**。

⛔ **仍然没实测、且卡在授权那一步**：**值为非空的 `discount` 在真 HTTP 响应里长什么样** —— 现库一张折扣券都没有，要测必须先往**共享 dev 库**写一行 = **DML（另一次授权）**，或改在测试实例上做。
⇒ IT 侧早已在真库真容器证到这一格的**服务层+库层**形状（`discount=9.00` + `amount IS NULL`，§8.6），所以缺的只是 HTTP 序列化那一层，风险面低；跨仓展示面那批按上表口径（**字段恒在、值可为 null**）开工，不需要等这一格。

### 8.9 已落：**C 端「可领券」读口的折扣回显**（2026-10-04 批161 · 零 DDL）—— 含一条被自家变异台推翻的前提

§8.6 给 admin 侧补了折扣回显之后，同一个形状去扫 C 端，先判"两条读口都缺"，**其中一条是误判**，现录以免后来者重踩：

| 读口 | SQL 形状 | 批初判断 | 现证 |
|---|---|---|---|
| `GET /member/coupon/list`（我的券）| `SmsCouponHistoryDao.xml` 的 `getCouponList` = **`SELECT c.*`** + `resultMap=BaseResultMap` | 「resultMap 没映射 discount ⇒ 恒 NULL ⇒ 要补」 | 🔴 **错**：MyBatis 默认 `autoMappingBehavior=PARTIAL`（本仓无任何配置改过）会把 resultMap 未显式映射的列**自动映射**进 `SmsCoupon.discount` ⇒ 迁移库里这一格本来就带得回来。**证据 = 摘掉填充调用后 IT 仍 2/2 绿**（变异 M1 存活） |
| `GET /member/coupon/listByProduct/{id}`（商品页可领券）| `couponMapper.selectByExample` ⇒ **`Base_Column_List`**（批152 刻意不含该列）| 「SQL 没这列 ⇒ 恒 NULL ⇒ 要补」 | ✅ **对**：列不在结果集里，自动映射无从谈起 ⇒ **本批唯一真实修复** |

**为什么这条误判值得进文档**：它的后果是**白加两条 SQL**（每次查"我的券"探一次 `information_schema` + 批取一次），而且一旦加了，判据就会把"这一格靠自动映射"这件事**永久隐去**——下一位再把 `getCouponList` 改成显式列清单时，就没人知道那一格是谁在维持的。⇒ 处置：`list()` **不加**，源码注释写明理由，判据① 反过来钉「⛔ 不许多查」（变异 M1' 加回去 ⇒ 判据红）。

**交付**（`mall-portal`）：🆕 `fillCouponsDiscount(List<SmsCoupon>)` = 探列 + 批取 + 回填的**唯一落点**（把批154 给 `listCart` 写的那份收进来，`fillDiscounts` 改为委托）；接进 `listByProduct`；`CouponListByProductGuardTest` **预防性**补注 `smsCouponDiscountDao` 并 stub 成 0（未迁移形态），⛔ 不给生产码加 null 兜底。

**读数**：新单测 `MemberCouponDiscountReadTest` **5/5**；既有 `CouponListByProductGuardTest` **2/2** 不回退；IT `OrderDiscountCouponIT` **2/2**（两半各加一格「我的券」，无新 `@Test` ⇒ IT 条数不动）；🔴 **第一轮变异 5 发 → 2 发存活（前提错 / 死代码，均已按处置删除并反写判据）；第二轮重建锚点 5 发 → 存活 0**；**门禁 348 → 353**（portal 174→179）；`baseline_it_combined` 仍 **222**。

🔴 **可复用口径（详见 `docs/testing.md` §54）**：判"某一列读不读得回来"要按 **SQL 实际返回哪些列**论 —— `SELECT c.*` + 未声明列 = 自动映射照旧生效；只有**显式列清单**（`Base_Column_List`、`getDetailList` 那种逐列别名）才真的会缺列。这条判断⛔ 不能只靠读 resultMap 下结论，必须由真 MyBatis 的 IT 或变异存活来定。

**🟡→✅ 由批162 关掉的一格**：§8.9 交付时 `listByProduct` 只证到**服务层接点**（桩测），而这条修复的承重层是 **SQL**（缺列的原因是 `Base_Column_List` 不含该列）⇒ 承重层没量过等于没证。
批162 在 `OrderDiscountCouponIT` 两半各加一格（真 MVC + 真 MyBatis + 真 MySQL，列是 IT 自己 `ALTER` 出来的，⛔ 不碰共享 dev 库）：迁移半新建一张**未使用**的 `6.00` 折扣券并挂上 `sms_coupon_product_relation` ⇒ `GET /member/coupon/listByProduct/{商品id}` 的响应里抠出的 discount 集合必须含 `6.00`（配券名阳性对照，防「列表空所以抠不到」）；未迁移半同一端点 ⇒ `code:200` + 券名在 + **响应不出现 `discount`**。🔴 **变异两发 / 存活 0 且红在不同的半**（M1 摘接点 ⇒ 迁移半 `F=1`；M2 摘探列 ⇒ 未迁移半 `Errors:1` = `Unknown column`），IT 条数不动（`baseline_it_combined` 仍 **222**）；夹具的关联行由 `removeAll()` 一并删除，不给同容器的别的 IT 类留残留。
⛔ **仍欠的一格（卡的不是工装而是授权）**：值非空的 `discount` 在**对外服务那枚 JVM** 上的形状 —— 现库零折扣券，活体非空值要先往共享库插一行 = DML，另一次授权。
