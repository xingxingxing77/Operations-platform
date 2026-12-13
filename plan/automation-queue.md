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
cursor: 🟡 F-P3 运维接口类拆三层（进行中）：第 3 批诊断已完成（19 条全绿、6 发变异命中）；下一批 F-P3-4 OpsIncidentController（827 行 / 9 端点 / 有写：插事件表、审计表），有写批，动手前先出方案送尖端模型审查
last_run: 2026-12-13 F-P3-3 诊断接口类拆三层
last_result: ✅ 拆成 Service(521) + Repository(183)，接口类 732→208（6 端点 123 行：权限+id 空值兜底+转交）；两个 IT 拆前拆后各 19 条全绿；门禁 850（+1 条 id 空值守卫）；SQL 16 种/18 处→17 处（送票口重复查询改走 runExists）；6 发变异命中。既有缺陷：finally setAutoCommit(true) 可能提交半截写入；未做 JSON 快照
next_run_hint: F-P3-4 OpsIncidentController（827 行/9 端点/有写：插事件表、审计表）：有写批，按用户指示动手前先出方案交尖端模型审查，过审再动刀
baseline_gate: 850  # 2026-12-13 F-P3-3 现跑 850（common 54 + admin 386 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 46.253 s，日志 .qoder-tmp/f3-3/gate-final2.log）；比 849 多 1 条 = OpsWriteEndpointGuardTest.missingUserIdIsUnauthorizedNotNullPointer
baseline_it_combined: 650  # 2026-12-13 实测三模块合跑 650/0/0/0（portal 384 / search 5 / admin 261），BUILD SUCCESS；admin 253→261 因 R2 后测试增补，且此前 12 个运维类因权限替身缺位一直红、本次修好才真正计入绿数。旧值 642 是 2026-12-01 的读数、之后从未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
