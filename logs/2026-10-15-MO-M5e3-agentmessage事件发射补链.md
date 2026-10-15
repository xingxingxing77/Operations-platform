# 2026-10-15 · MO-M5e-3 — mall-ai 补 `agent.message` 事件发射（/messages 读时组装的源补齐）

> 时段：2026-10-15 21:1x ~ 21:2x（+08:00）。**MallOps 线（非主链批次）**，M5e 的收尾小件（M5e-2 已勘、登记为「/messages result/note 行的上游缺口」）。
> 会话 `qoder-ea2d5221`。动 mall-ai 两件；⛔ 零 Java、零主链、零 DDL。

## 一、现象

M5e-2 的 `/messages` 按契约「读时组装（源=事件表）」，但**上游只发 `agent.handoff` 事件**——状态里的交接消息（result/note/followup）只进 run 快照、不发事件 ⇒ 真 run 的 `/messages` 视图只有 dispatch 行。本批把发射补齐。

## 二、排查过程

1. **设计口径先行裁定（⛔ 防重复行）**：`dispatch` 类状态消息**不发射**——`agent.handoff` 事件已是它在 /messages 里的代表（summary=objective），双发会出两行近义条目；补判据把「无 kind=dispatch 的 agent.message」钉住。
2. **发射点 = `_msg` 的 6/7 处**（唯一不动的是 investigate 的派单行）：coordinate 的补查派单 note / 分派降级 note、investigate 的 result / 失败 note、analyze 的 followup 请求 / 超轮 note。落法 = 新帮手 `_msg_evt(events, run_id, from, to, task_id, kind, summary)`：先 `_emit(agent_message)` 再返回 `_msg` 原值（状态面零改动）。
3. **判据 +2 格**（挂在既有 `_Harness` 工装上）：① 配对格——状态 messages（kind ∈ {result,note,followup}）与 `agent.message` 事件**双向配平**（sorted 五元组逐字相等，⛔ 不是「至少覆盖」）+ 无 dispatch 双发 + 阳性下限 ≥2；② 降级格——越权 TaskPlan ⇒ 分派降级 note 与事件恰一条配对（from/to/taskId 逐字）。
4. **牙（K4 刀）**：摘掉 investigate 的 result 发射 ⇒ **恰红配对格 1 个**（降级格仍绿 = 互不掩盖）；按字节还原 sha256 `83191668…` 全等。

## 三、交付物

| 文件 | 改动 |
|---|---|
| `mall-ai/app/agents/ops_diagnosis.py` | +`_msg_evt` 帮手（≈10 行）+ 6 处 `_msg` → `_msg_evt`（派单行 255 保持不发，注释写明原因） |
| `mall-ai/tests/test_ops_diagnosis.py` | +2 格（文件 61+7 → **63+7**） |
| 本日志 + `logs/README.md` 索引行 | 收口件 |

## 四、一手读数

1. 文件档：**63 passed + 7 skipped / 0.66s**（真库 7 格缺 DSN 而 skip）；全量默认档：**951 passed + 16 skipped / 15.70s**（上档 949+16 ⇒ **+2 全属本批**）。
2. **真库档**（`mo-m5d2-db`）：**70 passed / 7.64s** —— 事件经 `ops_event_append` 真落库、M5d2 的「seq 连续 1..n」格照绿（新发射未破坏单写者序）。
3. **K4 刀**：摘 result 发射 ⇒ 恰红 1 格（`test_graph_agent_message_events_pair_with_state_messages`）；还原 sha256 `831916686e325ff4…` 全等 + 复跑 63+7 / 951+16 全绿。
4. 三枚 ops IT / 门禁未触（零 Java 改动）；`mo-m5d2-db` 留跑。

## 五、三分法

- ✅ **已实测**：文件档与全量默认档、真库档 70、K4 刀与还原对账（以上逐条带读数）。
- 🟠 **明记账**：① 事件里 `agent.message` 的 `ts` 由单写者盖（与状态快照的 ts 语义各归各，/messages 视图取事件 create_time——已在 M5e-2 实现）；② 其余消息类点（未来若加新 `_msg` 生成处）需同样走 `_msg_evt` —— 配对判据会兜底抓漏（新消息 kind ∈ {result,note,followup} 而没发事件 ⇒ 判据红）。
- ⚪ **非代码问题**：无。
