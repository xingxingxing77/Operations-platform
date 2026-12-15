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
cursor: 🟢 R-P8 完成；下一项 F-R18（报障回读移到 commit() 前）
last_run: 2026-12-15 R-P8 Redis 内存告警（快照 redis 段 + M4 REDIS_MEMORY_HIGH 规则 + 场景/评测 + 单测/变异/全量基线）
last_result: ✅ 快照读出 used_memory=1241076 / maxmemory=268435456（原生 Redis 探针），M4 规则 >0.7 命中、=0.7 不误报、陈旧/缺失/上限为 0 失败关闭；Java 9/9、Python 全量 1369、门禁 936→939（+3 = admin +2 + common +1 R-P4 审查补丁）；三发变异红后复原
next_run_hint: F-R18：`OpsIncidentService.report` 的回读从 `commit()` 之后移到之前（同一事务内）；连库测试证明回读失败不误报且数据已提交；末尾提交项优先 F-R18（在 R-P5 文档收口之前）。
baseline_gate: 939  # 2026-12-15 R-P8 现跑 939（common 81 + admin 432 + search 48 + portal 355 + gateway 23，F=E=skip=0，BUILD SUCCESS / 53.150 s，EXIT_CODE=0，日志 .qoder-tmp/rp8/gate-rp8.log）；+3 = admin +2（MetricsSnapshotCollectorTest 7→9）+ common +1（R-P4 审查补丁 StaticCacheGuardTest 阳性对照进全量）
baseline_it_combined: 650  # R-P4-5~9 跑单类 IT：SeckillConcurrencyIT 27 + SeckillDisabledIT 1 + SeckillScheduledAndMqIT 5 = 33（2:09，日志 .qoder-tmp/rp0/rp4-9-seckill-it.log）；R-P4-4 OrderCalcAndIdempotencyIT 23/23；合跑推到 R-P5 或里程碑节点
baseline_mallai_pytest: 1369  # 2026-12-15 R-P8 全量 1369 passed + 33 skipped / 82.31 s（+3：test_ops_metric_rules 新增 3 条），日志 .qoder-tmp/rp8/pytest-full.log
