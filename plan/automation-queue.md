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
cursor: 🟢 F-P3 六个类全部拆完（F-P3-6 修复计划 2026-12-13 收口）；下一批 F-P3-FIX 重构隐患统一修复（按 方案/代码精细化/02 台账 P0→P2），再进 Redis 线
last_run: 2026-12-13 F-P3-6 修复计划接口类拆三层
last_result: ✅ 拆成 OpsRepairPlanService 807 行 + OpsRepairPlanRepository 280 行，接口类 1095→312 行（12 端点方法体合计 109 行）；Service/Repository 加开关并变异证伪；执行口契约用例 6 条拆前拆后绿；四个连库 IT 22 条拆前拆后全绿（2/8/7/5）；SQL 字面量缺失 0 新增 0、Redis 键/值/TTL/Lua 逐字一致；6 发变异命中；门禁 856；pytest 1366+33/79.56 s
next_run_hint: F-P3-FIX：按 方案/代码精细化/02-重构隐患与待统一修复.md 的 OPEN 项排 P0（R06→R02）→P1（R04/R05/R14）→P2（R07/R11/R08/R09）；每修一条带自己的测试与变异证明；⛔ 不塞进拆分批
baseline_gate: 856  # 2026-12-13 F-P3-6 现跑 856（common 54 + admin 392 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 55.848 s，日志 .qoder-tmp/fp36/gate.log）；+6 = 新增 OpsRepairPlanExecuteContractTest（执行口 202/200 外壳与 If-Match 三写法）
baseline_it_combined: 650  # 本批按配速②只跑受影响的四个接口类直连 IT（22 条拆前拆后全绿），未重跑三模块合跑；下一节点（F-P3-FIX 收口或里程碑）再取合跑真数
baseline_mallai_pytest: 1366  # 2026-12-13 F-P3-6 复跑 1366 passed + 33 skipped / 79.56 s，同值（本批零 Python 改动）；登记见 docs/decisions.md 的 D117
