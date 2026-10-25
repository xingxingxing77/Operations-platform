# M11 施工卡 — 业务 API 补齐专项（🟠 开工需用户点头，决策 8.46）

> 前置阅读：[08-业务域与动作矩阵](../08-业务域与动作矩阵.md)（判定列就是本卡的工单）＋ [00 决策 8.46](../00-施工总纲.md)。
> 一句话：全域覆盖现在卡在**一半动作没有安全写口**。本卡在**既有业务服务内**把六处补齐（守卫 + 幂等 + 事务三件套），补完才能进 T2。
> ✅ 🔴 **十五轮已拍（决策 8.46）：允许按接口、按业务动作逐条补充安全写能力** —— 但（a）**逐条单独授权、单独提交、单独评审**（⛔ 一次放开一批）；（b）⛔ 不开放两个 ops 账号对 `oms_*`/`pms_*`/`ums_*` 的写权限（补出来的口归业务服务自己用，平台经受控 API 调用）；（c）每条补完都要重跑权限负向 + 事务边界 + 该域安全验收（8.13 十条）后才能翻 `enabled=true`。**本卡可领卡**。

## 前置状态
- 用户明确点头（8.46）＋ 逐条排好顺序；M10 已把注册表立起来（补完的口按 `enabled=true` 逐个翻档）。
- 🔴 每补一口都要重跑 M1 的授权后置校验与逐过程事务边界那条（8.13 第十条的覆盖面按域逐个算）。

## 工单（六处，逐条都有现仓证据与"要补哪一半"）

| # | 补什么 | 现状证据（一手） | 缺的那一半 | 启用后的动作 |
|---|---|---|---|---|
| 11-1 | **退款结果查询**（通道权威读数） | `mall-portal/.../payment/AlipayRefundChannel.java:140-144` 查询**恒返回 null**（占位实现） | 无读数 ⇒ `reconcile_refund_status` 只能永远 unknown | `reconcile_refund_status`（L2） |
| 11-2 | **退货处理加状态守卫 + 事务** | `mall-admin/.../impl/OmsOrderReturnApplyServiceImpl.java:48-86`：🔴 **无 `@Transactional`**、`updateByPrimaryKeySelective` 盲写、`else` 直接 `return 0`（只认 `status=1`） | 条件更新（`WHERE status=0`）+ 事务 + 幂等键 | `handle_return_apply`（L2） |
| 11-3 | **收货改 CAS** | `mall-portal/.../impl/OmsPortalOrderServiceImpl.java:596-616`：读 `status==2` 校验后 **`:615` 全行 `updateByPrimaryKey` 无条件覆盖** | 条件更新（`WHERE status=2`），重复调用 0 行不重写 `receive_time` | `reconcile_receive_status`（L2） |
| 11-4 | **后台软删补状态门** | `mall-admin/.../impl/OmsOrderServiceImpl.java:150-158`：只带 `delete_status=0`，🔴 **任意状态（含已付款）都能被软删** | `AND status IN (3,4)`（与会员侧 `:757-763` 同口径） | `restore_order_visibility`（L2） |
| 11-5 | **超时关单的受控触发口** | 逻辑现成 `cancelTimeOutOrder:415-442`（逐单 `REQUIRES_NEW` + CAS），但入口只有 dev 门控 `OmsPortalOrderDevOpsController.java:26,40-46` | 一个 `/internal/ops/**` 受控口（`X-Mall-Internal-Token`，照 `InternalAuthInterceptor.java:39` 前缀门） | `run_timeout_cancel_sweep`（L1） |
| 11-6 | **库存偏差修复口**（可选，须先解决证据冲突） | 只读对账 `StockReconcileController#anomalies:43` + `PmsSkuStockDao.xml:50-66`；🔴 **无写口**，且 AGENTS.md §2 明禁清洗 sku 98=-24/102=-8 | 写口 + **硬跳过证据行** + 前后对账读数 | `reconcile_stock_lock_ledger`（L2，🟠 需用户单独授权 8.51） |

⛔ 明确不在本卡：**退款回补库存**（08 D-2——全仓无此业务规则，属产品决策 8.51，⛔ 由 ops"顺手补上"）；**订单/售后通知**（08 E-3/A-6：短信只接验证码 `AliyunSmsChannel.java:49`，要先定通知模板与合规口径）；**改分**（08 D-5：`ums_member_point_detail` 不存在、历史表零写入者 ⇒ ⛔ 无明细账的自动改分永久 L3）。

## 文件白名单
仅点名到的既有实现类 + 各自 `*IT` / `*.spec`；🔴 **每个工单单独一次提交、单独一条判据**，⛔ 一次 PR 改六处（改完红一片时无法归因，本仓已有先例）。

## 步骤（每条工单固定四拍）
1. **判据先行**：为该条写负向 IT（并发/重复调用/越状态），跑出红。
2. 落码：只加"缺的那一半"，⛔ 顺手重构；SQL 形态照现仓既有守卫（`PortalPaymentDao.xml:14-22` 是模板：条件更新 + `delete_status=0`）。
3. **变异证明**：把新加的守卫摘掉 ⇒ 该条判据必红 ⇒ 还原。
4. 同批把注册表该动作翻 `enabled=true`（M10）+ 跑该域安全验收 + 收口。

## 判据
- 每条工单：正向（该改的改了）+ 反向（不该改的状态被拒 0 行）+ 幂等（重复调用 0 行且账面不变）+ 变异（摘守卫必红）；
- 🔴 **跨工单不串味**：补 11-2/11-3 后，A-1 示范链路的既有 IT（`PaymentCallbackIT` 等）与门禁基线 ⛔ 回退；
- 🔴 **⛔ 用 ops 账号直写业务表**：授权读数复核 `ops_writer`/`ops_writer_admin` 对 `oms_*`/`pms_*`/`ums_*` 仍只有 `SELECT`（04 §F-44）；
- 11-6 若开工：证据行保护判据必须配**正向对照**（其它异常行确实被处理），⛔ 只断"98/102 没动"。

## 决策点
- 【已拍·十五轮】① 本卡**开工**（8.46 逐条授权）；② 顺序照推荐 **11-1→11-2→11-5→11-3→11-4→11-6**（前两条解锁退款域、第三条零风险）；③ 11-6 **仍单列**（8.51 已把 `lock_stock` 脏值处置与"其他异常行能否修复"拆开：证据行硬跳过不变，其他行仍须另行授权 + 先固化证据）。

## ⛔ 本卡禁做
- ⛔ 未经点头动工；⛔ 一次改多条；⛔ 新增微服务进程；⛔ 为 MallOps 开业务表写权限；⛔ 清洗 sku 98/102；⛔ 打开 `alipay.refund.enabled`；⛔ 顺手重构无关主干。

## 回滚
每条工单独立提交 ⇒ 回滚 = `git revert` 单条（⛔ 批量回退）；补出来的接口若未注册启用，保留代码但不进注册表即可（`enabled=false`）。

## 收口核对单
- [ ] 六条（或用户勾选的子集）各有四拍读数；[ ] 注册表档位同步；[ ] 门禁/IT 基线不回退且写清为什么涨；[ ] `docs/` 行为面同步；[ ] 队列 `MO-M11-<工单号>` 注记。
