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
cursor: 🟡 F-P2 测试重复收敛（进行中）：试点 5 个类已改、编译与单元门禁 849 通过；试点集成测试与变异待 Docker 引擎 + 本机 MinIO 起来后跑（恢复命令在任务栏 F-P2）
last_run: 2026-12-12 F-P2a 试点代码改造
last_result: 🟡 `AdminItMiddleware` / `PortalItMiddleware` 各加 register(registry)；5 个试点类（admin 3 + portal 2）方法体改成一行调用，额外键保留；`mvn -o -pl mall-admin,mall-portal test-compile` 通过；单元门禁 849 全绿 / 失败 0。试点 IT 与变异未跑：Docker 引擎未运行、9000 无监听
next_run_hint: 用户启动 Docker Desktop + 本机 MinIO → 跑 F-P2a 的 5 个 IT 与变异 → F-P2b 推开约 30 个类 → F-P2c 收尾 + 三模块合跑 → F-P3 六批
baseline_gate: 848  # 2026-12-10 C-P3 `mvn clean test` = common 54 + admin 384 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 106.7 s；报告 .qoder-tmp/cp3-independent-rerun-report-2026-12-10.md。⚠️ 之后的 93305eca 只跑过定向测试，完整门禁发布前要重跑一次
baseline_it_combined: 642  # 2026-12-01 P0-1 三模块合跑 642/0/0/0（portal 384 / search 5 / admin 253），BUILD SUCCESS / 01:02 h；出处 docs/testing.md。之后照引未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
