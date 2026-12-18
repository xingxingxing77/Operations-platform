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
cursor: 🟡 B-MT7 前端两仓：两仓代码与各自构建/类型/改动文件 lint/单测已过（mall-admin-web f3cf871 / mall-agent-web fc805cc+1023d7c），待真后端浏览器端到端与关键页真接口契约联调后打勾
last_run: 2026-12-17 B-MT7 前端两仓（商家后台 8 页 + 平台商家管理/审计/全量订单/全量售后仲裁 + 买家端按商家分组购物车/结算/子单订单/按子单售后与申诉/店名展示；界面原型 03-界面原型.html 已入库；跨仓未触碰 mall-admin-web/方案 与 MallOps 文件）
last_result: 🟡 mall-admin-web f3cf871（type-check 0、build-only 0 且 error 0、改动文件 eslint 0、关键单测 65/65；既有 ops 2 条 vitest 与 no-plaintext 1 条 node 失败属 MallOps/其他会话工作区未动）；mall-agent-web fc805cc+1023d7c（type-check 0、build 0 且 error 0、改动文件 eslint 0、test:unit 80 文件 643/643）；剩余：真后端端到端 7 条验收与关键页面真接口契约测试
next_run_hint: B-MT7 收尾：按任务栏验收 1~7 起真后端做浏览器级端到端（商家登录只看自己商品/子单、三店混购结算 3 组与订单 3 子单、商家 A 发货不影响 B、退子单 A 不影响 B/C、平台仲裁）并补关键页真接口契约测试；完成后打勾推进 B-MT8（依赖 B-MT1~B-MT7）；先读 方案/01 与 商家维度与多租户/02-前端设计方案.md §8
baseline_gate: 1041  # 2026-12-18 B-MT8 全量复跑 1041 绿（common 95 + admin 508 + search 48 + portal 364 + gateway 26，F=E=skip=0，BUILD SUCCESS / 51.883 s，EXIT_CODE=0，日志 .qoder-tmp/mt8/gate-after-mt8.log）；较 981：此前 E/W/X/T 等批次新增单测（admin 448→508）
baseline_it_combined: 767  # 2026-12-18 B-MT8 三模块全量 IT 复跑：admin 347 + search 6 + portal 414 = 767 全绿（admin/search 来自三模块全量合跑 .qoder-tmp/mt8/it-combined.log；portal 414/414 为修复 3 个既有 IT 前提后的全量复跑 .qoder-tmp/mt8/it-portal-rerun.log；B-MT7/B-MT8 新增 RefundChannelLocalIT+1、LegacyBackfilledOrderIT+3 等）
baseline_mallai_pytest: 1411  # 2026-12-18 B-MT8 全量：1411 passed, 34 skipped / 100.79 s（清代理、--ignore=tests/test_ops_cloud_eval.py，EXIT 0，日志 .qoder-tmp/mt8/pytest-full.log）；较 1376：此前批次累计新增 Python 用例
