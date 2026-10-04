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
- 🔴 **§4 那五项代码侧改动仍未做**（`mall-mbg` 生成件 5 处 / `MarketingCouponBuilder` 放开 `kind=1` / 钱路 `calcPerCouponAmount` 分岔 / 展示面 / 台账）⇒ **折扣券这条链今天仍走不通**（`kind=1` 仍被正确拒）；按 §4 与 §6「单独成批、带判据」。
- 执行台账：`docs/database/schema-changes.md` 第 15 行。取证 `logs/2026-10-04-批147-三件DB变更执行.md`。
