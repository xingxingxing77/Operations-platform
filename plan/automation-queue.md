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
cursor: 🟢 R 线全部收口（R-P0~R-P8 完成；R-P5 文档、R-P6 逻辑过期、R-P7 检索缓存合并）；下一项 F-R18
last_run: 2026-12-15 R-P5/R-P6/R-P7（cache-guard 重写+D119、逻辑过期组件能力与 9 条判据、mall-ai 检索缓存同步/异步请求合并）
last_result: ✅ R-P6 StrictCacheClientTest 27/27 + 真实 Lua IT 2/2（临时 Redis 6399 已停），三发变异各红；R-P7 新测试 7 条、全量 pytest 1376；R-P5 cache-guard 重写与 D119、R 线任务栏压成一行；门禁 939→948（common 90），R 线全部收口
next_run_hint: F-R18：`OpsIncidentService.report` 的回读从 `commit()` 之后移到之前（同一事务内）；连库测试证明回读失败不误报且数据已提交；之后按任务栏顺序进入 B-MT0。
baseline_gate: 948  # 2026-12-15 R-P6/R-P7/R-P5 现跑 948（common 90 + admin 432 + search 48 + portal 355 + gateway 23，F=E=skip=0，BUILD SUCCESS / 46.516 s，EXIT_CODE=0，日志 .qoder-tmp/rp6/gate-rp6-rp7.log）；+9 = common StrictCacheClientTest 18→27（R-P6 九条）
baseline_it_combined: 650  # 本轮未合跑；单类 StrictCacheClientLockIT 2/2（R-P6 真实 Lua，临时 redis 6399，EXIT_CODE=0，.qoder-tmp/rp6/cache-lock-it.log）；合跑推到 R 线后节点或里程碑
baseline_mallai_pytest: 1376  # 2026-12-15 R-P7 全量 1376 passed + 33 skipped / 81.64 s（+7：test_retrieval_cache_coalescing.py），EXIT_CODE=0，日志 .qoder-tmp/rp7/pytest-full.log
