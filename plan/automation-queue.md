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
cursor: 🟢 B-MT2 完成（商品与库存加商家）；下一项 B-MT3 购物车与结算分组
last_run: 2026-12-16 B-MT2（D92 pms_product.merchant_id + 2 索引；商家商品/SKU 隔离、换商家保护、上传前缀、门户/搜索店名）
last_result: ✅ D92 四步执行（备份 1,591,386 B、存量 38/97 行零变化）；MerchantProductIT 6/6、PortalProductMerchantIT 2/2、SearchEsChainIT 店名 1/1、回归 29/29+5/5；变异摘 merchant_id 条件红后还原 6/6；门禁 952 持平；审查修复 72aa75c9（拆上传前缀/事务归属锁/状态码/店名回退）后 MerchantProductIT 8/8+MercAuthIT 8/8+搜索 1/1，pytest 1376 照引
next_run_hint: B-MT3 购物车与结算分组：oms_cart_item.merchant_id（D92）、加购快照归属、购物车/结算按商家分组、结算重校验商品当前归属（不一致拒绝）、平台券分摊留 MT4；先读 方案/商家维度与多租户/01-实施流程与批次.md MT3 与 specs/接口清单与测试矩阵.md §2.5
baseline_gate: 952  # 2026-12-15 B-MT1 现跑 952（common 90 + admin 433 + search 48 + portal 355 + gateway 26，F=E=skip=0，BUILD SUCCESS / 52.337 s，EXIT_CODE=0，日志 .qoder-tmp/mt1/gate.log）；+3 = gateway GatewayAuthFilterTest 2 个跨面用例 + MerchantRouteConfigTest 1
baseline_it_combined: 650  # 三模块合跑未重跑（照引）；本批单类 MerchantProductIT 6/6、PortalProductMerchantIT 2/2、SearchEsChainIT 相关 2/2、回归 29/29+5/5（日志 .qoder-tmp/mt2/）
baseline_mallai_pytest: 1376  # 2026-12-15 照引（F-R18 零 Python 改动）；上次全量 1376 passed + 33 skipped / 81.64 s，日志 .qoder-tmp/rp7/pytest-full.log
