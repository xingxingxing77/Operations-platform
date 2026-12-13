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
cursor: 🟡 F-P3 运维接口类拆三层（进行中）：批后审查修复已完成（50 条连库全绿）；下一批 F-P3-6 OpsRepairPlanController（1096 行 / 13 端点 / 高风险：审批、一次性令牌、并发），有写批，动手前先出提示词交尖端模型审查
last_run: 2026-12-13 F-P3 批后审查修复
last_result: ✅ 报障/关单/诊断三个写事务加 committed 回滚；关单回读移到提交前并改文案；试运行异常原文改稳定码并进防泄漏闸；新增 4 个测试（报障证据失败、关单审计失败、诊断审计失败、试运行六分支）。不连库 19 条全绿、门禁 850/31.691 s；连库 50 条全绿（事件 25 + 诊断 20 + 试运行 5）；台账 F3-R01/R03/R10/R13 均 FIXED
next_run_hint: F-P3-6 OpsRepairPlanController（1096 行/13 端点/高风险：审批、一次性令牌、并发）：有写批，按用户指示先出提示词交尖端模型审查，过审再动刀；`OpsApprovalChainIT` 搬前先单独跑绿
baseline_gate: 850  # 2026-12-13 批后修复现跑 850（common 54 + admin 386 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 31.691 s，日志 .qoder-tmp/fix-after-audit/gate.log）；与 F-P3-5 同值，本次只改 IT/服务内事务，未加单元测试方法
baseline_it_combined: 650  # 2026-12-13 实测三模块合跑 650/0/0/0（portal 384 / search 5 / admin 261），BUILD SUCCESS；admin 253→261 因 R2 后测试增补，且此前 12 个运维类因权限替身缺位一直红、本次修好才真正计入绿数。旧值 642 是 2026-12-01 的读数、之后从未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
