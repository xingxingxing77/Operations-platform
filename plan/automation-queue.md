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
cursor: 👉 R-P0 盘点与实测（阶段 3.5 缓存防护，未开始）：重跑只读探针；起服务实测登录会话落在哪个逻辑库；实测 Redis 连不上时带登录态的请求怎么表现
last_run: 2026-12-12 A-P7 文档与收口（零代码）
last_result: ✅ A-P7 完成：新增 docs/operations/mall-ai-service.md、docs/architecture.md §7"Python 想、Java 做"、决策 D118（web 进程崩了不自动拉起）；四份文档 48 个相对链接全通、16 处行号抽查全对、D118 不撞号。任务栏 12/30，A 线到此收口
next_run_hint: R-P0 → R-P1 → … → R-P5（R-P6 做、R-P7 可选）；另有一小项"Redis 内存告警"排在 R-P5 之前。方案/03 的旧文档未结事项要不要拉进任务栏
baseline_gate: 848  # 2026-12-10 C-P3 `mvn clean test` = common 54 + admin 384 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 106.7 s；报告 .qoder-tmp/cp3-independent-rerun-report-2026-12-10.md。⚠️ 之后的 93305eca 只跑过定向测试，完整门禁发布前要重跑一次
baseline_it_combined: 642  # 2026-12-01 P0-1 三模块合跑 642/0/0/0（portal 384 / search 5 / admin 253），BUILD SUCCESS / 01:02 h；出处 docs/testing.md。之后照引未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
