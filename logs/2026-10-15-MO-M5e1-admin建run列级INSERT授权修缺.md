# 2026-10-15 · MO-M5e-1 — admin 建 run 列级 INSERT 授权修缺（D92 第五轮）

> 时段：2026-10-15 20:0x ~ 20:1x（+08:00）。**MallOps 线（非主链批次）**，卡 = `Plan1/cards/M5` 第七子批（e）的**前置段**（M5e 拆 e1 授权修缺 / e2 Controller）。
> 会话 `qoder-ea2d5221`。本批只动 SQL 执行件与台账（`upgrade-ops-user.sql` + `Plan1/03` §5 + `docs/database/schema-changes.md`）；⛔ 零 Java、零 mall-ai、零主链。

## 一、现象

M5e 开工预勘两条计划层缺口之①（M5d2 节已勘查、本批复核）：卡 M5 步骤 4「`OpsDiagnosisController` 只建 run 记录」需要 mall-admin 对 `ops_diagnosis_run` 有 INSERT，而 M1 的 `G-44` 只给了 SELECT ⇒ **admin 侧无人持有建 run 通道**（同族形状：授权收紧之后没留合法入口，这次缺在 admin 侧；与 G-52、G-80~G-84 同一修缺序列）。按推荐走 **D92 第五轮**补列级 INSERT（镜像 G-24 八列），让 M5e 的建 run 口有权限面可用。

## 二、排查过程

1. **缺口复核（本批现读数，⛔ 不引 M5d2 自述）**：现库 precheck —— `ops_writer_admin`×`ops_diagnosis_run` 列级 **0 行** / 表级 INSERT **无** / 表级 SELECT **1**（G-44 在位）。负向面核过：`OpsAccountGuardIT` 的 run 断言全在 `ops_writer` 身上（两处建行阳性对照都走 `ops_writer`，行 409/450），对 admin×run 无任何列级/通道断言 ⇒ 补这条不破既有 IT。
2. **编号与改动面**：现任最大 G-84 ⇒ 新号 **G-85**；放 G-84 块之后**自成注释块**（每轮 D92 追加单独成节，便于按轮审计；照 G-52 内联先例的注记口径）。§5-③ 对照表补 **三行**：`incident_id` Insert present（阳性对照）+ `status` / `budget_limit` Insert absent（G-85 ⛔ 不含状态与预算列——新 run 只能取 DDL 默认 `1 QUEUED`/`2.0000`）；`Plan1/03` §5 admin 块补一行 GRANT（带 MO-M5e 注记，与 M3d 的注记口径一致）。
3. **干跑先行（防真库吃语法错）**：先在 M5d2 留的判据容器 `mo-m5d2-db` 上跑整份编辑后脚本 ⇒ `rc=0` / `ERROR ` 0 / `FAIL` 0 / 对照表 61 行 0 FAIL / 探针侧 `SHOW GRANTS` 见八列 INSERT。干跑通过后才走真库。
4. **D92 四步**：步①备份需五件在跑才给 exit 0 ⇒ 本会话起点 `cm-nacos`/`cm-mongo`/`cm-es`（用完停净）；步②登记先于发；步③整份脚本经 `mysql` CLI 投递（含 `DELIMITER`，⛔ 不走 JDBC）；步④两栏 + 基线。**零凭据接触**（四枚账号自 M1d 已在册，§1 `CREATE USER IF NOT EXISTS` 不碰口令）。
5. **比对上的一道小坎**：首版结构校验把 `TABLE_CONSTRAINTS.ENFORCED` 写成 `ENFORCEMENT` ⇒ 1054 —— 正是 M1a2 记过的那条（enforcement 位在 `TABLE_CONSTRAINTS.ENFORCED`，⛔ 无 `ENFORCEMENT` 列）⇒ 当场改正重跑。

## 三、交付物

| 文件 | 改动 |
|---|---|
| [document/sql/upgrade-ops-user.sql](../../document/sql/upgrade-ops-user.sql) | +14 行：G-85 授权块（注释 6 行 + `INSERT INTO ops_priv_ledger` 2 行）+ §5-③ 对照表三行（含注释 2 行）。sha256 `3dd8158a4885a8dd…`，133,687 B |
| [Plan1/03-数据库设计文档.md](../../Plan1/03-数据库设计文档.md) | §5 `ops_writer_admin` 块 +1 行 `GRANT INSERT (…)`（MO-M5e 注记）。Plan1 未入库，⛔ 不代提交 |
| [docs/database/schema-changes.md](../../docs/database/schema-changes.md) | 新增 `## MO-M5e` 节（登记 + 步①~④ 执行读数回填） |

## 四、一手读数

1. **备份（步①，20:05:08）**：`bash document/sh/local-backup.sh` ⇒ **exit 0**（成功 5 / 失败 0 / 跳过 0；mysql `mall-2026-10-15.sql.gz` 93,862 B / 对象数 94=94）= 改前回滚点。
2. **干跑（mo-m5d2-db）**：`rc=0`、stdout 106,107 B、`ERROR ` **0**、`FAIL` **0**、对照表 **61** 行（58+3）**0 FAIL**、`SHOW GRANTS` 含八列 INSERT。
3. **真库执行（步③）**：`docker exec -i cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -t --default-character-set=utf8mb4 mall' < document/sql/upgrade-ops-user.sql` ⇒ **rc=0**、stdout 106,107 B、`ERROR ` **0**、`| FAIL` **0**、四道自带闸全中（`PASS 可以继续 §5` / `PASS 先撤后授` / `PASS 对照表全过` / `PASS 登录不激活任何角色`）。
4. **结构栏（步④）**：`COLUMN_PRIVILEGES` admin×run Insert = **8 列**（`agents,diagnosis,hypotheses,incident_id,messages,missing_evidence,model_version,step_trace`）；负向全 0（12 枚禁列 Insert 0 行 / 表级 INSERT 无兜底 / 表级 SELECT 仍在）；`procs_priv` **12** / `ops_%` **9** / 总表 **94** / `CHECK` enforced **4** 全不变。
5. **内容栏（步④）**：一次性容器 `mo-m5e-verify` 还原步① dump ⇒ 两侧 **94/94 表逐表 `COUNT(*)` 与 `CHECKSUM TABLE` 全等（差异 0）**、全库行数合计 **2,369**、红线 `pms_sku_stock` `id=98 lock_stock=-24 stock=85`、`id=102 -8/99` 逐字节在位。
6. **基线栏**：三枚 ops IT 点名类清单（`OpsSchemaGuardIT`+`OpsAccountGuardIT`+`OpsRoutineBehaviorIT`）**57/0/0/0** / BUILD SUCCESS / 01:35 min；门禁 `mvn -o test` = **598**（45+203+48+286+16）/ 34.091 s ⇒ 与队列 `baseline_gate` 持平。
7. **环境**：`cm-nacos`/`cm-mongo`/`cm-es` 为取完整备份起点、**已停净**；临时容器 `mo-m5e-verify` **已 `docker rm -f`**；在跑仅 `cm-mysql` + `cm-minio`（+ `mo-m5d2-db` 判据容器，M5e-2/M5f 复用，卡收口时停）。

## 五、三分法

- ✅ **已实测**：以上全部（逐条带口径；干跑与真库 stdout 两枪字节数一致 106,107 B）。
- 🟡 **已修未实测**：无（本批无前置未实测项）。
- 🟠 **明记账**：① G-85 让 admin 也能在 INSERT 时写八列内容列（镜像 G-24；无安全语义、与 `ops_writer` 对称——⛔ 不推广到 status/预算/fence/租约/序号五族，那几族仍只走 `ops_run_lifecycle` 与 `ops_budget_apply`）；② `Plan1/03` §5 的同步属计划文档面（整目录未入库，⛔ 不代点名提交）；③ **M5e 第二条缺口（`/cancel` 的 2→6 无写者）留 M5e-2 本会话随后处理**。
- ⚪ **非代码问题**：无。
