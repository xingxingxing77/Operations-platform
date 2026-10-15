# `T-48` 甲档方案：退款前置再加一道「退货已寄回」的证据（纸面三件套之②）

> 状态：**已实施**（2026-09-24 00:1x，用户明确授权）。
> - ✅ **DDL 已执行：仅本机 dev 库 `mall`**（§3 的两列，`rc=0`）。🔴 **生产/其他环境仍未执行**，执行权归用户/DBA。
> - ✅ **代码已落地**：`RefundContext.companyNo` + `selectRefundContext` 加列 + `AlipayRefundServiceImpl` 的守卫（§4.1）、
>   C 端 `POST /returnApply/{id}/express`（§4.2a）、后台 `OmsUpdateStatusParam.companyNo` 补录（§4.2b）、
>   `mall-mbg` 手工 5 处、新增 `document/sql/upgrade-return-tracking.sql`、四个 IT 夹具的 `SCHEMA_SCRIPTS` 各加一份。
> - ✅ **判据**：§6 的 3 条进网（`RefundStatusGateTest` 3→6）+ 一条端到端 IT（`RefundChannelLocalIT` 6→7，唯一能证 `selectRefundContext` 真把列读进上下文的）；变异 M1/M2 各咬一条。
> - 读数：门禁 **93 → 96**、IT 合跑 **79 → 80**。
> 来源：用户 2026-09-22 14:1x 批复 `T-45` 修复时点名要求「退货物流单号校验 + 物流签收状态回调确认」双重保障；
> 用户 2026-09-23 15:5x 拍板 ⑦：**只做①「退货物流单号非空」，②「签收确认」交运维流程、不进代码**。
> 🔴 **批19 开工第一动作现证：① 的前提在本仓不成立** —— 退货申请表**没有**物流单号列（三处读数见 §2）。
> ⚠️ 队列与 `plan/03-前端两仓-H5与后台.md:44` 里「本仓有 `company_no`」那句转述**来自上游 mall 项目、对本仓不成立**（§2）。

## 1 现状（逐字现证）

| 事实 | 出处 |
|---|---|
| 退款路径**唯一**的业务门是「申请单 `status` 必须 = 2 已完成」，退款金额不得超过订单实付 | `mall-portal/.../service/impl/AlipayRefundServiceImpl.java:70-82` |
| `status` 的权威语义（建表注释）：`0->待处理；1->退货中；2->已完成；3->已拒绝` | `document/sql/mall.sql:760` |
| 后台把申请推到 `status=2` 时会**服务端写** `receive_time = now()`，`receive_man`/`receive_note` 取入参（可为空） | `mall-admin/.../OmsOrderReturnApplyServiceImpl.java:63-69` |
| 后台提交参数里**没有**任何物流单号字段 | `mall-admin/.../dto/OmsUpdateStatusParam.java:14-31` |
| 后台退货详情页 `receiveMan` 默认值就是写死的 `'admin'`，即「谁收的货」这一格天然是形式值 | `mall-admin-web/src/views/oms/apply/applyDetail.vue:12-21` |
| 退款发起权在后台（`POST /returnApply/{id}/refund`），执行在 `mall-portal` 经 Feign 内部接口 | `mall-admin/.../controller/OmsOrderReturnApplyController.java:81-87` |
| C 端申请退货只收「退货人/电话/原因/描述/凭证」，金额与商品快照一律服务端覆盖 | `mall-portal/.../domain/OmsOrderReturnApplyParam.java:14-47`、`OmsPortalOrderReturnApplyServiceImpl.java:44-88` |

⇒ **现状的可被利用面**：后台把一条**从未寄回、也没有任何物流凭据**的申请推到 `status=2`，退款门就开了。
钱出去时，「货是否在回程上」这件事在系统里**零证据**。

## 2 为什么 ① 现在落不下去（前提不成立的三处读数）

| 读数 | 命令/出处 | 结果 |
|---|---|---|
| 仓库建表 | `document/sql/mall.sql:749-778` | `oms_order_return_apply` 建表 **30 列**，**无** `company` / `company_no` |
| 本机 dev 库实查 | `docker exec mall-mysql mysql -uroot -p1234 -N -e "select column_name from information_schema.columns where table_schema='mall' and table_name='oms_order_return_apply' order by ordinal_position"` | **30 列**，与仓库建表逐列一致，**同样无** 这两列 |
| 全仓代码 | `grep -r "company_no\|companyNo\|pass_time\|passTime" --include=*.java --include=*.xml --include=*.vue --include=*.ts --include=*.js --include=*.sql E:\java-agent` | **0 命中**（除 `plan/`、`logs/` 里那几句转述本身） |
| 全库物流列 | `information_schema` 按 `column_name like '%company%' or '%delivery%'` | 只有 `oms_order` 的 `delivery_company`/`delivery_sn`/`delivery_time`（**发货腿**）与 `oms_order_return_apply.company_address_id`（收件地址，不是回程单号） |

⇒ 「退货物流单号非空」这个门**没有可读的字段**。要落它，必须先建列（DDL，§3）+ 建填写入口（§4.2）。
🔴 队列 `plan/automation-queue.md` 的 `T-48` 条目与 `plan/03-前端两仓-H5与后台.md:44` 都写着「本仓有 `company_no`」——
那是**上游 mall 项目较新表结构**的转述；本仓这张表用 `receive_man/receive_note/receive_time` 表达「收货」，
没有回程单号这一维。**本轮按纪律不改 `plan/` 历史行**，更正只落本文件 §2 + 队列状态头 + 本批日志。

## 3 甲档的 DDL（执行者必读；我方不代跑）

```sql
-- 3.1 两列追加在**表尾**（不带 AFTER）：MySQL 8.0 上可走 ALGORITHM=INSTANT，不重建表
ALTER TABLE `oms_order_return_apply`
  ADD COLUMN `company`    varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
      COMMENT '退货快递公司（会员寄回时填）',
  ADD COLUMN `company_no` varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
      COMMENT '退货物流单号（会员寄回时填；退款前必须非空）';
```

🔴 **三条前置核对**：
1. **两列都必须可空**：历史行没有回程单号（实测本机 dev 库 **22 行**；仓库 `mall.sql` 的种子是 **21 行**），
   `NOT NULL` 会直接失败；「非空」是**退款那一刻**的约束，不是表约束。
2. **不加索引、不加唯一键、不加生成列**：这个门是**单行读后判空**，不参与任何查询条件 ⇒ 零索引改动也就**没有回滚窗口**（对照 `T-19` 那种「索引退不干净」的窗口）。
3. **执行前先确认列不存在**（幂等）：
   `SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='mall' AND table_name='oms_order_return_apply' AND column_name IN ('company','company_no');` ⇒ 期望 **0**。

## 4 代码改动面（**本批一行不改**，落地批实施）

1. **上下文与守卫（`mall-portal`）**：
   - `domain/RefundContext.java` 加 `private String companyNo;`
   - `resources/dao/PortalPaymentDao.xml#selectRefundContext` 的 SELECT 加一列 `a.company_no companyNo`
   - `service/impl/AlipayRefundServiceImpl.refund(...)` 加一道门：
     ```java
     if (context.getCompanyNo() == null || context.getCompanyNo().isBlank()) {
         Asserts.fail("退货物流单号为空，不能退款");
     }
     ```
   🔴 **位置固定**：排在「已退成功」幂等短路（`AlipayRefundServiceImpl.java:73-75`）**之后**、`bindRefundTrade`（`:83`）**之前**。
   - 放短路之后：已退成功的申请被重复查询时要照旧直接返回，不能被单号门打死（判据③钉这一条）；
   - 放 `bindRefundTrade` 之前：**与状态门同一条纪律** —— 否则「落了幂等号又被挡」，下一次重发会撞上 `refund_trade_no IS NULL` 的条件更新返回 0 行，
     被读成「正在处理中」，把「材料没齐」这个可解释的拒绝变成一条说不清的状态。
2. **填写入口（两处，推荐 (a) 为主、(b) 仅兜底）**：
   - (a) **C 端会员填**：`OmsOrderReturnApplyParam` 加 `company`/`companyNo` + 新端点（如 `POST /returnApply/{id}/express`），
     校验照抄 `OmsPortalOrderReturnApplyServiceImpl.create` 的三条既有约束：**归属（`member_username` 与登录态比对）+ 状态必须是 1（退货中）+ 单号非空白**。
   - (b) **后台兜底录入**：`OmsUpdateStatusParam` 加 `companyNo`，`OmsOrderReturnApplyServiceImpl.updateStatus` 的 `status==2` 分支写它。
   - 🔴 队列口径明确**不许**「用后台手工点一下已签收糊过去」⇒ **只做 (b) 等于把第二道证据退化成第三个管理员动作**，不满足批复原意；(b) 只作 (a) 的补录口。
   - `mall-admin-web/src/views/oms/apply/applyDetail.vue` 详情页加单号展示/录入（该仓开工前先 `git status`，09-23 已三次实锤有并发写手）。
3. **文案同步**：`docs/api/payment-refund.md` §4「四道门」表（现在 ③ = `APPLY_FINISHED=2`，行 `:59`）要补第 ⑤ 道门，
   并把 `mall-admin-web/src/apis/returnApply.ts:48-51` 的注释从「只有 `status=2`（已完成）才允许退款」改成「`status=2` **且** 退货物流单号非空」。
4. **两处「形状」文件要一起改**（照 `T-19` 甲档的先例）：
   - 新增 `document/sql/upgrade-return-tracking.sql`（§3 的两条 `ALTER` 原文 + 「已有库升级路径归 §3、执行归用户/DBA」的注释）；
   - `document/sql/mall.sql:749-778` 的全量建表补上这两列（**只动这一张表**，别顺手重排别的表）。
5. **`mall-mbg` 加字段要手工补 5 处**（`docs/database/schema-changes.md:21` 的既有约定，**不许跑全表 MBG 重生成**）：
   `OmsOrderReturnApply` model 字段 + `OmsOrderReturnApplyMapper.xml` 的 `resultMap`、`Base_Column_List`、`insert`、`insertSelective`、`updateByPrimaryKeySelective`；
   改完 `mvn -o install -pl mall-mbg`（🔴 下游 JVM 全停才 install，Windows 换 jar 会让在跑的 JVM 懒加载 `ClassNotFoundException`）。

## 5 回滚脚本（顺序固定）

```sql
ALTER TABLE `oms_order_return_apply` DROP COLUMN `company_no`;
ALTER TABLE `oms_order_return_apply` DROP COLUMN `company`;
```

🔴 **先回滚代码、再删列**（顺序不能反）：`selectRefundContext` 一旦 SELECT 一个不存在的列，**整条退款链路直接抛 SQL 异常**（比没这道门更坏）。
- 止血的第一手段是**把守卫那一行摘掉**（§4.1 的 `if` 块），无需碰表结构；两列留着不影响任何既有行为。
- 删列本身**无窗口**（无索引、无生成列、无外键），但会丢已录入的单号 ⇒ 删前先 `SELECT id, company_no FROM oms_order_return_apply WHERE company_no IS NOT NULL;` 留底。

## 6 判据形状（落地批必须一起进网；🔴 本批只写不跑，上限 3 条）

落点：`mall-portal/src/test/java/com/dev/mall/portal/RefundStatusGateTest.java`（现有 3 条，DAO/通道皆手写桩、零中间件），
复用它的 `StubDao` / `RecordingChannel`，只给 `RefundContext` 补 `companyNo` 的构造。

1. `emptyTrackingNumberIsRejectedBeforeBindingIdempotencyKey` —— `status=2` + `companyNo` 为 `null` **与** `"  "`（空白串，同一方法两个入参）：
   抛 `ApiException` 且文案含「物流单号」，`dao.bindings == 0`，`channel.refundCalls() == 0`。
   🔴 空白串那一半不能省：只判 `null` 的实现会漏掉「填了一串空格」。
2. `trackingNumberPresentReachesTheChannel`（**阳性对照**）—— `status=2` + `companyNo="SF1234567890"`：
   落号恰好 1 次、通道被叫恰好 1 次。缺这一半，判据①的「被挡」可能只是链路本身坏的。
3. `alreadyRefundedShortCircuitIsNotBlockedByTrackingGate`（**顺序**）—— `refundStatus=1`（已退成功）+ `companyNo=null`：
   必须走幂等短路直接返回上下文、**不抛异常**、`bindings == 0`。它钉的是「守卫排在短路之后」，
   防止后来人把 `if` 挪到方法最前面，让已退成功的申请查一次就报「物流单号为空」。

**变异证明（落地批执行）**：① 摘掉 `if` 块 ⇒ 判据① 必须红；② 把 `if` 块挪到 `refund()` 第一行 ⇒ 判据③ 必须红。两处各咬一条才算判据有效。

## 7 未验边界（照实写，别当成已核）

- ⚪ **本批零 DDL 执行、零代码改动**：§3 的 DDL 文本按本仓 MySQL `8.0.46`（批18 实测版本）与仓库既有 `varchar(64) + utf8_general_ci` 写法写，**没有实跑过**；
  两列追加在表尾不涉生成列/索引，风险低，但仍属「未验」。
- ⚪ **(a) 那个 C 端端点的具体形状未读全**：本批只读了 `create` 的三条约束作为照抄模板，端点路径/HTTP 方法/前端接线位置都要在落地批现读现定。
- ⚪ **②「物流签收状态回调」不在本方案内**（拍板 ⑦：交运维流程）。本方案落地后，「货是否真收到」仍只有
  「后台点 `status=2`」+「一个手工录入的单号」两道**人工**证据，**不等于第三方签收事实**——不许拿本方案冒充「双重保障已完成」。
- ⚪ `plan/03-前端两仓-H5与后台.md:44` 与本文件 §2 点名的队列条目那两句错误转述，**本批未改**（`plan/` 历史行按纪律不动），只在本批日志与队列状态头留更正。

---

## 🔴 落地后补记：退货处理的「状态门 + 事务」（MO-M11 工单 11-2，2026-10-15，提交 `aad4112b`）

本文件设计的是「物流签收证据」那条链；**另一处**与退货直接相关的写口在本批被补齐：

- **缺陷**（卡 `Plan1/cards/M11` 工单 11-2 点名）：`OmsOrderReturnApplyServiceImpl#updateStatus` 走
  `returnApplyMapper.updateByPrimaryKeySelective(returnApply)` —— **只按 id 的无条件覆盖**：已处理的申请单
  （已确认/已完成/已拒绝）能被**再次改写**，重复调用还会把 `handle_time` / `receive_time` 刷成新时刻。
- **改法**：加 `@Transactional`；末段改 `OmsOrderReturnApplyExample`（`id AND status = 0`）+
  `updateByExampleSelective`（条件更新，形态照 `PortalPaymentDao.xml:14-22`）。`else { return 0; }`（非法状态）
  与三个分支的字段写法**一律未动**。
- **判据**：`OmsReturnApplyGuardIT`（`mall-admin`）5 格 —— 待处理可处理 / **已处理 0 行且整行不变** /
  **重复调用 0 行且不刷新 `receive_time`** / 非法状态 0 行 / 正向对照（另一张待处理单确实能处理）。
  三拍读数：首红两格（各 `expected: 0 but was: 1`）→ 首绿 5/0/0/0 → 变异（摘 `status = 0`）2 Failures + 还原 sha256 全等。
- ⚠️ **边界**：本工单只补「状态门 + 事务 + 幂等」，**不含**签收证据链的任何改动（本文件 §3 的 DDL 与
  「第三方签收事实」那条边界照旧）；工单 11-2 对应的注册表动作 `handle_return_apply` 的 `enabled`
  **未翻**（卡要求先跑 8.13 十条横门）。
