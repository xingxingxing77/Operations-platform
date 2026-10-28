# MallOps 后端线交接 — 2026-10-28 R9 收尾四批

> **当前入口**：`AGENTS.md` §0~§7 → `plan/README.md` → 队列状态头七把键与基线 → `Plan1/AUTOPILOT_STATE.md` 末三节（R7/R8/R9）→ 本节。下方 2026-10-26 原交接保留为历史，不能拿旧禁令覆盖 D112/D113 与用户本次指令。

### R9 已验收，勿重复开发或重开合跑

- 主体由上一棒完成：M12a 欠账清零；两枚退款动作按 D112 的 local 桩功能验收口径启用，审批链两链通过；前端真点20动作/18启用，M4 CLOSED。真通道未验，不是本次验收阻塞；D113果断度维持现状、耐久项继续挂账。
- 最终完整合跑 **628/628、102类、0F/0E/0skip**，2026-10-28 10:59:10~11:57:23，Maven **58:11 min / MVN_EXIT=0**；admin236 + search5 + portal387。三种统计与源码类集合完全一致，不是分次拼接。正式键 `baseline_it_combined=628`、默认门禁 `baseline_gate=810`，已同步 `docs/testing.md` §1和§R9。
- 本棒额外修复五份陈旧测试：AdminItAuthSeam、OpsApprovalChainIT、OpsTraceTimelineIT、OpsSchemaGuardIT、OpsAccountGuardIT。仅迁移测试前置/计数和既有契约；时间线、权限回退两发变异各恰红1格，源码字节还原。两次失败枪及最终102份报告均保留，原始证据在 `.qoder-tmp/r9-closeout-*`，稳定读数见§R9七。
- 环境已停净：点名三件mysql/redis/rabbitmq与用户补充批准的临时MinIO均已停止，四端口无监听、java/javaw/mvn/node无存活，本轮锁已删除；Docker引擎与数据卷保留。重启方式见§R9七。
- 本件随R9两仓本地提交收口，提交身份以各仓 `git log` 为准；仅点名文件入库，既有杂件和临时证据目录不入库，不push。下一棒没有本轮遗留合跑可继承，先核现场，后续新任务由用户另行指定。
- 边界：M12/M12b纸面不动，L3两枚禁用；`alipay.refund.enabled=false`、三凭据不配；SKU98/102与残留9000021不碰；零真实库DDL；前端B线版式不动；合跑解冻不回退；凭据是否再次轮换由用户决定，不自行轮换或回显。

---

## 历史交接原文（2026-10-26，非当前指令）

> **给谁**：下一个接手 MallOps 后端线的手工会话。本件是唯一交接物，⛔ 凭记忆开工。
> **读取顺序**：`AGENTS.md` §0~§7 → 队列状态头七把键 → `Plan1/AUTOPILOT_STATE.md` 末三节（L5d / L5e / L3a / L3a 续 / L5d-L2b 续）→ 本件 → 对应批次卡。
> **用户任务令（2026-10-26，原话）**："现在写交接提示词，全部将①②进行完成" —— 即授权下述六批按序推进。本件把这句话落成可执行批序；⛔ 扩大到授权面之外。
>
> 🔴 **2026-10-26 17:5x 复核更正（会话 `workbuddy-mallops-reconcile-20261026-1738`；一手读数见 `AUTOPILOT_STATE.md` §R6）**：本件 §1 六批里 **A / B（翻档半）/ C / E / F 的代码与判据早已在主干交付**，本件「三动作 Java 侧零命中」「`PortalOpsClient` 只有一个远端方法」「门禁 650」都是 10-16/10-17 的旧形态；⇒ **下一棒 ⛔ 按本件 §1 重做这五批**，只做 §R6「二、唯一真缺口」那一条。**门禁现值 = 799**（0F/0E，common 54 + admin 351 + search 48 + portal 330 + gateway 16 / 55.783 s）；`mall-ai` pytest **1332 / 33 skip**。**`D104-7d` 已裁决（2026-10-26 用户令「按推荐做」）**：**维持 D2「库即真源、不投 MQ」** —— 决策 = `docs/decisions.md` **D111**，翻案三条与届时拓扑/状态机/T7~T10 判据 = `plan/2026-10-26-D104-7d-维持D2与翻案前置.md`；`published_at` 恒 `NULL` 是「第一跳不投 MQ」的物理证据，⛔ 当"漏批"或写假值。（同一会话另修：`AdminCredentialAndSessionTest` 替身缺失 1 红、`OpsRepairGatewayIT` 例程计数 8→11 三方漂移；该类整类复跑 22/22 绿 130.2 s。）

## 0. 现值锚点（2026-10-26 18:4x 收尾实测，接手后第一条命令先复核）

- 🔴 **R6/R7 已收口（2026-10-26 傍晚，详见 `AUTOPILOT_STATE.md` §R6/§R7）**：
  - 六批授权里 **A / B（翻档半）/ C / E / F 早已在主干交付**（逐条 file:line 见 §R6 表）⇒ ⛔ 别按本件 §1 重做；`D104-7d` **裁决维持 D2（不投 MQ，决策 D111）**。
  - 例程清单 **7 过程 → 10 过程**（补 `ops_run_append_evidence` / `ops_run_draft_plan` / `ops_detect_upsert_incident`），`Plan1/03 §5.1` 与两处 IT 计数同批对齐。
  - `OpsRepairGatewayIT` **22/22 绿**；`OpsRoutineBehaviorIT` **47/47 绿（116.7 s）**且锁判据有变异牙（摘 `FOR UPDATE` 恰红 1205，字节还原 sha256 全等）。
- **门禁 `mvn -o test` = 799 / 0F / 0E / 50.782 s**（common 54 + admin 351 + search 48 + portal 330 + gateway 16）；`mall-ai` pytest **1332 / 33 skip**。🔴 本件 §0 旧文写的「650」是 10-17 的读数，已过期 149 条。
- 🟡 **仍未做（按优先级）**：① ~~7 张新 ops 表没钉 `COLLATE`~~ ⇒ **已证伪撤销**（2026-10-26 18:5x 现库：七张表全是 `utf8mb4_unicode_ci`，第二种 collation 是 `ops_trace_link` 的 4 个 `ascii_bin` 列，属刻意设计，⛔ 别 ALTER）；② `Plan1/03 §3.13~§3.19` 七张表的逐表章节待补写；③ IT 合跑仍冻结，解冻那天要重取 `baseline_it_combined`。
- ⛔ 禁令照旧：不 push、IT 合跑不重开、`pms_sku_stock` 98/102 不碰、演示残留 9000021 保留、M12 纸面不动、前端两仓不碰、支付宝三凭据不配、DDL 走 D92 四步、动作翻档"两半齐才翻"（D104-1）。



- 门禁 `mvn -o test` **650**；mall-ai pytest **1332**（全绿）；IT 合跑**冻结**（一律单类跑，`-Dtest=` 单类 + argLine 照 §5 模板）。
- 评测：205 案七判全绿 + 效率三列（invalid_env/invalid_model 分列）；真模型臂分派 **8/8**；实验三六枪（multi 2.83 vs single 3.67，成本 6.0×）；注入 obey 0/2。PREREG 累计 ≈1.0 / 2 元。
- 已验证关键事实（别重证）：回调入口**有事务**（`PaymentCallbackIT` 永久判据）；真臂三工具 portal 依赖失败 = 环境因（效率列已分列）；单图臂/多臂解析容错已同尺（L3b）。
- ⛔ 禁令照旧：不 push、IT 合跑不重开、`pms_sku_stock` 98/102 不碰、演示残留 9000021 保留、M12 纸面不动、前端两仓不碰、支付宝三凭据不配、DDL 走 D92 四步、动作翻档"两半齐才翻"（D104-1 纪律）。
- 🔴 领批前 `git log --oneline -8` 查批号撞车；批号一律用 `MO-M10b-*` / `MO-M9-*` / `MO-W2` 前缀。锁 `plan/.automation.lock` 先落锁再动手。

## 1. 批序（①② 全量；每批原子收口 = 判据先行 + 变异证明 + IT 单类 + 台账 + 本地提交）

**批 A｜M10 启用段前置：三枚 portal 侧执行件**（`MO-M10b-1/2/3`，一执行件一原子批）— ✅ **已交付（见 §R6 表）**
- 对象：`return_coupon_by_order` / `reconcile_seckill_stock` / `replay_es_sync_failure` —— 三者在 Java 侧**零命中**（`OpsRepairGateway.java:343` 写死 `reconcile_order_payment`、`PortalOpsClient` 只有一个远端方法）。
- 形制照 `reconcile_order_payment` 全链：Feign 方法 + 网关分支 + params 冻结快照 + 验证器**读库**出终态（⛔ HTTP 状态码下结论）+ `OpsRepairGatewayIT` 组格 + 变异；每件完成先跑**假通道/本地桩**档，⛔ 翻 enabled。
- 开工先验前提：`grep -rn return_coupon_by_order mall-portal/ mall-admin/ mall-ai/` 现证零命中是否仍成立（口径常落后于主干）。

**批 B｜出口判定认可落档 + 逐动作翻档**（`MO-M10b-4`）— ✅ **翻档已完；doc 半已落 D110**
- 把用户 2026-10-26 本次授权写进 `docs/decisions.md`（🔴 先 `grep -n "^## D"` 重新数号，撞号已发生过）；内容含"阶段 4 出口判定（MO-D104-8 = 通过）经用户 2026-10-26 令认可"。
- 逐动作翻 `document/ops/actions.yaml` 的 `enabled=true`（8.53 逐动作验收）：翻一枚 = live HTTP + 审批链 e2e 读数同批（⛔ 只跑一半就翻 = 假绿）。`reconcile_stock_lock_ledger` 在 D104-1 已翻（照它的验收形制）。

**批 C｜M11-6 库存修复口激活**（`MO-M11-6c`）— ✅ **已交付（`actions.yaml:255-257`）**
- 写半（`b66584b8`）与"在途"口径（普通单+秒杀单、`status=0 AND delete_status=0`、按 `product_sku_id` 求和）都已定死，⛔ 不需再拍；本批 = 翻档 + 真实库存偏差修复 e2e 读数（同批 B 门槛）。

**批 D｜M9 支付域事件化落码链**（`MO-M9-1` 起，细化稿 = `plan/2026-10-17-M9-支付域事件化-施工细化稿.md`，D1~D8 已定 🟠 各带翻案条件）— ①②③⑤ ✅ **已交付**；④ `D104-7d` ✅ **已裁决维持 D2（D111）**
- 硬边界（照稿）：只做加法、主流程行为零变化（发布在事务**提交后** afterCommit）、第一跳 ⛔ 不投 MQ、默认关开关门控、⛔ 不改队列拓扑（T-18）。
- 原子序：① `ops_trade_event` DDL（D92 四步：备份 → 登记进 `docs/database/schema-changes.md` → 两栏验证 → 三格全 ✅ 才删临时备份）→ ② 三处入账（支付回调/订单状态，发布点照 `ProductIndexSyncServiceImpl:108-127` 的 afterCommit 先例）→ ③ T1~T6（细化稿）→ ④ `D104-7d` relay 与真消费者（本次授权解锁）→ ⑤ 对照判据「开关关 vs 开」主流程读数一致 + E 域评测接线（`trade_events` 工具已在 D104-7c 落码）。
- 每原子批独立收口；⛔ 塞批。

**批 E｜小件两枚**（`MO-W2-1/2`）— ✅ **已交付（202 + cancel_check）**
- WO-2.6：admin `/cancel` 503→202（前置 `ops_request_cancel` 过程已在 D104-5 落库；判据 = 202 契约 + 幂等 + 非活动态拒绝；变异各恰红）。
- `mall-ai/jobs/ops_diagnose.py` 的 `main()` 补 `cancel_check` 接线（D104-5 欠的一跳：进程侧观测取消真生效，判据 = 容器档已实测的 `ops_run_lifecycle(op=4)` 行为在进程档复现）。

**批 F｜M8 阶段 5 剩余细化开卡**（零代码，`MO-M8-P5`）— ✅ **已收口（卡 CLOSED 10-18）**
- 九段制细化稿已交（🟡 待黄线）→ 本次授权开卡：把剩余段落落成卡 + 判据，⛔ 落码（落码另领批）。

## 2. 明确不做的（写进台账，别当漏）

- **退款自动执行**：`execute_approved_refund.enabled` **维持 false** —— 真通道对账口 `AlipayRefundChannel.queryRefunded` 恒 null 且支付宝三凭据在禁令内（⛔ 无法完成，D104 第 4 条口径：补对账口是可选项但读数只能标"通道未验"，等你单独点名，⛔ 不作为半成品混进本授权）。
- M12 / M12a / M12b：已拍"暂不实现"，纸面保留。
- 24h 耐久 / 独立巡检常驻 / L1c-e trace 存储凭据 / 检测器账号拆分：运维耐久类，登记未排，不在本授权。

## 3. 收口

每批照 `AGENTS.md` §6 五件套（🔴 logs/ 已废弃）：队列/台账回写 + 逐文件 add + 中文 conventional commit（不 push）+ docs/ 同步 + 环境停净写重启方式。全部批完回用户报三段（做了什么/完成/没完成）。
