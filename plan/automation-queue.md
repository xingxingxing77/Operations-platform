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
cursor: 🟡 R-P4 进行中（4/9 完成：R-P4-1 已执行、计数恢复、唯一索引、请求号列+唯一约束）；下一批 R-P4-5 秒杀余量自愈测试 + 状态键结论表
last_run: 2026-12-15 R-P4-4 下单请求号列 + 唯一约束（D92 四步 + 下单接线 + IT）
last_result: ✅ D92：备份 1,586,520 B（SHA-256 4DA176…）→ 登记第 42 行与 upgrade-order-submit-request-no.sql → ALTER 返回 0 → 列 varchar(64) NULL 与 uk_member_submit_request_no (member_id, submit_request_no) 在位、152 行摘要不变、新列非空 0；OmsOrder 模型/XML/PortalOrderDao 同步；下单把 X-Mall-Order-Idem 落列（H5 为 NULL），Redis 键丢失先回头查库回首单，并发撞请求号唯一键回滚报重复提交；OrderSnSequence 只在撞 uk_order_sn 时补计数重试；OrderCalcAndIdempotencyIT 23/23（新增重放无 Redis、并发同号、H5 列 NULL），OrderSnSequenceTest 7/7；门禁 927→928（portal 354→355，46.005 s，EXIT_CODE=0）
next_run_hint: R-P4-5：(d)(e)——先查现有秒杀测试有没有覆盖"余量键不在时按场次量 − 已占用 校准"（`SeckillSessionService.java:140-158`），没有就补一条单元判据（余量键不在、库里已占用 3 → 回写余量=场次量−3、不超卖）；(e) 状态键结论表写进 `docs/backend/cache-guard.md`（订单号计数器/防重复标记/秒杀余量/通行证/登录会话/验证码与找回凭据/登录限流计数各一行，写清丢失或被淘汰后怎样）。之后 R-P4-6..9。R18 待用户裁决、不阻塞
baseline_gate: 928  # 2026-12-15 R-P4-4 现跑 928（common 72 + admin 430 + search 48 + portal 355 + gateway 23，F=E=skip=0，BUILD SUCCESS / 46.005 s，EXIT_CODE=0，日志 .qoder-tmp/rp0/gate-rp4-4b.log）；+1 = OrderSnSequenceTest 6→7
baseline_it_combined: 650  # R-P4-4 跑单类 IT OrderCalcAndIdempotencyIT 23/23（1:32）；R-P4-3 OrderSnUniqueIT 2/2；合跑推到 R-P4 里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
