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
cursor: 🟡 R-P4 进行中（2/9：变更单等用户执行、订单号计数恢复已完成）；下一批 R-P4-3 订单号唯一索引（D92 四步、先查重）
last_run: 2026-12-15 R-P4-2 订单号计数丢失恢复（共用 OrderSnSequence + 撞号重试）
last_result: ✅ 新增 `OrderSnSequence`（普通/秒杀共用）：键缺失按库里当天最大序号 SET NX 补计数再自增，撞 order_sn 唯一键补计数（只升不降）重试一次、再撞抛明确错误；`PortalOrderDao` 加 selectMaxOrderSnSequence SQL（真库实测 20261026 最大 22）。单测 6 + 调用方接线 2 全绿，变异"去掉补计数"→①红；门禁 919→927（portal 346→354，54.701 s，EXIT_CODE=0）；OrderCalcAndIdempotencyIT 21 + SeckillConcurrencyIT 27 = 48 全绿（2:07；首跑因 Docker 管道不在全红，重启后绿）；撞号重试真库验证待 R-P4-3 加索引
next_run_hint: R-P4-3：(b) 给 `oms_order.order_sn` 加唯一索引——先查现有数据有没有重复（有重复先停下报告用户，不要直接加）；走 D92 四步（当场备份 → 只动本机 mall 库、先登记 docs/database/schema-changes.md → 两栏验证 → 三格全 ✅ 才删临时备份）；留回滚语句（删唯一索引）。之后 R-P4-4 (c) 请求号列 + 唯一约束、R-P4-5..9。R18 待用户裁决、不阻塞
baseline_gate: 927  # 2026-12-15 R-P4-2 现跑 927（common 72 + admin 430 + search 48 + portal 354 + gateway 23，F=E=skip=0，BUILD SUCCESS / 54.701 s，EXIT_CODE=0，日志 .qoder-tmp/rp0/gate-rp4-2.log）；+8 = OrderSnSequenceTest 6 + OrderSnCallerWiringTest 2
baseline_it_combined: 650  # R-P4-2 跑了单模块 48 条 IT（OrderCalcAndIdempotencyIT 21 + SeckillConcurrencyIT 27，2:07），不是三模块合跑；合跑推到 R-P4 里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
