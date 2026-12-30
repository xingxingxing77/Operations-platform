# MallOps 拒绝码清单（MO-D104-WO-9 / 前端工单 ⑨）

> **这份件解决什么**：前端把「服务端拒绝」落成页面常驻读数时，**只能按机器码归类**（⛔ 匹配中文 message：会改字、会被折叠、会被 i18n）。
> 本件 = ops 面 + 退款/退货/删除守卫的**稳定码清单**（码 + 语义 + 建议界面措辞 + 落点）。⛔ 复用已表示别的含义的码。
>
> **码在哪一层**（按接口而定，前端按此取，⛔ 猜）：
> 1. **`CommonResult.message` 的前缀** = `CODE: 人读中文`（多数 ops 拒绝；HTTP 状态码 = body `code`，见 WO-4）；
>    🔴 **2026-10-19 对账补充（MO-F4bv）；2026-12-13 F-P3-3 起改按「类名+方法+消息」指路**：现值有**两种冒号** —— 半角 `": "`（`AiMarketingController:59`、`AiTicketController:54`、`OpsDashboardService:138`、`OpsDiagnosisController` 的 `OPS_LOGIN_REQUIRED: …` 三处）与**全角 `"："`**（`OpsDiagnosisService.cancel` 的两条协议异常 `WRITE_FAILED：ops_request_cancel 未返回结果/结果为空`，以及 `OpsDiagnosisController.cancelUnmappedResultMessage` 拼出的「结果码：说明」）⇒ **两种都算**，前端按 `[:：]` 切（⛔ 只按 `": "` 切，全角那族会切不到）；
>    ✅ **`WRITE_FAILED：` 族名顶在专名之前 —— 已修（2026-10-19 MO-M2c）**：原 `OpsDiagnosisController:414`（2026-10-19 时点）= `"WRITE_FAILED：" + resultCode + " " + reason`（族名抢先、语义码要取第二个位置）⇒ 改为**专名子码顶头**（`resultCode + "：" + reason`；结果码缺失时回退族码 `WRITE_FAILED`，第一 token 规则仍成立）。修法 = 包内纯函数 `OpsDiagnosisController.cancelUnmappedResultMessage`（该支在真库几乎不可达 ⇒ IT 打不到，用无容器单测 `OpsDiagnosisCancelMessageTest` 5 格钉住 + 一刀变异 5 红；2026-12-13 起改为 `public static`，供 `com.dev.mall.ops` 的业务类调用）。🔴 **范围说明（对账用）**：本债的形状（族名 + 专名子码）在全仓只此一处；同文件其余 FAILED 族消息（`:175/:288/:303/:348/:416/:451` 及 `:384/:389`）是 §A 表已注册的通用族码（500 含异常摘要/过程散文），按 §D-1「码一旦下发不改字」**保持原样**，前端第一 token 规则对它们本就成立；🔴 **2026-12-13 F-P3-3 迁移记**：诊断口的消息体已搬到 `OpsDiagnosisService`（两条协议异常）与 `OpsDiagnosisController.cancelUnmappedResultMessage`（public static）；上面 `:175/...` 等行号是 2026-10-19 的历史证据，⛔ 不再按现值读；
>    🔴 **`OpsRepairPlanService` 那族 `message` = 纯机器码、没有中文**（`:551` = `new CodeResult<>(outcome.code, outcome.resultCode, data)`，`CodeResult` 定义于同文件 `:802`），同一枚码**又**在 `data.result_code`（`:543`）出现一次 ⇒ 前端按 §A 的建议措辞表念，⛔ 从 message 里找中文；🔴 **2026-12-13 F-P3-6 迁移记**：该族随业务逻辑搬到 `OpsRepairPlanService`，迁移前是 `OpsRepairPlanController:634/:925/:626`，上面新行号是现值；
> 2. **`data.result_code`** = 执行/预检的结果码（`OPS_EXECUTION_ACCEPTED` / `RECONCILED` / `ALREADY_PAID_OTHER` / `NOT_EFFECTIVE` / `INCONCLUSIVE` / `OPS_PRECONDITION_STALE`（执行期前置复验失败；P6-2））；
> 3. **`data[].disabled_reason_code`** = 动作目录里「为什么没启用」的专属码（本批新增，见 §B）；
> 4. **`status`** = 动作档位（`candidate/demo/needs_guard/needs_api/readonly/awaiting_user/l3_forbidden`）——
>    没有专属禁用码的动作，**`status` 就是机器码**（前端⛔ 去匹配 `status_reason` 的中文）。
>
> **落点**：本文件（清单真源）＋ `原接口契约 04`（接口语义）＋ `docs/api/ops-api.yaml`（机器投影）。三者冲突时以本文件与代码现证为准并回改另两件。

## A. ops 面（mall-admin `/ops/**`）

| 码 | 语义 | 建议界面措辞 | 落点 |
|---|---|---|---|
| `OPS_PERMISSION_DENIED` | 账号缺营销/AI 权限（`AiOperationsPermission`） | 当前账号没有营销权限，不能使用 AI 营销能力 | `message` 前缀；🔴 R2 起 body code=**403** ⇒ HTTP 403（原 500） |
| `OPS_LOGIN_REQUIRED` | 取不到后台会话（正常被登录守卫先拦，兜底） | 登录已失效，请重新登录 | `message` 前缀；🔴 R2 起 body code=**401** ⇒ HTTP 401（原 500） |
| `OPS_REJECT_REASON_REQUIRED` | 驳回理由为空 | 驳回必须填写理由 | `message` 前缀（reject 口）；🔴 R2 起 body code=**400** ⇒ HTTP 400 |
| `INCIDENT_TITLE_REQUIRED` | 人工报障 title 空 | 报障标题不能为空 | `message` 前缀（report 口） |
| `INCIDENT_ORDER_SN_UNRESOLVED` | `order_sn` 解析不到订单 | 这个订单号查不到订单，事件没有创建 | `message` 前缀（report 口） |
| `INCIDENT_NOTE_REQUIRED` | 备注正文空 | 备注不能为空 | `message` 前缀（notes 口） |
| `INCIDENT_REASON_REQUIRED` | 关单理由空 | 关闭事件必须填写理由 | `message` 前缀（close 口） |
| `INCIDENT_NOT_FOUND` | 事件号不存在 | 这个事件不存在（可能已被清理） | `message` 前缀（incident 全族） |
| `INCIDENT_NOT_CLOSABLE` | 当前态不可关（只许 RESOLVED/FALSE_POSITIVE） | 只有「已解决 / 误报」的事件才能关闭（当前状态：…） | `message` 前缀（close 口） |
| `INCIDENT_NOT_MARKABLE_FP` | 非活动态不可标误报（仅 status 1/2/3/5 可标） | 只有活动状态的事件才能标记误报（当前状态：…） | `message` 前缀（false-positive 口，409） |
| `FALSE_POSITIVE_REASON_INVALID` | 标记误报 reason_code 不在五枚举内 | 请先选择误报原因分类 | `message` 前缀（false-positive 口，400） |
| `FALSE_POSITIVE_NOTE_REQUIRED` | 标记误报说明为空或超过 500 字 | 请填写误报说明（500 字以内） | `message` 前缀（false-positive 口，400） |
| `INVESTIGATE_DOMAIN_INVALID` | 定向调查 domain 缺失/非法/非大写 | 定向调查必须选择 A~E 中的一个业务域 | `message` 前缀（investigate 口，400） |
| `INVESTIGATE_RUN_IN_PROGRESS` | 该事件已有进行中的诊断或调查运行（status 1/2/6） | 这个事件正在诊断或调查中，请等当前运行结束后再发起 | `message` 前缀（investigate 口，409） |
| `ACTION_NOT_FOUND` | 动作不在注册表 | 这个动作不在动作注册表里 | `message` 前缀（schema 口） |
| `DASHBOARD_RANGE_INVALID` | `range` 非法 | 时间范围只能是 24h 或 7d | `message` 前缀（dashboard） |
| `DASHBOARD_DIST_WINDOW_INVALID` | `distWindow` 非法 | 分布窗口只能是 1h / 6h / 12h | `message` 前缀（dashboard） |
| `DASHBOARD_AGGREGATION_FAILED` | 聚合失败 | 概览数据暂时读不到，请稍后重试 | `message` 前缀（dashboard） |
| `OPS_INCIDENT_NOT_FOUND` / `OPS_RUN_NOT_FOUND` / `OPS_PLAN_NOT_FOUND` / `OPS_EXECUTION_NOT_FOUND` | 诊断/计划/执行目标不存在 | 这条记录不存在 | `message` 前缀 |
| `OPS_RUN_NOT_CANCELLABLE` | run 已终态，不可取消 | 这次诊断已经结束，不能再取消 | `message` 前缀（cancel） |
| `OPS_RUN_CANCEL_CONFLICT` | 取消与状态变更并发 / QUEUED 带持有者的畸形行 | 状态刚被改过，请刷新后再试 | `message` 前缀（cancel） |
| `OPS_TICKET_UNAVAILABLE` | 签票端不可用 / 回包缺票 | 实时流暂时拿不到票，已转轮询 | `message` 前缀（diagnosis-tickets） |
| `OPS_IF_MATCH_REQUIRED` | execute 缺 `If-Match` | 页面版本不同步，请刷新后重试 | `message` 前缀（execute） |
| `OPS_EXECUTOR_IS_APPROVER` | 审批人 = 执行人 | 审批人与执行人不能是同一人 | `message`/`result_code`（execute） |
| `OPS_PLAN_NOT_APPROVED` / `OPS_PLAN_STALE` / `OPS_PLAN_VERSION_MISMATCH` / `OPS_PLAN_TRANSITION_FAILED` | 计划状态不允许本次操作 | 计划状态已变化，请刷新后重新走审批 | `message`/`result_code` |
| `OPS_PRECONDITION_STALE` | 执行期前置复验失败（订单状态已漂移/已软删/不存在；P6-2 支持集 2/14） | 这条计划的前提已不成立，请刷新后重新评估，不要执行 | `message`/`result_code`（execute；计划转 STALE，零执行） |
| `OPS_APPROVAL_CHALLENGE_MISSING` / `_INVALID` / `_EXPIRED` / `_SUBJECT_MISMATCH` | 二次确认令牌缺失/非法/过期/跨主体 | 二次确认已失效，请重新获取确认码 | `message` 前缀（approve） |
| `OPS_DIGEST_UNCOMPUTABLE` / `OPS_DIGEST_MISMATCH` / `OPS_DIGEST_RECOMPUTE_FAILED` | 命令摘要不可重算/不匹配 | 计划内容与批准时不一致，不能执行 | `message`/`result_code` |
| `OPS_ACTION_NOT_EXECUTABLE` / `OPS_ACTION_NO_EXECUTOR` / `OPS_RISK_FORBIDDEN` / `OPS_RISK_FORBIDDEN_L3` | 动作档位/风险级禁止执行 | 这个动作当前不允许执行（看动作目录的档位原因） | `message`/`result_code` |
| `OPS_EXECUTION_CONFLICT` / `OPS_RECOVERY_NOT_CLAIMED` / `OPS_TX_FAILED` / `OPS_GATEWAY_ERROR` | 并发/恢复/事务/网关失败 | 执行暂时没成功，请按执行记录重试或转人工 | `message`/`result_code` |
| `OPS_TARGET_ID_MISSING` | 计划 params 里没有任何可用目标主键（`order_id`/`relation_id`/`sku_id`/`coupon_id`/`apply_id` 全缺） | 这条计划没有可执行的目标对象，请修正计划参数后重走审批 | `result_code`（execute）；🔴 R4 起前置 409，⛔ 不再落 `order_id=0` 走完整条链 |
| `OPS_REGISTRY_UNAVAILABLE` | 诊断规则注册表不可用（mall-ai 无注册表降级态 `source=none`，`GET /ops/scenarios` 与 `registry-options` 代理） | 注册表暂不可用，无法分诊或列出场景选项 | `data.reason`（HTTP 503；`08` §12 增补登记，AG-P2） |
| `READ_FAILED` / `WRITE_FAILED` / `PRECHECK_FAILED` / `APPROVE_FAILED` / `REJECT_FAILED` / `CHALLENGE_FAILED` | 服务端失败（500） | 服务暂时不可用，请稍后重试（码：…） | `message` 前缀；🔴 **R2 起 message 只有稳定码，⛔ 不再拼接原异常摘要**（表名/列名/SQL 片段一律进服务端日志） |
| `ORDER_NOT_FOUND` | 链路查询的订单号不存在 | 这个订单号不存在 | `message` 前缀（timeline） |

## B. 动作层「未启用原因」（`GET /ops/actions`）

| 码 | 语义 | 建议界面措辞 | 落点 |
|---|---|---|---|
| `REFUND_CHANNEL_UNVERIFIED` | 退款通道未验（`alipay.refund.enabled=false`；动作已备守卫但通道没验过） | 通道未验，所以这单**没有发起退款** | **`data[].disabled_reason_code`**（`execute_approved_refund`） |
| `status` = `demo` / `needs_guard` / `needs_api` / `awaiting_user` / `l3_forbidden` / `candidate` / `readonly` | 其余动作的未启用档位（**通用机器码**） | 按档位念（例：`l3_forbidden` ⇒「这个动作永不自主执行」） | `data[].status` |

> `REFUND_CHANNEL_UNVERIFIED` 只挂在 **action = `execute_approved_refund`** 上（`enabled=false`、`status=demo`）；⛔ 用 `status=demo` 或中文 `status_reason` 代替它。

## C. 退款 / 退货 / 删除守卫（pms / oms 族）

| 码 | 语义 | 建议界面措辞 | 落点 |
|---|---|---|---|
| `PMS_PRODUCT_DELETE_PAID_ORDER` | 商品挂着已付款未完成订单，禁止删除 | 这些商品还有付款后的订单没走完，不能删 | `message` 前缀（`PmsProductServiceImpl.updateDeleteStatus`） |
| `PMS_SKU_NOT_IN_PRODUCT` | SKU 不属于该商品 | 这个 SKU 不属于该商品 | `message` 前缀（`PmsSkuStockServiceImpl`） |
| `PMS_SKU_DELETE_LOCKED` | SKU 有在途锁定库存，禁止删除 | 这个 SKU 还有在途订单占着库存，不能删 | `message` 前缀 |
| `PMS_SKU_DELETE_LEDGER_ANOMALY` | SKU 账面异常（负锁定等），本入口不删 | 这个 SKU 账面异常，已交只读对账，不再从这里删 | `message` 前缀 |
| `COMMENT_STATUS_NOT_CHANGED` | 评价显示状态未变（`updateShowStatus` 影响 0 行） | 这条评价不存在或状态没有变化，请刷新后重试 | **已实施**（2026-10-19 MO-M2c）：`AdminCommentController.updateStatus` 回 `int count`、0 行 ⇒ 真 **409**（`ResponseEntity`，本口在 `/comment/**` ⛔ 不在 OpsHttpStatusAdvice 范围）；判据 `AdminCommentStatusIT` 三发（合法改 200+count=1 / 不存在 id 409+零写 / 重复置同状态 409）+ 一刀变异。🔴 实现注记： Connector/J 缺省 found-rows 语义下"值没变"的 UPDATE 回 1 不回 0 ⇒ 守卫下推 WHERE（`PmsCommentStatusDao.updateShowStatusIfChanged`，`show_status IS NULL OR show_status <> 目标`），⛔ 不改驱动配置（`useAffectedRows` 一动全应用的 count>0 判据都翻面） |

> 退款/退货的**执行**拒绝统一走动作层（§B）与 `OPS_*` 族（§A）；`AlipayRefundChannel` / `LocalStubRefundChannel` 里的「通道未验」是**读数标注**（日志/验证结论），⛔ 不是拒绝码；前端要机器判定「通道未验」，读动作目录的 `disabled_reason_code`。

## D. 口径

1. **码一旦下发不改字**（新增可以，改名等于破坏前端分类）；人读中文可随时改。
2. **⛔ 一码两义**：例如 `OPS_RUN_NOT_CANCELLABLE`（已终态）不能拿来表示「并发冲突」（后者 = `OPS_RUN_CANCEL_CONFLICT`）。
3. 新增码要同时改：本文件 + `原接口契约 04` 相应小节 + `docs/api/ops-api.yaml`（`x-mallops` 注记）+ 发出它的那条判据。
4. **本清单只管 `/ops/**`（§A/§B）+ §C 那四枚守卫码**（2026-10-19 补）。`/comment/**`、`/menu/**` 等**旧链写口**现读是裸 `CommonResult.failed()`（`UmsMenuController:36/49/69/99`）⇒ **无码可归**，⛔ 把 `CODE: ` 前缀推广到旧链（那是另一件事，要按 §D-3 三处同步）；前端按码归类只覆盖 ops 面即可结案、⛔ 再猜。
5. 现库/现网「通道未验」的读数纪律（D104-3a）：读数一律标「通道未验」，⛔ 写成「退款成功已实测」。

## E. 数据形状：`null` 与 `[]` 不是一回事（2026-10-19 MO-F4bv 对账批·B-2 定档）

| 形状 | 语义 | 前端处理 | 后端背书（本仓现读） |
|---|---|---|---|
| 取体失败 / `data` 为 `null` | **没读到**（不是"没有数据"） | 挂常驻横幅，⛔ 当空列表 | 聚合失败走 `CommonResult.failed("DASHBOARD_AGGREGATION_FAILED: …")`（`OpsDashboardService:136-138`）；服务健康拿不到读数走**单格 UNKNOWN** 而非空清单（同文件 `:198-203`、`:217-219`） |
| 列表 / 候选下拉 `[]` | 服务端答"**确实没有**" | ⛔ 挂横幅，走表格自身空态 | 全仓现读**未发现**「异常被咽成空数组」的口（`success(Collections.emptyList())` / catch 内返回空集合 两搜皆 0 命中） |

> 🔴 若后续新增口出现「聚合失败被咽成 `[]`」⇒ 必须在此登记并翻转该口的判据（前端现在把 `[]` 当诚实读数）。

## F. 商家面拒绝码（B-MT1 已落地）

> 落点：商家面拦截器 / 平台登录拦截器直接写 **真 HTTP 状态码 + CommonResult JSON**（`code` 与 HTTP 同值）；
> 登录失败由 `POST /mall-merchant/merchant/login` 直接回 HTTP 401。与 §A 的 `/ops/**` 不同，这里先落 B-MT1 已实现的码，
> B-MT2~B-MT9 的码按批次逐条追加，⛔ 不先占空行。

| 码 | 语义 | 落点 |
|---|---|---|
| `MERCHANT_UNAUTHENTICATED` | 商家未登录、商家令牌缺失/失效或账号口令不对 | 401（`MerchantAuthInterceptor` / 登录接口） |
| `MERCHANT_DISABLED` | 商家未启用/被禁用，或商家账号被禁用 | 401（`MerchantAuthInterceptor` / 登录接口） |
| `MERCHANT_USERNAME_TAKEN` | 商家注册用户名已被占用（`ums_merchant_user.username` 全局唯一） | 409（`MerchantServiceImpl.register` / `MerchantHttpStatusAdvice`） |
| `MERCHANT_REALM_FORBIDDEN` | 跨面令牌：商家令牌访问平台接口，或平台令牌访问商家接口 | 403（`AdminAuthWebConfig` / `MerchantAuthInterceptor` / 网关 `SaTokenConfig`） |
| `MERCHANT_RESOURCE_NOT_FOUND` | 资源不存在或不属于当前商家（B-MT2 商品/SKU 等） | 404（`MerchantHttpStatusAdvice` 落 HTTP 404；商家面单条/批量统一） |
| `MERCHANT_FORBIDDEN` | 商家面越权操作（如试图修改商品归属商家） | 403（`MerchantProductServiceImpl` / `MerchantHttpStatusAdvice`） |
| `PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED` | 商品仍有有效购物车或在途订单，禁止更换商家 | 409（`PmsProductServiceImpl.update`；平台/商家面同守卫） |
| `ORDER_MERCHANT_CHANGED` | 结算时商品当前归属商家与购物车快照不一致（加购后换商家/脏数据/并发） | 409（`OmsPortalOrderServiceImpl.assertMerchantUnchanged`；门户面 body code，HTTP 仍 200；要求刷新购物车） |
| `SUB_ORDER_STATUS_CONFLICT` | 子单状态冲突（发货/重复发货时子单不是待发货等） | 409（`MerchantSubOrderServiceImpl.doShip`；商家面 HTTP 409，平台代发货 body code 409） |
| `RETURN_APPLY_STATUS_CONFLICT` | 售后单当前状态不允许该操作（如未拒绝就申诉、非拒绝/未申诉/已仲裁再仲裁） | 409（`OmsPortalOrderReturnApplyServiceImpl.appeal` / `OmsOrderReturnApplyServiceImpl.arbitrate`；商家面/门户面 body code 409） |
| `RETURN_APPLY_OVER_REFUND` | 累计退款额度超过明细行实付或子单商品实付，或退货数量超过购买数量 | 409（`RefundQuotaGuard`；售后创建与退款执行前双处校验，门户面 body code 409） |
| `RETURN_APPLY_DUPLICATE_REQUEST` | 同一退款请求号已用于内容不一致的售后申请 | 409（`OmsPortalOrderReturnApplyServiceImpl.create`；同内容幂等返回成功） |
| `RETURN_APPLY_ARBITRATION_EXPIRED` | 会员申诉或平台仲裁超过可配置时限（默认 48 小时，`mall.merchant.return-appeal-hours`） | 409（门户 `appeal` / 平台 `arbitrate`；body code 409） |
| `SETTLEMENT_CONFIG_INVALID` | 结算配置非法：费率越界、生效两费率之和大于 1、最低提现额为负或小数位超限（B-MT9-1） | 400（`MerchantSettlementConfigServiceImpl`；平台面 body code 400） |
| `SETTLEMENT_NOT_FOUND` | 平台面结算资源不存在（商家/提现/月结单/发票/结算记录；B-MT9-1 起） | 404（`MerchantSettlementConfigServiceImpl.requireMerchant` 等；平台面 body code 404） |
| `SETTLEMENT_CONFIG_NOT_INITIALIZED` | 全局结算费率尚未显式配置（configured=0）时触发结算扫描（B-MT9-2b） | 409（`MerchantSettlementSweepService` / 平台面 body code 409） |
| `SETTLEMENT_PARAM_INVALID` | 结算/月结单/发票参数缺失或非法（B-MT9-3/4） | 400（`SettlementErrorCode`；商家面 HTTP 400、平台面 body code 400） |
| `WITHDRAWAL_AMOUNT_INVALID` | 提现金额非法、低于最低额、超过可用余额或欠款不可提（B-MT9-3） | 400（`MerchantWithdrawalService`） |
| `WITHDRAWAL_STATUS_CONFLICT` | 提现当前状态不允许该操作（B-MT9-3） | 409（`MerchantWithdrawalService`） |
| `WITHDRAWAL_DUPLICATE_REQUEST` | 同一 request_no 用于内容不一致的提现申请（B-MT9-3） | 409（`MerchantWithdrawalService`） |
| `PAYOUT_CHANNEL_UNAVAILABLE` | 请求的打款通道未装配或不可用（B-MT9-3） | 400（`MerchantWithdrawalService`） |
| `PAYOUT_VOUCHER_REQUIRED` | 线下打款未登记凭证或流水号（B-MT9-3） | 400（`MerchantWithdrawalService`） |
| `STATEMENT_MONTH_INVALID` | 月结单月份格式非法（非 YYYY-MM；B-MT9-4） | 400（`MerchantStatementService` / `MerchantInvoiceService`） |
| `STATEMENT_MONTH_NOT_CLOSED` | 尝试生成未结束月份的月结单（B-MT9-4） | 409（`MerchantStatementService`） |
| `INVOICE_AMOUNT_ZERO` | 该月净佣金和服务费不大于 0，无票可开（B-MT9-4） | 400（`MerchantInvoiceService`） |
| `INVOICE_ALREADY_EXISTS` | 同商家同月已有待开票或已开票申请（B-MT9-4） | 409（`MerchantInvoiceService`） |
| `INVOICE_STATUS_CONFLICT` | 发票申请当前状态不允许该操作（B-MT9-4） | 409（`MerchantInvoiceService`） |
| `INVOICE_NO_GENERATE_FAILED` | 发票申请单号连续撞唯一键生成失败（B-MT9-4） | 409（`MerchantInvoiceService`） |
