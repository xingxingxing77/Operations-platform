# 见底自停第 6 轮 · A 档零服务：把 `mode` 翻成 `halted` = 每小时烧一个槽做文档翻面这件事到此为止

会话：自动化作业 `0c184a29-21ae-438f-bf16-36eada04bf71` 的 **13:00 槽** · `last_worker = qoder-session-20260924-1300-selfstop6`
档：**A 档（零服务）** —— 未起 Docker、未起 JVM、未起 node，因此本轮零门禁、零 IT。
时间：`date` 实测 `2026-09-24 13:00:12` 开工 → 13:03x 起收口。

## 1. 现象

- 队列自 09-24 08:34（`2a8330c` = 批21）见底以来，已经过了 **6 个整点槽**：09:00（`ed9b2ce` 第 1 轮）→ 10:00（`e7f60bf`+`500c0f0` 第 3 轮）→ 11:00（`6367cae` 第 4 轮）→ 12:00（`5bcc58e` 第 5 轮）→ 13:00（本轮第 6 轮）。
- 第 5 轮已经把**唯一挂在自动化名下的欠账**（IT 合跑复跑 79 → 83 全绿）交完，`next_run_hint` 当时写下的一句话是：**「若第 6 槽仍然只剩『等用户』这一件事……届时该置的是 `mode: halted` 并写清卡在哪一件，而不是继续每小时烧一个槽做文档翻面。」**
- 本轮开工后确认：能自己做的确实只剩「把状态置对」这一个动作，其余九件全在别人手上（明细见 §3）。

## 2. 排查过程（含已排除的原因与实测命令）

| # | 动作 | 实测命令 | 输出（关键行） | 结论 |
|---|---|---|---|---|
| 1 | 读驱动器规则文件 | `ls -la plan/automation-prompt-0c184a29.md` | `42079 bytes`，185 行全文已读 | 兜底降级路径**没触发**，数字与禁令按文件取 |
| 2 | 开工对账（防照过期 cursor 干活） | `git log --oneline -8` + `git status --short` | `5bcc58e`/`6367cae`/`500c0f0`/`e7f60bf`/`ed9b2ce`/`2a8330c`/`f425a4e`/`bc5fd8f` | **进度无漂移**：批21=`2a8330c`、批22=`bc5fd8f`、批23=`90f78f5`（`git log --grep=批23` 现证）全在 HEAD 祖先里 |
| 3 | 见底口径复核 | `grep -n "见底" plan/01-排期与批次表.md` | `plan/01:70`：「批21 + 批22 + 批23 跑完，能自己做的就见底」 | 三批全终态 ⇒ 见底口径**成立** |
| 4 | 生产代码是否动过（决定能否引用上一轮读数） | `git status --short -- mall-admin mall-portal mall-search mall-common mall-gateway mall-mbg` | **无输出** | 自第 5 轮 12:11/12:12 那两次现跑以来生产代码一行未动 ⇒ 门禁 106 / IT 83 两格读数**可以直接引用**，不是凭印象 |
| 5 | 停用能力（第 7 次现证） | `mcp_list({keyword:"cron"})` | `{"tools":[],"total":0}` | 执行会话内没有排程工具；按第 3/4/5 轮口径不再自证其余关键字 |
| 6 | 作业是否还 armed | `PYTHONIOENCODING=utf-8 python .qoder-tmp/s3-jobs.py > .qoder-tmp/s6-jobs.txt` | `enabled : 1 \| pause_reason: None` / `next_run : 2026-09-24 14:00:00` / `running : 2026-09-24 13:00:00` / `0c184a29 runlog_rows= 43` | 🔴 **仍在每小时排程**，第 7 次确认自己关不掉；作业存储以 `mode=ro` 打开，**未写一个字节** |
| 7 | 状态头回写后自检 | `awk 'index($0,k":")==1'` 逐键计数 | `mode=1 cursor=1 last_run=1 last_result=1 next_run_hint=1 self_stop=1 last_worker=1 context_self_estimate_pct=1`；`wc -l` 1092→1101（+9 = 8 条存档 + 1 条漂移行） | 无「插新值没删旧值」的重复键事故 |

**已排除的原因**（都带上面实测）：① 不是「cursor 过期导致重做已交批次」——第 2 行现证无漂移；② 不是「技术欠账没清完所以还得继续开槽」——第 4、5 行现证代码零改动且读数基线已定稿；③ 不是「权限弹窗被拒」——第 5 行是**工具根本不存在**；④ 不是「Docker/内存环境问题」——A 档全程零服务，本轮没起过任何进程。

## 3. 根因（为什么见底之后还能连着烧五个槽）

**两个缺口叠在一起，都不是代码缺陷**：

1. **`complete` 这一档本仓永远够不到**：`plan/01:70` 与上一棒交接 §5 的口径要求「四部分 + §4.5 M-REG + §4 M2b」全到终态，而 `plan3_entry: false` ⇒ 第三部分（M4 AI 那条线）从没开工，那是用户 09-23 亲手关的门。于是第 1~5 轮都判「不置 complete、改走 disable + 回读」。
2. **disable 能力在执行会话里不存在**（第 7 次现证）。于是收口条件 A 的两个出口一个不可达、一个不许写，作业按 `0 * * * *` 每小时把一个全新会话叫醒，而它**除了翻文档没有别的事可做** —— 这就是第 2/3/4 轮的实质。

**本轮的处置**：按第 5 轮自己定下的口径把 `mode` 置为 **`halted`**（= 停摆保护，写清卡在哪一件），把「见底」这个事实从**只有 cursor 知道**变成**驱动器第 0 步第 5 条会读到的状态**。效果：14:00 起的每一槽按规则「不再开发」，只做三步只读动作，成本从 ~35 分钟降到几分钟。🔴 关作业本身仍做不到，指令见 §6。

**等用户手上的九件**（本轮不代做也不代交）：关作业（1 条）、`D52`/`D53` 追认、`es_sync_fail_log` 建表（DDL）、`status=1` 的 H5 售后入口口径、`T-19`/`T-48`① 在其它环境的 DDL、`OPS-1`③ 密钥轮换窗口、`B1` 真支付宝凭据、`plan3_entry` 的 M4 门、**五份共享台账挂账 hunk 由谁交**（13:0x `git diff --numstat` 现测：`docs/decisions.md` +290/−11、`docs/testing.md` +75/−9、`docs/frontend/app.md` +73/0、`error/README.md` +20/−13、`logs/README.md` +42/0；末次提交 `5306617` = 09-22 18:01 ⇒ HEAD 至今读不到 `D44` 之后的任何决策）。

## 4. 交付物

| 件 | 落点 | 状态 |
|---|---|---|
| `mode` 翻面 `staged-execution` → `halted` | `plan/automation-queue.md` 状态头（旧值就地注释存档） | ✅ 已落盘并自检键唯一 |
| 状态头另七键回写（`cursor`/`last_run`/`last_result`/`context_self_estimate_pct`/`last_worker`/`self_stop`/`next_run_hint`）+ 顶部 `⚠️ 漂移` 行 | 同上，共 9 处 + 8 条存档 | ✅ |
| 停用指令（可粘贴）+ 第 7 次现证 | `self_stop` 键 + 本日志 §6 + 交接文件 | ✅ 打印，未执行（无能力） |
| 驱动器规则文件同步 | `plan/automation-prompt-0c184a29.md` 三处：① 顶部 13:0x 就地同步段（`mode` 现值 + halted 槽只准做三步只读 + 「A 档压舱件／文档翻面」本轮起**主动停用**）；② 「收口即全停」触发条件补第 6 轮的实测裁决（A 够不到、B 字面不成立、取 B 的语义 ⇒ `halted`，并禁止下轮改回或判成 `complete`）；③ 🔴 **「汇报」那格原先写着「门禁基线 99 / IT 账面 79 未复跑」** —— 那是第 5 轮之前的旧读数，下一轮照抄就会报出错口径 ⇒ 翻成 **106 / 83**（⚠️ 这是本轮唯一一处陈旧文案修复，落在本来就必改的规则文件里，不构成「又多烧一个翻面槽」） | ✅ |
| 交接文件 | `plan/2026-09-24-会话交接-见底自停第6轮-halted已置-停用指令见self_stop.md` | ✅ |
| `logs/README.md` 索引行 | 追加一行 | 🟡 写了**不提交**（同第 5 轮：`git add` 它 = 代约 5 个会话的未提交段） |
| 生产代码 / `docs/` 行为面 | —— | ⚪ 本轮零代码改动，没有新行为需要写进 `docs/` |

## 5. 一手读数

```
$ date
Thu Sep 24 13:00:12  2026   （收口段 13:0x）

$ mcp_list({keyword:"cron"})
{"tools":[],"total":0}

$ PYTHONIOENCODING=utf-8 python .qoder-tmp/s3-jobs.py      # 只读 mode=ro，全量存 .qoder-tmp/s6-jobs.txt
  task_id  : 0c184a29-21ae-438f-bf16-36eada04bf71
  schedule : {"kind":"cron","expression":"0 * * * *","timeZone":"Asia/Shanghai"}
  enabled  : 1 | pause_reason: None | deleted_at: null
  next_run : 2026-09-24 14:00:00 ( 1790229600000 )
  running  : 2026-09-24 13:00:00
  0c184a29 runlog_rows= 43 last= 2026-09-24 13:00:00 running
  aabbb1a6 runlog_rows=  6 last= 2026-09-20 17:45:29 completed     # enabled=0 + pause_reason=manual
  92f29968 runlog_rows=  1 last= 2026-09-20 14:52:00 completed     # enabled=0 + deleted_at 已置

$ git status --short -- mall-admin mall-portal mall-search mall-common mall-gateway mall-mbg
（无输出）

$ wc -l plan/automation-queue.md      # 状态头自检前后
1092 → 1101
逐键 awk 计数：mode=1 cursor=1 last_run=1 last_result=1 next_run_hint=1 self_stop=1 last_worker=1 context_self_estimate_pct=1
```

**引用而非重跑的读数**（口径已写清）：门禁 `mvn -o test` **106 条全绿 / 13.988 s**（09-24 12:12:59 第 5 轮实跑，`.qoder-tmp/s5-gate.log`）；IT 合跑 **83 条 / F=E=0 / 09:21 min**（同轮 12:11:20，`.qoder-tmp/s5-it-all.log`）。本轮生产代码零改动（上面第 4 行命令现证）⇒ 未复跑是**成本判断不是证据缺失**；🔴 若下一轮改过任何 `mall-*` 源码，必须复跑且只许 ≥83。

## 6. 解决后效果（含停用清单 —— 本轮**未能自停**）

置 `halted` 之后：14:00 及以后的槽 = 三步只读 + 一行观测，不再产生文档件；本仓内可做的止损到此为止。

🔴 **本轮未能自停，需用户手动关。要关的只有 1 条**（`cwd` = `E:\java-agent\mall-dev` 的另两条早已 `enabled=0`）：

```
qoder_cron action=disable jobId=0c184a29-21ae-438f-b16-36eada04bf71
qoder_cron action=list        # 回读核对 enabled:false 且 nextRunAt:null —— 不许只看接口 success
```

关完后无工具的兜底核对法（只读）：`PYTHONIOENCODING=utf-8 python .qoder-tmp/s3-jobs.py`，只看 `enabled` / `next_run` 两个字段应为 `0` / `null`。
⛔ 只 `disable`，绝不 `remove`；绝不改任何作业的 `prompt`/`schedule`/`expiresAt`/`outputMode`；`E:\Codeharness` 那两条不归本队列管。
**要续跑**：`plan/automation-queue.md` 的 `mode` 改回 `staged-execution`，并在 `plan/01` 表下排新批（或把 `plan3_entry` 打开）。

## 7. 三分法

- ✅ **已实测（一手读数）**：见底口径（三批提交在 HEAD 祖先里 + `plan/01:70` 那行）；作业 `enabled=1` / `next_run=14:00` / `runlog 43` 字段级现证；停用能力第 7 次现证没有；生产代码工作树干净；状态头九键各出现 1 次、行数 +9；台账挂账逐文件 `+x/−y` 走 `git diff --numstat`。
- 🟡 **已改未实测 / 写了未交**：`mode: halted` 的**效果**（下一槽是否真的只做观测）只能等 14:00 那一槽现证，本轮无法自验；`logs/README.md` 索引行写了不提交；本轮**未复跑**门禁与 IT（理由见 §5，恢复后第一条命令 = `AGENTS.md` §5 的 IT 合跑模板）。
- ⚪ **非代码问题**：本轮零代码缺陷、零失败判据；「见底后每小时烧一个槽」是**排程能力缺失 + `complete` 口径不可达**共同造成的流程性浪费，不是任何一条业务代码或测试的问题。
