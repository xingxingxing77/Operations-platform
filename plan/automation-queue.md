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
cursor: 🟢 R-P2 已收口（后台缓存迁到组件、7/7 单测、14 条受影响 IT、活体四条）；下一项 R-P3（会员缓存迁移）
last_run: 2026-12-14 R-P2 后台用户缓存迁移（组件委托 + 失效挂提交后 + 活体读数）
last_result: ✅ `UmsAdminCacheServiceImpl` 改调 `StrictCacheClient`（键 mall-dev:cache:admin:<id>，旧"finally 删锁"缺陷消失）；四处失效调用点均无 @Transactional，统一 invalidateAfterCommit；`UmsAdminCacheReadThroughTest` 7/7（原 6 条经组件 + 新"别人的锁不碰"），变异"兜底删锁"→⑦红；门禁 911→912（common 72 + admin 430 + search 48 + portal 339 + gateway 23，F=E=skip=0，39.9 s）；受影响 IT AdminAuthGuardIT 9 + AdminSessionGuardIT 5 全绿（2:24）；活体：新键 TTL 93840、无类名、锁出现又消失、改资料/登出删键；第 5 条活体不可达标 ⚪；Docker 按用户指示重启后恢复 27.5.1；pytest 1366+33 照引
next_run_hint: R-P3：会员缓存 `UmsMemberCacheServiceImpl` 接组件（空值标记/互斥/抖动），`getCurrentMember()` 改走组件，`UmsMemberServiceImpl` 七处 delMember（:327/:384/:552/:586/:754/:784/:914）逐处核对事务；与后台同形判据 + 至少三发变异；受影响 IT 挑两三类（会员登录/资料/订单列表）；活体四条（键出现、改资料删键、注销后旧令牌 401、注销后连打 20 次不查库 20 次）。动过 mall-common 先 install。R18 待用户裁决、不阻塞
baseline_gate: 912  # 2026-12-14 R-P2 现跑 912（common 72 + admin 430 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 39.864 s，日志 .qoder-tmp/rp0/gate-rp2.log）；+1 = UmsAdminCacheReadThroughTest 6→7
baseline_it_combined: 650  # R-P2 跑了单模块 14 条 IT（AdminAuthGuardIT 9 + AdminSessionGuardIT 5，2:24），不是三模块合跑；合跑推到 R-P3 或里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
