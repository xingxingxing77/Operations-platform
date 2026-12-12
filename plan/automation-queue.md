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
cursor: 👉 A-P7 文档与收口（未开始）：docs/operations/mall-ai-service.md、架构图补"Python 想、Java 做"边界、决策定稿、收口五件套
last_run: 2026-12-12 Redis 线开工前的八条由用户当场拍板并回写（任务栏"待讨论"第 21~28 条）；同日稍早：用户裁决三条落实（A-P6 打勾、C-P1/C-P2 打勾）、文档结构精简
last_result: ✅ 任务栏 11/30，指针 A-P7。八条结论：名额满了直接查库并告警；Redis 改 volatile-lru、上限 256MB、约 180MB 告警、开追加日志，每个状态键做到被淘汰也不出事；带类名的存法这一轮改完；逻辑过期只做组件能力；换新键前缀；订单号加唯一索引；不加进程内短缓存；位置不变。R-P4 从 1 天加到 2 天，R-P6 从可选改为做，总工期 45.5~60 个工作日
next_run_hint: A-P7 文档与收口 → Redis R-P0~R-P7（另有一小项"Redis 内存告警"排在 R-P5 之前）。另：方案/03 的旧文档未结事项要不要拉进任务栏；R-P4 的两条数据库改动开工时先查现有数据有没有重复
baseline_gate: 848  # 2026-12-10 C-P3 `mvn clean test` = common 54 + admin 384 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 106.7 s；报告 .qoder-tmp/cp3-independent-rerun-report-2026-12-10.md。⚠️ 之后的 93305eca 只跑过定向测试，完整门禁发布前要重跑一次
baseline_it_combined: 642  # 2026-12-01 P0-1 三模块合跑 642/0/0/0（portal 384 / search 5 / admin 253），BUILD SUCCESS / 01:02 h；出处 docs/testing.md。之后照引未重跑
baseline_mallai_pytest: 1366  # 2026-12-11 模型通道切换后全量 1366 passed + 33 skipped / 79.26 s（+3 = tests/test_llm_opencode_session.py）；登记见 docs/decisions.md 的 D117；2026-12-12 文档批复跑 1366 passed + 33 skipped / 90.77 s，同值
