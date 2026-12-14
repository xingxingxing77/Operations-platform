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
cursor: 🟢 F 线全部收口（F-P3-FIX 审查补强 R15/R16/R17 已验；R18 报障回读 OPEN 待裁决、不阻塞）；下一项 R-P0（Redis 线盘点与拍板）
last_run: 2026-12-14 F-P3-FIX 审查补强连库复验（R15 + 预检 + 事件/诊断）
last_result: ✅ Docker 管理员重启 WSLService 后恢复 27.5.1；R15 建 run 4 列 1 条 / 19.39 s、预检 7 条 / 44.82 s、事件写 10 + 关单 8 + 诊断 15，合计 41 条连库全绿；R15 删 trace_id 授权变异红（INSERT denied）；门禁 893、pytest 1366+33/79.16 s 照引；台账 R15/R16/R17 FIXED，R18 OPEN
next_run_hint: R-P0：对 127.0.0.1:6379 原生 Redis 重跑只读探针（内存上限/淘汰策略/追加日志三读 + 会话落哪个逻辑库 + Redis 连不上时带登录态请求的表现），落盘读数；只发只读命令，实例配置只出变更单。R18（报障回读在提交后）待用户裁决，不阻塞 R-P0
baseline_gate: 893  # 2026-12-14 F-P3-FIX 审查补强现跑 893（common 54 + admin 429 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate7.log）；+11 = 事务运行时 6 + 快照 4 + 预检 1
baseline_it_combined: 650  # 本批跑 41 条定向连库 IT（R15 1 + 预检 7 + 事件/诊断 33），不是三模块合跑；合跑仍待节点（R-P0 收口或 R 线里程碑）
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
