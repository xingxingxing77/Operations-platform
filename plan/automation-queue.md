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
cursor: 🟢 B-MT5 完成（支付、售后与退款按子单）；下一项 B-MT6 权限与数据隔离加固
last_run: 2026-12-17 B-MT5（售后按子单/明细/数量、单项与子单累计额度、refund_request_no 幂等、券/积分/成长值累计比例与失败账重试、商家售后 M5、平台仲裁 A5-02、会员申诉 P5-05、legacy 兼容）
last_result: ✅ D92 四步执行（备份 1,595,945 B、对象 109→110、数据指纹不变、新表 0 行）；审查修复 d10219b2（仲裁先提交/刷新投影/重试抢占/创建锁）；OrderRefundBySubOrderIT 4/4、RefundSideEffectFailIT 2/2、MerchantReturnApplyIT 3/3、旧链路/门户回归 26/26、OmsReturnApplyGuardIT 8/8、OrderSplitLifecycleIT 8/8；变异三发红后还原；门禁 977 全绿；Docker 测试完已停
next_run_hint: B-MT6 权限与数据隔离加固：@MerchantScoped 全面生效、商家接口逐项归属过滤核对、只读扫描阳性对照（故意放无过滤接口必须报出）、跨商家负向集成测试、商家操作审计日志；先读 方案/01 与 商家维度与多租户/01-实施流程与批次.md MT6
baseline_gate: 977  # 2026-12-17 B-MT5 审查修复后现跑 977（common 95 + admin 444 + search 48 + portal 364 + gateway 26，F=E=skip=0，BUILD SUCCESS / Total time 01:08 min，EXIT_CODE=0，日志 .qoder-tmp/mt5/gate-reviewfix-final.log）；较 972：本批 common RefundQuotaGuardTest +5
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批 MT5 OrderRefundBySubOrderIT 4/4、RefundSideEffectFailIT 2/2、MerchantReturnApplyIT 3/3、旧退款/门户回归 26/26、OmsReturnApplyGuardIT 8/8、MT4 回归 OrderSplitLifecycleIT 8/8（日志 .qoder-tmp/mt5/）
baseline_mallai_pytest: 1376  # 2026-12-17 照引（本批零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
