# 2026-10-15 · MO-M5e-2 — OpsDiagnosisController（04 §A3）+ /cancel v1 如实收窄

> 时段：2026-10-15 20:1x ~ 21:0x（+08:00）。**MallOps 线（非主链批次）**，卡 = `Plan1/cards/M5` 第七子批（e）后半（M5e 拆 e1 授权修缺 / e2 本批）。
> 会话 `qoder-ea2d5221`。交付：`mall-admin` 三件（Controller + IT + 契约投影更新）；⛔ 零 mall-ai、零主链、零 DDL（e1 的 G-85 已在前一批交）。

## 一、现象

卡 M5 步骤 4：`OpsDiagnosisController`（04 §A3 v1.2）五口——POST 建 run（202 受理；`active_incident` 兜并发去重）+ GET 详情 / `/agents` / `/messages`（后两者**读时组装**，源 = `ops_diagnosis_event` 事件流）+ `/cancel`。
开工前预勘的第二条计划层缺口：**`/cancel` 的 2→6 无写者**（run.status 只由 `ops_run_lifecycle` 写、admin 对事件表只读、run 无 UPDATE）⇒ 按 M5d2 节推荐 **（乙）v1 语义如实收窄**：活动 run ⇒ `503 OPS_CANCEL_UNWIRED`，⛔ 不写假 CANCELLING / 不回假 202；（甲）新受控过程 `ops_request_cancel` 交计划线拍板（已记 🟠）。

## 二、排查过程

1. **判据先行（先红）**：IT 先写（9 格 → surefire 计 7 个测试方法：建 run+审计+去重 / 并发 / 详情 / agents / messages+分页 / cancel 三态 / 门控声明）。首红 = **7 项全红**（6F 红因全为 `status expected:<202|200> but was:<404>`= 路由未注册；1E = 门控格 `ClassNotFoundException`）——红因指到「控制器未建」，不是工装坏。
2. **首绿自修两处**（照实记）：① 首跑 7 格中 3 个 Error —— `ClassCastException: LocalDateTime cannot be cast to Timestamp`：**Connector/J 8 的 `getObject` 对 DATETIME 回 `LocalDateTime`**（⛔ 不是 `java.sql.Timestamp`）⇒ `iso()` 改收 Object 双态处理（3 处调用点）；② 起草时自查抓到 cancel 终态判断误用「字符串 contains」⇒ 换 `Set<Integer>`（未进首跑就修掉）。
3. **三发制·三把变异刀**（每刀按字节还原 + sha256 回读 `7a0036d4…` 全等 + 还原复跑绿）：
   - **K1 摘去重**（删活动 run 前置检查 + 1062 回读分支改直接抛）⇒ **恰红 2 格**：`diagnoseCreatesQueuedRunWithAuditRowAndDedups`（第二发 202→200）+ `concurrentTriggersShareSingleActiveRun`（败者非 202）；
   - **K2 摘终态 409 分支**（`TERMINAL_STATUS.contains` 改恒 false）⇒ **恰红 1 格**：`cancelDistinguishesThreeStates`（期望 409 得 503）；
   - **K3 摘 objective 组装**（handoff 分支不填 objective）⇒ **恰红 1 格**：`agentsViewAssemblesFromEventStream`（objective null）。
   三刀红格互不重叠（K1→{①,②}、K2→{⑥⑦⑧格所在方法}、K3→{④}），各证一处守卫有牙。
4. **G-85 真人账号面探针（生产面实证；批内先起后落）**：以 **`ops_writer_admin` 真账号**对现库与判据容器 `mo-m5d2-db` 各跑一发：`START TRANSACTION; INSERT INTO ops_diagnosis_run (incident_id) VALUES (0); ROLLBACK;` ⇒ **插入 1 行、回滚后 0 行**（阳性）；`INSERT ... (incident_id, status)` ⇒ **ERROR 1143 for column 'status'**；`... budget_limit` ⇒ **ERROR 1143 for column 'budget_limit'**（负向双发）。⇒ G-85 在真账号上「建得进行、状态/预算写不动」同时成立。
5. 🔴 **批内弯路一串（照实记，值得入账）**：首轮现库探针连吃 **1045**。先试 `.qoder-tmp/m1b/pwd.txt`（M1b 工装件，台账 §6ter 那句「口令从 m1b/pwd.txt 注入」正是这么写的）⇒ 四账号全拒；再试字面量 `<运行时注入>`（D-M1i-1 形态）⇒ 也拒。翻 `.qoder-tmp/m1d/` 找到真源：**`ops-passwords.txt`（28 位，mtime 04:31，即 M1d 执行段现场生成）** ⇒ 用它一次通过（读数见 §四）。⇒ **台账指针修正**：现库四枚 ops 账号的口令源 = `.qoder-tmp/m1d/ops-passwords.txt`（m1b 那份是临时容器工装，两处不同值，已哈希比对佐证）；本日志与状态文件就地更正。
6. **契约投影同步**：`docs/api/ops-api.yaml`（未入库件，⛔ 不代提交）五条 A3 path 状态位改 `implemented`；顺手修正两处**投影与 04 原文的既有偏差**：diagnose 的路径参数 `{id}:integer` → **`{incidentNo}:string`**（04 §A3 原文）；去重响应从 `409 已有活动 run` 改注「202 返回已有 run_id」（v1.5 口径 + 实测行为）。cancel 口新增 503 收窄的显式说明（前端 F3 对 503 降级）。

## 三、交付物

| 文件 | 改动 |
|---|---|
| `mall-admin/.../controller/OpsDiagnosisController.java` | 新建（≈370 行）：五口 + 建 run 与审计**同事务**（人工轨 actor=Sa-Token；event_key `run:{id}:CREATE:{actor}:trigger`）+ 去重（前置检查 + 1062 回读）+ 读时组装（agents/messages，源=事件表）+ cancel 三态（404/409/503） |
| `mall-admin/src/test/java/com/dev/mall/it/OpsDiagnosisIT.java` | 新建（≈370 行 / 7 方法 9 格）：判据先行首红 → 首绿 7/0/0/0 → 三刀 → 还原绿 |
| `docs/api/ops-api.yaml` | 五条 A3 path `implemented` + 参数/去重/cancel 语义修正（未入库件） |
| 本日志 + `logs/README.md` 索引行 | 收口件 |

## 四、一手读数

1. **IT**：首红 **7 项全红**（6F=404、1E=ClassNotFound）；首绿前自修后 **7/0/0/0 / 49.11 s**；三刀 K1⇒2F / K2⇒1F / K3⇒1F（红格名单见 §二-3）；还原 sha256 `7a0036d4…` 全等；**终绿 7/0/0/0 / 43.97 s**（XML 在盘）。
2. **门禁**：`mvn -o test` = **598**（45+203+48+286+16）/ BUILD SUCCESS 43.586 s ⇒ 持平不回退。
3. **G-85 真人账号探针**：现库 `ops_writer_admin` ⇒ 插 1 行 / 回滚 0 行 / status 与 budget 两发各 1143；判据容器 `mo-m5d2-db` 同读数；探针后现库 `ops_diagnosis_run` 计数 = **0**（回滚零残留）。
4. **yaml**：`yaml.safe_load` 过；paths **17**；五条 A3 path 全 `implemented`。
5. **环境**：在跑 = `cm-mysql` + `cm-minio` + `mo-m5d2-db`（判据容器留跑，卡收口时停）；本批未起任何其他容器。

## 五、三分法

- ✅ **已实测**：IT 首红/首绿/三刀/还原绿逐格；门禁 598；G-85 真账号正负三发（两处实例）；yaml 解析。
- 🟠 **明记账（4 条）**：
  ① **`/cancel` 完整链路待计划线拍板**（甲）新受控过程 `ops_request_cancel(run_id)`（对象清单 6→7）——本批按（乙）收窄已交付，前端 F3 对 503 降级；翻案代价 = D92 + 前端解除降级。
  ② **mall-admin 的 ops 写口现走主 datasource（本机=root）**：`ops_writer_admin` 专属连接是配置/部署面（M6/M7 或其后的接线批）；G-85 是**计划账本**面的补全，在专用连接接线后成为运行时承重。
  ③ **`/messages` 的事件发射面缺口（mall-ai 侧）**：`ops_diagnosis.py` 的 `_msg` 生成的消息目前只进状态快照、**未发 `agent.message` 事件** ⇒ 读时组装当前只出 `agent.handoff`→dispatch 行；result/note/followup 行要等 mall-ai 侧补发射（建议随 M5f 或另小批：在消息生成处补 `agent.message` 发射 + 判据 + 牙）。
  ④ **现库 ops 账号口令源指针修正**：`.qoder-tmp/m1d/ops-passwords.txt`（非 m1b/pwd.txt）；本条同时更正 `AUTOPILOT_STATE.md` §6ter 旧注。
- ⚪ **非代码问题**：无。
