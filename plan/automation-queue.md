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
cursor: 🟢 B-MT4 完成（下单拆单与子单履约）；下一项 B-MT5 支付、售后与退款按子单
last_run: 2026-12-16 B-MT4（D92 oms_sub_order + oms_order_item.sub_order_id；1 父 + N 子六项守恒、父单状态投影、整父单取消/超时联动、按子单发货与确认收货、自动确认售后阻断、存量兼容）
last_result: ✅ D92 四步执行（备份 1,592,085 B、186/152/160 行业务指纹不变、新表 0 行）；OrderSplitServiceTest 9/9、OrderSplitLifecycleIT 8/8、MerchantSubOrderIT 2/2、旧链路回归 32/32；变异三发红后还原；审查修复 {FIXHASH}（零权重尾差/负实付/ApiException/分位对齐/支付和校验/legacy 发货守卫）后复跑 8/8+2/2；门禁 972 全绿（含并行 admin +11）；Docker 测试完已停
next_run_hint: B-MT5 支付、售后与退款按子单：paySuccess 后子单 0→1（MT4 已占位）、按子单/订单明细/退货数量发起售后、单项与子单累计退款额度、券/积分/成长值冲销与失败账重试、商家处理自己子单售后与平台仲裁、存量退款旧路径兼容；先读 方案/商家维度与多租户/01-实施流程与批次.md MT5 与 specs/金额分摊规格.md §5、接口清单与测试矩阵.md §2.4/§2.6
baseline_gate: 972  # 2026-12-16 B-MT4 审查修复后现跑 972（common 90 + admin 444 + search 48 + portal 364 + gateway 26，F=E=skip=0，BUILD SUCCESS / 46.367 s，EXIT_CODE=0，日志 .qoder-tmp/mt4/gate-reviewfix.log；初跑 969 见 gate-mt4.log）；较 952：本批 portal OrderSplitServiceTest +9（含审查补测 3）、并行会话已提交 admin OpsHttpErrorRate 相关 +11（433→444）
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批 OrderSplitLifecycleIT 8/8、MerchantSubOrderIT 2/2、旧链路回归 OrderCalcAndIdempotencyIT 25/25+OrderDiscountCouponIT 2/2+ConfirmReceiveOrderCasIT 5/5（日志 .qoder-tmp/mt4/）
baseline_mallai_pytest: 1376  # 2026-12-16 照引（本批零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
