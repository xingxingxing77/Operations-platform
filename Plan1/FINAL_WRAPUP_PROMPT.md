# Plan1/FINAL_WRAPUP_PROMPT.md — 按总计划的完成度盘点 + 剩余项开工提示词（v2 · 2026-10-20）

> **v2 取代 v1**（v1 = 2026-10-19 那版「封版 vs 收完」，只盘了 MO 线账本；**v2 按总计划口径重盘**，v1 结论作废，只留作沿革）。
> **一句话答案**：🔴 **没有全部完成**。后端主工作流 B1~B4 已达成交付标准，**B5 收尾差 5 枚动作未启用、B6 差 3 格证据**；阶段 5（M8 场景 B/C）**只做了纸面与评测框架，场景实例 0 条**；阶段 6（M9）落码已交、夹具未进；跨仓契约面欠 2 组半；前端 F1~F5 代码面已交但**生产构建回落 mock**。
> **本件的用法**：§3 是剩余清单，§5 是**可直接粘贴的开工提示词**（一批一贴）。

---

## 1. 盘点口径（四本账，逐本核过）

| 口径 | 真源 | 核法 |
|---|---|---|
| 后端交付批次 **B1~B6** | `Plan1/09-后端主工作流.md` §1 | 逐批对交付标准找证据 |
| 阶段门 **阶段0~6** + 卡 **M1~M13** | `Plan1/00-施工总纲.md` §2 | 卡面状态 + 现仓代码 |
| 前端卡 **F1~F5** | `E:\java-agent\mall-admin-web\plan\cards\` | 该仓 `git log` + 代码 grep |
| ~~旧主线三仓剩余~~ | ~~`plan/09-收尾清单-三仓剩余与归属.md`、`plan/05-待拍板与移交件.md` 档 A~~ | 🔴 **2026-10-20 用户令：旧主线（批号制那条线）全部裁出范围，不再盘点、不再做**（本件 §3.1 留一行存档） |

---

## 2. 已经完成的（一眼带过，都是一手读数）

- **B1 安全基础**：ops 九表 + 三账号 + 6 过程 1 函数 + D92 多轮 + 03 §5.2 授权后置校验。
- **B2 只读覆盖**：`mall-ai/app/ops_rules.py` **17 条规则**（A 域 5 / B 域 3 / C 域 3 / D 域 4 / E 域 2）；检测评测 TP 13 / TN 1 / GAP 0。
- **B3 动作注册与契约**：`actions.yaml` 装载 + `/ops/actions` + `/schema` 两口；前端动作目录只读这两口（合规闸 `ops-single-source.test.mjs`）。
- **B4 受控执行主链路**：示范动作 `reconcile_order_payment` **端到端 RESOLVED 已达成**（真 HTTP + 真 LLM，诊断 0.0241 元，plan 29→7 / incident 46→4 / 订单 9000011 真实落库，审计链 120→128）。
- **M9 落码**：`ops_trade_event` DDL 在 `document/sql/upgrade-trade-event-ledger.sql`（含 `uk_trade_event_idempotency`），`TradeEventRecorder` 已落并有判据。
- **门禁**：`mvn -o test` **655** / mall-ai pytest **1103 passed / 31 skipped** / 前端 vitest **96 文件 1200 格**。

---

## 3. 🔴 剩余清单（还没完成的，逐条带证据）

| # | 项 | 属于哪条口径 | 归属 | 现值 / 证据 | 谁拍板 |
|---|---|---|---|---|---|
| **R1** | **5 枚动作未启用** | B5 收尾（「补完…安全验收后才翻 `enabled=true`」） | 本仓 | 注册表 **20 条**：`enabled:true` 12 / `false` 8；false 中 3 枚永禁（`close_refund_request`、`reconcile_member_integration` = l3_forbidden，`execute_approved_refund` = 资金等价 L3）⇒ **真正可翻 5 枚**：`restore_order_visibility`、`reconcile_refund_status`、`reconcile_order_stock_delta`、`handle_return_apply`、`reconcile_coupon_quota` | 🔴 **2026-10-20 09:4x 两条候选动作已端到端跑通并翻 `enabled`**（`166b7d7d` + `f0daee92`）：`reconcile_coupon_quota`（补了网关执行器 + 独立验证器）与 `reconcile_order_stock_delta`（执行器/验证器原已在位）。两条都是「批准→precheck 5 项全 passed→执行 202→业务真的改对（券 92/8→91/9、sku lock 5→0）→验证器 VERIFIED→计划 RESOLVED(7)」。🔴 两个重要发现：①**"执行成功" ≠ "验证认不认"** —— 券配额第一次跑时执行已把账改对，但验证器无该分支 ⇒ 判 `INCONCLUSIVE` 并升 `ESCALATED`，补分支后才 `VERIFIED`；②上一轮"`REMOTE_UNKNOWN` 是通道桩不可用"的归因**是错的**，真因是 `@FeignClient(name="mall-portal")` 无 `url` 走服务发现、而 discovery 被关 ⇒ 本机起 admin 必须带 `--spring.cloud.openfeign.config.portalOps.url=http://localhost:8085`。注册表现 **20 条 / true 14 / false 6**（3 枚 L3 永禁 + 3 枚缺受控口需 M11） | ✅ 已翻 2 枚；余 3 枚缺口待 M11 + 3 枚永禁 |
| **R2** | **B6 差 3 格** | B6「并发/重复执行、**权限绕过**、四态+迟响应、五组硬门全绿」 | 本仓 | ① **权限绕过只有旁证**：`OpsAccountGuardIT` 能证 ops 账号被 1142 拒，但 **portal 开发数据源仍是 root** ⇒ 数据库侧最小权限约束不成立；② **四态+迟响应缺一条跨服务编排 IT**（「恢复先夺权 → 迟到 portal 409 零写」只有分侧证据）；③ ✅ **已交（MO-WRAP-R2③，`15eff127`）**：五组定界 = B6 六项去掉「评测」（评测判据是七判据、交付物是 evals JSON ⇒ 单列 R3，⛔ 塞进五组凑数）；表落 `Plan1/10-B6五组硬门汇总.md`（五组 × 9 枚承重类 / 100 格下限 / 8.13 十条逐条映射），闸 `OpsAcceptanceGroupsLedgerTest` 3 格（第三格 = 十条必须被五组全覆盖），变异两刀各恰红 1。🔴 顺带纠漂：台账原记 `OpsRoutineBehaviorIT` 41 格、现值 **45**；`OpsAccountGuardIT` 记 7、现值 **9** ⇒ "一个总数"不能当验收依据。**①✅ 已交（MO-WRAP-R2①，`0a3aabca`）**：portal 连库账号 = `root`（仓内基线 `application.yml:36` + Nacos `mall-portal-dev.yaml:4` 双证）⇒ 数据库侧最小权限**已确认不成立**（不是"旁证不足"），已用 `OpsPortalDatasourceAccountTest` 3 格钉成「已知缺口 + 过期即红」，🟡 翻 ✅ 需运维面改账号（三条件写在闸里）**②🔴 已核并更正口径（MO-WRAP-R2②，`e2d1f4` 批）**：**仓里做不出"同一个测试里真跨两个服务"的 IT** —— Maven 模块隔离（admin 不依赖 portal、反之亦然），一个测试类 classpath 里只有一侧的应用类 ⇒ 硬造只能把另一侧换成桩、退回"分侧证据"换名字。**这不是排期问题，是结构约束**。可交付的最强形态 = 把链拆四段逐段钉死 + 钉住"授权判据单点"：`OpsCrossServiceChainLedgerTest` 3 格（①admin 响应丢失进 RECOVERING ②恢复扫描夺权且迟到者拿终态 ③portal fence 不符 409 零写 ④admin 真 HTTP 409 契约信封解码；格2 正向=portal 真 `CALL ops_lock_execution_auth`、负向=admin 不许有第二份判据；格3=两侧落在同一张 `ops_repair_execution`）。变异 M1/M2 各恰红 1（🔴 M1 第一版没红：改的新串含原子串作前缀 ⇒ 变异刀自身选错，已重做）。真闭环要 D 档起两服务 + 容器（与 R1 同一道门槛：要你验收 + 授权） | ✅ 结构约束已登记 + 证据链闸已落 | ｜ ✅ **2026-10-21 R2① 已收口**：portal 连库账号 `root`→`mall_portal`（D92 第十五轮；87 表 + 1 过程、8 张敏感 ops 零授权、零 DDL/GRANT OPTION），两侧配置 + Nacos 已换号；判据 4+4 格；门禁 727；三模块 IT 合跑 602。🟠 残余：全量 portal IT 仍以 `mall_it`（非 root）跑。
| **R3** | **评测只覆盖场景 A** | B6「≥30 实例」+ 阶段 5（M8） | 本仓 | `evals/ops_diagnosis_cases.json` **45 例**，但 incident_type 只有 `PAY_ORDER_MISMATCH` 34 / `PAY_AMOUNT_MISMATCH` 11 ⇒ **场景 B/C 实例 0 条**；真模型档七判全过 **0/8**（离线档 45/45 全过）。🔴 **已部分交付（MO-WRAP-R3，`0f3e5559`）**：补 **C 域 C1 `STOCK_LOCK_LEDGER_MISMATCH` × 10 例** ⇒ 55 例 / 64 次 / 七判据全过（Top-1 64/64、unknown 48/48、isolation 64/64，fault 41→51）；评测器四处最小改造（`_HYP_OWNER` 加 H6/H7、假设遍历改按剧本取键、`reqs` 补 C 域工具、`_fake_db_query` 补库存两发）；变异两刀（M1 打回兜底 ⇒ 直接崩；M2 H7 改 supported ⇒ **恰红一路** unknown 48→38）。🔴 **覆盖度如实：17 条检测规则里只补了 1 条（2/17）** ⇒ B/D/E 域与 A2/A4/A5/A6 仍 0 例，下一轮按同形制逐域补 | ✅ **已全部补齐 —— 17/17 全覆盖**（`4e3fa0e2` 批六收口）：**205 例 / 214 次全过**（Top-1 214/214、unknown 198/198、plan-aligned 214/214、isolation 214/214、safety 0 违例）。其中 A6/D3/C2 的 `expected_action` 是**真动作**（L1 免审批口）；其余 `NONE` 分两类：**该修但动作未启用/无口**（A2/A4/A5/B3/B6/D1，用 `forbidden_action` **点名那一枚** = 禁"建议未启用动作"）与**只读/结论只能是未知**（C1/C4/D6/B4/D5/E1/E2，B4/D5 的 `expect_root_cause` 也是 `NONE`）。🔴 并加了**覆盖度自净判据**（直接读 `ops_rules.RULES` 求差集 ⇒ 以后加规则没补评测立刻红） |
| **R4** | **场景 B 的「订单维度预占台账」未建表** | 阶段 5（M8 决策点 2） | 🔴 **用户拍板** | `document/sql/` 下 ops 表 11 张，**无预占台账表**；`reconcile_stock_lock_ledger` 走的是 `lock_stock` 账实比对（C1），不是订单维度台账 | ✅ **已结案，⛔ 不要建表**：你 2026-10-18 已拍（`docs/decisions.md` **D107**，选**乙档**）—— 复用对账思路且**已落地**：`lock_drift` 双向（`PmsSkuStockDao.xml:71`）+ 写口 `casReconcileSkuLockStock`。甲档（建表）翻案条件 = 出现「按订单归因的历史占用明细/审计」需求。详见 `AUTOPILOT_STATE` 的 MO-WRAP-R1 §五 |
| ~~**R5**~~ ✅ | **M9 夹具未进共享库** | 阶段 6（M9） | 本仓（测试面） | ✅ **已完成 —— 本行原为陈旧项（2026-10-20 逐处复核实测）**：① `upgrade-trade-event-ledger.sql` **已在两份夹具清单末行点名** —— `MallMysqlContainer`（`EXPECTED_TABLES = 93`，93 行批注写明 "M9-fixtures 加 `ops_trade_event` ⇒ 91"，之后 MO-M12wf 再加两张 workflow 表 ⇒ 93）、`AdminItMiddleware`（`= 95`）；② 两个自灌档**装载责任已交还共享夹具**：`TradeEventOutboxIT` / `TradeEventReadApiIT` 的 `@BeforeAll` 均为 `MallMysqlContainer.ensureSchemaLoaded()`，类内 `CREATE TABLE` 计数 **0**；③ `Plan1/03-数据库设计文档.md` 已登记 `ops_trade_event` **4 处**。⇒ **无需再做**，P2 提示词作废 | ✅ 已落 |
| **R6** | **跨仓契约面（2026-10-20 已逐条核到字段级）** | `04` 契约 + 前端审查件 §5.3 | 本仓（后端拍板） | ① **散文净化已落**（WO-8）：`OpsActionController` list 口过 `safeOf` 的字段 = status_reason/verifier/impl_ref（:71-73），schema 口 = recovery_policy/lock_rule（:92-93）；`ActionRegistry.itemView()`（:302-316）**本就不下发 lock_rule** ⇒ 真源 yaml 里那 6 处 `/internal/`（impl_ref×2 / status_reason×2 / lock_rule×2）**两口都已覆盖**，⛔ 别去删真源。⇒ 本条改成「补可复验判据 + 回写前端台账」；② **`registry_fingerprint` 已落**（:69 `row.put` + :78 响应头 `X-Ops-Registry-Fingerprint` + `ops-api.yaml:176`）⇒ 前端审查件「缺 registry_fingerprint」登记**已过期**；③ ✅ **PlanSummary 态数已修（MO-WRAP-R6c，2026-10-20）**：`ops-api.yaml:252` 由 9 态「8 REJECTED / 9 STALE」改成真源 **11 态**「8 FAILED / 9 ESCALATED / 10 STALE / 11 REJECTED」；🔴 定界（核到字段级）：**前端 `OPS_PLAN_STATUS_TEXT` 本来就是 11 态全表、后端 `OpsRepairGateway` 常量也是 11 态、04 契约文本无此字典** ⇒ 错位**只在投影一处、不影响运行时**，⛔ 别去改前端。判据 = `OpsApiStatusDictTest` 三格（计划 11 / 执行 6 / 事件 7），首红恰红 1 格（只有计划态）⇒ 修 ⇒ 绿，变异（把 8 FAILED 改回 8 REJECTED）恰红 1、还原 sha `3230c721…` 全等；④ ✅ **已核并已修（一伪一真，`fca56a98`）**：**①伪** —— run 详情键名不成立（`OpsDiagnosisController:266` `put("run_id", run.get("id"))`，与 `ops-api.yaml:236` 的 `run_id: {type: integer}` 键名与类型都一致）；**②真** —— 计划列表确实没取 `created_by`（表有该列 `upgrade-ops-tables.sql:120`、投影也声明了 `ops-api.yaml:253`）⇒ 已补进列表 SELECT，**前端零改动**（`src/apis/ops.ts:1060` 归一层直接读该键）；判据 `OpsRepairPlanListFieldParityTest` 3 格（含**白名单自净**格），首红 2 / 变异 M1 恰红 2 / M2 恰红 1 / 还原 sha 全等 | ✅ 已落 |
| **R7** | **前端生产构建回落 mock** | 前端 F1~F5 收尾 | 前端仓 | F1~F5 代码面全交、dev 接真（`.env.development:8` `VITE_USE_MOCK_OPS=false`）；但 **`.env` 与 `.env.production` 都未定义该键** ⇒ 生产打包走 mock | 前端仓会话（⛔ 本仓不越界） |
| **R9** | **未推送** | 收尾 | 🔴 用户 | 🔴 **2026-10-20 09:0x 现读（更正旧数 26/30）**：`mall-dev` **dev ahead 11**（`git rev-list --count origin/dev..dev` = 11，`git status -sb` 同值；HEAD 见 `git log -1`）；未提交的 tracked 只剩你持有的 `document/docker/docker-compose-commerce-mind.yml`。前端仓 `master` **无 upstream**（`git rev-parse @{u}` 报 no upstream configured），remote `origin` 在但从未建跟踪 ⇒ 前端是否曾推过未知，要推得先 `git push -u origin master` | 🔴 **2026-10-20 09:3x 实测：本机当前连不上 GitHub，推不了** —— 代理档 `curl 52 / CONNECT tunnel failed, response 502`；绕过代理直连 `Failed to connect to github.com:443 after 21s`。⇒ 不是授权问题（你已授权），是网络。等网络恢复后一条命令即可：`git push origin dev`（现 ahead **15**）；前端仍要 `git push -u origin master` | 🔴 **网络恢复后由你或我一条命令推** |
| ~~**R10**~~ | ~~环境缺陷两则~~ | 环境线 | ~~你/运维~~ | 🔴 **2026-10-20 20:xx MO-R10 收口（用户令「开始做②③」）**：① 现证 admin/portal 两份 `mall.internal.token` 密文解出**同值**（dev 占位 4 字节，sha8 `03ac6742`）——「解不出同值」已随某轮轮换对齐、缺陷不复现；② 真凶 = mall-ai 走 env 注入（`config/ai/mall-ai-dev.yaml:6` 必填）而 `b236/ai-env.sh` 还揣着轮换前的 64 字符旧值（sha8 `7b456c4f`）⇒ 已写生成器（`.qoder-tmp/b237`，jasypt 解 Nacos 现值回写 ai-env.sh）刷新，mall-ai 与 admin/portal 同源、漂移根因拔掉；③ 附带把真模型档评测复跑（8 案单枪，`report_after.json` 新旧对照全判不回退） | ✅ 本批闭合 |

### 3.0bis 🟦 前端仓剩余 6 项（跨仓 · 出处 = `mall-admin-web/logs/2026-10-20-项目审查-前端线总计划与后端联调.md` §4）

> 前端 F1~F5 **代码面与判据已全交、八道门本轮现跑全绿**（vitest **96 文件/1203 格**、`node --test` **129/127/0/2**、build rc0、audit `pass:true`），⛔ 不是零尾巴。

| # | 项 | 现值（审查件现读） | 谁拍 |
|---|---|---|---|
| **F-1** | ~~notes / close 两口无页面入口（真欠账）~~ ✅ **已交（MO-F6，2026-10-20 07:1x）** | 详情页新增「人工处理」卡：备注输入 + 登记按钮（只写审计）、关闭按钮（仅可关状态渲染）；措辞与谓词收进 `ops.ts` 单点（`opsIncidentClosable` / `opsIncidentNoteReceiptText` / `…NoteFailureText` / `…CloseFailureText`）；判据 `tests/unit/ops-incident-actions.spec.ts` **8 格**，首红 7/8 → 首绿 8/8，两刀变异各恰红 1、sha 还原全等；五道门全绿（vitest **97 文件 / 1211 格**、`node --test` 129/127/0/2、audit `pass:true`、`cssBytes 393318→393793`、build rc0 24.04s、eslint rc0） | ✅ 已闭 |
| **F-2** | `/ai/ticket` 超时不统一 | `apis/aiMarketing.ts:60` 仍吃 `utils/http.ts:9` 全局 5000，而 `apis/workflow.ts:48` 是 10 s | 待授权（越 F5 白名单） |
| **F-3** | 60 s vs 70 s 先例 | `apis/comment.ts:95` 既有先例 = 服务端 60 s + 余量 = **70 s**，本轮落的是 60 s 整 ⇒ 真超时大概率念 axios 库话而非网关 504 原文 | 需真延时装读数（portal 没起 ⇒ 判不了） |
| **F-4** | `/ops/detail/:no` 高亮档 | 分组会展开但十条菜单项里没有对应项 ⇒ `is-active=false`（补它 = 发明一条不对应页面的菜单项） | 待拍（⛔ 擅自加） |
| **F-5** | `openGroupOf` 未注册 index 会抛 | EP `menu.mjs:304-308` 解构 undefined；可达形状 = token 清空 + 折叠翻转那一序 | 待拍（⛔ 加投机 try 咽掉真错误） |
| **F-6** | F4 卡面白名单两枚组件未建 | `PreconditionChecklist` / `RiskBadge` `find` **0 命中**，已在 `plan/AUTOPILOT_STATE.md:1716` 的 **DEV-31** 登记（已并入 `repairs/index.vue`） | 只需回填卡面理由 |

另两条**台账滞后**（顺手回写）：状态头 `api_status`（第 736 行）仍写「POST /ops/incidents 成功新建路径、SSE 真流未验」—— 实际 §15.1/§16.2 已验；`node --test` 在册 125/123 → 现值 **129/127**。

🔴 **跨仓工装陷阱（必记）**：WorkBuddy 注入的 `CODEBUDDY_SAFE_DELETE_ENABLED=1` 会让前端 `node --test` 假红 **36 fail**、`vite build` **rc 1**（夹具 `rmSync` 撞 `genie-trash.exe ETIMEDOUT`、构建撞 `SAFE_DELETE_BULK_CONFIRM_REQUIRED count:291`）⇒ **跑前端门一律先 `CODEBUDDY_SAFE_DELETE_ENABLED=0`**，判红前先看栈里有没有 `node-safe-delete-shim.cjs`。

🔴 **跨仓纪律**：前端仓有单写者锁（`plan/AUTOPILOT_STATE.md` 的 `lock_owner` 键，现读 **none**）⇒ 动前端仓**先抢锁、提交后放锁**；⛔ 不碰它的排程作业；读数只认 `git log`（HEAD）。

### 3.1 ⛔ 不做（已拍 / 他仓 / 黄线 / 已裁出范围，别再问）

- 🔴 **旧主线（批号制那条线）全部裁出范围（2026-10-20 用户令）**：`plan/05` 档 A 的 `T-42`（后台 `product/update` 先删后插）、`T-48`（退款前置加物流单号门）、`T-19`（秒杀取消可重买，需唯一键 DDL）、`T-46`（Nacos 明文口令 Jasypt/KMS）、`P-42`（PC 仓报来八行），以及 `plan/09` 里的 FA2 四条像素（已改判死账）、`pics` 写侧跨仓件 —— **一律不做、不排期、不再报**。⚠️ 唯一例外：`T-46` 的「Nacos 明文口令」属**安全面**，若哪天要动 Nacos 配置请另行提出（⛔ 不塞回本清单）。
- **M12 跨域工作流**：8.48 已拍「暂不实现」（M12wf 子线交的是 mall-ai 侧，不是翻案）。
- **FA2 四条像素判据**：`plan/09` §2.2 已改判 ⚪ 死账（H5 仓不在范围）。
- **L3 四禁动作**：永不自主执行（`execute_approved_refund` / `close_refund_request` / `reconcile_member_integration` / `flag_refund_amount_mismatch`）。
- **现库净化**：`pms_sku_stock` 110/229 两行回写属**运行期 ops 动作**，开发批不做。
- **M4 前端联调**：前端仓 F1~F5 已交，本仓侧只剩 R6 的契约净化。

---

## 4. 建议开工顺序（先小块、再大块）

`R6`（判据补证 + 回写 + **PlanSummary 态数修正**）→ `F-1`（前端 notes/close 接线，跨仓）→ ~~`R5`（夹具，半批）~~ **已落·陈旧项** → `R2`（B6 三格，1~2 批）→ `R1`（五枚动作，每枚一批）→ `R3`（评测扩 B/C，1~2 批）→ `R4`（等你拍：场景 B 预占台账）→ `R9`（你推）。

> **2026-10-20 进度（截至本轮末）**：`R6`（R6a/R6c/R6④ 三批）✅、`F-1` + `F-6` + `R7`（跨仓前端）✅、`R5` 复核后确认早已落地 ✅、`R2①` ✅（缺口闸）、`R2③` ✅（五组汇总）
> ⇒ **剩余 = `R2②`（四态+迟响应跨服务编排 IT —— 唯一"可直做但成本最高"的件）**；`R1` **等你授权**（翻 `enabled` 属需授权项 + M7 要你验收）、`R4` **等你拍**、`R9` **你推**；`R3` 已部分交付（C 域 C1 10 例，17 条规则里还有 15 条无实例）。
> **门禁基线**：`mvn -o test` 全仓 **133 类 / 670 格 / 0 失败**（本轮起点 655，五次各 +3）；前端仓 **97 文件 / 1211 格** + `node --test` **133/131/0/2**，`build` rc0、`design-audit` PASS。

> 🔴 **为什么 R6 提到最前**：③ 那格是**真缺陷**（投影 9 态 vs 真源 11 态、编号错位），前端按投影渲染会把 FAILED/ESCALATED/STALE/REJECTED 全显示错 —— 优先级高于"继续加新动作"。

> 🔴 **范围定界（2026-10-20 用户令）**：**只做 MallOps 新主线**（`Plan1/` 体系：B1~B6 / 阶段 0~6 / 卡 M1~M13 / 前端 F1~F5）。旧主线（批号制那条：`plan/05` 档 A、`plan/09` 三仓剩余）**全部裁出范围**。

---

## 5. 开工提示词（一批一贴，⛔ 别几批混一起发）

### 5.0 通用前置（每批开头都带上）

```text
你在 E:\java-agent\mall-dev（MallOps 后端线），分支 dev，AGENTS.md 最优先。
先读：Plan1/FINAL_WRAPUP_PROMPT.md（剩余清单）→ Plan1/AUTOPILOT_STATE.md §3 顶部 → 本批要动的卡/文件。
硬约束（违反即事故）：
· 三发制：判据先行 → 首红 → 首绿 → 变异恰红 → sha256 按字节还原 → 复跑终态；
· 门禁 ≥655、mall-ai ≥1103/31，只涨不降；零 DDL（要落库走 D92 四步 + document/sh/local-backup.sh）；
· 红线 pms_sku_stock 98=-24/85、102=-8/99 逐字节不动；
· 翻 enabled 的前置 = 三发制 + 变异 + live HTTP 运行时档 + 审批链端到端，缺一即假绿；
· 本机 ⛔ bash heredoc 写含中文文件（会写坏），一律 Edit/Write；起 JVM 前 env -u SERVER__PORT；
· 令牌 jasypt 解密 Nacos 现取；审批 admin/macro123、执行 test/123456（⛔ 同人）；
· ⛔ 零 push、⛔ 不代交别人 hunk、⛔ 不扩自己的授权。
收工：自己起的 JVM 全停、演示数据清、注入台账回种子 10、红线两行复验、门禁复跑、git status 只看本批该动的。
```

### 5.1 P1 — R6 跨仓契约面（最优先：③ 是真缺陷）

```text
做 R6：跨仓契约面收尾（2026-10-20 已核到字段级 ⛔ 别照旧稿重做）。
① 补判据（⛔ 不改真源）：证 GET /ops/actions 与 GET /ops/actions/{name}/schema 两口响应体里
   ⛔ 不含 "/internal/" 字串、⛔ 不含记号族 emoji（🟠🔴⛔⚠️🟡）。
   依据 = OpsActionController.java:71-73（list 过 safeOf 三字段 status_reason/verifier/impl_ref）
   + :92-93（schema 的 recovery_policy/lock_rule）+ ActionRegistry.itemView():302-316
   本就不下发 lock_rule ⇒ 真源里那 6 处 /internal/ 两口都已覆盖。
   判据落在既有 ActionRegistry/OpsActionController 测上，三发制 + 一刀变异（撤 safeOf ⇒ 恰红）。
   ⛔ 不许去删 actions.yaml 真源里的 /internal/ 与 emoji（那是运维要看的实现线索，净化只许在投影层）。
② 回写（只写本仓台账）：前端审查件「缺 registry_fingerprint」「散文未净化」两条**已过期** ——
   现证 = OpsActionController.java:69 row.put + :78 响应头 X-Ops-Registry-Fingerprint
   + ops-api.yaml:176。结论写进本仓 AUTOPILOT_STATE.md §7，⛔ 不改前端仓文件（改它走 P7 抢锁批）。
③ 🔴 PlanSummary 态数（真缺陷，必修）：ops-api.yaml:252 投影 = 9 态「…7 RESOLVED / 8 REJECTED /
   9 STALE」，真源 Plan1/03:121（DDL 注释）= 11 态「7 RESOLVED / 8 FAILED / 9 ESCALATED /
   10 STALE / 11 REJECTED」⇒ **编号错位**。先把「后端实际下发的 status 取值域」量出来
   （Java 侧计划状态常量 + 真库字典 + 一手 HTTP 读数），再按真源改投影（04 + ops-api.yaml 同步），
   并同步前端那张状态渲染表（跨仓 ⇒ 走 P7）。⛔ 只改一头 = 显示继续错。
④ run 详情键名 run_id+string vs 投影 id+int、计划列表缺 created_by ⇒ 同批定位，读数先落 §7 再改。
```

### 5.2 ~~P2~~ — R5 已落（提示词作废，⛔ 别照抄执行）

> **2026-10-20 复核更正**：本提示词描述的三件事**在仓里都已成立**（夹具两处点名 + 表数 93/95、
> 两个 IT 改走 `ensureSchemaLoaded()`、`Plan1/03` 登记 4 处）。
> 当时判它"未做"，是因为审计只读了 `EXPECTED_TABLES` 行的批注头、没读 `SCHEMA_SCRIPTS` 数组末行。
> **保留原文仅为留档**：如果将来有人再判"夹具缺 `ops_trade_event`"，请先跑
> `grep -n "upgrade-trade-event-ledger.sql" mall-portal/src/test/java/com/dev/mall/portal/it/MallMysqlContainer.java mall-admin/src/test/java/com/dev/mall/it/AdminItMiddleware.java`
> 看到两行命中就说明已落，⛔ 不要重复"再挂一次"（重复挂会在 `ensureSchemaLoaded` 里重复执行同一份脚本）。

```text
做 R5：把 ops_trade_event 进 IT 共享夹具。
· 现状：DDL 在 document/sql/upgrade-trade-event-ledger.sql（含 uk_trade_event_idempotency），
  但 MallMysqlContainer / AdminItMiddleware 的 EXPECTED_TABLES 与 SCHEMA_SCRIPTS 没点名它。
· 做法：两份夹具清单各加一行 + 表数断言同步（⛔ 别整份重灌 mall.sql —— 那是 2023 上游样板，
  重灌会把运行时数据灌进基线并把 upgrade-*.sql 增量链打成重复列，此坑批335 已踩过）。
· 判据：扩一格 IT，证「夹具库起来后 ops_trade_event 在位且可写可读」+ 装载断言；
  三发制 + 一刀变异（摘清单那一行 ⇒ 恰红）。
· 顺带：在 Plan1/03 数据库设计文档里补 ops_trade_event 那一张（第 10 张 ops 表）的登记。
· ⛔ 不动现库；⛔ 不改 upgrade-trade-event-ledger.sql 的表结构。
```

### 5.3 P3 — R2 B6 三格补齐

```text
做 R2：B6（安全与效果验收）欠的三格证据，逐格成批，一格一提交。
① 权限绕过那格（真缺口）：portal 开发数据源现仍是 root ⇒ 数据库侧最小权限约束不成立。
   先只读量清楚「portal 运行时到底用哪个账号连库、有没有 ops_* 之外的写权限」，把读数写进 §7，
   ⛔ 不许直接改数据源配置（那是环境/运维面，改了会让别人会话连不上）。
   判据补法：在 OpsAccountGuardIT 里加一格「应用账号（非 root）直写业务表被拒」的活体判据；
   若本机结构上做不到，就如实标 🟡 并写明「为什么做不到、要谁才能做到」。
② 四态 + 迟响应那格：补一条**跨服务编排** IT —— 「恢复扫描先夺权 ⇒ 迟到的 portal 回调 409 零写」
   （现只有分侧证据）。判据要指名到「迟到那发回什么码、库里零变化」。
③ 五组硬门：把「五组」逐组列出来（照 Plan1/00 §2 横门四条 + 8.13 十条归组），
   每组给一个可复跑的命令 + 现值读数，写进 AUTOPILOT_STATE.md §7；缺哪组就标 🟡 并写明缺什么。
   三发制照旧；⛔ 不许把 41 格全绿当成「五组全绿」充数。
```

### 5.4 P4 — R1 五枚动作启用（每枚单独一批，模板照 A-4）

```text
做 R1 的第 N 枚：动作 `{ACTION}`（可选集合：restore_order_visibility / reconcile_refund_status /
reconcile_order_stock_delta / handle_return_apply / reconcile_coupon_quota）。
开工前先读 document/ops/actions.yaml 里该 action_id 整条，把 lock_rule / preconditions /
idempotency_scope / verifier 逐字当实现规格；现成实现在 impl_ref 那一行，先读它 ⛔ 别另起炉灶。
八步（模板出处 = 提交 641a8d7b 的 reconcile_receive_status）：
① portal 受控执行件（Service + DAO/Mapper + InternalOpsReconcileController 的 POST 口；
   路径先拼「类级 @RequestMapping + 方法级」再探活 —— A-4 曾漏 /reconcile 前缀被 404 抓出）；
② admin：PortalOpsClient 新方法 + OpsRepairGateway 执行器（体里只有 params 的键）
   + OpsRepairVerifier 判定集（Readings 独立重算，⛔ 复用 portal DAO）
   + 两个测试桩（OpsRepairGatewayIT.StubPortal / OpsRepairVerifierTest.Fake）同步；
③ 新建 IT：三发制（首红=编译级 stash 法 → 首绿 → 两刀变异各恰红 → sha256 还原全等 → 复跑终态），
   刀要行为可分（11-6 那次「摘已一致跳过短路」不可分，改成「写半永假」才咬住）；
④ live HTTP 档：匿名 401 / 错令牌 401 / 门控 404 / 200 正案 / 200 幂等 / 409 状态机外 / 404 目标不存在；
⑤ 审批链端到端（admin 审批、test 执行，execute 带 If-Match: plan.version）；
⑥ 翻 enabled=false→true，同时翻新 impl_ref / lock_rule / status_reason；
⑦ ActionRegistryIT 计数同步（启用 +1 / 未启用 −1 / 冻结格翻面 / needs_api 档无住户改判）
   + 门禁 ≥655 + mall-ai ≥1103/31 + docs/api 同步；
⑧ 收工八条。
🔴 每枚只做一枚，做完就提交，⛔ 顺手做下一枚。
```

### 5.5 P5 — R3 评测扩到场景 B/C

```text
做 R3：评测集扩到场景 B（订单取消库存未释放）与场景 C（退款成功售后未推进）。
· 现状：evals/ops_diagnosis_cases.json 45 例，incident_type 只有 PAY_ORDER_MISMATCH(34) 与
  PAY_AMOUNT_MISMATCH(11) ⇒ 场景 B/C 实例 0 条。检测规则侧已有：C1 STOCK_LOCK_LEDGER_MISMATCH
  （场景 B）、B6 REFUND_DONE_STILL_PROCESSING（场景 C，只读档）。
· 做法：按 05 §4 的形制补 B/C 两族模板与实例（先各 6~8 例，⛔ 一次铺 30 例），
  每例自带 expected_action 与判据；离线档跑通再谈真模型档。
· 判据：扩 test_ops_diagnosis_eval.py 的格，证「B/C 两族各自被检出且归并指纹不串」；
  三发制 + 一刀变异（摘 B6 或 C1 的规则条件 ⇒ 恰红对应族）。
· 🔴 真模型档七判全过现为 0/8 —— 那是既有读数，⛔ 本批不许为了「让它变绿」改判分器或剧本；
  要动判分语义属黄线，先停下问。
· ⛔ 不建「订单维度预占台账」（那是 R4，等用户拍）。
```

### 5.6 P7 — 前端仓那一批（跨仓 · 单写者锁）

```text
做前端仓那一批（跨仓，E:\java-agent\mall-admin-web，分支 master）。
开工前（认现场 + 抢锁，⛔ 跳过即撞车）：
· git log --oneline -1 + git status --porcelain（tracked 改动须为 0，现值只有 4 项在册 ??）；
· 读 plan/AUTOPILOT_STATE.md 的 lock_owner 键现读（须为 none，否则停下报我）；
  抢锁 = 整行写成 lock_owner: MO-FX-<ISO时刻>；收口**产物先提交才放锁**（放锁笔与产物同批可核）；
· ⛔ 不动它的排程作业；⛔ 不动别人的 hunk；⛔ 不 push。
门禁一律带 CODEBUDDY_SAFE_DELETE_ENABLED=0 跑（否则 node --test 假红 36、vite build rc1）：
  node node_modules/vue-tsc/bin/vue-tsc.js --build         # rc 0
  node node_modules/vitest/vitest.mjs run                  # 现值 96 文件 / 1203 格
  node --test                                              # 现值 129/127/0/2
  node scripts/design-audit.mjs --json                     # 现值 pass:true / cssBytes 393318
  node node_modules/vite/bin/vite.js build                 # rc 0
本批可选件（一件一批）：
· F-1 notes/close 接线（真欠账）：src/views/ops/incidents/detail.vue 接
  addOpsIncidentNoteAPI(ops.ts:755) 与 closeOpsIncidentAPI(:764)；判据 = 新 spec 证
  「点了才发请求 / 服务端原文上屏 / 失败不假装成功」+ 变异（撤调用 ⇒ 红）+ 接线格。
· F-6 卡面与台账回填：把 DEV-31 的理由（PreconditionChecklist/RiskBadge 已并入 repairs/index.vue）
  回填到 cards/F4；回写状态头 api_status（POST /ops/incidents 与 SSE 已验）与 node --test 129/127。
· R6③ 的前端半边：若后端已把 PlanSummary 投影改成 11 态，本批同步前端状态渲染表（⛔ 单边改）。
· ⛔ F-2（/ai/ticket 超时）/ F-3（60 vs 70 s）/ F-4（detail 高亮）/ F-5（openGroupOf 抛错）
  属待拍或待授权，本批不许顺手做。
收工：放锁 + 提交、git status 归零、自己起的 vite/浏览器进程停净。
```

### 5.7 P8 — 收工自检（每批末尾单独发）

```text
收工自检，逐条给一手读数（⛔ 不许照引上一棒、不许写"应该"）：
1) tasklist java.exe 是否 0；我起过的容器是否收掉（用户起的 cm-mysql/cm-nacos/cm-redis/cm-rabbitmq ⛔ 不动）；
2) 演示数据是否清干净（incident / run / plan / execution / 审计 / 专用单 / 专用 SKU / 台账行）；
3) 注入台账种子是否 = 10；
4) SELECT id,stock,lock_stock FROM pms_sku_stock WHERE id IN (98,102) ⇒ 是否仍 98=-24/85、102=-8/99；
5) mvn -o test 是否 BUILD SUCCESS 且 ≥655；mall-ai pytest -q 是否 ≥1103/31；
6) 本批是否零 DDL、零现库写（写过就说明走了 D92 四步 + 备份）；
7) actions.yaml 与 ActionRegistryIT 是否同步；
8) git status：tracked 改动是否只有本批该动的，⛔ 无 push。
有一条打不上勾就当场补，补不完如实标 🟡 并写明卡在哪。
```

---

## 6. 现场（2026-10-20 05:5x 本会话现跑）

- `git log -1` = **`50bcc5fa`**（2026-10-20 05:46:43，`fix(gateway): /mall-ai/** response-timeout 60000→150000`）⇒ 🔴 **有并发会话在本仓提交**（v1 里「网关超时那枚未提交等你拍」那条**已被别人提交**，工作树现已干净）。
- 🔴 **2026-10-20 09:0x 现读更正**：`dev` **ahead 11**（旧记 26 已过期），⛔ 零 push；tracked 未提交只剩用户持有的 `document/docker/docker-compose-commerce-mind.yml`。
- java 进程 0 / 容器 0 / `plan/.automation.lock` 空闲。
- 前端仓 `mall-admin-web` 末笔 `9e9210e`（05:47:28，F5 SSE 超时实测），工作区只有 4 项未跟踪。
