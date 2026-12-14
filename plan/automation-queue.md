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
cursor: 🟢 R-P1 已收口（12 条判据全绿、6 发变异各红、门禁 906）；下一项 R-P2（后台用户缓存迁移到组件）
last_run: 2026-12-14 R-P1 共享严格缓存组件（mall-common 新增 cache 包 + 判据 + 变异）
last_result: ✅ `StrictCacheClientTest` 13/13（①~⑥、⑧~⑫）+ `StrictCacheClientLockIT` 1/1（⑦，真 Redis 临时实例 6399）；6 发变异各红（M6 抓出判据⑨样本用 record 恒真，已改非 final 类）；门禁 893→906（common 67 + admin 429 + search 48 + portal 339 + gateway 23，F=E=skip=0，36.7 s）；install -pl mall-common,mall-mbg 通过；pytest 1366+33 照引（零 Python 改动）
next_run_hint: R-P2：`UmsAdminCacheServiceImpl` 改调 `StrictCacheClient`（键前缀 `mall-dev:cache:admin:<id>`），修"释放锁不认人"，`UmsAdminServiceImpl` 四处失效逐处核对事务改 `invalidateAfterCommit`；原 6 条判据保留 + 新增"只删自己的锁"；活体五条（D 档起 admin，用完停净）。动过 mall-common 先 install。R18 待用户裁决、不阻塞
baseline_gate: 906  # 2026-12-14 R-P1 现跑 906（common 67 + admin 429 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS / 36.700 s，日志 .qoder-tmp/rp0/gate-rp1.log）；+13 = StrictCacheClientTest 13（IT 不在门禁内）
baseline_it_combined: 650  # R-P0/R-P1 未跑三模块合跑（R-P1 只跑了单类 IT 1 条 + 单类单测）；合跑推到 R-P2/R-P3 有迁移改动或里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
