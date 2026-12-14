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
cursor: 🟢 R-P0 已收口（会话落 db10 实测、三读一致、Redis 不可用已是明确文案、三条新建议维持不采用）；下一项 R-P1（mall-common 共享严格缓存组件）
last_run: 2026-12-14 R-P0 盘点与拍板（原生 Redis 只读探针 + 两次登录会话落库 + Redis 指死口实测）
last_result: ✅ 三读 maxmemory=0 / noeviction / appendonly=no 与 12-12 逐项一致（db10 20 键）；登录 admin=test + member=b1probea 后 db10 20→24 键、新增 4 枚 Authorization:login|memberLogin:*、db0 satoken=0 ⇒ 会话在 db10，application.yml:198 注释已改；portal 指死口后带令牌 = code:500「服务暂时不可用」（0.16 s），无令牌仍 401、公共口正常 ⇒ R-P4 无需改文案；三条新建议维持方案总览 4.9 不采用；零代码（仅注释），门禁 893 / pytest 1366+33 照引
next_run_hint: R-P1：mall-common 新增 cache 包（信封、严格读取、锁+令牌释放、回源名额 32 满了直查库并告警、事务提交后失效、按业务名指标、不写类名）；12 条判据 + 6 发变异；动过 mall-common 后先停下游 JVM 再 mvn -o install -pl mall-common,mall-mbg。R18 待用户裁决、不阻塞
baseline_gate: 893  # R-P0 为零代码批（仅 yml 注释）照引；上一枪 2026-12-14 审查补强现跑 893（common 54 + admin 429 + search 48 + portal 339 + gateway 23，F=E=skip=0，BUILD SUCCESS，日志 .qoder-tmp/fp3fix/gate7.log）；+11 = 事务运行时 6 + 快照 4 + 预检 1
baseline_it_combined: 650  # R-P0 未跑（零代码）；上一枪 41 条定向连库 IT（R15 1 + 预检 7 + 事件/诊断 33）不是三模块合跑；合跑推到 R-P1/R-P2 有代码改动或里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
