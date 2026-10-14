# 2026-10-15 · MO-M1a — ops 九表 DDL 落地前的干跑验证，与「账号脚本进夹具」那条卡面口径的实测推翻

> 时段：2026-10-15 02:22 ~ 02:37（+08:00；提交 `389e70b9` 落在 02:36:18）。**MallOps 线（非主链批次）**，卡 = `Plan1/cards/M1`，锁 = `plan/.automation.lock`（batch=MO-M1）。主链仍停在批350（门禁 598）。

## 一、现象

用户令本会话按《MallOps Autopilot 总指令》自主续跑后端开发。开工盘点（⛔ 把计划文本当已部署事实）现证：

1. `Plan1/` 十六轮定稿（10-15 01:59~02:00）把四项待拍全部落档 ⇒ **8.39 / 8.46 / 8.48 / 8.51 已拍**（`00-施工总纲.md:166,173,175,178`），M1 卡上的决策点 1.0（口令本地随机生成）与 1.1（`INC-{yyyyMMdd}-{8 位 Crockford Base32}`）也均已定稿 ⇒ **卡面无未拍板决策点，可开工**。
2. 阶段 0 定稿门已过（`04` FROZEN v1.19）⇒ 第一张卡 = **M1（B1 安全基础）**。
3. **MallOps 的代码一行都还没有**：`grep -r "ops_incident\|OpsIncident\|MallOps" mall-admin/src mall-portal/src mall-common/src mall-mbg/src mall-ai` **零命中**；`document/sql/` 里没有任何 ops 脚本；本机 `cm-mysql` 的 `mall` 库 **85 张表、零 `ops_%`**；两份 IT 夹具的 `SCHEMA_SCRIPTS` 不含 ops 脚本（`MallMysqlContainer.java:28-59`、`AdminItMiddleware.java:52-69`）。
4. Docker 引擎本会话开工时是关的（`error during connect ... dockerDesktopLinuxEngine`，与批350 日志「引擎停，非本会话所停」一致）⇒ 照 `docs/operations/runbook.md:61` 起引擎，再按 §3.9 最小必要只起点名两件（`mysql` + `minio`）。

## 二、排查过程

本轮交付件只有九表 DDL，但它有两处「计划说的」与「数据库实际」可能不一致的地方必须当场量，不然到 D92 那一步才炸：

1. **逐字来源核对**：`03` §3 开头明文「每表含公共列（下文 DDL 片段**省略不写**，⛔ 施工脚本必须显式补齐）」⇒ 脚本按 `id + create_time + update_time` 补齐；另按夹具纪律（`upgrade-comment-ai-fail.sql` 那条「整份零 `DROP TABLE` 才进夹具」）把 `CREATE TABLE` 写成 `CREATE TABLE IF NOT EXISTS` —— 结构逐字不变，只加幂等守卫。
2. **干跑工装**：⛔ 不许为验证语法就在本机 `mall` 库建表（那是 D92 第三步，要备份先行）。改用**一次性临时容器** `mo-m1-ddlcheck`（同一枚 `mysql:8.0` 镜像 = IT 用的那枚，`MYSQL_ALLOW_EMPTY_PASSWORD=1`、临时库 `ops_check`、`--tmpfs /var/lib/mysql`）灌脚本 + 跑核验，跑完 `docker rm -f`（不碰 `mall`、不留凭据）。核验脚本 `.qoder-tmp/m1-ddlcheck.py`（探针一律落文件，⛔ `python -c`）。
3. **顺带量 M1 判据里那两条"只有起库才能测"的**：CHECK 是否真强制（卡十轮 ⑬ 说「小版本未实测前记 🟡」）与 binlog 三值（卡十二轮 ⑲ 要求 IT 镜像与本机 `cm-mysql` **两边各一份**）。
4. **卡面白名单那条「SCHEMA_SCRIPTS 追加两脚本」当场判为跑不通**：探针三条读数（下节 ⑩⑾）证明 ⑰ 的账号脚本在夹具库里既没有 `CREATE USER` 权限、也授不动 `mall.` 限定的表级权限。⇒ 按防走偏机制 ④ 停下问，不自选（它决定"安全负向在哪儿证明"）。

## 三、交付物

| 文件 | 动作 |
|---|---|
| `document/sql/upgrade-ops-tables.sql` | **新建**：九表 DDL（`ops_incident`/`ops_incident_evidence`/`ops_diagnosis_run`/`ops_repair_plan`/`ops_repair_execution`/`ops_audit_event`/`ops_fault_injection`/`ops_diagnosis_event`/`ops_reconcile_receipt`），逐字自 `03` §3.1-3.9，公共列显式补齐，头注写来源/两处刻意差异/逆序回滚 |
| `Plan1/AUTOPILOT_STATE.md` | **新建**：执行状态文件（计划信息 / 代码盘点 / 本轮读数 / 卡流程位置 / 决策 Q1 / 环境 / 下一项任务）；未入库（`Plan1/` 按 MO 线既有口径留作工作区素材）|
| `logs/2026-10-15-MO-M1a-ops九表DDL干跑与账号脚本可行性.md` + `logs/README.md` | 本日志 + 索引行 |

**未做**（照卡序留给下一轮，⛔ 拿"脚本 exit 0"当通过）：`upgrade-ops-user.sql`、`OpsSchemaGuardIT`（判据先行）、夹具 `EXPECTED_TABLES` 同步、D92 四步落地。

## 四、一手读数

临时容器 = 本机同一枚 `mysql:8.0` 镜像，`--tmpfs` 独立库 `ops_check`；命令与输出一一对应。

1. 版本两侧同小版本：临时容器 **8.0.46**、本机 `cm-mysql` **8.0.46** ⇒ `CHECK` 强制（8.0.16+）两侧同时成立。
2. 灌入 `docker exec -i mo-m1-ddlcheck mysql -uroot --default-character-set=utf8mb4 ops_check < document/sql/upgrade-ops-tables.sql` ⇒ **exit 0**；`information_schema.tables where table_schema='ops_check' and table_name like 'ops_%'` = **9**。
3. 公共列：九表 `information_schema.columns` 全部含 `id,create_time,update_time`（`update_time` extra = `DEFAULT_GENERATED on update CURRENT_TIMESTAMP`）。
4. 生成列三枚 = `STORED GENERATED`：`ops_incident.fingerprint_active`、`ops_diagnosis_run.active_incident`、`ops_repair_plan.plan_active`。
5. 默认值：`ops_diagnosis_run` 建行后 = `budget_limit 2.0000` / `budget_currency CNY` / `budget_reserved 0.0000` / `budget_settled 0.0000` / `budget_overrun 0` / `last_event_seq 0` / `fence 0` / `status 1`；`ops_repair_execution.status` 默认 **1**（卡十三轮 ⑫ 要的 `DEFAULT 1` 在位）；四张带状态的表默认全是 1。
6. `information_schema.TABLE_CONSTRAINTS.ENFORCED` × `CHECK_CONSTRAINTS.CHECK_CLAUSE`：四条 CHECK 全 **YES**（`ck_ops_diag_event_class` / `_budget_full` / `_budget_absent` / `_budget_kind`）。
7. 唯一键索引引用列逐条对 `03`：`uk_ops_incident_fp_active(fingerprint_active)`、`uk_ops_run_active(active_incident)`、`uk_ops_plan_active(plan_active)`、`uk_ops_plan_version(incident_id,version)`、`uk_ops_exec_idem`/`uk_ops_exec_plan`、`uk_ops_audit_event_key(event_key)`、`uk_ops_diag_event_seq(run_id,seq)`、`uk_ops_diag_event_budget(reservation_id,budget_event_kind)`、`uk_ops_receipt_idem`。
8. 正向对照：九表**各实插一条全过**（`incident=1 run=1 plan=1 exec_status=1`）。
9. 负向与边界（全部当场实跑）：class=2 漏 `reservation_id` ⇒ **3819** `ck_ops_diag_event_budget_full`；`budget_event_kind=5` ⇒ **3819** `_budget_kind`；重复 `event_key` ⇒ **1062**；`budget_limit` 显式 NULL ⇒ **1048**；`CEILING(0.12344*10000)/10000 = 0.1235` vs `ROUND(0.12344,4) = 0.1234`（向上取整口径有对照读数）；活动期同指纹第二行 ⇒ **1062**；置 `RESOLVED(4)` 后同指纹**可再建**；再置 `ESCALATED(5)` 后同指纹**又撞 1062** ⇒ 「ESCALATED 计入活动集」实跑成立。
10. 🔴 **与卡面预期不符的一条**：卡十轮 ⑬ / `03` §5.2-8 写「缺 `event_key` 插入 ⇒ **1048**」，实测 = **1364** `Field 'event_key' doesn't have a default value`（1048 只出现在**显式给 NULL** 时，那条实测确实 1048）。两条都拒 ⇒ 安全语义不变，错误码口径要回写 `03`。
11. 🔴 **推翻卡面白名单那条「夹具 SCHEMA_SCRIPTS 追加两脚本」的三条实测**：① Testcontainers 那种「库级 `ALL` + `GRANT OPTION`」的非 root 账号执行 `CREATE USER` ⇒ **ERROR 1227**（需全局 `CREATE USER`）；② 对不存在的表做表级 GRANT ⇒ **ERROR 1146** `Table 'mall.ops_incident' doesn't exist`；③ 先 `CREATE DATABASE mall`（空库）再授同一张表 ⇒ **仍 1146**（表级授权必须表真存在）；④ 对照组：root 授 `CREATE USER ON *.*` 后同一账号即跑通。夹具两份的库名是 `mall_it`/`mall_admin_it`（`MallMysqlContainer.java:66`、`AdminItMiddleware.java:37`）⇒ `upgrade-ops-user.sql`（`03` §5 的 `mall.` 限定表级授权）**照卡面挂进夹具必然当场红**。
12. binlog 三值两侧对齐（卡十二轮 ⑲ 要的两份读数）：临时容器 `log_bin=1 / binlog_format=ROW / log_bin_trust_function_creators=0`；本机 `cm-mysql` **同样 1 / ROW / 0** ⇒ ROW 下「写入语句内调用非 DETERMINISTIC 函数」不受 STATEMENT 限制 ⇒ 摘要**单段式函数**可行，两段式退路本轮不需要（`ops_compute_command_digest` 仍须显式声明 `READS SQL DATA NOT DETERMINISTIC`）。
13. 环境：引擎 02:2x 起（`docker version --format` = **27.5.1**）；`cm-mysql`(3307)/`cm-minio`(9000) 由本会话 `up -d` 起点名两件，socket 实测 `{3307:'up', 9000:'up'}`；临时容器已 `docker rm -f`。

## 五、三分法

- ✅ **已实测**：九表 DDL 的建表/结构/默认值/CHECK 强制/唯一键/正负向（临时库 `ops_check`，一手读数见 §四 2~9）；MySQL 小版本两侧 8.0.46；binlog 三值两侧 1/ROW/0；「账号脚本进夹具」三条负向实测（1227/1146/1146）。
- 🟡 **已修未实测**：九表进**本机 `mall` 现库**（D92 四步未走）；恢复后第一条命令 = `docker version --format '{{.Server.Version}}'` → 起 `mysql` → `docker exec cm-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -N -B -e "select count(*) from information_schema.tables where table_schema=\"mall\""'`（现值 85，DDL 后应为 94）。
- ⚪ **非代码问题（待用户一句话）**：§四 11 那条卡面缺陷 ⇒ `Plan1/AUTOPILOT_STATE.md` §5-Q1 三选一（甲：夹具库名改 `mall` + 容器 root 连接跑授权；乙：结构判据进容器、**账号与过程的负向对本机 `cm-mysql` 的 `mall` 现库跑**；丙：`readSql` 里把 `` `mall`. `` 替换成当前库名 + root 连接）。**推荐乙**——不动主链 50 余枚 IT 共用的夹具库名，且 `mall.oms_order` 这些授权目标表本来只在本机 `mall` 库里真实存在。
- 归因降级声明：本轮**没有**跑主链门禁（`mvn -o test`，基线 598）——本轮零 Java 改动，只新增一份仓外不参与编译的 `.sql`；夹具 `EXPECTED_TABLES` 尚未动 ⇒ 主链判据不受影响，是"未复跑"不是"回退"。

## 六、状态

工作区：新增 `document/sql/upgrade-ops-tables.sql`（本轮点名提交）+ 本日志 + `logs/README.md` 索引行；`Plan1/`（含新建的 `AUTOPILOT_STATE.md`）按 MO 线既有口径**不入库**；`docker-compose-commerce-mind.yml` 是用户持有的未提交改动，⛔ 不代提交。
留什么在跑：Docker 引擎 + `cm-mysql` + `cm-minio`（本会话起，下一棒还要用 DDL/IT；停法见 §四 13）。
