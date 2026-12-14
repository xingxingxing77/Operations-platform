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
cursor: 🟡 F-P3-FIX 重构隐患统一修复（进行中）：FIX-1（R06/R02）、FIX-2（R04/R05/R14）已完成；下一批 FIX-3（R07/R11/R08/R09），之后进 Redis 线
last_run: 2026-12-14 F-P3-FIX-2（R04 事件三支 + R05 列级授权探针 + R14 只读口/驳回契约）
last_result: ✅ 新增 3 个测试类 12 条（事件恢复 4 + 只读口/驳回 7 + ops_writer_admin 列级授权探针 1）；变异 8 发全部命中（R04 四发、R14 三发、R05 一发），逐字恢复；门禁 872（861+11）；pytest 1366+33/78.60 s（首跑一次 test_ops_diagnosis_eval 字典遍历偶发，单条与第二次全量均绿；零 Python 改动）；台账 R04/R05/R14 FIXED
next_run_hint: F-P3-FIX-3：R07 反向依赖收口（业务类引用的接口类静态函数/常量搬到 com.dev.mall.ops，接口类保留委托）→ R11 文案/常量归位 → R08 日志类名与现网过滤对齐 → R09 JSON 快照工装；每条带自己的测试与变异证明，⛔ 不混成一次大改
baseline_gate: 872  # 2026-12-14 F-P3-FIX-2 现跑 872（common 54 + admin 408 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate3.log）；+11 = OpsIncidentServiceRecoveryTest 4 + OpsRepairPlanServiceEndpointTest 7
baseline_it_combined: 650  # 本批新增 1 条专属容器 IT（OpsWriterAdminColumnGrantIT，22.85 s）并跑绿；三模块合跑未重跑，下一节点再取真数
baseline_mallai_pytest: 1366  # 2026-12-14 F-P3-FIX-2 复跑 1366 passed + 33 skipped / 78.60 s，同值；首跑一次 test_ops_diagnosis_eval 字典遍历偶发，单条与第二次全量均绿（本批零 Python 改动）；登记见 docs/decisions.md 的 D117
