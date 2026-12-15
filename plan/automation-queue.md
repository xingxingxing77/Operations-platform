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
cursor: 🟢 F-R18 完成（报障回读移到提交前）；下一项 B-MT0 设计与规则定稿
last_run: 2026-12-15 F-R18（OpsIncidentService.report 回读移到 commit() 前 + 单元/连库判据 + 变异）
last_result: ✅ 报障回读在提交前（同一事务），回读失败整笔回滚返回 WRITE_FAILED；OpsWriteTransactionRuntimeTest 7/7、连库 OpsIncidentWriteIT 11/11（触发器造回读为空 + 阳性对照）；变异挪回提交后 2 红、还原绿；门禁 948→949（admin 433），pytest 1376 照引
next_run_hint: B-MT0 设计与规则定稿（纯文档）：6 条原始决策落 docs/decisions.md、补 4 组规则、DDL 草案登记 docs/database/schema-changes.md（只登记不执行）、金额分摊/状态投影/迁移切换三份规格、未来结算输入说明与三店混购逐项演算、接口清单与测试矩阵；零业务代码零 DDL。
baseline_gate: 949  # 2026-12-15 F-R18 现跑 949（common 90 + admin 433 + search 48 + portal 355 + gateway 23，F=E=skip=0，BUILD SUCCESS / 45.739 s，EXIT_CODE=0，日志 .qoder-tmp/fr18-gate.log）；+1 = admin OpsWriteTransactionRuntimeTest 6→7
baseline_it_combined: 650  # 三模块合跑未重跑；单类 OpsIncidentWriteIT 11/11（EXIT_CODE=0，52.99 s，.qoder-tmp/fr18-it.log）；合跑推到 B-MT0 后节点或里程碑
baseline_mallai_pytest: 1376  # 2026-12-15 照引（F-R18 零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
