# MallOps 拒绝码清单（MO-D104-WO-9 / 前端工单 ⑨）

> **这份件解决什么**：前端把「服务端拒绝」落成页面常驻读数时，**只能按机器码归类**（⛔ 匹配中文 message：会改字、会被折叠、会被 i18n）。
> 本件 = ops 面 + 退款/退货/删除守卫的**稳定码清单**（码 + 语义 + 建议界面措辞 + 落点）。⛔ 复用已表示别的含义的码。
>
> **码在哪一层**（按接口而定，前端按此取，⛔ 猜）：
> 1. **`CommonResult.message` 的前缀** = `CODE: 人读中文`（多数 ops 拒绝；HTTP 状态码 = body `code`，见 WO-4）；
> 2. **`data.result_code`** = 执行/预检的结果码（`OPS_EXECUTION_ACCEPTED` / `RECONCILED` / `ALREADY_PAID_OTHER` / `NOT_EFFECTIVE` / `INCONCLUSIVE`）；
> 3. **`data[].disabled_reason_code`** = 动作目录里「为什么没启用」的专属码（本批新增，见 §B）；
> 4. **`status`** = 动作档位（`candidate/demo/needs_guard/needs_api/readonly/awaiting_user/l3_forbidden`）——
>    没有专属禁用码的动作，**`status` 就是机器码**（前端⛔ 去匹配 `status_reason` 的中文）。
>
> **落点**：本文件（清单真源）＋ `Plan1/04`（接口语义）＋ `docs/api/ops-api.yaml`（机器投影）。三者冲突时以本文件与代码现证为准并回改另两件。

## A. ops 面（mall-admin `/ops/**`）

| 码 | 语义 | 建议界面措辞 | 落点 |
|---|---|---|---|
| `OPS_PERMISSION_DENIED` | 账号缺营销/AI 权限（`AiOperationsPermission`） | 当前账号没有营销权限，不能使用 AI 营销能力 | `message` 前缀（`AiOperationsPermission.denyMessage`） |
| `OPS_LOGIN_REQUIRED` | 取不到后台会话（正常被登录守卫先拦，兜底） | 登录已失效，请重新登录 | `message` 前缀 |
| `OPS_REJECT_REASON_REQUIRED` | 驳回理由为空 | 驳回必须填写理由 | `message` 前缀（reject 口） |
| `INCIDENT_TITLE_REQUIRED` | 人工报障 title 空 | 报障标题不能为空 | `message` 前缀（report 口） |
| `INCIDENT_ORDER_SN_UNRESOLVED` | `order_sn` 解析不到订单 | 这个订单号查不到订单，事件没有创建 | `message` 前缀（report 口） |
| `INCIDENT_NOTE_REQUIRED` | 备注正文空 | 备注不能为空 | `message` 前缀（notes 口） |
| `INCIDENT_REASON_REQUIRED` | 关单理由空 | 关闭事件必须填写理由 | `message` 前缀（close 口） |
| `INCIDENT_NOT_FOUND` | 事件号不存在 | 这个事件不存在（可能已被清理） | `message` 前缀（incident 全族） |
| `INCIDENT_NOT_CLOSABLE` | 当前态不可关（只许 RESOLVED/FALSE_POSITIVE） | 只有「已解决 / 误报」的事件才能关闭（当前状态：…） | `message` 前缀（close 口） |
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
| `OPS_APPROVAL_CHALLENGE_MISSING` / `_INVALID` / `_EXPIRED` / `_SUBJECT_MISMATCH` | 二次确认令牌缺失/非法/过期/跨主体 | 二次确认已失效，请重新获取确认码 | `message` 前缀（approve） |
| `OPS_DIGEST_UNCOMPUTABLE` / `OPS_DIGEST_MISMATCH` / `OPS_DIGEST_RECOMPUTE_FAILED` | 命令摘要不可重算/不匹配 | 计划内容与批准时不一致，不能执行 | `message`/`result_code` |
| `OPS_ACTION_NOT_EXECUTABLE` / `OPS_ACTION_NO_EXECUTOR` / `OPS_RISK_FORBIDDEN` / `OPS_RISK_FORBIDDEN_L3` | 动作档位/风险级禁止执行 | 这个动作当前不允许执行（看动作目录的档位原因） | `message`/`result_code` |
| `OPS_EXECUTION_CONFLICT` / `OPS_RECOVERY_NOT_CLAIMED` / `OPS_TX_FAILED` / `OPS_GATEWAY_ERROR` | 并发/恢复/事务/网关失败 | 执行暂时没成功，请按执行记录重试或转人工 | `message`/`result_code` |
| `READ_FAILED` / `WRITE_FAILED` / `PRECHECK_FAILED` / `APPROVE_FAILED` / `REJECT_FAILED` / `CHALLENGE_FAILED` | 服务端失败（500；含原异常摘要） | 服务暂时不可用，请稍后重试（码：…） | `message` 前缀 |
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

> 退款/退货的**执行**拒绝统一走动作层（§B）与 `OPS_*` 族（§A）；`AlipayRefundChannel` / `LocalStubRefundChannel` 里的「通道未验」是**读数标注**（日志/验证结论），⛔ 不是拒绝码；前端要机器判定「通道未验」，读动作目录的 `disabled_reason_code`。

## D. 口径

1. **码一旦下发不改字**（新增可以，改名等于破坏前端分类）；人读中文可随时改。
2. **⛔ 一码两义**：例如 `OPS_RUN_NOT_CANCELLABLE`（已终态）不能拿来表示「并发冲突」（后者 = `OPS_RUN_CANCEL_CONFLICT`）。
3. 新增码要同时改：本文件 + `Plan1/04` 相应小节 + `docs/api/ops-api.yaml`（`x-mallops` 注记）+ 发出它的那条判据。
4. 现库/现网「通道未验」的读数纪律（D104-3a）：读数一律标「通道未验」，⛔ 写成「退款成功已实测」。
