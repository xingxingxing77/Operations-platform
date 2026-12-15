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
cursor: 🟡 R-P4 进行中（3/9：变更单等用户执行、计数恢复、唯一索引已完成）；下一批 R-P4-4 下单请求号列 + 唯一约束（D92 四步）
last_run: 2026-12-15 R-P4-3 订单号唯一索引（D92 四步 + IT 判据）
last_result: ✅ 先查重：152 行、0 重复、0 NULL/空；D92：备份 1,586,478 B（SHA-256 B9AF42…，104 CREATE TABLE、Dump completed）→ 登记第 41 行与 upgrade-order-sn-unique.sql → ALTER 返回 0 → 结构 information_schema 现证 uk_order_sn NON_UNIQUE=0、数据行数/摘要前后一致（152 / 9c209f…）、对象 106 不变；新 IT OrderSnUniqueIT 2/2 绿（重复被拒、不同可入）；门禁 927 照引（无主代码改动）
next_run_hint: R-P4-4：(c) `oms_order` 加 `submit_request_no varchar(64) NULL`，唯一索引 `(member_id, submit_request_no)`，下单时写入 `X-Mall-Order-Idem` 原值（只允许 KEY_SHAPE 字符；H5 不带为 NULL）；模型/映射 XML 同步加字段；先查现有数据（新列无历史值）；D92 四步（当场备份 → 登记 → 执行 → 两栏验证）；新列无历史值故无重复可查，唯一索引允许多个 NULL。之后 R-P4-5..9。R18 待用户裁决、不阻塞
baseline_gate: 927  # 2026-12-15 R-P4-2 现跑 927（common 72 + admin 430 + search 48 + portal 354 + gateway 23，F=E=skip=0，BUILD SUCCESS / 54.701 s，EXIT_CODE=0，日志 .qoder-tmp/rp0/gate-rp4-2.log）；R-P4-3 无主代码改动照引
baseline_it_combined: 650  # R-P4-2 跑了单模块 48 条 IT（OrderCalcAndIdempotencyIT 21 + SeckillConcurrencyIT 27，2:07）；R-P4-3 加单类 IT OrderSnUniqueIT 2/2；合跑推到 R-P4 里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
