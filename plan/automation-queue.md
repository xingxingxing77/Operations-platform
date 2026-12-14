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
cursor: 🟡 R-P4 进行中（1/9：实例配置变更单已出、等用户执行）；下一批 R-P4-2 订单号计数丢失恢复（不依赖配置变更）
last_run: 2026-12-14 R-P4-1 Redis 实例配置变更单（只出单，不代改）
last_result: ✅ R-P4-1 变更单已出：`docs/operations/native-primary-docker-backup.md` 第 7 节（原生 Redis `maxmemory 256mb` / `volatile-lru` / `appendonly yes` / 密码四项，验收探针与三件影响；容器侧不动）；⛔ 未代改，等用户执行并回读数。上一批 R-P3 读数：单测 7/7、3 发变异红、IT 15/15、门禁 919、活体四条
next_run_hint: R-P4-2：订单号计数丢失恢复——普通下单（`OmsPortalOrderServiceImpl.generateOrderSn`）与秒杀（`SeckillOrderWriter.generateOrderSn`）共用小工具：键不存在时按库里当天最大序号 `SET NX` 补计数再 `INCR`；撞 `order_sn` 唯一键时补一次并重试一次。判据两条（键缺失/计数落后）+ 变异。两条 DB 改动（R-P4-3/4）排在后面并走 D92 四步、先查重。R18 待用户裁决、不阻塞
baseline_gate: 919  # 2026-12-14 R-P3 现跑 919（common 72 + admin 430 + search 48 + portal 346 + gateway 23，F=E=skip=0，BUILD SUCCESS / 46.242 s，日志 .qoder-tmp/rp0/gate-rp3.log）；+7 = UmsMemberCacheReadThroughTest
baseline_it_combined: 650  # R-P3 跑了单模块 15 条 IT（CommentReadAndOrderSearchIT 6 + CurrentMemberSessionGuardIT 2 + MemberProfileUpdateIT 7，1:11），不是三模块合跑；合跑推到 R-P4 里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
