# 2026-10-15 · MO-M1d — ops 底座走 D92 四步落本机 `mall` 库（八步读数全绿，红线完好）

> 时段：2026-10-15 04:2x ~ 04:4x（+08:00，钟点取 `date` 实测）。**MallOps 线（非主链批次）**，卡 = `Plan1/cards/M1` 步骤③⑤⑥。

## 一、现象

M1a~M1c 之后，九表与账号只在临时容器/守卫容器里存在，本机 `cm-mysql` 的 `mall` 库仍是 85 表、零 ops ⇒ 卡面「一切判据以本机库为准」这一条还没落地。D92 第①步第一次跑就撞回规矩：备份 **exit 2**。

## 二、排查过程

1. **备份不完整的根因**：脚本对没在跑的段打 `[--] 跳过` 并以退出码 2 收场（`cm-nacos`/`cm-mongo`/`cm-es` 三件未起，本会话只起了 `mysql`+`minio`）。口径按 AGENTS.md §2 的字面走——「exit 0 + 字节下限全过才叫备份」⇒ ⛔ 拿首跑那份当回滚点，改成把三件起点再跑。三件由本会话起，用完停净。
2. **口令注入器两次自炸**（都是工装错，不是脚本错）：① 按 `startswith('SET @ops_reader_pwd')` 选行会同时命中 §1 末尾「用完置 NULL」那行 ⇒ 加「该行必须含占位符」过滤；② 一度写成整行重写 ⇒ 那会让**发出去的件与台账锁的执行件不再是同一份**，改回"只替换行内占位符本体、注释与对齐原样保留"。
3. **`DELIMITER` 通道**：与 M1c 同一条事实——脚本必须走 `mysql` CLI（`docker exec -i … mysql < 脚本`），JDBC 整份灌必炸。

## 三、交付物

`docs/database/schema-changes.md` 新增 `## MO-M1 · MallOps 底座…` 一节（对象清单/执行件指纹/回滚严格逆序/卡面偏离一条/步①②③④逐格读数）。真库改动 = 新增 9 表 + 4 账号 + 6 过程 + 1 函数；业务表零写（静态与现库两侧都证）。

## 四、一手读数

1. **步①** 备份二跑 ⇒ **exit 0**，五段全 OK：mysql `mall-2026-10-15.sql.gz` **73,027 B / 对象 85（期望 85）**、nacos 4,199 B / dataId 7、mongo 2,604 B、minio 20,063,065 B / 对象 239、es 六索引结构。首跑（04:23:26）exit 2 的成因与处置见 §二-1。
2. **步②** 先登记再发：两份执行件在发之前已落台账 —— `upgrade-ops-tables.sql` 25,465 B / sha256 `633795634ff0` / 提交 `389e70b9`；`upgrade-ops-user.sql` 124,066 B / sha256 `74c6a82c0e35` / 提交 `ea0f307d`。
3. **步③ 执行**：tables `rc=0`；user `rc=0`、stdout **FAIL 计数 = 0**、四道自带闸全中（`PASS 可以继续 §5`／`PASS 先撤后授`／`PASS 对照表全过` 54 行映射 12 行阳性对照／`PASS 登录不激活任何角色`）。
4. **结构栏**：`ops_%` = **9**（表名逐一点齐）；`mall` 总表数 **85 → 94**；`TABLE_CONSTRAINTS` 里 `constraint_type='CHECK' and enforced='YES'` = **4** ⇒ 卡十轮 ⑬「小版本未实测前记 🟡」在**现库侧**转 ✅（本机 8.0.46）。
5. **例程栏**：`ROUTINES` 在册 **6 过程 + 1 函数**；`definer/security_type` 去重唯一 = **`ops_definer@%` / `DEFINER`**；体内含 `COMMIT`/`ROLLBACK`/`START TRANSACTION` 的枚数 = **0**（DEFINER 三条之②在真库现证，不再靠约定）；`mysql.procs_priv` = **12 行**（定义者 7 + `ops_writer` 3 + `ops_writer_admin` 2）；`SHOW CREATE PROCEDURE mall.ops_run_lifecycle` = **8,956 B / sha256 `3d87bfdc1f19`**。
6. **权限栏**：四枚账号在位，`account_locked` = 定义者 `Y`、三枚运行账号 `N`；列级行数 `ops_writer 41`/`ops_writer_admin 32`/`ops_definer 24`；表级 `ops_reader 11`（= 03 §5 那 11 条 SELECT 白名单）/`ops_writer 10`/`ops_writer_admin 12`/`ops_definer 7`；**库级 `SCHEMA_PRIVILEGES` 对 ops 账号 = 0 行**；`USER_PRIVILEGES` 只有 4 行 `USAGE`（每号默认，⛔ 全局权限）。
7. **红线与内容栏**：两份脚本对非 `ops_*` 对象**零条写语句**（`grep -iE '^\s*(UPDATE|DELETE|ALTER|DROP|TRUNCATE).*(oms_|pms_|ums_|cms_)'` 两份文件零命中）；`pms_sku_stock` 的 **`id=98 lock_stock=-24` / `id=102 lock_stock=-8`** 逐字节仍在位（AGENTS.md §2 的一手证据没被清洗）。
8. **基线不回退**：`mvn -o test` ⇒ `BUILD SUCCESS / 29.212 s`，模块级合计 **598**（F+E+S=0）与队列 `baseline_gate: 598` 相等。
9. 工装自纠：我把列名写成 `enforcement`（真列 `ENFORCED`）、`group by 2` 引别名（1056）、用 `sku_id` 定位 `pms_sku_stock`（真列 `id`）——三处都在取读数当场改对；MO-M1a2 日志那句 `TABLE_CONSTRAINTS.ENFORCEMENT` 按实测更正为 **`ENFORCED`**。

## 五、三分法

- ✅ 已实测：D92 四步全部（步① exit 0 读数、步② 登记先于发、步③ 八类读数、步④ 临时件处置）；红线两侧都证；基线持平。
- 🟡 已修未实测：三发制的「现库侧变异」——本轮没在真库上做变异重跑（那是共享库，⛔ 为证明判据有牙去动它）；判据的牙已由 M1a2 的三枪 + M1c 的 MU 枪在容器侧证明。IT **合跑新数**仍未取（现引 287，本线累计 +16 格）。
- ⚪ 非代码问题：备份首跑 exit 2 = 栈未起齐（环境形态，不是脚本病；脚本的 skip/exit 语义正是批287 修出来的）。
- 交棒现状：卡 M1 仅剩 **M1e**（逐过程事务边界 24 格 + `ops_budget_apply` 五路与 `op=5` 四道门 + `ops_run_lifecycle` 四路 + `ops_event_append` 所有权三件套 + `ops_lock_execution_auth` 的 Spring 事务集成）。

## 六、环境

留什么在跑：`cm-mysql`（现含 ops 底座，下一棒判据要用）与 `cm-minio`（IT 依赖）——本会话 02:2x 起；`cm-nacos`/`cm-mongo`/`cm-es` 只为取完整备份而起，**收口即停**：`docker compose -f document/docker/docker-compose-commerce-mind.yml stop nacos mongo elasticsearch`。Docker 引擎本体照旧不停。
口令件：`.qoder-tmp/m1d/`（含注入后的执行件与口令表）留仓外 gitignored 目录，⛔ 进 git/对话/日志。
