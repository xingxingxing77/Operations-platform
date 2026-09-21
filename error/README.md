# error/ 目录约定

用户在 2026-09-20 要求：**开发过程中出现但没有解决的问题，一律记录在本目录，写成 md 文档，必须带时间与出现在哪个开发阶段。**

- 文件名：`YYYY-MM-DD-<阶段>-<一句话主题>.md`
- 每份固定四段：**现象** / **已排除的原因（含实测命令与输出）** / **当前最可能的怀疑** / **需要谁做什么才能继续**
- 「已排除的原因」这一节是本目录的重点：只有把查过并否掉的路写下来，下一次才不必重复排查。
- 问题解决后**不删文件**，在文末追加「✅ 已解决：时间、提交号、根因、修法」，保留完整脉络。
- 与 `logs/` 的分工：`logs/` 记一次开发会话的全过程（含已解决的），本目录只记**卡住没解决**的。

| 文件 | 阶段 | 状态 |
|---|---|---|
| `2026-09-20-Q5前-mp-weixin-appLaunch-timeout.md` | 阶段五/六之间（Q4 跨端补验） | ✅ 已解决（21:4x）：根因是 appid 不匹配 + IDE 编译缓存不失效 + `uni build` 默认 production 模式；**并实测出小程序 `rich-text` 不支持中文斜体**，高亮可辨性已改由颜色承担 |
| `2026-09-21-BUG-B3后-秒杀额度与取消链路缺口.md` | 阶段 0 · BUG-B3 收口后 | 🔴 **四条**：① 秒杀**活动额度无人看守**（实测把 Redis 余量灌成 9999 就能建成订单，全链路无「值 ≤ 场次量」校验，业务侧写入不走 admin 那把 CAS）；② 取消主队列无 DLX（实测两条队列 arguments 都是 `[]`），加 DLX 要删队列重建 = 运维窗口；③ `T-19` 取消后能否重买 = 业务口径；④ 直连绕过网关的裸 500 根因在共用入口 `getCurrentMember()`，归 B6/B2 一起做。已排除：「TTL 退化会超卖普通库存」（DB 守卫挡住）、「消息丢了订单永久卡住」（秒杀有 60s 兜底扫描且实测有效 —— 但普通订单没有） |
| `2026-09-21-BUG-B4后-库存守卫与统一步验欠账.md` | 阶段 0 · BUG-B4 收口后（`deferred-batch-verify` 第一批） | 🟡 **五条欠账**：① `updateSkuStock`/`releaseSkuStockLock` 的 WHERE 仍无守卫（现网种子数据即证据：`pms_sku_stock` sku 98 `lock_stock=-24`、102 `-8`）—— 加 `lock_stock >= qty` 会把重复释放从「静默写负」变成「静默跳过」，须与 `paymentIdempotentGuard` 一起设计成带释放记录的 CAS（**新表 DDL 需批准**）；② 领券**每人限领**仍靠同请求快照 `countByExample`，并发同一会员可领 2 张（名额池已守，超发的是个人维度）⇒ 要 `sms_coupon_history` 唯一约束（**DDL 需批准**）；③ `PmsProductServiceImpl.update` 无 `@Transactional`，八表「先删后插」原子性缺口仍在（本批只把校验提到第一个写操作前）；④ `getCurrentMember()` 匿名到达仍 NPE（B3「别踩⑤」禁止收敛共享入口）；⑤ **B4 八条判据 + B1/B3 全量回归一条都没跑**，判据已落成队列的「统一步验清单」表格。另记两条非缺陷事实：`@CacheException` **无对应切面**（装饰性，别当异常已吞）；验证码限频以手机号为键 ⇒ 免疫 XFF，但新增「免登录烧掉受害手机号当日配额」面。**待认可阈值**：`60s / 10 次·24h / 5 次失败`、`pageSize 100 / ids 200 / SKU 100` |
| `2026-09-21-BUG-B5后-ES同步与直连鉴权面.md` | 阶段 0 · BUG-B5 收口后 | 🟡 **五条欠账 + 一条已排除的假缺陷**：① **ES 与 DB 完全不联动**（`grep "esProduct\|importAll\|mall-search" mall-admin/src/main/java` → 0 命中），要用户在三档里选：手工 `importAll` / 写操作后同步单条（**Feign 走直连不经网关 ⇒ 被调方要先有鉴权形态**）/ MQ 事件；② 网关白名单里的 `/mall-admin/minio/upload` **仓库已删、运行时未删** —— 生效副本在 Nacos 且属既有键修改，**需批准同步**，批准前线上仍可匿名上传；③ 直连 `:8081` 的**写侧**未实测（读侧 09-20 已实测通，B2 的 Q-04 证明入站规则是按端口逐个配的），随 T-13 一起定；④ 热搜**按会员限频做不了**（本服务无 sa-token 依赖、无可信身份头），前置仍是 `trusted-proxies`（D27）；⑤ `search.hotword.blocklist` 只有接缝、**词表为空**，要业务给。**已排除**：「`OssServiceImpl.policy()` 泄露凭据」—— 回的是 PostObject 协议必需的 `AccessKeyId`，`SecretKey` 不出服务端 |
| `2026-09-21-BUG-B2后-后台暴露面与密钥轮换.md` | 阶段 0 · BUG-B2 收口后 | 🔴 **四条待用户/运维**：① 后台服务绑 `0.0.0.0:8080` 实测经两个网卡地址可直连且业务层零鉴权（根治三选一，都会改变现网可用性）；② sa-token 密钥轮换 + 历史清理（不可逆，已实测该常量确实是后台 JWT 的签名密钥，但离线伪造三种做法全 401）；③ 打开权限收紧开关的前置是补 6 条 `ums_resource` 登记，且需给「规则表被清空」留一条不被该开关保护的恢复入口（实测自锁过一次）；④ `loggers` 匿名可写是否继续保留。已排除：「portal 也敞着」（是被 Windows 防火墙挡的）、「`/admin/register` 是漏洞」（早已有 dev 开关）、「CORS 的问题是双 ACAO」（从未同时出现两个） |
| `2026-09-21-BUG-B1后-dev端点门控与超时取消链路.md` | 阶段 0 · BUG-B1 收口后 | 🔴 **三条未决**：① 门控后 **prod 没有任何超时取消入口**（定时器 `@Component` 是注释的）→ 待付订单长期占 `lock_stock`，需业务二选一；② `mall.order.cancel.ttl` **混档 TTL 队首阻塞**（实测：60s 消息排在 120min 后不到期）；③ `cancelOrder` 第二层与三条「已修未实测」只能等 Q5-B6 |
# error/ 目录约定

用户在 2026-09-20 要求：**开发过程中出现但没有解决的问题，一律记录在本目录，写成 md 文档，必须带时间与出现在哪个开发阶段。**

- 文件名：`YYYY-MM-DD-<阶段>-<一句话主题>.md`
- 每份固定四段：**现象** / **已排除的原因（含实测命令与输出）** / **当前最可能的怀疑** / **需要谁做什么才能继续**
- 「已排除的原因」这一节是本目录的重点：只有把查过并否掉的路写下来，下一次才不必重复排查。
- 问题解决后**不删文件**，在文末追加「✅ 已解决：时间、提交号、根因、修法」，保留完整脉络。
- 与 `logs/` 的分工：`logs/` 记一次开发会话的全过程（含已解决的），本目录只记**卡住没解决**的。

| 文件 | 阶段 | 状态 |
|---|---|---|
| `2026-09-20-Q5前-mp-weixin-appLaunch-timeout.md` | 阶段五/六之间（Q4 跨端补验） | ✅ 已解决（21:4x）：根因是 appid 不匹配 + IDE 编译缓存不失效 + `uni build` 默认 production 模式；**并实测出小程序 `rich-text` 不支持中文斜体**，高亮可辨性已改由颜色承担 |
| `2026-09-21-BUG-B6后-未兜底异常与搜索侧无日志.md` | 阶段 0 · BUG-B6 收口后（**阶段 0 最后一批**） | 🟡 **四件交用户 + 一条断网面**：① 未知异常要不要统一转 body 码 —— 要则先定「404/405/400 是否保留 HTTP 语义」并**逐类登记**（catch-all 会推翻 B1 已实测的 404 判据）；② `mall-search` 至今**没有请求日志切面**（只扫自己的包），开/不开都要个明确答复；③ 日志 root level 仍是 `DEBUG` + `logs/java/` 保留策略未定；④ 脱敏是穷举表，**新增凭据字段名会漏网**（长期形状 = 字段级 `@SensitiveField` 或「凭据只进专用 DTO」）。已排除：「sa-token 异常可在 mall-common 统一兜」（common 的 pom 里没有 sa-token，编译不过）、「切点直接放宽到 `seckill.*.*(..)`」（会把 MQ/定时线程卷进假定有 HTTP 上下文的切面）。**另记阶段 0 出门条件的真实达成度**：B1~B3 的 18 条判据**一条都没进回归网**，B4~B6 只落了 5 条纯 JVM 断言 |
| `2026-09-21-统一步验轮-数据损坏与两条启动阻塞.md` | 阶段 0 收口后 · **统一步验第一轮**（真起环境） | ◐ **两件当场解决、三件未解决**：✅ 数据恢复（我用最小 payload 打 `product/update/27` 触发「先删后插」删掉 3 SKU + 5 属性值 + 1 满减 + 2 阶梯，已按 `mall.sql` 原文字节级回灌并回读核对，98 的 `stock` 保留损坏前 85）；✅ 两条启动阻塞已修并实测（mall-common 的 servlet 专用 bean 打死反应式网关 → 两处 `@ConditionalOnWebApplication(SERVLET)`）。🟡 **未解决交用户/下一轮**：① `T-42`（`product/update` 的部分 payload 静默删行 + `update()` 无事务）**未修**，修法 (a) 事务+空数组不动 / (b) diff 式 upsert 的**选型取决于「后台要不要删 SKU 的能力」**；② sa-token 继续用 `StpLogicJwtForSimple` 还是换 `Stateless` —— 实测 Simple 下**签名不参与登录判定**（换密钥后旧 token 仍 200、清 Redis 会话才 401），要不要让密钥真正承重是产品/安全口径；③ `mall-nacos` 容器 env 里 `NACOS_AUTH_TOKEN`/`NACOS_AUTH_IDENTITY_VALUE` 明文可读（当前 `NACOS_AUTH_ENABLE=false` 不参与校验），轮换还是接受由用户定。另记两条工具事实：**Nacos v3.0.3 的 v1 `GET /cs/configs` 读回旧内容**（发布判据只能看服务端 `Refresh keys changed` + 容器内文件）、**history API 410/403 拿不到"可回退版本号"**（D22 第三条只能靠本机快照+md5 替代）；`OmsPortalOrderDevOpsController:41` 丢掉 service 返回值 ⇒ 「cancelTimeOutOrder 返回值不计入已付单」这条判据不可观测。⬜ 仍欠的判据清单在本文件 §3.5 |
| `2026-09-22-Q5h轮-嵌套TestPropertySource不改属性.md` | 阶段六 Q5 步骤 4（支付回调 IT） | ✅ **三条都已当场处置并留实测**：① `@Nested` 类上的 `@TestPropertySource` **不改属性**（整场只起一个上下文，前置断言 `Expecting value to be false but was true`）⇒ 属性开关类判据一律独立顶层 `@SpringBootTest` 类；② `SeckillGuardIT` 的号段守卫是**顺序依赖**的（`SeckillConcurrencyIT` 的 A/B/E 不删自己经 HTTP 建的 5 条 `oms_order`，被同类顶高 AUTO_INCREMENT 后 8 条全红、计数恒 5）⇒ 已给它补 `@AfterEach` 删订单 + 给自己加离段自检；③ 八类合跑会把 forked JVM 跑到崩（`os::commit_memory` / `malloc Chunk::new`，**表现是读数少一类而不是失败**）⇒ 合跑必须带 `-DargLine=-Xmx1024m ... -Dspring.test.context.cache.maxSize=1`。⚠️ 未实测：高 id 显式插入撞同一坑的其它模块 IT（现无此类用例） |

