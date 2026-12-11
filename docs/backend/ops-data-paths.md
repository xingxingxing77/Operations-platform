# mall-ai 数据通路登记（A-P4）

> 规则一句话：**业务事实优先走 Java 内部只读接口；直连数据库只补 Java 没有接口的跨表对账。**
> 每张表、每条 SQL、每个工具都必须登记；新增未登记 → 审计测试红。
>
> 决策：[D116](../decisions.md)。判据代码：`mall-ai/tests/test_ops_data_paths.py`。
> 唯一登记处：`mall-ai/app/data_paths.py`（运行期与测试共用，不建第二份清单）。

## 1. 当前规模（2026-12-11 现读）

| 项 | 数量 | 说明 |
|---|---:|---|
| 检测规则 | 23 | 16 条直连 SQL、3 条走 Java HTTP、3 条读指标快照、1 条挂靠别的规则 |
| 工具 | 17 | 12 条 `db_readonly:*` 只读查询 + 5 个具名工具 |
| 业务表 | 10 | 规则 SQL 8 张 + 工具查询目录补充 2 张 |

`ops_` 开头的控制面账表（事件、证据、游标、补偿队列、心跳、观察快照、计划等）按前缀整体处理，
不逐张登记——它们是这套系统自己的运行账，不存在"为什么绕过 Java"的问题。

## 2. 业务表登记（`BUSINESS_TABLES`）

| 表 | 为什么必须直连数据库 |
|---|---|
| `oms_order` | 本地检测要按时间窗和状态组合批量找候选订单，Java 现成只读接口只按订单号查单点，没有窗口扫描能力 |
| `oms_order_item` | 下单幂等检测要订单表自连接并关联商品明细，属于 Java 没有等价接口的跨表对账 |
| `oms_order_operate_history` | 诊断时间线要按订单号读全部操作历史行，Java 侧没有该内部只读接口 |
| `oms_order_return_apply` | 退款与售后超期检测要按时间窗扫全部申请单，Java 只有单订单售后子集 |
| `pms_sku_stock` | 低库存检测要按配置阈值扫全部 SKU 并与在途订单对账，Java 库存异常口只返回负库存 |
| `sms_coupon_history` | 取消链未回退券要券历史与订单状态跨表对账，Java 没有等价联表判定接口 |
| `ums_member` | 积分与权益一致性要会员余额和积分流水跨表对账，Java 没有等价跨表接口 |
| `ums_integration_change_history` | 积分流水一致性要按会员与订单范围扫流水，Java 没有窗口扫描接口 |
| `pms_es_sync_fail_log` | ES 失败账要按 PENDING 批量扫描；Java 列表口已存在，本轮按裁决只登记不改执行路径 |
| `pms_comment_ai_fail_log` | 评论 AI 失败账要按 PENDING 批量扫描；Java 列表口已存在，本轮按裁决只登记不改执行路径 |

## 3. 工具来源分组（`TOOL_SOURCES`）

12 条 `db_readonly:*` 统一归 `db_readonly`（生产已接线）；下表是 5 个具名工具。

| 工具 | 设计来源 | 生产是否接线 | 说明 |
|---|---|---:|---|
| `active_pay_query` | `java_http` | ✅ | portal `/internal/ops/pay-query` |
| `trade_events` | `java_http` | ✅ | portal `/internal/ops/trade-events` |
| `order_timeline` | `java_http` | ❌ | 本地实现已存在，生产装配显式传 `None`；补接线只需传入现成实现 |
| `search_runbook` | `middleware` | ❌ | 生产只装配 A~E 五域；该工具挂的 analyst/planner 不装配 |
| `redis_stock_mismatch` | `middleware` | ❌ | 生产未注入 `redis_query`，运行期恒返回"未配置" |

「设计来源」是分组事实，「是否接线」是运行期事实；两者必须分开读，⛔ 不能把"已分组"当成"生产可用"。
工具信封统一带 `source_group` / `source_wired`，读面可以直接看到事实来源。

## 4. 写权限边界

产品写路径（`app/` 下）的目标表必须全部以 `ops_` 开头；业务表写只允许出现在登记过的豁免里：

| 豁免路径 | 理由 |
|---|---|
| `jobs/ops_live16.py` | 活体 16 案工装直接造数和清理订单、订单商品、库存三张业务表，走容器内 MySQL 命令行 |
| `jobs/corpus_gen.py` | 只把 INSERT 语句写成 `.sql` 语料文件，不连库也不执行 |
| `tests/` | 真库档测试要造订单、售后单等业务数据，属于夹具而非产品写路径 |

审计会同时反查两件事：豁免路径真实存在（防僵尸豁免）、该路径里确实有业务表写语句（不给不写业务表的文件发豁免）。

## 5. 新增东西时怎么做

- **新增一条 SQL 规则**：在 `ops_rules.Rule` 上写 `data_path_reason`（为什么要直连数据库）。
  理由必须非空、去掉首尾空格后不少于 10 个字符、不能是 `TBD` / `待补` / `暂无` / `待定` / `无` 这类占位词。
- **新增一张业务表**：同时把它加进 `data_paths.BUSINESS_TABLES` 并写理由；少登记红，多登记也红。
- **新增一个工具**：在 `data_paths.TOOL_SOURCES` 登记来源分组（`db_readonly` / `java_http` / `middleware`）
  和 `wired`；`db_readonly:*` 按前缀自动归组，不用逐条写。
- **新增业务表写入**：先问是不是产品写路径；是就停（业务表零写）。确实只是夹具/工装，
  再加进 `WRITE_EXEMPTIONS` 并写不少于 10 个字符的理由。

## 6. 本轮没做的事（别误读成已完成）

- `pms_es_sync_fail_log`、`pms_comment_ai_fail_log` 虽然已有 Java 列表口，**本轮没有切换**执行路径，
  规则和工具仍走数据库；迁移要单独成批，带判据。
- `order_timeline`、`search_runbook`、`redis_stock_mismatch` 生产未接线，**本轮没有补接线**；
  登记为 `wired=false`，只让读面能看见这个事实。
- `/ops/actions` 没有加来源字段：它是动作目录，不是事实来源；按裁决记到 A-P7 再定。

## 7. 判据与证据

- 审计测试：`mall-ai/tests/test_ops_data_paths.py`（7 条）。
- 全量读数：`mall-ai` pytest **1358 passed + 33 skipped / 85.55 s**（2026-12-11，`.qoder-tmp/ap4/pytest-full.log`）。
- 变异：未登记表 / 删掉理由 / 在 `app/` 写业务表，三发均红，逐字恢复后复绿（`.qoder-tmp/ap4/L3-*.log`）。
- Java 零改动，门禁 848 照引。
