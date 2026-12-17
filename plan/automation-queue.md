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
baseline_gate: 981  # 2026-12-17 B-MT6 现跑 981（common 95 + admin 448 + search 48 + portal 364 + gateway 26，F=E=skip=0，BUILD SUCCESS / Total time 01:32 min，EXIT_CODE=0，日志 .qoder-tmp/mt6/gate-mt6.log）；较 977：本批 admin MerchantScopeScanTest +4
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批 MerchantScopeScanTest 4/4、MerchantIsolationIT 3/3、MerchantAuthIT/ProductIT/SubOrderIT/ReturnApplyIT 回归 21/21（日志 .qoder-tmp/mt6/）
baseline_mallai_pytest: 1376  # 2026-12-17 照引（本批零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
