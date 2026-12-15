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
cursor: 🟢 B-MT1 完成（商家主数据与账号）；下一项 B-MT2 商品与库存加商家
last_run: 2026-12-15 B-MT1（D92 建 ums_merchant/ums_merchant_user + ums_menu.realm；商家登录/拦截器/跨面 403/平台审核禁用；MerchantAuthIT 8/8 + 变异）
last_result: ✅ D92 四步执行（备份 1,588,307 B、对象 106→108、存量零变化）；MerchantAuthIT 8/8、AdminAuthGuardIT 9/9、GatewayAuthFilterTest 11/11 + MerchantRouteConfigTest 1/1；变异摘状态校验红后还原 8/8；门禁 949→952（gateway +3），pytest 1376 照引
next_run_hint: B-MT2 商品与库存加商家：pms_product.merchant_id / pms_sku_stock 索引（D92）、商家商品/库存 CRUD 归属过滤、平台看全部、换商家限制、ES merchantId/merchantName、种子同步与逐接口负向测试；开工先读 方案/商家维度与多租户/specs/接口清单与测试矩阵.md §2.2 与 01-实施流程与批次.md MT2。
baseline_gate: 952  # 2026-12-15 B-MT1 现跑 952（common 90 + admin 433 + search 48 + portal 355 + gateway 26，F=E=skip=0，BUILD SUCCESS / 52.337 s，EXIT_CODE=0，日志 .qoder-tmp/mt1/gate.log）；+3 = gateway GatewayAuthFilterTest 2 个跨面用例 + MerchantRouteConfigTest 1
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批单类 MerchantAuthIT 8/8（EXIT_CODE=0，1:39，.qoder-tmp/mt1/merchant-auth-it-restored.log）、回归 AdminAuthGuardIT 9/9（.qoder-tmp/mt1/admin-auth-guard-it.log）
baseline_mallai_pytest: 1376  # 2026-12-15 照引（F-R18 零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
