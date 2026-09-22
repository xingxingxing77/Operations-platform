# 批5（2026-09-23 07:0x，B 档）· mock 工装的 `failOnceUsed` 未声明 + 取消后空气泡留台（D-4）+ 第三次反引号自伤

## 1. 现象

1. 🔴 **W1 的前置工装发不出「第一轮失败」**：总纲 §1 末行与 §4 首行都写着「旧 mock 进程本来就没有 `failonce` 模式…所以现在磁盘上的 `tools/ai-stream-mock.mjs` 是**完整版本** —— M2 开工时直接新起即可」。实际起完（07:01:36 `mock listening :8099 ticketTtl=300000ms frameGap=300ms`）之后读码即发现：该文件里 `failonce` 分支引用了一个**从未声明**的标识符。
2. 🟡 **W4 实测出一条不在任何清单里的前端缺陷**：点「停止」断流之后，那一轮的空 AI 气泡永久留在页面上（`document.querySelectorAll('.bubble')` 里有一枚 `textContent.length === 0` 且 `pending:false`），而代码里明明的确有「空气泡不留台」的处理。
3. ⚪ **本轮第三次踩同一个 bash 坑**：`python -c` 的正文里写反引号 ⇒ 被 bash 当命令替换真执行，把我准备的订正句子吞掉一截。

## 2. 已排除的原因（含实测命令与输出）

- **不是"文件版本落后 / 有人忘了同步"**：
  ```
  $ grep -n "failOnceUsed\|expireArmed\|preferenceRows" E:/java-agent/mall-app-web/tools/ai-stream-mock.mjs
  52:let expireArmed = true
  55:let preferenceRows = 1
  181:    if (… && expireArmed) {
  183:      expireArmed = false
  200:      if (!failOnceUsed) {
  201:        failOnceUsed = true
  ```
  另两个状态位都有 `let` 声明，只有 `failOnceUsed` 没有 ⇒ 缺失是**写脚本时漏的**，不是同步问题。ES 模块严格模式 ⇒ 读未声明标识符抛 `ReferenceError`，且它落在 `http.createServer(async (req,res) => …)` 的回调里 ⇒ Node 22 默认 `--unhandled-rejections=throw`，**一发 `failonce` 就把 mock 进程打死**（不是"返回 500"）。
- **不是"改了也没人看得见"的孤儿文件**：`git ls-files --error-unmatch tools/ai-stream-mock.mjs` → `error: pathspec … did not match any file(s) known to git`，且 `git check-ignore -v` 无输出 ⇒ 它是**未跟踪且未忽略**的文件，属于另一会话正在写的 AI 前端在制品（同一仓里 `src/apis/ai.ts`、`src/composables/useAiChat.ts`、`src/pages/ai/` 全是 `??`）。⇒ **不代提交、也不原地改别人的在制品**，改用字节级新增副本 `.qoder-tmp/ai-stream-mock-b5.mjs`（`11155 → 11180` 字节，只插一行 `let failOnceUsed = false`，`node --check` 通过），换副本重启 mock 后 W1 四条读数一次全中（`07:05:05` 500 一轮 → `.fallback-bar` = 「AI 服务异常（500）点此重试」→ `07:05:30` 同内容第二发 → `07:05:32 STREAM_DONE 6 frames`）。
- **D-4 不是"渲染时序没等到"**：第二次发送已 `STREAM_DONE 6 frames`（07:08:33）之后再读 DOM，`.bubble` 四枚长度 = `[4, 0, 5, 52]`、`emptyCount:1` ⇒ 空的那枚属于**被取消的那一轮**，且 `handleCancel` 已把所有 `pending` 置 false（所以它不会自己消失）。
  排除"面板 hidden 导致 DOM 不更新"这一说：同一时刻第四枚气泡正常收到 52 字正文，`.fallback-bar` 也如预期不存在。
- **第 3 条不是编码问题**：`eol_crlf False`（该 mock 文件是 LF），写回用的是字节级替换；坏在**命令本身**——`python -c` 用双引号包正文时，正文里的 `` `useAiChat.ts:105` `` 先被 bash 展开（输出 `bash: useAiChat.ts:105: command not found`）再交给 python，于是落盘的句子里出现「（ 与代码字节级一致）」这样的空档。回读现证后二次修正，并顺手把我凭印象写的小节号「§前端呈现」改成 grep 实测的「§2.6（第 106 行）」。

## 3. 当前最可能的怀疑

1. **mock 的 `failonce` 分支从来没有真跑过一次**：它是在 09-22 21:4x 那轮给 W1 铺路时加的（总纲记的「文件改于 21:49:28」），而旧 mock 进程起于 21:48:44（改之前）⇒ 那轮之后没人用新代码起过服务，所以「完整版」这句话是**按文件内容推的，不是按读数推的**。同类风险还在 `tools/` 另外三枚脚本（`ai-mp-probe.mjs`、`ai-sse-check.mjs`、`ai-stream-probe.mjs`）：本轮只跑过 mock，另外三枚没碰。
2. **D-4 的根因方向**：`apis/ai.ts` 在 abort 路径上大概率**不调 `onFinish`**（第 288 行 `if (!aborted) opts.onEvent(evt)` 说明 aborted 时事件被吞），而 `useAiChat.ts:130-133` 的摘气泡动作只在 `onFinish` 里 ⇒ 取消 = 空气泡永久留台。要定死需要读 `ai.ts:275-320` 全段并做变异（在 `handleCancel` 里手工摘一次气泡看是否消失）——本轮没做，因为**修法有两个候选且都在别人在制品里**。
3. 「停止」那一轮灰条**不给重试**是刻意的还是顺带的，没有口径：`handleCancel` 用的是 `setNotice('已停止本轮')`（单参 ⇒ `canRetry` false）。这条与 F8「只有网络/限流类才给重试」并不冲突，倾向**现状正确**。

## 4. 需要谁做什么

- **AI 前端在制品的所有者（多半是手工会话）**：把 `failOnceUsed = false` 的声明并回 `tools/ai-stream-mock.mjs` 本体（本轮没代改，副本在 mall-dev 的 `.qoder-tmp/ai-stream-mock-b5.mjs`，可 `diff` 一行即得）；顺手 `grep -n "^[^/]*\b[a-zA-Z]*Used\b" tools/*.mjs` 自查同类漏声明。**总纲 §1 末行与 §4 首行那句"磁盘上是完整版本"应按本轮读数更正**（`plan/` 不入 git，本轮已在队列状态头写漂移）。
- **用户/所有者拍 D-4 怎么办**（三个候选，本轮一条码都没改）：(a) `handleCancel` 里直接摘掉该轮空气泡；(b) abort 路径也调 `onFinish`，让既有的「空气泡不留台」生效（更收敛，但要确认 `onFinish` 里其它副作用在 abort 下是否安全）；(c) 登记不办（它是视觉噪声，不影响链路与资损）。推荐 **(b) + 一条 DOM 断言**，因为它把两条路径收成一个收尾点——与 `useAiChat.ts:114` 那句注释「发送与重试都走这一条，两条路的收尾判据必须一致」同向。
- **谁都不用给我授权**：本轮没有 blocked-by-user 项；W1~W4 已全部拿到读数，M2b 的 D-1 才是等口径的那件（补 `ai-card-order.vue` 还是摘白名单，总纲 §4 M2b 写的是「要先确认 A3 客服 Agent 是否要发订单卡」）。
