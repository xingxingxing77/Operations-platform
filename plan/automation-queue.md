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
cursor: 🟢 F 线全部收口（F-P3-FIX 14 条隐患全部 FIXED）；下一项 R-P0（Redis 线盘点与拍板，零代码、先跑只读探针）
last_run: 2026-12-14 F-P3-FIX-3b（R09 运维读面 JSON 快照）
last_result: ✅ 新增 OpsResponseSnapshotTest 4 条 + 4 份快照（可观测瀑布/总览/事件详情/诊断详情）；对象键排序、时间字段非 null 掩码为 <time>；变异加一个额外字段 → 快照红并列出新增字段，恢复后绿；门禁 882（878+4）；pytest 1366+33/77.63 s；台账 R09 FIXED，F-P3-FIX 全部收口
next_run_hint: R-P0：对 127.0.0.1:6379 原生 Redis 重跑只读探针（内存上限/淘汰策略/追加日志三读 + 会话落哪个逻辑库 + Redis 连不上时带登录态请求的表现），落盘读数；只发只读命令，实例配置只出变更单，⛔ 不代改
baseline_gate: 882  # 2026-12-14 F-P3-FIX-3b 现跑 882（common 54 + admin 418 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate6.log）；+4 = OpsResponseSnapshotTest
baseline_it_combined: 650  # F 线全部收口仍未重跑三模块合跑（本批零 SQL/接口行为改动）；下一个节点（R-P0 收口或 R 线里程碑）再取真数
baseline_mallai_pytest: 1366  # 2026-12-14 F-P3-FIX-3b 复跑 1366 passed + 33 skipped / 77.63 s，同值（本批零 Python 改动）；登记见 docs/decisions.md 的 D117
