# M7 施工卡 — 网关 + 独立验证器 + 审批 + SSE（阶段4 下半）

> 参考层：02 §3.4（执行时序）/§4（验证器不变量）、04 §A4/§C1、06 §5.5/§6。前置：M6 全绿、决策 5.1/5.2/7.2 已拍。

## 前置状态
M6 全绿；决策 5.1（STALE 双条件）、5.2（Feign 0 重试+5s）、7.2（P3 上 SSE+票据）已拍并回写。

## 目标
审批 → 受控执行 → 独立验证 → 终态全链路可走：admin-web 批准计划，网关编排（precheck/STALE/执行/验证），验证器独立重读不变量定 RESOLVED/FAILED/ESCALATED；前端审批/执行/审计三页接真数据 + SSE 实时诊断流。

## 文件白名单
| 动作 | 文件 |
|---|---|
| 新建 | `mall-admin/src/main/java/com/dev/mall/controller/OpsRepairPlanController.java`（A4 全部：approve/reject/execute/list/detail；权限门照 AiTicketController+AiOperationsPermission 形制） |
| 新建 | `mall-admin/src/main/java/com/dev/mall/client/PortalOpsClient.java`（Feign，带令牌照 PortalRefundFeignConfig；0 重试 5s 超时） |
| 新建 | `mall-admin/src/main/java/com/dev/mall/component/OpsRepairGateway.java`（编排：STALE 检查→EXECUTING→调 portal→VERIFYING→Verifier→终态；全程写 execution+audit） |
| 新建 | `mall-admin/src/main/java/com/dev/mall/component/OpsRepairVerifier.java`（独立包内聚；V1-V6 逐条落 verify_result） |
| 新建 | `mall-admin/src/test/java/com/dev/mall/it/OpsRepairGatewayIT.java` |
| 新建 | `mall-admin/src/test/java/com/dev/mall/ops/OpsRepairVerifierTest.java` |
| 新建 | `mall-ai/app/routes_ops.py`（POST /ops/diagnose 内部触发 + GET /ops/diagnosis/{runId}/events SSE；票据校验；**事件词表按 04 §C1 v1.2**：agent.started/handoff/tool.completed/evidence.added/agent.message/agent.completed/agent.failed/run_cancelled + 既有九类） |
| 定点修改 | `mall-ai/app/main.py`（仅追加 `include_router(routes_ops)` 一行） |
| 修改 | `mall-admin-web/src/views/ops/repairs/**`、`executions/index.vue`、`detail.vue` 审批区（接真执行） |
| 新建 | `mall-admin-web/src/utils/ops-sse.ts` + `tests/unit/ops-sse.spec.ts` |
| 收口 | logs / README / 队列 MO-M7 |

## 步骤
1. **判据先行**：`OpsRepairGatewayIT` **八组**——批准后执行成功（RESOLVED + verify VERIFIED）/ 幂等（同计划二次执行：同键返回已有 execution_id、异键 409）/ **STALE（审批窗内取消订单 ⇒ execute 返回 OPS_PLAN_STALE，不落地）** / 验证分离（执行结果被篡改 ⇒ Verifier 仍以 DB 读数判 FAILED）/ L3 ⇒ 423 拒绝 / **职责分离（执行人=审批人 ⇒ 拒绝；变异：摘掉分离守卫 ⇒ 成功用例恰红）** / **响应丢失恢复（portal 成功+响应丢失 ⇒ 执行转 `RECOVERING`、**完整有效判定集** 复查收口，且无第二次副作用）** / **恢复扫描（启动+定时领取超时 `EXECUTING`；双 worker 并发只有一个获得；旧请求回来返回执行实际终态，⛔ 不回执行）**；**四轮追加：跨服务 fencing 两态——恢复先夺权 ⇒ 迟到 portal 请求被拒（409 零写）；portal 先提交 ⇒ 恢复复查得 RECONCILED（⛔ 不得判 NOT_EFFECTIVE）**。
   > 审批强制语义（v1.4 评审采纳）：服务端从**可信身份上下文**取操作人（⛔ 不接受请求体自定身份）；approve 绑定 `If-Match` 的 **plan.version**（版本变 ⇒ 旧审批不可用）；重复 approve/execute 返回已有结果或明确冲突，⛔ 不回执行。
2. `OpsRepairVerifierTest`：V1-V6 逐条（V6 按决策 6.1 用 audit 核对）。
3. 实现 Gateway/Verifier/Client/Controller；审计写 `ops_audit_event`（actor=Sa-Token 用户）。
4. `routes_ops.py` + main.py 一行接入；SSE 票据校验（一次性、60s、二次连接拒绝——判据进 ops-sse.spec.ts）；**事件从 `ops_diagnosis_event`（03 §3.8）读发**——`Last-Event-ID`=seq、断线/重启重放读库；**票据防泄漏**（网关/反代与应用日志排除票据参数）一并进 `.spec.ts` 判据；事件词表按 04 §C1 实现（含 agent.*），与 M5 的 `ops_events.py` 对齐。
5. 前端：审批操作区真执行 + executions/audit 页 + SSE（降级 2s 轮询）；变异：摘驳回理由 required ⇒ 恰红。
6. 端到端演示读数：注入→检测→诊断→批准→执行→验证→事件 RESOLVED，全程 ops 表读数 + 页面截图落盘。

## 判据
**🔴 十四轮（v1.17）动作目录与验证扩域判据**：① 网关/前端/起草三处动作名单**只从 `/ops/actions` 读**（⛔ 三处各写一份清单，代码审查逐个找硬编码动作名）；② 每个启用动作都要自带 **独立验证器**（`verifier` 列非空）——⛔ 把"接口返回 200"当修复成功，新域动作的验证判据要读该域权威表（如退券读 `sms_coupon_history.use_status` + `order_id` 归零，秒杀读 Redis↔DB 两侧相等）；③ L3/需授权动作 ⛔ 出现在可执行档位（注册表里就没有），且 `reconcile_stock_lock_ledger` 对 sku 98/102 **硬跳过**留前后对账读数（04 §F-45）。
IT **八组**含变异；VerifierTest 全绿；**负向测试集（04 §F 8/12）全绿**；**execute 绑定检查（§F 9）+ 恢复协议判据（§F 11：RECOVERING 不入终态展示、四分结论）**；**审计独立事务（业务回滚仍留「尝试」记录，语义分级）**；SSE 票据 + 读事件表 + 防泄漏判据；八道门禁全绿；门禁/pytest 基线只涨；端到端读数落盘。
**三轮评审（v1.6）追加判据**：**fencing 专项**——「旧请求迟到、新 worker 先恢复」⇒ 旧 worker 不得覆盖终态/不得发布成功结论；**幂等命名空间分离**（approve/reject/execute 各自独立请求作用域；业务执行键服务端生成、attempt 固定 1、绑主体/版本/订单）；**审计三阶段**（尝试/成功/失败——成功审计写失败 ⇒ 可靠补记或告警；关键安全操作连尝试审计都写不了 ⇒ **失败关闭**）；`outcome_code` 分列展示（`ALREADY_PAID_OTHER` **不入成功分子**）；precheck 签名密钥不进模型上下文/URL 日志/前端存储。
**四轮评审（v1.7）追加判据**：**跨服务 fencing 两态注入**（授权收回后迟到请求零写；先提交则恢复得 RECONCILED 不得判 NOT_EFFECTIVE）；**恢复判 NOT_EFFECTIVE 的前提 = 执行授权已收回**（未收回只能保持 RECOVERING——读超时 ≠ 远端操作已终止）。
**五轮评审（v1.8）追加判据**：**短事务边界**——admin **不得持执行行锁等待 Feign**（代码审查 + 并发 IT 证明「锁在 Feign 发起前已随短事务提交释放」）；放行标准五条随安全验收批一并核验（04 §G v1.8：同一权威执行锁 / 不持锁等外部调用 / 事务边界与权限验证 / 四态+迟响应注入全过 / 恢复仅在授权回收后下结论）。
**六轮评审（v1.9）追加判据**：**授权撤销点唯一化**——租约过期 ≠ 授权失效（唯一撤销点 = 恢复事务成功提交新 fence）；portal 先持锁 ⇒ 恢复等待其结束后按**提交后**权威状态定结论（专项 IT）；短事务冻结（admin 提交含 execution 冻结字段后才发起 Feign）；DEFINER 三条（定义者最小权限/无事务控制语句/活动事务锁证明）随 M1 判据。
**七轮评审（v1.10）追加判据**：**转态原子性**——计划 `APPROVED→EXECUTING` + execution 创建/冻结**同一本地事务**（条件更新 `WHERE status=APPROVED AND version`；唯一键冲突 ⇒ **返回已存在 execution**，⛔ 不当业务失败）；**审批/驳回路径与恢复路径锁序一致**（不反向多表加锁；死锁回滚处理）；**状态机完整性核对**——`VERIFYING/RECOVERING` 字典、超时扫描范围与终态转换三者一致。
**八轮评审（v1.11）追加判据**：恢复扫描覆盖**所有租约失效非终态**（EXECUTING/VERIFYING/RECOVERING——含「恢复 worker 再次崩溃遗留中间态」场景）；`VERIFYING` 为**持久化状态**（字典/扫描/终态转换三者一致）；事件序号 = 锁 run 行 **`last_event_seq` 原子递增 + 同事务插事件**（并发/重启唯一性 IT）；**审批-执行命令绑定比对（改后必拒）**在网关侧复验。
**🔴 九轮评审（v1.12）追加判据**：① **approve 路径改走 DEFINER 过程 `ops_approve_plan`**（网关不得自己 UPDATE 摘要列——代码审查 + 权限实测双证）；② **审批不可重开**：`APPROVED→AWAITING_APPROVAL` 请求 ⇒ 409 + 审计，且库中 `approved_command_digest/approved_by/approved_at` **逐字节不变**（重复 approve 同 Idempotency-Key ⇒ 原结果；异键 ⇒ 409）；③ **摘要重算同源**：网关执行时重算调用与批准时**同一段 SQL/同一过程**，负向=人为把网关侧规范化改一个字段序 ⇒ 「审批 A 执行 B」判据必红；④ **状态字典对齐**（03 §4.3）：恢复扫描 `WHERE status IN (1,2,3)` 三态各造一枚租约过期样本，断言**全部被领取**、终态样本一律不动；「恢复 worker 自身崩溃遗留 `RECOVERING`」⇒ 下一轮重领并把结论写清；⑤ **审计写入授权口径**：网关只 `INSERT` `ops_audit_event`（其 UPDATE/DELETE 在 M1 已实测 1142），「业务回滚仍留尝试审计」用例配**读库**证据（不是读日志）；⑥ 非终态展示如实（`VERIFYING/RECOVERING` 不得渲染成成功/失败）——前端读数一并落盘。
**🔴 十轮评审（v1.13）追加判据（网关不得再有改计划状态的"顺手 SQL"）**：⑦ **网关写计划状态只有两条路**——批准调 `ops_approve_plan`、其余迁移调 `ops_plan_transition`；代码审查 + 权限实测双证（`ops_writer_admin` 对 plan **无任何 UPDATE** ⇒ 网关想直写也写不动，这条比审查更硬）；⑧ **审批身份与时间不可被普通账号改写**：`UPDATE … SET approved_by/approved_at` ⇒ 1142（真实账号 SQL，⛔ HTTP 409 不算）；且 `approver` 入参**只从 Sa-Token 上下文取**，负向=请求体塞 `approver` 字段 ⇒ 被忽略且审计记录的是真实登录人；⑨ **非法重开的端到端反例**：`REJECTED`/`STALE` 计划无论走网关还是被人为改回 `AWAITING_APPROVAL`（用高权账号造场景），`ops_approve_plan`/`ops_plan_transition` 都**必须拒**且留审计——证明"过程不是只看当前态"；⑩ **摘要同源**：核验调 `ops_compute_command_digest`（⛔ 调 `ops_approve_plan`、⛔ Java 另写），且 `digest_algo_version` 升版 ⇒ 旧批准一律判不匹配（转 STALE + 重走审批）；⑪ **审计写入统一句**：网关**可 INSERT 追加、不得 UPDATE/DELETE**，`event_key` **必填**（四类 phase 派生不冲突；缺键 1048、同类重复 1062）；⑫ 前端**不提供"退回待审"动作**，非终态如实展示（`VERIFYING/RECOVERING/CANCELLING`）。
**🔴 十一轮评审（v1.14）追加判据**：⑬ **身份来源四个入口一起测**——`approve / reject / 转 STALE 迁移 / 恢复登记` 全部只从 Sa-Token 取操作人；逐一在请求体注入伪造 `actor`/`approver` 字段 ⇒ 服务端**忽略**且审计记**真实登录人**（⛔ 只测 approve 一个入口）；⑭ 🔴 **恢复审计键带 fence**——同一 execution **连续两次恢复**（两个不同 fence）⇒ 两条 `exec:{id}:recovery:{fence}` 都写得下、各自可追溯；同一 fence 内重放 ⇒ 撞 1062 **不重复**（不带 fence 时第二次恢复会被唯一键吞掉，审计只剩第一次）；⑮ **批准消费资格位**——批准后 `approval_eligible=0`，同一资格二次批准 ⇒ 被拒 + 审计；驳回/转 STALE 时资格位由受控路径归 0（⛔ 应用账号自己改，它连 UPDATE 都没有）；⑯ **超额与停用联动**——run 出现 `budget_overrun` 后，网关侧不得再放行新的模型调用/执行触发（读 run 的预算态判定，⛔ 只看内存标记）。
**🔴 十二轮评审（v1.15）追加判据——把"人工性"放回它真正所在的位置**：⑰ 🔴 **「人工审批不可被绕过」是应用层 + 认证层的判据，⛔ 不是数据库的**（v1.15 定界：拿到 `EXECUTE` 就能连 CALL `ops_plan_transition` → `ops_approve_plan(…, 自选 approver)` 且两枚过程前置全成立；DEFINER 过程内 `CURRENT_USER()` 返回定义者，识别不出调用者）⇒ 本卡四条硬判据：(a) 操作人只从 Sa-Token 取；(b) 请求体自报 approver/actor **一律忽略**（四入口逐个注入验证）；(c) **审批二次确认**——回显命令摘要并要求确认位（如 approved_command_digest 前 8 位）随请求提交，服务端比对后才批准；(d) 执行人≠审批人；收口结论明写"数据库侧只保证迁移合法 + 摘要绑定 + 四列原子 + 审计只增"；⑱ **超额停止位读侧**：编排层每次发起模型调用/新执行前读 run.budget_overrun 与预算条件（负向：置 1 后仍放行 ⇒ 判据红；🔴 **重启 mall-ai 进程后重测一次**，证明不是内存标志）；⑲ **诊断事件写入统一入口**：M7 侧任何新增事件走 ops_event_append（⛔ 自行 UPDATE last_event_seq——该列已不在授权清单）。
**🔴 十三轮评审（v1.16）增补判据——二次确认必须自己可执行、可复验**：⑳ **审批挑战四负向**：未取 `GET /approval-challenge` 直接 approve ⇒ 409；重放已消费的令牌 ⇒ 409；签发后计划 `params/version` 变化使命令摘要不符 ⇒ 409；过期或跨主体（用别人的令牌）⇒ 409。🔴 **消费必须原子**（`GETDEL`/Lua）：把"先查后删"改成两步 ⇒ 并发两请求都批准 ⇒ 判据必红；㉑ **`confirmed:true` 这类客户端布尔 ⛔ 不作为任何判据的通过条件**（写进代码审查清单）；㉒ **审计身份两轨**（03 §3.6）：人工轨测"注入自报 `approver/actor` 一律忽略"；🔴 **服务轨测"后台恢复 worker 完成一次恢复后，`ops_audit_event.actor` 里 ⛔ 出现任何真实 admin 用户名"**（固定 `svc:recovery-worker` + `detail` 记 `{worker_id, execution_id, fence, trigger}`）——上一版"四个入口都只从 Sa-Token 取操作人"对后台 worker 是不成立的，硬统一的后果是**伪造身份留痕**；㉓ **`event_key` 执行链统一 `exec:{execution_id}:{phase}:{fence}`**（phase=attempt|success|failure|recovery）：同一 fence 重放 ⇒ 1062 幂等；换 fence ⇒ 两条审计都在；🔴 **全篇 ⛔ 并存不带 fence 的旧文法**（代码里 grep `exec:` 拼串逐个对齐）；㉔ SSE 序号来源不变：仍只读 `ops_event_append`/`ops_run_lifecycle` 分配的 `seq`，⛔ 网关自行 UPDATE `last_event_seq`

## 决策点
- 【问用户】5.1/5.2/7.2 开工前确认；若 Feign 形制与现有 client 包结构冲突 → 现场新增点。

## ⛔ 本卡禁做
网关绕过 Verifier 判 RESOLVED；自动重试；Verifier import Gateway/诊断类；改 portal 侧 M6 文件；前端改现有页面；SSE 免票据。

## 回滚
删新文件 ×11 + main.py/router 定点行还原；ops_repair_execution/audit 数据可清。

## 收口核对单
白名单 11 项对照；五组 IT + 变异；端到端全链读数；六件套。**阶段 4 出口**：你走一遍「注入→审批→修复→验证」并认可 ⇒ M8 另议。
