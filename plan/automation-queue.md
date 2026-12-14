# 进度台账：基线现值 + 指针（每键一行）

> 2026-12-12 精简：本文件只保留下面的现值，开工读法一条命令：
> `grep -n "^mode:\|^cursor:\|^last_run:\|^last_result:\|^next_run_hint:\|^baseline[a-z_]*:" plan/automation-queue.md`
>
> 做什么只认 `方案/01-统一任务栏.md`；本文件只回答"三条基线是多少、上一批做了什么、下一步是什么"。
> 每批收口：把五把键改成当批的短句，基线涨了就改数字并补一句原因。**历史不在这里积累**——
> 查沿革用 `git log -p -- plan/automation-queue.md`。精简前的全文与归档链见提交 `03809124`：
> `git show 03809124:plan/automation-queue.md`、`git show 03809124:plan/queue-archive-状态头.md`。
> 旧键 `self_stop`、`verification_mode`（九月份自动化驱动期的记录）一并退役，原文同在上面那个提交里。

mode: manual  # 手工会话按 方案/01 推进、一批一收口；定时驱动器 0c184a29 自 2026-09-21 停用（决策 D93），⛔ 不许再启用
cursor: 🟡 F-P3-FIX 重构隐患统一修复（进行中）：FIX-1（R06/R02）、FIX-2（R04/R05/R14）、FIX-3a（R07/R11/R08）已完成；下一批 FIX-3b（R09 JSON 快照工装），之后进 Redis 线
last_run: 2026-12-14 F-P3-FIX-3a（R07 分层依赖 + R08 日志名 + R11 协议文案）
last_result: ✅ 新建 OpsViewNormals 收 6 个纯函数、4 个接口类保留同名委托，ops→controller 代码引用归零；5 个业务类 logger 名沿用旧接口类全名；取消协议中文文案改由业务层还原。新增 6 条测试（分层 2 + 日志名 1 + 协议文案 3）；变异 3 发全部命中并逐字恢复；门禁 878（872+6）；pytest 1366+33/78.33 s；台账 R07/R11/R08 FIXED
next_run_hint: F-P3-FIX-3b（R09）：加 JSON 快照工装，固定夹具下抓 4 个类（可观测/总览/事件/诊断）的返回体，除时间戳外逐字节比对；先做快照生成与空 diff，再做「故意改一个字段必报差异」的变异；不动业务行为
baseline_gate: 878  # 2026-12-14 F-P3-FIX-3a 现跑 878（common 54 + admin 414 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate4.log）；+6 = OpsLayerDependencyGateTest 2 + OpsLoggerNameTest 1 + OpsDiagnosisCancelProtocolTest 3
baseline_it_combined: 650  # 本批零 SQL/接口行为改动，未重跑三模块合跑，也未重跑连库 IT；下一节点（F-P3-FIX 收口或里程碑）再取真数
baseline_mallai_pytest: 1366  # 2026-12-14 F-P3-FIX-3a 复跑 1366 passed + 33 skipped / 78.33 s，同值（本批零 Python 改动）；登记见 docs/decisions.md 的 D117
