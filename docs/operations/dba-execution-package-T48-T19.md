# DBA 执行包 · `T-48①`（`company`/`company_no` 两列）与 `T-19`（秒杀限购唯一索引换生成列版）

> 🔴 **2026-10-11 03:2x 口径变更（决策 D92，用户当面改授权）**：下面那句「执行权在用户/DBA、我方只出纸面」**已不是现值** —— 数据库操作执行权下放给本会话，条件是**备份先行四步硬序**（当场新做备份 → 只动本仓那枚库且语句先登记 → 结构 `information_schema` + 数据逐表内容 md5/行数双栏验证 → 三格全过才删本次临时件；任一步不过先回滚）。本包正文按纪律**一字不改**（那是出包当时的事实），执行时以 `AGENTS.md` §2 第一条与 D92 为准，位置在批次链 `原收尾清单 09` §5 **批 300**。

> **一句话**：这两件是 M4 之前仅剩的两条**必须由 DBA/用户执行**的表结构动作。本文自带预检、执行、验证、回滚与"不执行会打成什么样"，DBA 不需要读我们的计划树。
> **我方立场（`AGENTS.md` §2）**：⛔ 任何 DDL 的执行权在用户/DBA，我方只出纸面方案与回滚脚本；**本包里的每条 SQL 我方都没有在真实库上跑过**，除 §2.6 与 §1.3 明确标注"本机 dev 库已执行"的那两处。
> **状态（2026-09-28 批59 出包）**：`T-48①` = 脚本与判据已就绪、生产未执行；`T-19` = 设计稿已过一轮（`docs/backend/t19-rebuy-after-timeout-cancel-design.md`），本机 dev 已于批18 执行，生产/其他环境**待送评**。

---

## 1. `T-48①` · `oms_order_return_apply` 追加 `company` / `company_no` 两列

脚本本体：`document/sql/upgrade-return-tracking.sql`（含注释版前置核对）。

### 1.1 🔴 不执行的爆炸半径（**比"只影响退款"大**，逐调用点现证）

MBG 生成的语句面：`mall-mbg/src/main/resources/com/dev/mall/mapper/OmsOrderReturnApplyMapper.xml`
- `:95-98` `Base_Column_List` **末尾就是 `company, company_no`**；
- `:143` 非 selective 的 `insert` 列清单含 `company_no`；`:243` `insertSelective`、`:546` `updateByPrimaryKeySelective` 亦含；`:33` resultMap 含。

| 端点（C 端 `/returnApply/**`，`OmsPortalOrderReturnApplyController`） | 服务实现调用点 | 走哪条语句 | 未迁移库上的表现 |
|---|---|---|---|
| `POST /returnApply/create`（申请售后） | `OmsPortalOrderReturnApplyServiceImpl.java:97` | `insert`（**非 selective**） | 🔴 **必失败**：`Unknown column 'company_no' in 'field list'` |
| `GET /returnApply/list`（我的售后列表，= PC 的 N-3） | 同文件 `:109` | `selectByExample` → `Base_Column_List` | 🔴 **必失败**（列不存在 ⇒ 整条查询抛错） |
| `GET /returnApply/detail/{id}` | 同文件 `:127` | `selectByPrimaryKey` → `Base_Column_List` | 🔴 **必失败** |
| `POST /returnApply/{id}/express`（寄回回填快递单号） | 同文件 `:182` + `:193` | `selectByPrimaryKey` + `updateByPrimaryKeySelective` | 🔴 **先失败在 select**（这一步读回原行） |
| 退款前置门（`alipay.refund.enabled` 那条链） | `PortalPaymentDao.xml:49` 的 `selectRefundContext` | 自定义 select 里点名的就是 `a.company_no` | 🔴 退款时失败（这就是批58 之前一直写的那一格，**它只是半径的一小部分**） |
| 同表去重（"该商品已提交过退货申请"） | `ServiceImpl.java:71` | `countByExample` → `count(*)` | ⚪ 不受影响（正向对照：证明半径来自列清单而不是"整张表不能用"） |
| 后台处理退货 | admin `OmsOrderReturnApplyServiceImpl.java:85` | `updateByPrimaryKeySelective` | ⚪ 仅当 `companyNo` 被赋值才进 SQL；后台处理通常不 set ⇒ 多数路径不炸，但**一旦有人填快递公司/单号就炸** |
| 后台退货**列表**与**详情** | admin `OmsOrderReturnApplyServiceImpl.java` → `OmsOrderReturnApplyDao.xml:7-42`（`getList`）与 `:44-46`（`getDetail`） | `getList` 用**显式列清单**（不含两列）、`getDetail` 用 `ra.*` + resultMap | ⚪ 不失败（`ra.*` 在缺列库上返回 30 列，resultMap 对不存在的列只置 null 不报错）⇒ 这两条是**正向对照**，把半径精确钉在"走 MBG 通用语句的路径"上 |
| 后台删除示例 | admin `:44` | `deleteByExample` | ⚪ 不受影响 |

🔴 **本包顺手更正我方此前的一句口径**：批56/批57/批58 的台账与 `原待拍板与移交件 05` 都写「不执行 ⇒ 退款守卫打到不存在的列」，那句话**半径说小了** —— 真实半径是「C 端申请售后 / 我的售后列表 / 售后详情 / 寄回回填 四条路径在未迁移库上直接失败」。已同步更正 `原待拍板与移交件 05` 与队列。
⚠️ 证据档位：以上全部是**源码级 + 静态 SQL 级**现证（行号可回读），**不是生产运行时读数** —— 生产库我方够不着，因此"生产现在坏了没"这句话本文不作声明；只作条件判断：**只要跑的是这份代码而库未迁移，这四条路径就失败**。

### 1.2 预检（DBA 执行前，期望值已写死）

```sql
-- ① 两列是否已在（期望 0；非 0 说明这库已迁过，直接跳到 1.4 验证）
SELECT COUNT(*) FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'oms_order_return_apply'
   AND column_name IN ('company','company_no');

-- ② 版本与 ALGORITHM 能力（期望 ≥ 8.0.12；本机 dev 实测 8.0.46）
SELECT VERSION();

-- ③ 基线留底（行数 + 表校验，执行后比对）
SELECT COUNT(*) FROM oms_order_return_apply;
CHECKSUM TABLE oms_order_return_apply;
```

### 1.3 执行（表尾追加，不带 `AFTER` ⇒ 走 `ALGORITHM=INSTANT`，不重建表、不锁读）

```sql
ALTER TABLE `oms_order_return_apply`
    ADD COLUMN `company`    varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
        COMMENT '退货快递公司（会员寄回时填）',
    ADD COLUMN `company_no` varchar(64) CHARACTER SET utf8 COLLATE utf8_general_ci NULL DEFAULT NULL
        COMMENT '退货物流单号（会员寄回时填；退款前必须非空）';
```
🔴 刻意**不加索引、不加唯一键、不加生成列**：门是"单行读后判空"，加索引没有收益只有锁窗口。两列**可空**（历史行没有回程单号；"非空"是退款那一刻的业务约束，不是表约束）。

### 1.4 执行后验证（四条，全过才算完）

```sql
SELECT COUNT(*) FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'oms_order_return_apply'
   AND column_name IN ('company','company_no');            -- 期望 2
SELECT COUNT(*), CHECKSUM TABLE oms_order_return_apply;     -- 与 1.2③ 逐字相等（INSTANT 不该动数据）
-- 应用侧真实读法（等价于 Base_Column_List，必须能过）
SELECT id, company, company_no FROM oms_order_return_apply ORDER BY id LIMIT 1;
-- 退款门用的那条例查（PortalPaymentDao.xml:49 的形状）
SELECT a.company_no FROM oms_order_return_apply a WHERE a.id = 1;   -- 允许空结果集，不允许报错
```

🔴 **一条运维细节（批60 用真容器现证，别照着报错文字反推成"只缺一列"）**：未迁移库上 MySQL 只报**第一个**找不到的列 ——
- 走 MBG `Base_Column_List` 的读法报 `Unknown column 'company' in 'field list'`（列清单里 `company` 排在前面）；
- 带别名的退款门那条报 `Unknown column 'a.company_no' in 'field list'`。
所以生产上真报哪一列取决于语句的列序，**看到 `company` 不要以为 `company_no` 是好的**。

✅ **这条风险现在已经能在门禁里被看见**：批60 新增负向夹具 `mall-portal/src/test/java/com/dev/mall/portal/it/UnmigratedSchemaGuardIT.java`（5 条判据）——它起一台**只灌 `mall.sql` + 除 `upgrade-return-tracking.sql` 之外全部脚本**的临时容器，拿**从 mapper XML 现读的产品 SQL**（不手抄）打到两台库上比对：未迁移必报缺列、已迁移必须过，另配"不点那两列的语句在未迁移库上照过"的正向对照。两发变异都有牙：把那份迁移脚本补进负向夹具 ⇒ 同时红 3 条；让正向对照去点那两列 ⇒ 红 1 条。**该类不执行任何 DDL**（§2）。

### 1.5 回滚（🔴 顺序是硬要求）

```sql
-- ① 先在**代码侧**撤掉两处：AlipayRefundServiceImpl.java:80 的门 + PortalPaymentDao.xml:49 的列引用，发布一次
-- ② 再删列（顺序反了 ⇒ 上面 1.1 那四条路径当场全挂）
SELECT id, company_no FROM oms_order_return_apply WHERE company_no IS NOT NULL;   -- 留底
ALTER TABLE `oms_order_return_apply` DROP COLUMN `company_no`, DROP COLUMN `company`;
```

### 1.6 两个看起来能省事、但**不要做**的选项

1. **靠 `alipay.refund.enabled=false` 把风险盖掉** —— 不行：这个开关只挡退款一条，`create`/`list`/`detail`/`express` 四条路径不看它（§1.1）。
2. **代码里加"列存在性探测"自动降级** —— 不做：那是给资金门加一条静默旁路，探测本身还要一次启动期 DDL 读权限；本仓的既定立场是**配置/环境缺东西就 fail-loud**（同 `SA_TOKEN_JWT_SECRET` 无默认值的处理），不做"悄悄兼容"。

---

## 2. `T-19` · 秒杀限购唯一索引换「生成列 + 唯一索引」版（取消后可重买）

设计正文与判据：`docs/backend/t19-rebuy-after-timeout-cancel-design.md`（§3 讲清为什么不是把 `cancelled` 直接塞进索引；§8 是本机 dev 已执行的一手读数）。

### 2.1 一页决策摘要
- **要解决的问题**：现在的唯一键 `(member_id, session_id, product_id)` 把"超时取消后的行"也算占位 ⇒ 会员抢到又超时未付，就**永久买不到这一件**（少卖 + 体验是"抢到过又买不到"）。代码侧批18 已改成"超时取消退资格"（`cancelled=1` 时不再占额度），但**没有唯一键兜底**，并发下有重复购买窗口。
- **要 DBA 拍的只有一件事**：允不允许在这张表上加一个 VIRTUAL 生成列 + 换唯一索引（在线 DDL 窗口与回滚成本）。
- **形状**：`active_flag` = `IF(cancelled=1, NULL, 1)`（VIRTUAL）；唯一索引建在 `(member_id, session_id, product_id, active_flag)`。MySQL 的唯一索引**不约束 NULL** ⇒ 已取消的行可重复存在（每人多条取消记录合法），未取消的仍只许一条。
- **代价**：索引换名 + 一个虚拟列；不增数据页（VIRTUAL 不落行内）；回滚是原路退回，顺序固定。

### 2.2 前置核对（**三条都是"先跑、拿到数再决定"**）
```sql
-- ① 版本：本 DDL 用 5.7 兼容写法（生成列 + 唯一索引），要求 ≥ 5.7.6；
--    🔴 若目标库是 8.0.x 也适用，但请注意我们别处仍按 5.7 语义写（D34：UPSERT 用 VALUES()）
SELECT VERSION();

-- ② 现存索引名与列序（期望看到 uk_member_session_product；名字不同 ⇒ 2.3 第三条要改）
SHOW INDEX FROM oms_seckill_purchase;

-- ③ 🔴 重复行预检：有重复 ⇒ 建唯一索引必失败，必须先由业务清干净（我方不代删数据）
SELECT member_id, session_id, product_id, COUNT(*) c
  FROM oms_seckill_purchase WHERE cancelled <> 1
 GROUP BY member_id, session_id, product_id HAVING c > 1;

-- ④ 生成列是否已存在（期望 0）
SELECT COUNT(*) FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'oms_seckill_purchase'
   AND column_name = 'active_flag';
```

### 2.3 执行（顺序不能反：先建新再删旧，否则中间出现无兜底窗口）
```sql
ALTER TABLE `oms_seckill_purchase`
  ADD COLUMN `active_flag` tinyint
      GENERATED ALWAYS AS (IF(`cancelled` = 1, NULL, 1)) VIRTUAL
      COMMENT '限购兜底唯一键用：NULL=已超时取消可重买，1=仍占位' AFTER `cancelled`;

ALTER TABLE `oms_seckill_purchase`
  ADD UNIQUE KEY `uk_member_session_product_active`
      (`member_id`, `session_id`, `product_id`, `active_flag`)
      COMMENT '限购兜底：同一会员同一场次同一商品最多一条【未超时取消】的记录';

ALTER TABLE `oms_seckill_purchase` DROP INDEX `uk_member_session_product`;
```

### 2.4 验证
```sql
SHOW INDEX FROM oms_seckill_purchase WHERE Key_name = 'uk_member_session_product_active';  -- 期望 4 行（四列）
SELECT COUNT(*) FROM information_schema.columns
 WHERE table_schema = DATABASE() AND table_name = 'oms_seckill_purchase' AND column_name = 'active_flag';  -- 期望 1
-- 语义抽测（DBA 若愿意可在测试库做）：同一 (member,session,product) 插两条 cancelled=1 ⇒ 应成功；
-- 插两条 cancelled=0 ⇒ 第二条应报 Duplicate entry
```

### 2.5 回滚（逆序）
```sql
ALTER TABLE `oms_seckill_purchase` ADD UNIQUE KEY `uk_member_session_product` (`member_id`,`session_id`,`product_id`);
ALTER TABLE `oms_seckill_purchase` DROP INDEX `uk_member_session_product_active`;
ALTER TABLE `oms_seckill_purchase` DROP COLUMN `active_flag`;
```
🔴 回滚后代码要退回"取消即永久失格"的旧语义 ⇒ 回滚不是免费的，要连带一次代码发布（批18 的那部分行为）。

### 2.6 我方已执行过的那一份在哪（送评时要带上）
- **本机 dev 库 `mall` 与 T0 冒烟库 `mall_t0` 已于批18（2026-09-23）执行**，读数与四对判据（含 45/45 那次 IT）在 `logs/2026-09-23-批18-T19甲档实施-超时取消退资格与索引放开.md`；`docs/database/schema-changes.md` 第 7 行也记了这两库。
- ⇒ **未执行的差集 = 生产 + 任何其它环境**。这正是本包要推平的那一段。
- ⚠️ 档位声明：上述"已执行"是**当时那两库的运行时读数**；本文对生产不作任何现状声明（我方无访问权）。

---

## 3. 建议的先后与窗口
1. **`T-48①` 优先**：它决定四条用户可走的路径能不能跑，且 `INSTANT` 加列几乎无窗口成本。
2. **`T-19` 随后**：它要建/删索引，建议放业务低峰；两件互相独立，任一件回滚不牵连另一件。
3. 两件都**不要和应用发布同一时刻做**：`T-48①` 的回滚顺序要求"先回滚代码再删列"，所以发布与 DDL 之间留一个可观察窗口。

## 4. 签字位（执行者填，我方不代填）
| 项 | 库/实例 | 预检读数（1.2 / 2.2 各条） | 执行时间 | 执行人 | 1.4 / 2.4 验证读数 | 回滚脚本放置位置 |
|---|---|---|---|---|---|---|
| `T-48①` | | | | | | |
| `T-19` | | | | | | |

---

## 5. 已核环境的现库读数（批61，2026-09-28 18:0x，**全只读、零 DDL**）

🔴 **实例身份先钉住**（`AGENTS.md` §6 第 6 条：反向结论必须带身份）：本节所有读数量在**云机那枚 `mall-mysql` 容器里的 `mall` 库**上，它就是 09-24 18:5x 之后四枚服务实际连着的那枚库（经 `mallcloud` 隧道的 `localhost:3307`）。版本 `SELECT VERSION()` = **8.0.27**、`mall` 库表数 **79**。⚠️ 本文 §1.2/§2.6 里那句「本机 dev 实测 MySQL `8.0.46`」**不是这枚库**，是 09-24 之前那套本机容器库（`AGENTS.md` §3.9：本机 `mall-*` 旧容器数据已不再更新）⇒ 两处版本号并存是对的，别当成矛盾。

| 预检项 | 命令（原文照 §1.2 / §2.2） | 云机 dev 库读数 | 判读 |
|---|---|---|---|
| `T-48①` ①「两列是否已在」 | `information_schema.columns … column_name IN (company,company_no)` | **2** | 🔴 **非 0 ⇒ 这枚库已迁过，按 §1.2 括注直接跳到 §1.4 验证**，不再执行 1.3 |
| `T-48①` ② 版本能力 | `SELECT VERSION()` | `8.0.27` | ≥ 8.0.12 ⇒ 真要执行时 `ALGORITHM=INSTANT` 可用（本库用不上） |
| `T-48①` ③ 基线留底 | `COUNT(*)` / `CHECKSUM TABLE` | 23 行 / `2598546320` | 供生产执行前后比对；⚠️ 与 §7 台账里本机那两枚（22 行 `2694049927`、`mall_t0` 21 行 `416225462`）**是三枚不同实例的不同读数**，不许互相覆盖 |
| `T-19` ② 索引名与列序 | `information_schema.STATISTICS` | `uk_member_session_product_active`（NON_UNIQUE=0，四段 `member_id→session_id→product_id→active_flag`）；**旧名 `uk_member_session_product` 命中 0** | ⇒ 换索引这件事在这枚库上**已完成**，§2.3 那条「先建新再删旧」无需重做 |
| `T-19` ③ 重复行预检 | `… WHERE cancelled <> 1 GROUP BY 1,2,3 HAVING c>1` | **0 行** | 建唯一索引的前提在场（本库已建成，等于二次确认） |
| `T-19` ④ 生成列 | `information_schema.columns … active_flag` | **1**（`tinyint` / `VIRTUAL GENERATED`）；表 6 行、其中 `cancelled=1` **5** 行、`active_flag IS NULL` **5** 行 | 生成列语义逐字对得上（取消行 `active_flag` 为 NULL ⇒ 不占唯一键） |

### 5.1 顺手把整个结构变更台账核了一遍（不止这两件）

把 `docs/database/schema-changes.md` 的 8 行逐条打到这枚云机 dev 库上数对象（只读）：`oms_seckill_purchase` 1 表/旧唯一键 0、`oms_seckill_stock_audit` 1 表 + `idx_seckill_audit_goods` 1、`pms_comment` 两列 2 + `uk_order_item`/`idx_member_id` 都在、`oms_order_return_apply` 退款三列 3 + `uk_refund_trade_no` 1、秒杀场次种子 **47** 行、`pms_es_sync_fail_log` 表 1 / **10** 列 / **3** 索引。⇒ **dev 侧八条全在迁后形态，无欠账**。

🔴 **本节的实际用处 = 把差集钉小**：这两件 DDL（以及台账第 7、8 行）在**我方能够着的任何环境里都已经执行完**，剩下的唯一一段是**生产库与任何其它环境**，而那一侧我方无访问权 ⇒ 本包的 §1/§2 从「待执行」降格为**「待递送」**：DBA 只需按 §1.2/§2.2 在**目标环境**跑那三条预检，非 0 就说明那枚库也早迁过、直接跳验证；为 0 才走 §1.3/§2.3。
⚪ 本节不改动 §1.3/§2.3 的任何 SQL 原文，也不改动 §4 签字位（那栏只有执行者能填）。取证日志 `logs/2026-09-28-批61-两件DDL的现库差集读数与dev侧结案.md`。

### 5.2 复核追记（批234，2026-10-07 23:0x，全只读、零 DDL）

用户令「生产 DDL 完成这些」⇒ 本批把「生产 DDL」集群的四件在**唯一可达的云机 dev 库**（同 §5 那枚 `mall-mysql` / `mall`）复核了一遍，读数（`ssh -o ClearAllForwardings=yes mallcloud 'sudo docker exec -i mall-mysql sh -c …mysql…'`，information_schema 计数）：

| 件 | 读数 | 判读 |
|---|---|---|
| `T-48①` 两列 | `information_schema.columns` 数到 **2** | 迁后形态，维持 §5 结论 |
| `T-19` 生成列 + 索引 | `active_flag` **1**；`uk_member_session_product_active` 四段 **4**；旧名 `uk_member_session_product` **0** | 迁后形态 |
| 🔴 **同上 · 本机判据库（`cm-mysql` 的 `mall`）复量**（2026-10-11 批300，只读 `information_schema`） | `active_flag` = `tinyint VIRTUAL GENERATED`，表达式逐字 `if((cancelled = 1),NULL,1)`；`uk_member_session_product_active` 四段 `NON_UNIQUE=0`（`member_id,session_id,product_id,active_flag`）**在**；**旧名命中 0**；表 **8** 行 / `cancelled=1` **5** 行 / `active_flag IS NULL` **5** 行（语义逐字相符）⇒ 三步 DDL（加生成列 → 建新键 → 删旧键）**三步都在**，`dev` 与判据库两侧**零待执行** | 迁后形态（本批**零 DDL**：没有触发对象 ⇒ 未做备份、未发语句） |
| `pms_es_sync_fail_log`（台账第 8 行） | **10** 列 / **3** 个索引名（PRIMARY + `idx_status_create` + `idx_product_status`） | 在位 |
| `pms_comment_ai_fail_log`（台账第 17 行） | **11** 列 / **3** 个索引名（PRIMARY + `idx_status_create` + `idx_comment`）；`status='PENDING'` **0** 行（无未重放欠账） | 在位 |
| 库表数（参考值） | **85**（§5 批61 时是 79；其间 +`pms_comment_ai_fail_log` 等，非本批改动） | 现值存照 |

⇒ **四件对象在可达侧零欠账**；「生产 DDL」唯一剩下的动作仍是**生产库执行**（我方无通道，包 §1/§2 预检→执行→验证→回滚全文已备）。本集群里的代码件 **P-41 写侧候选②（删券置失效）** 已由批234 落码并判掉（零 DDL，见 `logs/2026-10-07-批234-P41写侧候选②与T46排期.md`）。
