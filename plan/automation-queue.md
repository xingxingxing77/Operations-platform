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
cursor: 👉 F-P3 运维接口类拆三层（阶段 3.2 代码精细化，未开始）：六批，可观测 → 总览 → 诊断 → 事件 → 试运行 → 修复计划
last_run: 2026-12-13 F-P2 三模块合跑收口（含修三笔历史旧账）
last_result: ✅ F-P2 完成：合跑 650 条全绿（后台 261 / 前台 384 / 搜索 5，失败 0）。F-P2a 试点变异红、F-P2b 推开 77 类、F-P2c 收 21 个相同实现；顺带修权限替身缺位（12 类 403）、ops 表清单 21→22（3 类）、close_paid_order 退款前置种子（1 类）。任务栏 14/33
next_run_hint: F-P3 六批：OpsObservability → OpsDashboard → OpsDiagnosis → OpsIncident → OpsRepairDryRun → OpsRepairPlan；每批前后比对接口、扩 4 道源码检查测试并变异 → R-P0
baseline_gate: 848  # 2026-12-10 C-P3 `mvn clean test` = common 54 + admin 384 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 106.7 s；报告 .qoder-tmp/cp3-independent-rerun-report-2026-12-10.md。⚠️ 之后的 93305eca 只跑过定向测试，完整门禁发布前要重跑一次
baseline_it_combined: 650  # 2026-12-13 实测三模块合跑 650/0/0/0（portal 384 / search 5 / admin 261），BUILD SUCCESS；admin 253→261 因 R2 后测试增补，且此前 12 个运维类因权限替身缺位一直红、本次修好才真正计入绿数。旧值 642 是 2026-12-01 的读数、之后从未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
