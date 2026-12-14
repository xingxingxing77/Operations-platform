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
cursor: 🟡 F-P3-FIX 审查补强收尾：不连库测试已补（+11，门禁 893）；R15（R05 建 run 4 列补测）待 Docker 重跑，R18（报障回读在提交后）OPEN；收完进 R-P0
last_run: 2026-12-14 F-P3-FIX 审查补强（R01/R02/R09/R14 + R05 补测代码）
last_result: ✅ 新增 OpsWriteTransactionRuntimeTest 6 条（3 失败路径 rollback 1/commit 0 + 3 成功路径连接恰好 1 次）；快照扩到 8 个口；补预检成功用例；R05 补建 run 4 列 INSERT（未跑）；4 处过时注释修正；变异 4 发命中（删 rollback / 别名连接 / 证据列表加字段 / 预检 passed=false）；门禁 893（882+11）；pytest 1366+33/79.16 s；台账 R15 🟡、R16/R17 FIXED、R18 OPEN
next_run_hint: ① 需用户明确授权重启 Docker Desktop（半死：管道在、API 全 500）；恢复后先跑 OpsWriterAdminColumnGrantIT（R15），再重跑受影响连库用例；② R18 报障回读在提交后，待连库实测后定修不修；③ 收完后进 R-P0
baseline_gate: 893  # 2026-12-14 F-P3-FIX 审查补强现跑 893（common 54 + admin 429 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate7.log）；+11 = 事务运行时 6 + 快照 4 + 预检 1
baseline_it_combined: 650  # 审查补强未重跑连库/三模块合跑（Docker 半死）；下一个节点（F-P3-FIX 收口或 R 线里程碑）再取真数
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
