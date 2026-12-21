# DBA 执行包 · `T-53`（新建 `ums_member_ai_preference` —— 会员 AI 跨会话偏好表）

> **一句话**：M4 的 AI 线里**唯一新增**的一张表。它是 D43「跨会话记忆归会员域」那条红线**落地的前提** —— 没有这张表，会员跨会话偏好只能塞进 checkpoint 或 Redis，两者都被 D43 明确否决。
> **我方立场（`AGENTS.md` §2 + 卡·批67）**：⛔ 建表属 DDL，**执行权在用户 / DBA**。本包由开发方出，**一条 `CREATE`/`ALTER` 都没有在真实库上执行过**（只读预检跑过，读数见 §2 与 §4）。
> **状态（2026-09-29 批67 出包）**：脚本与判据已就绪，**dev / 生产都未执行**；签字位空着。批67 同时明令**不写任何 mall-ai 代码、不接记忆功能** —— 表没建之前，记忆那条链一行都落不了地。
> **脚本本体**：`document/sql/upgrade-member-ai-preference.sql`（预检 / 建表 / 验证 / 回滚四段自包含，DBA 不需要读计划树）。

---

## 1. 红线回溯：这四条为什么必须落成这张表

每一条都指回 `docs/decisions.md` 的 **D43**（2026-09-22 架构裁决），并给出"不做会怎样"。

| # | 红线（D43 原文位置） | 本表怎么承接 | 不做的后果 |
|---|---|---|---|
| ① | **第 5 条**：跨会话＝会员域，「**唯一新增** `ums_member_ai_preference`」 | 本表就是那个"唯一新增" | 跨会话偏好只能进 checkpoint 或 Redis ⇒ 前者被固进每个快照重放（陈旧画像永生）、后者在本仓是可回收会话库（`FLUSHDB` 是常规动作） |
| ② | **第 5 条**：「降级为空画像」＋「**不存敏感项**」 | 列清单只有四件（`member_id` / `preferences` / `update_time` / `delete_status`），**画像列一律不进本表**；§3.1 有可执行判据 | 表会退化成"第二份用户画像" ⇒ 与既有 `ums_member_statistics_info` / `ums_member_tag` 双真相，且把敏感项复制进一个 AI 组件可写的表 |
| ③ | **第 5 条**：「**提供自助清除**」 | `delete_status` 软删位 + 脚本 §3.5 的可执行清除形状（语义三条写死，不留"以后再定"） | 会员无法撤回自己的偏好数据 ⇒ 隐私面缺口 |
| ④ | **第 6 条**：「`member_id` 只从票取、**参数不参与授权判定**」 | 表以 `member_id` 为唯一键；读写口不接受调用方传 `memberId` | 直接复制 BUG-B1 那轮定性过的横向越权面 |
| ⑤ | **第 5 条**：「Redis 在本仓可回收不能当真相」 | 本表**是真相**，不依赖任何缓存；§3.3 写明"缓存只能是本表的可丢副本" | 出现"偏好只在 Redis、库为空"的反向形态 ⇒ 那次 `FLUSHDB` 就是数据丢失 |

⚠️ **明确的边界**：本表**只承载"A 会员的 AI 偏好是什么"**，不承载会话态（`current_agent`/`hop_count`/`pending_topic` 按 D43 第 4 条进 LangGraph State）、不承载画像（第 ② 条）、不承载风控事件（那是 `ums_risk_event`，另一件 DDL 面）。

---

## 2. 现库预检读数（2026-09-29 批67 实测 · 🔴 全只读，零 DDL）

打的是**云机 dev 那枚库**（经 `mallcloud` 隧道；口令在云机侧运行时从 `/opt/mall/.env` 取，未进对话与文件）。脚本 `.qoder-tmp/t53-precheck.sh` / `t53-precheck2.sh` / `t53-precheck3.sh`。

| 预检项 | 命令要点 | 读数 | 判读 |
|---|---|---|---|
| 实例身份 | `schemata` 全表 | `mall` / `mysql` / `information_schema` / `performance_schema` / `sys`（**无** `mall_t0`） | 是云机那枚，与批61 同一实例 |
| 版本 | `SELECT VERSION()` | **8.0.27** | 支持本脚本用到的 `json`、`ROW_FORMAT=DYNAMIC` |
| 表数对账 | `information_schema.tables WHERE schema='mall'` | **79** | 与批61 那档一致 ⇒ 期间无人建表 |
| **目标表在否** | `…AND table_name='ums_member_ai_preference'` | **0** | ✅ 前置成立（与批66 之前那次读数一致） |
| 同名冲突 | 全 schema 查同名 | **空** | ✅ 无冲突 |
| 命名近邻 | `ums_member%` / `%preference%` / `%ai_pref%` | 10 张既有 `ums_member*`（见下） | ✅ 无人已建过同用途表 |
| 同域兄弟表 | `ums_member_statistics_info` / `ums_member_tag` | **两张都在** | ✅ 第 ② 条"画像用 join 取不复制"在库里成立 |
| 引擎/字符集基线 | 两兄弟表的 `engine`/`table_collation` | `InnoDB` + **`utf8_general_ci`** | ⇒ 本表 **ENGINE 照抄**（`InnoDB`）；🔴 **字符集不照抄** —— 那两张是遗留 5.7 dump，而 `docs/database/schema-changes.md` §建表/改表约定 **明文规定"新建表统一 `utf8mb4`/`utf8mb4_unicode_ci`"** ⇒ 本表按约定走（脚本 §1.4 的注释把这两句并排写出来了） |
| `member_id` 类型对齐 | `ums_member.id` 类型 | **`bigint`**（`NOT NULL` `auto_increment`） | ⇒ 本表 `member_id bigint(20) NOT NULL` |
| 唯一键先例 | `SHOW INDEX FROM ums_member_statistics_info` | **只有 `PRIMARY(id)`，`member_id` 上没有唯一键** | ⚠️ 与兄弟表**刻意不同**，理由见 §3.2 |

命名近邻那 10 张（`ums_member`、`ums_member_level`、`ums_member_login_log`、`ums_member_member_tag_relation`、`ums_member_product_category_relation`、`ums_member_receive_address`、`ums_member_rule_setting`、`ums_member_statistics_info`、`ums_member_tag`、`ums_member_task`）——**没有一张是偏好类**。

---

## 3. 表结构设计与两条取舍（DBA 与后续开发都需要看这一节）

列清单（**五行，没有第六列**）：

表选项：`ENGINE=InnoDB` / `CHARACTER SET=utf8mb4 COLLATE=utf8mb4_unicode_ci` / `ROW_FORMAT=DYNAMIC`。🔴 **字符集按本仓"新建表统一 utf8mb4"那条约定走，不抄同域既有表的遗留 `utf8/utf8_general_ci`** —— 本表无任何字符型列，两种选择对存储无差别，照约定走是为了不给"新表该用什么"留第二种答案（这也是出包时的一处自我更正，见 §3.4）。

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | `bigint(20) NOT NULL AUTO_INCREMENT` | 结构性主键，照同域既有表写法（MBG 也按这个假定制码） |
| `member_id` | `bigint(20) NOT NULL` | 会员 id；**只从 aiTicket 取**（红线 ④） |
| `preferences` | `json NULL` | 偏好载荷（红线 ②：白名单字段，敏感项禁入） |
| `update_time` | `datetime NULL` | 最后写入/清除时刻 |
| `delete_status` | `int(11) NOT NULL DEFAULT 0` | 软删位：`0`=有效 `1`=会员已自助清除（红线 ③） |

### 3.1 为什么**只有**这四件（没有画像列、没有 `create_time`）

- **画像列不进本表**：D43 第 5 条「不存敏感项」。年龄/性别/收入/预算/消费档这类都属会员域既有表，需要时 join。脚本 §3.2 把这条写成**可执行阴性对照**（列名正则扫画像词，期望 0 行）—— 没有它，"没有画像列"只是注释不是判据。
- **没有 `create_time`**：卡上只许四件；且本用途里没有任何判据依赖"首次写入时刻"。加它是"顺手加"，不加是"按契约"。
- **没有会话态字段**：`current_agent`/`hop_count`/`pending_topic` 按 D43 第 4 条进 State，不进库（进库会出现 D43 否掉的那半"陈旧画像永生"）。

### 3.2 两条取舍（都是"这条为什么不是另一种写法"）

**取舍一：`preferences` 用 `json` 还是 `text`？⇒ 用 `json`（本仓首例，知情选择）**

| | `json`（本包采用） | `text`（备选） |
|---|---|---|
| 校验 | MySQL 写入即校验（写坏 JSON 当场报错） | 无校验，坏数据静默入库 |
| 查询 | 可用 `JSON_EXTRACT` / 生成列做索引 | 只能整段读出 |
| 本仓先例 | 🔴 **零**：全库 `data_type='json'` 扫描**空** | 有（`ums_admin.note` 等一堆 `varchar`） |
| 代价 | Java 侧若走 MBG 实体，需要挂 **JSON type handler**（`preferences` 读写要显式声明） | 无额外代价 |

判据来源：卡与 `原 AI 能力设计 04` 写的都是「**偏好 JSON**」⇒ 按契约用 `json`。**代价说清楚**：这是本仓第一列 `json`，MBG 默认会把它映射成 `String`，取用时要么手工改 `generated` 配置、要么在实体上挂 handler —— 这是落码那一轮（A4 / 批74）的事，**本包只负责把选择与代价写明白，不替那一轮实现**。
⚠️ 若团队判定"首例风险不值得"，把该列换成 `text` 是**唯一**需要改的地方，其余判据（§3.1/§3.3 的形状）逐条不变。

**取舍二：`UNIQUE KEY(member_id)` + 软删，会不会像 `T-19` 那样需要生成列？⇒ 不需要**

- `T-19` 用生成列（`active_flag`）是因为那张表**需要同一会员多行历史**（限购记录逐笔留），所以"唯一"必须只作用于"活跃那一行"。
- 本表**全程一人一行**：软删只置标志、不删行 ⇒ 会员再次使用时走 `INSERT … ON DUPLICATE KEY UPDATE`（脚本 §3.4）覆写同一行，永远不会插出第二行。既然最多一行，就**不需要**生成列，也不需要 `UNIQUE(member_id, delete_status)` 那类会随删除次数增长的伪解法。
- 🔴 这也解释了 §2 最后一行"与兄弟表刻意不同"：`ums_member_statistics_info` 连 `member_id` 唯一键都没有（它靠业务保证一人一行），本表**要**唯一键 —— 因为本表有并发写入（SSE 收流过程中就可能写），兄弟表是后台统计批量更新，两者并发形态不同。

### 3.3 与 Redis 缓存的关系（红线 ⑤，卡上点名要写）

- **本表是真相**；日后若加缓存，只能是从本表读出的副本、且**可随时整片丢弃**（丢了下一次从本表重建）。
- 本表可独立 `mysqldump` / 单表恢复，不要求与 Redis 同生命周期。
- ⛔ **反向不成立**：不许出现"偏好只存在 Redis、本表为空"的形态。那正是 D43 否掉三层记忆的那半（Redis 在本仓是会话库，`FLUSHDB` 是常规动作）。

### 3.4 出包时的一处自我更正（charset）

初稿把表选项写成 `CHARACTER SET = utf8 COLLATE = utf8_general_ci`，理由是"逐项照抄同域兄弟表"。写台账时读到 `docs/database/schema-changes.md` §建表/改表约定第一行：

> 新建表统一 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci`。

⇒ **兄弟表那两行是"遗留 5.7 dump 的现状"，不是"新表该长什么样"**，两者不冲突、是我把"现状"当成了"约定"。已改成 `utf8mb4 / utf8mb4_unicode_ci`。
⚠️ 影响面为零：本表**没有任何字符型列**（全是 `bigint`/`json`/`datetime`/`int`），charset 只影响表默认值。改它纯粹是为了"照约定"，不是为了修什么。

---

## 4. 执行 / 验证 / 回滚

三段的**可执行原文**都在脚本 `document/sql/upgrade-member-ai-preference.sql`，此处只给顺序与期望值。

| 段 | 位置 | 期望读数 |
|---|---|---|
| 预检 | 脚本 §1（1.1~1.5） | 1.1 = **0**；1.2 空；1.3 = 10 张既有 `ums_member*`；1.4 = `InnoDB` + `utf8_general_ci`；1.5 = `bigint` |
| 建表 | 脚本 §2（⚠️ 全脚本唯一有副作用的一段） | 执行成功、无 warning |
| 验证 | 脚本 §3.1~§3.7 | §3.1 `col_count` = **5**；**§3.2 画像列命中 = 0**（阴性对照）；§3.3 `uk_member_id` 恰 1 行 |
| 回滚 | 脚本 §4 | 🔴 **先摘代码、再删表**；本包出包时**零代码依赖** ⇒ 现在可直接 `DROP`（§4.1 的 grep 是人工核对项） |

**🔴 回滚顺序的理由**：落码后读取侧会按脚本 §3.6 的 SELECT 取数，先删表会让读口当场抛错；先摘掉读/写口，表在着没人碰，删表才是无感的。

---

## 5. 不执行的后果与关联（照 `T-48/T-19` 包 §1.1 的写法，作**条件判断**不宣告生产状态）

- 本表**尚未被任何代码引用**（批67 明令不写 mall-ai 代码）。所以**现在不建表 = 零故障**，只是 A4「跨会话偏好 + 会员自助清除」那两条判据**无法开工**。
- 一旦批74 落了码而未建表：读写口会在运行时报 `Table 'mall.ums_member_ai_preference' doesn't exist`。**批74 的卡上把"表已由 DBA 执行"列为前置**。
- 连带一条纪律（`原 AI 能力设计 04` §6.7 已登记）：**A4 的「跨会话不追问预算」判据在本表被真执行之前只能标 🟡** —— 🚫 不许拿 Redis 或本地文件顶替表来把它做绿（那正是红线 ⑤ 的反面）。

---

## 6. 签字位（🔴 **已于 2026-09-29 17:3x 填毕** —— 用户当次令执行 DDL，见 **D71**）

- 库实例：云机 `mall-mysql`（宿主 `127.0.0.1:3307` 经 `mallcloud` 隧道）/ 库 `mall` / MySQL 8.0.27
- 执行人 / 时间：**本会话（Qoder），2026-09-29 17:3x** —— 依据用户当次指令「执行 ddl 除了 langfuse 其他都执行」，见 **D71**（原「执行权在用户/DBA」由本轮临时移交）
- 执行前 1.1 读数：**0**（期望 0 ✅）；1.5 `ums_member.id` = `bigint` ✅
- 执行后 `col_count`：**5**（期望 5 ✅）  §3.2 画像列命中：**0**（改用 `COUNT(*)` 形式复取，期望 0 ✅）
- ✅ 已确认脚本 §4.1 的 grep 无代码命中（建表当前零依赖 ⇒ 可直接按 §4 回滚）
- ✅ 已核对 §3.2 的 `json` 首例取舍：保留 `json`（`D43` 第 5 条要的是"白名单字段整片覆写"，`json` 让读取侧能直接判空对象）
- 索引读数：`PRIMARY/id/non_unique=0` + `uk_member_id/member_id/non_unique=0`；表内 `rows_now=0`；全库 `total_tables_in_mall=80`（备份内含 79 条 `CREATE TABLE` ⇒ 交叉相等）
- 执行前全库备份：`.qoder-tmp/mall-pre-ddl-0929T180x.sql.gz`（gzip 62,798 B / 解压 386,259 B / `gunzip -t` 通过 / 含 `pms_sku_stock` 与 `cms_help`）
- 一手取证：`logs/2026-09-29-DDL执行轮-T53建表落地与其余四件无包现证.md`

---

**脚本本体**：[`document/sql/upgrade-member-ai-preference.sql`](../../document/sql/upgrade-member-ai-preference.sql)　**红线原文**：`docs/decisions.md` D43（第 4/5/6 条）　**待拍板来源**：`原待拍板与移交件 05` 档 A「`T-53`」
