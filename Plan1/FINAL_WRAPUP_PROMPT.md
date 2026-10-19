# Plan1/FINAL_WRAPUP_PROMPT.md — 项目最后收尾交接件

> **立件时刻**：2026-10-19 夜（MO-A4 模板批落地后）｜**立件人**：本会话
> **给谁**：① 用户本人（决定「封版还是收完」）；② 下一个接手会话（直接复制 §7 的提示词开跑）
> **本件的地位**：**交接件，不是读数副本**。一手读数在 `Plan1/AUTOPILOT_STATE.md` §3 顶部各节与各 commit message；本件只给**现场、边界、模板、可直接粘贴的提示词**。
> **配套件**：`Plan1/AUTOPILOT_STATE.md`（状态真源）· `Plan1/AUTOPILOT.md`（怎么跑）· `document/ops/actions.yaml`（19 条动作真源）· `Plan1/NEXT_SESSION_PROMPT.md`（2026-10-18 旧交接件，**已被本件取代**，留档不删）

---

## 0. 先要你拍的一件事：封版 vs 收完

| 方案 | 做什么 | 代价 | 适用 |
|---|---|---|---|
| **甲 · 现在就封版**（推荐若你不再投入） | 只做 §2 推送 + §3-B 的环境缺陷登记 + 本件留档；余三枚**立卡不动** | 19 条动作里 4 条仍是 `enabled=false`，运维侧拿不到它们 | 项目到此为止，后续不再迭代 |
| **乙 · 收完余三枚再封版** | 按 §4 模板逐枚成批（`restore_order_visibility` / `reconcile_refund_status` / `handle_return_apply`），同形两枚（`reconcile_coupon_quota` / `reconcile_order_stock_delta` 的 HTTP 档）可选 | 每枚 ≈ A-4 的量（13 文件 / 半天），五枚合计 3~5 批 | 这条线要做到「动作注册表可用」 |

**两方案的共同前提**：⛔ 都不新增需求、⛔ 不碰前端仓 `mall-admin-web`、⛔ 不翻 L3 禁动作。
选甲 ⇒ 复制 §7.1（主提示词，改 `MODE=封版`）;选乙 ⇒ 复制 §7.1 + §7.2（逐枚）。

---

## 1. 现场读数（2026-10-19 收工时一手；复跑前照 §6 重核，⛔ 不照引）

| 项 | 现值 | 取证 |
|---|---|---|
| Java 门禁 `mvn -o test` | **655 / BUILD SUCCESS**（`baseline_gate` 键仍写 598，已过期，⛔ 未擅改主链数字） | MO-A4 收口跑 |
| `ActionRegistryIT` | **17/17** | 随 A-4 翻面同步三格（计数 11→12 / 9→8、11-3 冻结格翻面、`needs_api` 档无住户改判） |
| `OrderReceiveStatusRepairIT` | **4/4**（三发制 + 两刀变异） | MO-A4 |
| `OrderStockDeltaRepairIT` | **5/5**（三发制 + 两刀变异） | MO-M11-6c |
| `ApiDocCoverageIT` | **2/2 / 56.8 s**（批350 装载证明，🟡 翻 ✅） | MO-M11-6c |
| mall-ai `pytest -q` | **1103 passed / 31 skipped** | MO-PD3b |
| 端到端 | **RESOLVED 已达成**（真 HTTP + 真 LLM，诊断 0.0241 元，plan 29→7 / incident 46→4 / 订单 9000011 真实落库） | `.qoder-tmp/pd3-e2e/e2e-resolved.txt` |
| JVM / 容器 / 锁 | java.exe **0** / `docker ps` **0** / `plan/.automation.lock` **空闲** | 本会话 2026-10-2x 现跑 |
| 🔴 红线两行（`pms_sku_stock`） | **98 = -24/85**、**102 = -8/99** 逐字节在位 | `AGENTS.md` §2 证据行红线 |
| 注入台账 | 回种子 **10** | MO-PD3b 清场 |
| git | `dev` **ahead 24**（`79b16737` 为 HEAD），⛔ 零 push；tracked 改动 3 处 = 本件注记 + 用户持有的 compose + **一枚未提交的产品码（网关 SSE 超时 60s→150s，见 §2.1）** | `git status` / `git branch -vv` |

---

## 2. 未推送的 24 个提交（等你推；推送命令在下）

```bash
cd /e/java-agent/mall-dev
git log --oneline origin/dev..HEAD      # 期望 24 行，与下表逐条一致
git status --porcelain | grep -v '^??'  # 期望只剩用户持有的 compose 那一行
git push origin dev                     # ⛔ 未经你点头不执行
```

| # | 提交 | 内容 |
|---|---|---|
| 1 | `e15ddf7a` | M12wf 工作流两表落库（8.48 拍 b） |
| 2 | `ca6f240d` | M12wf 纸面稿与占位卡 |
| 3 | `b5cdcf00` | M12wf-2 两表授权面（D92 第十二/十三轮） |
| 4 | `daf0d7e6` | M12wf-3 状态机纯逻辑层（17 格） |
| 5 | `7458b2b9` | M12wf-4 工作流落库层（列白名单硬闸 + 租约/fence） |
| 6 | `b96558d3` | M12wf-5 编排循环 tick |
| 7 | `794f6672` | M12wf-6 CLI 作业 jobs/ops_workflow |
| 8 | `0a40394e` | M12wf-4b 步表授权补列（9 列现读一致） |
| 9 | `f9018de1` | 下一棒任务说明（开工提示词） |
| 10 | `d1ad67ff` | M12wf-7 工作流 HTTP 三口闭环（21 格 + 四刀变异） |
| 11 | `b48e0ab0` | M2b 评测事实源扩 B/C/D/E 十四行标注 |
| 12 | `6576a7e9` | M2c 契约两笔实施（评价状态口 409 + WRITE_FAILED 族名让位） |
| 13 | `156d26d9` | M12wf-8 工作流恢复扫描守护（tick-all 接心跳） |
| 14 | `cbe85dc2` | 授权脚本补三条运行面 SELECT |
| 15 | `128f096c` | **拍板件①** M2d 检测欠账 C-2/D-3/D-5 清零 |
| 16 | `ab776912` | **拍板件②** M12wf-9 admin 工作流代理口 |
| 17 | `b0b35b1d` | docs：同步 ProductDetail.vue 行号引用 |
| 18 | `013952d4` | **拍板件③** MO-PD3 提示词迭代（7f-G(乙) + Q12(a)） |
| 19 | `7d9021b3` | 11-6 逐单库存偏差修复口写半 |
| 20 | `64193bbf` | 账本：11-6 / 批350 装载证明 / RL3 勾账 |
| 21 | `f211506b` | MO-PD3b 端到端 RESOLVED + 提示词二次迭代 |
| 22 | `1b0bb808` | 账本：剩余三点收口 |
| 23 | `641a8d7b` | **MO-A4** 四动作验收批首枚（模板批） |
| 24 | `79b16737` | 账本：MO-A4 |

### 2.1 ⚠️ 工作树里还有一枚**未提交的产品码改动**（收尾前必须处置）

`mall-gateway/src/main/resources/application.yml`（`+7/−2`，tracked 已改未提交）：

- 路由 `mall-ai`（SSE `GET /mall-ai/ops/diagnosis/{runId}/events`）的 `metadata.response-timeout` **60000 → 150000**。
- 依据（写在文件注释里）：真跑一条诊断 run（`jobs.ops_diagnose --run-id 46`）实测**全程 118 s**（9 次模型往返 74 s）⇒ 60 s 会被网关掐断，前端只能退回 2 s 轮询兜底，「实时」名存实亡；抬到 150000 = 118 s + 约 30 s 余量，**只挂在这一条路由上**。
- ⚠️ 注释里自己写的规矩：再动这个数**先重跑一轮真 run 拿新的全程耗时**，⛔ 按感觉加。
- **处置二选一**（我没替你提交）：① 单独成一枚提交（`git add mall-gateway/src/main/resources/application.yml`）；② 还原（`git checkout -- …`）。⛔ 不混进账本提交里。

⛔ **不代交的**：用户持有的 `document/docker/docker-compose-commerce-mind.yml`；`docs/decisions.md` 等共享台账若挂着别人 hunk（交前 `git diff` 逐个看）。

---

## 3. 收尾剩余工作（三档分色）

### A 档 · 必做（无授权障碍，可直接领）

| 批号（建议） | action_id | domain | 现成 impl_ref | 缺什么（照 §4 模板补） |
|---|---|---|---|---|
| **MO-A5** | `restore_order_visibility` | A | `OmsOrderServiceImpl.java:156-160`（11-4 已付款整批拒门 + CAS） | portal 受控执行口 + admin 执行器/验证器 + IT 三发制 + live HTTP 档 + 审批链 ⇒ 翻 `enabled` |
| **MO-A6** | `reconcile_refund_status` | B | `AlipayRefundChannel.java:151-176`（11-1 真查询） | 同上；🔴 通道无凭据 ⇒ HTTP 档走 **local 桩**，并在 `status_reason` 写清「真通道未验」 |
| **MO-A7** | `handle_return_apply` | D | `OmsOrderReturnApplyServiceImpl.java:49-103`（11-2 事务 + 分目标态状态门） | 同上；params 三键（`apply_id`/`return_amount`/`company_address_id`）⇒ 网关体里 ⛔ 只转发这三键 |
| MO-A8（同形·可选） | `reconcile_coupon_quota` | D | `InternalOpsReconcileController.java:225,243` 写口已建成 | 只缺 HTTP 档 + 审批链 |
| MO-A9（同形·可选） | `reconcile_order_stock_delta` | — | `OpsReconcileService#repairOrderStockDelta` 已落（11-6） | 只缺 HTTP 运行时档 + 审批链 ⇒ 补完即可翻 `enabled` |

### B 档 · 待你处置（⛔ agent 不自决）

1. **推送 24 枚**（§2）。
2. 🟠 **环境缺陷：admin / portal 两份 Nacos 密文解不出同一个内部令牌**（跨服务单令牌设计，两侧 `MALL_AI_INTERNAL_TOKEN` ENC 明文不一致）。本线以「portal 运行时参数对齐 admin 侧值」绕行；正解归你/运维（统一 dataId 或改双令牌）。
3. 🟠 **b236 `ai-env.sh` 里的 `MALL_AI_INTERNAL_TOKEN` 已过期**（Nacos ENC 轮换 66→48 字符）。真机档令牌一律 jasypt 现取。
4. 🟠 **8.51 定界外的业务规则**：真实库存「补扣减」（`stock>=n` 形状）未含，属业务规则面，需另行授权。
5. 🟡 **各动作首个真实事件的审批链读数**：审批/执行机器已由 MO-PD3b 全链现证（动作无关），但每枚动作自己的那条端到端要随首个真实事件补 —— 事件自然发生或你造单后才拿得到，⛔ 不许为凑读数造假单后不清理。

### C 档 · 不做（黄线 / 他仓 / 已拍）

- **M4 前端**：另一仓 `mall-admin-web`，本线 ⛔ 写前端。
- **M8**：「阶段 4 出口经用户认可后」方可开工，未获认可。
- **M12 工作流**：8.48 已拍「暂不实现」（交班四件已交齐的是 M12wf 子线，不等于翻案）。
- **L3 禁动作**（永不自主执行 / 永久只读）：`execute_approved_refund`、`close_refund_request`、`reconcile_member_integration`、`flag_refund_amount_mismatch`。
- 真实库存净化：现库 `pms_sku_stock` 110/229 两行回写属**运行期 ops 动作**，开发批 ⛔ 不执行。

---

## 4. A-4 模板（余枚逐字照抄的 8 步）

> 模板出处：`641a8d7b`（`reconcile_receive_status` 整枚走通并翻 `enabled=true`）。

1. **读注册表条目**：把 `action_id` 的 `lock_rule` / `preconditions` / `idempotency_scope` / `verifier` **逐字**当成实现规格（A-4 的 CAS 谓词就是 `lock_rule` 的原句）。⛔ 不许自己发明状态机。
2. **portal 执行件**：Service 方法（事务内现算 + CAS 全有或全无 + 幂等短路 + 状态机外档 409）+ DAO/Mapper（既有 DAO 优先复用）+ `InternalOpsReconcileController` 的新 POST 口。
   🔴 **坑**：新内部口先拼「类级 `@RequestMapping` + 方法级」全路径再去探活 —— A-4 首版写成 `/internal/ops/receive-status`（漏 `/reconcile`）被 live 探针 404 白标签当场抓出。
3. **admin 三件套**：`PortalOpsClient` 新方法 + `OpsRepairGateway` 执行器（体里 ⛔ 只有动作自己的 params）+ `OpsRepairVerifier` 判定集（`Readings#xxx` **独立重算**，⛔ 不复用 portal DAO）。测试桩同步：`OpsRepairGatewayIT.StubPortal`、`OpsRepairVerifierTest.Fake`。
4. **IT 三发制**：首红（编译级 = `git stash` 实现后 `test-compile` 红）→ 首绿 → **变异两刀各恰红**（刀要「行为可分」——11-6 那次「摘已一致跳过短路」不可分，改成「写半永假」才咬住）→ sha256 按字节还原 → 复跑终态。
   🔴 **坑（IT 自伤两笔）**：种子数据要与被测口径自洽（Σ在途 2 就别种 7）；`receive_time` 断言别按 `java.sql.Timestamp` 强转 —— 驱动器实回 `LocalDateTime`。
5. **live HTTP 档**（真机，收工停净）：匿名 **401** / 错令牌 **401** / 门控未开 **404** / 正案 **200 修复** / 重放 **200 幂等** / 状态机外 **409** / 目标不存在 **404**。A-4 实测五形状齐全。
6. **审批链端到端**：报障 → 诊断 → plan → precheck → approval-challenge → **APPROVE（admin/macro123）** → **EXECUTE（test/123456，⛔ 同人）**，execute 必带 `If-Match: <plan.version>` → verify → RESOLVED。
7. **注册表翻面**：`enabled=false→true`，同时翻新 `impl_ref` / `lock_rule` / `status_reason`（写清「三发制 + 变异 + live HTTP 档 + 审批链」= D104-1 先例的翻档前置）。⛔ 缺 HTTP 档或审批链而翻档 = **假绿**。
8. **同步 + 门禁**：`ActionRegistryIT` 计数随翻面同步（启用 +1 / 未启用 −1 / 冻结格翻面 / `needs_api` 档无住户改判）；`mvn -o test` **≥655**；mall-ai `pytest -q` **≥1103/31**；`docs/api/` 同步新口。

---

## 5. 环境口径（真机档照抄，每一条都是踩出来的）

```bash
# 起 admin（两条缺一即 404 / fail-loud）
java -jar mall-admin.jar --mall.ops.enabled=true --mall.ops.repair.precheck-secret=<一次性串>
# 起 portal（三条都要；末条缺了演示单会被超时扫描关成 status=4）
java -jar mall-portal.jar --mall.ops.enabled=true \
     --mall.ops.pay-query.channel=local --mall.order.timeout-cancel.enabled=false
```

- 🔴 **先 `env -u SERVER__PORT`**：WorkBuddy 注入的 `SERVER__PORT` 会让 JVM 起在 58689。
- 🔴 **令牌现取**：`MALL_AI_INTERNAL_TOKEN` 走 jasypt 解密 Nacos 现取（b236 `ai-env.sh` 那份已过期）。
- 🔴 **双账号**：审批 = `admin/macro123`，执行 = `test/123456`（`OPS_EXECUTOR_IS_APPROVER` 会拒同人）。
- 🔴 **鉴权头**：`Authorization: Bearer <token>`（漏了 = `OPS_LOGIN_REQUIRED`）。
- 🟠 **容器**：`cm-mysql` / `cm-nacos` 是用户起的，⛔ 代停；用完只停自己起的 JVM。
- 🔴 **本机工装铁律**：bash heredoc 写含中文的 UTF-8 文件**会写坏**（NEL 字节 + 行序错乱，本日连犯两次）⇒ 一律用 Edit/Write 工具；真用 heredoc 前先验证，坏了从 HEAD 还原并用 `comm` 行集对账证无第三方 hunk 丢失。

---

## 6. 收口硬条款（每批收工前逐条打勾）

- [ ] 自己起的 JVM **全停**（`tasklist //FI "IMAGENAME eq java.exe"` ⇒ 0）
- [ ] 演示数据全清（incident / run / plan / execution / 审计 / 专用单 / 专用 SKU / 台账行）
- [ ] 注入台账回种子 **10**
- [ ] 🔴 红线两行**逐字节在位**：`SELECT id,stock,lock_stock FROM pms_sku_stock WHERE id IN (98,102)` ⇒ **98=-24/85**、**102=-8/99**
- [ ] 门禁不回退：`mvn -o test` **≥655**；mall-ai **≥1103/31**
- [ ] 零 DDL / 零现库写（要写现库 ⇒ 先跑 `document/sh/local-backup.sh`，走 D92 四步）
- [ ] `document/ops/actions.yaml` 与 `ActionRegistryIT` 同步翻面
- [ ] ⛔ 零 push（等你推）；⛔ 不代交别人的 hunk

---

## 7. 可直接粘贴的提示词

### 7.1 主提示词（收尾总令）

```text
你在 /e/java-agent/mall-dev（MallOps 后端线）接着做最后收尾。先读四件真源：
Plan1/FINAL_WRAPUP_PROMPT.md（本交接件）、Plan1/AUTOPILOT_STATE.md（状态）、
Plan1/AUTOPILOT.md（怎么跑）、document/ops/actions.yaml（19 条动作）。
AGENTS.md 最优先；有冲突以 AGENTS.md 为准。

MODE=__（封版 / 收完）

若 MODE=封版：
  1) 只做交接件 §2 的推送准备（git log --oneline origin/dev..HEAD 核对 24 行、git status 核对
     只剩用户持有的 compose），把推送命令报给我，⛔ 不许自己 push；
  2) 把 §3-B 的环境缺陷逐条登记进 AUTOPILOT_STATE.md §7；
  3) 收工自检走 §6 八条，逐条给一手读数。

若 MODE=收完：
  按 §4 的 A-4 模板，逐枚独立成批做 MO-A5 / MO-A6 / MO-A7（可选 MO-A8 / MO-A9），
  每枚一提交 + 一账本节；每枚开工前先把该动作的注册表条目原文念一遍，收工前走 §6 八条。

全程硬约束：
· 三发制（判据先行 → 首红 → 首绿 → 变异恰红 → sha256 按字节还原 → 复跑终态），⛔ 无判据不写码；
· 翻 enabled 的前置 = 三发制 + 变异 + live HTTP 运行时档 + 审批链端到端，缺任一项即假绿，不许翻；
· 门禁 ≥655、mall-ai ≥1103/31，不回退；零 DDL、零现库写；
· 红线 pms_sku_stock 98=-24/85、102=-8/99 逐字节不动；
· 本机 ⛔ 用 bash heredoc 写含中文的文件（会写坏），一律用 Edit/Write 工具；
· 起 JVM 前先 env -u SERVER__PORT；令牌走 jasypt 解密 Nacos 现取；审批/执行双账号不同人；
· ⛔ 零 push，⛔ 不代交别人的 hunk，⛔ 不扩自己的授权（AGENTS.md §2）。
```

### 7.2 单枚工单提示词（把 `{ACTION}` / `{批号}` 替换；逐枚单独发）

```text
做 {批号}：四动作安全验收批的下一枚 —— 动作 `{ACTION}`。
开工前：读 document/ops/actions.yaml 里该 action_id 的整条（lock_rule / preconditions /
idempotency_scope / verifier / impl_ref / params_schema），把 lock_rule 逐字当实现规格。
已落的现成实现在 impl_ref 那一行写的位置，先读它，⛔ 别另起炉灶。

按 Plan1/FINAL_WRAPUP_PROMPT.md §4 的八步做：
① portal 受控执行件（Service + DAO/Mapper + InternalOpsReconcileController 的 POST 口，
   路径先拼「类级 @RequestMapping + 方法级」全路径再探活）；
② admin：PortalOpsClient 新方法 + OpsRepairGateway 执行器（体里只有 params 的键）
   + OpsRepairVerifier 判定集（Readings 独立重算，⛔ 不复用 portal DAO）
   + 两个测试桩同步；
③ 新建 IT：三发制（首红=编译级 stash 法 → 首绿 → 两刀变异各恰红 → sha256 还原全等 → 复跑终态），
   刀要行为可分，恰红要指名到格；
④ live HTTP 档：匿名 401 / 错令牌 401 / 门控 404 / 200 正案 / 200 幂等 / 409 状态机外 / 404 目标不存在；
⑤ 审批链端到端（admin 审批、test 执行，execute 带 If-Match: plan.version）；
⑥ 翻 enabled=false→true，同时翻新 impl_ref / lock_rule / status_reason；
⑦ ActionRegistryIT 计数同步 + 门禁 ≥655 + mall-ai ≥1103/31 + docs/api 同步；
⑧ 收工走 §6 八条，逐条给一手读数，⛔ 零 push。
```

### 7.3 收工自检提示词（每批末尾单独发）

```text
收工自检，逐条给一手读数（⛔ 不许照引上一棒、不许写"应该"）：
1) tasklist java.exe 是否 0；docker ps 里我起过的容器是否收掉（用户起的 cm-mysql/cm-nacos ⛔ 不动）；
2) 演示数据是否清干净（incident / run / plan / execution / 审计 / 专用单 / 专用 SKU / 台账行）；
3) 注入台账种子是否 = 10；
4) SELECT id,stock,lock_stock FROM pms_sku_stock WHERE id IN (98,102) ⇒ 是否仍 98=-24/85、102=-8/99；
5) mvn -o test 是否 BUILD SUCCESS 且 ≥655；mall-ai pytest -q 是否 ≥1103/31；
6) 本批是否零 DDL、零现库写（写过就说明走了 D92 四步 + 备份）；
7) actions.yaml 与 ActionRegistryIT 是否同步；
8) git status：tracked 改动是否只有本批该动的，⛔ 无 push。
有一条打不上勾就当场补，补不完如实标 🟡 并写明卡在哪。
```
