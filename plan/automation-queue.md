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
cursor: 🟢 R-P3 已收口（会员缓存迁到组件、7/7 单测 + 3 发变异、15 条 IT、活体四条）；下一项 R-P4（状态键保护与清理，9 小批）
last_run: 2026-12-14 R-P3 会员缓存迁移（组件委托 + 七处失效核对 + 活体读数）
last_result: ✅ `UmsMemberCacheServiceImpl` 改调 `StrictCacheClient`（键 mall-dev:cache:member:<id>，删零调用的 get/setMember）；七处失效：三处接口级 @Transactional 走提交后、四处立刻；`addIntegrationAndGrowth` 两表写无事务为既有缺口（记录不改）；`UmsMemberCacheReadThroughTest` 7/7，3 发变异红（空值标记/等待/兜底删锁）；门禁 912→919（portal 339→346，其余不变，46.2 s）；受影响 IT 15/15（CommentReadAndOrderSearchIT 6 + CurrentMemberSessionGuardIT 2 + MemberProfileUpdateIT 7，1:11）；活体：键 TTL 88165 无类名、改资料后缓存变新值、登出删键、旧令牌 20 次全 401 + Com_select delta=1；探针昵称已按备份还原 NULL；pytest 1366+33 照引
next_run_hint: R-P4 从 9 小批的第 1 批起（开工清单第 6 节）：先出 Redis 实例变更单（256MB/volatile-lru/appendonly/密码 + 别项目 12,351 个无 TTL 键的影响），交用户执行、不代改；之后按 R-P4-2..9 顺序，两条 DB 改动走 D92 四步、先查重。R18 待用户裁决、不阻塞
baseline_gate: 919  # 2026-12-14 R-P3 现跑 919（common 72 + admin 430 + search 48 + portal 346 + gateway 23，F=E=skip=0，BUILD SUCCESS / 46.242 s，日志 .qoder-tmp/rp0/gate-rp3.log）；+7 = UmsMemberCacheReadThroughTest
baseline_it_combined: 650  # R-P3 跑了单模块 15 条 IT（CommentReadAndOrderSearchIT 6 + CurrentMemberSessionGuardIT 2 + MemberProfileUpdateIT 7，1:11），不是三模块合跑；合跑推到 R-P4 里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
