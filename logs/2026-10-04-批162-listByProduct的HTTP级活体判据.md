# 批162 · `listByProduct` 的 HTTP 级活体判据（关掉批161 欠的那格 🟡 · 零生产码改动 · C 档单类 IT）

- 时间：2026-10-04 23:4x ~ 23:5x（+08:00；关键 mtime：IT 首跑编译错 23:5x、跑绿那一枪日志 40.75 s、变异台 23:5x、门禁 `Finished at 2026-10-04T23:57:19`）
- 档位：C 档单类 IT（Testcontainers 自起自收）；⛔ 零生产代码改动、零 DDL、零共享库写入
- 并行：`plan/.automation.lock` 照旧不动（批157 会话的，22:04:23 起未刷，已超 90 分钟——**是否判僵尸归用户**），取空号 162

## 1. 现象 / 待验的那格

批161 交了本仓侧唯一那条真实修复：`listByProduct`（商品详情页「可领券」）补上守卫式折扣回显——因为它走 `selectByExample ⇒ Base_Column_List`，列**根本不在结果集里**，自动映射救不了它。

但那批自己在 §5 三分法里留了一格 🟡：**"桩测证的是服务层接点，SQL + MVC 那一层没量过"**。批161 之后紧接着要判断的正是这件事——那一层是这次修复的**承重层**（缺列的原因是 SQL，不是 Java），所以不量就等于没证。

⚠️ 走真 HTTP（D 档起 JVM）那条路量不到：现库一张折扣券都没有（批159 对账），要让它带出非空折扣必须先往**共享 dev 库**写一行 = **DML，另一次授权**。⇒ 本批改走**测试容器**：IT 自己 `ALTER` 出来的那一列 + 自己插的夹具，⛔ 不碰共享库。

## 2. 排查过程

① 先看这枚 IT 已有的形状：`OrderDiscountCouponIT` 两半（未迁移 / 迁移）+ `mockMvc` + 真会员登录态 + `newDiscountCoupon()` 夹具（建券同时发一条 `use_status=0` 的领取记录）。⇒ 要加 HTTP 级判据，缺的只有一件：**商品关联**。

② `listByProduct` 的前置（读 `UmsMemberCouponServiceImpl:228-265`）：先从 `sms_coupon_product_relation` / `sms_coupon_product_category_relation` 攒 `allCouponIds`，**空就 `:252` 直接 return 空表**——这正是批161 判据④ 踩过的那个坑（空关联表 ⇒ 恒真假绿）。⇒ 本批夹具必须真插一条关联行，并**收尾删掉**（⛔ 不给同一容器里的别的 IT 类留残留）。

③ 加两格（各在一个半里，⛔ 不新建 `@Test` ⇒ IT 条数不动）：
- **迁移半**：新建一张**未使用**的 `6.00` 折扣券 + `grantToProduct` ⇒ `GET /member/coupon/listByProduct/{商品id}` ⇒ 把响应里所有 `"discount":x` 抠成集合，断 `contains("6.00")`；配"券名必须在响应里"的阳性对照（否则抠不到值可能只是列表空）。
- **未迁移半**：同一端点 ⇒ 断 `code:200` + 券名在 + **响应不出现 `discount`**。这一条钉的是"回显不许把未迁移库上的每一次翻页打成 `Unknown column`"。

④ 两次自伤（都在编译阶段就被抓住，没进读数）：ⓐ 忘了 `ArrayList`/`List` 的 import ⇒ `COMPILATION ERROR ... 找不到符号 类 ArrayList`；ⓑ 一次 Edit 把 `private String token() throws Exception {` 的首行并到了同一行（能编译但难看，同批修回）。

⑤ 🔴 **两发变异专打新加的这两格**（基线自证先行 `2/2 rc=0 / 40.75 s`）：
| 变异 | 结果 |
|---|---|
| M1 摘掉 `listByProduct` 的回显接点 | **红**，`Failures: 1`，红在 `discountCouponDeductsByPercentAndAllocatesAcrossItems`（迁移半 ④ 抠不到 `6.00`）|
| M2 摘掉探列条件（未迁移也去引用该列）| **红**，`Errors: 1`，红在未迁移半 ⇒ 正是预期的 `Unknown column` 形状（异常冒出来，`code:200` 断言先炸）|

## 3. 交付物

**生产码零改动**（`mall-portal/.../service/impl/UmsMemberCouponServiceImpl.java` MD5 全程 `5e1fc134dc25c8d39cf02d3c46803fd4` 不变）。动的是 `mall-portal/src/test/.../OrderDiscountCouponIT.java`：

| 落点 | 形态 |
|---|---|
| `productIdOfFixtureSku()` | 由夹具 SKU（`163`）反查商品 id（⛔ 不硬编码商品 id，容器库里的种子才作准）|
| `grantToProduct(couponId, productId)` | 往**测试容器**的 `sms_coupon_product_relation` 插一条关联（`INSERT … SELECT` 带出 `product_name/product_sn`）——这是 `listByProduct` 唯一能拿到券的前置 |
| `removeAll()` | 🆕 加一条 `DELETE FROM sms_coupon_product_relation WHERE coupon_id BETWEEN …`（⛔ 别把夹具留给别的 IT 类）|
| 两半各一格 | 见 §2③ |

## 4. 一手读数

- **IT `OrderDiscountCouponIT` 2/2**（`Tests run: 2, Failures: 0, Errors: 0, Skipped: 0` / **40.75 s** / `BUILD SUCCESS`；⛔ 无新 `@Test` ⇒ **`baseline_it_combined` 仍 222 真数**）。报告落盘 `mall-portal/target/surefire-reports/TEST-com.dev.mall.portal.it.OrderDiscountCouponIT.xml`。
- 🔴 **变异两发 / 存活 0**：M1 ⇒ 迁移半 `F=1`；M2 ⇒ 未迁移半 `E=1`（`Unknown column` 那一族）。还原核：生产文件 MD5 未变、`MUTANT` 残留 **0**（脚本 `finally` + `assert md5==BASE`）。
- **门禁 353 不回退**（`mvn -o test` / `MVN_EXIT=0` / **37.483 s** / `Finished at 23:57:19` / `F=0 E=0 S=0`；逐模块 `32+0+95+37+179+0+10` = 353 求和自证）⇒ 本批只动测试码，门禁条数不动是预期。
- **零共享库写入自证**：本批所有 `INSERT` 都走 `MallMysqlContainer`（测试容器），云机 dev 库一个字节都没动；云机七件与本机 `mall-minio` 保持在位，未起 JVM（Testcontainers 自起自收）。

## 5. 三分法

- ✅ **已实测**：`listByProduct` 的 HTTP 级形状（迁移半真带出 `discount: 6.00`）＋未迁移形态安全（同一端点 200 且不出现该键）；两发变异各有牙且红在**不同半**；IT 条数与门禁条数都按预期不变。
- ✅ **批161 那格 🟡 正式关闭**：`logs/2026-10-04-批161-…md` §5 写下的「桩测证服务层接点、SQL+MVC 那一层没量过」由本批补上，方式 = 测试容器 + 真 MVC，⛔ 不需要 DML 授权。
- 🟡 **仍在台账上的相邻格**：**值非空的 `discount` 在真 HTTP（走共享 dev 库那台服务）里的形状**——本批量的是 **IT 里的真 MVC + 真 MyBatis + 真 MySQL**，不是那枚对外服务的 JVM。这一格仍卡在 **DML 授权**（现库零折扣券，要活体非空值就得造一张）。⇒ 归用户点头那一轮；⛔ 本批没有为了绿去往共享库插行的动作。
- ⚪ **非代码问题（照实记）**：编译期两次自伤（缺 `ArrayList/List` import；一次 Edit 把方法首行并到同一行），都被编译器和当场复读抓住，没有一个进读数。
