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
cursor: 🟢 B-MT6 完成（权限与数据隔离加固）；下一项 B-MT7 前端两仓
last_run: 2026-12-17 B-MT6（@MerchantScoped 真闸门 + 启动期契约 MerchantScopeContract + @PlatformOnly + 清单 22 条静态扫描阳性对照 + 商家操作审计表 ums_merchant_audit_log 与平台读口 GET /admin/merchant/audit）
last_result: ✅ D92 四步执行（备份 1,599,123 B、对象 110→111、数据指纹不变、新表 ums_merchant_audit_log 8 列 0 行）；MerchantScopeScanTest 4/4、MerchantIsolationIT 3/3（清单 22 条全量负向 404/403）、MerchantAuthIT/ProductIT/SubOrderIT/ReturnApplyIT 回归 21/21、变异摘 requireOwned 红后还原；门禁 981 全绿（admin 444→448）；Docker 测试完已停、原生 MySQL 已停
next_run_hint: B-MT7 前端两仓（本仓只做后端；前端在 E:\java-agent\mall-agent-web 与 E:\java-agent\mall-admin-web，按 B-MT1~B-MT5 接口批次并行）；随后 B-MT8 存量迁移与全量回归（依赖 B-MT1~B-MT7）；先读 方案/01 与 商家维度与多租户/01-实施流程与批次.md MT7/MT8
baseline_gate: 981  # 2026-12-17 B-MT6 现跑 981（common 95 + admin 448 + search 48 + portal 364 + gateway 26，F=E=skip=0，BUILD SUCCESS / Total time 01:32 min，EXIT_CODE=0，日志 .qoder-tmp/mt6/gate-mt6.log）；较 977：本批 admin MerchantScopeScanTest +4
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批 MerchantScopeScanTest 4/4、MerchantIsolationIT 3/3、MerchantAuthIT/ProductIT/SubOrderIT/ReturnApplyIT 回归 21/21（日志 .qoder-tmp/mt6/）
baseline_mallai_pytest: 1376  # 2026-12-17 照引（本批零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
