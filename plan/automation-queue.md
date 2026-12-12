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
cursor: 👉 F-P2 测试重复代码收敛（阶段 3.2 代码精细化，未开始）：AdminItMiddleware / PortalItMiddleware 加登记方法、ItSql 小工具、63 个类试点 5 个再推开
last_run: 2026-12-12 F-P1 删掉没人用的查询条件类
last_result: ✅ 23 张表整套删（92 个文件、22,628 行），2 张表因生成接口签名依赖改为保留（1,089 行，已写进子方案"明确不做"）；守卫测试 1 passed + 变异红；`mvn -o install -pl mall-mbg` BUILD SUCCESS；门禁 849（基线 848 + 守卫 1 条）/ 34.586 s。任务栏 13/33，指针 F-P2
next_run_hint: F-P2（试点 5 类 → 每批约 15 类 → 三模块合跑）→ F-P3（六个运维接口类拆三层，一个类一批）→ R-P0。另：方案/03 的旧文档未结事项要不要拉进任务栏
baseline_gate: 848  # 2026-12-10 C-P3 `mvn clean test` = common 54 + admin 384 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 106.7 s；报告 .qoder-tmp/cp3-independent-rerun-report-2026-12-10.md。⚠️ 之后的 93305eca 只跑过定向测试，完整门禁发布前要重跑一次
baseline_it_combined: 642  # 2026-12-01 P0-1 三模块合跑 642/0/0/0（portal 384 / search 5 / admin 253），BUILD SUCCESS / 01:02 h；出处 docs/testing.md。之后照引未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
