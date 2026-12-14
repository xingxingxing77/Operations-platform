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
cursor: 🟡 F-P3-FIX 重构隐患统一修复（进行中）：FIX-1（R06/R02）已完成；下一批 FIX-2（R04/R05/R14），再 FIX-3（R07/R11/R08/R09），之后进 Redis 线
last_run: 2026-12-14 F-P3-FIX-1（R06 写业务类引用边界 + R02 写事务连接边界）
last_result: ✅ 新增两个不连库测试 5 条（引用边界 2 + 连接边界 3，均带阳性对照）；两发变异命中（在别的业务类注入 OpsIncidentService 字段 / diagnose 加第二条连接），逐字恢复；门禁 861（856+5）；pytest 1366+33/82.68 s；台账 R06/R02 FIXED。同轮文档清理：任务栏 522→406 行，已完成项压成一行 + 证据指针，A-P4/A-P7 读数补进归档
next_run_hint: F-P3-FIX-2：R04 事件三支（回读不到重插 / 撞号重试用尽 / 关单审计重放）补可注入接缝与测试 → R05 用 ops_writer_admin 做列级授权探针（按 D92，口令不进仓库/对话）→ R14 驳回与 6 个只读口的请求级用例；每条带自己的变异证明
baseline_gate: 861  # 2026-12-14 F-P3-FIX-1 现跑 861（common 54 + admin 397 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate.log）；+5 = OpsWriteServiceReferenceGateTest 2 + OpsWriteConnectionBoundaryTest 3
baseline_it_combined: 650  # 本批零生产代码改动（只加测试），未重跑三模块合跑；下一节点（F-P3-FIX 收口或里程碑）再取合跑真数
baseline_mallai_pytest: 1366  # 2026-12-14 F-P3-FIX-1 复跑 1366 passed + 33 skipped / 82.68 s，同值（本批零 Python 改动）；登记见 docs/decisions.md 的 D117
