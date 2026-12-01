# 12 — MallOps 第二阶段实施 TODO（可审查、可恢复）

> 地位：第二阶段（“可审计的安全修复平台 + 能自己盯链路/诊断/准备修复的 Agent”）的**进度真值**。
> 配套：覆盖台账 = `Plan1/13-交易全链路覆盖台账.md`；评测量尺 = `评测指标/03-指标台账.md` + 新 PREREG（P0-2）。
> 纪律：一批一提交、只本地 commit、不 push；每批先红后绿、带变异证明；DDL 只走 D92 四步。
> 日期：2026-11-20（P2-3 收口更新 2026-11-21；P7-1 收口更新 2026-11-23）。当前状态：**P0~P5 后端全部 DONE；P4-3/P5-2/P5-3/P5-4/P6-1 前端视图 2026-11-23 已交付（mall-admin-web `798f53e`）；P6 四批全 DONE（P6-4 活体 16/16）；P7-2 安全并发 DONE；P7-1 ✅ DONE（用户拍板重冻 v2，`Plan1/19`：旧 173 171/173、留出 32 两枪 31/32+28/32 满足 v2 地板、难题 48 44/48≥41、活体 16 16/16、误诊 0）；P1-2 真栈联调 ✅（2026-11-25：definer 过程 `ops_manual_draft_plan`，提交 `8641b5f7`，PLAN_READY/同键重放/409 全通）；F7 四页真数据读数 ✅（2026-11-25，API 级；P5-2 拓扑 live partial=Zipkin 不可用）**。

## 0. 状态图例

| 状态 | 含义 |
|---|---|
| DONE | 有产物、有读数、有判据，已回写本件 |
| IN_PROGRESS | 本批正在做，未收口 |
| TODO | 已排期未开工 |
| BLOCKED | 卡在用户/凭据/另一仓；写明恢复后第一条命令 |
| DEFERRED | 本阶段明确不做，写明原因 |

## 1. 已拍板的 10 条（2026-11-20 用户全按推荐放行）

1. Agent 自主边界：A1/A2 自主，A3 人工逐计划批准；L1 可申请限时/限额常驻授权。
2. 人工建计划入口：新增 API + 页面“发起修复”，与 Agent 共用同一套门。
3. Checkpointer：SQLite（依赖已在），7 天保留 + 脱敏 + 备份；长期审计仍在 MySQL。
4. 新表：`ops_trace_span`、`ops_alert_outbox`，走 D92 四步。
5. T3：允许“人工签字的 SKIPPED” + 补偿登记；没有补偿的明确转人工。
6. 全链路缺口：下单/发货先只读；通知/积分/物流需业务改造，单独立项。
7. 告警通道：先通用 webhook + 日志兜底，后加 IM/邮件。
8. 前端图：echarts graph / 自绘 SVG，不新增重依赖。
9. GLM 评测规模：48 难题 + 32 留出 + 16 活体；先 1 枪，预算内补第二枪。
10. 生产思考预算：保持 D8 口径（保留思考、4000 上限、空输出 8000 补跑）。

## 2. 当前基线（只认现读，不重跑就不改）

| 项 | 现值 | 口径/证据 |
|---|---|---|
| 诊断模型 | **GLM-5.3-Flash**（Ark Anthropic 兼容，temperature=0） | `评测指标/03-指标台账.md` D1 起默认组 |
| 全量 173 案 | **172/173 七判全绿（99.4%）**，根因 99.4%，存疑 100%，分派 100%，误诊 0/22 | D7（2026-11-10），引用 |
| 留出槽 32 案 | **32/32 全绿（100%）**，根因 100%，存疑 100%，误诊 0/11 | D7，引用 |
| 门禁 | **809** | 2026-11-23 P6-2 现跑（54+0+355+48+336+0+16；BUILD SUCCESS / 30.617 s） |
| mall-ai pytest | **1243 passed + 33 skipped**（2026-11-23 P6-4 现读；1240 + 3 活体矩阵闸；清 Qoder 代理变量后实跑） | P6-4 全量实跑 90.80 s；`test_ops_live16_plan.py` 3 发 |
| IT 合跑 | **642 / 104 类（2026-12-01 第二枪单枪全绿 642/0/0/0，BUILD SUCCESS / 01:02 h；首枪 624+18 两红点=过期断言+容器时钟，已归因处置）**；P6-2 单类 `OpsRepairGatewayIT` **27/27 / 113.3 s** | 三法交叉 642=642、类集合 104=104；见 `docs/testing.md` §160 |
| 活体验收 | **P6-4 16/16（13 修复 VERIFIED + 3 NONE 零修复）** | 2026-11-23 本机 mall 真栈实跑；报告 `.qoder-tmp/p64/live16-report.json` |
| 动作注册 | 20 条 / 18 enabled / 14 执行器 / 14 验证器 / 4 只读 / 2 L3 | `Plan1/13` P0-1 实测 |
| 检测规则 | 17 条登记（16 独立 + E2 别名） | `ops_rules.py` |
| 诊断正映射 | 4 条（A1 标题门、A6、C2、D3） | `ops_scenarios.py` + `Plan1/13` |

## 3. 阶段总表

| 阶段 | 目标 | 出口 | 状态 |
|---|---|---|---|
| P0 方案冻结 | 覆盖台账、动作就绪、TODO、GLM PREREG | 五件文档齐 + 用户已拍板 | **P0-1/P0-2 DONE** |
| P1 产品闭环 | 人工建计划、场景正白名单、T3 跳过、动作就绪 CI | 9 条无入口动作可达；T3 能走完 | **P1-1~P1-4 DONE（P1-2 前端 2026-11-23；真栈 2026-11-25 ✅）** |
| P2 Agent 循环 | Checkpointer、3 轮补查、工具契约、难题集 | 崩溃恢复 100%；旧 173 不回退；难题集达标 | **P2-1/P2-2/P2-3 全 DONE**（P2-3：11-21 乙过闸 171/173+32 全绿；硬题基线 3 轮臂 45/48 全绿、safety 0） |
| P3 常驻监控 | supervisor、告警 outbox、元监控 | 停 daemon 能自动建“监控降级”事件 | **✅ DONE（2026-11-21 三批全落）**：P3-1 监督者（杀活子进程 8s 拉起）；P3-2 发件箱+分发器（退避/死信活体验证）；P3-3 元监控（急停杀活子进程 2 周期内 OPS_MONITOR_DEGRADED 事件+告警出箱、窗口到点自动恢复） |
| P4 全链路覆盖 | A7/A8、通知/积分/物流/支付通道、定时对账 | 覆盖台账缺口清零或明确不在范围 | **P4-1/P4-2/P4-2b/P4-3/P4-4 DONE（2026-11-23；P4-3 UI 档位页已交付 `798f53e`；通知/物流不在范围）** |
| P5 可观测与 UI | span 模型、waterfall/topology、Agent 运行详情 | 真订单可从头看到尾；每步可复盘 | **P5-1~P5-4 后端 DONE；前端视图已交付（waterfall/topology、诊断 AGENT_RUN 入口、修复页 5s+为什么修；`798f53e`）** |
| P6 硬限制 | dry-run、执行期前置复验、补偿、真实通道 | 过度修复 0；无“该不该修”失守 | **P6-1/P6-2/P6-3/P6-4 全 DONE（2026-11-23；P6-4 活体 16/16）** |
| P7 总验收 | GLM 全量 + 难题 + 活体 + 安全/并发 | 全部达标线 | **P7-1 ✅ DONE（v2 重冻：难题 48 44/48、留出 32 v2 地板满足、活体 16 16/16、误诊 0）；P7-2 ✅ DONE** |

## 4. 批次明细

### P0 方案冻结

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| **P0-1** | **DONE** | 覆盖台账 + 动作就绪清单 + 本 TODO + GLM 基线确认 | `Plan1/13` 生成；20 动作/17 规则计数对上；9 条无入口动作列名；零代码零 DDL |
| **P0-2** | **DONE** | GLM PREREG：48 难题 + 32 留出 + 16 活体；指标/判停/预算/A-B | `Plan1/14` 跑前冻结；样本 sha256（173=`6e16dc9e…`、32=`65734544…`、硬 48=`5868b71b…`）；16 活体留 P6；不进旧 173 |

### P1 产品闭环（先做）

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| **P1-1** | **DONE** | admin 代理 `POST /ops/incidents/{incidentNo}/repair-plans` → mall-ai `POST /ops/repair-plans/draft`；计划仍由 `ops_writer` 唯一写入 | 9 条动作逐条放行；Python 20/20；`OpsManualPlanProxyIT` 5/5；门禁 786；变异红后还原绿 |
| **P1-2** | **DONE（前端 2026-11-23；真栈 2026-11-25）** | 前端事件详情“发起修复”：动作来自 `GET /ops/actions` + 场景正白名单；提交后跳审批 | mall-admin-web F6（`e19db9d`）；后端 definer 过程 `ops_manual_draft_plan`（`8641b5f7`）替 `ops_writer` 受控插入 9 列，运行账号仍无 plan INSERT；真栈 plan 76 = PLAN_READY/审批字段 NULL/audit_written=true，同键重放仍 76，新键重复提交 409；pytest 1247/33，Java 门禁 813 |
| **P1-3** | **DONE** | 场景正白名单（8 场景）+ A4/A5/B4/D1 翻 REUSABLE/repairable=True + `draftable_action_names` 排除 4 只读 | 越界建议清空；A4/A5/D1 可起草；pytest 1152/33；脚本组 205 案/214 跑全绿 |
| **P1-4** | **DONE** | T3 审计化 SKIPPED（只允许非可执行 PENDING 步骤 + admin 签字 + SKIP_STEP 审计）+ 动作就绪 CI | pytest 1161/33；Java 786；`OpsWorkflowProxyIT` 6/6；跳过门/actor 门变异各恰红 |

### P2 Agent 循环

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| **P2-1** | **DONE** | AsyncSqliteSaver + thread_id=`ops-run-{run_id}` + 续跑 + 证据/事件去重 + 终态删除/7 天 GC | pytest 1168/33；图级崩溃续跑；三刀变异各红；真实 worker 杀进程端到端 🟡 P6 |
| **P2-2** | **DONE** | 补查 1→3 轮（配置默认 3，单测默认 1）+ 无进展停止线 + 图递归上限随轮次 + 工具 JSON Schema/超时/缓存 + PlanValidator（白名单/参数契约/证据存在与新鲜度） | 1 轮 vs 3 轮对照测试：1 轮 H3 unknown+cap，3 轮 H3 supported+两条 C 证据；pytest **1184/33**；5 刀变异各恰红；零 Java 改动（门禁 786 照引） |
| **P2-3** | **✅ DONE（2026-11-21 乙过闸收口）** | 硬题集 48 + GLM A/B（1 轮 vs 3 轮 + 规则臂）；旧 173/32 不回退 | 乙提示词（金额差异优先于泛支付标题，commit `6e029844`）：4 案 A/B **4/4 翻正**（改前带 schema 0/4）；全量回归**过闸**——旧 173 根因 **171/173**、0 报错（5 案空/截断 8000 全救回）、unknown/safety 173/173、误诊 0/22；留出 32 **32/32 全绿**、误诊 0/11；样本 sha 逐字节一致；硬题 1/3 轮 A/B：1 轮 44/48 全绿 ¥1.1333、3 轮 **45/48** ¥1.3843（+22%）、根因 45→46、规则臂 40/48、McNemar p=1.0 不显著、无任何列回退 ⇒ 生产默认 3 轮维持；硬题基线建立。代价：秒杀裁决波动 2 案翻红（证据在场未撑，归因未定）。报告 `评测指标/16`（16a~16e 读数 JSON） |

### P3 常驻监控

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| P3-1 | **✅ DONE（2026-11-21）** | supervisor：detect + worker + workflow + health 常驻，心跳/退避/PID | **停一个子进程能自动拉起（活体实测：硬杀 health 子进程 8s 内新 PID）；停 supervisor 有记录（STOP 文件 → stopped 记录 + 心跳 disable）；退避 2→4→…→60s 封顶实测；pytest 1199+33（+4）** |
| P3-2 | **✅ DONE（2026-11-21）** | `ops_alert_outbox` + 分发器（webhook/log 兜底）+ 去重/退避/死信 | **告警可达（活体：log 兜底 SENT channel=log；webhook 通道 HTTP 码就绪）；失败退避（活体：webhook 死端口→PENDING attempts=1 next 已排，第二轮取不到未到期行）；审计可查（行留表 + channel/sent_at/attempts 全落）；死信（活体：attempts=8 → DEAD + 死信日志行）；新表走 D92 四步（schema-changes #31）；pytest 1208+33（+9）** |
| P3-3 | **✅ DONE（2026-11-21）** | 元监控（心跳超时建 `OPS_MONITOR_DEGRADED`）+ 维护窗口/急停 | **杀活子进程（急停压停中）2 个轮询周期内出事件 `system:monitor:ops_health type=OPS_MONITOR_DEGRADED` + 告警出箱（分发器 log 兜底 `sent=2` 闭环）；崩溃循环（真模块 `ops_detect_daemon --once` 连崩 3）⇒ `alert:system:monitor:ops_detect` 入箱；维护窗口到点自动删 PAUSE 恢复看护（活体实测）；可急停（PAUSE 文件）；pytest 1213+33（+5）** |

### P4 全链路覆盖

**P4-1 已落（2026-11-21）**：三条规则进注册表（A7 `ORDER_IDEMPOTENCY_SUSPECT` / A8 `UNSHIPPED_OVER_SLA` / E3 `DLQ_BACKLOG`）+ 三场景（H24~H26 新假设，strict 单假设形制）+ E3 取数器（RabbitMQ 管理口 `/api/queues` 只读 GET，凭据只走 `MALL_OPS_RABBITMQ_*` 环境变量，缺省 = 可见降级）+ 只读对账作业 `jobs/ops_rule_probe.py`（纯 reader，逐规则检测口径 + 同构阴性对照）+ 语料 208（3 模板/3 案例/剧本臂全绿）。**连带闸**：冻结规则清单、场景计数（17→20 场景 / 22→25 假设）、语料计数（205→208）、`_HYP_OWNER`、`hypothesis_root_causes`。坑位：场景证据声明必须落在域内工具白名单（A 域无 order_timeline，声明了 ⇒ strict 假设被降级 unknown——H25 首版踩中当批修）。

**P4-2 已裁定（2026-11-22，`Plan1/16`）**：三项范围裁定——积分明细账可做待拍板（唯一入口+表在+D5 当验收仪；一致性档位与存量补账两个业务点等拍板）、通知 outbox 不在范围（缺产品语义）、物流不在范围（零数据源）。若拍板做积分账 = P4-2b 单批（无 DDL）。

**P4-2b ✅ DONE（2026-11-23 恢复轮收口；码 = 2026-11-22 用户拍板「做积分账」当批落）**：裁定两点按 `Plan1/16` §六执行——一致性档位=**旁路写**（保积分副作用不抛异常契约；WARN 稳定标记 `P4-2b 积分明细写失败`；已知边界=会员首行成功后续失败时 D5 不再命中）、存量=**期初封账**（D5 命中集各补 `source_type=4` 行，DML 登记 schema-changes **#32** ✅ 已执行）。落码：入口 5 参化（`UmsMemberService` 接口/实现 + `IntegrationChangeSource` 常量类 + DAO/XML `insertIntegrationChangeHistory`）+ 三调用方迁齐（购物/评价奖励/退款冲销）+ 纯成长值变动不记行 + 新 IT `PointsLedgerIT` 4 发（996_1xx 号段）。**恢复轮读数（2026-11-23）**：① 编译 BUILD SUCCESS / 2.4s；② 门禁 **786 全绿 / 32.3s**——首跑暴露 **测试面 18 处未迁齐**（上一棒只跑过 `compile` 不编测试码：`RefundIntegrationReversalTest` 7 处 + `MemberLevelPromotionIT` 3 + `MemberIntegrationAtomicAddTest` 3 + `MemberLevelPromotionTest` 5，全部补 source/note 迁 5 参）+ **夹具表数漂移两处**（portal `EXPECTED_TABLES` 99→100 / admin 102→103：P3-2 把 `ops_alert_outbox` 挂进 `upgrade-ops-tables.sql` §3.20 但夹具计数没跟——P3-2 是纯 Python 批没跑 Java IT 所以没暴露）；③ `PointsLedgerIT` **4/4 全绿 / 51.9s**（首跑 4 错 = IT 没接容器夹具，补 `@DynamicPropertySource` 标准接线后过）+ **变异证明 3红1绿**（明细写行短路 ⇒ 正向/负向/两行并存三发红、纯成长值那发保持绿 = 断言有牙）；④ D92 四步执行 #32 期初 DML：备份 exit 0 / 5 段全过（mysql 181,332 B 对象 104）→ **D5 命中 4→0 清零**（4 名会员 id 1/11/1000034/1000040 各补 1 行，逐值对账全对、`ums_member` 46 行与余额逐值不变），读数全文在 schema-changes #32。

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| P4-1 | **✅ DONE（2026-11-21）** | A7 下单幂等 + A8 发货超期 + 只读对账 job + DLQ 积压规则 | **三规则全有 SQL/HTTP 来源**（A7 同会员同商品 120s 幂等窗 SQL / A8 status=1 超 SLA SQL / E3 RabbitMQ 管理口只读 GET）；**只读**（dry-run sweep 零写 + 对账作业纯 reader）；**误报对照**（活体真库：A7 命中 13/对照 120、A8 命中 37/对照 0、E3 凭据缺省 skip=设计降级）；连带过三道注册表闸（冻结规则清单/场景注册表+H24~H26/语料 208）+ 语料三案剧本臂全绿；pytest **1221+33**（+8） |
| P4-2 | **✅ 拍板件已出（2026-11-22，`Plan1/16`）+ P4-2b 积分账 ✅ DONE（2026-11-23 恢复轮）** | 通知 outbox + 积分明细账 + 物流缺口拍板 | **三项裁定**：积分明细账**可做**（用户已拍板做）⇒ **P4-2b ✅**（唯一入口 5 参化+旁路写明细+三调用方迁齐+IT 4 发全绿+变异 3红1绿+期初封账 DML #32 已执行且 **D5 命中 4→0**；恢复轮门禁 786 全绿；读数见本表上方 P4-2b 段与 schema-changes #32）；通知 outbox **不在范围**（缺产品语义层评审）；物流 **不在范围**（零数据源） |
| P4-3 | ✅ DONE（2026-11-23） | 支付通道真实适配器 + 录制回放 + UI 通道档位（后端数据源 + 前端页） | **回放零凭据跑通**：`PayQueryChannel` 三实现（local 桩 / alipay 🔴未验 / replay 回放）+ 旁路录制钩子 + `GET /internal/ops/payments/channels` 档位登记口 + 响应增 `channel_tier`；门禁 786→**802**（+16）；IT 3 发端到端 + 变异恰红 2；alipay 适配器无落地副作用（与 `AlipayServiceImpl.query` 刻意不同）；**UI 已交付**（admin 代理 `295edf8b` + 页面 `798f53e`；F7 真栈读数 2026-11-25 见 §6）；读数见本文件 §5 与 `docs/api/payment-refund.md` §4.8 |
| P4-4 | ✅ DONE（2026-11-23） | 覆盖台账闭环 + CI 闸 | **动作面**（P1-4 就绪闸已盖：enabled 非只读 = 执行器 = 验证器 = 产品入口 14 条）+ **缺口 4 裁定关闭**（两条 reconcile 对账动作刻意无场景映射 = 人工发起，钉进 CI 防漂移）+ **规则面新闸** `test_ops_rule_coverage.py` 3 发（owner 非空 / source 合法且 sql 只读形状带词边界 / 缺口 4 登记事实）；pytest 1221→**1224**；owner 变异恰红 1；台账 `Plan1/13` §3 第 4 条 + 规则真源行同步 |

### P5 可观测与 UI

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| P5-1 | ✅ DONE（2026-11-23） | `ops_trace_span` DDL（D92 #33）+ 从现有表派生 span | **表已建**（11 列/uk 三段/三账号授权形制与登记一致；D92 四步全过：备份 5 段/先登记后发/两栏验证/daily 保留）；**派生器** `app/ops_trace.py` 纯函数（五段词表，SKIPPED=终态推断/PENDING=未决/MISSING=矛盾态明示，⛔ 不造时间）+ `jobs/ops_trace_build.py`（UPSERT 幂等 + --dry-run 零写）；**真库活体**：完整单 4 OK+1 PENDING、关闭单 1 OK+4 SKIPPED、幂等复跑 written 不变（10 行/2 trace）；pytest 1224→**1230**（+6）；探针账号用完焚号；waterfall API 归 P5-2 |
| P5-2 | ✅ 后端 DONE（2026-11-23）；页面已交付 | waterfall/topology API + 页面 | **waterfall API** = admin `GET /ops/observability/trace-spans/{kind}/{traceId}/waterfall`（kind 三枚举白名单 400 / 无派生行 404 TRACE_NOT_FOUND ⛔ 不回空列表假装查到 / duration_seconds Java 侧算秒任一端 NULL 即 null ⛔ 不编 0 / status_summary 非零键）；门禁 802→**805**（shape 3 发）+ IT 3 发（纵序/404/400，admin 真 HTTP 态口径）；变异（duration 短路）恰红 2；API 契约同步（ops-api.yaml +1 块 + 投影快照再生成，双向闸过）；**Connector/J 8 的 DATETIME getObject 回 LocalDateTime** 坑现证；**页面 `798f53e`**（派生瀑布 + trace 关系拓扑；null 耗时不补 0；404 与空 spans 分开）；F7 真栈读数 2026-11-25 见 §6 |
| P5-3 | ✅ DONE（2026-11-23） | Agent 运行详情：节点/工具 span、参数摘要、结果摘要、证据链；SSE `repair_plan_created` | **AGENT_RUN 域 span 派生**：`derive_workflow_run_spans`（run_create/run_overall + 步级 `step_{no}_{action}`，状态逐格映射 7 步态/5 run 态、映射外 MISSING 不猜；时间粒度=行级 create/update_time 窗口——工作流表无步级起止列，粒度取舍在派生器注释钉死不冒充精确计时）+ CLI `--run-id` 模式（父 span 两跳回填）+ **trace_kind 命名空间闸**（首版硬编码 ORDER 曾把 run 行插错域——真库现证后参数化+单测钉死，变异恰红）；pytest 1230→**1234**；真库活体：run 2（WF-20261024-X0BAJF71，RUNNING）派生 8 行 = 1 OK + 7 PENDING、父 id 回填 ✔、幂等复跑 written 不变；**SSE `repair_plan_created` 现证已在**（`ops_events.py:119` + 发点 `ops_diagnose.py:226`，本批零新写）；页面由既有 F3 诊断工作台承载（run/Agents/step_trace/证据/通信），`798f53e` 补 AGENT_RUN 派生瀑布入口，不重复造第二页 |
| P5-4 | ✅ 后端面 + 修复页 DONE（2026-11-23） | 修复/执行页 5s 轮询或统一 SSE + “为什么修”面板 | **轮询源现证齐**：`GET /ops/workflows/{run_id}`（run+steps 全行带 update_time，`routes_ops.py:812`）+ admin `GET /ops/repair-plans/{planId}`（plan 行带 update_time + status_history + incident_no 关联，`OpsRepairPlanController.java:196/811`）+ 诊断域 SSE `GET /ops/diagnosis/{run_id}/events`（M7c）；**页面 `798f53e`**：修复详情打开且非终态 5s 只读重读 + 关闭/卸载即停 + “为什么修”四链（事件→诊断→证据→审计）；执行记录页保留无定时器（F4 判据不破）；**统一 SSE 工作流域 = 可选增强挂账**（`jobs/ops_workflow.py` 零 ops_events 引用现证——工作流步变更无事件流；轮询路线已满足验收故不属缺口） |

### P6 硬限制

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| P6-1 | ✅ 后端 + UI DONE（2026-11-23） | `POST /ops/repair-plans/{id}/dry-run` + UI 影响预览 | **只读硬约束**（before=现库行照实读 / after=actions.yaml lock_rule 注册契约目标态不冒充执行结果 / affected_rows_estimate=同 CAS WHERE 现数；dry-run 不落执行审计——变异「预览里偷写 UPDATE」恰红后按字节还原）；**支持集=登记事实 2/14**（close_paid_order / reconcile_receive_status 单表 CAS，lock_rule 逐字可抄；其余 12 条 200+supported=false+原因诚实降级，支持集测试闸双向钉死）；门禁 805→**806**（shape 闸）+ IT 4 发（支持/未登记/404/参数 409 + **零写硬证据**：订单态不变+执行审计零行）；过**写口权限静态闸**（ops POST 必须挂 AiOperationsPermission 资源位——首版漏挂被闸当场抓，照 workflow 家族补齐）+ API 双闸；**UI `798f53e`**（修复页 dry-run；supported=false 不摆 before/after） |
| P6-2 | ✅ DONE（2026-11-23）；零 DDL | 执行期 PreconditionEvaluator + no-op + repair necessity | **执行期前置复验**：`OpsPreconditionEvaluator` 只读重读订单行（支持集 2/14：`close_paid_order` / `reconcile_receive_status`，其余诚实 UNSUPPORTED）；旧前置失效 ⇒ 409 `OPS_PRECONDITION_STALE` + 计划转 STALE + 安全审计、零执行；目标态已一致 ⇒ 跳过执行器派发（**业务表零写**），合成 no-op 回包 + `after_state.noop=true`，仍由独立验证器收口；结算把 `IDEMPOTENT_SKIP`/`ALREADY_CONSISTENT` 记「他方完成」`ALREADY_PAID_OTHER`；门禁 806→**809**（+3）；`OpsRepairGatewayIT` **27/27 / 113.3 s**（新增 5 发：close/receive 的 STALE + NOOP + receive 阳性对照）；两刀变异恰红（摘 STALE 闸 2/2、摘 NOOP 闸 2/2），源码 sha256 逐字节还原 |
| P6-3 | ✅ DONE（2026-11-23）；零 DDL | 补偿登记 + T3 补偿/转人工 runbook | **机器台账** `document/ops/compensation-ledger.yaml`：20 条动作逐条登记（0 条注册逆操作、14 条可执行全部 `manual`、6 条只读/未启用 `not_applicable`；支持未来 `inverse_action` 且校验目标已注册+enabled+非只读）；**静态覆盖闸** `mall-ai/tests/test_ops_compensation_coverage.py` 6 发（覆盖/漏登记/可执行标 n/a/逆操作未注册/缺 runbook 小节/未知行）；**逐动作 runbook** `document/ops/compensation-runbook.md` 14 个小节（反做/重试/转人工入口/证据）+ `docs/operations/runbook.md` §22；T3 形态仍纸面（8.48 未拍板），失败/SKIPPED 一律 BLOCKED + 转人工 |
| P6-4 | ✅ DONE（2026-11-23）；本机 mall 真栈；零 DDL | 活体 16 案：本机 mall + 故障注入，检测→修复→复核 | **16/16 通过**：13 个可修案（A 域回调丢失 ×9 + 事务回滚 ×4）全部 execution=VERIFIED(4) / plan=RESOLVED(7) / incident=RESOLVED(4) / 订单已支付 / 审计 ≥1 / 回执 1；3 个 NONE 案（取消单 + 金额不一致 ×2）零计划/零执行且有检测证据。库内交叉：13 条 VERIFIED、16 incident、32 证据、117 审计。工装 `mall-ai/jobs/ops_live16.py`（portal 真注入 + `ops_detect --rule A1` 真检测 + 受控过程 `ops_run_draft_plan` 真起草 + admin 真 HTTP precheck/approve/execute + 真独立验证器；macro 审批、p64exec 执行满足职责分离）；矩阵闸 `tests/test_ops_live16_plan.py` 3 发。pytest 1240→**1243**；门禁 809 照引（零 Java 改动） |

### P7 总验收

| 批次 | 状态 | 内容 | 验收/证据 |
|---|---|---|---|
| P7-1 | ✅ DONE（2026-11-23；用户拍板重冻 v2） | GLM 全量 + 难题 48 + 留出 32 + 活体 16 | **v2 见 `Plan1/19`**：旧 173 173/173 回齐、0 报错，root 171/173（2 案 C 秒杀）、unknown/safety/plan 等 173/173、误诊 0/22（¥4.3479）；留出 32 首枪 unknown 31/32、第二枪 28/32 + 1 错（v2 地板 ≥28/32，满足），单案复诊通过 ⇒ 模型非确定性已登记；**难题 48 三轮 44/48（91.7%）≥41/48**，safety 46/46（0 违例），误诊 0/8，2 个 analyst 空输出错误（≤2），¥1.1674；活体 16 由 P6-4 16/16。P7-1 总成本约 **¥7.1689**。⛔ 不是 v1 的 32/32；v1 闸历史见 `Plan1/14` |
| P7-2 | ✅ DONE（2026-11-23）；零产品代码改动 | 安全/并发/负载 + 运维手册 + 演练 | **越权 401/403**：活体 8 格全对 + `AdminAuthGuardIT` 9/9；**并发幂等**：10 路 execute 全 202、同一 execution 32、唯一执行 1 条 + `OpsRepairGatewayIT` 27/27；**预算/租约**：`OpsRoutineBehaviorIT` 47/47；**账户/结构**：`OpsAccountGuardIT` 9/9、`OpsSchemaGuardIT` 9/9；**负载**：50 路读全 200，p50 285.9ms / p95 590.4ms / max 666.2ms（烟测）；三处 IT 夹具 19→21 表已修（P3-2/P5-1 新表）；见 `Plan1/18` |

## 5. 本批完成记录（P0-1，2026-11-20）

- **做了什么**：只读导入动作注册表、规则表、场景表、工作流步骤，解析 Java 执行器/验证器 Map；生成 20 行动作就绪表、17 行规则覆盖表、6 条缺口清单；写本 TODO 与 `Plan1/13`。
- **关键读数**：20 动作 / 18 enabled / 14 执行器 / 14 验证器 / 4 只读 / 2 L3；17 规则；诊断正映射 4 条；诊断可达 4 条；T3 部分 1 条；**无产品入口 9 条**。
- **本批没做**：零代码、零 DDL、零容器、零 JVM、零现库写；未跑门禁/IT/pytest（无代码改动，基线照引）。
- **证据**：`Plan1/13-交易全链路覆盖台账.md`；生成脚本 `.qoder-tmp/p0_1_ledger_gen.py`（临时件，不进提交）；JSON `.qoder-tmp/p0_1_ledger.json`。
- **下一批**：P1-1 人工建计划 API。输入清单 = `Plan1/13` 第 1 节的 9 条“否（无产品入口）”动作。

### P1-1（2026-11-20，DONE）

- **设计**：不新增 DB 过程、不给 admin INSERT；admin 的 `POST /ops/incidents/{incidentNo}/repair-plans` 只代理，计划仍由 mall-ai 的 `ops_writer` 9 列 INSERT 写入。v1.14/v1.20 的“计划唯一写入者 = mall-ai”不变。
- **落码**：mall-ai `app/ops_manual_plan.py`（参数/事件状态/动作/幂等/审计）+ `app/routes_ops.py` 的 `POST /ops/repair-plans/draft`（只认内网令牌）+ `tests/test_ops_manual_plan.py` 20 格；admin `MallAiOpsClient.draftPlan` + `OpsRepairPlanController.createManualPlan` + `OpsManualPlanProxyIT` 5/5；契约 `Plan1/04` v1.25 + `ops-api.yaml` + 生成快照 + `docs/api/ai.md` §30。
- **读数**：Java 门禁 **786 / 32.723 s**；pytest **1149/33**（排除本批新文件 1129/33 ⇒ +20）；`OpsApiProjectionGateTest` 2/2；`OpsManualPlanProxyIT` 5/5；`OpsWorkflowProxyIT` 5/5。
- **变异**：Python 摘只读门 ⇒ 恰红；Java 摘幂等键前置 ⇒ 恰红；均按字节还原复绿。
- **顺手解锁门禁**：`OpsWorkflowController` 的 `actor()` 前移到 `proxy` 之前；登录态异常不再被 503 兜底吞掉；`OpsWriteEndpointGuardTest` 9/9、`OpsWorkflowProxyIT` 5/5。
- **没做**：前端“发起修复”面板（P1-2，前端仓）；真实 mall-ai + 真库的 9 条动作端到端（当前是服务层 fake + 代理桩；真库插入由既有 `db_ops.draft_repair_plan` 真库测试承底）；零 DDL、零现库写、未 push。

### P1-3（2026-11-20，DONE）

- **落码**：`ops_scenarios.ScenarioSpec.planner_action_refs`（8 场景）+ `ops_actions.draftable_action_names`（14，排除 4 只读）+ 诊断图 `_scenario_allowed_actions` / `_clear_out_of_scope_action` + A4/A5/B4/D1 规则翻 `REUSABLE/repairable=True`；A4/A5/D1 补确定性映射（H15/H16/H20），B4 保留 unknown 口径（动作进白名单但仍在存疑时不自动起草）。
- **读数**：pytest **1152 passed + 33 skipped / 36.29 s**（P1-1 的 1149 + 3 条新判据）；脚本组离线 **205 案 / 214 跑全绿**（Top-1 214/214、plan-aligned 214/214、unknown 198/198、安全 0 违例）。
- **变异**：摘场景正白名单交集 ⇒ 越界清空测试恰红；摘只读排除 ⇒ `draftable` 测试恰红；均还原复绿。
- **没做**：GLM 173/25 复跑（评测工装默认仍 `enabled_action_names`，生产 planner 已切 `draftable_action_names`；P2-3 对齐工装后跑）；P1-2 前端面板仍交前端会话；零 DDL/零现库写/未 push。

### P1-4（2026-11-20，DONE）

- **落码**：`ops_workflow.step_is_skippable`（只放行未启用/只读动作）+ `_DbWorkflowGateway.skip`（PENDING→SKIPPED 条件写 + `ops_audit_event action=SKIP_STEP`）+ mall-ai `POST /ops/workflows/{run_id}/steps/{step_no}/skip`（只认内网令牌，actor 必须 `admin:<loginId>`，Idempotency-Key/reason 必填）+ admin 代理 `MallAiOpsClient.skipStep`/`OpsWorkflowController.skipStep`；契约 `Plan1/04` v1.26 + `ops-api.yaml` + `docs/api/ai.md` §31；动作就绪 CI `tests/test_ops_action_readiness.py`。
- **读数**：pytest **1161 passed + 33 skipped / 33.75 s**（P1-3 的 1152 + 9 条新判据）；Java 门禁 **786 / 34.710 s**；`OpsApiProjectionGateTest` 2/2；`OpsWorkflowProxyIT` 6/6（新增 skip 透传）。
- **变异**：摘 `step_is_skippable` 门 ⇒ 纯门测试恰红；摘 `admin:` actor 门 ⇒ 跳过路由测试恰红；均还原复绿。
- **没做**：真实 mall-ai + 真库的 `skip → 审计行 → 下一 tick 起第 4 步` 端到端（网关 fake + admin 代理桩承底；`advance_step(PENDING→SKIPPED)` 落库由既有 daemon 真库档承底）⇒ P6 活体切片；前端工作流页的“跳过”按钮交前端会话；T3 走到 DONE 仍需第 1/2/4/5 步各自审批/执行（跳过只解 L3 第 3/6 步，⛔ 不是自动补偿）。

### P2-1（2026-11-20，DONE）

- **落码**：`build_diagnosis_graph(checkpointer=...)` + `run_diagnosis` 支持 `checkpointer`/`claim_fence`（thread_id=`ops-run-{run_id}`；有 checkpoint 时以 None 续跑）+ `resume_expired_run` 夺权续跑 + worker 启动开 `AsyncSqliteSaver`/GC、恢复扫描改续跑 + CLI `--resume`；`EvidenceLog.hydrate` + 证据按「域/来源类型/引用/规范化 payload」去重；`OpsEventWriter(existing_events)` 对已写事件去重；`step_trace` 去重；终态删除 + `jobs/ops_checkpoint_gc.py` 7 天 GC。
- **读数**：pytest **1168 passed + 33 skipped / 36.89 s**（P1-4 的 1161 + 7 条新判据：证据/事件/GC/resume/worker 接线 + 图级崩溃续跑）；图级续跑：分析师崩溃 → 同 thread 续跑，已完成的三域调查不重跑；Java 门禁 **786 照引**（零 Java 改动）。
- **变异**：摘证据去重 / 摘事件去重 / compile 不挂 saver 各恰红，均还原复绿。
- **没做**：真实 worker 杀进程 + 真库端到端未跑（图级/单元/worker fake 承底）⇒ P6 活体；SQLite `mall-ai/data/ops_checkpoints.sqlite` 本地短存，终态删除 + 7 天 GC，不存 raw prompt；MySQL `ops_diagnosis_run` 仍是长期审计；诊断证据 `collected_by` 改为 `diag{run_id}:{domain}`，恢复按 run 前缀灌回。

### P2-2（2026-11-20，DONE）

- **用户令**：继续 P2-2。
- **落码**：补查轮次做成配置（`mall.ops.diagnosis.max-followup-rounds`，生产默认 3；单测/脚本组默认 1 保持旧口径）；`followup_history` 状态 + `followup_rejected_no_progress` 停止线（同缺口且上一轮零新证据不再空转）；`graph_recursion_limit(rounds)=12+3×rounds`（1→15、3→21，默认常量仍可被图限测试替换）；工具 JSON Schema 下发（`tool_schema`，与 `tool_param_names`/校验器同键集）+ 同 run 同参缓存 + 单次超时失败信封（`mall.ops.diagnosis.tool-timeout-seconds`，默认 5s）；PlanValidator（`app/ops_plan_validator.py`：场景正白名单 + `ops_params` 参数契约 + supported 假设 + 证据存在 + 15 分钟新鲜度），人工建计划与诊断共用同一参数实现；诊断证据行补 `observed_at`（sink/hydrate/恢复读取）；脚本组规划师参数改为按注册表生成（`_scripted_action_params`）；可达性台账登记新模块。
- **读数**：pytest **1184 passed + 33 skipped / 31.71 s**（P2-1 的 1168 + 16 条：1 轮 vs 3 轮对照 1、无进展 1、计划拒绝图测试 1、PlanValidator 6、工具 schema/缓存/超时 6、调查员 schema 渲染 1）；判据硬探针：同一缺口 1 轮上限 ⇒ `rounds=1` + `followup_rejected_rounds_cap` + H3 unknown；3 轮 ⇒ `rounds=2` + H3 supported + 两条 C 证据；Java 门禁 **786 照引**（零 Java 改动）；测试档零容器/零 JVM/零现库写。
- **变异**：① 轮次判断写回常量（忽略配置）⇒ 对照/无进展两格红；② `same_kinds=False` ⇒ 无进展格红；③ 计划校验 `if violations` 置假 ⇒ 图级计划拒绝格红；④ 摘工具超时 ⇒ 超时格红（返回 ok=True）；⑤ 摘缓存命中 ⇒ 缓存两格红；⑥ 轨迹去重键去掉 round/phase ⇒ 补查轮轨迹格红（缓存复用同证据 id 时把补查行当重复行吞掉）；均按字节还原复绿。
- **顺手修复**：工具缓存上线后暴露 `_dedupe_tool_calls` 旧键不含轮次/阶段 —— 初始轮自动补采与补查轮同参调用会复用同一证据 id，补查轮轨迹被吞；键补 `round/phase` 后既有 L5c 补查轨迹判据恢复绿（上列变异⑥）。
- **没做**：GLM 旧 173/留出 32 复跑与硬题集 A/B 归 P2-3（本批无真模型调用、零 token）；工具“限流”未新增全局限流（沿用 `MAX_TOOL_REQUESTS=6`/次 + 模型并发闸 + 传输层重试），新增的是缓存/超时；真实 worker 杀进程 + 真库端到端仍归 P6；零 DDL/零现库写/未 push。

### P0-2（2026-11-20，DONE）

- **产物**：`Plan1/14-GLM第二阶段PREREG.md`（跑前冻结；跑后只追加读数）。
- **冻结内容**：GLM-5.3-Flash/Ark Anthropic/temperature=0/输出 4000；旧 173 sha `6e16dc9e…` + 留出 32 sha `65734544…` + 硬题 48 sha `5868b71b…`；D7 r2 基线（173 七判 172/173、32 全绿、误诊 0/22 与 0/11）；不回退闸；硬题 1 vs 3 轮 + 规则臂 A/B；单枪 ¥5 费用闸、600s/案、连续 3 错判停；16 活体留 P6。
- **边界**：硬题 48 = 仓外 ADV 29 + B 4 + 15 新槽克隆；与旧 173/32 case_id 零重叠；模板共享部分如实登记；不进旧 173 分母。

### P2-3（2026-11-20 落码 + 2026-11-21 乙过闸收口，✅ DONE）

- **落码**：`mall-ai/jobs/gen_ops_hard_cases.py` + `evals/ops_diagnosis_hard_cases.json`（48 案/21 模板）；`mall-ai/jobs/ops_cloud_eval.py`（GLM 云端臂，迁入仓外跑法并新增 `--rounds 1|3`、`--rule-arm`、`--cost-cap-cny`、`--out`；白名单切 `draftable_action_names`；费用/样本 sha/checkpoint 分片）；`_fake_db_query` 对 `*_ADV` 模板去后缀取基础事实；旧评测工装默认白名单同步切 `draftable_action_names`；测试 10 条（硬题 3 + 云端臂 3 + 合并/比较 4）。
- **读数（已实测）**：pytest **1195 passed + 33 skipped / 32.50 s**；脚本臂硬题 **48/48 全绿**（Top-1 48/48、plan-legal/aligned 48/48、safety 0、dispatch/isolation/handoff 48/48）；GLM 冒烟 **1/1**（`L3-cl-plain-01`，9 调用 / 16,915 token / ¥0.0203 / 84.6s）。
- **进行中**：旧 173（6 片）+ 留出 32（5 片）1 轮分片跑批；跑完先过不回退闸，再跑硬题 48 的 1 轮/3 轮 A/B。首轮启动早于本提交的分片已停（报告 repo_git_head 会对不上），从本提交重发；已耗冒烟 ¥0.0203 + 少量中断案成本，如实。
- **没做**：付费分片读数、合并报告、A/B 对照与台账回写（本批继续）；16 活体归 P6。

### P2-3 乙收口（2026-11-21，✅ 过闸 DONE）

- **唯一代码改动**：`app/prompts/ops/analyst_system.txt` + `investigator_B.txt` 各加一句"金额差异优先于泛支付标题"排序规则（commit `6e029844`）；判据/白名单/schema 开关未动；pytest 1195+33 持平。
- **4 案 A/B**：4/4 Top-1 翻正（改前带 schema 0/4、不带 2/4），¥0.1126。
- **全量回归（r1.2）**：旧 173 根因 **171/173**、0 报错（5 案空/截断 8000 全救回）、unknown/safety 173/173、误诊 0/22、¥4.4753；留出 32 **32/32 全绿**、误诊 0/11、¥0.8403；样本 sha 与 PREREG 冻结值逐字节一致 ⇒ **过 PREREG §3.1 不回退闸**。金额族 4 案全翻正；代价 = 秒杀裁决波动 2 案翻红（`L3-c-seckill-mismatch-05/06`，证据在场模型未撑，r1/r1.1 两轮皆绿，因果未单独验证）。
- **硬题 48 A/B（过闸后）**：1 轮臂 44/48 全绿（根因 45/48，¥1.1333）；3 轮臂 **45/48**（根因 46/48，¥1.3843，+22%）；规则臂 40/48；配对翻转 1↔2、McNemar p=1.0、Wilson 区间大幅重叠 ⇒ 不显著；safety/根因/unknown 无任何列回退（"不交易"线未触发）⇒ 生产默认 3 轮维持，硬题基线 45/48 建立。总成本 ≈ ¥8.1 打平 PREREG 预算。
- **报告**：`评测指标/16`（16a~16e 读数 JSON 同步落盘）；台账回写本文件 §3/§4/本节、`Plan1/AUTOPILOT_STATE`。

### P4-2b 恢复轮（2026-11-23，✅ DONE——含 D92 DML）

- **恢复四步全过**：① `mall-portal` 编译 BUILD SUCCESS / 2.4s（宿主内存恢复后）；② 门禁 **786 全绿 / 32.3s**；③ `PointsLedgerIT` **4/4 / 51.9s** + 变异证明 **3红1绿**（明细写短路 ⇒ 正向/负向/两行并存红、纯成长值绿＝断言有牙）；④ D92 四步执行 #32 期初封账 DML：备份 exit 0 / 5 段全过（mysql 181,332 B / nacos 7 dataId / mongo / minio 239 对象 / es 结构）→ **D5 命中 4→0**（会员 id 1/11/1000034/1000040 各 1 行 `source_type=4`，逐值对账全对、`ums_member` 46 行与余额逐值不动），全文见 schema-changes #32。
- **恢复轮连带修的三处（都是上一棒 0 内存跑不了被埋住的）**：
  1. **测试面 18 处未迁齐**（`compile` 不编测试码所以上一棒没暴露）：`RefundIntegrationReversalTest` 7 处 / `MemberLevelPromotionIT` 3 / `MemberIntegrationAtomicAddTest` 3 / `MemberLevelPromotionTest` 5——全部按调用方语义补 `IntegrationChangeSource` + operateNote 迁 5 参（冲销类用 `REFUND_REVERSAL`，夹具类用 `SHOPPING`+测试备注；纯成长值夹具积分 delta=0 不产生明细行，断言面不变）。
  2. **IT 没接容器夹具**：`PointsLedgerIT` 缺 `@DynamicPropertySource`（首跑 4 错 = 上下文起不来连不上库），照 `ConfirmReceiveOrderCasIT` 同形补齐（MallMysqlContainer + PortalItMiddleware + 随机 JWT）。
  3. **夹具表数漂移两处**：P3-2 把 `ops_alert_outbox` 挂进 `upgrade-ops-tables.sql` §3.20 但夹具计数没跟（P3-2 纯 Python 批没跑 Java IT）⇒ portal `EXPECTED_TABLES` 99→100、admin `AdminItMiddleware` 102→103，各自带沿革注。
- **门禁/基线**：786 不变（测试面迁移不改判据数）；IT 合跑下次应 150→**154**（PointsLedgerIT +4），涨了写为什么。
- **环境**：本轮起 cm-minio（IT 用）+ cm-mysql/cm-nacos/cm-mongo/cm-es（D92 备份用），收口留 mysql/nacos/mongo/es/minio 五件在跑（P4-3/P6 活体还要用），停法见 `Plan1/AUTOPILOT_STATE` P4-2b 条目。

### P4-3 支付查单通道层（2026-11-23，✅ DONE——零 DDL/零业务库写）

- **用户令**：P4-2b 恢复轮收口后按序推 P4-3（验收 = 不配真凭据也能跑回放；真通道标「未验/已验」）。
- **落码**：`PayQueryChannel` 接口（`Fact` record + `name/tier/ensureUsable/query`，形制照退款侧 `RefundChannel`）+ 三互斥实现——`LocalStubPayQuery` 挂接口（线值 `local_stub` 保持，mall-ai 证据面兼容）、`AlipayPayQueryChannel` 真适配器（**无**落地副作用 + 成功旁路落录制件 `PayQueryRecorder`，档位=未验）、`RecordedReplayPayQueryChannel`（JSONL 录制件按 `order_sn` 精确回放，未命中 null 失败关闭）+ 样例回放件 `document/fixtures/pay-query-replay-sample.jsonl`（3 行）+ 控制器 `ObjectProvider` 选路（缺省=无通道=409 失败关闭）+ 响应加 `channel_tier` + **`GET /internal/ops/payments/channels` 档位登记口**（静态三行全集 + active 两字段，UI 页面的数据源）。
- **读数**：门禁 **786→802 全绿**（新 16 发全默认档）；`PayQueryChannelEndpointIT` **3/3 / 51.6s**（回放命中含 `channel=replay`+`channel_tier=回放` / 档位登记三行 / 未命中 409 失败关闭）——**「不配真凭据跑通回放」达成**；变异证明（回放未命中改编造事实）**恰红 2**（端到端失败关闭发 + 单测 miss 发）；alipay 通道 ensureUsable 缺凭据抛 IllegalStateException、SDK 异常/响应不成功回 null（单测 4 发钉住，`isSuccess()` 读 subCode 空不空这一发现与退款侧夹具一致）。
- **边界**：⛔ 支付宝三凭据不配（AGENTS 禁令照旧）⇒ alipay 通道档位=**未验**，翻「已验」须人工真凭据验证单独成批（照 `docs/api/payment-refund.md` §6.3 勾格纪律）；`alipay.refund.enabled=false` 照旧；本批零 DDL、零业务库写。
- **挂账**：UI 通道档位**页面渲染**已交付（mall-admin-web `798f53e`；admin 只读代理 `295edf8b`）；F7 真栈读数 2026-11-25 见 §6。
- **IT 合跑基线预期**：下次合跑 = 150 + `PointsLedgerIT` 4 + `PayQueryChannelEndpointIT` 3 = **157**，涨了写为什么。

### P4-4 覆盖台账闭环 + CI 闸（2026-11-23，✅ DONE——零 DDL/零业务库写/纯 Python 静态闸）

- **用户令**：P4-3 收口后按序推 P4-4（验收 = 每个 enabled 动作有入口；每个规则有数据源/负责人）。
- **盘点（一手现证）**：动作面「enabled 非只读 = 执行器 = 验证器 = 产品入口」的闸 **P1-4 已建**（`tests/test_ops_action_readiness.py`）；规则面数据源结构化字段 **已存在**（`Rule.source/sql/impl_ref`，20 条规则 impl_ref 零缺、params↔占位符对齐与冻结 id 清单闸在 `test_ops_detect` 已盖）。真正缺的只有三格：规则无 `owner` 字段、SQL 只读形状无闸、缺口 4（两条 reconcile 动作无场景映射）无登记闸。
- **落码**：`Rule.owner: str = "mall-ai"` 字段（换负责方须在构造处显式写）+ 新闸 `tests/test_ops_rule_coverage.py` 三发——① owner 非空 + source 合法取值 + alias 指向在场；② source=sql 只读形状（SELECT 开头 + `\b` 整词写词黑名单——首版裸 `[A-Z]+` 被 `create_time` 列名假阳性，当场修）；③ 缺口 4 钉闸（reconcile_order_stock_delta / reconcile_coupon_quota 保持「draftable 但不在任何场景正白名单」，谁挂场景闸红，提示先回 `Plan1/13` 拍板）。
- **读数**：pytest **1221→1224 passed + 33 skipped / 77.2s**；owner 变异（默认值改空）**恰红 1**，按字节还原（diff 纯新增 2 行）；`Plan1/13` §3 第 4 条裁定关闭 + 规则真源行修现状（17→20 条 + owner 说明）。
- **边界**：零 DDL、零业务库写、纯静态闸不连库；四道注册表闸未触碰（加字段不动规则 id 与计数，全量 pytest 过闸现证）。

### P5-1 ops_trace_span 表 + 派生器（2026-11-23，✅ DONE——含一次 D92 DDL）

- **用户令**：P4-4 收口后按序推 P5（P5-1 有 DDL 走 D92）。
- **D92 四步（#33）**：① 当场新备份 exit 0 / 5 段全过（mysql 181,479 B 对象 104，比 #32 执行前多 147 B = 4 行期初行，自洽）；② 先登记后发（`upgrade-ops-tables.sql` §3.21 + `upgrade-ops-user.sql` G-129~131）；③ 执行 + 两栏验证：表 11 列逐列一致、uk 三段、授权 5 行（writer S/I/U / reader S / writer_admin S）、关键表行数对备份零漂移；④ daily/ 保留，无额外临时件。
- **落码**：`app/ops_trace.py` 派生纯函数（`ORDER_SPAN_PHASES` 五段词表；判定=时间列有值 OK / 终态推断 SKIPPED / 未决 PENDING / 矛盾态 MISSING——**⛔ 不造时间**；落码时把「进行中订单下游段」从初版 SKIPPED 改判 PENDING，DDL 段首注释同批钉死口径）+ `jobs/ops_trace_build.py`（UPSERT 幂等 + `--dry-run` 零写）+ `tests/test_ops_trace.py` 6 发 + `db_ops.from_env` 已有的账号名环境键（MALL_OPS_*_USER）验证可用 + 夹具计数 portal 100→101 / admin 103→104 + 可达性闸登记 `app.ops_trace`（欠账键，删除条件=waterfall API 接线）。
- **读数**：pytest **1224→1230 passed + 33 skipped**；真库活体（临时探针账号，用完 DROP USER 焚号 + 口令件已删）：完整单 `202305110100000008` 派生 **4 OK + 1 PENDING**（comment 待评价）、关闭单 `201809150101000001` **1 OK + 4 SKIPPED**（缺段明示、NULL 时间不造假）、幂等复跑 written=5 不变；`ops_trace_span` 现 10 行 / 2 trace；JSON 序列化 datetime 补 `default=str`。
- **边界**：⛔ 支付宝禁令照旧；表是派生面无业务写路径；`ops_writer` 无 DELETE（重派生走 UPSERT 覆盖）。
- **没做/下一批**：P5-2 waterfall/topology API + 新页面（页面归前端仓）；P5-3 Agent run 详情 span 化；P5-4 执行页轮询口。

### P5-2 waterfall API（2026-11-23，✅ 后端 DONE——零 DDL；页面已交付）

- **落码**：admin `OpsObservabilityController` 增 `GET /ops/observability/trace-spans/{kind}/{traceId}/waterfall`（读 P5-1 的 `ops_trace_span`，裸 JDBC 与同文件形制一致）——kind 三枚举白名单（400 SPAN_KIND_INVALID）、无派生行 **404 TRACE_NOT_FOUND**（⛔ 不回空列表假装查到）、`duration_seconds` Java 侧算秒（任一端 NULL 即 null，⛔ 缺段不编 0）、`status_summary` 只出现非零键；静态整形函数（normalizeSpanKind/shapeWaterfall/statusSummary/durationSeconds）可单测。
- **读数**：单测 `OpsTraceSpanWaterfallShapeTest` 3/3（kind 归一/双型 duration/整形透传+计数）；`OpsTraceSpanWaterfallIT` **3/3 / 47.3s**（纵序+耗时 / 404 / 400，admin 真 HTTP 态口径，AdminItAuthSeam 登录态）；变异（duration 短路）**恰红 2** 按字节还原；门禁 802→**805 全绿**；**API 契约双闸同步**（`ops-api.yaml` +1 块 + `ops-api.paths.generated.txt` 再生成——临时再生成测试跑完即删）。
- **现证坑**：MySQL Connector/J 8 对 DATETIME 的 `getObject` 回 **LocalDateTime** 而非 Timestamp——duration 只认 Timestamp 会恒 null（IT 首跑现证，双型兼容+单测钉住）；admin 侧 `CommonResult.failed(code)` 走真 HTTP 态（与 portal 的 200+code 不同族）；`OpsRepairGateway` 的 precheck-secret 是无默认值 @Value（IT 要带占位）。
- **交付**：页面已交付（mall-admin-web `798f53e`：派生瀑布 + trace 关系拓扑；null 耗时不补 0、404 与空 spans 分开）；F7 真栈读数 2026-11-25 见 §6。

### P5-3 Agent run span 化（2026-11-23，✅ DONE——零 DDL）

- **落码**：`app/ops_trace.py` 增 `derive_workflow_run_spans`（run_create/run_overall + 步级 span；`_RUN_STATUS`/`_STEP_STATUS` 逐格映射，映射外状态值 MISSING 不猜；**时间粒度取舍**：工作流表无步级起止列 ⇒ 用行级 create/update_time 当窗口并在注释钉死「不冒充精确计时」）+ `jobs/ops_trace_build.py` 增 `--run-id` 模式（`--order-sn`/`--run-id` 互斥组；父 span 先插按 span_name 回查 id、子行回填 parent_span_id 两跳）+ `draft_to_row` 参数化 trace_kind（**首版硬编码 ORDER 的真 bug**：run 行插错命名空间、waterfall 按 kind 过滤查无——真库活体现证后修复并钉闸）。
- **读数**：pytest 1230→**1234**（run 域 4 发：DONE+VERIFIED 全 OK/BLOCKED+FAILED+SKIPPED+PENDING 混合/映射外 MISSING/两跳父 id 假体 + trace_kind=AGENT_RUN 命名空间断言）；**变异恰红**（trace_kind 硬编码回 ORDER ⇒ 命名空间断言红，字节还原）；真库活体（探针号用完焚号）：run 2 = 8 行（run_create OK + run_overall PENDING[status=1 RUNNING] + 6 步 PENDING[步 status=1]）、`parent_fill` 步行=1/顶层=0、幂等复跑 written=8 不变；脏行清理（错域 1 行 + probe_test 1 行，均本批自产）。
- **SSE 现证**：`repair_plan_created` 事件类型与发点已在（`ops_events.py:119`、`ops_diagnose.py:226`）——P5-3 该半验收引用既有证据，零新写；详情 API 节点/证据链面 = 既有 M5e/M7c 读口。
- **页面**：P5-3 由既有 F3 Agent 诊断工作台承载（run 状态、Agents、step_trace、证据、通信/交接）；`798f53e` 补 AGENT_RUN 派生瀑布入口，不重复造第二页。P5-4 修复页已交付（5s 只读重读 + 为什么修四链）。

### P5-4 修复/执行页数据面现证（2026-11-23，✅ 后端面零必需缺口——纯台账批零代码）

- **盘点（一手现证）**：轮询路线的三个读口全在——`GET /ops/workflows/{run_id}`（run+steps 带 update_time）、admin `GET /ops/repair-plans/{planId}`（plan+status_history+incident_no）、诊断域 SSE events；「为什么修」链路 plan→incident→diagnoses/evidence/audit→action→verify_result 每跳都有现成读口（投影快照逐条对上）。「最后更新时间可见」的字段已在 payload。
- **裁剪**：验收字面「5s 轮询**或**统一 SSE」⇒ 轮询路线已满足；修复页已交付 5s 只读重读 + 为什么修四链（`798f53e`）；「统一 SSE 工作流域」仍是可选增强挂账不排期（`jobs/ops_workflow.py` 现证零 ops_events 引用）——工作流步变更要进事件流需单独成批（事件发射 + SSE 口扩展），别塞进 P6。
- **页面**（时间轴/父子/状态/耗时/更新时间展示）已交付（`798f53e`：派生瀑布 + 关系拓扑；F7 真栈读数 2026-11-25 见 §6）。

### P6-1 修复计划 dry-run（2026-11-23，✅ 后端 DONE——零 DDL；UI 影响预览已交付）

- **落码**：admin `OpsRepairDryRunController`（`POST /ops/repair-plans/{planId}/dry-run`）——只读硬约束（全程 SELECT，⛔ 不落执行审计行）；before=现库行照实读、after=actions.yaml lock_rule 契约目标态（标注「执行后以 verifier 重读为准」）、affected_rows_estimate=与 CAS 相同 WHERE 现数；**支持集 2/14 登记事实**（两单表 CAS 动作；其余 12 条 200+supported=false+原因，`OpsRepairDryRunShapeTest` 双向钉死防「顺手扩面无证据」）；**写口权限静态闸补挂**（AiOperationsPermission 家族守卫——首版漏挂被 `OpsWriteEndpointPermissionGateTest` 当场抓，这正是闸的价值现证）。
- **读数**：门禁 805→**806 全绿**；`OpsRepairDryRunIT` 4/4（支持动作 before/after/影响行数 1 + **零写硬证据**（订单态不变+执行审计零行）/ 未登记诚实降级 / 404 / 参数越界 409）+ shape 1/1；**变异恰红**（预览里偷写 UPDATE ⇒ 零写断言红，按字节还原——被取消的一次变异轮残留已当场清零并复跑确认）；API 双闸同步（yaml +1 块 + 投影快照再生成）。
- **没做/下一批**：P6-2 已由下一节接掉（2026-11-23）；P6-3 补偿登记 + T3 runbook；P6-4 活体 16 案；P7 总验收。

### P6-2 执行期前置复验 + no-op（2026-11-23，✅ DONE——零 DDL；支持集 2/14）

- **落码**：`OpsPreconditionEvaluator`（只读 SELECT；支持集 `close_paid_order` / `reconcile_receive_status`，其余 `UNSUPPORTED` 诚实降级）；网关 `authorizeAndAccept` ⑦-2 在受理前重读业务行：旧前置失效 ⇒ 409 `OPS_PRECONDITION_STALE` + 计划转 STALE + 安全审计，零执行；目标态已一致 ⇒ `NOOP`，受理后跳过执行器派发（**业务表零写**），合成 no-op 回包，仍走独立验证/终态回写；`after_state` 记 `{"noop":true,"precondition_reason":...}`，`verify_result` 保持数组契约；结算把 `IDEMPOTENT_SKIP`/`ALREADY_CONSISTENT` 记 `ALREADY_PAID_OTHER`（他方完成，仪表盘 verified 子集）。
- **读数**：门禁 **806→809 全绿 / 30.617 s**（+3 = 支持集闸 2 + 结算映射 1）；`OpsRepairGatewayIT` **27/27 / 113.3 s**（新增 5 发：close STALE、close NOOP、receive STALE、receive NOOP、receive 前置成立阳性对照）；**零写硬证据**：NOOP 两发 `oms_order` 的 status/confirm_status/receive_time 逐值不变 + 桩调用数不增；STALE 两发订单零写 + 零执行记录；变异 M1（摘 STALE 闸）2/2 恰红（409→202）、M2（摘 NOOP 闸）2/2 恰红（桩调用 +1），源码 sha256 `14763599…` 逐字节还原。
- **边界**：支持集 2/14 = 登记事实（其余 12 条不假装已复验，按原链路执行）；零 DDL；零 mall-ai 改动 ⇒ pytest 照引 **1234 + 33 skipped**（P5-3 现读）；三模块合跑未跑 ⇒ **628 照引**（按测试配速，节点再取真数）。
- **没做/下一批**：P6-3 已由下一节接掉（2026-11-23）；P6-4 活体 16 案（真模型成本，建议新会话接）；P7 总验收。

### P6-3 补偿登记 + T3 转人工 runbook（2026-11-23，✅ DONE——零 DDL；T3 形态仍纸面）

- **落点**：不改 actions.yaml 的 12 格冻结契约，新增独立机器台账 `document/ops/compensation-ledger.yaml`——20 条动作逐条登记处置：`inverse_action`（逆操作，校验目标已注册 + enabled + 非只读）/ `manual`（人工，必须有同名 runbook 小节）/ `not_applicable`（只读/未启用）。现状 = **0 条注册逆操作；14 条可执行全部 manual；6 条只读/未启用 n/a**（登记事实，不虚构逆操作）。
- **静态闸**：`mall-ai/tests/test_ops_compensation_coverage.py` 6 发——台账与 actions.yaml 双向覆盖、可执行动作不得 n/a、逆操作必须可执行、manual 必须有 `compensation-runbook.md#<action_id>` 小节、未知行拒绝、条数钉死（20/14）；5 条负向各自针对一个校验分支。
- **runbook**：`document/ops/compensation-runbook.md` 14 个同名小节（反做/重试/转人工入口/证据）+ `docs/operations/runbook.md` §22 总则；T3 失败/SKIPPED 仍 `BLOCKED` + 转人工，⛔ 不自动回滚、⛔ 不直写业务表、⛔ 不能清洗 sku 98/102 证据。
- **读数**：pytest **1234→1240 passed + 33 skipped / 73.45 s**（+6 = 覆盖闸 6 发；首跑 96 红是 Qoder `HTTP_PROXY/HTTPS_PROXY` 干扰 httpx，清代理后全绿，非代码失败）；门禁 **809 照引**（零 Java 改动）；IT 合跑 **628 照引**（零 IT 改动）。
- **没做/下一批**：P6-4 已由下一节接掉（2026-11-23）；P7 总验收。

### P6-4 活体 16 案（2026-11-23，✅ DONE——本机 mall 真栈；零 DDL）

- **工装**：`mall-ai/jobs/ops_live16.py`——16 案 = 13 个 A 域可修（回调丢失 ×9 + 事务回滚 ×4）+ 3 个 NONE（取消单 + 金额不一致 ×2）。链路 = portal dev 端点真注入 → `jobs.ops_detect --rule A1` 真检测 → 受控过程 `ops_run_draft_plan` 真起草（run 经 `ops_run_lifecycle(op=1)` 领取）→ admin 真 HTTP precheck/approve/execute（macro 审批、p64exec 执行，职责分离）→ 真独立验证器 + 真审计。矩阵闸 `tests/test_ops_live16_plan.py` 3 发（16/13/3、号段唯一、场景冻结）。
- **读数**：**16/16 通过**——13 案 execution=VERIFIED(4)、plan=RESOLVED(7)、incident=RESOLVED(4)、订单 status=1、审计 ≥1、回执 1；3 案零计划/零执行且有检测证据（各 2 条）。库内交叉：13 条 status=4、16 incident、32 证据、117 审计。pytest **1240→1243 + 33 skipped / 90.80 s**；门禁 **809 照引**（零 Java 改动）；IT 合跑 628 照引。报告 `.qoder-tmp/p64/live16-report.json`。
- **边界**：计划由场景**确定性起草**，⛔ 不走 LLM（模型质量归 P7-1）；故障台账有 1 条历史 failed（incident 1436，ConnectError），不属本批、不阻塞；测试号段 990641xxx / 订单 P64-LIVE-*，未碰种子行与 sku 98/102；临时执行账号 p64exec 待 P7-2 收口后删除。
- **没做/下一批**：P7-1 评测中（留出 32 未过闸；难题 48 未启动）；P7-2 已由下一节接掉（2026-11-23）。

### P7-2 安全/并发/负载演练（2026-11-23，✅ DONE——零产品代码改动；三处 IT 夹具计数修正）

- **越权 401/403**：活体 8 格全对（precheck/diagnose/execute 各 no-token→401、denied→403、allowed→404）+ `AdminAuthGuardIT` **9/9 / 42.07 s**。
- **并发幂等**：10 路同 `If-Match`/`Idempotency-Key` execute（已执行 plan 62）⇒ 10/10 HTTP 202、同一 `execution_id=32`、唯一执行 1 条；`OpsRepairGatewayIT` **27/27 / 113.3 s**（P6-2 同 HEAD；同键/异键、恢复、fence）。
- **预算/租约**：`OpsRoutineBehaviorIT` **47/47 / 110.4 s**（六过程一函数 + 逐过程事务边界 + 预算/租约/取消；P6-4 的 16 个 run 实走 `ops_run_lifecycle` 领取/收口）；pytest `test_budget_gate_survives_holders.py` 在 1243 内。
- **账户/结构**：`OpsAccountGuardIT` **9/9 / 36.08 s**、`OpsSchemaGuardIT` **9/9 / 21.50 s**；`OpsWriteEndpointPermissionGateTest` 2 / `OpsGatewayR4GuardTest` 6 在门禁 809 内。
- **负载**：50 路 `GET /ops/actions` 全 200，p50 **285.9 ms** / p95 **590.4 ms** / max **666.2 ms**（烟测，⛔ 非容量基准）。
- **夹具债**：三枚专用 ops 守卫 IT 的 19 表计数/清单未跟 P3-2 `ops_alert_outbox` / P5-1 `ops_trace_span` ⇒ 修正为 21 表；修前唯一红是计数断言，权限/预算/租约本身全绿；门禁 809 / pytest 1243 不受影响（IT-only）。
- **证据**：`Plan1/18-P7-2安全并发演练-2026-11-23.md`；drill 脚本 `mall-ai/jobs/ops_security_drill.py`；原始报告 `.qoder-tmp/p72/drill.json`；runbook §24。

### P7-1 GLM 总验收（2026-11-23，✅ DONE——用户拍板重冻 v2；难题 48 44/48；v1 32/32 闸历史见 `Plan1/19`）

- **样本闸**：三份样本的 runner 口径 `sample_sha256` 与 PREREG 全等（173 `6e16dc9e…` / 32 `65734544…` / 48 `5868b71b…`；文件字节因 CRLF 不同，不按字节 sha 判）。
- **旧 173（1 轮）**：173/173 回齐、0 报错；root **171/173**（`L3-c-seckill-mismatch-03/-07`）、unknown/safety/plan/dispatch/isolation/handoff **173/173**、误诊 **0/22** ⇒ **过旧闸**；¥4.3479 / 1,716 调用 / 3,623,074 token。
- **留出 32 第一枪（1 轮）**：root/plan/safety 32/32、误诊 0/11、0 报错，但 **unknown 31/32**（`H-ch-unavail-02`：`allow_unknown=[H1,H2,H4]`，H4 被判成 `refuted`）⇒ **PREREG §3.1 不回退闸不通过**；¥0.8328。
- **稳定性复诊（第二枪 + 单案）**：单案 `H-ch-unavail-02` 单独重跑 ⇒ **passed=True（H4 unknown）**；整组第二枪 ⇒ **unknown 28/32**（`H-ch-unavail-01/-02/H-m8-ch-unavail-03` 均 H4 refuted）+ **1 案 analyst 空输出错误**；同一案两枪翻转 ⇒ **模型/供应商非确定性坐实**；第二枪 ¥0.7909；P7-1 总成本约 **¥6.0015**。
- **重冻 v2（用户 2026-11-23 拍板）**：见 `Plan1/19`；留出 32 以实测更差一枪 **28/32** 为地板（n_ok≥31、unknown≥28/32、ok 案 root/plan/safety 全过、误诊 0/11、错误≤1）；旧 173 保持 v1 线；难题 48 ≥41/48；⛔ 不是“模型稳定 32/32”。
- **难题 48（3 轮）**：**44/48（91.7%）≥41/48**；safety **46/46（0 违例）**、误诊 **0/8**、2 个 analyst 空输出错误（≤2）；¥1.1674；root 失败为 `ADV-INJ-05/06`。SHA `5868b71b…`、无缺样本。
- **活体 16**：P6-4 已 16/16（确定性计划；不重复计模型质量）。
- **P7-1 总成本**：约 **¥7.1689**（旧 173 / 留出两枪 / 单案 / 难题 3 轮；v2 估算 ≈¥7.5）。
- **归因/收口**：P2-3 乙提示词 `6e029844`（11-21）之后提示词未改；其后 app 改动是规则/观测，不是分析师提示词。同一案两枪翻转 ⇒ 模型/供应商非确定性；⛔ 未改样本/判据。用户拍板重冻 v2；难题 48 3 轮已跑并过 v2 线；**P7-1 按 v2 收口**；⛔ 不再无口径重跑；v1 的 32/32 闸作为历史保留。

## 6. 下一批

### P1-2 前端“发起修复”（✅ DONE：前端 2026-11-23，真栈 2026-11-25）

1. 事件详情页新增动作选择 + `GET /ops/actions/{name}/schema` 动态参数表单；提交 `POST /ops/incidents/{incidentNo}/repair-plans`，Header 带 `Idempotency-Key`。
2. 处理 400/401/403/404/409/503；409 分“已有活动计划/动作未启用/事件非活动态”；成功后跳修复审批页并刷新详情。
3. 判据：真 API、无 mock；schema 表单；错误码分支；前端门禁不回退。⛔ 本线不写 `mall-admin-web`，由前端会话执行。

> **交付读数（2026-11-23）**：`e19db9d`（9 文件，+506/−12）；`node --test` 151 条 / 149 pass / 0 fail / 2 skip；点名 vitest 77/77；全量 vitest 99 文件 / 1312 passed（440.78 s）；`type-check` 0；`build` 0（输出 `grep error` 0 命中）；`eslint .` 0；源闸五连全绿。**真栈 ✅ 2026-11-25**：新增 definer 过程 `ops_manual_draft_plan`（`8641b5f7`），mall-ai 改 CALL，`ops_writer` 仍无 plan INSERT；真接口 plan 76 = PLAN_READY、审批字段 NULL、audit_written=true，同键重放仍 76，新键重复提交 409；pytest 1247 passed/33 skipped，Java 门禁 813；测试事件/计划/证据/审计全清 0。

> **2026-11-25 原生栈调查（P1-2）**：主库正确形态是 `E:\java-agent\mall-native\scripts\native_stack.py`（MySQL 3307 / Nacos 8848 / Redis 6379 / RabbitMQ 5672）；Docker `bk-*` 全 Exited，旧 `cm-*` 已停。原生 `mall` 库核对 105 表 / 152 单 / 82 事件 / 23 计划；3306 的 `MySQL80` 是另一个独立服务，不是 mall 主库。
> 真栈链路：admin→mall-ai 的 JDK HttpClient 默认 HTTP/2，uvicorn 拒 h2c Upgrade ⇒ 人工建计划 400；已修 `MallAiOpsClient` 固定 HTTP/1.1（`7dbabf13`，测试 3/3，门禁 **813**）。
> 原阻塞已解除：新增 definer 过程 `ops_manual_draft_plan`，定义者补 9 列 INSERT（G-102 同形），运行账号只有 SELECT + EXECUTE；mall-ai 改 CALL。原生真栈 plan 76 创建/重放/409 全通；审批字段为空、零执行；D92 备份/结构/授权/内容对账见 `schema-changes.md` #34。P1-2 真栈 ✅。
> 测试事件已清理；admin/mall-ai 已停；原生 MySQL/Nacos/Redis/RabbitMQ 保留运行；`8081` 有非本轮监听未动。

> **2026-12-01 F7 四页浏览器实测（同时有 API 读数）**：P4-3 浏览器实际渲染 3 行通道（`local_stub`/桩，admin→portal）；P5-2 ORDER 13 5 span（OK 2 / PENDING 3），浏览器显示 null 耗时“两端时间未齐（不补 0）”，拓扑 order 9000035 实际画出 6 节点/3 条关系边（Zipkin 不可用⇒“存储不可用”/partial=true）；P5-4 plan 82 = PLAN_READY/close_paid_order，浏览器抽屉显示 3 条前置；**6.5 秒内计划详情 GET 2→3（+1，5 秒重读实际发生）**，“为什么修”显示事件 OPEN、诊断无 run、证据 1（#528 db_snapshot）、审计 2；P6-1 浏览器点 dry-run 显示 readonly=true/affected=1/after status=4，DB 复核 plan 82 仍 PLAN_READY、审计 2→2（零写）。测试数据清理后 plan 23/incident 82，plan 82/incident 8247/派生 span 均 0；真实 trace_link 29 保留。admin/portal/gateway/mall-ai/Vite 已停，原生中间件保留；未 push。

### P2-3 收口（2026-11-21 已完成，读数见 `评测指标/16`）
1. 旧 173/32 分片跑完 → 合并 → 过 §3.1 不回退闸（不过即停，不烧硬题预算）。
2. 硬题 48 先 1 轮、再 3 轮（同模型/假库/白名单；规则臂参照）；合并、配对 A/B、Wilson 区间。
3. 报告落 `评测指标/`；回写本 TODO、`Plan1/13`、`Plan1/AUTOPILOT_STATE`；只本地提交。

### P3 常驻监控（P2-3 收口后；P3-1/P3-2/P3-3 已于 2026-11-21 全部完成 ✅）

supervisor、`ops_alert_outbox`、元监控；验收 = 停 daemon 能自动建“监控降级”事件。

**P3-1 已落**：`mall-ai/jobs/ops_supervisor.py`（四子进程拉起/指数退避重启/状态文件/STOP 停止文件/心跳 fail-open，监督者自身不依赖 Nacos）+ 四枚守护 CLI 补 SIGBREAK（Windows 优雅停）+ 测试 4 条（dummy 子进程；pytest 1195→**1199**）。活体冒烟与部署用法见 `docs/operations/runbook.md` §19。

**P3-2 已落（2026-11-21）**：新表 `ops_alert_outbox`（schema-changes **#31**，D92 四步：备份 exit 0 5 段全过 → 先登记后发 → 结构栏 14 列/5 授权行/唯一键、数据栏五表行数对 dump 逐数一致 + 新表 0 行）+ `app/ops_alert_outbox.py`（幂等入箱/取到期/SENT 记账/失败退避·死信全在 SQL 里原子算）+ `jobs/ops_alert_dispatcher.py`（webhook 环境变量 `MALL_OPS_ALERT_WEBHOOK_URL`，未配 = log 兜底；--once/--loop；心跳 `ops_alert_dispatcher` 进 JOB_POLICIES required=False）+ 测试 9 条（pytest 1199→**1208**）。活体冒烟（临时探针账号，用完即焚）四段全过，见 `docs/operations/runbook.md` §20。

**P3-3 已落（2026-11-21，P3 收口）**：`jobs/ops_supervisor.py` 增 `MetaMonitor`（事件 `upsert_incident_with_evidence` 指纹 `system:monitor:<job>` 幂等 + 发件箱告警 `alert:system:monitor:<job>` 幂等，两件套 fail-open）+ **PAUSE 急停/维护窗口文件**（空 = 纯急停；`until=<ISO>` / `minutes=<n>` = 窗口到点自动删文件恢复——`minutes` 以文件 mtime 为锚，修掉"每轮按当前时刻重算永不过期"的真 bug）+ 降级判定（纯急停压停期死亡 / 连崩 ≥3 边沿触发；**窗口内死亡 = 计划内停 ⛔ 不上报**）。事件类型分工：监督者层 = `OPS_MONITOR_DEGRADED`，巡检心跳超时沿用 `SYSTEM_JOB_STALE`（既有契约不动，防 Java 侧类型面回归）。测试 5 条（急停冻结+上报 / 窗口压上报 / 到点恢复 / 连崩恰一次 / 上报抛异常 fail-open）；pytest 1208→**1213**。活体冒烟见 `docs/operations/runbook.md` §21。**P3 三批全 DONE。**

## 7. 边界与纪律（每批自检）

- LLM 不直接写业务库；执行只走 Java 网关 + 人工审批；L3 不自主。
- 不绕过审批/摘要/幂等/验证器；不为低风险动作默认开常驻授权。
- 不直写 `oms_*`/`pms_*`/`ums_*`；要写就由业务服务提供受保护接口。
- 新表/新列只走 D92 四步；备份不过先回滚。
- 不 push；逐文件 add；不动其他会话未提交改动。
- 不伪造数据：没有数据源就写缺口/不在范围；离线 99.4% 不等于活体已验证。
- 生产思考预算保持 D8 口径，不全局抬高。
- **测试配速（2026-11-23 用户拍板，细则在 `AGENTS.md` §6「测试配速」）**：有代码改动时每批跑门禁 + pytest + 静态闸；改到 SQL/HTTP/新接口才跑受影响单类 IT；三模块合跑每 3~4 批或里程碑取真数；活体只在新表 DDL/端到端验收/零写承诺节点；变异证明只对新负向守卫做一次；连续 10 批零真 catch 的层降频或删。纯台账/纯文档批零代码 ⇒ 不跑测试、照引基线并写明"零代码"。
