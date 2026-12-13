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
cursor: 🟡 F-P3 运维接口类拆三层（进行中）：第 4 批事件已完成（23 条全绿、6 发变异命中）；下一批 F-P3-5 OpsRepairDryRunController（259 行 / 2 端点 / 只读但走修复链路），先核修复链路是否只读，按只读批打法
last_run: 2026-12-13 F-P3-4 事件接口类拆三层
last_result: ✅ 拆成 Service(564) + Repository(268)，接口类 826→190（8 端点；转交约 110 行 + kindOf 20 行）；三个 IT 拆前拆后各 23 条全绿；门禁 850；SQL 42 种/46 处→45 处（按事件号查 id 重复查询改走 incidentIdByNo）；6 发变异命中。新行为：三个写口 id 为空⇒401；既有缺陷：finally setAutoCommit(true) 可能提交半截写入；未做 JSON 快照
next_run_hint: F-P3-5 OpsRepairDryRunController（259 行/2 端点/只读但走修复链路）：先核修复链路是否真正只读，再按 F-P3-2 只读批打法；有写动作就按用户指示先送尖端模型审查
baseline_gate: 850  # 2026-12-13 F-P3-4 现跑 850（common 54 + admin 386 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 34.222 s，日志 .qoder-tmp/f3-4/gate-final2.log）；与 F-P3-3 同值，本批只加断言未加测试方法
baseline_it_combined: 650  # 2026-12-13 实测三模块合跑 650/0/0/0（portal 384 / search 5 / admin 261），BUILD SUCCESS；admin 253→261 因 R2 后测试增补，且此前 12 个运维类因权限替身缺位一直红、本次修好才真正计入绿数。旧值 642 是 2026-12-01 的读数、之后从未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
