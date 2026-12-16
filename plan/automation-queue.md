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
cursor: 🟢 B-MT3 完成（购物车与结算分组）；下一项 B-MT4 下单拆单与子单履约
last_run: 2026-12-16 B-MT3（D92 oms_cart_item.merchant_id + idx_member_merchant；加购快照归属、/cart/grouped 分组、结算 merchantGroups、归属变化拒单）
last_result: ✅ D92 四步执行（备份 1,591,636 B、160 行内容 md5 不变）；MerchantCartSettlementIT 3/3（红→绿、审查修复后 3/3）、OrderCalcAndIdempotencyIT 25/25、OrderDiscountCouponIT 2/2（合计 30/30）；变异两发红后还原；门禁 952 持平（审查修复后当前工作区全绿 963，含并行会话未提交 admin 改动）+ 拒单释放 pending 幂等占位（审查修复 9ae898e2）
next_run_hint: B-MT4 下单拆单与子单履约：新表 oms_sub_order + oms_order_item.sub_order_id（D92）、1 父单 + N 子单、六项金额逐分守恒、父单状态由子单汇总、取消/超时父子联动、幂等不破；先读 方案/商家维度与多租户/01-实施流程与批次.md MT4 与 specs/金额分摊规格.md、状态投影规格.md
baseline_gate: 952  # 2026-12-15 B-MT1 现跑 952（common 90 + admin 433 + search 48 + portal 355 + gateway 26，F=E=skip=0，BUILD SUCCESS / 52.337 s，EXIT_CODE=0，日志 .qoder-tmp/mt1/gate.log）；+3 = gateway GatewayAuthFilterTest 2 个跨面用例 + MerchantRouteConfigTest 1
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批单类 MerchantProductIT 6/6、PortalProductMerchantIT 2/2、SearchEsChainIT 相关 2/2、回归 29/29+5/5（日志 .qoder-tmp/mt2/）
baseline_mallai_pytest: 1376  # 2026-12-15 照引（F-R18 零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
