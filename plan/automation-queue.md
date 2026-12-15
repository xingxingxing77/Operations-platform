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
cursor: 🟢 R-P4 全部 9 小批完成；2026-12-15 裁定 R-P7 做、新增 R-P8 Redis 内存告警与 F-R18 回读前移；下一项 R-P8（排在 R-P5 之前）
last_run: 2026-12-15 R-P4-5~R-P4-9（状态键结论表、权限路径表改文字、收紧序列化与 sa-token 模板、清理核查、静态检查与删死配置/秒杀订单缓存）
last_result: ✅ R-P4-5 状态键表写入 cache-guard §8（秒杀余量自愈照引 SeckillConcurrencyIT）；R-P4-6 权限路径表后台/网关改 StringRedisTemplate 只存文字，活体网关登录 + /mall-admin/brand/list 200、哈希 32 项无引号；R-P4-7 BaseRedisConfig 换 BasicPolymorphicTypeValidator 只放行 com.dev.mall.，守卫测试+变异红；核对 sa-token 模板发现默认放行任意类并新增 SaTokenJsonGuardConfig 白名单（测试+变异红、活体会话正常）；R-P4-8 10 号库旧类名键 0 无需删、README 改只清本项目前缀、过期注释 R-P0 已改；R-P4-9 删 RedisCacheManager/@EnableCaching、删秒杀订单缓存、新增 StaticCacheGuardTest 4/4（阳性对照）；门禁 928→936（common 72→80，1:03，EXIT_CODE=0）；秒杀 IT 33/33（2:09）
next_run_hint: R-P5：重写 `docs/backend/cache-guard.md`（§2/§3 旧实现已被 R-P2/R-P3 取代，现结构=两个身份缓存/信封/锁与空值标记/键分级表/参数/指标名/已知边界/判据与变异）；决策登记（先 grep -n "^## D" 数号）；docs/README.md 索引同步；收口五件套。R18 待用户裁决、不阻塞
baseline_gate: 936  # 2026-12-15 R-P4-5~9 现跑 936（common 80 + admin 430 + search 48 + portal 355 + gateway 23，F=E=skip=0，BUILD SUCCESS / 1:03 min，EXIT_CODE=0，日志 .qoder-tmp/rp0/gate-rp4-final.log）；+8 = RedisSerializerGuardTest 2 + SaTokenJsonGuardTest 2 + StaticCacheGuardTest 4
baseline_it_combined: 650  # R-P4-5~9 跑单类 IT：SeckillConcurrencyIT 27 + SeckillDisabledIT 1 + SeckillScheduledAndMqIT 5 = 33（2:09，日志 .qoder-tmp/rp0/rp4-9-seckill-it.log）；R-P4-4 OrderCalcAndIdempotencyIT 23/23；合跑推到 R-P5 或里程碑节点
baseline_mallai_pytest: 1366  # 2026-12-14 审查补强复跑 1366 passed + 33 skipped / 79.16 s，同值（零 Python 改动）；登记见 docs/decisions.md 的 D117
