# M6 施工卡 — portal 受控执行域（阶段4 上半）

> 参考层：02 §3.1-§3.5（组件/六条前置/时序/幂等）、04 §B2（reconcile 契约）。前置：M5 全绿。本卡无决策点（5.1/5.2 属 M7）。

## 前置状态
M5 全绿；M3 的 `LocalStubPayQuery` 在位。
> 🔴 **v1.12 九轮开工门**：M1 的 **03 §5.2 授权后置校验（现行全条；v1.12 立六条后经十/十二/十三轮扩项）必须全绿并落读数**——**任一未过 ⇒ 本卡与 M7 的真实业务执行不得开工**（权限迁移未成功时，「冻结字段不可变」「审批摘要一次性写」都只是纸面）。
> 🔴 **开工第一步（v1.5 二轮评审 P0-4）**：实测**退款创建路径的锁/事务协议**（03 §7-5，读 `AlipayRefundServiceImpl` 与售后创建路径）——共享订单行锁 ⇒ 统一锁序后「无进行中退款」判可证；**不共享 ⇒ 停下报用户重估该动作安全条件**（决策 8.10）。
> 🔴 **三轮 P0-1/P0-2 追加前置**：核实**回执表与 `oms_order` 同一数据源与事务管理器**（同库 ≠ 同一事务——读 portal 数据源/事务配置取证落盘）。
> 🔴 **五轮 P0-A/B 追加前置**：授权锁经 **`SQL SECURITY DEFINER` 存储过程**取（portal 仅 EXECUTE；⛔ 不授宽泛 UPDATE；须过实际权限测试）；**admin 先短事务提交 EXECUTING+fence、再事务外调 Feign**（⛔ 不持锁等外部调用）。

## 目标
`POST /internal/ops/reconcile/order-payment`：内部令牌保护、六条前置条件在执行事务内原子重验、复用现有 CAS 与幂等闸门落地；失败整事务回滚、零部分生效；任何失败不自动重试。

## 文件白名单
| 动作 | 文件 |
|---|---|
| 新建 | `mall-portal/src/main/java/com/dev/mall/service/OpsReconcileService.java`（接口，一行注释） |
| 新建 | `mall-portal/src/main/java/com/dev/mall/service/impl/OpsReconcileServiceImpl.java`（@Transactional；复用 `PortalPaymentDao`/`PaymentIdempotentGuard`，不改其内容） |
| 新建 | `mall-portal/src/main/java/com/dev/mall/controller/InternalOpsReconcileController.java`（`/internal/**` 自动受 `InternalAuthInterceptor` 保护，04 §B2 逐字） |
| 新建 | `mall-portal/src/test/java/com/dev/mall/portal/it/OpsReconcileIT.java` |
| 新建 | `mall-portal/src/test/java/com/dev/mall/portal/ops/OpsReconcileServiceTest.java` |
| 定点追加 | `mall-portal/src/main/resources/dao/PortalPaymentDao.xml`（**新增 `markPaidByOrderId` 主键 CAS 语句**；⛔ 不改既有 by-orderSn 语句）（v1.4 评审 P0-2） |
| 收口 | logs / README / 队列 MO-M6 |

## 步骤
1. **判据先行**：`OpsReconcileIT` **八组**——成功路径（status 0→1 + lock_stock 扣减一次）/ 金额不一致 ⇒ 409 PRECONDITION_FAILED 且订单仍 0 且无部分写入 / 幂等重放 ⇒ IDEMPOTENT_SKIP 且零副作用 / 状态冲突（已取消）⇒ 409 CONCURRENT_STATE_CHANGE / **并发同键（后到者 0 行 ⇒ SKIP，单副作用）** / **响应丢失复查（portal 成功但 admin 未收到 ⇒ 执行记录转 `RECOVERING`、完整 V1~V6 复查收口）** / **零行分类（v1.5 P0-2：无回执+status=1 ⇒ `ALREADY_PAID_OTHER` 且⛔不记本次修复成功；回执撞键 ⇒ `IDEMPOTENT_SKIP`）** / **退款并发（退款创建与修复竞争 ⇒ 不误修；结论依 03 §7-5 实测）**；另加**反例：同 `order_sn` 双行 ⇒ CAS 只动指定主键行**。
2. 单测：前置条件逐条的纯逻辑（mock 查单读数）。
3. 实现 Service（**v1.6 定稿序 + v1.7 授权锁 + v1.8/v1.9 落法**：**事务外查单 → 开事务 → 锁执行行校验授权（经 DEFINER 存储过程；`status=EXECUTING+fence=expect+全部执行依据取自 execution 冻结字段 action/params_digest/目标`——v1 不读计划表，不过⇒409 零写、拒绝留 admin 审计）→ 按主键锁订单 FOR UPDATE → 以锁后权威读数校验订单+事实有效期 → 锁内查退款约束 → 核验回执不存在 → CAS `markPaidByOrderId` → 写成功回执 → 提交**；任何失败**回滚本次事务（含新回执）**）+ Controller（定长比较交给既有拦截器；本 Controller 只做参数校验）；`PortalPaymentDao.xml` 定点追加 by-id 语句。
4. IT 三发：首绿 / **变异（摘金额重验 ⇒ 金额判据恰红，防「只查一次」退化）** / 还原绿。
5. 运行时演示：internal 令牌调用成功/失败两态 curl 读数落日志。

## 判据
**🔴 十四轮（v1.17）扩域执行判据**：M6 的执行面从"唯一动作"改为**按注册表分档启用**（04 §A6/§F-42~44）。新增三条：① **`enabled=false` 的动作 ⛔ 能建执行**（网关侧拒，⛔ 只靠前端隐藏按钮）；② 🔴 **缺安全写口的域 ⛔ 自救**——代码审查 + 授权双证：两个 ops 账号对 `oms_*`/`pms_*`/`ums_*` 只有 `SELECT`，任何"为省事直连业务表 UPDATE"都算越界（要新写口 ⇒ M11）；③ **`schema_version` 参与命令摘要**：注册表里改某动作的参数 Schema ⇒ 该动作已批准计划的执行必须被摘要比对拒掉并转 STALE（变异判据：⛔ 把 `schema_version` 从摘要里摘掉，那条必红）。
IT **八组**含变异 + 双 `order_sn` 反例 + 零行分类/回执/退款并发读数（03 §7-5 结论随批落盘）；**三轮追加**：**回执只在成功路径提交**（构造「CAS 0 行 ⇒ 回执不得存在」反例判据）+ **同键异内容 ⇒ 409 IDEMPOTENCY_KEY_CONFLICT + 审计**（`request_digest` 校验）；**四轮追加（跨服务 fencing 两态）**：① 恢复先夺权 ⇒ 迟到 portal 请求被拒（`409 EXECUTION_NOT_AUTHORIZED`，订单/回执零变化）；② portal 先提交 ⇒ 恢复领取后复查得 `RECONCILED`（⛔ 不得判 NOT_EFFECTIVE）；**五轮追加（四态 + 专项）**：③ portal 已提交但响应丢失 ⇒ **不重放**、凭回执恢复、同一请求不得第二次状态转换；④ 恢复持锁中异常 ⇒ 事务提交则授权被可靠撤销 / 回滚则不误报夺权；⑤ **「同一把锁」并发证明**（恢复领取与 portal 请求争同一 DB 行锁）；⑥ **专项权限负向**：portal 账号不能越权改 execution 终态/fence（仅可走授权存储过程路径）；**六轮追加（冻结校验）**：⑦ 请求 params 的规范化 hash 必须匹配 `params_digest`（篡改 ⇒ 拒绝）；⑧ 「审批 A 执行 B」反例 IT——事后改计划参数 ⇒ 不生效（portal 以冻结记录为准）；**七轮追加**：⑨ 授权过程**返回冻结命令字段**（portal 以返回值为唯一执行依据；⛔ 请求体同名字段不覆盖；v1 不读计划表）；⑩ `params_snapshot` 与 `params_digest` 一致性（规范化规则统一：固定字段序 JSON+金额十进制）；⑪ `params_digest`/`request_digest` 覆盖字段清单落盘（分工：命令绑定 vs 重放识别）；**八轮追加（审批绑定负例）**：⑫ 审批后偷改计划参数 ⇒ 执行事务**拒建 execution + 计划转 STALE + 审计**（`approved_command_digest` 比对必红；🔴 **v1.12：⛔ 无「待重审」回退态，重审 = `version+1` 新计划**）+ **金额十进制比较（⛔ 禁浮点）与币种同验**；**🔴 九轮追加（摘要一次性写三旁路）**：⑬ 应用账号 UPDATE `approved_command_digest` ⇒ `1142`；⑭ 「退回 `AWAITING_APPROVAL` 再重批换摘要」⇒ **表外非法转移，条件更新 0 行 ⇒ 409 + 审计**（审批不可重开）；⑮ 命令变更后复用旧审批 ⇒ 执行被拒且计划转 STALE、**无 execution 产生**；⑯ 批准与执行重算摘要**必须同一实现**——用一段手写不一致的规范化反证判据必红（防两套算法漂移）；⑰ `ops_approve_plan` 过程内 `WHERE approved_command_digest IS NULL` 生效活证（批准后重复调用 ⇒ 摘要逐字节不变）；**🔴 十轮追加（审批状态旁路 + 摘要同源，v1.13 P0/P1-4）**：⑱ **三条真实账号 SQL 负向在本卡复跑**（不依赖 M1 读数）：`ops_writer_admin` 直跑 `UPDATE ops_repair_plan SET status='AWAITING_APPROVAL' WHERE … AND status IN ('REJECTED','STALE')` ⇒ **1142**；`SET status='APPROVED'`（从 STALE/REJECTED）⇒ **1142**；`SET approved_by='x', approved_at=NOW()` ⇒ **1142**（⛔ 只调 HTTP 期待 409 不算——那只能证明网关拒了，证不了数据库旁路已关）；⑲ **摘要重算只能调无副作用函数**：执行核验路径调 `ops_compute_command_digest(plan_id)`，代码审查断言**核验处未调用 `ops_approve_plan`**（那会触发审批写副作用）；Java 侧⛔ 另写规范化；⑳ **算法版本敏感**——`digest_algo_version` 变化 ⇒ 旧已批准摘要判不匹配 ⇒ 拒建 execution + 计划转 STALE + 审计（负向：改版本后仍能执行 ⇒ 本条必红）；㉑ **A 场景端到端反例（v1.14 改为可验收形态）**：用 root 把已驳回计划 `UPDATE … SET status=AWAITING_APPROVAL`（**不动资格位/版本/摘要**）后走正常审批 ⇒ **必须被拒**，识别依据是 🔴 **`approval_eligible=0`**（⛔ 别写"过程能从当前态识别它曾被驳回"——三条前置在该场景全成立，识别不了；评审正是抓这条矛盾），并断言对账发现"status 与最近合法迁移记录不一致"⇒ **冻结 + 告警 + 审计**；㉒ **INSERT 旁路（v1.14 P0-1）**：真实运行账号插"已批准计划"三变体（整行 / 只插摘要 / 只插审批人）⇒ 1142/3105 + **回读证明无新行**；㉓ **资格位一次性消费**——同一资格批准后再批准 ⇒ 被拒（`eligible` 已归 0）；㉔ **预算与执行无关性**——执行链不碰预算列，`ops_budget_apply` 的 fence 校验与执行 fence 互不串用（防"拿 run fence 当 execution fence"）；㉕ **`status` 单列负向（v1.15 P0-2）**——只多带 `status=4`、其余列全获准的那条 INSERT ⇒ 权限拒 + 回读无新行；㉖ **直接 CALL 的期望口径（v1.15 P0-1）**——本卡的 CALL 组合测试**预期过程成功**，断言对象是「非法迁移仍被拒 + 摘要/资格位生效 + 审计可追」，🔴 并把"人工审批由应用层证明"写进收口结论（⛔ 声称数据库已证明）；㉗ **序号入口**——恢复/执行链若写诊断事件必须经 `ops_event_append`（⛔ 自己 UPDATE `last_event_seq`）；单测全绿；`/internal/**` 缺令牌 401（fail-closed 复验）；门禁不回退。

## 决策点
- 无。幂等重放语义 = 200 `IDEMPOTENT_SKIP`（04 §B2 已 FROZEN）；若实现中发现与 CAS 语义冲突 → 现场新增点，停下报我。

## ⛔ 本卡禁做
新增任何写 `oms_order` 的其他路径；失败自动重试；绕过 `PaymentIdempotentGuard`/CAS 直写；改既有 Dao/Guard 文件的**既有语句**（仅允许定点追加 by-id 语句）；Controller 里写业务逻辑。

## 回滚
删本卡新文件 ×5 + `PortalPaymentDao.xml` 定点追加语句还原；无 DB 变更。

## 收口核对单
白名单（6 文件）对照；六组 IT + 变异读数；fail-closed 复验读数；六件套。
