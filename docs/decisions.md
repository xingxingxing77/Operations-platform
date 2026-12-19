# 决策台账（ADR）

> 记录「为什么这么做、代价是什么、什么条件下要推翻」。审查时看这份就够了，不用从代码倒推动机。
> 只记**非显而易见**的决策（有明显唯一解的不记）。每条都带证据或推翻条件。

## D1 秒杀落在 `mall-portal`，不新建 `mall-seckill` 微服务
**为什么**：① 网关路由逐服务硬编码 `StripPrefix=1`，新服务要加路由 + 两份 Nacos 配置 + 镜像构建 + k8s 清单，纯基建约 1 天；② 秒杀与普通下单共用 `oms_order`/`pms_sku_stock`/地址/积分/MQ，全在 portal，拆服务会把「扣库存 + 建订单」变成跨服务分布式事务，而现在单机 `@Transactional` 就够；③ 网关**完全没有**向下游透传身份的 header，拆出去读不到会员态。
**边界**：包名隔离 `com.dev.mall.portal.seckill` + 独立路径 `/mall-portal/seckill/**`，将来真要拆有天然边界。
**何时推翻**：秒杀 QPS 需要独立扩缩容，或网关补齐身份透传。

## D2 建单保持同步，MQ 只承担超时取消
**为什么**：库存量级下同步足够，用户体验直接（同一响应里就有序号）；异步削峰要引入排队态、轮询、结果一致性三套东西。
**代价**：存在「Lua 已写 Hash、DB 未提交」的反向窗口 → 用 `mine` 的 `IN_FLIGHT` + 前端退避重读兜住。
**留位**：`grab.status` 预留 `QUEUING`、HTTP 202 形态，改异步时前端只多一条分支。
**何时推翻**：真实峰值把 DB 连接池打满（当前测试 profile 提到 32 才够 100 并发）。

## D3 不写自造鉴权 Filter；通行证与认证彻底分离
**为什么**：网关 `SaReactorFilter` 已拦 `/mall-portal/**`，新接口天然要求登录，**零代码**；自造 Filter 会与 Sa-Token 冲突（这是原计划里最严重的一处设计错误）。通行证只是「防脚本提前抢跑」，不是身份。
**约束**：会员态必须用 `StpMemberUtil`，用 `StpUtil` 会读到**管理员**登录态。命名统一 `pass/ticket`，不出现 `token` 字样。

## D4 限购与幂等是**两层键**，不许混为一谈
- 限购：`oms_seckill_purchase` 的 `uk_member_session_product(member_id,session_id,product_id)`，Redis 被清库或预热竞态也拦得住。
- 请求级去重：`uk_seckill_member_idempotency (member_id, idempotency_key)`（🔴 批348 起绑会员 —— 旧名 `uk_seckill_idempotency_key` 全表唯一，跨账号复用同一枚键值会互相去重、合法会员被拒成「本场已参与过」），且命中时必须比对 `record.memberId == 当前 memberId`，不等不得返回他人订单（同设备换号 = 越权/资损）。
**为什么**：早期版本想用一把 key 干两件事，结果是换号串单。

## D5 超时取消后 `bought` Hash field **保留不删**
**为什么**：语义定为「本场次已参与过，限购额度不返还」，否则用户可以反复下单占坑再等取消，把库存锁死。
**连带**：所以 `HEXISTS` 只表示「参与过」，**不表示有可支付订单** → `mine` 命中 Hash 后必须再读 DB 才能给 `orderStatus`。
**何时推翻**：业务明确要「取消即返还限购额度」，那必须同时改 `mine` 判定与用例 H。

## D6 预热必须有重入防护，`reconcile` 的「已占用」排除已取消单
**为什么**：原计划写「重跑用 `SET` 覆盖」——活动中重跑会把 Redis 余量拉回满值，而 DB 已卖出 N 件 → **直接造出超卖且绕过 Lua 全部保护**，一个后台按钮就能引爆。
**做法**：活动开始前允许无条件写；活动中必须带 `expectedRemaining` 做 CAS，或走 `reconcile` 按 `count − 已占用` 调差值（**不回写 count**）；管理端调用写审计。
**口径配对**：「已占用」必须排除 `status=4`，否则与取消路径的 `INCRBY` 回补叠加成**二次扣减**（表现为越校对库存越少）。改一处必须同时改另一处。

## D7 评价复用 `pms_comment` 增列，不建 `oms_comment`、不用 ENUM
**为什么**：表已存在（MBG 生成物齐全、当前 0 行），但实测**没有 `member_id` 与 `order_item_id`** → 这两列是「谁能评价 / 我的评价 / 一人一单一条」的地基，缺了就实现不了。
**代价**：手工补 5 处 MBG 生成物（不跑全表重生成，见 `database/schema-changes.md`）。
**`grade`**：GOOD/NORMAL/BAD 由 `star` 在 DTO 层派生，持久层仍是 `Integer star` → 不需要 typeHandler（全仓 MBG mapper 现 0 处 typeHandler，硬加会变孤例且与重新生成冲突）。

## D8 退款单号 `refund_trade_no` **发起前预生成**
**为什么**：本地生成 `RF{orderReturnApplyId}-{重试序号}` → **先落库再调支付宝**，并作为支付宝 `out_request_no`（支付宝以此幂等，同值重试不重复退款）。若等回调再写，进程在「已发出、未收到响应」窗口崩溃就永久丢幂等键，重试即二次退款。
**代价**：单号永不更换（换号等于二次退款），所以退款状态可能长期停在 `2-失败`，需要人工或查询补偿推进。

## D9 ES 客户端保持 8.18.8，**不降级**
**为什么**：`spring-data-elasticsearch-5.5.11.pom:24` 实测就是按 `elasticsearch-java 8.18.8` 编译的，降到 8.12.x 反而引入 `NoSuchMethodError` 风险；且本地仓库只有 8.18.8。同属 8.x，官方支持 client/server 跨 minor 互通。
**验证方式**：五步全链路 spike（临时索引 `pms-spike` + bulk + DSL + 高亮 + 删除），不是只验分词器。
**若真不兼容**：正确修法是升**服务端**到 8.18（需新镜像 → 另计阻塞项），不是降客户端。

## D10 观测栈两级走：Zipkin 在则常驻，不在则退化为日志 traceId
**为什么**：镜像可得性曾是硬约束（现已证实镜像站 `docker.1ms.run` 可用，`zipkin` 与 `sentinel-dashboard` 都已拉起——**早期「拿不到」的结论是错的，错在用了 `docker manifest inspect` 判存在性**）。Prometheus/Grafana 无面板需求不装，actuator + Spring Boot Admin 已覆盖指标查看。
**内存**：16GB 机器，不为 Zipkin 引入 Cassandra/ES；要留久一点就 `STORAGE_TYPE=mysql` 指向独立库 `zipkin`（别塞进 `mall` 库）。

## D11 Sentinel 本期只做 `mall-portal`（Servlet/MVC）单层
**为什么**：① 网关是另一套 artifact（`sentinel-spring-cloud-gateway-v6x-adapter`）和另一套规则模型（`GatewayFlowRule` 与 `FlowRule` 字段不通用）；② 网关已跑 `SaReactorFilter`，再加 reactive 适配器会扩大失败归因面；③ 本期唯一需要限流的入口是秒杀下单，它在 portal。
**判据注意**：Sentinel 拦截返回真 **HTTP 429**，而本仓业务响应一律 HTTP 200 + body `code` → 两种形态都要验。

## D12 RabbitMQ 3.9.11 本期不升级（登记技术债）
**为什么**：确已 EOL，TTL+DLX 在 3.13 兼容判断成立，但 ① 当时镜像拉取路径未证实 ② `mall-rabbitmq` 有 bind 挂载缺失的历史坑（挂载文件不在 git 里，重建必须纯 ASCII）③ 升级会重启唯一在跑的 broker，影响 4 个宿主进程与已注册服务。
**升级前置条件**：新 tag 已在 `docker images` + 可接受停写 5 分钟 + 取消订单延迟队列回归用例已备好。

## D13 集成测试用 `@ActiveProfiles("test")` 断开 Nacos，而不是关 `enabled`
**为什么**：`spring.config.import: - nacos:...` 写在 **`application-dev.yml`** 且是**非 optional** → Nacos 不在线直接启动失败。切到 `test` profile 后这份导入根本不会被加载，天然断开。
**已核实不会丢 Bean**：`application-dev.yml` 全文只有 Nacos 接线，无 `@Bean`、无数据源/Redis/MQ 连接信息；portal **无任何 `@FeignClient`**（全仓 grep 0 命中；pom 里的 openfeign 依赖已于批351 移除）。
**必须保留**：`redis.database=mall-dev` 的**前缀语义**（它是字符串 key 前缀，不是 db index）—— 真实值由 `mall-portal/src/main/resources/application.yml:82` 与运行态 `docker exec mall-redis redis-cli -p 6379 --scan`（`mall-dev:seckill:stock:5:44`）双向证实；此前文档多处误写成 `mall-swarm`，已逐个订正，断言里的 key 名以本值为准。

## D14 并发类测试**连续 3 次全绿**才算通过
**为什么**：单次绿可能只是时序侥幸（尤其涉及 MQ 延迟与线程池排队）。
**配套**：断言顺序必须「先等 DB 状态，再查队列计数」——反过来的话消息还没投递时计数天然为 0，测试立刻通过，什么也没验证。

## D15 秒杀按**商品维度**，不按 SKU
**为什么**：关系表 `sms_flash_promotion_product_relation` 只有 `product_id`，而库存真实落在 `pms_sku_stock` → 粒度不一致。按商品维度零 DDL、管理端不改版；详情页对秒杀商品隐藏规格选择。
**何时推翻**：出现「同商品不同规格不同秒杀价」的真实诉求（那时管理端反正要改版，现在做是过度设计）。

## D16 管理端预热 UI 降级 P2，但后端 CAS + 审计**不豁免**
**为什么**：本期运营用 curl 驱动预热与余量查询即可；但预热防护是后端职责，UI 只是操作员的第二道保险，不能因为不做页面就省防护。

## D17 Sentinel 规则本期只用 dashboard 内存态下发，不接 Nacos 规则源
**为什么**：拿 spike 判据只需「能动态下发并立即生效」，dashboard → 客户端 8719 这条链路已足够；接 `spring.cloud.sentinel.datasource.flow.nacos.*` 要**发布 Nacos 配置**。
**授权状态已变（2026-09-20 订正）**：本条初稿写的理由是「`spring.cloud.sentinel.*` 不在授权范围内，须另行确认」——该陈述**已被推翻**：用户 2026-09-20 的授权范围是 **7 组**新增键，第 7 组正是 `spring.cloud.sentinel.*`，且明写「不接就谈不上生产可用」（`plan/automation-queue.md` 铁律 5；本文件 D22）。所以本期不接的原因**不再是缺授权，而是没排期** —— 发布动作本身已可直接执行，四条硬条件照 D22 走。
**代价（已实测）**：规则**完全不持久**。客户端重启后，从客户端读 `/v1/flow/rules?app=mall-portal&...` 与从 dashboard 内存仓库读 `/v2/flow/rules?app=mall-portal` **双双返回 `[]`** → 每次重启都得重新下发；dashboard 自己重启同样丢。所以这套只够开发与演示。
**何时推翻**：任一环境需要常驻限流、需要规则审计或版本回退时即接 Nacos 规则源（`sentinel-datasource-nacos:1.8.9` 本地仓库已有，授权已覆盖）；届时把 `application.yml` 里的 dashboard 段保留（观测面）+ 增加 `ds.flow.nacos.*`，并把规则 dataId 一起纳入 `config/` 镜像。

## D18 限流响应保留原生 HTTP 429，不包装成本仓的 `200 + code` 壳
**为什么**：包装成 HTTP 200 会让「被限流」在传输层看起来像成功，客户端只能靠解析文案 `Blocked by Sentinel (flow limiting)` 判断 —— 那是把语义建立在一条随时会变的字符串上。保留 429，客户端按 status 判定即可，网关也不需改写。
**代价**：本仓响应约定出现唯一例外（`docs/api/README.md` 已记「429 不保证是 JSON，绝不解析 body」）；**H5 与后台的 429 提示分支尚未写**，被限流的用户当前看到的是未处理错误。
**何时推翻**：如果未来要求「所有响应必须同壳」（例如统一网关计费/审计中间件按 body 判定），再实现自定义 `BlockExceptionHandler` 输出 `{"code":42901,...}` 并同步改文档与前端。

---

## D19 秒杀数值维持「代定基线」
**基线**：价格 = 促销价（无促销价则原价）× 0.9；每场可售 100 件；每人每场每商品 **1 件**。种子见 `document/sql/seed-seckill-relation.sql`，单次件数上限见 `seckill.max-quantity-per-order`（`SeckillProperties.java:18`）。
**为什么现在就定**：秒杀的业务价值本身就在「限量 + 限购」，具体数字是运营参数不是设计缺陷；先冻结链路比等一个精确数字更有价值。
**放开到 N 件的代价**（真要改时照这条做，别只改前端数字）：限购判定当前落在 `UNIQUE KEY uk_member_session_product(member_id, session_id, product_id)` —— 唯一索引天然只能表达「1 件」。要支持 N 件必须改成「累计件数」语义：表加 `purchased_count`、唯一索引退化为普通索引、Lua 的 `-3` 判定改读累计值、取消回补时决定额度是否返还（与 D5 联动）。**四处必须同改，改一处就是超卖或误拒。**
**何时推翻**：产品给出正式活动参数。

## D20 退款触发入口后台化（走 admin→portal Feign）
**为什么**：退款是资损动作，触发权应与「审核退货申请」在同一侧。现在它挂在 C 端 `POST /mall-portal/returnApply/{id}/refund`（`OmsPortalOrderReturnApplyController.java:46-48`），等于把发起权交给会员，只剩「归属 + 申请状态 + `alipay.refund.enabled`」三重限制兜着。
**为什么用 Feign 而不是给 admin 再配一套支付宝密钥**：实测 `mall-admin/pom.xml:46` 已引 `spring-cloud-starter-openfeign`、`MallAdminApplication.java:11` 已有 `@EnableFeignClients`，且 `mall-auth/.../UmsMemberService.java:12` 就是现成的 `@FeignClient("mall-portal")` 先例 → 零新依赖；两套密钥意味着两处凭据管理与轮换。
**新引入的风险（必须一起处理）**：Feign 走服务发现**直连、不经过网关**，所以 portal 侧那个内部接口不能只靠网关白名单挡，必须有独立内部凭据；验收要真打一次「直连 `:8085` 无凭据被拒」。
**落点**：队列 Q9。

## D21 「忘记密码」本期不做前端入口，但先堵免登录刷口
**决定**：不加前端「忘记密码」按钮（无短信通道，做了也是断头路）；但后端两个免登录接口必须先收紧。
**实测依据**：`UmsMemberCacheServiceImpl.setAuthCode()`（`:50-53`）只有 `redisService.set(key, authCode, REDIS_EXPIRE_AUTH_CODE)`，**无频次限制、无图形验证**；而 `/mall-portal/sso/getAuthCode` 与 `/sso/updatePassword` 都在免登录侧（`UmsMemberController.java:78-91`）→ 任意手机号可被无限次写入并覆盖，既是 Redis 打爆面也是骚扰面，且验证码可被爆破。
**收紧做法**：手机号维度 60s 一次 + 当日上限；`updatePassword` 加失败次数上限与锁定窗口。dev 的 `auth-code-echo` 保持按 profile 门控，生产不回显。
**落点**：队列 Q10。
**✅ 已落地（2026-09-21 BUG-B4）并已实测（2026-09-22 16:1x Q10 轮）**：上面「收紧做法」四条全部实现（`SecureRandom` + 60s 间隔 + 滚动 24h 上限 + 失败计数作废，另加「校验成功即一次性消费」这一条当时没写的），配置键与 Redis 键形态见 **D34** 与 `docs/architecture.md`；API 契约变更写进 `docs/api/member-order.md` §5。运行态读数：间隔键 `3`/TTL `60`、当日第 11 次被拒、错 1~4 次码键仍在而第 5 次码键+计数键同时消失（服务端 `验证码连续校验失败 5 次，已作废`）；判定逻辑另有 5 条 JVM 单测进网（`docs/testing.md` §21，门禁 64 → **69**）。🔴 **本决策当时挂着的「要先定 `trusted-proxies` 才能做 IP 维度」这条对 Q10 本身是空操作** —— 实测伪造 `X-Forwarded-For` 不产生新计数桶（限频键里没 IP），所以三个窗口按手机号已经挡得住；仍然没有的只有 IP 维度限频与图形验证。
🔴 **同时更正本决策「实测依据」那段的时效**：`setAuthCode` 无频次限制是 2026-09-20 的事实，Q10 排期时它已被 BUG-B4 改掉 ⇒ 队列 `### Q10` 的「要做的」三条按原文做会**把已存在的机制再实现一遍**，已在队列里登记为漂移（该轮真正缺的是证据：单测、判据③的重取、XFF 实验）。

## D22 Nacos 发布改为「按范围授权」，不再逐次确认
**为什么改**：逐次确认会让每一轮改配置都卡住（阶段四～六有大量配置项要落地），而真正的风险不是「发布」这个动作，是**发布带中文注释的内容**与**覆盖既有键**。
**授权范围（7 组新增键）**：`seckill.*`、`alipay.guard.*`、`alipay.refund.enabled`、`management.tracing.*` + `management.zipkin.tracing.endpoint`、`logging.pattern.level`、`spring.rabbitmq.listener.simple.*`、`spring.cloud.sentinel.*`（最后一组用于收口 D17 的「规则不持久」）。（🔴 **2026-09-23 15:5x 扩到 8 组**：新增 `mall.internal.token` 一组，用于让 `mall-search` 不再靠 env 起服务 —— 用户拍板 #11；发布仍须走本条下面那**四条硬条件**，且判据不许用 v1 `GET /cs/configs` 读回，见 D22 末与 `logs/2026-09-21-统一步验-环境与B4.md` §3⑤）
**四条硬条件**：一次一个 dataId 且发布前把 diff 写进 `logs/`；内容**纯 ASCII 无注释**；记下可回退的历史版本号；发布后判据 `MalformedInputException` 增量为 0 且出现 `Refresh keys changed: [...]`。
**仍在禁止内**：整份覆盖导入（仓库 `config/` 已脱敏成 `CHANGE_ME`，覆盖即打断环境）、改数据源/账号/密码、改上述之外的既有键。

## D23 rerank 缺模型 → 先交付 RRF，把重排做成可插拔接缝
**本机实测**（2026-09-20 14:4x）：Ollama `0.32.1`，`/api/tags` 只有 `bge-m3:latest`（capabilities 仅 `embedding`，1024 维、context 8192）与 `qcwind/qwen2.5-7B-instruct-Q4_K_M`（仅 completion）；**`POST /api/rerank` → 404，该版本不提供 rerank 端点**；`~/.ollama/models/manifests/registry.ollama.ai/` 下只有 `library/` 与 `qcwind/` 两个来源；无 HuggingFace / LM Studio 本地模型缓存目录。
**决定**：语义搜索（A2）按 `BM25 + kNN + RRF` 交付，`rerank(query, docs)` 留接缝、默认恒等实现，**判据里不写 rerank 收益**（不拿没验的东西报成绩）。
**补模型路径与取舍**：① 真 cross-encoder —— `hf-mirror.com` 实测可达（`BAAI/bge-reranker-v2-m3/resolve/main/config.json` → 307 重定向），下载到 Python sidecar 用 sentence-transformers CPU 推理，**推荐**，但 16GB 机器要选 base 版或 int8 并单独测内存；② 用已在的 qwen2.5-7B 做 listwise 重排 —— 零下载，但 top-20 是数秒~分钟级，**只能用于带缓存的热门查询，不能进热路径**；③ 靠 Ollama 跑 rerank —— **排除**（404 已证）。
**接缝定在 A2 内部**，将来换实现不动调用方，所以本期不为它预建抽象层。

## D24 H5 前端不存明文凭据，登录页放弃自动填充
**为什么**：`memberLogin()` 原先把 `username`/`password` 原样 `setStorageSync`（旧代码 `src/stores/member.ts:30-31`），登录页再回读填进输入框 → 任何能读 localStorage 的东西（同源 XSS、浏览器扩展、共用设备）都直接拿到**可复用的口令**，而不是拿到一个会过期的 token。token 本身已在 `Authorization` 头里携带，回读账号密码对功能零收益。
**代价**：登录页不再帮用户填账号密码（要手输）。这是有意取舍，不是回归。
**为什么要「登录时也清一次」**（非显而易见）：只在登出清，则**已经**存了明文的老客户端要等一次登出才会干净，而用户可能永不点登出 → 登录路径顺手 `removeStorageSync` 这两个 key，让残留在这台设备下次登录时即消失。实测见 `docs/security-review.md`。
**落点**：`mall-app-web` 提交于 `src/stores/member.ts`（登录写 token + 清残留、登出全清）与 `src/pages/public/login.vue`（`username`/`password` 两个 ref 初值改空串）。

## D25 搜索高亮走 per-field `highlight_query`，不动主查询形状
**现象**（`document/es` 五步 spike 实测，2026-09-20 17:0x）：给 `_search` 加 `highlight` 后**命中数正常、分值正常，但整块 `highlight` 静默消失**，不报错。根因是综合搜索的主查询为 `function_score` 且只带 `functions[].filter`、**顶层没有 query**（`EsProductServiceImpl.search()` 原有形状）→ 高亮器取不到任何检索词。
**决定**：主查询一字不改，只在 `name` 字段上挂 per-field `highlight_query`（`multi_match` over `name/subTitle/keywords`）。实测分值与改动前完全一致（`max_score=17.0` 前后相同），片段正确：`<em>小米</em>14 Ultra <em>旗舰</em>手机`。
**被否的两条**：① 把主查询改成 `function_score.query = bool.should[...]` —— 实测命中数虽同为 3，分值却从 `17.0/17.0/17.0` 变成 `56.4/6.92/6.92`（**相关度回归**），而且高亮**依然没出来**；② 用 `highlight.query` —— ES 8.12 直接拒：`[highlight] unknown field [query]`，合法字段只有 per-field 的 `highlight_query`。
**代价**：高亮用的 DSL 与主查询是两份，将来改检索字段要同时改两处。可接受——排序/召回行为不该为显示效果被动。

## D26 `search_analyzer` 靠「DELETE /pms + importAll」重建索引生效
**为什么**：`@Field(searchAnalyzer=...)` 只参与**建索引时**的 mapping 生成，对已存在的 `pms` 无效 → 唯一低成本路径是删索引后重导（`spring-data-elasticsearch` 5.5.11 的 `Field.searchAnalyzer()` 实测**未标** `@Deprecated`，源码 `annotations/Field.java:78`，所以不必走「关自动建索引 + 手工 PUT mapping」那条腿）。
**代价**：`pms` 需先 `DELETE` 再全量重导，期间搜索不可用（本仓 `importAll` 实测约 1s 内完成，20 个商品）。
**⚠️ 顺带钉死一个会被反复误读的数字**：`GET /_cat/indices` 的 `docs.count`（以及 `_stats` 的 `docs.count`）是 **Lucene 文档数**，`attrValueList` 映射成 `nested` 后**每个属性值都是一个隐藏的父文档之外的文档**。本轮实测：`docs.count=110` = **20 个商品（父文档）+ 90 个 nested 子文档**（nested 聚合 `value_count` 实测 90），而 `_count` 与 `match_all` 都是 **20**。所以「索引里有 110 个商品」是错的，重导前后 `docs.count` 与 `store.size`（36.6kb）**完全一致** → 索引内容未变，不存在所谓「从 110 收敛到 20」。
**商品口径**（这条仍然成立且重要）：`importAll` 实际导入的是 `EsProductDao.xml:41` 过滤 `delete_status = 0 and publish_status = 1` 后的 **20 个商品**；MySQL 实测 `pms_product total=38 / published=20` → 与索引父文档数精确相等。**未发布的 18 个商品搜不到**，这决定了 Q4 前端可见的商品集。
**回滚**：数据源仍是 MySQL，随时重放 `importAll`，无需备份。
**推翻条件**：若业务要求「未发布商品也能被搜到」，那是 `EsProductDao.xml` 过滤条件的问题，不该改索引来凑数。

## D27 热搜防刷的客户端标识只取 `getRemoteAddr()`，不解析 `X-Forwarded-For`
**背景**：Q3b 原方案（`plan-archive/handoff/2026-09-20-会话交接-Q3b热搜词.md` §3）判定「XFF 取**最后一跳**是网关追加的那跳，客户端伪造不了」，我按它写了 `resolveClientIp`。**实现后实测证伪**，故改。
**为什么**：`mall-gateway` 里没有任何 forwarded 相关配置（`grep -n -i "forwarded|trusted" mall-gateway/src/main/resources/application.yml` → 0 命中），Spring Cloud Gateway 2025.0.2 要求请求对端命中 `spring.cloud.gateway.trusted-proxies` 才会追加 XFF → 客户端自带的头被**原样透传**，最后一跳仍由攻击者决定。而防刷闸门 `setIfAbsent(dedupKey)` 的键里嵌的正是这个 IP，于是每请求换一个 XFF 值就能拿到全新去重桶，加分不受限制。
**实测证据**（带 `-H "X-Forwarded-For: 8.8.8.8, 9.9.9.9"` 经网关 `:8201` 搜 `伪造测试词`，改前/改后各跑一次）：
- 改前 → `mall-dev:search:hotword:dedup:9.9.9.9:伪造测试词`
- 改后 → `mall-dev:search:hotword:dedup:192.168.100.1:伪造测试词`（与不带伪造头的请求落同一桶）
**代价（明说）**：经网关的匿名流量共用网关这一个源 IP，去重口径从「每客户端每词 60s 一次」退化为**「全局每词 60s 一次」**。防刷属性变强（不可绕过），热度信号分辨率变低。
**为什么不顺手把网关 `trusted-proxies` 配上**：那是影响**所有**下游服务的网关变更（各服务会突然开始采信 XFF），且属安全边界调整，不在 Q3b「一轮一项」范围内 → 登记为独立待办。
**推翻条件**：网关侧配好 `spring.cloud.gateway.trusted-proxies` 并实测确认它追加真实跳之后，本服务改回解析 XFF 最后一跳即可恢复每客户端粒度。

🔴 **2026-10-12 批325 注记（推翻条件实测不成立 · 口径维持）**：本条那句「网关侧配好 `spring.cloud.gateway.trusted-proxies` 并**实测确认它追加真实跳**之后，本服务改回解析 XFF 最后一跳」—— 批325 在本机四组配置下实测：**SCG 4.3.4 只在"客户端没带 XFF"时填入真实对端；带了（含伪造）的一概原样透传，既不追加也不洗** ⇒ 「追加真实跳」**不成立** ⇒ **本条口径维持**（热搜防刷继续 `getRemoteAddr()`，不解析 XFF）。另两条更正：真键 = `spring.cloud.gateway.server.webflux.trusted-proxies`（扁平键是 3.x 旧位）、值是**正则**非逗号白名单。完整测量表与 fail-closed 裁决见 **D101**；启用前提 = 真 LB 代洗或网关自建 sanitizing filter（新卡）。

🔴 **2026-10-13 批332 注记（本条已被推翻 ⇒ 标题那句口径不再成立）**：上面批325 注记留的启用前提「**网关自建 sanitizing filter**」已由批329 兑现（`ForwardedHeadersSanitizer`：丢弃客户端 XFF、改写为本跳真实对端，order 压在内置过滤器之后 ⇒ 下游看到的末跳恒为真值），本条的**推翻条件因此达成**。⇒ `mall-search` 的热搜去重标识已从「只取 `getRemoteAddr()`」翻为「**对端 ∈ `mall.security.trusted-proxies` 时取 XFF 末跳，否则退回对端**」（新 `config/SearchClientIpResolver`，与 admin 的 `AdminRequestOriginParser` 逐条同形）。
- **本条的两半要分开读，别一起废**：① 「无条件采信 XFF = 让攻击者自选去重桶」**仍然是对的**（2026-09-20 与批325 两度实测），所以新解析器**保留了「对端不可信 ⇒ XFF 一概不采信」这半**，直连伪造 `8.8.8.8` 的负面臂现读**桶键命中 0**；② 被推翻的只是「**因此只能恒取对端**」这个结论 —— 它的代价（经网关匿名流量共用一个桶、去重退化为「全局每词 60s 一次」）现已消除，活体读数为两源经网关各自分桶（`quota:127.0.0.2` / `quota:127.0.0.3` 两枚）。
- ⚠️ **缺省仍等于本条原口径**：可信集未配/空 ⇒ 恒取对端地址，与翻面前**逐字相同**（单测前两条钉死）⇒ 未迁移部署零行为变化，本条对它们仍然有效。
- 读数与配置纪律（真值只在 Nacos、值与本机网络相关、`refreshEnabled=false` 要重启）见 **D101 的批332 块**与 `docs/api/search.md` §6.6。

## D28 C 端搜索页按「有无关键词」分流两个数据源，不整体切到 ES
**为什么**：`mall-search` 的索引只装 `delete_status=0 and publish_status=1` 的商品，实测 **20 条**（MySQL `pms_product total=38 / published=20`，`EsProductDao.xml:41`）。而结果页 `pages/product/list.vue` 同时承担**关键词搜索**和**分类浏览**两件事（首页分类带 `?sid=` 进来）。若整页切到 ES，分类浏览的可得集就被索引口径悄悄改写 —— 那是拿一个未经业务确认的搜索口径去改全站的商品可见性。故只让**带关键词**的那条腿走 ES（要的就是它的 ik 分词与 `highlightName`），分类浏览仍走 `mall-portal` 的 `/product/search`。
**代价（两条，都已在代码里显式处理）**：① 两套分页基并存 —— ES 是 **0 基**、portal 是 **1 基**，且 `CommonPage.restPage(Page)` 回填的 `pageNum` 也是 0 基，换算只能放在 API 边界（`mall-app-web/src/apis/product.ts` 的 `searchEsProductListAPI` 里 `pageNum-1`）；实测不换算时 `keyword=小米&pageSize=6` 发 `pageNum=1` 会得到 `total=6` 但 `list=[]`，即「第一页就空」。② 渲染分支要按字段存在性走（`v-if="item.highlightName"` → `<rich-text>`，否则 `<text>`），两源共用一个 `ProductListItem` 展示子集类型。
**已验一致的部分**：同一关键词下 6 个商品的 `price`/`sale` 两源逐条相等，`已售 0` 是种子数据本身如此，不是切 ES 造成的回归。
**推翻条件**：业务确认「分类浏览也只应看到已发布商品」→ 那时整页切 ES 才是对的；或 ES 侧改为按分类建索引/补全未发布商品的浏览视图。在此之前不要为了少一个分支而合并两条腿。

🔴 **2026-10-13 批341 注记（代价① 的分页基下落 + 两条腿的可见口径已对齐）**：① 分页基**维持分叉、两侧都不改语义**（实测两消费端各自换算：PC `esPageParams`、H5 `d6acaa0`；改任一侧会让 n≥2 整体错一格）—— 代价① 据此从「待处理的代价」转为**稳定约定**；门户侧唯一的自相矛盾处（`/product/search` 控制器默认值 0，省参经 PageHelper 打空页）已修为 1。② 门户 DB 搜索（分类浏览那条腿）补上了 `publish_status = 1`（台账 `plan/09` §6 A 段 11 行登记的缺陷：未上架商品带价可见、两搜索口可见集不一致）⇒ **两条腿的可见集口径自此一致**（都只回已上架）。⚠️ 本条本体的「不整页切 ES」**不变**：这次对齐的是可见性口径，不是渲染/检索能力；「整页切 ES」仍是独立选项（其业务前提的可见性半边已由批341 落定，但切腿本身要单独成批）。

## D29 高亮斜体由内联样式表达，不依赖各端对 `<em>` 的 UA 默认样式
**为什么**：后端 `highlightName` 直接给的是 `<em>…</em>` 字符串，前端用 `<rich-text :nodes>` 渲染。查 uni-app 官方 `rich-text` 文档得到三条口径：① `em` 在**受信任标签表**内（不会被剥掉）；② **全局支持 class 与 style 属性**；③ **「仅自定义组件的 css 样式对 rich-text 中的 class 生效」**，且文档**从未承诺会应用 UA 默认样式**。H5 端 `<em>` 恰好斜体是浏览器默认行为，**小程序/APP 端由原生渲染，不保证有这条默认样式** → 把「看起来是斜的」当成跨端结论是赌运气。故 `src/utils/highlight.ts` 把 `<em>` 改写成 `<span style="font-style:italic">`，斜体由**各端都认的内联样式**表达。
**代价**：前端多一处与后端高亮标签的耦合（后端若换 `preTags/postTags`，转换要同步改）；内联样式写死在 JS 里，改样式不再是改一个 class 那么轻。
**已验 / 未验（2026-09-20 21:4x 已用小程序实测收口，本条结论被修正过一次）**：先用 `font-style:italic` 单独表达，小程序模拟器里中文「小米」**仍是正体** —— 于是加 `color:#f63c41` 做对照，模拟器渲染成**红色但依然不斜**。这说明：内联 style 在 `<rich-text>` 里**是生效的**（color 为证），但 **`font-style:italic` 不被微信渲染器应用到中文字形**；H5 端同一份数据既红又斜（浏览器合成 oblique）。故最终样式定为 `font-style:italic;color:#f63c41`，**可辨性由颜色承担，斜体只是 H5 加成**。小程序运行时判据：`.goods-item` 6 个、`.hotword-item` 5 个、图 `logs/attachments/2026-09-20-q4/mp-highlight.png`（红而正体）对照 `h5-highlight-color.png`（红且斜体）。**App 端（Android/iOS 打包）与真机仍未验。**
**推翻条件**：若某端连 `color` 也不生效，就得改用 `nodes` 数组形式（`[{type:'element',name:'span',attrs:{style:...},children:[...]}]`）或退化为「高亮词加粗 + 前置标记符号」；若各端确认 italic 对中文有效，可去掉颜色只留斜体。⚠️ 反向的红线：**不要把可辨性退回只依赖 `italic`** —— 那在小程序端等于「高亮没做」，而且不会报任何错。

## D30 免付支付与全站超时取消改成「配置门控」，不用 `@Profile`
**为什么**：`T-05`（`POST /order/paySuccess`，本人对自己待付订单不付钱即置已支付 + 真实扣库存）与 `T-41`（`POST /order/cancelTimeOutOrder`，定时器 `OrderTimeOutCancelTask.java:13` 是 `//@Component` → 这条会员接口成了全站超时取消的**唯一活入口**）是同一个形状：**系统/运维级写操作挂在已登录会员接口上**。两者都不能直接下线——前端 `mall-app-web/src/pages/money/pay.vue:41,100-104` 在 `VITE_USE_ALIPAY!=='true'` 时就是拿 `paySuccess` 当支付主路径（支付宝沙箱凭据仍未到位，见下表「支付宝真实通道」），下线即断掉 dev 全部下单-支付链路；`cancelTimeOutOrder` 则是联调超时取消的唯一驱动手段。用户 2026-09-21 在三个口径里选了「两者都门控」。
**落法**：两条映射整体移进 `mall-portal/.../controller/OmsPortalOrderDevOpsController.java`（`:24` 的 `@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")`），基线 `application.yml` 写 `false`、只有 `application-dev.yml` 写 `true`；**路径不变**故网关路由与 Sa-Token 白名单零改动。**没有用 `@Profile("dev")`**：基线 `application.yml:6-7` 就把 `spring.profiles.active` 写死成 `dev`，用 profile 做门等于「忘了改 profile 就默认开着」；开关键与本仓既有惯例（`alipay.refund.enabled`、`mall.member.auth-code-echo`）一致 —— **默认关，要开必须显式写**。
**代价（三条）**：① 🔴 生产环境这两条**HTTP 入口**实测 **HTTP 404**（映射根本不存在）。🔴 **2026-10-01 批104 更正：「超时订单取消在 prod 没有任何入口」已不成立** —— 定时器当晚就由 **D47**（2026-09-23 批14 前置）从「`@Component` 被注释掉」换成配置门控（`@ConditionalOnProperty(mall.order.timeout-cancel.enabled)`），`application-prod.yml:15` = `true` ⇒ **prod 有兜底定时器在跑**（扫描 SQL 另加 `IFNULL(o.order_type,0)=0` 把秒杀单让给 `SeckillPreheatTask`）。~~超时订单取消在 prod 没有任何入口：定时器是死的、HTTP 入口被门控，待付订单会长期占着 `pms_sku_stock.lock_stock`。这是本条明确留给业务/运维的未决项（恢复 `@Component` 定时器、或按 Q9 口径做成带独立凭据的内部接口），不是「已彻底解决」。~~ **（原文存档；该未决项已由 D47 闭合，见「已知未做」表 `T-41` 行与 D47）**。② dev 联调支付流程依赖这个键，谁删掉 `application-dev.yml` 那行，H5 非支付宝分支就静默变 404。③ 真支付宝回调**不受影响** —— `AlipayServiceImpl.java:101,152` 走 `paySuccessByOrderSn` → Service 层 `paySuccess`，不经过这条映射（已读码确认，防止误判门控把生产支付也关了）。
**推翻条件**：支付宝沙箱凭据到位、或业务确认生产不需要模拟支付 → 直接删掉这个控制器而不是留着开关；若改走「内部接口 + 独立凭据」（Q9 口径），本条作废并按那条重记。

## D31 网关权限层：默认保持现网可用，收紧留给配置开关 + 先补 `ums_resource` 登记
**为什么**：`BUG-B2` 的 `T-09` 实测下来，「fail-open」不是全链路开着的洞 —— 登录层每条路由前缀都强制，缺的是**权限层只覆盖登记进 `ums_resource` 的路径**，缺口精确到 **6 条**（`comment/list`、`comment/{id}/status`、`aliyun/oss/policy`、`aliyun/osscallback`、`minio/upload`、`minio/delete`）。把「未登记即 403」直接改成默认行为，看着更严，实际会（a）让这 6 条对应的功能在补齐登记前对所有账号不可用，（b）让运维侧一次误操作（规则表被清空）从「瞬时放行」变成「瞬时全站拒绝」—— 本轮就实测到这一步：`deny=true` 期间我手工 `del` 了规则表，**连超管的 `/mall-admin/brand/list` 都变 403**，而重建入口本身也在 `/mall-admin/**` 里，只能靠重启网关退回默认策略才恢复。
**落法**：加开关 `mall.auth.deny-admin-path-without-rule`，**基线 false**（保持现网行为，不加静默拦截）；同时把权限表重建改成「先覆盖写再删陈旧 field」（`UmsResourceServiceImpl`），消除 `del → hSetAll` 之间的空窗 —— 这才是那 6 条之外真正会瞬时放大权限的问题。CORS 同批改成配置项（`mall.cors.allowed-origin-patterns`，默认只本机），actuator 暴露清单从 `'*'` 收成 `health,info,metrics,loggers,threaddump`。
**代价**：① 那 6 条在开关打开前仍对**任意已登录后台账号**放行（含零权限账号，已实测拿到评价数据）；② 开关打开后功能可用性依赖 `ums_resource` 数据的完整性，且规则表一旦被清空会从「静默放行」变成「全站 403」，所以**恢复入口不能也在被它保护的路径里**（现网确实如此，见本条「为什么」末）；③ `show-values: never` 的注释语义变了（env 端点已不暴露，这条只对 Nacos 侧临时放开时兜底）。
**推翻条件**：补完 6 条 `ums_resource` 登记并给角色绑定后，把基线改成 true（这是数据播种 + 业务确认，需用户/运维认可）；若决定给后台加业务层 `@SaCheckPermission`（纵深，`T-13` 的根治方向），本条的开关只是过渡态。


## D32 秒杀时间窗与余量校准统一到「绝对时间 + 按 DB 差值」，不动 MQ 队列与限购规则
**为什么**：BUG-B3 八条里有三种性质完全不同的东西被混在一张任务单里 ——（a）**真缺陷**：时间窗按 `HH:mm:ss` 字符串比较，跨零点场次判错（实测 `ENDED`），库存键 TTL 算成负数被夹到 60 秒（实测 58~59），`readStock` 遇脏值把会场页打成整页 500；（b）**设计如此**：Redis 是热路径活动额度、DB `pms_sku_stock` 是账务，两边靠 `reconcile` 对齐；（c）**需要口径或运维动作**：取消后能否重买（`T-19`）、给主队列加 DLX（`T-18`）。
**落法**：(a) 全收在 `SeckillWindow`（`statusAt/endAt/secondsToEnd`，`end<=start` 记次日）+ `SeckillSessionService`（`ensureStock`/`reconcile` 共用一个 `correctRemaining` = 场次量 − 未取消已占用；`readStock` 对脏值返回 null 让上层校准）+ `seckill-grab.lua` 的 `tonumber` 判空。**没有**顺手统一 (b) 的两套口径（那是重写链路），也**没有**做 (c) 的两件事：改队列参数要先删重建（`docs/backend/mq-queues.md` §6 第 1 条），放开限购要业务认。
**代价（三条，都已实测）**：① `ensureStock` 的重建值不再等于 `flash_promotion_count` —— 校对窗口内（每 5 分钟）刚下单未落 `cancelled=0` 之外的量会让余量看起来「少几件」，这是**故意的**；② Redis 余量仍是可被外部写大的软额度 —— 实测灌 9999 能建成订单 95，**没有任何一处校验「值 ≤ 场次量」**，收口要业务侧写入也走 admin 那把 CAS Lua（登记在 security-review §5 T-20 行）；③ 消息丢失仍靠 60 秒兜底扫描（实测有效），普通订单那半边**从 09-23 批14 前置起也有兜底**（`OrderTimeOutCancelTask` 改配置开门控，见 **D47**；改前它依赖的 `@Component` 是注释掉的）。
**推翻条件**：业务确认「取消后可重买」→ 改成取消时返还 `bought` 额度并放开 DB 唯一索引；或决定给取消链路配真正的 DLX + 死信告警 → 需运维批准删队列重建。


---

## D33 分页与批量入参的上下界收在 `mall-common` 一处拦截器，不在 29 个 `startPage` 调用点各补
**为什么**：`T-29`/`T-30` 的面是「所有列表与批量接口」，逐个补会产生两种失败：新接口必然漏（`PageHelper.startPage` 全仓 29 处，`@RequestParam("ids")` 约 14 处），以及同一个约束在 service 与 controller 两处漂移成两套阈值。读码还纠正了任务单的一个前提：`pageNum`/`pageSize` 的 `@RequestParam` **全仓零条缺 `defaultValue`** ⇒ 这里没有拆箱 NPE，只有「无界」这一件事，值得一个单点。
**落法**：`mall-common/web/RequestParamGuardInterceptor`（`pageSize∈[1,max-page-size]`、`pageNum≥1`、`ids` 按 **token 数** 计）+ `RequestParamGuardConfig` 注册。选拦截器而不是 Filter/AOP 的理由：它要的是「绑定前的原始 query/form 参数」，`getParameterValues` 恰好够用，且不需要每个服务各装一份切面。生效范围由**包扫描**决定：`mall-admin`（启动类在 `com.dev.mall`）与 `mall-portal`（`scanBasePackages="com.dev.mall"`）自动吃到；`mall-search` 只扫 `com.dev.mall.search`，**2026-09-21 BUG-B5 用 `@Import(RequestParamGuardConfig.class)` 把它接上**（本条最初写的是「mall-search 不吃」，那是一条只维持了半天就被纠正的结论 —— 记在这里是为了说明：注册方式随包扫描而变，`@Import` 与"改扫描范围"两个选项里选了前者，因为扩扫描面会把 mall-search 的自动配置一起改掉）。拒绝形态沿用本仓约定：HTTP 200 + body `code:404`（`CommonResult.validateFailed`），且**显式按 UTF-8 写字节**（B2 实测过网关在 GBK 环境下把中文打成乱码）。
**代价（三条）**：① 后台若要一次操作 >200 条会被拒（含 `product/deleteBatch`、`role/delete` 等），阈值可调（`mall.web.max-batch-ids`）但**默认值是我方代定、用户 18:3x 追认**；② 只看名为 `pageSize`/`pageNum`/`ids` 的参数，将来若有接口叫 `size`/`limit` 需显式扩展；③ 它对 JSON body 里的分页字段无能为力（本仓 `@RequestBody` 收实体的接口不走这两个参数名）⇒ 不是通用防护，只是这一族入参的闸门。
**推翻条件**：出现「合法需求就是单次上千条」的后台批量（则改成分批/异步任务而非放宽阈值），或决定把网关侧统一限流（Sentinel 参数流）接上取代它。

## D34 并发额度、限领、库存释放三处统一用「带守卫的条件 SQL」收口，并**明确否决两条 DDL**
**为什么**：B4 里三个问题看起来都需要新机制，实际都能压到一条语句上：
- `T-24` 下单锁定是绝对值读-改-写 ⇒ 抄秒杀那条**实测有效**的守卫写法（`SeckillDao.xml` 的 `AND stock - lock_stock >= #{count}`），由 InnoDB 行锁串行化。
- `T-27` 领券限领：上一轮我把它登记成「需给 `sms_coupon_history` 加唯一约束（DDL 待批）」。用户让「按推荐的做」之后重审：**该约束会改坏正常业务** —— `per_limit` 语义是「每人可领 N 张」，`(coupon_id, member_id)` 唯一索引会让 N>1 的券领不到第二张。正确形状是把判定与写入合进一条 `INSERT ... SELECT ... FROM (SELECT COUNT(*) ...) AS quota WHERE perLimit IS NULL OR claimed < perLimit`（派生表绕开 MySQL 同表 insert+select 限制）。
- `T-24/T-25` 的重复释放：上一轮登记成「需新增释放记录表」。重审后：**订单状态本身就是天然的幂等键** ⇒ `cancelOrder` 的更新改成 `updateByExampleSelective(status=4, id AND status=0 AND delete_status=0)` 条件更新，0 行即不释放；配合 `cancelTimeOutOrder` 的逐单 `expectStatus=0`，两条释放路径现在都在 CAS 之后，且与支付侧 `markPaidById`（早已带 `AND status = 0`）**对称**了。
**没做的另一半（照实）**：`updateSkuStock`/`releaseSkuStockLock` 的 WHERE **仍无** `stock >= qty` / `lock_stock >= qty` 守卫。故意不加的理由：加了会把「重复释放」从**静默写成负数**变成**静默跳过**，两者都掩盖问题，而调用方已被上面的 CAS 挡住 ⇒ 守卫只剩防御纵深价值，等统一步验用真实读数判它有没有必要。
**代价**：① 限领判定从 Java 移到 SQL，`add()` 少了一次 `countByExample` 但错误文案变粗（「已经领完或不在领取时间范围内」覆盖三种原因）；② CAS 之后重复取消请求得到的是**静默无操作**而非报错（前端二次点「取消」看不出差别）；③ MySQL 必须是 5.7 语法（`docker-compose-env.yml:4`）⇒ UPSERT 用 `VALUES()`，别抄 8.0.19+ 的行别名。
**推翻条件**：统一步验若测出「同一订单被释放两次」仍存在（说明还有第三条释放入口），则回到释放记录表方案；若业务确认 `per_limit` 恒为 1，唯一索引可考虑但本仓数据并非如此。


---

## D35 热搜防刷不回退 D27，改加「每来源词数配额 + 形态过滤 + 黑名单钩子」
**为什么**：`T-33` 的一句话定性是「热搜刷榜」。读码后：D27 那轮交付的 per-(clientIp, word) `setIfAbsent` **已经把同一个词刷到第二次封顶**（每窗口 1 分），所以「重复刷一个词」这条路早就堵了。真正还开着的是两条侧门：① **换一个不同的词**就绕开去重 ⇒ 一分钟内可以把任意多个词塞进对全体访客展示的热榜；② 任何形态的字符串都能成为展示词（URL、markup、控制字符都会原样出现在每个人的首页）。
**落法**：`SearchHotwordServiceImpl` 三层。① `JUNK_KEYWORD`（`normalize` 内并入）拒掉 `< > " ' \ |`、控制字符、`http(s)://`、`www.`、`.com/`、`.cn/`、`javascript:`；② `search.hotword.max-words-per-window`（默认 20）配一个 `...:dedup:quota:<ip>` 计数器，窗口与去重窗口同长；③ `search.hotword.blocklist`（逗号分隔，默认空）按「包含」匹配，**词表内容由业务给，代码只留接缝**。
**没做的两条（照实）**：① **按会员限频**做不了 —— mall-search 的 pom 里没有 sa-token，`record()` 拿到的只有 IP；② 把去重粒度改回真实客户端 IP 的前置仍是网关 `trusted-proxies`（D27 的推翻条件没变），在那之前任何"按客户端"的配额都是**假粒度**（经网关的匿名流量共用网关那一个地址）。
**代价（三条）**：① 配额是按 IP 的，NAT/校园网出口下的正常用户会互相挤占这 20 个词；② 形态过滤会拒掉**真的**含 URL 的检索意图（这类词进热榜本来就没价值，判定是"宁滥"）；③ 正斜杠**故意不拒**（「iPhone 15/16」这种词会有），所以单看这条不是路径注入防护，上传侧的目录回溯另有 `safeName` 管（D36）。
**推翻条件**：网关配了 `trusted-proxies` ⇒ 配额粒度自动变真实，届时把 20 这个值重新校准；或业务给出正式敏感词表 ⇒ `blocklist` 接缝填内容，不需要再改代码。

## D36 上传只信文件头、对象名只由服务端生成；**OSS 的 `AccessKeyId` 不回显问题不存在**
**为什么**：`T-36` 的原话是「OSS/MinIO 上传无校验（路径穿越、policy 回显 AK）」。取证结果与原话有两处出入：
- **真前置缺陷是鉴权**：网关白名单里躺着 `- "/mall-admin/minio/upload"` ⇒ 匿名可往**公开只读桶**写对象（B2 当轮登记过这个双重缺口但没动）。上传校验做得再好也不改变「谁都能调」这个事实，所以先摘白名单。
- **「policy 回显 AK」不成立**：`OssServiceImpl.policy():76` 回的是 `AccessKeyId`，这是 OSS PostObject 签名协议的必需字段（前端要带 `AccessKeyId` + `policy` + `signature`），`SecretKey` 不出服务端。**照任务单去"修"就是把上传改坏**，所以这条明确不改。
- **对象名与类型都来自调用方**：`MinioController.upload()` 用 `日期/ + getOriginalFilename()` 拼 key ⇒ `../` 可写桶内任意路径、同名即覆盖既有对象；`contentType` 也直接取客户端声明。
**落法**：`detectImageExtension(head)` **只看文件头魔数**（png/jpeg/gif/bmp/webp，认不出即拒）；对象名改 `日期/UUID.ext`，扩展名由判定结果给（客户端名字连参与都不参与）；`safeName()` 只用于回显给前端的名字（去目录、限字符集 `[A-Za-z0-9._-]`、截断长度）；空文件拒；`delete(objectName)` 挡 `..` 与绝对路径。
**为什么不用扩展名/`contentType` 白名单代替魔数**：那两个都是调用方说了算的元数据，改一个文件名就是 `shell.png` 变 `.html` 的常规绕过；而本桶是**公开只读**，一旦存进 `.html`/`.svg` 就等于在自己的域下发脚本。
**代价（四条）**：① 这个端点从此**只能传图片**（原用途就是商品图，但如果有运维拿它传过 csv/zip，会被拒 —— 需要非图片上传就单开一个带独立策略的端点）；② 魔数判定认前 12 字节，**不校验完整性也不防"头对身错"**（一个以 PNG 头开头的任意文件仍会被存下来，只是扩展名与 contentType 会谎称它是图片，浏览器按 `image/png` 渲染而不是执行 ⇒ 残余风险是"垃圾文件占桶"，不是 XSS）；③ 白名单删除**在仓库里已改、运行时未生效**，Nacos 那份副本属既有键修改，需批准同步；④ 每次上传/删除仍各建一个 `MinioClient`（既有写法，本轮没顺手改，属性能不是安全）。
**推翻条件**：需要支持非图片附件 ⇒ 另建端点并配独立的 content-type 策略；或整体迁到阿里云 OSS 直传（`policy` 那侧再补 `content-length-range` 之外的类型条件）⇒ 本端点下线。


---

## D37 日志脱敏走「白名单 + 子串双闸」，并且**不给未知异常加 catch-all handler**
**为什么**：B6 的两项都有「看起来一行代码就能收口、实际会推翻已实测判据」的陷阱。
- **脱敏**：`WebLogAspect` 把 `@RequestBody` 与整个响应体原样写进 `WebLog`，而 `logback-spring.xml` 的 `FILE_DEBUG`/`FILE_ERROR` 是**真落盘**（root level 还是 DEBUG）⇒ `/sso/login` 的 `password`、`/sso/login` 响应的 `token`/`tokenHead`、支付宝回调的 `sign` 都在文件里。黑名单式（只遮 `password`）不够：凭据字段名散在入参、响应、回调三处。
- **异常兜底**：`GlobalExceptionHandler`（mall-common）被 admin/portal/demo/gateway/monitor **同时扫到**。给它加 `@ExceptionHandler(Exception.class)` 会连带把 `NoResourceFoundException`、`HttpRequestMethodNotSupportedException`、`HttpMessageNotReadableException` 接成 `HTTP 200 + code:500` ⇒ **B1 已实测的「dev 端点关闭时 `paySuccess` 返回 HTTP 404」当场失效**，B5 待测的「`GET /delete/{id}` 是 405 还是 404」也失去意义；而收益有限（Boot 3 默认 error body 不含异常信息：`server.error.include-message=never` —— **此条是配置事实，未在本仓实测**）。
**落法**：① 脱敏收在新 `WebLogSanitizer`：精确键表 + 子串表双闸（`userPassword`/`refreshToken` 这类派生命名由子串兜住）、递归且**返回新树**（就地改写会把 token 从响应里抹掉，那就不再是日志问题而是业务故障）、字符串统一截断；② `T-40` 只补前半 —— portal/admin 各一个 `@ControllerAdvice @Order(0)` 处理 `NotLoginException`/`NotPermissionException`（**为什么不放 mall-common**：sa-token 不在它的依赖里，硬加可选依赖会让"扫不扫 common"变成分叉点；mall-common 那个 advice 无 `@Order` 即 LOWEST_PRECEDENCE，所以服务侧必须显式排序才抢得到）；③ 未知异常保持容器语义，逐类登记的决定交用户。
**代价（四条）**：① 白名单是**穷举式**的，新增一个叫 `passCode` 的字段就会漏网 —— 长期正确形状是字段级注解（`@SensitiveField`）或「凭据只进专用 DTO」，本批未做；② 子串匹配会误伤（`deviceToken` 之类也被遮），日志可用性换安全性，是**故意的**；③ `mall-search` 仍无请求日志（它只扫自己的包，切面从没在那儿实例化）——打开与否属日志策略，没顺手开是因为切面 + logstash appender 一起进来会改变该服务的日志形态；④ 404/405 保持真状态码意味着**前端只按 `code` 判分支的逻辑对这两类是失效的**（与 D18 的 429 同族问题）。
**推翻条件**：用户要「所有异常统一 body 码」→ 那就必须同时改前端分支逻辑，并按异常类型逐类登记（404/405/400 是否保留 HTTP 语义要先定）；或字段级注解方案落地 → 替掉这张表。


---

## D38 JWT 签名密钥外置到 Nacos/环境变量：三处必须同步、双密钥灰度**不支持**，所以走"低峰一次性轮换"
**用户 2026-09-21 19:4x 拍板 b**：「企业级安全基线：硬编码密钥 = 高危漏洞，无论当前是否可被直接利用；JWT 密钥是皇冠密钥，一旦泄露无法靠改密码止损」。同时**明确不选 c（清 git 历史）**，理由与我一致：强推破坏所有本地仓库与 CI 缓存，且已泄露的密钥可能早被镜像/爬虫抓走，**作废比删除有效**。

**取证出来的两条硬约束（都影响方案能不能照原样落地）**：
1. 🔴 **这把密钥被三个服务共用**，改就必须三处一起改：`mall-admin/.../application.yml:115`、`mall-portal/.../application.yml:149`，以及 **`mall-gateway`** —— 网关在 `com.dev.mall.util.StpMemberUtil:47` 也装了 `StpLogicJwtForSimple`，`SaTokenConfig.java:61` 用它 `checkLogin()`，**但网关仓库 yml 里没有 `jwt-secret-key`** ⇒ 它的密钥只能来自 Nacos 的 mall-gateway 配置。**三处不一致 = 网关与服务互相验不过签名 = 全站 401**，所以轮换前必须先只读核对 Nacos 上三份配置的现状。
2. 🔴 **sa-token 1.42.0 不支持双密钥并行验签**（读 `sa-token-jwt-1.42.0-sources.jar` 实证：`StpLogicJwtForSimple.jwtSecretKey()` 只取 `getConfigOrGlobal().getJwtSecretKey()` 这**一个**字符串，为空则 `SaJwtException("请配置jwt秘钥")`；`createTokenValue`/`getExtra` 全走它）⇒ 「新密钥 + 旧密钥双验证跑 24 小时」这条**要么自写一个 StpLogic 子类覆盖签名/验签为"先新后旧"（约几十行 + 一个开关），要么放弃**。本仓建议**放弃双密钥**，改按用户自己列的另两条：低峰期执行 + **主动清会话**（`StpUtil.logoutByLoginId` 或清 Redis `satoken*` 键），因为反正一次轮换就把旧 token 全作废，双密钥窗口的收益远小于多出来的复杂度。
3. 顺带确认：yml 里写的是 `token-style: uuid`，但两服务都装了 JWT Simple 的 StpLogic ⇒ **实际签发的是 HS256 JWT**（B2 实测：本地用仓库常量算出的签名与服务端字节级一致）。**别被 `token-style` 那行误导成"密钥没用"**。

**Nacos 侧的加密与权限（用户要点第 1 条）现实约束**：Nacos OSS 版**没有内置配置加密**，`KMS` 属云厂商托管版；要靠 Jasypt 就得引 `jasypt-spring-boot-starter` 并解决"**主密钥从哪来**"（仍是环境变量/KMS，问题只是上移一层）。所以本机的落地形状是：**真值只在 Nacos（Nacos 自身要开鉴权 + 审计），仓库里永远只留 `${SA_TOKEN_JWT_SECRET}` 占位符**。Nacos 的 `nacos.core.auth.enabled` 与只读账号隔离属运维项，本机现状未核实 ⇒ 记在待办里。

**防再次提交（已做）**：`document/sh/secret-scan.sh` + `.git/hooks/pre-commit`（只扫会被运行时读到的 `yml/properties/java/xml/sh/ts/js`，**不扫 docs/logs/error**，否则等于惩罚写取证记录）。已两轮实测：全仓扫出**恰好那两行**（阳性对照）；植入假密钥后 `git commit` 被拦且没有产生提交。误报修过一次（`ACCESS_KEY_SECRET` 判据最初会命中 `OssConfig` 的**字段名**，改成必须跟字面量赋值）。应急放行 `QODER_SECRET_SCAN_SKIP=1`，用了就要在 `logs/` 写原因。CI 侧扫描（truffleHog/gitleaks）**待接入**：本仓库当前没有任何 `.github/workflows`，且 GitHub 443 间歇不通。

**执行顺序（不能在无 Nacos 的会话里做）**：起 Nacos → 现场 `openssl rand -base64 64` 生成（**不落任何文件、不进对话记录**，直接写进 Nacos）→ 三处 dataId 同步该键 → 仓库 yml 改占位符（**无默认值**，让它 fail-loud 而不是回落到某个常量）→ 低峰重启三服务 → 判据：新登录可用、**旧 token 一律 401** → 全员重新登录公告。⚠️ 反序就是全站宕机：yml 先改而 Nacos 没配 ⇒ `jwtSecretKey()` 直接抛异常，登录接口 500。

**90 天轮换 / 变更审计 / 提前公告**属运维日历与流程，代码侧无需改动，已登记为运维项。

### ✅ D38 落地读数（2026-09-21 21:1x~21:2x 统一步验轮执行，两处前提被实测修正）

八步全部走完并留读数（逐条在 `logs/2026-09-21-统一步验-环境与B4.md` §3.2），但**本 D 的判断要按实测改写三条**：

1. **「三处使用方」的真实形状是「两处配了、一处根本没配」**：`grep -rn "jwt-secret-key" --include=*.yml` → 只有 admin:115 与 portal:149；网关 `sa-token` 段（`application.yml:124-147`）**没有**这个键，Nacos 四个 dataId 也 `grep` 不到。而**改前**测「会员/后台 token × 直连/经网关」四种走法全部 `code:200` ⇒ **「不同步 = 全站 401」这条风险描述不成立**。同步仍然要做（语义一致 + 为将来换 `Stateless` 铺路），只是别按 P0 全站故障记账。
2. **「换密钥 ⇒ 旧 token 失效」不成立 ⇒ 步骤 7 的主动清会话从"建议"变"必需"**：轮换前签发的那枚 token 换密钥后**仍 `code:200`**；清掉 52 个 `Authorization:*` 键后同一枚才 `HTTP 200 + code:401 暂未登录或token已经过期`，重新登录又 `code:200`。根因：`StpLogicJwtForSimple` 下 token 串实质是 **Redis 会话的键**（键名实测 `Authorization:memberLogin:token:<jwt>`，无 `satoken` 前缀）⇒ **签名不参与登录判定**。这与 B2 的「持仓库常量离线伪造三种做法全 401」是**同族两条证据**：在这套配置下 JWT 密钥**不是登录承重件**。⚠️ 由此引出一条**新口径**（交用户）：要不要改用 `StpLogicJwtForJwt`/`Stateless` 让密钥承重？不换的话"轮换密钥"的实际收益 = 让**旧会话**失效（等价于清 Redis），而不是让**伪造能力**失效。
3. **执行结果与两条 D22 例外**：真值 `secrets.token_hex(48)`（96 字符纯 ASCII，**未落文件/未进对话/未进提交**，只留指纹 `4d8badb60499` 供三处交叉核对）→ 发布 `mall-{gateway,admin,portal}-dev.yaml`（各 `post=http200 true`，三个服务日志同时刻 `Refresh keys changed: [sa-token.jwt-secret-key]`）→ 仓库两处改 `${SA_TOKEN_JWT_SECRET}`（**无默认值**）→ 重启三服务（gateway 14.242s）→ 判据「新登录可用 + 四种走法全通」✅。⚠️ **「记下可回退的历史版本号」这台 Nacos 做不到**（`v1/cs/history` → 410、`v3/console/*` → 404、`v3/admin/*` → 403），已用「发布前本机快照 + md5（`c49fb00d0b11`/`aa4df3c20fa5`/`d7695c4a0e08`）+ 重发快照即回退」替代；且 **v1 `GET /cs/configs` 发布后读回的是旧内容**，发布判据不能靠读回。
4. **代价（要认）**：现在起 `mall-admin`/`mall-portal` **必须有 Nacos 才起得来**（离线 `mvn spring-boot:run` 或 CI 不带配置中心会启动失败）。这是刻意的 fail-loud；真需要离线就用 `SA_TOKEN_JWT_SECRET` 环境变量注入，**不要给 yml 补默认值**。


---

## D39 异常兜底只加「外部依赖失败」一族；搜索开日志但关响应体；root 降到 INFO 但显式保住 SQL
> ✅🔴 **2026-09-22 04:0x 实测收口 + 一处更正（缺陷 `T-43`）**：本决策的「逐类登记」确实漏了超时族 —— 停中间件容器有两种形态：**JVM 刚建连时是 `RedisConnectionFailureException`（拒连，原本就在清单里）**、**长连接在场时是 `QueryTimeoutException`（超时，原本不在）** ⇒ 只补一种必然再漏一次。修法就是在本决策的框架内加一类：`@ExceptionHandler(... , TransientDataAccessResourceException.class)`，**仍然不加 catch-all**（新单测反向断言 `DataIntegrityViolationException`/`NonTransientDataAccessResourceException` 不在清单里，坏 SQL 不被洗成「服务暂时不可用」）。实测：停 redis 后两个接口都回到 `HTTP 200 + code:500 服务暂时不可用，请稍后重试`，纯 DB 接口不受影响，advice 有 `外部依赖不可用 type=` 日志。🔴 同时更正本文件与统一步验 Ⓒ 里那句「起了容器不立刻自愈（20~60 秒）」：**不成立** —— 本次 `docker start mall-redis` 后 12s 就 `code:200 获取验证码成功`，中间几次 500 的真实原因是 **60s 发送频控**（T-26 那条业务规则），我把「被频控」误读成了「未自愈」。

> ✅ **2026-09-22 00:0x 统一步验 Ⓒ 实测追加（不改本决策，但补上一条被证实的漏口与一条被保住的语义）**：① **「不给 `Exception` 加 catch-all」的代价实测出来了** —— 停掉 `mall-redis` 后 `/sso/getAuthCode` 与 `/sso/login` 都是**裸 `HTTP 500` + Boot 原生 error body**，实际抛的是 `io.lettuce.core.RedisCommandTimeoutException`（`docker stop` ⇒ 端口黑洞 ⇒ 超时而不是拒连），不在 `GlobalExceptionHandler:43-44` 登记的三个类里 ⇒ 判据 `T-40附带` **不通过**，登记 **`T-43`** 等口径。② **「保留 404 语义」这一半被实测保住了**：同一 JVM 里 `mall.order.dev-endpoints.enabled=false` 时 `POST /order/paySuccess` 仍是 **`HTTP 404`**（没被接成 `200+code:500`），阳性对照 `/sso/login` 仍 `code:200`。③ 掩码半边实测：今天的日志里 `password`/`token`/`tokenHead` 明文 **0 次**、掩码形态在位（改前对照：09-20 的 portal 日志 13 条密码全是明文）；**漏的是 `getAuthCode` 响应 `data` 上的裸串**（验证码与手机号同行）⇒ 登记 **`T-44`**。取证 `logs/2026-09-22-统一步验-B6日志观测与兜底.md` §2.3/§2.6/§2.7。

**用户 2026-09-21 20:2x 三件一起拍 b，并说「按推荐的做」**。三条的共同点是都有一条会咬人的耦合，先记下证据。

**1）异常兜底：只加 `DataAccessResourceFailureException`/`RedisConnectionFailureException`/`ResourceAccessException` 三类。**
- **为什么不再宽**：加 catch-all 会把 404/405/400 一起接成 `HTTP 200 + code:500`，**直接推翻 B1 已实测的「dev 门控关掉时 `paySuccess` 返回 HTTP 404」**，并让监控/重试/CDN 失去状态码。逐类登记才是可收敛的形状。
- **为什么这三类值得现在加**（新取证，它改变了 D37 里我对收益的判断）：C 端 `mall-app-web/src/utils/http.ts:98` 是**先判 `statusCode` 是否 2xx、再判 `body.code`**，非 2xx 分支读的是 `res.data.message`，而 Boot 3 默认 `server.error.include-message=never` ⇒ **真 500 时用户只看到「请求错误」，我们也拿不到上下文**。所以转成 body 码不是语义洁癖，是把"出错有原因"这条捞回来。
- **同时不给 `e.getMessage()`**：那条里是 `jdbc:mysql://…?password=…` 这类信息，正是要防的外泄面（网关侧 B2 同处理）。固定文案「服务暂时不可用，请稍后重试」+ `LOGGER.error` 带全栈。
- advice 加了 `@Order(100)`，portal/admin 的 SaToken advice 是 `@Order(0)` ⇒ 专用响应仍先匹配，将来加更宽 handler 时不会抢错。
- **✅ 三条单测**（`GlobalExceptionHandlerTest`）：三类转 `code:500` + 固定文案、断文案里不含 `jdbc`/内网 IP/`password`、**反向断言 `ApiException` 的既有形态没被改坏**。

**2）`mall-search` 开请求日志，但 `mall.log.log-result=false`。**
它此前一条应用日志都没有（切面在 `com.dev.mall.common.log`，而启动类只扫 `com.dev.mall.search`），现在用 `@Import({RequestParamGuardConfig.class, WebLogAspect.class})` 接上。
**为什么必须同时能关响应体**：搜索返回整页文档，`WebLogSanitizer.toJsonLike()` 会把**整棵对象树序列化出来**，而 `max-value-chars` 只截断"写出去的字符串"——**省不了序列化本身的 CPU/内存**。所以新增 `log-result` 开关（portal/admin 默认 true 不改行为，搜索侧置 false），代价是搜索侧日志没有"当时返回了什么"这一项，需要时开开关重启即可。

**3）`logback-spring.xml` 两处 `<root level="DEBUG">`（`:190` logstash 分支、`:211` 本地分支）降到 INFO，但显式加 `<logger name="com.dev.mall" level="DEBUG"/>`。**
- **关键耦合**：MyBatis 的 SQL 日志走的是 **mapper 接口所在包**的 logger（`com.dev.mall.mapper.*`），只降 root 会**顺手把 SQL 日志干掉** —— 而 B1~B3 几轮排障全靠它。所以两条一起改。
- 本地分支那条 logger **不挂 appender-ref**（交给 root 的 CONSOLE/FILE_DEBUG），否则同一条日志会被双写。
- 生产取向（root 与 `com.dev.mall` 都 INFO）留到上线前一起切；届时要一并收掉 `loggers` 端点的匿名写权限（B2 移交件）。

---

## D40 mall-common 里"只在 servlet 栈有意义"的 bean 一律加 `@ConditionalOnWebApplication(SERVLET)`，不靠调用方小心

**来源**：2026-09-21 统一步验轮第一次真起服务，`mall-gateway` 连炸两次同一个 `NoClassDefFoundError`（取证 `logs/2026-09-21-统一步验-环境与B4.md` §2）。

**根因（不是依赖问题）**：`MallGatewayApplication` 在 `com.dev.mall` 包下、pom 依赖 mall-common（只 exclude 了 `spring-boot-starter-web`/`data-redis`）⇒ **组件扫描会把 common 里带 `HttpServletRequest` 签名的 bean 一起吃进来**；而 AspectJ 的 `AspectMetadata` 与 Spring 的 bean 内省都在**装配期**调 `Class.getDeclaredMethods()`，这会**急切解析方法签名里的类型**，WebFlux 侧没有 `jakarta.servlet` ⇒ 启动即失败。两个炸点分别是 **B6 为「IP 取值可单测」新加的** `WebLogAspect.resolveClientIp(HttpServletRequest, boolean)` 与 **B4 新加的** `RequestParamGuardInterceptor`（`HandlerInterceptor` 的签名里必然有 servlet 类型，改不掉）。

**为什么选"条件注解"而不是别的三种**：
- 改签名绕开反射（把参数拆成 `String remoteAddr, String xff`）：能让网关起来，但**下次谁再往 common 加一个 servlet 类型的方法签名就再炸一次**，且失去"可单测"这个收益。
- 让网关 `excludeFilters` 掉这两个类：把"谁扫了谁"的规则散落到每个下游，比现状更难推理。
- 干脆扩 `MallGatewayApplication` 的扫描范围到 `com.dev.mall.gateway`：动的是一条既有全局约定（B1 已实测过"扫不扫 common"决定 advice 是否生效），风险面比收益大。
- ✅ 条件注解把语义写在类头上：**「按 HTTP 请求记日志的切面 / 按 MVC 拦截器做的入参守卫，只存在于 servlet 栈」**，一劳永逸且不需要下游知道。

**代价与后续**：① 网关侧永远不会有这条切面/守卫（本来也不该有，它是 WebFlux），若将来要给网关做请求日志得走 `GlobalFilter` 另写一套；② **对靠 `@Import` 接入的 `mall-search`，条件注解是否被求值** —— ✅ 已实测：统一步验 `B4覆盖` 那条 `GET :8081/esProduct/search/simple?pageSize=100000` → `code:404` 成立，2026-09-22 第②步再往同一条 `@Import` 里加 `InternalAuthConfig.class` 也照常装配（守卫真回 401），不必换注册点；③ 🔴 **推翻一条 deferred 模式的隐含假设**：「`-am compile` 过 + 纯单测绿」= 安全 —— 实际上编译期**看不出扫描面问题**，所以 `mvn -o test` 43 全绿的那几批里藏着一条会让网关起不来的改动。**任何改 `mall-common` 的批次，收口至少要起一次网关**（已写进 `docs/operations/runbook.md` §3.2）。


---

## D41 服务间调用只有**一套**内部鉴权：`X-Mall-Internal-Token`＝env + Nacos 同名键、无默认值、缺失 fail-loud；后台退款的身份边界由它承担

**来源**：2026-09-22 12:09 用户拍板 D-2 选 A（`T-13` 的核心缺口，队列「12:09 用户拍板」表第一行）。

**为什么必须有这条**：Q9 的验收第③条是「直连 `localhost:8085` 打内部退款接口，无凭据必须被拒」。而实测**本仓没有任何在用的内部凭据机制**（`grep -rln "X-Internal" 或 "internal-token" 或 "InternalAuth" 或 "RestTemplate" 或 "WebClient"` 三模块均无输出）。Feign 走服务发现**直连、不经网关** ⇒ 只靠网关白名单挡不住，`ums_menu` 藏菜单更不是接口保护（`docs/security-review.md` §10 已记）。

**定死的规则**：内部 token 是**部署必需凭据**，任何环境都不提供默认值，缺失就显式失败（启动失败或请求失败）。反过来说，一旦允许 `internal-token: ""` 还能起来，就会滑向「配置没配 → 鉴权拿到空值 → 某处把空值当合法 → 内部接口裸奔」。禁止写死 yml（本仓已判过硬编码凭据高危），本轮也不引 mTLS 与网关签名。

**为什么是「一套」而不是两套**：`T-13`（② 选 c：各服务自己加鉴权）与 ⑤「ES/DB 写成功后单条重建」的前置**是同一件事的两半**，分两次做必然长出两套机制。落点：portal 提供内部接口侧加 filter 校验，admin/search 作为调用方与后续被直连方各配同名键。

**先例的真实形状与它的坑**（🔴 这条决定实施判据的写法）：`SA_TOKEN_JWT_SECRET` 那套外置**已在仓库里成立** —— `mall-admin/src/main/resources/application.yml:117` 与 `mall-portal/.../application.yml:151` 都是 `jwt-secret-key: ${SA_TOKEN_JWT_SECRET}`，🔴 **花括号里没有 `:` 默认值**（复跑 `grep -rn "SA_TOKEN_JWT_SECRET[:}]" --include=*.yml .` 只出这两行 + 两份 target 副本），所以没配环境/Nacos 就起不来。但同一轮实测发现**网关从来没配过那个键**（`docs/decisions.md:255`）而四种走法全通 ⇒ **「Nacos 里有 dataId」不等于「服务读到了」**。所以本条的判据必须是**逐服务显式配 + 每个服务单独验一次 fail-loud**，不许按配置存在推定生效。

**⚠️ 「零在用的」不等于「没有候选」**（2026-09-22 就地补记；上一版这里只写了"没有在用的机制"，提交信息却声称已记候选 —— 那句是过度声明，本次补齐）：sa-token 1.42.0 自带同 Token 机制，`cn/dev33/satoken/same/SaSameUtil.class` 与 `SaSameTemplate.class`（外加 `SameTokenInvalidException`）在本地仓库的 jar 里**实测存在**，但本仓 `grep -rn "same-token|sameToken|SaSameUtil" --include=*.yml --include=*.java mall-*/src` **无命中** ⇒ 没在用。它的语义是**短时临时 token**（每次调用现取、带过期），与本条选的「静态共享密钥 + 无默认值 fail-loud」不是同一件事：临时 token 要处理取用时机与 clocks skew，而 `T-13` 的诉求是"任何服务被直连时都能拒"，静态键 + 前缀守卫更好逐服务复用。**结论仍是按 D-2=A 做**，候选记在这里，免得下一轮把"没有在用的"读成"没有可选项"、或反过来拿它推翻已拍的口径。

**✅ portal 侧的逐服务读数（2026-09-22 13:4x 真跑；凭据值走本机环境变量，收口即删，不落仓库与日志）**：直连 `:8085/internal/returnApply/4/refund` —— 无凭据 **真 HTTP 401** `缺少内部凭据`、错凭据 **401** `内部凭据无效`、对凭据进到业务层（`code:500 退款通道未开启`）；C 端旧路径直连 **404**；带对凭据**经网关**打 `/mall-portal/internal/...` 仍是 `401 暂未登录` ⇒ 凭据不能替代登录态。同轮清掉 D40 那条硬账：改了 `mall-common` 之后网关照常启动（Netty 8201）。⚠️ **2026-10-01 批104 更正**：~~admin 目前没有内部接口~~ 已不成立 —— admin 现有**五个** `/internal/` 控制器（`InternalProductIndexSyncController`（`/internal/product/index-sync/failures|replay`）、`InternalProductSkuController`（`DELETE /internal/product/{pid}/sku/{skuId}`）、`StockReconcileController`（`/internal/stock`）、`InternalAiQueryController`（`/internal/ai`）、`InternalHelpController`（`/internal/help`）），都由 mall-common `InternalAuthConfig` 要 `X-Mall-Internal-Token`（🔴 但这些口各自的 HTTP 端到端守卫**仍未单独验** —— 本行"逐服务账没全清"的结论不变）。另两台服务自己的 `/internal/**` 守卫尚未单独验 —— search 的写侧仍挂在 `T-13`，这条"逐服务"的账没全清。

🔴 顺带纠正一条判据写法：**阳性对照本身要先证明它是活的**。第一次经网关的对照拿到 503，我差点据此写"网关路由不通"——真实原因是我那时已经把 portal 停了；重起 portal 才拿到 200。跑反证之前必须先看对照是否真的通过。

**2026-09-22 14:1x 用户批复与四条落地边界**：① **批准发布** `MALL_INTERNAL_TOKEN` 到 Nacos，理由「属于内部服务间凭据，与 D22 的 7 组业务配置同级」⇒ 这一枚不再逐次请示，但仍走 D22 四条硬条件；② 用户同时**确认 T-45 的修复必须保留**（`status=2` 才可退款是资损底线），除非业务方书面确认"确认退货即退款"是风控策略（如极速退款），否则不得回退，真要回退必须同步加"退货物流单号校验 + 签收回调"双保险；③ 三条 Checklist 在本机**不成立、已如实登记**：没有 prod namespace 可发（本机只有 public 下 6 个 `mall-*-dev.yaml`）、Nacos OSS 版没有内置配置加密/ KMS（见 `docs/decisions.md:243` 的实测）、「大规模 401 时降级为无鉴权 + 告警」这一条**与 D41 的 fail-loud 直接冲突**⇒ 默认不加该开关，等价做法是"改回正确值 + 重启 + 期间保持 401 并告警"，要真加必须显式、默认关闭、启动期 WARN 且带审计，需用户单独确认；④ 🔴 **轮换语义与 ③ 那把 jwt 密钥相反**：拦截器在构造期取到的 token 不是 `@RefreshScope` 对象 ⇒ **改 Nacos 里的值不生效，必须重启两侧服务**，否则 admin 会带着旧值全线 401。这条与「改密钥不会话不失效」正好是一对反例，做 runbook 时别照搬。

**2026-09-22 17:2x 用户选定口径 A（挪前缀，不给守卫加第二条 pattern），17:3x search 侧已接上**：`MallSearchApplication` 的`@Import` 加上 `InternalAuthConfig.class`，四个 ES 写端点从 `/esProduct/*` 整体挪进新的 `EsProductInternalController`（类级前缀 `/internal/esProduct`）⇒ 与 portal 的 `/internal/returnApply/**` 共用 `PATH_PATTERN = "/internal/**"` 这一条**结构性规则**，覆盖面不靠逐端点登记（"新增内部接口只往 `/internal/` 放"这条注释的语义边界没有被扩大）。路径契约由 `EsProductInternalGuardTest` 3 条钉住（反射读注解，改回旧前缀当场 1 红 —— 阳性对照做过）。🔴 **一处与 admin/portal 不同，运维必须知道**：那两个服务的真值由各自 dataId 下发，而 `mall-search-dev.yaml` 不在已授权的 Nacos 写入范围内 ⇒ **本机起 mall-search 必须给 `MALL_INTERNAL_TOKEN`**（env 或 `-D`），不给即 `Application run failed: Could not resolve placeholder 'MALL_INTERNAL_TOKEN'`（实测，fail-loud 与另两个服务同形）。要让 search 也"零 env 起得来"，需另外批准把同名键发布进 search 的 dataId。调用面复核：`mall-admin/src/main` 与两个前端仓 `src` 对`importAll`/`esProduct/delete`/`esProduct/create` 全 **0 命中**（前端只用 `/esProduct/search*`），网关白名单也只放行`/mall-search/esProduct/search/**` ⇒ 挪路径不破坏现有调用方。

**待决（依赖）**：被拒计数目前只有 WARN 日志；要做成 Micrometer 计数器需把 `io.micrometer:micrometer-core` 以 `provided` 加进 `mall-common`（新依赖，未擅自加；本仓 `management.endpoints.web.exposure.include` 已有 `metrics`，加完即可在 `/actuator/metrics` 看）。

✅ **14:5x 已加完（用户批准后），并踩到一个只能靠真环境发现的装配坑**：`ObjectProvider<MeterRegistry>.getIfAvailable()` 在 Boot 同时注册 `compositeMeterRegistry` 与具体 registry、且都不带 `@Primary` 时**静默返回 null** —— 现象是「WARN 日志有 3 条拒绝、`/actuator/metrics/internal.auth.fail` 永远 404」，不让任何测试变红、也不影响启动。现改为**优先绑 `CompositeMeterRegistry`**（只有绑到它，计数才会同时出现在端点与各导出器上）；实测读数 `COUNT=2.0`、`availableTags` 只有 `reason` 两个枚举值、tag 内无凭据也无带 id 路径。⚠️ 单测里是手工 `new` 注册表，**盖不到装配** —— 这条只有起服务验得到，别拿"64 条全绿"当它已验。

**代价**：① admin/portal/search 从此**必须有 Nacos 才起得来**（与 ③ 同族的刻意 fail-loud，离线 `spring-boot:run` 会失败）；② 真值不得进 git/日志/提交信息，`document/sh/secret-scan.sh` + `.git/hooks/pre-commit` 已在位；③ 内部凭据担保之后，**C 端退款接口必须同时摘掉**（D-2 与 D-3 是一对，只做一半等于开后门）。

🔴 **2026-10-13 批342 注记（mall-ai 侧的比对方式收成恒时；台账 B 段 21 行）**：本条落码时 Java 侧一直用 `MessageDigest.isEqual`（`InternalAuthInterceptor:76`），而 mall-ai 侧五个入口（`/analysis/comment` / `/analysis/reply-suggestion` / `/analysis/summary` / `/text2sql/query` 四处 + rerank 侧车 `/rerank`）都是 `!=` ⇒ **两侧不对称**。现在主服务四口共用一个 `_internal_token_matches`（`hmac.compare_digest`；未配置/头缺失一律拒 —— 与逐处旧守卫对缺失头的行为一致），rerank 侧车同口径。行为面（对/错/缺凭据 ⇒ 200/401）完全不变（那三档的既有判据照绿）；新增的是**结构性判据**：把 `hmac.compare_digest` 换成恒假替身 ⇒ 正确凭据也必须 401 —— 退回 `!=` 的等价写法会当场红（`tests/test_internal_token_compare.py` 6 条；变异枪实测退回 `!=` 时其余 81 条功能判据全绿，正是这一格非结构不可的理由）。

---

> 🔴 **2026-09-23 14:4x 用户裁定（拍板 ④）**：OPS-1 那份回滚 Checklist 里「出现大规模 401 时把服务降级为**无鉴权但记录告警**」那一条**不加**——它与本段的 fail-loud 是同一个滑坡的两端（宁可 401 也不裸奔）。加这道开关等于新增一种鉴权语义，真要走到那一步得单开一条 D 号重议，不在实现轮里顺手做。

## D42 Q9 主线之外的独立议题**明确不混入**：退款身份边界与 C 端接口删除属 Q9，其余七件各归各的排期

**来源**：2026-09-22 12:09 用户拍板，原话原则是「这次只动真正决定 Q9 生产语义的东西」。

**进 Q9 主线的三件**：D-1（`AlipayRefundServiceImpl.java:57-59` 整段删，第二参数改语义为 **operator 只记审计**、不参与判定；理由不是"换个字段"，而是**管理员与会员不是同一身份模型**）+ D-2（D41）+ D-3（删除 `POST /mall-portal/returnApply/{id}/refund`，不留恒拒——留着会让后来人不知道它是否有效 API）。删除的调用面已两仓复测：app 仓与 admin 仓 `refund` **0 命中**，回归网里无用例打这条路径。

**不进 Q9、各归一排期的七件**：`T-19`（进 DBA 评审，**禁止自动执行 DDL**）、`T-18`（单独申请运维窗口，队列参数建后不可改）、B3 秒杀额度**统一 CAS 含消费端回补**（状态由「移交用户不许做」改为「已定、另开一轮」；入口与回补用不同语义会重新制造竞态）、`T-42`（**先选 A：事务 + 空数组不动**，diff/upsert 属新语义另开）、sa-token **暂不**换成签名承重的 JWT 模式、Nacos 容器 env 明文凭据**记风险暂不动**、dev 端点 `cancelTimeOutOrder` 丢返回值与 `docs/security-review.md:163` 的表格劈列**顺手修**。`plan3` 入口由 `auto-after-gate` 改回 `false`（四个硬条件实测一条不满足）。

🔴 **`T-42` 选 A 附带的开工前置**（本轮取证加进来的，不在用户原话里）：`mall-admin-web/src/views/pms/product/components/ProductAttrDetail.vue:276-302` 显示前端在**改规格组合时会整体重算 `skuStockList`**（`:283` 先把数组置空再 concat）⇒ 「空数组不动」落地后，**「减少一个规格」不再删掉对应 SKU**，这是当前用户可见行为的改变，不是抽象的"要不要保留删 SKU 能力"。所以 T-42 那一轮第一件事是抓一次真实保存 payload，并在判据里加一档「取消一个规格 → 旧 SKU 应该怎样」的明确期望；不满足就不许勾。

**代价**：Q9 期间**不许**顺手把 JWT 模式、Nacos 凭据、DLX、CAS 一起带上（这是本次拍板的核心约束）；同时 `plan3_entry:false` 意味着第三份 AI 计划不会再被门禁自动放行，要用户手动开。


---

## 已知未做 / 未验（不是遗漏，是排期与依赖）

| 项 | 状态 | 卡在哪 |
|----|------|--------|
| 支付宝真实通道（回调验签成功分支、真实退款） | 未验 | `config` 里是 `your appId` 占位密钥，需沙箱参数 |
| 后台侧发起退款入口 | ✅ **已交付并实测**（队列 Q9-b/c/d，2026-09-22 11:0x~15:4x，D20 → D41/D42）：admin `POST :8080/returnApply/{id}/refund` 经 Feign 转调 portal `/internal/returnApply/{id}/refund`，凭据头 `X-Mall-Internal-Token`（**无默认值，缺了起不来**）；C 端那条 `POST /mall-portal/returnApply/{id}/refund` **已删除** | 读数：三档凭据（无凭据**真 HTTP 401**「缺少内部凭据」/ 错值 401「内部凭据无效」/ 对值进到业务层）、C 端旧路径直连**真 404**、`T-47` 十六路并发只有 1 路到达通道、`T-45` 状态门（`APPLY_FINISHED` 1→2）、后台按钮在前端仓 `mall-admin-web 9e0cd82`（`type-check` 与 `build` 均 rc=0，🟡 **浏览器未点过**）。🔴 **只剩「退款成功态回填」半边未收**＝等支付宝沙箱密钥（`B1`），`alipay.refund.enabled` 在其前保持 `false` ⇒ 实测到的只有「进到通道并标失败」，**不等于退款成功**。「给 mall-admin 配一套 alipay 密钥」这个选项已作废（D41） |
| ~~评价图片上传~~ ✅ **已交付**（2026-10-01 批88 源码级复核 —— 原写「未做」是**陈账**） | **（原文存档）** ~~未做 ✗ H5 侧无可用上传通道（只有 admin 有 minio 上传）~~ | 现状：C 端上传口 `POST /member/file/upload` 在（`mall-portal/.../controller/MemberFileController.java:42,58`），H5 侧**真在调**（`mall-app-web/src/apis/member.ts:69`、`pages/comment/publish.vue:24`「图片评价：选完即传」）⇒ 会员态上传已通，批29 乙组 Q1-c/d |
| 「忘记密码」流程 | 后端有接口、无短信通道 | 产品决定是否做 |
| CORS 生产收敛 | 开发期不动 | `GlobalCorsConfig.java:21-25` 是 `allowedOriginPattern("*") + allowCredentials(true)`，**比字面 `*` + 凭据更该收**；上线前必须换显式白名单（域名清单待运维给）。另：Nacos 侧 gateway 配置是否另有 `globalcors` **尚未核实**（验证时服务停摆，curl 空输出被误记为 0） 🔴 **2026-10-02 批122 已核实：没有** —— 隧道在跑，只读 `GET .../v1/cs/configs?dataId=mall-gateway-dev.yaml&group=DEFAULT_GROUP` = **200 / 358 字节全文**，内容只有 `spring.data.redis` / `logging` / `logstash` / `sa-token` 四段，**`cors`/`origin` 零命中** ⇒ 运行时 CORS 真值 = 仓库 `GlobalCorsConfig` 那一份，「上线前换显式白名单」这条照旧成立、且不再有待核项 |
| 普通下单库存 TOCTOU | ✅ **已修并实测**（2026-09-21 BUG-B4 / D34 改；判据读数在 2026-09-21 统一步验 Ⓐ 提交 `f9be915`，语义于 2026-09-22 Q5-a 固化进回归网 `OrderStockGuardIT`） | `lockStock` 已从「读-改-写绝对值」改成 `lockSkuStock`（`AND stock - lock_stock >= #{count}`，0 行即失败）。**实测两档**：`stock=5` 上 20 线程各锁 1 件 → 恰好 5 行、`stock` 不动、`lock_stock=5`、无负数；`>=` 边界 = 剩 3 买 3 放行、买 4 零行且**不留部分扣减**。取证 `logs/2026-09-21-统一步验-环境与B4.md`、`logs/2026-09-22-Q5集成测试-守卫SQL进网.md`、`docs/testing.md` §12。另一半（`updateSkuStock`/`releaseSkuStockLock` 的 WHERE 守卫）故意没加，理由见 D34 |
| 🔴 **本行原口径被批15 变异判掉**：`PmsProductServiceImpl.update` "无 `@Transactional`" **不成立** —— 接口 `PmsProductService.update():31` 自导入提交 748bde5 就挂着它（只摘实现类那行 = 四条判据全绿；接口与实现两份同时摘 = 回滚判据当场红） | 批15 已做（**改判为"把既有事务显式钉到被代理的类上"，不是新增能力**）＋ T-42 第一步与只读对账，见 **D51** | 本批只把 SKU 归属/取值校验提到第一个写操作之前（`validateSkuStockUpdate`），避免「校验失败时八张关系表已被 `deleteByExample` 清空」。加事务会连带影响 `relateAndInsertList` 的反射异常包装，需单独一轮 |
| 后台是否有「直接改 `lock_stock`」的能力 | 待定（用户口径） | 现在两条路径都不接受调用方提交值：`/sku/update/{pid}` 的 UPSERT 不更新该列，商品更新路径显式 `setLockStock(null)`（锁定库存只归下单/支付/取消链路）。若运维确有「人工纠正锁定数」的需求，应单开一个带审计的端点而不是放开这两条 |
| `getCurrentMember()` 共享入口未收敛 | ✅ **已修（2026-10-01 批105）** —— `UmsMemberServiceImpl:487` 后判空抛 `NotLoginException`（两行）⇒ 修后 HTTP 200 + `code:401`；判据 `CurrentMemberSessionGuardIT`（2 条，含阳性对照）+ 一发变异（摘掉判空 ⇒ 恰好新用例红，复现批97 那条 NPE）。**（原状态存档）** ~~有意不做（B3「别踩⑤」+ B4 自纠回退过一次）；批97 一手复现：票仍有效、会话没了（`DEL Authorization:memberLogin:session:<id>` 后同一张票打 `/sso/info`）⇒ HTTP 500 白标体；栈 `UserDto.getId()` NPE @ `:488`；匿名那条是 200+`code:401`；修法两行。~~ | **（旧「卡在哪」存档）** ~~匿名到达时仍会 NPE 成裸 500；根因归 `T-40`/`T-13`，改法要先有全量回归网（Q5）。~~ 🔴 **2026-10-01 批105 已修**：`:487` 后判空抛 `NotLoginException`（不返回 null，故不会把 NPE 推到调用点）⇒ 200 + `code:401`；门禁 **295** 不回退、单类 IT 2/2、变异有牙。 |
| ~~ES 与 DB 的同步链路~~ ✅ **已交付**（2026-10-01 批88 源码级复核 —— 原写「未做」是**陈账**；与 `AGENTS.md` §2 的「批58 更正」同口径） | **（原文存档）** ~~未做（**属功能范围决定，不是缺陷修复能顺手带的**）~~ | 现状：mall-admin 现证有 `feign/SearchIndexClient.java` + `service/ProductIndexSyncService.java` / `ProductIndexSyncServiceImpl.java`（`PmsProductServiceImpl` 在调它）⇒ 走的是原 (b) 档「写操作后异步 HTTP 同步单条」，并按 D53/D54 落**失败账** `pms_es_sync_fail_log`。（下表遗留的旧文仍说 mall-admin 完全不通知 mall-search（`grep "esProduct\|importAll\|mall-search" mall-admin/src/main/java` → 0 命中）。三档口径待用户选：(a) 现状手工 `importAll`；(b) 写操作后同步单条 `create/delete`（**Feign 走直连不经网关** ⇒ 被调方要先有鉴权形态，否则把敞口从"直连端口"扩成"服务间调用"）；(c) MQ 事件。见 `error/…B5后…` §4 |
| 匿名上传的运行时生效 | ✅ **仓库侧与运行时都已生效**（2026-09-21 统一步验实测） | 🔴 **旧稿那句「生效副本在 Nacos，需批准同步」是错的**：四个 dataId 只读核对 + `docker exec mall-nacos grep -ro 'minio/upload' /home/nacos/data/` → **0 命中** ⇒ 仓库 `mall-gateway/application.yml` 的 `secure.ignore.urls` 就是运行时白名单的**唯一真值**（注释已按实测改写，`application.yml:88-93`）。行为读数：匿名 `POST :8201/mall-admin/minio/upload` → `HTTP 200 + code:401 暂未登录`，阳性对照 = 同网关的匿名白名单路由 `seckill/sessions` 仍 `code:200`。取证 `logs/2026-09-21-统一步验-环境与B4.md:75-79` |
| 热搜词黑名单**内容** | 接缝已留，词表为空 | `search.hotword.blocklist` 默认 `''`，只有形态过滤在跑；敏感词表要业务给 |
| 直连 `:8081` 的**写侧**形态 | ✅ **已修并实测**（2026-09-22 第②步，见 D41） | 改前读侧通、写侧匿名真删得动（`T-32附带`）；改后四个写端点在 `/internal/esProduct` 下由内部凭据守卫覆盖：无凭据**真 HTTP 401**、错值 401、对值进到业务层、老路径直连四条真 404、经网关带对凭据仍 `code:401 暂未登录`。🔴 OS 入站规则仍按端口逐个配（B2 的 Q-04），**"挡得住外部"不是结论**，本步收的是"就算连上了也要凭据" |
| 未知异常的统一兜底（`T-40` 后半） | 有意不做（D37） | catch-all 会把 404/405/400 接成 `HTTP 200 + code:500`，直接推翻 B1 已实测的「门控关掉时 `paySuccess` 返回 HTTP 404」。要收得**逐类登记**且先定「4xx 是否保留 HTTP 语义」，属对外契约决定 ⇒ 交用户（`error/…B6后…` §4） |
| 凭据字段级脱敏（`@SensitiveField`） | ✅ **已实施（2026-09-24 批19 剩余半边，提交 `007cc2b`：11 文件 +248，其中 3 条断言进 `WebLogSanitizerTest`）** | 字段级注解 `@SensitiveField`：被标注字段一律遮成 `******`、**与字段名无关** ⇒ 新叫 `smsCode`/`idCardNo` 的凭据字段只需在 DTO 上标一下，不必再改名字表。🔴 **与穷举表并存、不替代**（`/sso/login` 两端 Map 形状无可标注字段），补表口 `mall.log.sensitive-keys` 照旧。⚠️ 未实测 = 真实 HTTP 请求日志行（判据只到单测层）；批19 那棒缺的五段日志已由 09-24 09:0x 见底轮补记 `logs/2026-09-24-见底自停第2轮-停用能力仍缺失与批19补记.md` |
| `mall-search` 的请求日志 | ✅ **已实施（D39 于 2026-09-21；批17 复核取证）** | 它只扫 `com.dev.mall.search` ⇒ 当时 `WebLogAspect` 从未在该服务实例化。D39 已用 `@Import({RequestParamGuardConfig.class, WebLogAspect.class})` 接上；**批17 复核**：切点只收 `*Controller` 后缀（同包 `@RabbitListener`/`@Scheduled` 线程不进），`mall.log.log-result=false`（只记入参与耗时，搜索整页文档不值当），Nacos dataId `mall-search-dev.yaml` 的 `logstash.enableInnerLog: false` ⇒ **不进 logstash**、只落本地文件 |
| 日志 root level `DEBUG` 与保留策略 | ✅ **已实施（2026-09-23 批17）** | `logback-spring.xml:190,211` 原为 DEBUG + portal yml `logging.level.com.dev.mall=DEBUG` ⇒ `logs/java/` 量很大。生产取向该收 INFO 并定滚动保留，属日志策略 ⇒ **2026-09-23 15:5x 已拍：按大小滚动 + 留 7 天**（拍板 #9，实施 = 批17）。**批17 落地**：root 已降 INFO 且保留 `com.dev.mall` DEBUG（不动日志面）；`mall-common/logback-spring.xml` 两处 `maxHistory` 默认 **30 → 7**（`SizeAndTimeBasedRollingPolicy` 按大小滚动本来就满足，`LOG_FILE_MAX_SIZE:-10MB`）；`maxHistory` 是 logback 自身属性 ⇒ **Nacos 下发不了、本批无发布动作**；判据 `LogbackRetentionConfigTest`（common 2 条，变异证明通过），默认门禁 **91 → 93** |
| 阶段五 搜索 | 检索+高亮**已实测**（D25/D26）；热搜词与防刷**已实测**（D27、`docs/api/search.md` §6，队列 Q3b 已交付） | — |
| 热搜的**每客户端粒度** | 未做 | 去重桶只能取到网关这一个 IP（见 D27）。要先在 `mall-gateway` 配 `spring.cloud.gateway.trusted-proxies` 让它追加真实跳，再回 `SearchHotwordServiceImpl` 改解析 XFF 最后一跳 |
| 阶段六 集成测试 | ✅ **已完成并实测**（队列 Q5，2026-09-22 00:43~05:5x，提交 `9aeecc1`/`4c0c157`/`c4ea030`/`fb7d67e`/`837dd69`/`cd5fa22`/`f84d613`） | IT 网内 39 条、八类合跑 43/43（必须带限内存 argLine）、并发类整条命令连跑 3 次全绿；全程**零生产代码改动**。⚠️ **「四个步骤收齐」不等于全测**：MQ 真投递与消费端回补、三个 `@Scheduled` 真触发、网关侧 401/CORS/429、ES/MinIO 链路、`releaseSkuStockLock`/`updateSkuStock` 无 WHERE 守卫、Redis 活动额度 CAS 六块**仍在回归网外**，逐条与理由见 `docs/testing.md` §5 末。🔴 **2026-10-02 批122 补记：末句「六块仍在网外」已过期** —— 六块里 **①②④⑥ 四块已进网、③ 走「零容器直驱真 `WebFilter`」那条路、⑤ 批11 已进网（丙档）**（`docs/testing.md` §5 的 2026-09-23 批10 注 + §12/§13 逐条）；**只剩已移交运维的 `T-18` 那一跳在网外** |
| 秒杀价/库存/限购数值 | 代定值 | ✅ **已拍「维持代定基线」**（促销价×0.9、每场 100 件、每人 1 件，作产品确认前默认；见 D19 与队列 09-21 拍板表 B2）|
| H5 / 后台的 **429 提示分支** | 🔴 **2026-10-02 批122 部分结清**：H5 半边**已在盘**（仓内级现证 `mall-app-web/src/utils/http.ts:119`、`apis/ai.ts:142-147`、`pages/seckill/index.vue:308`；来源提交 `faeb9bd`「真 429 走状态码分支给『人太多了』文案」），**admin 半边仍缺**（`mall-admin-web/src` grep `429` 零业务命中）。**（原状态存档）** ~~未做~~ | Sentinel 已能拦（已实测）；「前端只按 `code` 判分支」的老口径**在 H5 侧已翻面**（429 = 真 HTTP 状态 + 纯文本，D18 的唯一例外）→ 见 D18；剩余 = admin 侧的 429 分支（跨仓，归 admin 仓自己的批） |
| Sentinel 生产阈值取值 | 未定 | spike 只用 `count=1` 证明能力，真实 QPS 上限属业务口径 |
| 未登录**直连** `:8085/seckill/grab` 返回 HTTP 500 | 未修（既有缺陷，非 Sentinel 引入） | ⚠️ **旧版本这里写「全仓无 `@RestControllerAdvice`」是错的**（2026-09-21 12:0x 实测更正）：`mall-common/src/main/java/com/dev/mall/common/exception/GlobalExceptionHandler.java:15` 确有 `@ControllerAdvice`，且 `MallPortalApplication.java:10` 的 `@SpringBootApplication(scanBasePackages = "com.dev.mall")` 让它**在 mall-portal 里生效**（`mall-admin` 启动类在 `com.dev.mall` 包下同理；`mall-search` 在 `com.dev.mall.search` + 裸注解 → **不生效**，与 `docs/api/search.md:87` 刻意不扩扫描面互证）。但它只兜 `ApiException` / `MethodArgumentNotValidException` / `BindException` 三类（`:19,28,42`），**`NotLoginException` 不在内** → 它从 `StpMemberUtil.getSession:474` ← `UmsMemberServiceImpl.getCurrentMember:126` 裸抛成 500。走网关时被 `SaReactorFilter` 先拦成 `code:401`，只在绕过网关时暴露。**净缺陷应表述为「兜底缺 NotLoginException 与未知异常」，不是「无兜底」→ 归 T-40（BUG-B6）** |
| 生产环境的**超时订单取消入口** | ✅ **已恢复（09-23 批14 前置，D47）** | 门控后 prod 里 `/order/cancelTimeOutOrder` 实测 404、`OrderTimeOutCancelTask.java:13` 的 `@Component` 又是注释掉的 → 待付订单会**长期占着 `lock_stock`**。二选一里选了①：定时器改**配置开门控**回来（`mall.order.timeout-cancel.enabled`，dev/prod 各置 true），并给 SQL 加 `IFNULL(o.order_type,0)=0` 把秒杀单让给 `SeckillPreheatTask` 那把 60 秒扫描。原判据「**不按 `order_type` 过滤 → 秒杀待付单也在范围内」已翻面成断言（`PaymentCallbackIT.timeoutCancelDoesNotSweepSeckillOrders`，变异证明摘掉守卫当场红）|
| `cancelOrder` 第二层（memberId 过滤） | ✅ **已实测（2026-10-02 批125）** —— 该层没有对外入口可传 memberId（HTTP 入口永远传当前会员、MQ 传 null）⇒ 单测**直调二参签名**：`CancelOrderMemberFilterTest` 3 条（显式 memberId 并进条件 / null 配对对照 / 空集提前返回）+ 变异两发（摘 `andMemberIdEqualTo` 恰好红 ①、去 `!= null` 分支恰好红 ②）；门禁 308→**311** | **（原文存档）** ~~只有代码证据｜未实测｜该层是给「绕过 HTTP 直调 Service」兜底的，本仓没有任何对外入口能传 memberId → 只能等 Q5-B6 的 MockMvc/单测固化。本轮九条断言全部是 curl 黑盒证据，一条都还没进回归网~~ 🔴 后半句早已过期：那批黑盒断言现已全部进网（`docs/testing.md` §6 表 8 行 = 批2 `a487b1d` 五条 + 404 格 + 批123 满减分摊 + 批124 `readHistory` 归属；本行第二层 = 批125） |
| 事务注解**仍有一半只在接口上** | 部分收口 | 本轮把 `generateOrder`（`OmsPortalOrderServiceImpl.java:98`）、`cancelTimeOutOrder`（`:292`）、`cancelOrder` 两个签名（`:325`/`:332`）显式落到实现类（实测证明接口注解确实生效过：锁库存后抛异常 `lock_stock` 回滚）。但 `OmsPortalOrderService.java:24,30,42,48,79` 的接口注解**没删** —— 摘掉会连带影响 `paySuccessByOrderSn`（实现类 `:468` **没有**注解，全靠接口 `:79` 那条）。要收干净得先给 `paySuccessByOrderSn` 补实现类注解，再统一摘接口注解 |
| 老取消队列混用不同 TTL 会**队首阻塞** | 未处置（既有设计） | `mall.order.cancel.ttl` 只有 `x-dead-letter-*` 参数、无队列级 TTL，消息 TTL 逐条设（`CancelOrderSender.java:28`）。RabbitMQ **只对队首判到期** → 实测把 `normal_order_overtime` 从 120 分钟改成 1 分钟时，新的 60s 消息排在旧的 120min 消息后面**迟迟不到期**（本轮靠 `purge_queue` 才拿到干净对照）。生产若允许改超时时长，就会重现这个现象 |
| 后台服务的**网络暴露面**（`T-13`） | 未处置（属部署面） | 实测 admin 绑 `0.0.0.0:8080`，经 `192.168.1.13`/`192.168.100.1` 直连 `/actuator/health` 均 200（无 token）；portal 同绑但被 Windows 防火墙挡住 → **暴露与否当前由主机防火墙决定，不由应用决定**。根治要 `server.address=127.0.0.1` 或容器网络隔离/防火墙规则，需运维认（业务层 `@SaCheckPermission` 全仓 0 处，是另一条更重的路） |
| **sa-token 明文密钥**（`T-15` 清单） | 未轮换 | 实测仓库常量 `sa-secret-key123` **确实是后台 JWT 的 HS256 签名密钥**（本地算出的签名与服务端签发一致），但离线伪造/篡改 `loginId`/去 `rnStr` 三种做法**全部 `code:401`**（运行时要求服务端会话存在）⇒ 不可紧急。轮换 + 从 git 历史清除属不可逆动作，等用户授权；清单与证据见 `security-review.md` §4 T-15 行 |
| `deny-admin-path-without-rule` 打开的**前置** | 未做 | 需先补 6 条 `ums_resource` 登记 + 角色绑定（业务数据播种），且要考虑「规则表被清空时超管也被挡、重建入口本身在 `/mall-admin/**` 内」这个自锁问题。本轮实测到 `hlen` 最小=0 的空窗来自旧的 `del→hSetAll`，代码已修，但**运维手工删表**仍会复现 403 |
| 网关错误响应体的字符集 | 已按启动参数处置 | Sa-Token `SaReactorOperateUtil.writeResult` 用不带字符集的 `String.getBytes()`（javap 实测）⇒ 依赖 `file.encoding`。dev 启动必须带 `-Dfile.encoding=UTF-8`（runbook §1）。若将来要彻底不依赖启动参数，得替换掉 Sa-Token 的写出路径（自己写 UTF-8 字节），本轮没做 |
| 秒杀**活动额度可被写大**（B3 实测） | ✅ **已防（M0，2026-09-23 真跑）** | 见 **D44**：portal 新增 `lua/seckill-quota-cas.lua`，扣减/回补/补偿/钳位四个方向共用一把脚本并钳在 [0, 场次量]。改前复现：场次量 3 + 写 9999 ⇒ 五路全 SUCCESS、建单 5（订单 100~104）；改后：`describe` 一次压回 3、五路只成交 3、脏值 + 真 MQ 回补之后余量停在 3 |
| 秒杀**主队列 DLX**（`T-18`） | ✅ **秒杀那半本机已在位**；**普通订单那半仍缺** | 🔴 **更正本行旧读数**（原写「实测 `mall.seckill.cancel` 与 `mall.order.cancel` 的 arguments 都是 `[]`」——那是**过期**的）：2026-10-11 本机 `cm-rabbitmq` 现读 `rabbitmqctl list_queues -p /mall` ⇒ `mall.seckill.cancel` = `[{"x-dead-letter-exchange","mall.seckill.dlx"},{"x-dead-letter-routing-key","mall.seckill.cancel.failed"}]`、`mall.seckill.cancel.dlq` 在位 ⇒ **秒杀 DLX 三件套齐**（批64 在云机做的，随数据卷搬到本机）。✅ **`mall.order.cancel` 也已补齐（2026-10-11 本批）**：代码侧加 `QUEUE_ORDER_CANCEL_DLX` + `orderDlx()`/`orderCancelDlq()`/`orderCancelDlqBinding()`，并把 `orderQueue()` 改成带 `x-dead-letter-*`；迁移按 D42 顺序做（**停应用 → 证 `messages=0` → HTTP API 删旧队列 204 → 起 portal 重建 → 回读**）。🔴 **现读三行**：`mall.order.cancel` = `[{"x-dead-letter-exchange","mall.order.dlx"},{"x-dead-letter-routing-key","mall.order.cancel.failed"}]`、`mall.order.cancel.dlq` 在位、交换机 `mall.order.dlx` 在位 ⇒ **普通订单死信接线已存在**（不再是"靠 10 分钟扫描唯一兜底"） |
| 取消后能否重买（`T-19`） | ✅ **已实施（批18，2026-09-23 23:0x）** —— 甲档 = 只放开「超时未付取消」：退 `bought` 限购件数（与余量回补同一把 Lua）+ 唯一索引换含虚拟生成列 `active_flag` 的版本 + 开关 `seckill.return-quota-on-timeout-cancel`（一键降级，不动索引）。🔴 **本机 dev 库 DDL 由用户授权我执行；其他环境（生产等）仍待用户/DBA 执行**（D42） | 旧现状实测：被取消后同一会员再抢同一商品 → `LIMITED`（`bought` Hash 保留 + 纯键唯一索引）。落地后读数：`SeckillGuardIT` 8→**10/10**、`SeckillConcurrencyIT` **17/17**、门禁 **93** 不回退、变异两条各咬一处；「主动取消仍占位」那一半零改动保留。明细 `logs/2026-09-23-批18-T19甲档实施-超时取消退资格与索引放开.md` |
| 绕过网关直连服务时的 500（B3 的 T-22 残根） | ✅ **已修（2026-10-01 批105）**（原「未修（跨批）」）—— `:487` 后判空抛 `NotLoginException`（**不是**「返回 null」，故不触发旧文担心的「NPE 推到调用点」）⇒ 200 + `code:401` | **（原文存档）** ~~`UmsMemberServiceImpl.getCurrentMember()` 取不到会话即 NPE → 裸 500。它同时是 B6 `T-40`（兜底缺 `NotLoginException`）与 B2 `T-13`（端口暴露面）的交点，**不要在秒杀批里单独改**：`getCurrentMember` 是全仓共用入口，改成返回 null 会把 NPE 推到各调用点上~~ |

## D43 AI 计划（总纲第三部分）架构裁决：单进程单图、记忆归会员域、前端按载荷切；A2A／注册中心／三层记忆全否决

**来源**：2026-09-22 16:4x~17:4x 讨论轮。用户手上另有两份外部 agent 提案（① Supervisor + HandoffContext + A2A 协议 + Nacos Agent 注册中心；② 三层记忆：State 字段 + Redis `user_hints` + PG 长期画像）。用户 17:3x 就前端三条拍板：**URL 前缀 `StripPrefix=1` 且服务内不带 `/ai`**、**真流式为契约、伪流式为降级路径**、**C 端入口＝独立对话页 +「我的」金刚区 + 商详「问一问」带上下文**。

**七条裁决（写进正文，不留在聊天里）**：

1. **Agent 间不通信，只共图**。7 个 Agent 同在 mall-ai 一个 FastAPI 进程，协作＝顶层 `StateGraph` + 子图 + `Command(goto=)`。禁 Agent 间 HTTP/RPC、禁注册中心、**禁把「当前活跃 Agent」存在 Python 对象字段里**（那是重启即失忆、多 worker 即错乱的进程内状态），它必须是 State 字段。
2. **A2A 不采用**。同进程套 JSON-RPC 只加序列化与超时面；其 `input-required` 与 LangGraph interrupt 是同一件事的两种真相，必漂移；且它要第四种凭据并在链路中途改 scope——**签发端在 Java**，Python 自签即破 §3.1。触发条件写死：出现第二个需独立扩缩的 Python 进程、或接第三方 Agent 时再谈。
3. **Nacos Agent 注册中心不采用**。§二 把 `nacos-sdk-python` 锁「仅配置读取」，注册即越界；本机无 prod namespace（仅 public 下 6 个 `mall-*-dev.yaml`）；OSS Nacos 无加密/KMS ⇒ 含 `url` 的 Agent Card 明文可写 = 流量可被任意改址（SSRF）。**且 D41 已实测内部凭据不可热更**（改 Nacos 值须重启两侧），"能力热更新 + 凭据要重启"半新半旧就是 401 风暴的成因。
4. **交接契约进 State**：`current_agent` / `hop_count` / `agent_path` / `pending_topic`，**普通字段不得下划线前缀**（Pydantic v2 下前导下划线是私有属性、根本不进 checkpoint——这恰好废掉附件方案唯一的卖点）。防环判据 `next_agent in agent_path`（只看倒数第二个抓不到 A→B→C→A）；`hop_count>=2` 停止移交。**改道也走 resume 通道**，不开第二条状态通道；其前提是「未消费 interrupt 时重新 invoke 的行为」，列为 A1 探针判据，**不在文档里断言**。
5. **记忆两层，各有唯一真相**：会话内＝checkpoint（`thread_id={memberId}:{sessionId}`，全图**一套 State schema**，字段前缀分 Agent，不按 Agent 拆 thread）；跨会话＝**会员域**（`ums_member_statistics_info` / `ums_member_tag` / Mongo 浏览收藏历史，**唯一新增** `ums_member_ai_preference`）。三层记忆方案否决：`cross_session_hints` 进 State 会被固化进每个快照重放（陈旧画像永生）、Redis 在本仓可回收不能当真相、「会话结束时异步写」在本项目**没有可靠信号**（SSE 只有 disconnect，断连≠结束）。采纳它三条：降级为空画像、不存敏感项、提供自助清除。
6. **鉴权双要素**：`/internal/member/profile` 须同时验 `X-Mall-Internal-Token` **和** 该会员 aiTicket，`member_id` 只从票取、**参数不参与授权判定**（形状照 `MemberReadHistoryServiceImpl.java:63` 既有约束）。被否决的形态是外部方案里的 `DELETE /ai/memory/{memberId}`——那正是 BUG-B1 那轮定性的横向越权面。
7. **前端按载荷切、不按 Agent 切**：四类事件 `delta`/`card`/`ask`/`done|error`；加第 8 个 Agent 不改前端一行。**否决** Zustand/react-window/`EventSource`（两前端是 Vue3+pinia；`EventSource` 不能带自定义头 ⇒ aiTicket 送不出去，且本仓要编 `mp-weixin`）、否决复用**并不存在**的 `<ProductCard>`/`<OrderItem>`、否决 `poll`/`human-fallback` 第二端点（本仓无工单子系统，属"真没子系统"那一档，要做先立后端需求）。

**落点与不做的三件**：本裁决只改计划文本（批 A＝§3.4 与 S1–S5 共 12 处；批 B＝§九 前端补章 + 前缀全文统一），**不进队列、不建 `automation-queue-plan3.md`、不改状态头**——`plan3_entry: false` 是用户 09-22 12:09 亲手关的，不用创建文件替它开门。工期 22–28 → **29–35 人日**（+1 §3.4、+6.3 §九）。
**批 3 追加（17:5x，前端取证轮）**：为写 §九 的详细设计，实读 `mall-app-web` / `mall-admin-web` 两仓 + 后端接口与表的存在性，**推翻三条我自己上一轮写进 §九 的话**：① 「B 端三面板挂进已有页面的操作列」不成立——admin-web 没有评价管理页（`src/views/` 无 comment、`src/apis/` 零调用），`ums_risk_event` 表根本不存在，三者都是新建页（FA4 1.5→**2.5 人日**，§九 合计 6.3→**7.3**，总工期 29–35→**30–36**）；② 「新页面不插 `ums_menu` 就看不到」机理不准——真分支在 `stores/permission.ts:28-30,42`，**`hidden: true` 且无记录 = 可访问 URL 但不进侧栏**（`orderDetail` 即此形状），所以本期走「隐藏路由 + 页面内入口」，零 `ums_menu` 改动的结论不变、依据换了；③ 计划 A5 写的 `PmsCommentController.java` 不存在，实为 `AdminCommentController`（`GET /comment/list` + `POST /comment/{id}/status` 现成可复用）。

**新增一条由前端反推出的后端契约（进 §3.2）**：Text-to-SQL 的「越权拒绝」必须 `HTTP 200 + code:200 + data.status='REJECTED' + reason/auditId`，**不能 `code:500`**——`mall-admin-web/src/utils/http.ts:29-38` 对 `code!==200` 一律弹红 toast 并 reject，调用方按既有约定不再弹（`views/oms/apply/index.vue:117-119`），照 500 返就等于把「明确拒绝 + 审计留痕」压成一条 toast。这是「体验缺陷不能当安全特性」的同族：**渲染不出来 = 审计对用户不可见**。

**风格定稿的两条取舍**：C 端**不新增任何色值**——AI 气泡用白底 + `#ebeef5` 描边、身份色用现成链接蓝 `$font-color-spec #4399fc`、用户气泡用现成浅底 `$page-color-light #f8f6fc`（**不用主色 `#fa436a`，那在本仓语义已经是「价格」**）；B 端锁 Element 默认蓝 `#409eff` 语义色，**禁止把 C 端主色带进后台**（`$customColor:#27ba9b` 全仓零引用，也别拿它当 AI 色）。

**请求层三条实况已写进设计文档**：`http.ts:20` 默认 **10 秒超时**（LLM 一轮常超）、`:27-30` 的 `Authorization` **不带 `Bearer `** ⇒ AI 通道改用 `X-AI-Ticket` 独立头避免两套凭据互相覆盖、`http()` 只认 `data.code===200` ⇒ 流式与换票**不能走 `http()`**；且拦截器只挂 `uni.request/uploadFile`，H5 `fetch` 绕过、mp-weixin `enableChunked` 会被污染 ⇒ 探针多出一格。

**落点**：`plan/04a-AI前端详细设计.md`（原名 `plan/04a-AI前端详细设计.md`；§九 只留红线与索引，冲突以该文档为准并回写）；§九 与归档同步订正，归档现 **37637 字节 / 500 行 / sha256 前 16 位 `9db5dafed50e1ede`**，总纲尾部校验表已重算。仍零代码、零容器、未提交、未动队列。

## D44 秒杀活动额度的**所有写侧**收进同一把 Lua CAS（含消费端回补），而不是「再加一处校验」

**来源**：用户 2026-09-22 12:09 授权、要求单开一轮（当时记在 **D42** 的「不进 Q9、各归一排期」清单里）；
实施轮 = 2026-09-22 23:40 ~ 09-23 00:3x，取证 `logs/2026-09-23-M0秒杀额度统一CAS-四条判据真跑.md`。

**为什么不是「在 `grab` 前加一句 `if remaining > count`」**：这条状态有**五条**触碰路径
（`ensureStock` 读、Lua 扣、`rollback` 补偿、`handleTimeoutCancel` 回补、`reconcile` 校准），
Java 侧各处判一遍就是五个「读→判→写」的竞态窗口 —— 与 B4 那次「`update` 里先删后插」同族：
守卫写在调用方，就等于没有守卫。收口口径因此是**唯一写入口 + 一条不变式**：
`mall-portal/src/main/resources/lua/seckill-quota-cas.lua`，`delta` 变号区分四个方向，
原子区内 `clamped = min(cur, cap)`、回补再 `min(after, cap)` ⇒ **任何一次写入后余量 ∈ [0, 场次量]**。

**入口与回补必须同一套语义**（用户原话的理由，本轮实测坐实）：只钳扣减的话，
把键写成 9999 之后**取消回补**会走成 10002/10003（旧代码是 `opsForValue().increment`），
洞从回补侧重新打开。⇒ 判据③的附加档专门测这一条，读数：真 MQ 三条回补之后余量 = 3（场次量）。

**顺带修掉两条同族缺陷**（都不额外扩面，因为是同一段代码）：
① 旧 `INCR` 在键已过期时会**就地建出一个没有 TTL 的永久键** ⇒ 新脚本非扣减方向遇到缺键返回 `-4` 只告警，
由 `ensureStock`/`reconcile` 按 DB 差值带 TTL 重建；读侧钳位（`delta=0`）在 TTL 丢失时也补写一次把有效期带回。
② 旧 `rollback` 是 Java 侧两条独立命令（`increment` + `HINCRBY`）⇒ 现在额度与限购件数在**同一次原子写**里退还，
并加了「退还不得超过 Hash 里已有计数」的下界，补偿重投不会把限购计数写成负数。

**代价**：① 每次 `describe`/`issuePass` 多一次 Lua `EVAL`（值合法且带 TTL 时是纯读，不写）；
② `SET ... EX` 取代 `DECRBY` ⇒ 每次扣减会把 TTL 重刷成「场次结束 + 30min」，键的有效期不再等于首次预热的长度；
③ 同一份不变式现在**两把脚本各写一遍**（admin 的 `seckill-stock-cas.lua` 带 `expected`、本轮这把带方向与上界）——
合并成一把是重构题，M0 的判据是「入口与回补同一套」，没顺手做；
④ 🔴 **`reconcile` 保持原样**（Java 侧「读 → 比 → `SET`」）：它的目标值是 DB 真值、天然 ≤ 场次量，
不承担上界职责，而它的 `adjusted` 计数被 Q5-i 的 G 用例三条断言钉着 —— 换写法等于重做那三条。
残余风险照实说：`readStock` 与 `SET` 之间若有一次并发扣减，校对可能把那一件短暂打回偏高，但值仍 ≤ 场次量。

**什么情况下推翻**：① 若把 Redis 余量降级成「只读缓存」、扣减全部以 DB 为准（`error/2026-09-21-BUG-B3后-….md` §4
里那档「大改」），这把脚本整体作废；② 若要合并 admin 与 portal 两把脚本（同一份不变式两处实现被判定不可接受时）；
③ 若 `T-19` 放开「取消后可重买」，`bought` 退还口径要跟着改（现在只有 DB 回滚补偿退，超时取消**不退**）。
⚠️ **2026-09-23 15:5x 状态更新**：`T-19` 已拍「甲 = 只放开超时未付取消 + 退 `bought`」⇒ 本条推翻条件**已被触发**，
落地在**批18**（前置是那条 DDL 由用户/DBA 手工执行）；届时本段的钳位口径与 `SeckillGuardIT#7` 断言要一起改。

## D46 sa-token **维持 Simple 模式**（不切「让签名承重」的 JWT／Stateless），并把这条待办正式结掉

**来源**：用户 2026-09-23 16:1x「都按推荐的做」——这件在仓库里悬了两天（`D42` 的「不进 Q9、各归一排期七件」之一，
`:348` 那句「Q9 期间不许顺手把 JWT 模式带上」就是它没定的证据），且**是我这轮扫漏项时才补摊给用户的**（第 16 件）。

**为什么不切**（四条现证，全部可复跑）：
1. `docs/backend/auth-satoken.md:43` 与 D38 执行轮实测：`StpLogicJwtForSimple` 下 **token 串的签名不参与登录判定**，
   它实质是 Redis 会话的**键名**（实测形如 `Authorization:memberLogin:token:<jwt>`，无 `satoken` 前缀）；
2. 「持明文密钥可伪造管理员身份」已被 B2 轮**实测否决**（离线新签 / 改 `loginId` 重签 / 去 `rnStr` 三种做法全 `code:401`）
   ⇒ 换模式买不到「防伪」，那本来就不是 Simple 的洞；
3. 换模式**反而削弱吊销能力**：签名承重后会话不再依赖 Redis ⇒ 要主动踢人得**另建黑名单**，而我方唯一会话真相源就是那台 Redis；
4. 该拿的安全收益**已经拿到**：三处 `SA_TOKEN_JWT_SECRET` 已外置成无默认值的 `${...}`（D38），缺配置即启动失败（fail-loud）。

**代价（要认）**：① 「轮换密钥 ⇒ 旧 token 失效」**永远不成立**，吊销只有**主动清 Redis 会话键**这一条路
（runbook §6 步骤 7 已因此从"建议"升为"必需"，实测清 52 个键后四条走法全 `code:401`）；② dev 环境每次换密钥都要重新登录；
③ 无状态可伸缩性没有拿到 —— 但本部署是**单机 + 单 Redis 会话源**，那点收益是纸面的。

**什么情况下推翻**：出现**多实例共享会话**或**跨服务无 Redis 直传身份**的真实诉求（那时要么切 JWT、要么引入集中式 introspection），
或者安全基线改判「必须让签名承重」。⇒ 真要走到那一步**单开一条 D 号重议**，本条不静默作废。
**同族提醒**：本条与「未知异常不统一转 body 码（`decisions.md` D37 代价段③ + 拍板 #7）」形状相同 —— 都是**不换语义、把改动推到消费侧**。

**证据**：`logs/2026-09-21-统一步验-环境与B4.md` §3（两条前提被实测推翻的全文）、`docs/operations/runbook.md` §6、
`docs/backend/auth-satoken.md` §6~§8；本条为纯决策记录，**零代码改动**。

## D47 普通订单的超时取消兜底**启用**，并与秒杀扫描按 `order_type` 分工（门控取代注释）

**为什么**：`T-18` 变更单 §C 末段把这件事写成了 DLX 的前置——「不做 DLX 就只兜住秒杀、普通订单丢消息无人补」，
而它从 09-21（D30 代价①）挂到 09-23 没摊开过。用户 09-23 17:1x 拍「要开」。第二层理由不是"有没有兜底"而是**兜底的形式**：
改前那把是「注释掉的 `@Component`」⇒ 既不可配置、也不可测（`docs/testing.md` 甚至把它当测试隔离前提写成"它不是 bean"）。

**落法**：① `OrderTimeOutCancelTask` = `@Component` + `@ConditionalOnProperty(mall.order.timeout-cancel.enabled)`，
cron 改 `${mall.order.timeout-cancel.cron:0 0/10 * ? * ?}`；② `application.yml` 基线 **false**、`application-dev.yml`/`application-prod.yml` 各置 **true**；
③ `PortalOrderDao.xml` 的 `getTimeOutOrders` 加 `AND IFNULL(o.order_type, 0) = 0`。

**为什么基线 false 而不是默认开**：`@ActiveProfiles("it")` 的 IT 只吃得到 `application.yml` ⇒ 断言中途不会有第三条路径在扫全站
（这是**沿用**改前的实际效果，只是从"注解被注释"换成"配置"）；代价说清楚：**prod 忘配这一行 = 兜底不在场**，
所以它出现在两份 profile 文件里且带注释，并被 `OrderTimeOutCancelTaskGateTest` 三条单测钉住（true 有 bean / 不配没 bean / 显式 false 没 bean）。
⚠️ 门控是**启动期**求值的（该类没有 `@RefreshScope`）⇒ 光发 Nacos 不算关掉，改了要重启。

**为什么必须同时加 `order_type` 过滤（而不是"开了就完事"）**：秒杀单有它自己那把 60 秒扫描（`sweepUnpaidExpired`），
只有那条路会**同时**回补 Redis 余量、归还 `pms_sku_stock.lock_stock`、标 `oms_seckill_purchase.cancelled`。
让十分钟这把全站扫描去抢秒杀单，留下的是「订单置 4、库存归还了，但 Redis 余量不退且 `cancelled` 仍为 0」⇒
`reconcile` 的 `countOccupied` 继续把它算成已占用 ⇒ **那批货在本场次里永久卖不出去**，比不扫更难收拾（这就是 `T-41` 登记的面）。

**代价/边界（要认）**：① portal 一起就每 10 分钟扫全站普通单，dev 联调把 `normal_order_overtime` 调小会被这把扫描真吃掉
（`runbook.md:168` 那句"只有 dev 端点调用才会"已翻面）；② 多实例同开靠批11 已在网的逐单 `status 0→4` CAS，**没起双实例实测**；
③ **新登记的孤儿形状**：秒杀单若缺 `oms_seckill_purchase` 行，两把扫描都漏它（那把 JOIN 购买记录、这把过滤掉 `order_type=1`）
⇒ 归批15 的只读对账报出来，不在这里兜；④ 「`@Scheduled` 真被触发」这一格本批只测到 bean 存在性 + 服务直调，**没起 JVM 等过一轮 cron**。

**什么情况下推翻**：`T-18` 的 DLX 落地且普通订单的取消消息也接了同一套死信 ⇒ 这把十分钟扫描从"唯一兜底"降级为"第二道"，
可考虑把间隔推大；或业务改判"prod 默认必须开"⇒ 把基线换成 true 并给 IT 显式置 false。

**证据**：`logs/2026-09-23-批14前置-普通订单超时取消兜底启用-门控与秒杀分工.md`（一手读数：门禁 84→**87**、
`PaymentCallbackIT` **6/6 三跑**、🔴 变异证明摘掉守卫**只有新增那条红**、IT 合跑 66→**67**；以及一条**我方自伤的更正**：我曾把一个用户没说过的类名登记成"用户点名的第二个要求"（作废说明在其 §2.5/§5.1/§6）。

## D48 rerank **补，但分两层**：热路径只许本地 cross-encoder，云端 LLM 重排留在非热路径



**为什么**：D23 当年的裁定是「本机没有 rerank 模型 ⇒ 先交付 RRF、`rerank()` 留恒等实现」，它的前提是**拿不到模型**，
不是"恒等实现是终态"。用户 09-23 17:4x 给出云端通道（`POST https://api.stepfun.com/v1/responses`、模型 `step-3.5-flash`）
并拍「rerank 要补、选企业级的选择」⇒ **前提翻面**，D23 原文不删（它是当时的真实读数），本条记变更。

**决定（两层）**：
- **L1 热路径 = 本地 cross-encoder** `bge-reranker-v2-m3`（base 或 int8，Python sidecar + sentence-transformers CPU 推理），
  走 D23 已实测可达的 `hf-mirror.com`。这是唯一能进 `aiSearch` 同步链路的形态。
- **L2 精排增强 = 云端 `step-3.5-flash` listwise**，**只**给 A4 最终推荐（top-k ≤ 10）与 A5 摘要；带并发闸 ≤ 5、
  token 日预算闸、超时/429 熔断 ⇒ **回落 L1**。
- **embedding 不换云端**：换模型 = 三张向量索引全量重刷，且新旧向量不可混检。
- 端点与模型名进 `app/config.py`；🔴 **密钥只入 Nacos**，且是**新增的一组 dataId** ⇒ 触 D22 授权范围（现 8 组），动手前要点名问。

**为什么"企业级"不等于"用云端模型"**（三条，都是可数的）：① 计费面不可控 —— 本机历史实测同类思考型模型一句问答
¥0.12–0.27、**thinking 计入 completion** 且 `max_token` 不生效，而搜索是 QPS 面不是会话面；② 该通道**并发上限 5**
⇒ 进搜索热路径必然 429，而 429 之后的行为是"回落 BM25"，等于**rerank 从未生效**，"已补 rerank"只剩纸面结论；
③ 外部 API 不可用时搜索必须还能答（A2 判据 5 明确要测 429 那一格，不是只测超时）。

**代价与边界（要认）**：① L1 是**新增常驻内存**，与 bge-m3(1.2GB) + qwen2.5-7B-Q4(4.7GB) 同时驻留，对着 15.8GB 与
「起 4 容器后 free **2.67GB**」算 ⇒ 总账进 A1 探针⑦，不达标就砍，**砍的顺序是先不驻 qwen2.5**（对话本来就在接云端）；
② CPU 推理的**实际对数不是 50 而是 ≈90–100**（两路各 top-50 融合去重后才进 cross-encoder），P99 未实测 ⇒
不达标就把进入精排的 N 截到 20（RRF 之后截），**不许拿"应该够快"过判据**；用户 18:0x 转来的 bi-encoder→cross-encoder
参考稿与本条**同形**，但它那句"数量已经很少、Cross-Encoder 可在可接受时间内完成"是**按 GPU/托管 API 算的账**
⇒ 只借它的**分工**（阶段一求不漏、阶段二求准，阈值只放精排之后），不借它的**耗时结论**；
③ 权重下载只测到 `config.json` 307 可达（D23），**整仓体积与权重拉取没测过**；④ 云端一起计费，
「本机零计费 ⇒ 否决按 Agent 分账」这条否决**作废** ⇒ 成本分账升为 M7 验收项；⑤ 🔴 这把 key 已在对话里**明文出现一次**，
按基线视同泄露：接入前**作废重发**，不做"清 git 历史"那种伪处置，我方也不把它写进任何仓库文件。

**什么情况下推翻**：① 探针实测 StepFun **有原生 rerank 端点** ⇒ L2 的 listwise 整段作废、直接调它（这一步现在没证据，
不猜）；② L1 的内存与 P99 **双双不达标** ⇒ 退成"只对 cache-miss 的热门 query 重排"，那它就从"企业级基线"降级为
"增强项"，要重新拍，不许静默降级后继续按本条报成绩。

**证据**：设计定稿在 `plan/04-AI能力与RAG.md`（原总纲 v2.10 §6.5，2026-09-23 21:1x 拆分；沿革见 `plan/README.md` §8）。本轮一手读数是
`document/sql/mall.sql` 精确反引号表名计数：**`pms_product` 38 行 / `cms_help` 0 行 / `pms_comment` 0 行**，
加 `docs/api/search.md:56` 的「入 ES 已发布 20 条」⇒ **可检语料 20+0+0**，这是本条与 D23 都必须认的地基。
🔴 云端四格（`/v1/responses` 请求形状、`usage` 是否含 thinking、并发 429 形状、单价）**全部未实测**，
排在 A1 探针⑥；跑之前先报单价再问。

## D49 退款**通道接缝** `RefundChannel` + `local` 桩：链路先跑通，🔴 但读数一律标「通道未验」

**为什么**：三样支付宝凭据没配（用户 09-22 拍板 #3 明令「先不配、先把业务跑通」），而 `alipay.refund.enabled=false`
那道总开关原本焊在编排服务的第一行 ⇒ 它挡掉的是**整条链路**，「回填成功态」「查单」这些形状从来没有能断言的入口。

**落法**：① 接缝 `service/refund/RefundChannel`（四件事：`name` / `ensureUsable` / `refund` / `queryRefunded`）；
② 真通道 `AlipayRefundChannel`（`mall.refund.channel=alipay`，`matchIfMissing=true` ⇒ **默认就是它**），总开关搬进去；
③ 桩 `LocalStubRefundChannel`（只在 `=local` 时存在，仅 `application-dev.yml` 这么配）；
④ 顺带补上**查单兜底**：号已在库而状态仍是「已发起(0)」时先问通道一句，答 `TRUE` 就只回填、不重发。

**取舍里最重要的一条**：真通道的 `queryRefunded` **恒返回 `null`**（= 说不清），因为支付宝的退款查询是另一个接口、
本仓没有凭据也就没有一手返回形状 ⇒ **没有读数的分支不写**，宁可让这条链路在真通道上退化成「按原幂等号重发」。
第二重要的一条：桩对没收过的号也答 `null` 而不是 `TRUE` —— 桩可以假成功，但**不许假称「我问过、它说没有」**。

**代价（要认）**：① dev 下点一次「退款」会把 `refund_status` 写成 1 而钱没动 ⇒ 每次调用打 `【通道未验】` warn + 计数，
且**prod 不改配置拿不到这枚 bean**（`RefundChannelSelectionTest` 钉的就是反向那两条）；
② `docs/api/payment-refund.md` §4.1 那张 09-22 的真跑表**今天不可复现**（那时没有 `mall.refund.channel`），已在原文标出；
③ 「真实支付宝通道退款成功」仍然未验，本批一条真通道读数都没有 ⇒ 末表那行不许勾；
④ 桩的记忆是进程内的（重启失忆），⚪ 不是对账能力；
⑤ `updateRefundStatus` 仍是 `WHERE id=?` 无状态守卫（现证登记，留给后续统一处置）。

**什么情况下推翻**：三样凭据到位 ⇒ 把 dev 的 `channel` 切回 `alipay` 并接上 `fastpay.refund.query`（那时有了一手返回形状，
查单分支才允许写真实现）；或运营改判「退款必须由通道异步通知驱动」⇒ 本条的查单那一半要重做（现证：本仓没有退款回调入口）。

**证据**：`logs/2026-09-23-批14-退款通道接缝与local桩-通道未验与一份不存在的日志.md`（一手读数：门禁 **91**、
`RefundChannelLocalIT` **6/6 两跑**、🔴 变异证明 `[查单被问了恰好一次] expected: 1 / but was: 0`、IT 合跑 **73**；
以及一条方法论自伤——曾把一份**磁盘上不存在**的日志的读数当成实测结果汇报，重做后才拿到真数）。

## D50(Nacos 配置免请示) Nacos 配置改动（含**新增 dataId**）**免逐次请示**，并把「密钥作废」从开工前置里撤掉

> 🔴 **编号说明**：本条初稿写 `D49`，落档时发现**并发会话已在同一文件写了 `## D49 退款通道接缝`**（批14，`manual-session` 18:0x~18:2x）⇒ 按本仓先例（`T-45` 撞号用引用别名、v2.6 修订行撞号由后写者改号）：**先落的那条不动，本条改成 D50 并带别名引用**。今后引用本条请写 `D50(Nacos 配置免请示)`。

**为什么**：用户 2026-09-23 18:1x 三条批复里的第二、第三条。原话：「第二个你就直接用我给你的就好了」「**不要再担心第三类事情了，直接允许你怎么做，以后都不用问我**」。
"第三类事情"指的是我登记成"卡在你手上"的那一档 —— 其中一条是 **`mall-ai` 的 Nacos dataId 不存在、而 D22 把可改范围圈在 8 组内**，我此前把它写成"没授权就 blocked"。他判的是：**这道授权以后不再问**。

**授权范围（照字面理解，不外推）**：
- ✅ 新建/修改 Nacos **dataId 与其键值**（首个用例：`mall-ai` 那组，放云端 base_url / 模型名 / 密钥三键）⇒ 不再需要"给范围我才能做"；D22 的 8 组上限随之**不再是硬门**。
- ✅ 云端凭据**直接使用**他给的那把：不再把"去 StepFun 控制台作废重发"当任何一步的前置，也不再重复提醒它明文出现过。
- 🚫 **不覆盖**：任何 DDL（§5 档 A 末尾"不许借机偷偷做"那条原样有效）、破坏性 git 操作与推送（仍等下令）、`mall.sql` 之外的库结构改动、以及"改数据源/账号/密码"这类会打断现网环境的既有禁区。这条授权是**配置层**的，不是通用的。

**照旧的纪律（这些是操作规程，不是权限，别当束缚来申请豁免）**：一次只动一个 dataId；发布前把 **diff 写进 `logs/`**；内容纯 ASCII 无注释；记下**可回退的历史版本号**；发布后判据 = `MalformedBoxInputException`（实为 `MalformedInputException`）增量为 0 且出现 `Refresh keys changed: [...]`。🔴 以及 D49 **不改变** §8 末条：**真实密钥值绝不进仓库文件**，只进 Nacos / 环境变量。

**什么情况下推翻**：他某次为一条具体配置改动说"这个别动"—— 按单条生效，不自动收回整条授权；或引入正式环境的多环境配置流程（届时改成按 dataId 分级授权）。

**证据**：`logs/2026-09-23-纸面轮-RAG档位定稿-语料底账20+0+0与四格拍板.md` §8（三条批复的落档）；`plan/README.md（原总纲 v2.10，已按节拆成 plan/01~06 六份分计划）` §5 档 A 的 `RAG-1`/`RAG-2` 两行已按本轮改写、§9 记 v2.8。D22 原文（7→8 组那段）**不删**，本条记它的上限被解除。

## D51 后台商品编辑：`T-42`「只改不删」第一步 + `lock_stock` **只读**对账（🔴 并把"无事务"这条前提改判）

**为什么**：09-21 统一步验轮亲手造出来的损坏（`POST /product/update/27` 只带一个 SKU ⇒ 属性值 5→0、满减 1→0、
阶梯 2→0、SKU 4 行→1 行，而响应是 `code:200 操作成功`）当时只回灌了数据、**代码一行没改**。
另一件是移交件①「后台要不要能直接改锁定库存」——用户 09-22 拍板 #5 给的是**不给**。

**取证决定的分档**（`decisions.md:346` 给这一轮定的开工前置：先抓真实 payload）：
`mall-admin-web` 提交的是 `GET /product/updateInfo/{id}` 拿回的对象本体，七个子表键**恒在**，
页面清空送的是 `[]`，删一行规格**改前**是 `ProductAttrDetail.vue:448-455` 的 `splice`（🔴 2026-10-19 现读：**改前位置已不可寻** —— 该区间现在指向别的代码；现行 splice 只在 `:471`（新增未入库那一路）与 `:479`（摘行），见下一段）。
⚠️ **2026-10-07 更正（跨仓注释同步，由 `mall-admin-web` 会话代做）**：上面那半句记的是**当时抓到的 payload 形状**，现在已变——
前端仓 `4e66f2d`（其批22）把"删一行规格"改成**显式调 `DELETE /sku/delete/{pid}/{skuId}`**（现行位置 `src/views/pms/product/components/ProductAttrDetail.vue:475`，摘行按身份不按旧下标 `:478-479`），
不再靠 `splice` 到空来表达。⇒ `[]` 这一档**仍然可达**（逐行删到底后保存就是空数组），分档判据与判据②照旧成立；变的只是表达方式。
⇒ 所以 `null`（没提交这一类）与 `[]`（明确清空）**必须分档**：只收前者，后者是后台正在用的能力，
一起关掉就是拿功能换账面（判据②专门钉这一档）。

**落法**：① 六类关系表走 `replaceOnlyWhenSubmitted`（`null` ⇒ 整类不碰 + INFO；`[]`/非空 ⇒ 原语义）；
② SKU 那支额外**去掉「未提交的行全部 delete」**（改为保留 + INFO 记 id）；
③ 实现类 `update()` 上把 `@Transactional(rollbackFor = Exception.class)` 显式写出来（见下面的改判）；
④ 只读对账：`selectStockAnomalies`（`lock_stock<0` 或 `stock-lock_stock<0`，两列都 `IFNULL`）+
`GET /internal/stock/anomalies` —— 放 `/internal/` 是因为 ~~admin 没有登录鉴权（`T-13` 未修）~~ 而
`InternalAuthConfig` 对 `/internal/**` 统一要内部凭据 ⇒ **不需要"记得给每个新端点加守卫"**。这是 mall-admin 第一个内部接口。🔴 **2026-10-01 批104 更正**：「admin 没有登录鉴权」这句已过期 —— **2026-09-25 批28**（`logs/2026-09-25-批28-admin鉴权实施.md`）起 admin 自身接了登录守卫 `AdminAuthWebConfig`（直连端口匿名 ⇒ 真 HTTP 401，是 `D52` 代价① 的归属解法；实施批28）。**但把只读对账口放 `/internal/` 的结论不变**：`/internal/**` 的 `X-Mall-Internal-Token` 守卫（mall-common `InternalAuthConfig`）与后台登录态是两层，`AdminAuthWebConfig:57-61` 现证其白名单里就含 `/internal/**`（刻意不叠登录态）。

**🔴 本条自带一处改判（计划前提被实测判掉）**：拍板 #4 的原文是「`update()` 无事务 ⇒ 补 `@Transactional`」。
现证接口 `PmsProductService.update():31` 一直有它；M1（只摘实现类那行）四条判据全绿，
M6（接口 + 实现同时摘）回滚判据当场红（`expected: "IT-T42-committed" / but was: "IT-T42-should-not-stick"`）。
⇒ "改前无事务、中途失败留下半截现场"不成立；那一行的作用改成**把既有事务显式钉在会被代理的类上**
（只在接口上标是 Spring 自己都不推荐、换代理模式/内部自调用会静默失效的写法）。
同族第二次犯（第一次是 `security-review.md:71` 的 `T-04`）⇒ **看到注解先证明它在生效**，别把"实现类上没有"读成"没有事务"。

**代价 / 边界（要认）**：① 后台"删掉某一行规格"不再删除对应 SKU（过去就靠少提交那一行）⇒ 要么加显式删除入口（甲，推荐），
要么运营用"删到 `[]` 再重建"的笨办法，**这条口径在用户手上**，不拍就停在现状；
② 只读接口不清洗数据：种子库 `sku 98 lock_stock=-24`、`sku 102 -8` 是改前无守卫 SQL 的一手证据，保留；
③ `create()` 同样只在接口上有事务，本批按"不扩范围"只登记不改；
④ 未实测：浏览器里真点一次后台保存、以及该接口经网关的真 HTTP 读数（判据走的是 MockMvc 上下文内分发 + 真 MySQL）。

**口径已定（09-23 20:3x 用户「按推荐的做」）= 甲**：上面代价①那条功能缺口的归属解法已立项为**总纲批22** —— `DELETE /internal/product/{pid}/sku/{id}`（走批15 建好的 `/internal/**` 内部凭据守卫、只删点名那一行、该 SKU 仍有 `lock_stock>0` 就拒）+ `mall-admin-web` 删除按钮改为显式调用它。🔴 **本批只是规划**：用户 21:0x 令「先计入总计划、等指令再行动」⇒ 批22 未开工、零代码；真落地时**另记一条 D 号**（不静默改本条），且必须与批15 的判据①②同批翻面 —— "少提交不删"与"显式说删"两条语义不许互相覆盖。**判据①②会一直把当前形状钉住**，改语义必须连判据一起改，不许静默换档。

**证据**：`logs/2026-09-23-批15-后台商品编辑只改不删与只读对账-前提被变异判掉.md`
（一手读数：门禁 **91 不回退**、`ProductUpdateGuardIT` **4/4**、IT 合跑 **73→77**、变异 M2/M3/M4/M5 各咬一条 + M1/M6 那对比对）。

---

## D52(SKU 显式删除) 批22 落地「明确说删」：一条内部路由 + 一条页面路由**共用同一段守卫**，并在 WHERE 里判定而不是先查再删

**选了哪档（甲 = 按推荐直接实施，待追认）**：卡与批次表写的是「加 `DELETE /internal/product/{pid}/sku/{id}` + 前端删按钮显式调**这个**端点」。开工即现证后半句**做不到**：`/internal/**` 由 `X-Mall-Internal-Token` 守（`InternalAuthInterceptor.PATH_PATTERN`），那是服务间密钥，放进前端产物=把内部凭据发给浏览器，且后台仓自己的 `apis/returnApply.ts:47` 已写着「前端不需要也不可能知道内部凭据」。
⇒ 交付**两条路由、一份守卫**：`DELETE /internal/product/{pid}/sku/{skuId}`（内部/运维，按卡原文）+ `DELETE /sku/delete/{pid}/{skuId}`（页面走的），两者都进 `PmsSkuStockService.deleteSku()`；守卫（归属 + 账面）写在 `PmsSkuStockDao.deleteByIdIfIdle` 的 **DELETE 的 WHERE** 里，靠受影响行数判别。

**为什么不选另两档**：① 只给内部路由 ⇒ 页面那半边静默掉出范围（批16 就是这么翻车的）；② 把 token 发给前端 ⇒ 违反「凭据不进产物」，比现状更坏；③ 让页面走未守卫的自建删除 ⇒ 复制 `T-42` 那类无守卫 SQL，正是一手证据行 `sku 98 -24` 的来历。

**为什么判定在 WHERE 里**：「先 SELECT 校验、再 DELETE」两句之间有并发下单把货锁上的窗口，删掉的就是在途订单的货 —— 与 portal 的 `releaseSkuStockLock`（`lock_stock >= qty` 写在 SQL 里 + 看受影响行数）同一形状。归类原因只在**删到 0 行**时回读一次，所以错误信息照样精确到四类，成功路径不多一跳查询。

**代价**：① 页面那条是**匿名可写**的删行入口 —— 但它替掉的是页面上本来就在发的匿名写 `/sku/update/{pid}`，没有新增暴露面**类别**；永久解法属于已移交用户的 `T-13`（各服务自己加鉴权），本批不借机做；② `lock_stock < 0` 的账面异常行也被拒 ⇒ 后台删不掉自己造出来的坏账，这是**故意的**（那类行归只读对账点名，随手删等于销毁证据）；③ `IFNULL(lock_stock,0)=0` 让 NULL 行**允许**删，口径是「NULL = 没人在锁货」，与 `>0` 拒、「坏账面」拒并不冲突。

**什么时候推翻**：`T-13` 收口时若 admin 加了登录鉴权 ⇒ 页面那条可以并进 `/internal/` 或改带用户态；若产品要「后台能删坏账行」⇒ 那要先给对账接口配一个受审计的处置入口，不是放宽本条守卫。

**证据**：`logs/2026-09-24-批22-SKU显式删除端点与前端点名调用.md`（一手读数：`SkuDeleteGuardIT` **3/3** 32.87 s、变异 M-A 摘锁定守卫 ⇒ 判据2+判据3 红、M-B 摘归属 ⇒ 判据1 红、门禁 **99** 不回退 13.73 s、`npm run type-check` 退出 0）；契约 [api/product-admin.md](api/product-admin.md)。

---

## D53(ES↔DB 单条同步) 批21 落地乙档「商品写成功后异步刷那一篇文档」——🔴 「该建还是该删」判在 admin 侧，失败只告警不回滚业务

**选了哪档**：拍板 #14 的 **(b) 档**（写操作后同步单条），不是 (a)「维持手工 `importAll`」、也不是 (c)「引 MQ / 定时全量」。落点：`mall-admin` 新增 `SearchIndexClient`（Feign 打 mall-search **已有**的两条内部写端点）+ `ProductIndexSyncServiceImpl`（afterCommit 登记 ⇒ 独立线程 ⇒ 读回**已提交**那一行 ⇒ 判「该不该在 ES 里」⇒ `create` 或 `delete` ⇒ 失败退避 1s/5s/15s 共 4 发 ⇒ 只 `LOGGER.error` + 计数 `product.index.sync.fail`）。挂钩四个写口：`update()`、`create()`、`updatePublishStatus()`、`updateDeleteStatus()`；开关 `mall.search.index-sync.enabled`（默认 true）。

**为什么不在 search 新开端点**：`EsProductInternalGuardTest.java:54` 把「会改索引的端点恰为 4 条」钉成断言；更要紧的是每多一条写端点就多一处要凭据的面（`docs/architecture.md` 写侧守卫口径）。复用现成的 `POST /internal/esProduct/create/{id}` + `/delete/{id}` ⇒ 零新增面、零 DDL、零 Nacos 写入。

**为什么判定必须在调用方**（这条是本批真正的技术内容）：search 侧 `create(id)` 的取数 SQL 带 `publish_status = 1 and delete_status = 0`（`EsProductDao.xml:41`）⇒ 下架/软删的商品查不出行，它返回 `code:200 + data:null` **并把旧文档留在 ES 里**。拿它当「同步」用就是「后台下架成功、前台还搜得到」，且响应体看不出来。

**代价**（明写，不当隐藏债）：
1. 不引新队列 ⇒ 进程重启时队列里没跑完的刷新**会丢**，且没有失败表可补（🔴 已被 D54 闭合，09-24 批24：`pms_es_sync_fail_log` 建表 + 停机残留逐条落账 + 端点重放）（拍板 #14 ② 要的 `es_sync_fail_log` 是建表 = DDL，被本批「零 DDL」口径挡在外面）⇒ 兜底仍是手工 `POST /internal/esProduct/importAll`。
2. 单线程 + 队列上界 200，满了丢弃并告警（已被 D54 闭合：丢弃不再只告警，落 `fail_reason=queue_full` 的账，可逐条重放） ⇒ 一次改上千商品会丢一部分刷新，同样靠 `importAll` 收口。
3. `updateRecommendStatus` / `updateNewStatus` / `updateVerifyStatus` **没挂钩**（🔴 已被批25 解掉，09-24 15:0x：两个该挂的已挂；**第三个不该挂**——`verify_status` 根本不在 ES 取数 SQL 里，依据与判据见 `mall-admin` 的 `ProductIndexHookCoverageTest`） ⇒ `recommand_status`、`new_status` 会漂 = **已知缺口**，登记不做（不是"已做完"）。
4. 异步 ⇒ 毫秒级窗口内前台仍能搜到旧值（本批实测同步在 1s 内落地）。

**什么时候推翻**：① 产品要"编辑后立刻全站一致" ⇒ 改成同步等回执或 binlog 订阅；② 要"失败可补偿/可审计" ⇒ 先批 DDL 建失败表；③ `T-13` 收口后 admin↔search 这一跳并入网关统一鉴权 ⇒ 凭据注入点（`SearchIndexFeignConfig`）要一起挪；④ 中间件搬云后 search 不再是本机直连 ⇒ 超时与重试参数要重估。

**证据**：`logs/2026-09-24-批21-ES单条同步乙档.md`。一手读数：E 档真起（4 容器 + admin:8080 + search:8081 + ES:9200）端到端 **10/10**、search 不可达反向对照 **4/4**（`db=3791.00 / es 保持 3788.0 / 业务仍 code:200 / 日志 warn×4 + 放弃×1`）；变异 M-A（把「该删」判成恒真）⇒ 单测「下架三种都走删除」红、M-B（摘 afterCommit）⇒ 单测「提交前不碰 ES」红，**两处咬的是不同判据**；门禁 **99 → 106**（admin 4→11，`BUILD SUCCESS` 14.375 s）。契约见 [api/product-admin.md](api/product-admin.md) §6。

---

## D54(ES 同步失败账) 批24 把「尽力同步」补成「尽力**且可追溯**」：四个失败出口各落一行账，销账由刷成功那一刻自己做

**选了哪档（甲 = 按推荐直接实施；用户 09-24 14:1x 三条裁决里的第 ①② 条）**：D53 把「刷不动」处理成"只告警 + 指标 + 靠手工 `importAll`"，
代价①②当时是**明写但不解决**。本轮用户口径是「①要找到解决方案、②建表给你权限」⇒ 解法取**旁账表 + 运维重放端点**：
`pms_es_sync_fail_log`（`document/sql/upgrade-es-sync-fail.sql`，已在本机 dev 库执行）+
`GET /internal/product/index-sync/failures` 与 `POST .../replay`（都落在既有 `/internal/**` 守卫后面，不新造一套鉴权）。

**为什么是这四个出口**：`give_up`（重试到上限）/ `queue_full`（队列满被丢弃）/ `task_error`（任务自己抛）/ `shutdown`（停机时队列里的残留）。
只有 `give_up` 是"重试完还是失败"，另外三个都是**根本没执行**——批21 只给第一个留了指标，后三个连商品 id 都没留下（丢弃与残留尤其：连"丢了谁"都不知道）。
🔴 其中 `shutdown` 这一条才是 D53 代价① 那句"进程重启会丢"的正解：`shutdownNow()` 返回的正是没跑完的那批任务，逐条落账 ⇒ 重启后一次 `replay` 补完。

**为什么不选另三档**：① 只做「失败落表、不做重放」⇒ 看得见补不了，运维仍然只能拉全量 `importAll`；
② 加一条 `@Scheduled` 自动重放 ⇒ 丢刷新的两个触发条件（重启、一次改上千商品）都是**事件不是周期**，定时链路没人看就是噪声，
且要给"search 长时间不可达"再加一层熔断；③ 把失败写进业务事务（失败即回滚商品写）⇒ 直接推翻 D53 那条"同步是尽力的、业务写才是既成事实"的分界。

**两处形状上的硬约束（不写出来下次一定被改回去）**：
1. 投任务必须用 `executor.execute(task)` 而不是 `submit(task)`：`submit` 会把 Runnable 包成 `FutureTask`，
   拒绝回调拿到的就是包装壳，**读不到是哪个商品被丢** ⇒ 那条账退化成"丢了 1 条"。变异 M-D 就是改这一句，单测两条当场红。
2. 落账包在 `try/catch` 里不是"防御性编程"：`queue_full` 的写入发生在**业务线程**上（拒绝回调跑在调用方线程），
   表没建 / 库挂了如果抛出去，就是**一次后台商品编辑失败**。摘掉 try/catch ⇒ 「旁账写不进不许带倒主链路」那条单测红。

**代价**（明写）：
1. 每次刷成功多一条 `UPDATE ... WHERE product_id=? AND status='PENDING'`（有 `idx_product_status` 兜住，且常态是 0 行）。
   选它是因为"只在重放时销账"会让失败账长期虚高——后续任何一次正常写成功都可能已经把该商品刷对了。
2. 表是**旁账、非事务**：极端并发下同一商品可能同时插出两条 PENDING（重放按 DISTINCT 取，无害）；
   表没有自动回收，`RESOLVED` 的历史行一直留着（审计优先），要按窗口清理得另开判据。
3. 停机那条账依赖 Spring 的销毁顺序（本 bean 构造期依赖 mapper ⇒ 先销毁本 bean）。这只在"依赖图成立"时有效，
   没做额外保证；写不进去就退化成日志一行。
4. `replay` 是异步的 ⇒ 端点返回的是**入队那一刻**的读数，不是终态；要看结果得再读一次 `failures`。

**什么时候推翻**：① 商品量级或批量编辑频次上来，队列 200 常年打满 ⇒ 该改成"入队即合并同商品"或引真正的持久队列（`T-18` 那条 DLX 议题一并算）；
② 要"编辑后全站一致" ⇒ 回 D53 推翻条件①（同步等回执 / binlog 订阅），这张表就只留审计价值；
③ 中间件搬云落地 ⇒ `failures`/`replay` 的调用面要从本机改走带凭据的内网通道（见 `plan/05` 的搬云评估四条阻断项）。

**证据**：`logs/2026-09-24-批24-ES同步失败账与重放.md`。一手读数：默认门禁 106→**113**（BUILD SUCCESS / 22.236 s）；
`EsSyncFailLogIT` **5/5**（37.73 s 首跑）；admin 四张 IT **14/14**（10:19 min，夹具表数 78→79 之后另外三类都没红）；
变异 **M-C**（摘 mapper `bumpPending` 的 `AND status='PENDING'`）⇒ IT 一条红、**M-D**（`execute`→`submit`）⇒ 单测两条红，两次都逐字节还原读回。
⚪ 未实测：真表在**运行中的 admin 进程**里跑一次端到端（search 不可达 → 落账 → replay → 销账），要 D/E 档环境，排到批24 之后的第一次真起服务那批。

---

## D55(找回凭据与短信通道) 批29 第三步：自助找回密码落成 **256bit 一次性 token**，凭据投递改走 **`SmsChannel` 三档**，并把 **`auth-code-echo` 整个废掉**（🔴 台账只能是「已实现未开启」）

**选了什么**：C-2 `POST /sso/password/reset/request` + C-3 `/reset/confirm` 两条匿名口落码；凭据不是 6 位短信码而是
`SecureRandom(32B)`→base64url 43 字符，Redis 里只存 `SHA-256(token)`（值 `<摘要>|<memberId>|<ipHash>`，TTL 900s），
消费用 Lua「比对前 64 位 + 删 + 返回后半段」**一次做完**；通道抽象 `SmsChannel`（`aliyun`/`logging`/`disabled` 三枚互斥实现，
基线 `mall.sms.channel=disabled`）；`mall.member.auth-code-echo` 从代码与两份 yml 里删除。顺序按契约 `06` §10 走到第 3 步。

**为什么 token 而不是复用第二步那套 6 位码**：6 位码的空间只有 10^6，安全性完全压在"错 5 次作废"这一档上，
而"找回"是**匿名口**（谁都能拿别人的手机号试），把它和"注册"共用一种凭据、一个键前缀，就是把弱信任根塞进强信任操作（`06` §1 那句话）。
token 是 2^256 ⇒ 试错封顶从"安全主力"降级成"防骚扰"，两条链路即便将来共用投递通道也不互相开门。

**为什么 `auth-code-echo` 是删掉而不是关掉**：它的问题是**形状**不是取值 —— 只要"凭据能出现在 HTTP 响应里"这条路存在，
`/sso/getAuthCode` 就是一个"谁打到谁就能改这个号密码"的口（`06` §0.2 第四行那颗雷，`docs/security-review.md` 的 `T-44` 是它的日志面）。
所以这次连 `UmsMemberService.generateAuthCode` 的**返回值**一起去掉（改 `void sendAuthCode`）：
控制器拿不到明文码，将来就没有"顺手回显一下"的余地。开发取码改走 `logging` 通道（凭据进日志、不进接口）。

**为什么不照 §6 那句「仅 dev profile 可装配」用 `@Profile("dev")`**：本仓的互斥装配惯例是**属性门**（`LocalStubRefundChannel` 就是
`mall.refund.channel=local`），而且基线 `application.yml` 已经把 `spring.profiles.active` 写成 `dev` ⇒ 拿 profile 当门等于
"忘了改 profile 就默认开着"（同一理由见 D 关于 dev-endpoints 的那条）。属性门更硬：**prod/compose 不改配置就拿不到 `logging`**。

**两处硬约束（不写出来下次一定被改回去）**：
1. C-3 的凭据字段叫 **`resetToken`** 而不是契约表里的 `code` —— 日志消毒器按**字段名**遮（`WebLogSanitizer` 的 `token` 在子串表里，
   而 `code` 是 `CommonResult` 的通用响应键、加进去会把所有接口的 `code:200` 一起遮掉）。改名是"由构造保证凭据不落日志"，
   不是命名偏好；契约回写已登记（`docs/api/member-order.md` §5.9）。
2. `ensureUsable()` 必须排在**配额计数之前**（与退款侧 `RefundStatusGateTest.switchIsCheckedBeforeStatus` 同一条根因）：
   顺序反了的话，通道没配期间用户每点一次就在烧自己那 10 次/日的配额，第 11 次会读成"已达上限"这种误导性失败。

**明确没做（不是漏了）**：① 没把 C-2/C-3 加进网关免登录白名单、没配真短信凭据 ⇒ **第 4 步**，与 `06` §10 一致；
② `AliyunSmsChannel.invokeSend` 是**占位**——仓里没有 dysmsapi SDK（`~/.m2` 现证只有 oss/ecs/kms/ram/sts/core）、离线拉不进，
而手写 RPC 签名**没有可信测试向量**（自己写期望值＝恒真断言）⇒ 宁可不写；重试 3 次退避与"连续 5 趟失败降级"这两件是真的、可测并已测；
③ `06` §9 的 IP 第二桶照第二步的判定不做；④ **弱绑定是刻意的**：`ipHash` 不匹配只 warn 不拒，
判据 `ipChangeDoesNotBlockConfirm` 钉的就是"不拒"这个方向 —— 别看到"IP 变了还能改"就当成缺陷去加硬绑（那会挡死 NAT/网关后的真实用户）。

**证据**：`logs/2026-09-25-批29第三步-短信通道与自助找回端点.md`。门禁 120→**136**；`PasswordResetFlowIT` **6/6**、`AuthCodeSceneIT` 回归 **5/5**；变异 **E**（未注册分支回"该账号不存在"）⇒ J3 与门禁 `unknownPhoneIssuesNothing` 红、**F**（Lua 摘掉 `DEL`）⇒ J5 红，读数与还原见日志。⚪ 未实测：真短信投递（通道未验）、经网关端到端（未加白名单）。

---

## D56(C 端上传口) 批29 乙组：上传口<b>只回对象 key</b>，真闸门放在<b>入库那一刻</b>，`T-36` 的守卫是<b>复制</b>而不是下沉

**选了什么**：portal 新增 `POST /member/file/upload`（pom + `minio:` 配置块 + multipart 上限 + Controller，三件全新落——改前 portal 连 `multipart` 段都没有，全仓唯一上传实现在后台登录态后面）。
对象名 `member/<会话 memberId>/yyyyMMdd/<UUID>.<魔数扩展名>`；回显 `{"key": …}`；
评价 `pics[]` 与退货 `proofPics` 在 **`insert` 之前**逐元素按同一个式子校验归属。

**为什么"回 key"而不是"回 URL"**：`MinioController` 那份回的是 `endpoint/bucket/object` 拼出的绝对地址，host 指本机
（`docs/operations/runbook.md:217,232` 早已定性"只有上传那台机器能看图"）。这个串一旦被前端塞进 `pms_comment.pics`/`oms_order_return_apply.proof_pics`
（`varchar(1000)`）就**永久留在库里**，而洗库属 DDL 级禁令 ⇒ 只要接口还回 URL，就一定会有人把它存下去。
用户 09-25 拍的「库里只存 key、前端拼 base」是把决定权收到展示层，接口不给第二个选项。

**为什么闸门放在入库而不是上传**：上传口再怎么严（魔数、命名、大小），评价/退货的入参都是**客户端自己拼的字符串列表**——
改前 `String.join(",", pics)` 原样入库，等于任何人都能往商详页塞任意外链图/钓鱼链接。
所以「只收图片」这件事必须由**读方拿到的那串是不是本账号刚上传出来的 key**来保证；上传口回什么反而不重要。
🔴 这条不补，上传口就是白开（契约 Q1-c 原话）。

**为什么复制而不是下沉到 `mall-common`**：`AGENTS.md` §5 要求改 `mall-common` 必须排在**下游 JVM 全停**之后（Windows 换 jar 会让在跑的进程懒加载 `ClassNotFoundException`），
而 dev 机上 `:8085`(portal)/`:8201`(admin) 常年挂着别的会话的进程，不停别人的东西是 §2 的硬禁令。
⇒ 两处副本（`mall-admin/.../MinioController.java:106-140` 与 `mall-portal/.../util/MemberMediaKeys.java`），
各自注明对方存在；将来谁要合并，先排一个下游 JVM 全停的窗口。**代价照实认**：改一档魔数要记得改两处。

**一条被现证推翻的前置结论**（登记，不改原文）：契约 `04` Q1-e「后台看不见退货凭证——`grep proofPics mall-admin/src/main/java` 零命中」**不成立**。
零命中是真的，但 `OmsOrderReturnApplyResult extends OmsOrderReturnApply`（`mall-mbg` 实体本身带 `proofPics`），
详情 SQL 是 `SELECT ra.*`（`mall-admin/src/main/resources/dao/OmsOrderReturnApplyDao.xml:44-58`，🔴 行号 10-04 批139 复核更正：原写 :56-66 越界 —— 该文件只有 58 行，`getDetail` 那段在 :44-58）且
`OmsOrderReturnApplyMapper.xml:26` 的 `BaseResultMap` 里有 `<result column="proof_pics" property="proofPics"/>`
⇒ **详情接口本来就回得出来**，`grep` 字段名这种"没搜到就是没有"的判法在继承 + `SELECT *` 的形状下必然假报。
真正缺的是 `getList` 那条列表 SQL 只选 8 列（不含 `proof_pics`）——但审核看凭证是在详情页，不为列表补。
⚪ 结论：Q1-e 这条**不写码**，只把判法记进教训（要判"读不读得到"，看 resultMap 与 SQL 选择列，不看字段名搜索）。

**证据**：`logs/2026-09-25-批29乙组-C端上传口与图片key白名单.md`。门禁 136→**147**；`MemberFileUploadIT` **3/3**（真 MinIO，statObject 回读字节数一致，对象用完逐枚删除、清理失败 0 次）；
变异 **G**（摘掉两处入库守卫）⇒ 3 红 3 绿（红的是"外链该拒"与"别人的 key 该拒"，绿的是两条阳性对照——这才是有效变异）。
🟡 未跑：三模块 IT 合跑（23:50~23:59 `SeckillConcurrencyIT.windowGate` 禁令 + 本机可用内存只剩 2.07 GiB）⇒ IT 现证基线仍 **115**，「115+3=118」是推算不是读数。

---

## D57(读取口口径) 批30 P0：三条"看起来是细节、写错就会误导读的人"的口径钉死——下一档比两个数、无数据回 null 不回 0、投影 VO 显式列字段

**选了哪档**：五条读取口全部零 DDL、零新增网关放行落地（N-1 等级 / N-2 评价聚合 / N-3 我的售后 / N-4 订单计数 / N-5 留言落库）。
三条口径单独钉，因为它们都是"实现看着一样、读数含义不同"的那种：

1. **「下一档」= 严格高于 `max(本档门槛, 我的成长值)` 的最小档**。只比成长值 ⇒ 后台先授高档、成长值还没涨上来时（种子数据里就有这种）
   会把**当前档算成下一档**，前端显示"再涨 700 点升黄金"而这个人已经是黄金；只比本档门槛 ⇒ 成长值早超本档时 `growthToNext` 是**负数**。
   已到顶回 `null` 而不是 0：0 会被渲染成"马上升级"。
2. **N-2 没有可展示评价时整份 `data` 回 null**，不回 `{commentCount:0, avgStar:0}`。
   聚合 SQL 在零行时仍会回来一行（`COUNT(*)=0`、其余列 NULL）⇒ 服务层必须按条数翻成 null，
   否则"没人评过"在页面上长成"0 分/差评"（契约判据⑦点名的就是这件事）。
   ⚠️ 反过来 N-4 的 `unshipped:0` 是**真的没单**——同一个 0 在两条口里含义不同，别为了"统一"把它也改成 null。
3. **投影 VO 逐字段手写、不用 `BeanUtils.copy`**：`oms_order_return_apply` 的实体里有 `returnPhone`（契约点名要裁）
   与 `memberUsername`，整份 copy 等于把它们一起回显；而"列表要能显示哪一单/退多少钱/什么原因"要求显式带
   `orderId/orderSn/productName/returnAmount/reason`——⚪ 后台那条 `admin/returnApply/list` 的投影恰恰不回这几列
   （09-25 22:0x 一手：23/23 行为 null）⇒ C 端**不许照 admin 抄字段**。

**为什么不为了"读起来方便"把收货地址 join 出来**：实体只有 `company_address_id`，要文本得再注入一个 mapper 做一次查询；
契约 N-3 的字段清单里没有它，而 v1 的页面用"以客服告知为准"就能收口 ⇒ 不预先加一次没人要的 join。

**证据**：`logs/2026-09-26-批30P0-五条读取口.md`。门禁 **147 不回退**；`PortalReadEndpointsIT` **6/6**（真 MySQL + 真 Redis）；
变异 **H**（聚合摘 `show_status=1`）⇒ N-2 红、**I**（列表摘归属过滤）⇒ N-3 列表红而**越权详情那条不红**（证明两道门独立）；还原 `grep MUTATION`=0。
🟡 N-5 的落库真点未跑（IT 里没有可用的非保护区 sku 夹具——种子购物车 12/13 指向的 `pms_sku_stock` id=98 是禁改的证据行），标"已实现未实测"。

---

## D58(金额同源) 批30 P1：试算与下单**共用同一段摊派**（不是"两处各写一遍再对齐"），幂等只做 Redis 尽力而为、明确不堵真并发

**选了什么**：把 `generateOrder` 里的「建订单项 → 券分摊 → 积分分摊 → 实付 → 金额装配」整段抽成 `calcAmountOf(...)`，
`POST /order/calcAmount`（新开，不改 `generateConfirmOrder` 的既有形状——H5 在打它）与下单都调它；
下单幂等走 `X-Mall-Order-Idem` + Redis `SETNX`（TTL 120 s，重复请求回首单 id），键里带 memberId。

**为什么"共用"而不是"对齐"**：改前那两套算法不是谁写错了，而是**结构上必然漂**——结算页那条只要不多算一步就永远不等于最终应付。
所以判据③（试算 payAmount == `oms_order.pay_amount`）在共用之后是结构保证；为了让它**不是恒真**，
用例必须带一笔真实抵扣（积分 200 抵 2.00），否则变异"把券/积分从试算里摘掉"根本不可观察。
🔴 这条本会话现证过：第一版夹具无券无积分 ⇒ 注入变异 J 后 **5/5 全绿**，是假判据；补上抵扣后同一变异当场红。

**为什么幂等不做到"严格一次"**：唯一的硬办法是给 `oms_order` 加 `(member_id, idem_key)` 唯一索引 ⇒ **属 DDL，§2 禁令**。
Redis `SETNX` 挡得住连点与前端重发（真实场景），挡不住两个进程在同一毫秒各自过闸后各插一单。
把这句话写进类注释与 §8.2，是为了让下一个会话别把它当"已彻底解决"而省掉前端 disabled。

**与支付侧幂等的分界**：`PaymentIdempotentGuard` 靠**条件 UPDATE 影响行数**（钱只有一次可扣，DB 天然能判）；
下单是"新插入"，没有可条件更新的行 ⇒ 只能外部闸门。两者不是同一件事，不要互相"统一"。

**顺手收的一处口径**：`minio.public-endpoint` 只影响回显 host，留空即沿用内网 endpoint（dev 不变）；
上传/删除仍走 `endpoint`。历史那 493 处 `localhost:9000` 属 `UPDATE` 业务数据（要授权），本批不碰。
🔴 **2026-10-03 批131 更正（两个数、一件事）**：那句「本批不碰」到今天已翻面 —— 用户 10-03 19:4x 授权取值权后，
这批把历史串**归一成 `http://localhost:9000/mall`**（见 **D78**，写集 14 行、端到端取图 `code:200`）。
同时更正一个被多处台账当活库读数引用的数字：**493 是 seed dump 口径**，活库现读是 **433 行 / 543 处**
（差 50 = 会话后新增的车行/订单行）⇒ 引用"493"时要说清是哪一个库，同族教训见上面「反向结论要带实例身份」。

**证据**：`logs/2026-09-26-批30P1-试算与下单幂等.md`。门禁 **147 不回退**；`OrderCalcAndIdempotencyIT` **5/5**（真 MySQL + 真 Redis + 真下单）；
变异 **J**（试算退回 `total − promotion`）⇒ 被"反恒真前置"当场抓住（`100.00 not less than 100.00`）；三模块合跑真数见日志与队列。
判据④现证：同键两次 ⇒ `COUNT(oms_order)=1` 且第二次回 `duplicated:true` + 首单 id；换键 ⇒ 两单。

## D59(网关与购物车四处前端登记缺口的落法) 批31 前端交接轮：修「顺序」和「登记」，不修「补头」和「加宽扫描」

**来料**：四条全是 PC 前端仓（`E:\java-agent\mall-agent-web`）读出来并点名交给后端的缺口 —— P-24（鉴权失败响应缺 CORS 头）、
P-28（mall-search 没有全局异常处理器）、P-29（`cart/add` 不核商品存在）、P-22-a（`cart/list/promotion` 遇算不出的行整页 500）。
授权来源：用户 09-26 令「你可以修改后端，都交给你开发」。

**P-24 选「给 `CorsWebFilter` 一个排在鉴权之前的 order」，否掉两条更好写的路**。
① 在 `SaTokenConfig.handleException` 里手写 ACAO：只治 `NotLoginException`/`NotPermissionException` 那一支，
   治不到 `BackResultException`（`SaReactorFilter.java:137-139` 同样短路写响应），而且把来源清单复制成两份 —— 两份不一致就是新的 T-12。
   B2 那轮删掉手写 `*` 是对的，本轮没有把它请回来。
② 把 `scanBasePackages`/全局 CORS 换成网关自带 `globalcors`：改的是"谁写头"这个归属，收益不如一行 order 清楚。
落法：`GlobalCorsConfig.OrderedCorsWebFilter` 继承 `CorsWebFilter` 实现 `Ordered`，order = `SaTokenConsts.ASSEMBLY_ORDER - 1`
（引用常量而不是写死 -101，sa-token 改数时不会静默失效）。⚠️ 行为变化一条：清单外 Origin 现在在 CORS 层就被 403，不再先撞鉴权回 401。

**P-28 选「往启动类那串 `@Import` 里加一枚 `GlobalExceptionHandler`」，否掉「把扫描扩到 `com.dev.mall`」**。
mall-search 刻意只扫 `com.dev.mall.search`（同一行注释里已经写了三条为什么需要显式 import）；扩扫描会把 common 里
所有 `@Component`/`@ControllerAdvice` 一并拉进来，那是"为了修一个形状而放弃对覆盖面知情"。
本模块的业务校验走 `Asserts.fail` ⇒ `ApiException`，恰好在那枚 advice 的映射表里 ⇒ 一行登记就换回全站统一的
`HTTP 200 + code:500 + message`。**没有加 catch-all**（D39 那条口径继续有效）：404/405/400 仍由 Spring 自己发。

**P-29 选「写侧只核存在性」，明确不核上架/删除标记。**
`cart/add` 的三种拒绝：没带 `productId` ⇒ "请选择商品"；商品行不存在 ⇒ "商品不存在"；规格不存在或**不挂在这个商品下** ⇒ "商品规格不存在"。
🔴 这一条的价值不在响应好不好看，在于它掐断了"一个错入参把这个会员的购物车页长期打死"这条路（悬空行的代价由 P-22-a 承担）。
不核 `delete_status`/`publish_status` 是**范围裁剪不是遗漏**：那是"能不能下单"的口径，归下单链路，本卡要堵的只有"指向空气的行"。
⚪ 如果将来要收紧，先证明下单链路今天对同一行是接受还是拒绝，别两头各定一套。

**P-22-a 选「按行降级，行必须还在列表里」，否掉两条。**
① 丢弃算不出的行：把 500 换成"购物车数量与结算数量对不上"，更难查。
② 读侧不判空、由 P-29 保证库里没有悬空行：库里**已经**有（历史行、以及商品被硬删这条与购物车无关的生命周期），
   而且"读侧的健壮性依赖写侧永远正确"这种前提在 dev 库上直接被现证否掉了（本轮就是靠手工插一行复现的）。
降级行沿用加入购物车那一刻的快照（`price/productName/productPic/quantity`）、`reduceAmount:0`、`promotionMessage:"商品已失效"|"规格已失效"`；
🔴 `realStock` 回 `null` 而不是 0 —— 那个数是"库存 − 锁定"算出来的，商品查不到就没资格报数（同 D57「无数据回 null 不回 0」）。
`getOriginalPrice` 顺手对 `productSkuId == null` 回 null：那不是防御性编程，是不让 `equals` 在 SPU 级行上先炸。

**证据与门禁**：`logs/2026-09-26-前端交接轮-网关与购物车四条修复.md`。`mvn -o test` **150 → 165 全绿**
（gateway 6→9、search 13→16、portal 77→86）。四组变异各自当场红：order 改 `+1` / 摘 `@Import` / 撤存在性校验 / 撤降级分流与 null 守卫，
其中降级那组红字报的就是改前两条 NPE 原文。运行时读数（起 gateway+portal+search，云机中间件走既有 SSH 隧道）：
③④⑤ 三支 401/403 都带**且只带一枚** ACAO；`/esProduct/search?minPrice=100&maxPrice=10` 经网关回 `code:500 "价格区间不合法"`；
悬空行那一车回 `code:200` 且我这行是"商品已失效"、同车真商品行不受影响；探针数据按 id 删净并回读到基线集合（`COUNT(*)=0`）。

---

## D60(价格归服务端) · 购物车那一行的价格归服务端，负额单在唯一收口被拒（批33，09-26 22:3x~23:1x）

🔴 **批53 撞号别名（沿用 `plan/05` 档 C 里 `T-45` 的先例：不改号、不碰已发布历史）** —— 本号与 `:914` 的 `D60(购物车「能不能买」收成枚举列)`（批35）**重号**：`grep -c "^## D60" docs/decisions.md` 现证 = 2，而队列里 7 处引用散在 `cursor__archived_*`/`last_result__archived_*` 等**历史行**（§2 不许改）。所以两条都不改号，只各挂括号别名；**今后引用必须写 `D60(价格归服务端)` 或 `D60(可用性列)`，裸写 `D60` 视为未定指代。**

**背景**：PC 前端仓 `plan/04` 登记的 P-25 —— `POST /cart/add` 收的是整个 `OmsCartItem`，除归属三列外原样入库，
所以"这一件多少钱"是客户端说了算，并且这个数一路进到订单金额与**分类券判定**（`product_category_id` 同样是客户端给的）。
一手改前读数（真 HTTP + 真库，规格 99 现价 2999.00）：库里 `price=0.01`、`product_name=客户端瞎写的商品名`、
`product_category_id=1`（真值 19）、试算 `totalAmount=0.01`。

**三条决定**：

1. **覆盖发生在 `add` 入口**（`applyServerSnapshot`，`OmsCartItemServiceImpl:126`），`updateAttr` 内部走的也是它 ⇒ 两条写口一处规则。
   🔴 否掉"读购物车时按现价重算"（那会改**价格快照**语义：促销分摊、券分摊、已下单金额全跟着漂，属另一次拍板）；
   本批只把"快照的来源"从客户端换成服务端，快照这件事本身不动，并把它写进 `docs/api/member-order.md` §2.1 末条。
2. **无条件覆盖 + 两张表都没价就拒**。
   否掉"库里为 NULL 就留着客户端那份"那种看似稳妥的兜底 —— 那恰恰把洞留在最坏的一支上（`M2` 变异专门测这一支：改成"缺价就放过"必红一条）。
   能不能无条件覆盖要看数据，不是看胆量：现读 `pms_product` 38 行的 name/pic/sub_title/brand_name/product_sn/product_category_id/price
   与 `pms_sku_stock` 96 行的 price/sku_code **全部零 NULL**；唯 `pms_sku_stock.pic` 54/96 为 NULL ⇒ 那一列单独走「规格图空则用商品图」，
   这是数据形态逼出来的分支，不是给客户端留的门。
3. **负数闸放在 `calcPayAmount:813` 这一处**（试算与下单共用的唯一收口）。
   否掉"两处各判一次"（会漂）；也否掉"顺手把券门槛那三处 `.intValue()` 截小数改掉"——
   `sms_coupon.min_point` 管的是"够不够资格用这张券"，改了会让一部分现存的券变成不可用，那是产品裁决，已另登一条待办。
   本闸只负责一件事：**负金额的单子出不了这道门**。

**一条方法论（本批最值钱的那条，代价是别人一批的账）**：老 IT `OwnershipGuardIT` 第 5 条"本人改规格回 `code:200`"
从**批31**起就是恒真的假绿 —— 它的夹具只插了 `oms_cart_item`（`product_id=997001` 在 `pms_product` 里根本不存在），
而批31 的 P-29 开始让写口核存在性；因为那三条 IT 当时没跑（Docker 未起），这件事一直没暴露。
本轮起 Docker 真跑，5 条里 5 条先全报 `Unknown column`（我自己插错行）→ 修好夹具后 5/5 绿，并顺手把那条判据补上牙
（owner 那次请求故意把 `price` 压成 0.01，回库里那一行必须是规格价 198.00 —— 旧夹具两端同值，永远测不出回填）。
⇒ **给写侧加校验之后，要回头审"依赖旧宽松前提的既有测试"**，只盯新判据绿等于把账留给下一轮。

**证据与门禁**：`logs/2026-09-26-购物车价格归服务端-P25两条落码与一条IT假绿修好.md`。
`mvn -o test` **166 → 178 全绿**（portal 87→99；+12 条：`CartItemServerPriceTest` 8、`OrderPayAmountFloorTest` 4）。
四发变异各咬一道：M1 撤回填 ⇒ 6 红；M2 缺价放过 ⇒ 1 红（正是那条兜底支）；M3 规格图那支写成"永远用商品图" ⇒ 1 红；
M4 撤负数闸 ⇒ 2 红。运行时同一发投毒请求改前/改后两端读数在 §2.1 的表里。
`OwnershipGuardIT` 真跑 **5/5**（Testcontainers，51.35 s）。三模块 IT 合跑真数见本批日志（改前账面仍是推算）。

## D60(购物车「能不能买」收成枚举列) 批35 P-22-b：标签与金额**分开两件事**，判不出来就当好行

**背景**：前端仓 `plan/04` 的 P-22 分两半，批31 只落了 P-22-a（按行降级不再整页 500）。剩下的 P-22-b 要的是「下架 / 规格变更 / 库存不足」三态分区，
而当时唯一的信号是 `promotionMessage` 里那句人话 —— 它说的是**促销怎么算的**（`无优惠`/`单品促销`/`满减优惠：…`），拿它分区等于拿文案当类型。

**决定（四条，都有对价）**：
1. **新开一列 `availability`（DTO 枚举，零 DDL）**，而不是把 `promotionMessage` 写成可解析的格式。分区判据与给人看的话从此互不牵制；前端要改措辞不必发版后端。
2. 🔴 **只贴标签，不改金额**：`reduceAmount`/`price`/分摊算法一字未动。反面方案是"失效行清零金额"，那会撞回批31 钉的「降级行仍按快照计价、行仍在列表里」，
   而且把"为什么不能买"和"这行值多少钱"两件事搅成一团。代价：消费端必须自己**不给小计**（PC 已在 09-27 看图时抓到并修掉这条 —— 一行「不计入合计」的商品挂着 `¥3,650,913` 的红字小计）。
3. **判不出来一律 `AVAILABLE`**：`publish_status`/`delete_status`/`realStock` 任一读不到就不下失效结论。与批31 那条「`realStock` 是 null 不是 0，不许渲染成无货」同族 ——
   凭 null 判失效的后果是把一车好行赶出结算，比"少标一行"严重得多。
4. **规格这一档沿用批31 的裁决**：只有按 SKU 定价算优惠的促销类型（1/3/4）才有资格被判 `SKU_GONE`，无优惠（0）的 SPU 级行容得下没规格。
   两处判定共用 `pricedBySku()` 这一个谓词 —— 各写一份迟早会互相打脸（金额按可用算、标签说规格已失效）。

**顺手办到的两件**：① `PortalProductDao.xml#getPromotionProductList` 多带 `publish_status`/`delete_status` 两列（🔴 只多带、**不加过滤**，查询面不变）；
② 批31 留的那格 🟡「`规格已失效` 那一支只有单测」现在有运行时读数了 —— 之前不敢测是因为要造这一态得删真商品的 sku（共享数据），本轮改成**先插一枚合成 sku 再删它**，形状一样、代价为零。

**本轮抓到并修掉的一条自伤**：打标那段最初写在 `if (itemList.isEmpty()) continue;` 之后 ⇒ 整组被摘出去的降级行 `availability` 全留 `null`，
前端会把它们当好行（比不分区更糟）。是新增判据⑥（三行进三行出 + 状态集合）当场红的，不是靠读代码看出来的。

**没做的那半（登记，不掩盖）**：下单链路仍不核商品在售（`OmsPortalOrderServiceImpl` 里 `publishStatus`/`deleteStatus` 两个关键词各 grep 都零命中，
而 `OmsCartItemServiceImpl.java:80` 明写"故意不核，归下单链路"⇒ **两边互相等**）。所以这条的措辞只能是"前端不给勾、不进结算"，不能写"下不了单"。
前端仓登记为 **P-31**，未拍未做。

**证据与门禁**：`logs/2026-09-27-购物车失效三态分区-P22b-后端半边.md`。`mvn -o test` **178 → 185 全绿**（portal 99→106；+7 条全在 `CartPromotionUnavailableTest`，11 条）。
五发变异各咬一道：M1 下架判定失效 ⇒ 1 红；M2 库存边界 `<` 改 `<=` ⇒ 1 红（新加的"刚好买得起"那行才有牙）；M3 `pricedBySku` 恒真 ⇒ 1 红（批31 那条"别扣帽子"）；
M4 撤 `continue` 出口的打标 ⇒ 2 红（本轮真缺陷的保险丝）；M5 把 null 当已删除 ⇒ 2 红。运行时四态读数（含 `AVAILABLE`）在 `docs/api/member-order.md` §4。

## D61(券门槛逐值比) 批36 P-30：截断的代价不是"带小数的门槛"，是**门槛下方整段 1 元**；两处半句一起换、老语义一支不许翻

**背景**：`UmsMemberCouponServiceImpl.listCart` 三处 `totalAmount.subtract(minPoint).intValue() >= 0`。
登记时（批33 顺手抓的）把它描述成"20.60 减 20.90 判成够格"，读起来像**只有带小数的门槛才有事**。

**本轮现证纠正了这条归因**：`sms_coupon` 全表 6 张券的 `min_point` 是 `100/1000/4000/2000/500/1`，**全是整数、NULL 0 张**
⇒ 问题不在门槛带不带小数，而在 `intValue()` 是**向零截断**：任何门槛 `m` 下面 `m-1 < T < m` 这一整段都被判成够格（`99.50` 对 `100` 一样误判）。
⇒ 结论：**登记一条缺陷时那句"举例"不能被写成"触发条件"**，否则下一轮会照例子去筛数据、筛出"没有这种券"就以为没事。

**决定**：
1. 三处比较收进一个 `reachesMinPoint(totalAmount, minPoint)`，用 `compareTo`。
2. 🔴 `minPoint == null` 当"没设门槛"**放行**，不是拒绝也不是抛：老写法在 null 上是 `subtract(null)` 的 NPE ⇒ 整页 500。
   现网 6 张全非 NULL，这一支是防御 —— 但后台建券漏填确实会静默落 NULL（本仓在 `publishCount`/`enableTime` 上踩过一次），所以留着。
3. 指定分类/指定商品那两支各带半句 `totalAmount.intValue() > 0`（分类内 `0.50` 元被当成"没有钱"）⇒ 一起换成 `compareTo(ZERO) > 0`。
   🔴 同时**保住**"分类内 0 元仍不可用"这条老语义（判据⑥），别把"该券不适用这一车"翻成"能用"。
4. ⛔ **不顺手改同族的满减选档**（`OmsPromotionServiceImpl.getProductFullReduction:237` 同一个截断）：它动的是商品展示价与实付，
   不属券资格，且改它会改变一部分商品的促销档位 ⇒ 登记成待拍项交用户裁（本轮已写进 `next_run_hint` 与 `docs/api/member-order.md` §4 末）。

**为什么这条不需要前端配合**：`/member/coupon/list/cart/{type}` 的 `type` 语义（0 不可用 / 1 可用）没变，PC 只是会看到"可用券"变少。
🔴 而**门槛与试算同源**这件事本轮现证：`OmsPortalOrderServiceImpl:980` 的 `getUseCoupon` 调的就是同一个 `listCart(…,1)`
⇒ 改前 UI 可以把一张不达标的券显示成"可用"、用户勾上后试算回别的错；改后两处一致（都回 `该优惠券不可用`）。

**证据与门禁**：`logs/2026-09-27-券门槛逐值比-P30.md`。`mvn -o test` **185 → 193 全绿**（22.732 s；portal 106→114，+8 条新 `CouponMinPointThresholdTest`）。
五发变异各咬一道：N1 退回截断 ⇒ 3 红；N2 `>=`→`>` ⇒ 3 红；N3 null 判不可用 ⇒ 1 红；N4 分类那半句退回 `intValue()>0` ⇒ 1 红；N5 撤 null 检查 ⇒ 1 红。
运行时两端读数（T=0.50 / 门槛 1.00）：改前 `type=1=[39]`、改后 `type=1=[] type=2=[39]`；夹具按 id 删净并回读到基线集合。

## D62(下单闸门复用展示层的分类结果) 批37 P-31：守卫只消费 `availability`，不重算第二套判据

**背景**：批35 给购物车行加了 `availability`（"这一行能不能买"），但当时明确写了那条只结"看得见"不结"挡得住" ——
`OmsPortalOrderServiceImpl` 不核在售，`OmsCartItemServiceImpl.java:80` 又明写"故意不核，归下单链路"⇒ **两边互相等**。
用户 09-27 令「你可以补后端缺失的内容，以后都可以做」⇒ 本轮补上。

**决定（四条）**：
1. 🔴 **守卫不自己判"能不能买"**，只消费 `listPromotion` 已经打好的那一列。
   反面方案是在下单侧再查一遍 `pms_product.publish_status` 自己判 —— 那是把同一件事写两遍，
   本仓为这件事付过学费（G-11「结算页显示的应付不是最终应付」就是两套算法漂出来的，D57/D58 同族）。
2. **挂在 `calcAmountOf` 开头**，不挂 `generateOrder`：试算与下单共用这一段（批30 N-6 抽出来的），
   挂在下面一处就会漏掉另一处；这也让"试算通过、下单才拒"这种两套口径结构上不可能。
3. **整单拒，不静默跳行**：下单是**写**，少一行 = 少一件货还照收别的钱；与批31 拒"静默丢行"同一条理由。
   文案要**点名是哪几件、为什么**（`有 2 件商品暂时不能下单：甲（商品已下架）、乙（商品规格已变更）…`）——
   只回"参数错误"会让用户以为是自己点错了。
4. **`availability == null` 放行**（判不出来就不下结论），且**刻意不拦 `generateConfirmOrder`**：
   那是读接口，结算页要能打开、要能显示"哪一行不能买"；两个前端（PC/H5）都只把**勾选的** `cartIds` 传进来（现证
   `mall-app-web/src/pages/cart/cart.vue:239-242` 与 PC `stores/cart.selectedIds`）⇒ 拒发生在试算/下单不会误伤正常流程。

**证据结构上的收获**：变异 G1（撤掉那句调用）**只有 IT 红、五条单测全绿** —— 因为单测测的是那句话本身，测不到它有没有被挂上。
⇒ 本仓"单测 + IT"不是冗余：这类"守卫是否接线"的判据只能由真 HTTP 那条 IT 守。（`OrderCalcAndIdempotencyIT` 7→8 条，60.68 s）

**门禁与读数**：`logs/2026-09-27-下单闸门复用可用性列-P31.md`。`mvn -o test` **193 → 198**（27.993 s；portal 114→119，+5 条 `OrderSellableGuardTest`）。
四发变异：G1（撤调用，IT 抓）1 红；G2 只拦 `PRODUCT_GONE` ⇒ 3 红；G3 null 也拦 ⇒ 1 红；G4 改成静默跳行 ⇒ 3 红。
IT 合跑账面：现证仍是 **134**（09-27 15:47），本批 +1 条 ⇒ 下次合跑期望 **135**（**未合跑验证，别当读数**）。

## D63(潜在修正也要做，但要说清现网不可达) 批38：满减选档两处截断一起换 compareTo

**背景**：批36 修券门槛时顺手看到同族另一处（`OmsPromotionServiceImpl.getProductFullReduction`），当时按"它动商品档位与实付 ⇒ 属产品裁决"登记成待拍项。
用户 09-27 给了常态授权（「以后都可以做」）⇒ 本批做掉，但**先量受影响面再动手**。

**现读结果决定了这条的措辞**：`pms_product_full_reduction` 36 档 `full_price` 全是整数；`pms_sku_stock` 96 个价、`pms_product` 20 个价也全是整数
⇒ 整数减整数不产生小数 ⇒ **改完今天没有任何一档、任何一件商品的实付变化**。
⇒ 所以这条**不能**写成"修好了一个正在错的行为"，只能写成"**潜在修正：现网 0 条受影响，触发条件是价格或档位带小数**（后台填两位小数是合法输入）"。

**决定（三条）**：
1. **两处一起换**：选档判定是一处，**排序比较器是另一处**（`o2.subtract(o1).intValue()` 把"相差不足 1 元的两档"判成相等 ⇒ 稳定排序不动 ⇒
   下游"取第一个满足的档"按插入顺序选到**低档**，用户少减钱）。只修前者会留一条更难查的错。
2. **判据用带小数的夹具**（钉代码不钉数据）：整数档位另配一条"老行为不许漂"的回归判据（649 命中 500 档、999 不够 1000 档、1000 恰好命中、0 档兜底）。
3. ⚪ **同文件 `getProductLadder` 没动**：它比的是整数件数（`count >= getCount()`），没有这个毛病 ⇒ 不顺手改。

**为什么值得做一件"今天打不出来"的修正**：这类截断的触发条件由**运营输入**决定，不由代码决定；
现网不可达只是这一批种子数据幸运。做它的成本是一行 + 四条判据，不做的代价是将来某个 199.90 的商品悄悄少减 20 元。

**证据与门禁**：`logs/2026-09-27-满减选档同族截断-批38.md`。`mvn -o test` **198 → 202 全绿**（24.610 s；portal 119→123，+4 条 `CartFullReductionThresholdTest`）。
三发变异：H1 选档退回截断 ⇒ 1 红；H2 排序退回截断 ⇒ 1 红；H3 `>=`→`>` ⇒ 3 红（含那条整数回归一起红，说明整数行为确实被钉住了）。
## D64(跨仓台账核的一条更正) 批46 只读复量：`D43` ① 那两句今天都不成立 —— 后台评价管理页已经存在

**读数**（09-27 23:4x~23:5x，全部只读：未起任何服务、未跑门禁、未改一行代码；后端本仓 HEAD `0ac3a78`）：
- 后台前端 `E:\java-agent\mall-admin-web`（HEAD `bc5d416`）：`src/views/pms/comment/index.vue` **在**；`src/router/index.ts:46-48` 挂 `path`/`name = comment`；`src/apis/comment.ts:9,21` = `getCommentListAPI` 与 `commentUpdateShowStatusAPI`。
- 后端本仓：`mall-admin/.../controller/AdminCommentController.java:22,29,39` = `GET /comment/list`（可按 `productId` 与展示态过滤）加 `POST /comment/{id}/status`（改 `showStatus`）。🔴 这三样 **`D43` ③ 当时已经写着"现成可复用"** ⇒ 被 `D43` ① 误判的只有"**页面**"那一层，不是"口"。
- 现库（云机 `mall` 库，经 `.qoder-tmp/cloud-sql.ps1`）：`show tables` = **79 张**；`pms_service`、`ums_risk_event`、`ums_area` 各 **0 命中**；阳性对照 = 同一次输出里 `pms_*` **19** 与 `ums_*` **25** 张，且 `like '%area%'` 能出 2 张 `cms_prefrence_area*`（证明 LIKE 形状在工作）⇒ **三条"表不存在"全部为真**，只是过去只靠 `document/sql/mall.sql` 的 grep 撑着，那是旁证不是现库。
- 同库两条计数：`sms_coupon` = 6 行，其中 `enable_time<=NOW()<end_time` 的 **1 行**（id 39，09-25 15:31:59 自建探针券）⇒ 前端仓 `PC-03` 那句「种子券在 2018 年、系统里没有任何有效券」两处都错（真值 `2022-11-08` → `2023-11-30`）；`oms_order_return_apply` = **22 行、MAX(id)=34、MIN(id)=4**。🔴 **`oms_return_apply` 这个表名在库里不存在**（直接 `ERROR 1146`）—— 前端仓交接件里那条复测配方带着这个错名，已当场改；这是"名字靠猜"本仓第 N+1 次现证。

**为什么单独记一条**：`D43` 是 AI 平台那一期的估工依据 —— FA4 从 1.5 加到 **2.5 人日** 靠的就是「三样都是新建页」这一句。今天**评价管理页这一样不再成立** ⇒ 那加价里属于它的那一半前提没了（另两样：`ums_risk_event` 表与其余面板，本轮**未复量**，不许顺手一起退）。⚪ 本条**不改 D43 原文**（那是当时的事实），只在此挂更正 —— 这也是 §6 第 6 条细化成四档之后第一个抓出来的东西：**跨仓核台账时，一句"没有"要问到哪一层工件为止**。
## D65(资料编辑口的形状) 批54：白名单进 DTO，而不是"从 map 里挑字段"

**为什么单独记**：这条口是前端仓 `plan/04` 的 **P-20**（09-25 那轮全量 grep 现证 portal 没有任何会员资料更新接口 ⇒ "头像/昵称改不了"是后端欠账）。
落码时有两种做法，选了第一种：

1. **DTO 里只有七个可编辑字段**（`MemberProfileUpdateParam`），身份与权益列**没有 setter** ⇒ "改不了"是**类型层面**的事实，
   不依赖某个校验分支有没有写对。反面做法是收 `Map<String,Object>` 再在服务层挑键——那只要漏挑一个就是一个提权面，
   而且这类漏挑**不会让任何现有判据变红**（正是本仓反复踩的"没有牙的判据"形状）。
2. **`updateByPrimaryKeySelective` + 只 set 传了的列**：没传的列不动。⚠️ 变异 M2 把 selective 换成整行 `updateByPrimaryKey`
   ⇒ J2 立刻红（没传的 `phone` 被写成 NULL）——这条判据的牙就在这里，不在"我记得只 set 了白名单"。
3. **写侧守卫复用读侧那套**（`MemberMediaKeys`）而不是再发明一个 `isValidUrl`：评价 `pics`、退货 `proofPics`、这次的 `icon`
   三处必须是同一道闸，否则"上传口白开"那条老风险换个字段复活（`MemberMediaKeys` 的类注释里写明它是这条链路真正的闸门）。

**等价变异一条，值得记方法学**：F3 想用 `mediaUrl(icon)` 制造"把绝对地址发回服务端"的坏形状 ⇒ **测试全绿**，
因为 `mediaUrl` 对裸 key（相对路径）本来就是原样放行（批43 的同一契约）。⇒ 判"变异存活"之前先问这一发是不是等价变异：
换成真会发绝对地址的写法（前缀 `http://127.0.0.1:9000/mall/`）后判据立刻红。**别为了"看起来咬到了"去改断言。**

**门禁与 IT**：`MemberProfileUpdateIT` 七发全绿（Testcontainers 本机，41~52 s）；四发后端变异 M1~M4 各咬一道（M3 表现为 Error 而非 Failure，正是"交给 MySQL 会抛看不懂错"的实证）；
三模块 IT 合跑真数记在 `logs/2026-09-28-批54-*.md`（上一枪 135，本批 +7 ⇒ 以现跑为准，不写推算）。

## D66(评价图片这一族的两条过期口径与一处真缺陷) 批53：库里存的是 key 不是 URL，而"H5 没有上传通道"那句已作废

**更正对象**：`D42` 表里那行「评价图片上传｜未做｜H5 侧无可用上传通道（只有 admin 有 minio 上传）」（`docs/decisions.md:359`）与 `docs/api/comment.md:40` 同一句。本条**不改写 `D42` 原文**（那是当时发布过的账），按 `D64` 更正 `D43 ①` 的同一种做法另立本条。**证据分档**（`AGENTS.md` §6 第 6 条）：

- **源码级**（只依赖 revision）：HEAD `529b6f1` 现读 —— `mall-portal/.../MemberFileController.java:43` 是 C 端会员态上传口（批29 乙组），  `OmsPortalCommentServiceImpl.java:59-63` 先 `MemberMediaKeys.assertOwnedKeys(...)` 再 `String.join(",", param.getPics())` ⇒ **入库的是对象 key**（形如 `member/<id>/yyyyMMdd/<32hex>.<ext>`），外链/别人的 key/带查询串的 URL 全被拒。
- **现库级**（写明是哪一枚库）：09-28 03:2x 对**云机库 `mall`** 跑一条只读聚合 —— `pms_comment` 共 4 行 = `pics` 空 1 / `http%` 1 / `member/%` **2** / 其它 0。  同形状阳性对照就是那 1 行 `http%`（旧形态仍在库里可读）⇒ 结论：**两种形态并存**，不是"全量已迁移"。⚠️ 本条不是拿 `document/sql/mall.sql` 的 dump 数的（那不算现库读数）。
- **仓内级**：`mall-agent-web` 已在消费该口（`src/apis/member.ts:112-115`、`src/components/common/ImagePicker.vue:32`、展示侧 `src/utils/media.ts` 的 `mediaUrl/splitMedia`）；  `mall-app-web` 全仓 `grep minio\|member/file/upload` **0 命中**，`src/pages/comment/publish.vue:23` 仍写「目前没有可用的上传接口，先只支持文字评价」⇒ 那句是**过期前提**。

**本条带出的真缺陷（不是口径问题，是用户可见故障）**：`mall-app-web/src/components/comment-section.vue:24-31` 把 `item.pics` 逗号切开后**直接当 `:src`** ⇒ 现库那 2 行 key 在 H5 渲染成相对路径，**从批29 乙组落库那天起就是裂的**（旧数据是全 URL 所以从没暴露）。⇒ 展示侧三仓统一按 PC 的 `utils/media.ts` 语义兜三档：key 拼 `VITE_MEDIA_BASE`、已是绝对地址原样、历史 `localhost:9000` 前缀按 legacy 规则改写；**缺 base 时不许静默出空图**。

**裁决面**：本条只更正口径与登记缺陷，不改任何 API 形状（`pics` 继续存 key = 批29 乙组 Q1-c 与 P-4 终裁「库里只存对象 key」，不许为了前端省事回退成存 URL）。修复落在批53-2（H5 接线 + 展示侧 helper）与批53-3（admin 评价面板图片列）。
## D67(客户端自报的来源位) 批55：`sourceType` 走 body 而不走请求头，且「不传 = 保持旧值」

**背景**：`OmsPortalOrderServiceImpl.java:152` 写死 `setSourceType(1)`，而 admin 侧的过滤（`OmsOrderQueryParam.java:22` + `OmsOrderDao.xml:21`）
与 admin-web 的下拉（`index.vue:100,338`）都是现成的 ⇒ 那条筛选自打有 portal 就一直筛出零行。

**三条取舍**：
1. **走 body 的可选字段，不走自定义请求头**。本站是跨源的（`localhost:5175 → 网关 :8201`）⇒ 加一个 `X-Mall-Source` 就要动网关 CORS 的
   `Access-Control-Allow-Headers`，为一条统计位扩大放行面不值（现读 portal 只认 `X-Mall-Order-Idem` 一条自定义头）。
2. 🔴 **不传 = 保持 1，而不是"未知归成 0"**。这条改的是"能不能分开"，不是默认值 ⇒ H5 与任何没改的调用方行为逐字不变。
   判据②专门钉它（是兼容性的阳性对照，不是走过场）。
3. **脏值拒，不悄悄归档**。"分不清"和"分错"是两种病，后者更难查 ⇒ 只认 0/1，别的 `Asserts.fail` 且守卫排在任何写之前（库里零新增）。

**代价与边界（写下来免得日后被当成安全属性）**：值由客户端自报、服务端不判真伪 ⇒ 这是**统计口径不是安全边界**，
不许拿它做风控或权限依据；并且它与 `generateOrderSn`（`:727` 的 `%02d`）耦合 ⇒ **PC 单编号第 9~10 位是 `00`**，
按编号内容做判据的地方要认这条。🟡 同族第二处 `seckill/SeckillOrderWriter.java:122` 本轮没改（避开另一枚会话正在动的 `seckill/` 包），
登记成前端仓 `plan/04` 的 **P-18b** ⇒ 秒杀的 PC 单今天仍被标成 app。

## D68(M4 三件前置裁定) 2026-09-28 用户令：mall-ai 落在 mall-dev 仓内、Langfuse 排到最后、`traceId` 临时由服务端自生成

**先说清这不是开工**：用户 09-28 给了三条落点/顺序裁定，但**没有下令开工**（我方当时误读成开工并落了锁，被当场纠正：「先更新计划，没叫你开工」⇒ 锁已撤，本条与本轮所有改动**都是纸面件，零代码、零 pip 安装、零服务启动**）。`plan/automation-queue.md` 的 `plan3_entry` 仍为 `false`。

**选了什么（三条，逐条带原话）**
1. **落点＝本仓子目录 `mall-dev/mall-ai/`**（用户原话「`E:\java-agent\mall-dev`在这里建」）。形态：Python 侧车服务，🔴 **不加进根 `pom.xml:13-21` 的 `<modules>`**（那里现在是 9 枚 Java 模块）⇒ Java reactor、默认门禁与 IT 的构建图**一行不受影响**；配套要三件：`.gitignore` 补 `mall-ai/.venv/`、`mall-ai/**/checkpoints*.sqlite`、`mall-ai/__pycache`；凭据仍只进 Nacos 的 `mall-ai-dev.yaml`（D50 免请示），⛔ 不进仓、不进对话；端口按设计稿取 8000，网关侧靠**静态** `uri: http://127.0.0.1:8000`（`lb://mall-ai` 永远不成立，§二 已锁 `nacos-sdk-python` 只读配置）。
2. **Langfuse 排到最后**（用户原话「现在先暂时不启动 langfuse 进行测试，langfuse 要放在最后，等所有服务和功能都完成再测试」）。⇒ ① A1 探针清单从七道**降为六道**，第③道（`Langfuse 4.15.4` 的 `@observe` 导入路径）随之推迟，⚠️ **不是取消**：它进"最后那一批"的清单（见 `plan/04` §6.6 的批69）。② `E:\langfuse` 那六枚容器是**另一个项目的**，本轮连 `docker start` 都不做（§2「只起自己起的」+ 用户"暂不启动"两句叠在一起就是明确禁令）。
3. **契约里的 `done.traceId` 不改字段、只换生产者**：接 Langfuse 之前由 mall-ai 自生成一个稳定 id（uuid 或 otel 风格 trace id）并**同时写进日志**，前端与后端契约（`plan/04` §6 的冻结表）逐字不动 ⇒ 不触发"改动要两端同批"那条规矩。等批69 接上 Langfuse 时，**用同一个 id 做关联键**，历史读数仍可追。

**为什么**：这三条都是用户当轮直接给的，不是我方推断。特别是 Langfuse——它原本排在 A1 开工日探针里，推迟后 M4 前期**没有 trace UI**，出问题时只能靠日志与自生成 id 追；用户接受这个代价（他要的是先把服务和功能做完）。

**代价与边界（写下来免得日后被当成已完成）**
- 🟡 批66~批68 期间**没有任何可视化链路**：探针③、以及「一次对话在 Langfuse 里能看到完整 trace」这类判据全部处于"未测"，账面不许提前记成"已接 Langfuse"。
- 🔴 一条现证的连带缺口：记忆红线那张表 `ums_member_ai_preference` **在云机 dev 库里数到 0**，且 `document/sql` 里没有任何脚本定义它（`grep -rln` 零命中）⇒ 建它属于**新 DDL**，执行权在用户/DBA，已立 `T-53`（`plan/05` 档 A）。没这张表，D43「记忆归会员域」那条红线落不了地。
- ⚪ `mall-ai` 建在本仓意味着**它进 git**（分支 `dev`，照旧只本地提交不 push）。风险登记：Python 侧代码与本仓 Java 侧的验收口径不同套（门禁 `mvn -o test` 测不到它），所以 §6.6 给每张开工卡都写了"这条判据由谁跑"，别把 Java 门禁绿当成 AI 侧已过。

**什么情况下推翻**：用户改口要先看 trace（那就把批69 提到批67 位置）；或他要求 `mall-ai` 独立成仓（那 §6.6 的落点段与 DDL 包路径都要跟着改）。

## D69(M4 开门与全线立项) 2026-09-28 20:1x~20:3x 用户令「将M4部分的所有相关内容抽取出来，继续开发」⇒ `plan3_entry` 翻 true，13 个单位逐个挂归属批

**为什么（两句原话，逐字）**：①「我现在需要要你整理好计划，也就是将M4部分的所有相关内容抽取出来，继续开发」；②问 key 时「用我给你的这个 key 和模型」+「阿里云百炼 workspace 的 key 和端点不用考虑」。这是**第二轮**给方向——第一轮（19:3x~19:5x）只给落点与顺序，我方误读成开工被当场纠正（见 **D68** 首段），所以本轮的读法写死在这里：「继续开发」= 放行 M4，**但本轮交付仍是纸面抽取**，代码从批66 起。

**选了什么**
1. **门翻面**：`plan3_entry` 由 `false` 改 `true`（旧值整行改名存档，不覆盖）。⚠️ **诚实登记**：队列铁律 17 的四个硬条件**并未全满足**——条件③ 要的 `plan/automation-queue-plan3.md` **不存在**（本轮 `ls` 现证），条件① 的 `mode: awaiting-plan3-approval` 也不成立（现值 `halted`）⇒ 本条**只走人工放行这条路**（09-22 亲手关自动衔接时留的就是这条），不许写成"门禁四条件已过"。
2. **抽成一张总账**：`plan/04` 新增 §6.7（13 单位 × 装什么/人日/归属批/判据上限/现状/卡在哪）+ §6.8（顺序、开门登记、外部件六件）+ §6.8.1（端点实况与两条终裁）。动机是抽取时才量出来的真缺口：**批66~69 四张卡只覆盖 13 个单位里的 3 个**，而单位级规格只在归档 v1 稿与 `Plan-humun.md` §12~§14（`plan/06:15` 明文「不重抄」）⇒ 那 9 项按本仓自己的规矩（并入即改卡，否则视为未立项）**处在会静默掉出范围的位置**。
3. **补五张卡**：批70（A1 剩余基础件，含「自签一张合法形状的票要真 401」与「kill mall-ai ⇒ fallback 且 HTTP 200」）、批71（A2.1+A2.3 检索链路与归一）、批72（A2.2 两层 rerank + 探针⑦）、批73（A3 客服，政策类必走 faq 原文并配阴性对照）、批74（A4 + §3.4 记忆接缝 + FA5 后端端点）。批75 起（A5/A6.1/A6.2/M7/FA3/FA4）标「待立项」，并在 §6.7 与卡区各钉一条收口规矩。
4. **执行位次与编号解耦**：批69 ID 不动、位次钉死收官 ⇒ 不改号是因为它已被 D68、§6.6.3、卡区三处引用，改号造出三处漂移。
5. **key 结案 + 两条终裁**：用户当轮给了一把 StepFun key（模型 `step-3.5-flash`、端点 `https://api.stepfun.com/v1`，与 §6.5 定稿逐字相同）⇒ 值**不落任何入库文件**，临时在 `.qoder-tmp/mall-ai.key`（`.gitignore:18` 已忽略），66-4 发进 Nacos 后当场删本地并证其已删；🔴 **百炼那两把（embedding / rerank）明令不用** ⇒ §6.5「embedding 固定本地 bge-m3」不变、批72 的 L1 本地 cross-encoder 照做、探针⑦ 照测、探针⑤ 问法收窄回"只看 StepFun 自家"。

**代价与边界（写下来免得日后被当成已完成）**
- 🟡 **门开了但一行代码没写**：基线仍引门禁 205 / IT 合跑 150（零 Java 改动，本轮未复跑）；账面不许出现「批66 已过」。
- 🔴 **六件 DDL 面**（`ums_member_ai_preference`、`pms_comment_ai_aspect`、`v_ai_*` 视图、`ums_risk_event`、`pms_comment` 那六列是否已在**未现查**、ES 索引 mapping 属服务端配置另计）⇒ 我方零执行，只出纸面包 + 回滚。连带：**A4 的「跨会话不追问预算」那条判据在表被 DBA 真执行之前只能标 🟡**，🚫 不许拿 Redis 或本地文件顶替表来把它做绿（那正是 D43 红线的反面）。
- ⚪ `Plan-humun.md` 仍是**未跟踪文件**（`git status` 现证 `??`），本轮没代它提交；§12~§14 那份人读投影的内容自本节起由 `plan/04` §6.7 承接，冲突以 `plan/` 与实测为准（AGENTS §1 层级照旧）。

**什么情况下推翻**：用户那句「继续开发」若只是要计划不要放行 ⇒ `plan3_entry` 改回 `false` 一行即撤（旧值在 archived 键里，读回即用）；或他裁 A6.2 砍掉（§6.7 那行本就标着"可裁剪项 + 三档待裁"）。


## D70(分工模式翻面) 2026-09-29 17:0x 用户令「现在由你接手本项目的计划开发，不需要使用 trae 开发，qoder 验证的模式了」⇒ 单一开发方：写码与验证同一会话

**为什么**：两方分工（09-25 立的「TraeWork 只写码 / Qoder 只验」+ 同日追加的「凡消耗 token 的执行动作全交验证方」）在实际推进里造出了**交接件比开发贵**的开销——批70 因此被拆成两半、中间插了一份 `plan/2026-09-29-会话交接-*.md` 只为把三件判据的执行权移过去；而 09-28 23:2x 那次「回到只验不写」又把方向倒回去。本轮用户直接取消这个切分。

**选了什么**
1. **接手那棒会话自己开发 + 自己验证**：领批、写码、起服务、跑门禁/IT/探针/端到端、回写基线，全在一方之内；⛔ **不再产出「验证单」交另一方执行**（`AGENTS.md` §0/§6 题注/§7 尾注三处同步，旧口径整段进本节「沿革」而非删掉）。
2. **代价明说**：交叉验证这一层没了。⇒ 补位的是 `AGENTS.md` §6 那四条（阳性对照 / 变异证明 / 证据落盘 / 三分法），它们本来是为「写码人 ≠ 验码人」设计的，现在成了唯一防线，⛔ 不许因无人交叉而降口径，也不许把 🟡「已修未实测」写成 ✅。
3. **不放宽的部分**：§2 禁令（任何 DDL、`git push`、停/重启 Docker 引擎、动别人容器与进程、碰 `pms_sku_stock` 98/102、改共享种子数据换判据绿、凭据入库/进对话）**一条不动**；`plan3_entry` 的现值仍只由队列状态头承载（本条不翻那个门，D69 已翻）。

**沿革（每一段当时都是真规则，别当笔误）**：09-25 20:5x 逐件授权 → 09-25 晚 两方分工成文 → 09-26「你可以修改后端」（当次）→ 09-27 后端代开发常态化 → 09-28 23:2x 常态授权作废、回到只验不写 → **09-29 17:0x 全面接手（现行）**。

**什么情况下推翻**：用户重新要两方交叉（例如把验证权交回另一个会话或另一个人）⇒ 把 `AGENTS.md` §0 换回 09-25 那版三条，并在此登记时点；本仓历史日志里那些「交付验证单」的写法属于当时事实，**不追溯修改**。


## D71(DDL 执行权当次移交) 2026-09-29 17:3x 用户令「执行 ddl 除了 langfuse 其他都执行」⇒ 本会话对**六件 DDL 面**有执行权，langfuse 排除

**指令原文**：「StepFun key 这个 key 我之前给过你了，执行 ddl 除了 langfuse 其他都执行」。

**这条推翻什么**：`AGENTS.md` §2 第一条（⛔ 任何 DDL，执行权在用户/DBA，我方只出纸面包）与 `plan/04` §6.7 硬约束③（「我方零 DDL 执行」）。**只推翻到"这六件"为止**：
1. 范围 = M4 那六件 DDL 面（`ums_member_ai_preference`、`pms_comment_ai_aspect`、`v_ai_*`、`ums_risk_event`、`pms_comment` 那六列，ES 索引 mapping 按原文**不算 DDL**）；
2. ⛔ **不外推**到别的表、别的库、别的 schema，也不含任何 `UPDATE`/`DELETE` 业务数据面（§2 那条「改共享种子数据换判据绿」照旧禁）；
3. 🔴 **`pms_sku_stock` 98/102 的脏值仍是一手证据、仍不许清洗**；
4. `E:\langfuse` 六枚别人项目的容器**不启动**（用户明令排除 ⇒ 批69 照旧挂账）。

**本轮实际执行了什么**（读数与备份指针在 `logs/2026-09-29-DDL执行轮-T53建表落地与其余四件无包现证.md`）：
- ✅ 建 `ums_member_ai_preference`（唯一带可执行包的那件：预检/建表/验证/回滚自包含）。云机 dev 库 `total_tables` 79 → **80**（与执行前全库备份里 79 条 `CREATE TABLE` 交叉相等）；`col_count=5`、画像列 `COUNT(*)=0`、`uk_member_id` 非唯一位 0、表内 0 行。
- ⚪ 其余四件**没执行**，理由是**不存在可执行脚本**：全仓只有单句设计描述，没有列清单/类型/判据（A5、A6.1 还没立项）。⇒ 要执行必须先出包，一件一份，⛔ 不许现场发明表结构塞进这一轮。
- ✅ 顺手结案一格旧账：`plan/04` §6.7 那句「`pms_comment` 那六列是否已在**未现查**」⇒ 现查为**不在**（17 列，无 `ai_*`）。

**执行前做了什么**：全库 `mysqldump --single-transaction --routines --triggers | gzip` 落本地（62,798 B / 解压 386,259 B / `gunzip -t` 通过）。⇒ 从此这条线新增一条纪律：**凡本轮授权范围内的 DDL，执行前必须有全库备份，且备份内含被改动对象的原始定义**。

**什么情况下推翻**：用户收回执行权（一句「DDL 还是只出包」）⇒ 恢复 §2 原文即可，已建的表要么留着（零代码依赖，删不删都无感）要么按包内 §4 `DROP TABLE` 回滚；两者都不需要改任何一行业务数据。

**追加（同轮 17:4x~17:5x，用户令「继续」）**：四件「无可执行脚本」的改为**由开发方代定形态出包再执行** —— T-54 `pms_comment` 增六列、T-55 新表 `pms_comment_ai_aspect`、T-56 新表 `ums_risk_event`、T-57 视图 `v_ai_product_overview`/`v_ai_comment_aspect`（包在 `document/sql/upgrade-t54..t57.sql`，四段自包含）。至此 D71 那六件里 **五件已落地**，第六件（ES `ai_product_vector`）按原文「不算 DDL」仍归批71 本体。🔴 形态是**代定待认可**：A5/A6.1 立项后若判据要别的形状，按各包 §4 回滚再改（当前零代码依赖）。执行前第二次全库备份 `mall-postT53-preT54.sql.gz`（63,089 B / 解压 387,483 B / 80 条 CREATE）；净增 2 表 + 6 可空列 + 2 视图，**零行数据变更**（`pms_comment` 4 行 == 备份里 4 行，且新列被写值的行 = 0）。取证 `logs/2026-09-29-DDL执行轮第二波-T54到T57出包并落地与key仍401.md`。


## D72(AI 帧契约两条：思考内容不外露、usage 进日志不进帧) 2026-09-29 18:2x 用户「按推荐的做」⇒ 两条我推荐的方案落地并钉成判据

🔴 **时间更正**：本条原写 `19:1x`，是当时**按推算写的时间戳**；19:00 用 `date` 与产物 mtime（`.qoder-tmp/usage-mutate.py` = 18:26）对账后改为 18:2x。同轮三份日志同此更正，见各文件首行「时间」。

**背景**：模型通路轮（同日晚）现证 `step-3.5-flash` 是思考型模型 —— 同一条流里 `delta.reasoning_content` 232 字、`delta.content` 55 字，且 StepFun **末块默认带 `usage`**（不是靠 `stream_options` 要的）。当时摊了两条待拍，用户回「按推荐的做」。

**选了什么**
1. **`reasoning_content` 不外露**：`app/llm.py` 的 `stream_text` 只取 `delta.content`；`docs/api/ai.md` §2 写死这是契约不是遗漏。
   - 为什么不选"透成单独一帧"：前端解析器（另一仓 `mall-app-web/src/utils/ai-sse.ts`）按 `EVENTS` 四类白名单分派，**四类之外的帧会被 `default` 分支静默丢掉** ⇒ 加帧是跨仓两端同批的改动，而本轮可用内存 1.43 GiB 起不动任何一端做端到端验证。
   - 判据：`test_reasoning_content_is_never_yielded`（变异 MC「把 reasoning 也 yield」→ 红 1 条）。
2. **`usage` 接住、进每请求一行的收尾日志、不进 SSE 帧**：`LlmStream.last_usage` + `main.py` 的 `finally` 那行并进去向 token 三数（缺值打 `-` 不打 0 冒充）。
   - 这是 M7「按能力/按 Agent 成本分账」的**原料**（D48 之后分账从"否决"升为 M7 验收项）；聚合与告警不在这轮。
   - 判据三条：接住 / **同实例不残留**（不残留会把上一发的花费记到这一发头上 = 分账虚增）/ 无 usage 时保持 `None`。变异 MA、MB 分别红 1、2 条。

**连带的一条 operational 事实（写进契约文档）**：🔴 **`max_tokens` 对思考型模型设太小会静默回空 `content`**（推理吃满预算，HTTP 仍 200、无报错）—— 本轮 48 那一发就是空的。⇒ 装单发闸时"闸太小"和"模型没答"两种形状必须能区分，否则会把预算配置错记成后端故障。

**没有推翻什么**：SSE 四类帧的白名单、`frames.py`、前端仓一行都没动；`stream_text` 签名未改（`conftest.py:69` 的 monkeypatch 面因此不受污染）。

**什么情况下推翻**：产品要让后台或 A6.2 看推理文本 ⇒ 那是"**透给谁**"的新决定（不是把 C 端契约改回去），走内部接口或日志，别混进 C 端帧流；或 StepFun 哪天不再默认回 usage ⇒ 那时才需要 `stream_options.include_usage`，**并且要先实测再写码**（本轮刻意没塞这个没实测过的请求字段）。

## D73(⑤-5 收口后的两条定稿) 2026-09-29 21:4x 用户批复「第一条，第二条我同意」⇒ 「真 429」改归 FA3、⑤-4 触发源定为 A

**背景**：⑤-5 落码轮收口时我交回两条待拍（原话见 `logs/2026-09-29-批71第五段-aiSearch落码与降级两半实测.md` §5），用户逐条同意。

**选了哪两条**
1. 🔴 **判据⑤-5 的「断云端 ⇒ 必须真测 429」这一格从 ⑤-5 移出，改归 `aiInsight`（⑤-6/FA3）**。
   - 依据是检索热路径**零 generation**（`plan/04` §6.5 ④ 把 LLM 改写移出热路径；rerank 的 L2 云端只服务 A4/A5）⇒ `/retrieval/search` 根本不发云端请求，**这一格在 A2 里没有承载体**。
   - ⇒ 落到 FA3：搜索面的 `aiInsight` 是**唯一**有 generation 的搜索面，只有它才有 429 可测；批72 的 L2 自己那条「429 真触发」判据不受影响（它测的是 L2 熔断，不是搜索降级）。
   - ⛔ 不许因为"改归了"就把 ⑤-5 那条判据整体划掉 —— ⑤-5 的**降级半边**（断 Ollama/断上游 ⇒ 回落 BM25 + `X-AI-Fallback: true` + HTTP 200）已在 2026-09-29 有九格真读数（含 kill 掉 mall-ai 与起回后的恢复对照），只有"云端 429"这一格搬家。
2. 🔴 **⑤-4 的触发源定为 A：下游增量对齐**（`jobs/embedding_job.py` 按 tick 比 `pms` ↔ `ai_product_vector`）。
   - 不选 B（在 `mall-admin` 商品写路径新增 `product.change` topic + 队列）：那会与 **D53/D54**「商品→ES 同步走异步 HTTP + 失败账、不走 MQ」的裁定相反，且队列参数建后不可改（T-18 的教训）。
   - 代价照记：最长延迟 = 一个 tick（默认 30 s）+ 上游同步本身；边界是**常驻对齐谁拉起仍未定**（进程管理器/systemd/cron 未选），登记在队列 `next_run_hint`。

**连带定稿（同批实测后落，不是用户口径）**：`/aiSearch` 的**回落必须与 `/esProduct/search` 走同一条查询构造器**（8 参重载 `function_score`，而不是 3 参的派生查询 `findByNameOrSubTitleOrKeywords`）—— 否则降级时列表顺序会与正常搜索不一致。实测两条路现在同为 `[28,33,40]`（各 3/3 稳定）。

**什么情况下推翻**：① 产品要求搜索面也吃 LLM（如查询改写回到热路径、或热路径加 LLM 摘要）⇒ 那时"A2 零 generation"这条前提不成立，⑤-5 的 429 格要搬回来；② 运营要求商品上下架**秒级**生效 ⇒ 30 s tick 不够，那时才需要回到 B（并同时推翻 D53/D54）。

## D74(前端两仓先行：FA4 只做评价分析面板、PC 本轮不接入 AI 面) 2026-09-30 01:0x 用户令「先完成 mall-admin-web 与 mall-agent-web 再开其他计划」+「拍的三条按推荐做」⇒ 三条裁决

**背景**：用户令「先完成 mall-admin-web 与 mall-agent-web 两个项目，再开启其他计划」+「拍的三条按推荐做」⇒ 三条裁决（提示词在会话里，本条只落裁决与口径）。交回的三件待拍是：① FA4 三面板怎么做；② admin 仓 `ProductSaleDetail.vue` 那 8 处 `el-radio :label` 谁提交；③ PC 前端要不要在本轮接入 AI 面 ⇒ ① B 档、② 授权精确代提、③ 不纳入。🔴 **一句写歪了又改回的账**：本条初稿写的是「M4 顺序表从批74 起暂住」，而收口前现查 `git log` 证 **批74（A4 购物助手 + §3.4 记忆接缝 + FA5 后端）已在 HEAD**（`391e8c2`，队列 `baseline_gate` 234 / `baseline_mallai_pytest` 220 都已回写）⇒ 那句按事实撤掉：M4 的下一棒本来就不在 cursor 上压着，本条裁决只裁**前端两仓的三件事**，不宣布对 mall-dev 主线做任何暂停。⚠️ 时钟冲突照实记：那一轮自述的时刻是 `02:3x~03:1x`，而本会话 `date` 两次读数 `01:13:21` / `01:15:50`、`plan/automation-queue.md` 的 mtime `01:05:18` ⇒ 两套时刻不能同真，哪套是准的不归本会话判（谁的时间都不改，只把这条摆出来）。**本轮零代码、零 DDL、零服务**（A 档账面）。

**裁决一：FA4 只做「评价 AI 分析」那一格，另两面板随批76**
- 评价分析面板的数据源**已在盘且已实测**：`GET /comment/ai-aspect`（商品维度 pros/cons 聚合）+ `POST /internal/comment/{id}/reanalyze`（重分析），两条都是 mall-dev 批75 交付的读口（`docs/database/schema-changes.md`、`plan/04` §6.7 的 A5 行）。
- ⛔ SQL 拒绝态 / 审计留痕两面板**本轮不建页**：A6.1 只落了 `v_ai_product_overview` / `v_ai_comment_aspect` 两片视图（T-57），四道闸门的**端点未建** ⇒ 现在建只能建空壳，按本仓「空壳页不算交付、拿它凑数＝假数据不是成果」的口径直接排除。这两格随批76（A6.1 立项）一起做。
- 🔴 **两条过期前提当场翻面**（现查，不是推断）：① admin 仓 `plan/phases/P5` §5 的熔断理由①「A5 未立项」**已不成立** —— A5 早在 09-29 升档立项为批75 并全链交付；② 本文件 §6.7 原写「`mall-admin-web/src/views` 无 ai 目录」**不成立** —— 批㊲ 已交帮助中心后台页，`src/views/ai/help/index.vue` 现证在盘。两处的「现状」已按现证改写（§6.7 FA4 行）。
- 颜色与入口落点归 **admin 仓自己的契约**（其 `00-master` §4 D1 作废 `#409eff`）；本仓不代决，也⛔ 不把「隐藏路由 + 页面内入口」这套机制抄过去。

**裁决二：那 8 处 radio 由 admin 仓会话用 `git update-index --cacheinfo` 精确代提**
- 盘上事实：`ProductSaleDetail.vue` 是 2026-09-22 21:16 的未提交行，同一工作树还挂着 `eslint.config.ts` / `src/styles/index.scss` / `src/views/pms/product/index.vue` ⇒ ⛔ 整文件 `git add` 会把别人的 WIP 卷进提交（AGENTS §2、§6 的既有教训）。代提只准点这一个名，提交后 `git show --stat` 要证只有 1 file。

**裁决三：PC（`mall-agent-web`）本轮不接入 AI 面**
- 本仓现证 `src/apis/` 无任何 ai 口、`.env.development` 无 AI 闸；要接必须先在该仓 `plan/03-接口契约.md` 定形状（该仓规矩：契约先于码）⇒ 属**新范围**，另开一轮再裁，不在"做完两个前端"这句话里顺带发生。
- ⇒ PC 的"完成"口径钉成三条：① 24 页真数据（五把 `VITE_FEAT_*` 闸现值全 true，本轮逐把复验）② 状态类定点真渲染补漏（401 提示条、已完成售后单、已抢到秒杀、已支付订单、已发出找回信 —— 29 条路由全量对比度审计走不到这些态）③ 那条「首次进商详被踢回登录」的 🟡 定住或按政策结案。

**什么情况下推翻**
1. 产品要求 B 端把 Text-to-SQL 的拒绝态与审计留痕摆给运营看 ⇒ 那时批76 必须先落端点，两面板才不是空壳（顺序不可反）。
2. 产品要 PC 的 AI 入口 ⇒ 先在该仓 `plan/03` 定契约（载荷/降级/帧形状），并回本仓 `plan/04a` 补一节 PC 落地形状 —— 现设计只覆盖 H5 + admin。
3. 评价分析面板若拿不到两读口的真 HTTP 读数 ⇒ 本条裁决不豁免它，该格照 P5 的熔断机制走，不许建页充数。

## D75(共用 LLM 客户端的 429 自动重试、⑤-6 的证据门槛) 2026-09-30 01:2x 用户「按推荐的做」⇒ ⑫-1 取乙、⑫-2 取丙

**背景**：`next_run_hint` ⑫ 那两条"待你点头"是 FA3 落码轮登记的**设计取舍**（不是缺陷），出处 `plan/08:887-888` 与 `logs/2026-09-29-FA3轮-aiInsight端点与证据不足不编.md` §待拍 ②③。本轮 A 档零服务零代码，只裁口径；**执行排在 L2（批72 欠段）之后单独成批**，理由见"怎么落"。

**裁决一（⑫-1 = 乙）：insight 与分析类路径用 `max_retries=0` 的客户端，chat 流式保持默认**
- 盘上事实：`mall-ai/app/llm.py:26` 建 `AsyncOpenAI(...)` **没传 `max_retries`** ⇒ 吃 SDK 默认；探针实测（`plan/08:888`）一次用户可见的 429 在 StepFun 的限流计数与账单上算 **3 次**。
- 不选"全局调 0"（丙）：对话流式一遇 429 就断给用户看，比多打两枪更坏。不选"不改"（甲）：钱与限流读数长期失真，且已有的「真 429 ⇒ 200 + `X-AI-Fallback`」判据里混着 SDK 内部重试，延迟也叠加。
- ⇒ 口径：**「用户盯屏的流式」保留 SDK 重试；「可缺省的旁路生成」（洞察、评价分析、即将做的 L2）必须快失败**，失败即走各自已有的降级（200 + fallback），⛔ 不把重试次数转嫁给用户等待时间。

**裁决二（⑫-2 = 丙）：⑤-6 的「分数阈值」不做，改判为「证据门槛」**
- 判据⑤-6 原文「top-1 分数低于阈值 或 命中 0 条 ⇒ 不编」从此定形为：**命中 0 条，或词面重叠证据不足 ⇒ 不编**。
- 依据两条（都是现证）：① `hits[].score` 是 RRF 融合分（`Σ 1/(k+rank)`，名次导出量）**不是相似度** ⇒ 阈值没有承载体；② 语料底账 20 条上架商品 / 38 类目 / 4 行评价 ⇒ 画不出可标定的分布，任何数都是拍的。
- 同形状先例已有真读数：A3 政策子节点用的就是词面重叠证据门槛（`plan/08:970`，且因 faq 面 BM25 是 `minimum_should_match: 1`，"查不到"在 ES 侧几乎不会以零命中出现 ⇒ 只断零命中等于不挡）。
- ⚠️ 边界：**不外推** —— 这条只裁 FA3/⑤-6 这一格。真要走分数阈值，前置 = 检索层先带出 BM25 原始分与 kNN 距离 + 语料扩到能看分布，届时与证据门槛**并存**而非互替（批76/A6.1 不借这条顺手做）。

**怎么落（本轮不做，防塞进别的事里）**
- 排在 L2（批72 欠段）之后的单独一批，改动面预计 = `app/llm.py` 的客户端参数化 + `app/insight.py` 与 A5 分析的调用点 + ⑤-6 判定 + 新判据。
- 判据至少三发且各有牙：① 造一发必 429 ⇒ 上游收到 **1 次**而不是 3 次（要数上游计数，⛔ 拿"客户端返回快"当证据）；② 命中 1 条但词面零重叠 ⇒ `insight=null` + 结果列表照常；③ 变异 —— 把 `max_retries` 改回默认必须红①、把证据门槛摘掉必须红②。
- 🔴 连带一条给 L2 的口径（不额外加活，只防重复实现）：批72 L2 落码时**复用这同一处客户端参数化接缝**，⛔ 自行 new 第二枚带重试的客户端，否则 D75 这条会在新增调用点上被静默推翻。
- ✅ **2026-09-30 02:0x 勾账（批72-L2 落地时回）**：L2 用的是 **`app.state.llm`**（`main.lifespan` 里那一枚 `LlmStream`，与洞察 / 评价分析**同一枚实例**）—— `CloudListwiseReranker` 只持有它的引用，`app/retrieval/rerank_l2.py` 里 `AsyncOpenAI` **零出现**、也没 new 第二枚。⚠️ 因此 **裁决一尚未执行**：这一枚仍吃 SDK 默认重试 ⇒ L2 的 429 同样被 SDK 内部重试放大（批72-L2 实测那 12 并发里有 7 发拿到真 `http-429`，就是这一步之后的读数）。**改它仍属"另起一批"**，本批只保证接缝一致。
- ✅ **2026-09-30 16:5x 勾账（裁决一 + 裁决二**已执行**，批77）**：装配处现在有**两枚**客户端，两种策略钉在 `main.lifespan` 里 ——
  `app.state.llm`（`max_retries` 不传 = SDK 默认）只给**用户盯屏的 chat 流式**；
  `app.state.llm_no_retry`（`max_retries=0`）给**洞察 / 评价分析 / L2 精排**三处。
  ⇒ **L2 的归属从 `app.state.llm` 改成 `app.state.llm_no_retry`**（上面那条 02:0x 的归属描述**已被本条取代**，原文不删）。
  两发变异各有牙：把 `max_retries` 参数改成空操作 ⇒ 「429 只发 1 发」那条红（默认策略那一发仍 3 发，作为阳性对照）；
  摘掉证据门槛 ⇒ 单元档与端点档两条同时红。判据落在 `mall-ai/tests/test_llm_retry_policy.py`（6 条）。
  裁决二同步落地：`app/insight.py` 的 ⑤-6 改成「命中 0 条 **或词面重叠证据不足** ⇒ 不编」，
  规则与 A3 政策面**同一份**（`faq_tools.cjk_bigrams` / `has_evidence`，原 `_cjk_bigrams` 改名公开）。

**什么情况下推翻**
1. StepFun 侧改计费/限流语义（429 不再按请求数计）⇒ 裁决一的省钱理由消失，但"快失败走降级"仍有延迟收益，要翻得先重测一发。
2. 语料灌大且检索层带出原始分 ⇒ 可以谈标定阈值，那时按上面"并存"的口径复议。
3. 产品明确要洞察"宁可慢也要有" ⇒ 裁决一对 insight 那一路放宽（要单独成批，并保留预算与日调用闸）。

## D76(会员积分与成长值的入账时点＝支付成功) 2026-09-30 18:5x ⇒ 🟡 **本会话按推荐拟定、用户未明示批准，待追认**

**背景**：P-23 是 PC 仓 09-25 登记的（`mall-agent-web/plan/04` 那一行，本仓 `plan/05` 里此前**零命中** —— 见下面"漏账"那条）。09-30 三仓并行轮里 PC 批25 把它升级成「前端有四格在摆这两个数 + 一条权益标签」，并推回三选一（补入账／撤积分块／维持现状）。我按推荐定了**入账时点 = 支付成功**并把这条写进批78 的提示词；用户当轮的回话是「写出对应的提示词」，**没有一句明示"按支付"** ⇒ 按 §6 三分法这条只能记成 🟡 **待追认**，不许写成"用户已裁"。（他明示批准的是另一件：**⛔ 不做自动升档** —— 那本来就是"不越界"，属默认安全档。）

**一手依据（本会话现读，行号会漂，复跑请重取）**
- `mall-portal/.../OmsPortalOrderServiceImpl.java:172` `order.setIntegration(calcGifIntegration(...))`、`:174` `order.setGrowth(calcGiftGrowth(...))` —— 算出来**只写进订单行**，从不写回 `ums_member`。
- `updateIntegration` 全仓三处调用点**全是扣/退**（下单扣 `useIntegration`、超时关单退、取消退），**没有一处是加**；`setGrowth` 无一处落 `ums_member.growth`；评价服务对 `growth|integration` 零引用（PC 批25 与我各查一次，同结论）。
- 接缝现成：`paySuccess` 有两路调用方都过同一个实现 —— `OmsPortalOrderDevOpsController.java:30-34`（dev 桩）与 `AlipayServiceImpl.java:100`（真回调，注释已写「幂等与扣库存在 paySuccessByOrderSn/paySuccess 内部保证」）⇒ **一处改动覆盖两路**。

**为什么定在支付（而不是下单）**
1. **不新增回收面**：下单即入账 ⇒ 必须再写一条"取消/超时回收 `gifIntegration`"的新语义，而现有那两处退分代码只管"用掉的分"；支付入账 ⇒ 未付款的单根本没入过账，**一行回收逻辑都不用写**。
2. **对得上"本单可得"这个词**：订单行那两列的语义天然是"这单完成后你能拿到"。
3. ⚠️ 代价照记：入账发生在 `paySuccess` ⇒ **幂等必须真做**（那口可被重复调，重复回调不扣两次库存，同理⛔ 加两次分）。判据里"连调两次 ⇒ 数值不变"这一发不配，整件不算完。

**三条边界（写死，防下一棒顺手扩）**
- **秒杀单不参与入账**：`SeckillOrderWriter.java:136` 现写 `order.setIntegration(0)`，那是既有设计选择，本件不动它，只在卡上写明。
- 🔴 **⛔ 不做自动升档**（这条用户未反对、且属"不越界"档）：只入 `growth` 会让 `MemberLevelVo` 的下一档判定（`growth_point` 严格大于当前成长值）跟着动，但 `ums_member.member_level_id` 没人写 ⇒ 会出现"成长值涨了、等级名与权益不变"的**半动状态**。真升档要写 `member_level_id`，而**等级会变会员价**（`pms_member_price` 按等级定价 = 资损面）⇒ 升档单独成批、单独拍。
- 评价得成长值（那条 `priviledgeComment` 标签的承诺）**随评价提交即时入账**：评价不参与订单状态机的扣/退配对；判据要含"同一评价重放不能重复加"。

**🔴 本条同时补一笔漏账（我的失误，照实记）**：用户 09-30 令「按推荐做」的那批批复里，**入账时点这一条既没进 `docs/decisions.md`，也没进 `plan/05`，`plan/08` 里没有它任何一张卡，队列 `next_run_hint` ①~⑬ 里也没有它**（现证：`grep -c "^## D" docs/decisions.md` 当时仍是 75；`grep "P-23\|入账" plan/08-任务卡.md` 零命中）。⇒ 下一棒开工时这件**看起来像没被拍过**，会把已定的时点重开一遍。正确姿势是我在批78 收口勾账时就抓出来（它报的交付物里没有 D76，我当时没核这一项）。现值只到"登记 + 卡未出"：⛔ 别把本条当开工许可，**开工先出卡**（本仓「并入即改卡」规矩）。

**连带两处更正（同批现证，原句不删、加 dated 更正）**
1. 队列 `next_run_hint` ① 那句「FA4 面板本身在 admin 仓 ⇒ 只剩前端把按钮接上 + 画六列三态」**已过期**：admin 仓批㊵（`eb95675`）已接上按钮 + 六列三态，批㊶（`c353b00`）已在**真后端**点验四格并清掉残留（`e6f6350`）。
2. **号段撞了**：`next_run_hint` ③ 写「M7（评估与 CI，暂定批78）」，而 **批78 这个号已被 P-18b 用掉**（`195b118`，卡名「批78-P-18b」）。⇒ 不改历史号（改号会在 `logs/`、`docs/` 造三处漂移），M7 顺延记作 **批79**；本仓「新号先 `grep -c "^## D"` 重新数」那条规矩同理适用于批号 —— 领号前先数已有号。

**什么情况下推翻**
1. 产品要"下单即得分"（例如把积分当促单工具、允许未付款也得分）⇒ 本条第 1 条理由消失，但同时必须新写取消/超时的回收判据，属另一件工程。
2. 追认时被改成"订单完成后入账"（status 由 1→4 那一跳）⇒ 判据②的幂等宿主换成那一跳，且"支付后取消"要重新算回收；这是可换的落点，但**要先想清楚退款路径**（`alipay.refund.enabled=false`，退款链路现在是 local 桩）。
3. 若有人判断"等级半动状态不可接受" ⇒ 那不是本件的判据，而是升档那一批的立项理由；两件事不许并做。

## D77(向量面增量对齐：常驻形态＝独立进程＋系统守护、失败账先不建) 2026-10-01 20:5x 用户在批72-补6 简报后拍「乙 + Ⅰ」⇒ 两条落定

**背景**：⑩（三张向量面 + A5/A3 的常驻归属）自 09-29 挂在队列、连续多轮的 `next_run_hint` 带着「未定」二字。本会话（批72-补6）把它拆成**两轴各三档**呈报（简报 `logs/2026-10-01-批72-补6-⑩向量面常驻归属决策简报.md`，登记 `plan/05` 档 B `T-58`），用户逐轴选：常驻形态取**乙**、失败账取**Ⅰ**。

**选了什么**
1. 🔴 **常驻形态 = 乙：独立进程 + 系统守护**。`mall-ai/jobs/embedding_job.py`（入口 `python -m jobs.embedding_job`，`--interval` 缺省 30 s）作为**独立常驻进程**跑，由进程管理器守护（生产 Linux：systemd unit；本机 dev：NSSM 或前台手工，形态一致）。
   - ⛔ 不取**甲**（挂 `app/main.py` 的 lifespan）：作业与请求同进程，embedding 打 Ollama 会占线程/连接，且作业异常面牵连服务。
   - ⛔ 不取**丙**（调度器每 N 秒 `--once`）：cron 最小粒度 1 min 与判据⑤-4「增量 ≤1 分钟」**踩线**，且上一趟没跑完会叠趟。
2. 🔴 **失败账 = Ⅰ：先不建表**。向量面**可重算**（重跑一趟即自愈），与「业务写必须落账」（D53/D54 那条 pms↔ES 链）不同级；巡检用现成日志 + `--dry-run`。
   - ⛔ 不取**Ⅲ**（复用 `pms_es_sync_fail_log`）：语义不同（那条是商品→ES 的写路径），混用后读不出"哪条链失败"。
   - **Ⅱ**（新建表）是 **DDL** ⇒ 本批**不出**；将来确有追溯需求再走纸面方案 + 回滚脚本（AGENTS §2）。

**连带纠正（同批现查，不是用户口径）**：**A5/A3 不产生"常驻"** —— A5 是 mall-portal 的 `afterCommit` + 有界线程池异步打 `POST /analysis/comment`（`docs/api/ai.md` §10）、A3 是 chat 端点，都是**请求驱动**；它们依赖的只是"`mall-ai` 服务常驻"（`runbook ④` 已有起法）。⇒ ⑩ 里真正要单独常驻的**只有 `embedding_job`**。

**落地**：`docs/operations/runbook.md` 新增 **④.6**（起法 + systemd 模板 + 巡检命令）。本批⛔ **不在任何机器上注册服务**、⛔ 未起进程（只写文档）；`plan/05` `T-58` 由「等拍」转「已拍（乙+Ⅰ）」。

**什么情况下推翻**：① 产品要求向量面与源**秒级**同步 ⇒ 30 s tick 不够，那时要么降 interval 要么改触发源（同时推翻 D73 的"触发源 A"）；② 运维要求失败可追溯/可重试 ⇒ 走 Ⅱ 的 DDL 纸面；③ `mall-ai` 服务与作业改为合并部署（如单容器）⇒ 甲 重新评估。


## D78(P-10 历史媒体 URL 的 `${MEDIA_BASE}` 定值＝归一到已实测可用的本机 MinIO 口、不迁媒体域) 2026-10-03 20:0x 批131 执行；授权出自用户 19:4x 回话「② 你可以自己确定」

**背景**：P-10 的「历史媒体 URL 批量改写」从 09-25 挂到今天，卡的从来不是**要不要改**而是**改成什么值** —— PC 仓纸面方案（`mall-agent-web/plan/pc/PC-05-P10-…（纸面·待授权）.md`）§7 把 ①`UPDATE` 授权、②`${MEDIA_BASE}` 取值、③是否同步填 prod `.env`、④ES 重建凭据与窗口 四件全推给用户/运维，本仓队列 `plan/09` §2.1 第 1 行又写着「授权已给」，两处口径互斥 ⇒ 谁都不动。19:4x 用户一句「你可以自己确定」把取值权移交接手会话 ⇒ 本批按 §2「同步类改动单独成批」执行。

**选了什么**
1. 🔴 **`@B = http://localhost:9000/mall`（归一，不是迁域）**。判据 = 三条实测：同一对象键 `https://localhost:9000/...` **今天就连不上**（`code=000`，MinIO 的 9000 只发 HTTP），把它换成 `http://` 就是 `code=200`；协议相对 `//localhost:9000` 的 78 处只在「上传那台机器 + http 页面」这一组前提下碰巧出图。⇒ dev 的真源就是本机 MinIO，**把三种写法收成已实测可用那一种**是唯一不依赖编造的选择。
2. ⛔ **不取**「迁到某个媒体域」：那要先有域名 + TLS + OSS 三件，全不在本仓处置范围（`AGENTS.md` §2 与纸面方案 §8-3 都明文 ⛔ 不编真域名、不写凭据进仓）。编一个 `img.example.com` 进 433 行业务数据 = 把"能跑的 dev"换成"到处 404 的 dev"。
3. 🔴 **prod `.env` 的 `VITE_MEDIA_BASE` 保持 `CHANGE_ME`**（纸面方案 §3 那句「@B 与 prod 基址必须同值」在 dev/prod 是**两套库**的前提下按环境各自成立；把 dev host 写进 prod 配置是错的）。

**执行时抓到的一条方案级缺陷（不是口径问题，照实记进 PC 纸面方案的适用边界）**：纸面 §4.3 的三 pass `REPLACE` 模板，顺序成立的前提是 **`@B` 不含 `localhost`**。本次定值 `@B` 恰含 `localhost` ⇒ 第 ③ pass 的 needle `//localhost:9000/mall` **是目标串自己的子串**，照原模板跑会把**已经是目标形状的 419 行**改成 `http:http://localhost:9000/mall`。⇒ 实改：pass ③ 加左邻锚点 `="//localhost:9000/mall`，且**锚点覆盖率当场量到 100%**（27/27 + 51/51 = 78，与协议相对总数两条路交叉相等）才敢用它当唯一命中条件。⚠️ 下一棒若把 `@B` 换成不含 localhost 的域，**原模板的三 pass 顺序仍然适用**，别把这条当"模板错了"删掉。

**落地与读数**：写集 14 行（`ums_admin.icon` 5 / `ums_member.icon` 2 / `pms_product.detail_html` 1 / `pms_product.detail_mobile_html` 6）= pre-check 预测 `rows_to_change` **逐字相等**；事务内执行，`COMMIT` 前三类废串自查全 0；后置两不变量 = 非目标写法归 0 + **总处数 543 前后不变**（活库 543 ≠ dump 493，差 50 是后来新增的车行/订单行）；备份留云机 `~/backups/mall.pre-p10-20261003200354.sql`（194,533 B，MD5 `69cab7041f69c5a84a16c1b05ae7531b`，现证含改前串；⛔ 不取回本机 = 不占 §3.9 出向预算）。**ES 未重建**：`pms` 索引 20/20 文档 `pic` 本就全 `http://localhost`（`pms_product.pic` 那列 `rows_to_change=0`）⇒ 纸面 §4.6 那一跳今天不构成动作（量出来的，不是推的）。细则与全表读数见 `docs/operations/runbook.md` §8 末「批131」段、取证 `logs/2026-10-03-批131-P10媒体URL归一.md`。

**什么情况下推翻**：① 媒体域 + TLS + OSS 那一跳落地 ⇒ 那时 `@B` 换成真域，且**必须**同批改 prod `.env` 并跑 `POST /internal/esProduct/importAll`（因为那会动到 `pms_product.pic`）；② 若 dev 要共享给他人访问 ⇒ `localhost` 这个 host 本身就不成立了，应改 LAN 地址或反代，那时本条的「不编域名」判据让位于可达性；③ 回滚走 pre-image 回灌（纸面 §5 两级回滚里的那级"正解"），⛔ 别用反向 `REPLACE` —— 反向会把三种写法压成一种，不是逐字还原。

## D79(评价 AI 分析的失败：按 D77 那把尺**不建账、改做自愈补扫**，且补扫**缺省是关**) 2026-10-05 01:1x 批166 执行 ⇒ ✅ **两格均已落（2026-10-12 批315 核对）**：① 补扫开关 2026-10-05 用户裁「补扫开」后翻 **true**（D82①，`application.yml` 与 `@Value` 两处；Nacos `mall-portal-dev.yaml` 无覆盖 ⇒ 生效值 true）；② 批165 失败账表 `pms_comment_ai_fail_log` 已由批199（2026-10-06）执行于云机 dev、随 10-10 数据回搬进**本机库**（批315 现证：11 列 + **4 行真实失败账**、`attempts` 已至 5 ⇒ 写账链在跑）

**背景**：批165 刚为这件事出了一份**纸面**建表单（`docs/backend/comment-ai-fail-log-change-order.md`，`pms_comment_ai_fail_log`，
§2 唯一允许形态 = 只出方案 + 回滚），并在收口写「要继续需用户给一个授权」。本会话把那句话**反过来量 D77**（用户 10-01 拍「乙 + Ⅰ」时定下的尺：
「**可重算的**失败先不建账，重跑一趟即自愈；账只留给『业务写必须落账』那一类」），量出的结论是：**批165 那份单子的前提被推翻了一半** —— 
评价分析正是可重算的（重跑一条 = 覆盖同一行；幂等由批133 的条带锁 + 「按商品重算」的聚合保证，两者都已实测），
所以「要授权才能继续」这一条**只对『建账』成立，对『让失败自己愈合』不成立** ⇒ 后者当场做掉，⛔ 不等 DDL。

**选了什么**：① **零 DDL 的补扫**（`CommentAiSweepTask` + `CommentAiService.requeueUnanalyzed` + DAO 两法）替代建账 —— 补扫比台账多做一件台账永远做不到的事：**它真的重试**；
② 分档**复用已有两列语义**（`PmsCommentWithAi.java:16-17` 早定义了「有 `ai_analyze_time` 但 `ai_sentiment` 空 = 分析过但没分析成」，
`CommentAiListAndProxyIT.java:38` 的 `997_302` 夹具就是那一格）⇒ **零新列**，FA4 面板不必改口径；
③ 终态（取不到正文）才盖章，且盖章 SQL 带 `AND ai_analyze_time IS NULL` ⇒ ⛔ 绝不覆盖一次真实分析成功的时间；**失败不盖章** ⇒ 留在候选集里被重试（这就是自愈的全部机制）；
④ 🔴 **缺省 `mall.ai.comment-sweep.enabled=false`** —— 每一发补扫都是**付费模型往返**（单发实测 6.0 s / 750 tokens），而确定性失败（内容不合规、模型恒空）
在打开期间会**每轮重试** ⇒ 「重试到第几次算完」这个答案**在批165 那张账里，不在代码里** ⇒ 开关归运维拍，⛔ 不拿「已交付」冒充「已开启」。

**为什么没顺手把批165 那张单子作废**：两件事各自独立成立 —— 补扫解决「没人再碰它」，账解决「碰了 N 次还不行怎么办、以及能不能对账」。
本批**既没拿补扫冒充账已解决，也没拿账当借口停下来**；纸面单原地不动，要不要建 = 用户/DBA 拍。

**读数与判据**：`CommentAiSweepTest` 七条 + 九发变异 0 存活（M8「只数候选不排队」最初**存活**，换来判据③补一句 `submittedCount()` 阳性对照）；
门禁 **353 → 360**（portal 179→186）；IT 222 / pytest 414 不动。🟡 候选 SQL 那四条 WHERE 与那条 `IS NULL` **没有判据**（mock DAO 测不到 SQL）——
下一批挂 `upgrade-t54.sql` 进 portal 夹具后补一枚 `CommentAiSweepSqlIT`。⚪ 未起活体 ⇒「真库现在有几条候选」无读数。
取证 `logs/2026-10-05-批166-评价分析失败自愈补扫-零DDL.md`、`docs/api/ai.md` §10.3。

**什么情况下推翻**：① 用户拍「要账」⇒ 那张表按批165 的单子建，补扫改成**只重放账里的 PENDING**（那时盖章口径要重定）；
② 运营给出「重试封顶 K 次」的口径 ⇒ 需要一列/一张表记次数（又回到 DDL），或改用「只补最近 N 天」的时间闸（零 DDL，本批刻意没做，因为 K 与 N 都归用户拍）；
③ portal 变多实例 ⇒ 补扫的候选集会重复排队（幂等不会写坏，但会白花钱），那时要 DB 侧协调（同批133 那条「假设单进程」的边界）。

## D80(退款**不退券**＝现状口径，本批只把它钉成判据；要不要改成退券归用户拍) 2026-10-05 02:2x 批168 执行 ⇒ 🟡→✅ **已被 D82② 反写并落码（批176，`fcec4ee`：两条成功路径收口 + 按 `order_id` 精确回退；判据反写为 `successfulRefundReturnsTheUsedCouponExactlyByOrderId`）—— 2026-10-12 批315 更正本行过期头注**（用户当日令该项「等下加入任务列表」：核实为**已交付、无待办**，如实回报）

**背景**：批161 现证过一句「取消与超时退券，退款链四个落点零碰券」，并明写「是不是缺陷属业务裁决，⛔ 不是我能替用户定的」；
从那天起这件事在台账里一直是**悬着的疑问**（`plan/automation-queue.md` 的 `next_run_hint` ⑤、`logs/2026-10-04-批161…:79`），
`docs/` 里零条明文口径、测试里零条相关判据 ⇒ 「今天到底是什么行为」只剩会滚掉的日志。

**本会话做的两件事（都不是改行为）**：
1. **取证补齐**（源码级 + 仓内级，按 §6.6 四档口径写清归属）：退款链 6 个写库落点逐文件搜 `coupon/券/use_status/integration/积分`
   = **7 个文件逐文件 0 命中**（口径：`grep -icE 'coupon|券|use_status|integration|积分'` 的**出现次数**，Python 复核同数）；阳性对照 = 同一 pattern 在 `OmsPortalOrderServiceImpl.java` **300 处 / 184 行**；`selectRefundContext`（`PortalPaymentDao.xml:39-54`）
   是显式列清单、上下文对象无券字段 ⇒ 排除「被 `SELECT *` 或继承掩盖」这一族假阴性。取消那支的退券在
   `OmsPortalOrderServiceImpl.java:452/508` → `updateCouponStatus`（`:819-836`，守卫 `:824`）。
2. **把现状写成判据**：`RefundChannelLocalIT.successfulRefundLeavesTheUsedCouponUntouched`（本类 7 → **8** 条，实测 `Failures: 0`）
   —— 券夹具刻意铺成**取消那支会去清的那种形状**（`use_status=1` 且 `order_id` 指向本单、member/coupon 都对得上），
   所以「四个断言全绿」不是"铺错了所以看不见"，而是"退款这一轮真的没碰它"。🔴 阳性对照两半：券行先证"真存在真占用"，
   再证退款自己的 `refund_status` NULL→1 与幂等号 `RF{applyId}-1` 确实落库（缺后一半，"券没动"什么都证明不了）。

**裁决与边界**：**本批不改语义**。理由是「退款完成后券该不该退还」是**业务口径**（涉及资损方向、运营可解释性、
以及和 `D76/P-23` 积分入账时点的联动），不是技术缺陷 —— 代码在两条链上各自自洽，缺的是一份**说明**。
⇒ 现在有了说明（`docs/api/payment-refund.md` §4.5）+ 判据 + 一条"要改就这么改"的登记。

**如果用户拍"要退券"，实现四要点已登记在 §4.5**（摘要）：① 落点 `AlipayRefundServiceImpl.java:136` 之后，
🔴 但 `:108` 的查单兜底成功路径不经过它 ⇒ 两处要合进同一个 `settle(applyId,1)`，否则漏一格；
② ⛔ 不能直接复用取消那支 —— `:824` 的守卫按 `(member_id, coupon_id, use_status)` 取 `get(0)`、**不按 order_id 过滤**，
`per_limit > 1` 时会误清同券另一张在用行（**D34** 同族）；③ 幂等窗口两头都危险：写在成功回填之后而进程崩在其前 ⇒ 券永不退；
写在之前 ⇒ 走重发分支退两次 ⇒ 必须与退款幂等一起设计；④ 积分（`use_integration`）同族未决，一并拍。

**什么情况下推翻**：用户拍"退款要退券" ⇒ 本条 D80 的口径改成"缺陷"，并按上面四要点另立一批（判据①②③④ 全部反写，
`RefundChannelLocalIT` 那条口径判据要改成"退款后 use_status 回 0 且按 order_id 精确"）。

## D81(A5「摘要」落码时的三点代定 + 两处对草案的刻意偏差) 2026-10-05 02:3x 批169 执行 ⇒ ✅ **2026-10-12 用户令「③按推荐做」⇒ 追认生效**（批315）；其中①（先只做内部口）已被 **D82③** 反写为「A5 摘要做全」并落码（批177，`58d875c`），TTL=1h 与 N=3 两点维持

**背景**：`plan/04b` 是用户 10-03 令「起草规格给你审」产出的**草案**，明写「未审不落码」，§7 留三点待人拍。
10-04 用户在批164~165 的清单上回过一句「可以，我都批准」（其中第③条就是「审 `plan/04b` §7 三个待拍点 ⇒ A5「摘要」落码」）
⇒ 本会话按那口径把三点**代定**并落码；⚠️ 「批准开工」不等于「认可取值」，所以取值全部标 🟡 待追认、且每条都给了改口径的成本。

**三点代定**：① 归属 = **先只做 mall-ai 内部口**（C 端要网关路由 + portal 透传 + 前端消费点，跨仓且消费点不归本仓）；
② TTL = **1 h**；③ 门槛 N = **3**（与 A5 第一片「一个商品几条评价才算有得说」同量级；改 N 只是一枚配置，判据①的阳性对照会跟着动）。

**两处刻意偏差（不是遗漏，写在代码头注里，⛔ 不许假装按草案做了）**：
- 缓存**用既有进程内 `QueryCache`** 而非草案 §4 说的 Redis —— 现证 `.venv` 里 `redis` 包 0 命中、
  而 `app/retrieval/cache.py` 的模块注释本身就明写「⛔ 不引 Redis 依赖：D43 的口径是表是真相、缓存可丢」
  ⇒ 为这一件新增运行时依赖是**扩大面**，不是实现规格。
- 路径/方法用 `POST /analysis/summary`（内部凭据门）而非草案建议的 `GET /ai/summary/{productId}` ——
  聚合结果在请求体里（GET 塞不下），且与已交付的 `/analysis/comment` 逐字同形；**不给 C 端直挂**（摘要会花钱，不能让会员直接驱动）。

**判据与读数**：`tests/test_summary.py` **13 条**（草案 §6 的六条 + 鉴权 401 / 降级 `X-AI-Fallback` / 成本账三格端点形状），
🔴 其中「条数不够 ⇒ **一次 LLM 都不发**」与「脱敏」两条断的是**调用计数与 prompt 内容**，⛔ 不是断文案；
变异七发 S1~S7 **0 存活**（S4「把整行序列化进 prompt」被打红 ⇒ 脱敏这条红线的现实漏法被封死）。
全量 pytest **414 → 427**（+13 全部来自新文件）；零 DDL、零真模型调用。

**失效接线**：🔴 **批170（同日）已接上** —— `CommentAiService.invalidateSummary(productId)` 在「回写 + 计数 + 聚合重算」全部完成之后调 `POST /analysis/summary/invalidate`，整段包 try（作废失败只 warn，⛔ 不许把已成功的分析带回失败；最坏是等 TTL 1 h 自然过期）。⇒ 本条从「有这个口、不是在跑」变成**在跑**；判据三条 + 变异三发各有牙（`logs/2026-10-05-批170-摘要失效接线.md`）。

**什么情况下推翻**：① 用户改拍「C 端也要」⇒ 加 portal 透传 + 网关路由（另立一批，含 C 端判据）；
② 运营给出别的 N/TTL ⇒ 只改 `mall.ai.summary.*` 两枚键，判据不动；③ 若要摘要落库（而不是每次现算）⇒ 那是 **DDL**，⛔ 归用户/DBA。

## D82(用户 10-05 裁决：**补扫开** + **退款要退券** + **A5 摘要做全**；本条 supersede D79/D80/D81 里被点到的三处取值) 2026-10-05 17:0x 用户原话「补扫开,,退款需要退卷，D81 要做就做全部并完善」⇒ 三条落定

**① 补扫开（s u p e r s e d e s D79 的「缺省关」）**：`mall.ai.comment-sweep.enabled` 翻 **true**（`application.yml` 与 `CommentAiSweepTask` 的 `@Value` 缺省**两处同改**，⛔ 不让两处不一致）。
生效含义：portal 每 5 分钟一轮、单轮最多 20 条候选，把「从没成功试过」的评价重新排进那条有界队列 —— **每一发都是付费模型往返**，
且**确定性失败（内容不合规、模型恒空）会被每轮重试**（D79 记过这条残余）。⇒ 与批165 那张失败账的关系变了：
「重试封顶」这件事从可选变成**该做**（要么建账记次数，要么另设时间/次数闸）——**列入待办，DDL 仍归 DBA**。

**② 退款要退券（⛔ 反写了 D80 的「现状口径」）**：D80 当时把「退款不退券」写成现状明文口径并要求追认，用户现在明确**要退**。
⇒ 这是一件**改钱路语义**的活，按 `docs/api/payment-refund.md` **§4.5** 已登记的四条要点实现（落点 `AlipayRefundServiceImpl.java:136` 之后，
🔴 但 `:108` 查单兜底成功路径不经过它 ⇒ 两处合进同一个 `settle(applyId,1)`；⛔ 不能直接复用取消那支的 `updateCouponStatus`
（`:824` 守卫按 `(member_id, coupon_id, use_status)` 取 `get(0)`、**不按 `order_id` 过滤**，`per_limit>1` 会误清同券另一张在用行）；
幂等两头都危险（写在成功回填之后而进程崩在其前 ⇒ 券永不退；写在之前 ⇒ 走重发分支退两次）；积分同族随 D76/P-23 一并拍）。
判据反写：`RefundChannelLocalIT.successfulRefundLeavesTheUsedCouponUntouched` 那条口径判据要**改成**「退款成功后 `use_status` 回 0 且按 `order_id` 精确回退」，
并新增幂等格（同一申请二次回调不得退第二次）。

**③ A5 摘要做全（s u p e r s e d e s D81 的「先只做内部口」）**：用户要求「做就做全部并完善」⇒ 在已交付的 mall-ai 内部口之外，
补 **portal 透传读口 + 网关路由**，让 C 端商详页能真取到摘要；「完善」按已验证的口径补齐（`basedOn` 真值回显 + 缓存命中位 + 降级帧）。
⛔ 仍不变的两条：进程内 `QueryCache`（不引 Redis，理由见 `app/summary.py` 头注）、`N=3` 与 `TTL=1h`（若要改只是一枚配置键）。
⚠️ 前端消费点归各前端仓会话（本仓出提示词，⛔ 不写别的仓）。

**🔴 2026-10-05 18:5x 用户追加裁决：退款退券**先做**（排在商品转移与 A5 做全之前）**。
理由（我提的、用户点了头）：批168 那条判据 `RefundChannelLocalIT.successfulRefundLeavesTheUsedCouponUntouched` **此刻还在钉住"退款不退券"**，
与本裁决**正好相反** ⇒ 压得越久，越可能有别的会话（前端/文档）据那条旧判据去写。⇒ 本批已就地把那条判据与其文档标注为「**与用户裁决相反，待反写**」。
⚠️ 编号让位：正在跑的 ZCode 会话已占用 批174（活体读数轮，已交）与 **批175（商品转移写口，进行中）** ⇒ 退款退券顺延为 **批176**、A5 摘要做全为 **批177**、商品操作日志为 **批178**。

**什么情况下推翻**：① 若补扫打开后发现花费或 429 不可接受 ⇒ 关掉开关即可（一枚配置）；② 退款退券一旦上线，
`docs/api/payment-refund.md` §4.5 的「现状」段要整段改成「退款也退券」并写清按 `order_id` 精确回退的理由。

## D83(P-41 写侧候选②采纳：**删券连带把未使用流水置失效**；二选一裁决就此双轨收口) 2026-10-07 23:0x 批234 执行（用户令「T-46 排期、生产 DDL 完成这些」——把队列里「归用户/外部」的生产 DDL 集群交给本会话完成，P-41 写侧候选② 是其中唯一代码件 ⇒ 此令即为采纳）

**语义（单一落点）**：`SmsCouponServiceImpl.delete()` 在既有三连删（券本体 + 商品关联 + 分类关联）之后，把该券名下 `sms_coupon_history` 里 `use_status=0`（从未使用）的行置为 **`use_status=2`**——这是 schema 注释里既有的失效值（`0->未使用；1->已使用；2->已过期`），全仓没有第二处按行值写它 ⇒ 不撞语义、零 DDL。**已使用（=1）的行一个字段不动**：它们连着 `order_id`/`order_sn`，是真实使用审计，删券不改写历史。

**顺序与失败形态**：置失效放在三连删**之后**——若它失败，最坏退回「悬空行」形态；结算侧由批227 的读侧守卫（`getDetailList` 的 `AND c.id IS NOT NULL`）兜底，**不会复活结算页 500**。删券不回滚（既有行为不动：`delete()` 本就无事务注解，本批不扩大）。

**双轨关系**：批227 选了候选①（读侧过滤）修结算页 500；本批补的是候选②（写侧一致性）——两者不是二取一的对立件：①挡"悬空行进候选"，②让数据自己说真话（悬空流水不再是"未使用"）。**既有悬空行不做回填**：共享 dev 库的 65/76/80/81 四行是 P-41 复现样本（用户令保留），②只对今后的删券生效。

**判据**：`CouponDeleteHistoryInvalidationIT` 4 格（真 MySQL 容器 + 真 service）：未使用→2 ／ 已使用连 order_id/order_sn 原样 ／ 同库活券流水不受牵连 ／ 无流水删券返回 1 不变；变异 M1（摘调用）红 2 格、M2（摘 `use_status=0` 过滤）红在审计格 ⇒ 两条语义各有牙；源码 md5 `2b7ea4b9…` 逐字还原；门禁 424 不回退。

**什么情况下推翻**：① 若运营要"删券连已使用记录一起清"⇒ 那是销毁审计，须另立 D 并带 DBA 审查，不许在本语义上顺手扩；② 若引入"删除"形态的第三状态（如 `use_status=3 已作废`）⇒ 那是 schema 注释外的值，属 DDL/契约变更，同样另立。

## D84(接口文档线立为 241/242/243 三批：**注解覆盖率现证满格，缺的是「进没进文档」与「谁能看文档」**) 2026-10-08 17:0x 审查轮立（用户令「审查后端有没有写 Knife4j 这种接口文档」→「合理安排方案处理这些问题」；本轮**零代码改动、零配置改动、零 DDL、零 Nacos、零起服务**）

**现证的部分**（口径 = `.qoder-tmp/doc-coverage-probe4.py` 逐文件比对「方法级映射数 vs `@Operation` 数」；注意本仓方法级映射绝大多数写成 `@RequestMapping(value=…, method=RequestMethod.X)` 而非 `@GetMapping`，计数脚本第一版据此数出 0，是**工装错不是代码错**）：75 枚控制器 / **314 个方法级接口 / 314 条 `@Operation`，逐文件差值全为 0**；`@Tag` 75/75；空 summary 0 条；springfox 老注解（`@ApiOperation`/`@ApiModelProperty`/`io.swagger.annotations`）全仓 0 ⇒ 不存在「半迁移」。`@Schema` 落点：mbg 实体 383 / admin DTO 141 / portal 119 / search 23。⇒ **「有没有写文档」的答案是「写了，且逐接口写」，这条有读数、不是印象。** 装配面：knife4j 4.5.0 + springdoc 2.8.17（`pom.xml:55-56`）、依赖治理在 `:152-174`（knife4j-openapi3-jakarta **排除内置 springdoc** 再手动指定 webmvc-ui，这层排除是刻意的）、文档栈挂 `mall-common/pom.xml:39-43` 向下游 inherit、网关 `strategy=discover` 聚合（`mall-gateway/…/application.yml:149-158`）、每模块一份 `SpringDocConfig`（bearer JWT + `GlobalOpenApiCustomizer` 给每条 operation 补 `Authorization`）。

**没现证的部分，以及为什么「注解读满」仍不等于「文档到位」**：文档可见性由**扫描包**与**鉴权白名单**决定，不由注解决定，而这两处**一条判据都没钉**（`mall-*/src/test` grep `v3/api-docs|swagger|doc.html` = 0 命中 ⇒ 文档面自始在回归网之外）。据此查出三格：① portal `application.yml:128-130` 的 `packages-to-scan` 只一个包，把 `seckill`/`ai` 两子包共 **8 个接口**关在文档外；② 5 处查询 POJO 无 `@ParameterObject`（全仓 0 命中，且 admin `:103`、auth `:42` 显式写了 `default-flat-param-object: false`）⇒ 列表口的筛选字段不成参数；③ 文档口在所有 profile 匿名可达 + 内部口没 `@Hidden` ⇒ 属暴露面不属质量。🟡 三格的**后果**目前都是源码级推定，运行时读数分别归 241/242 的判据，**没起服务就不写 ✅**。
附一条工装级现证：`@ParameterObject` 的全限定名是**解真仓 jar** 得出来的 `org.springdoc.core.annotations.ParameterObject`（`springdoc-openapi-starter-common-2.8.17.jar` 内该 class 在），上游 1.x 的 `org.springdoc.api.annotations.*` 在 2.8.17 里**不存在** ⇒ 照 README 抄会编译不过。

**裁决（切批与归属）**：**批241** 办 ①②（本仓可自推：portal 一行 yml + 五处注解 + **本仓第一组文档结构判据**两枚 IT `ApiDocGroupIT`/`ApiDocCoverageIT`，把「新控制器落在没扫的包里」这类漂移从此钉住）｜**批242** 办 ③，🔴 **等 `T-59` 拍档才开工**（三档正文与推荐在 `plan/05` 档 A 新行，推荐乙）｜**批243** 办 mall-ai 的 OpenAPI 进不进 knife4j 聚合（`mall-ai/app/main.py:227` 没关 docs，而 `discover` 只按 `/v3/api-docs` 取 ⇒「聚合那栏取不到」是**推定**，要起网关 + uvicorn 才成读数）。卡正文在 `plan/08` 末三张。

**为什么不做成一批**：③ 的改动面是网关配置与 prod 配置，且 `secure.ignore.urls` 属 `@ConfigurationProperties` 的 List —— profile 覆盖是**整表替换**语义，漏抄一行会连带弄没别的白名单。把它和 ①②（纯一行 yml + 逐点注解，半径 = 文档）塞同一批，等于让高风险改动搭低风险改动的车，出事时判不出是哪一手。

**什么情况下推翻**：① 用户若裁「这套文档只在内网给前端同学看、永不对外」⇒ ③ 整格降为**已知并接受**（照 `T-51` 那条终裁的处理方式：标已知 + 写明靠什么挡 + 设复议时点 = 对外服务前，此后不再提），批242 撤、批241 照做；② springdoc 跨小版本升级 ⇒ 本条那个全限定名要**重新解 jar 复证**，别信上游文档；③ 若日后真对外服务，`doc.html` 的匿名可达要与 `T-13`（端口绑定/防火墙）并一个窗口处理，不单独放开。

**取证**：`docs/api/api-doc-knife4j.md`（as-built + 逐条行号 + §4 归属批）、`logs/2026-10-08-审查-接口文档线立三批.md`、工装 `.qoder-tmp/doc-coverage-probe{,2,3,4}.py` 与 `.qoder-tmp/probe5-pojo.py`、输出 `.qoder-tmp/doc-coverage-4.txt`、`.qoder-tmp/probe5-out.txt`。

🔴 **当轮追记（17:2x）**：用户对 `T-59` 原话「按推荐做，现在就开工」⇒ **采纳乙档**（甲 + 五份 `application-prod.yml` 关 springdoc），批242 解锁；同一句另有「写开工提示词，我交给其他 agent 完成」⇒ 本轮不落码，241~243 三批的执行归接手方，交接件 `plan/2026-10-08-会话交接-批241-243-接口文档线.md`。
## D85(会员级请求闸落 mall-ai 进程内：键=`member_id`、保留真 429、生效半径=每 worker) 2026-10-10 批255 执行 ⇒ ✅ **20/min 按用户 2026-10-10「其他的按推荐做」生效（未逐格复核；加 worker/副本时这一格要先回来）**

**决的是什么**：花钱路径上没有"按人算"的频率闸（`cost.py:99-110` 只量进程总量且到线只 WARNING，`rerank_l2.py:93-121` 那五道只罩 L2 那一步）。

**三条取值（各有一条一手依据）**
- **键 = `grant.member_id`**，⛔ 不用 `session_id`/`thread_id`/IP：`AiTicketService.java:74` 每次发票都 `UUID.randomUUID()` ⇒ 按会话限等于让人调一次换票口就重置配额；IP 经网关静态路由过来（XFF 客户端可控），NAT 后多个会员还会并成一桶误伤。
- **真 HTTP 429 + `code:42901`**：码位取自 D18（`:87` 早写好"若将来要同壳 429，具名句柄是 42901"），⛔ 不新发明、⛔ 不包成 200。前端零改动（`apis/ai.ts` 只按 status 判、不解析 body、不重试）。
- **缺省 20/60 而不是 0=关闭**：告警线可以 0（那只是账），花钱天花板必须"没配也存在"。显式配 0 仍是关闭。

**代价 / 什么情况下不成立**
- 🔴 **生效半径是每 worker，不是每集群**。今天 uvicorn 单进程 ⇒ 等价全局；加 `--workers N` 或副本后实际值**静默变成 N×20**（不报错，只是更松）。真要收紧得把计数推到共享存储：Redis 被"爆炸半径"裁决挡住（Sa-Token 会话态在同一枚实例上），MySQL/PG 计数要 DDL。
- 固定窗口跨边界那一分钟理论可过 2×（与 L2 那枚日发上限同性质，刻意接受）。
- 被拦那一轮**不进 Langfuse**（`start_turn` 在闸之后），读数面只剩一行 WARNING + `limiter.stats()`；`/retrieval/search`（零生成）与内部凭据口（无会员身份）不接。

**什么情况下推翻**：① 出现第二个进程/副本 ⇒ 本闸降级为"每 worker 近似值"，必须改共享计数并补并发判据；② 某口单发贵 10 倍 ⇒ "一本账一个桶"要重议；③ 网关 Sentinel 真给 `/mall-ai/**` 配了限流 ⇒ 两处闸分工必须写明，⛔ 不许留"各拦一半、谁也说不清谁拦的"。

指针：判据与四发变异读数 `docs/testing.md` §74；契约与配置键 `docs/api/ai.md` §3/§11；过程与一手数字 `logs/2026-10-10-批255-会员级请求闸.md`；实现 `app/rate_limit.py`。

## D86(mall-ai 对话快照的默认档定在 SQLite、真待办定成保留期；Postgres 只出纸面包) 2026-10-10 批256 执行 ⇒ ✅ **方向已由用户裁（2026-10-10「D86保持SQLite，不加PG」）**；✅ 30 天按同批「其他的按推荐做」生效（未逐格复核）

**决的是什么**：归档稿那条 prod 档（`AI_CHECKPOINTER` + `AsyncPostgresSaver`）算缺口还是选择。**结论**：都不是，是**没执行到那一档**；而此刻换后端买不到任何能力。

**为什么不换（判据不是偏好）**：「侧车是单实例」这个假设同时坐在**四个进程内的面**上 —— SQLite 快照、检索缓存 `retrieval/cache.py`、成本账 `app/cost.py`、SSE 长连接；只换第一个仍然是一 worker。要付的却是第 8 件有状态中间件（本机唯一那枚 PG 属 langfuse 栈、AGENTS §2 禁碰）、Nacos 多一枚凭据、saver 自建表撞零 DDL 纪律、画像哨兵与跨轮恢复判据全部重跑。规模侧一手读数：10 天 675 checkpoint / 2441 writes / 3.0 MB ⇒ 这个事务量本机文件比一跳隧道更快。

**真待办 = 保留期，且必须排在任何后端搬迁之前**：`checkpoint.py` 全文 35 行零 ttl/零 purge/零 VACUUM，而快照里存着 `user_text` 与 `grounding.text`（渲染后的订单事实：单号/实付/收发货时间，`state.py:38-40`）。本机 gitignored 文件可接受，**进共享库就是无界 PII 存储**。取值 30 天 / `0=关闭` / 一天最多真扫一次，落点 = 启动一次 + `/chat/stream` 流结束的 `finally`（⛔ 不起 timer，惰性形状抄 `rerank_l2._roll_day`）。⚠️ 与 D85 相反的缺省是刻意的：**拦花费的没配也得有值，删用户数据的宁可给明确默认档**——"不删"才是无声的无界堆积。

**追记（批260 · 真数据副本现扫）**：两条以前台账里没有的结论。① `days=30` 在现网今天 **deleted=0**（最老线程才 10 天）⇒「功能已交付」≠「现网在瘦身」；喂 `days=1` 才真删 53 个线程、两张表全清、复跑幂等。② 🔴 **删行不缩文件**（`freelist_count` 0→727，字节数一分不少）⇒ 保留期买到的是"PII 留存时间有界 + 文件不再按轮次单调增长"，⛔ 不是"磁盘占用会降"（要降得 VACUUM，本仓刻意不做）。另：被删线程里出现 `-1:`/`-3:`（运营票）与 `1:nightly-*` ⇒ 这两类也一起受覆盖。

**纸面包（⚪ 未执行，方向已裁后仍留着是因为它记录了 blocker 的解法）**：`docs/operations/dba-execution-package-ai-checkpoint-postgres.md` + `document/sql/upgrade-ai-checkpoint-postgres.sql`（`schema-changes.md` 第 18 行）。四条 blocker 的确定解法：①「永不调 `setup()`」是可 grep 的断言（3.1.2 的 PG saver 没有任何内部建表调用点）⇒ 建表交 DBA；② DSN 作 env-only 第 5 枚锁 + 条件必填，反向守卫自动拒它出现在 dataId；③ 新增 `_dsn_host()` 而不是复用 `_host()`（后者会把 `user:password@host` 整串切进启动日志与 `/health`）；④ 启动期 `to_regclass` 只读核对，表不在就起不来并指到变更单，⛔ 不把"没建表"演成"图坏了"。
🔴 **若多实例成真，首选 MySQL 而不是 Postgres**（同业务库引擎、既有 DBA/备份/凭据路径、能与 `ums_member`/`oms_order` 同库 JOIN），代价是 LangGraph 无官方 MySQL saver。

**什么情况下重开这个话题**：① 要起第二个进程/副本；② 要按会员审计对话历史（那已不是 checkpoint 而是业务数据，落业务表 = DDL 走 DBA 立项）；③ 出现明确的跨主机恢复/备份要求，且现场本来就有带备份与监控的 PG 运维。

指针：判据与六发变异 `docs/testing.md` §75；现扫读数与代价（纯读 21.7 ms / 真删 92.7 ms / 未到间隔 0.004 ms）`docs/api/ai.md` §7 与 `logs/2026-10-10-批260-*.md`；实现 `app/retention.py`。

## D87(可疑评价：值域用有界枚举不用布尔、不下「刷单」结论、NULL 与 normal 分两档) 2026-10-10 批257 执行 ⇒ ✅ 六值名单按用户「其他的按推荐做」生效；✅ **业务复核格已关（2026-10-12 批315）**：用户令「没有什么运营和运维，按推荐做好」⇒ 六值名单**定稿**（本会话核代码现值逐字一致：`mall-ai/app/analysis/comment_analysis.py:36` 的 `SUSPICIONS = ('normal','no-content','template-repeat','mismatch','ad','abuse')`）

**决的是什么**：归档稿 `:322` 要的 `is_suspicious` 现仓没位（T-54 那六列里没有它）⇒ 要么补第七列，要么换形状。

**三条取值**
- **有界枚举不用布尔**（normal / no-content / template-repeat / mismatch / ad / abuse）：后台要"按值筛出一屏来看"，布尔只答是/否、运营拿到"是"也没有下一步；而枚举每一项都是模型**能从文本里看见的形状**。值域必须有限沿用 `ASPECTS` 那条硬规矩（让模型自由造词 = 把筛选面变垃圾场）。
- ⛔ **不下"这是刷单"的结论**：判刷单要订单与账号数据，评价文本里没有 ⇒ prompt 明写只描述看到的形状（§6"归因强度不得超过证据"落在 prompt 上）。
- 🔴 **`NULL` = 没判定 与 `'normal'` = 判过不疑 分两档**：列不给 DEFAULT、SQL 不 COALESCE、Python 面外值与缺字段一律 `None`、Java 只在 `isTextual()` 才写值。把"没判定"写成"正常"= 替每条评价盖一个结论，与"解析不出 ≠ 中性"是同一条红线的两半。

**为什么不挪用 `ai_quality` 省掉这次 DDL**：把"质量低"读成"疑似刷单"是**语义错误**（低质评价大量存在且无害，这么用筛选面第一天就不可信）；`ai_keywords`/`ai_aspects` 是原文证据的容器，更不能用。⇒ 老实补列。

**DDL 按用户授权执行**（备份 → 改 → 验 → 删备份，逐条数字见 `logs/2026-10-10-批257-可疑评价面.md` 与 `schema-changes.md` 第 19 行）；**库 = 云机 dev 库 `mall`，⛔ 生产与其他环境未执行**。回滚 = 脚本 §4，放开前先确认无人依赖该列。

**什么情况下推翻**：① 业务给出不同名单（名单是代定，不是标准）；② 要做"结论级"判定 ⇒ 本列必须拆成**形状与结论两张面**并引入订单侧特征，⛔ 不许往这六值里加结论词。

指针：+6 条判据与三发变异 `docs/testing.md` §76；读面（`aiSuspicion` 与前端"未判定"口径）`docs/api/ai.md` §12/§17；实现 `comment_analysis.py::SUSPICIONS`。

## D88(续答只交 resume、不交 interrupt；改道封顶 MAX_HOP=2；🔴 顺带抓出「configurable 标量会进 checkpoint metadata」这条前提错误) 2026-10-10 批258 执行 ⇒ ✅ **interrupt 不做与 `MAX_HOP=2` 按用户 2026-10-10「其他的按推荐做」生效**（依据是四条探针读数，逐条在本条正文里；要翻走"什么情况下推翻"那一格）

**决的是什么**：§8 那两格 —— `hop_count` 是死字段（只有初值、生产图单跳），`ChatBody.resume` 从批66 起只进一行日志。归档稿说两件都靠 `interrupt` + `resume` 实现。

**四条探针读数就是全部依据**（本批当场跑的）：① 没装 checkpointer 时 `interrupt()` **不抛错**，但那份挂起**没处续**；② 挂起期间节点不 return ⇒ `pending_topic` 与 `ask_retry` **都不落盘** ⇒ 用它做追问会连带打断"下一句光秃秃的『500 以内』被接住"与 `MAX_ASK_RETRY=5` 那脚刹车；③ 线程没挂起时投 `Command(resume=…)` **不报错**，而是当新一轮从头跑、答复被吞 ⇒ 端点必须**先探再投**；④ `aget_state` 在无 checkpointer 的图上直接 `ValueError` ⇒ 探测前必须先问 saver 在不在，否则一句 resume 会把整轮兜成 `X-AI-Fallback`（用户看"AI 不可用"，实际是我探错东西）。

**交出来的形状**：`resume` 真进图（只在装了 checkpointer 时探 `pending_topic == shopping`，命中就当**结构化槽位值**用，否则忽略 + 一行可账 WARNING）；`interrupt()` **不做**——归档稿要它，但按第 ①② 条的代价直接落在既有 A4 行为上，⚠️ 要翻就得一并接受那两笔回归并重做 `MAX_ASK_RETRY`。`hop_count` 变活：真改道才 +1、饱和在 `MAX_HOP=2`、到顶先把挂着话题收掉；🔴 **不新增 `configurable` 顶层标量键**（续答值搭 `sink` 那趟已被证明不落盘的车）。
原稿那句 `next_agent in agent_path` **没照搬**：`agent_path` 刻意每轮重置（它是"这一轮走了哪条路"的审计读数），拿它跨轮判环会先把审计读数改成别的东西；跨轮刹车由 `hop_count` 承担。

**🔴 那条前提错误（比 resume 本身值钱）**：仓里 `sink`/`scopes` 都建立在「走 `configurable` ⇒ 不进快照」上。本批按哨兵串实测：复合值（`sink` 的 dict、`scopes` 的 tuple）**确实不进**，但**标量值会连同 `source/step/parents` 一起写进 metadata**。⇒ 「configurable 不落盘」只对复合值成立；红线今天没漏，下一个塞顶层字符串的人就会漏。处置：值搭 `sink` + 一条哨兵判据钉它，且**必须带"同一轮 content 确实在 blob 里"的阳性对照**（SQLite 开 WAL，只读主文件会得到"什么都没有"的假阴性——我第一版就是这么"过"的）。

**追记（批260 · 跨仓现读，以前不在任何台账里）**：前端从批66 就在发 `resume`（`mall-agent-web/src/composables/useAiChat.ts:139` 的 `isResume = !!pendingAsk.value`，点候选走同一函数）⇒ 服务端接通后**整条续答通道无需任何前端改动**；此前是"前端认真带字段、后端只打进一行日志"。

**什么情况下推翻**：① 用户要"改道也必须走 resume"的原始语义 ⇒ 接受那两笔回归重做 interrupt；② 出现第三个需要跨轮的路由状态 ⇒ `agent_path` 该拆成"本轮路径/跨轮轨迹"两份，防环才有落点；③ LangGraph 改了 metadata 记录规则 ⇒ 那条哨兵判据会先红，那是**期望的报警**，⛔ 不要改成宽松版。

指针：+10 条判据与六发变异 `docs/testing.md` §77；帧序与落盘边界 `docs/api/ai.md` §7；实现 `agents/cs.py`（`MAX_HOP` 三处）+ `main.py`（先探再投 + `sink["slot_answer"]`）。

## D89(回复建议交成「三跳只回文本、零写库」的口，⛔ 不加 `suggested_reply` 列；两条上限沿用一手读数) 2026-10-10 批259 执行 ⇒ ✅ 三跳文本口与零写库按用户「其他的按推荐做」生效；✅ **文案口径已定稿（2026-10-12 批315）**：用户令「没有运营和运维，按推荐做好」⇒ 禁词表 15 词 + 8~200 字维持（本会话核代码现值：`mall-ai/app/chains/reply_suggestion.py` 的 `MIN/MAX_REPLY_CHARS=8/200` 与 `FORBIDDEN` 恰 15 词）

**决的是什么**：归档稿 `:326/:327` 要那条口 **并把草稿落到 `pms_comment.suggested_reply`**；前者零命中、后者压根没那一列 ⇒ 补列（DDL）还是改成交文本口。

**裁决：文本口，理由是可执行性与需求形状一致，不是省事。** ① 🔴 加列 = DDL，执行权在用户/DBA；上一批那次授权是「为 `ai_suspicion` 这次」，⛔ 不自作主张扩用。而这一格需求本身是"运营看着别扭、想有句话可改"——**落库并不被需要**：草稿的价值在被复制之前，复制之后它属于客服对话，不属于评价行。② 与 A6.2 营销建议同形（`chains/marketing.py:1-4`）：**模型产物不自动变成业务事实**。③ 三跳都只回文本：mall-ai 内部凭据口 → portal 内部口（读原文、⛔ 不写回）→ admin 后台登录态口 ⇒ 内部凭据进不了浏览器产物这条红线不动。

**两条取值照一手读数抄，⛔ 不另拍**：`max_tokens=4000 / 45 s` 沿用 `comment_analysis.py:64-73` 那一次现证（同族 prompt 推理 3626~3807 字，给 2000 时 `content=0` 且 completion 恰好撞满 = 静默回空）；portal 为这一路建**第二枚 RestClient**（`...reply-suggestion.read-timeout-ms:60000`），⛔ 不复用分析那枚 35 s（那会在模型还在等时掐断，症状是"偶尔返回超时"）。代价 = 本类从此两枚客户端、两个读超时键、多一个装配点。

**"不编"做成两条可账读数，不做成提示词里的请求**：数字可核（草稿里每一串数字必须在"商品名+正文"里逐字出现，否则 `invented-number:<那一串>`——订单号/金额/日期/电话全靠数字承载，一条规则挡四类）；禁词黑名单命中即 `forbidden-promise:<那个词>`（给不出"能说什么"的白名单，所以守"不能说什么"）。失败一律 `ok=false` + reason，⛔ 不回一句通用客气话顶上去（与 D87 的"解析不出 ≠ 中性"同一条红线的另一面）。

**判据抓到一条真缺陷**：映射只判 `ok` ⇒ 对面回 `ok=true` 配三个空格时，"起草成功但没有字"被当草稿递出去；现收成 `ok=false + blank-draft`。**口径教训**：原有四条判据全走早退分支、响应映射那一格一条都没覆盖 ⇒ 反证类判据堆得再多，也要先问"正常返回那一格谁在打"。

**待追认的三格**：① 禁词表 15 个词（按"这句会被复制进真实客服对话"的后果范围拍的，比如"补发"能不能承诺是店铺策略）；② `MIN/MAX_REPLY_CHARS = 8 / 200`；③ 前端只给"复制走"、不给"保存草稿"按钮（同第 1 条裁决）。

**什么情况下推翻**：① 业务要"建议也留痕"⇒ 另建建议表（含操作人与复制时间），⛔ 不要往 `pms_comment` 塞列；② 改成异步（排队 + 轮询）⇒ 第二枚 RestClient 与 60 s 可以撤，但"点一下花钱"变成"排队积压"，要重估；③ 禁词表被判过严 ⇒ 按店铺策略配置化，而不是在代码里逐词争论。

指针：三跳契约与失败六档 `docs/api/ai.md` §17；判据与六发变异 `docs/testing.md` §78；过程与前端读数 `logs/2026-10-10-批259-回复建议三跳.md`。

## D90(云机下线：本机 `CommerceMind` 成为唯一运行时与唯一数据点；口径从「以云机库为准」翻面为「以本机库为准」；SSH 隧道退役)

**决的是什么**：那台承载 7 件中间件的云机（2026-09-24 18:5x 由 SSH 隧道接入本机）**下线**；本机新增的 `CommerceMind`（compose project，7 件）承接全部中间件；判据口径翻面；`ssh -fN mallcloud` 与那份八口 `LocalForward` 配置退役。

**依据（全部是读数，不是推断）**：① 云机不可再生资产已全量回搬并留档 `H:\mall-cloud-backup\2026-10-10\`（2.1 MB / 52 文件，含云机自己的历史备份）；② 本机 MySQL 与云机**逐表内容 md5 83/83 全等**、总行数 2,326 相等、表名/视图集合差集为空；Nacos 7 个 dataId 逐字节一致；Mongo 三集合条数相等；MQ 5 队列 + 5 个 `mall.*` exchange；Redis 112 键（现 113，多的一枚是预演时写入）；ES 五索引文档数逐项相等（含 bench 10,000）；MinIO 239 对象；③ 批279 配置对账：地址全同号、口令解 ENC 后与本机启动值同哈希、主钥在本机 ⇒ 配置零改动；④ 批282 **停隧道后本机全链打通**（Nacos 服务发现 count=2、经网关白名单 200 带真数据、受保护 401、**云机时代 token 直接可用**）。

**随之而来的三条纪律**：① **备份**（本机现在是唯一数据点）：`document/sh/local-backup.sh` → `H:\mall-cloud-backup\daily\<日期>\`，保留 14 天；② **重灌必跑 `document/sql/upgrade-ai-readonly-user.sql`**（`mysqldump <库>` 不带用户/授权，漏这步 text2sql 读路径必挂）；③ **内存优先于件数**：七件实占 ≈2.7 GiB、全起后可用物理只剩 ~0.5 GB ⇒ 起 JVM 前先停不用的件（ES 最值钱）。

**什么情况下推翻**：① 将来重新上云 ⇒ 按 `docs/operations/cloud-middleware.md` §15 的反向流程（本机 dump → 云机）并把口径翻回去；② 若长期内存不足 ⇒ 把"按需起子集"作为常态（`AGENTS.md §3.9` 已写明起法）。

**指针**：新运行时形态 `AGENTS.md §3.9`；回搬与对账读数 `docs/operations/cloud-middleware.md` §15（15.1~15.11）；批次日志 `logs/2026-10-10-批276~282-*.md`；归档 `H:\mall-cloud-backup\2026-10-10\`。

## D91(两道起停令合成一条规矩：`restart: "no"` 手动档 + **按任务点最小集、用完停净**；并把"备份能否恢复"从纸面转成现证)

**决的是什么**：① 10-10 23:23:51 用户把 `docker-compose-commerce-mind.yml` 七件全改成 `restart: "no"` ⇒ 中间件**不随 Docker 引擎自恢复**，不要"一开 Docker 就七件全起"；② 10-11 00:0x 用户补令「开发和测试的时候**只能启动必须的** docker 中的中间件和项目服务，不需要的要**及时关闭**」⇒ 起停的责任仍在使用者（agent）手里，但**默认档从"七件全起"换成"点名最小集"**。两条合起来才是完整规矩，任何一边单读都会读歪（我 23:2x 那版就写过头成"agent 不自行 `up -d`、先请用户起"，本轮已纠正并落六处）。

**依据（一手读数）**：compose 现证 `grep -n "restart:"` = 抬头 1 行注释 + **7 处 `restart: "no"`**（文件 mtime 10-10 23:23:51，此刻**由用户持有、未提交** ⇒ ⛔ 别替他 `git add` 那个路径）；`docker inspect cm-mysql` = `RestartPolicy=no`、`Created 15:22:10Z` / `Started 15:32:07Z`（**是用户在面板起的，不是本会话起的** ⇒ 本会话没代停它）。内存侧的理由：七件全起实占 **≈2.7 GiB**、全起后宿主可用物理只剩 **0.54 GB**（`AGENTS.md §3.9`）⇒ 最小集同时是口径和省钱的那一面。

**同一批把"唯一数据点"这句话补上了反向证据**（原 `next_run_hint` ① 的恢复演练，见 `docs/operations/cloud-middleware.md` §16）：灌当天 dump 进一次性库 = **exit 0 / stderr 空 / 3 s / 83 张基表**；**逐表内容 md5 83/83 相等**、总行数 2326 = 2326、两边同为 MySQL 8.0.46；§2 那两枚证据脏值 `98 → -24` / `102 → -8` 两边逐字相同；`ai_readonly` 那步**第一次在真重灌里验**——补跑前登录 `ERROR 1045`、补跑后与现库**六条逐字相等**（三条 GRANT、视图 20 与 10、三条负向 `ERROR 1142`）。⚠️ 能说的到此为止：**"这份备份能恢复出一个与现库逐表等价的库"**已证；**"数据丢不了"未证**（备份与主库同机、`daily/` 只有一天、定时没挂、异机副本没做）。

**随之而来的四条纪律**：① 起停按任务点最小集（纯 `mvn -o test` 一件都不起；IT 要引擎 + MinIO 在位；text2sql 要 mysql 且补跑过 `upgrade-ai-readonly-user.sql`），**用完把自己起的停净**，收口写清"谁起了什么、还剩什么在跑、怎么停"；② 最小集之下**其余宿主口本就不通** ⇒ ⛔ 不许拿"11 口不全通"判成环境坏了（这是新口径下的假故障形状）；③ **用户自己起的容器不代停**，要停先问；④ ⛔ 不改 `restart` 策略（`unless-stopped`/`always` 是被明确否掉的形态）。

**什么情况下推翻**：① 用户明说"整套起"或把 `restart` 改回去 ⇒ 本条①④随之改写；② 内存天花板变了（换机/加条）⇒ §3 那张表和最小集的成本理由要重算；③ 挂了异机第二副本 ⇒ §16 末尾那句"数据丢不了未证"可以升级。

**指针**：起停规矩 `AGENTS.md §0 / §3.9 / §7`、`docs/operations/runbook.md` §4、队列 `middleware_set`；恢复演练逐条读数与三条判据纪律 `docs/operations/cloud-middleware.md` §16；工装 `.qoder-tmp/b286/restore-drill.py`、`.qoder-tmp/b286/ai-readonly-drill.py`（判据 JSON 落同目录）；上一条 **D90**（云机下线与唯一数据点）。

## D92(数据库操作执行权交给本会话：备份先行、四步硬序；可操作范围钉死在 `E:\java-agent\mall-dev` 这一个目录)

**决的是什么**：`AGENTS.md` §2 第一条那条「⛔ 任何 DDL —— 执行权在用户/DBA」**被用户 2026-10-11 03:0x 当面改写**。原话两句，缺一读半边都会读歪：
① 「DDL 由你/DBA 执行这一点**你可以执行数据库的操作**，但是**执行前要进行备份后再操作，操作完后没有问题再删除备份**」；
② 「**只对 `E:\java-agent\mall-dev` 目录操作**」。
⇒ 执行权下放，但下放的是一条**带硬序和范围**的权力，不是「随便动库」。`T-19`（秒杀取消后重买的虚拟列唯一索引）这类纸面包从此不再是「等人执行」，而是批次链里的一批（`plan/09` §5 批 6）。

**四步硬序（每一步都是一道闸，不是流程说明）**：
1. **备份（当场新做，⛔ 不许引用昨天那份）**：跑 `document/sh/local-backup.sh` ⇒ MySQL 全量 + Nacos 7 份 + Mongo `mall-port` + ES mapping，两个落点都写（`H:\mall-cloud-backup\daily\<日期>\` + 第二副本 `F:\commercemind备份`）。判据 = 脚本 **exit 0 且字节下限全过**（批287 现证过三种「文件生成了但是空的」形状 ⇒ 只看有没有文件不算备份过）。
2. **执行**：只许本仓那枚库（本机 `cm-mysql` 的 `mall`），⛔ 跨库、跨实例、动别的目录一律算越界；语句与时刻**先登记**进 `docs/database/schema-changes.md`（表、DDL 原文、执行时刻、回滚件）再发。
3. **验证（两栏都要，缺一不算过）**：结构栏 = `information_schema` 现证索引/列真在；数据栏 = 关键表**逐表内容 md5 与行数**对备份（批286 现证这套比对能判等价，同为 MySQL 8.0.46）+ 受影响判据不回退（门禁 `baseline_gate` / IT `baseline_it_combined`）。
4. **删备份**：只有 1-3 三格全 ✅ 才允许删，且**只删这次 DDL 专用的那枚临时件**；`daily/` 那天那份照旧进 14 天保留，⛔ 不许删当天唯一副本。删了哪个、留了哪个要写进台账。
**失败方向**：任一步不过 ⇒ **立即用第 1 步那份备份回滚**，回滚优先于继续修；回滚后读数与原样对比的结果进日志三分法标 ✅/🟡。

**依据（一手读数）**：`grep -n "^## D" docs/decisions.md` 现数末条 = **D91**（:1547）⇒ 本条取 D92（撞号过一次 `D48`，所以每次重新数）。范围条款 ② 的直接后果：`.ssh/config`、`E:\langfuse`、`E:\Codeharness` 这些**仓外对象从此不在本会话操作清单里**（读可以，写不行；要动先问）。备份工装与恢复能力两处现证在 `docs/operations/cloud-middleware.md` §16/§17，不是本条新立的。

**什么情况下推翻**：① 用户收回这句或改成「又只许 DBA 执行」⇒ §2 第一条恢复原文、链里批 6 退回纸面；② DDL 目标不在本仓那枚库（例：要动 `pms` 之外的库）⇒ 本条不适用，仍归用户；③ 出现「备份件验不过但仍要执行」的时刻 ⇒ 不许自行折中，停下来问。

**指针**：`AGENTS.md` §2 第一条与 §0 第 4 条已就地改写并指向本条；批次链与它的位置 = `plan/09` §5；DBA 纸面件原件 `docs/operations/dba-execution-package-T48-T19.md`（从此是**给我自己执行的稿**）；执行台账格式 = `docs/database/schema-changes.md`。下一条 **D93**（驱动器形态）。

## D93(驱动器形态改判：一批收口即开下一批，⛔ 不再按小时空转；平台边界 = 执行会话没有排程工具，接力链只能自续一棒)

**决的是什么**：用户令「**将全部流程制定为自动化任务，不要每一个小时执行一次，当有一批任务完成后就可以开启下一批任务**」⇒ 现行作业 `0c184a29`（阶段执行器，cron `0 * * * *`）那个「每小时一槽、没活也起会话」的形态作废。改判成：**驱动器 = 有排程能力的那个会话本身**（本项目现在 = 本手工会话），它按 `plan/09` §5 那条链**一批接一批**地推，上一批收口六件套齐了才开下一批；作业本体退成**手动把手**（`enabled=false`、无时间槽，一次 `action=run` = 一批）。

**为什么不能做成「跑完自己排下一棒」**（这不是偷懒，是实测边界，三条独立证据）：
1. 执行会话（cron 拉起的那一棒）**工具集里没有 `qoder_cron` 或任何排程类工具** —— `mcp_list` 关键字 `cron`/`schedule`/`job`/`automation` **各 0 条**，本仓现证累计 **7 次**（09-20、09-22、09-24 04:5x/09:0x/10:0x/12:1x/13:0x），原文记在 `plan/automation-prompt-0c184a29.md` 顶部那两节 dated 同步里。
2. `create_chat_session` 在执行会话里**能调**（09-22 01:41 第一次真调），但**由它会话开出的第二棒再调它被策略拒**：「由其他会话创建的首轮任务必须直接执行，不能继续创建嵌套会话。」⇒ 接力链**只能自续一棒**，不存在无头自循环。
3. 工具契约本身明写「不要指示未来那次运行再给自己排程」；`at` 一次性 + `deleteAfterRun` 只能由**当前这个有排程能力的会话**发出。
⇒ 所以「完成即下一批」在本平台的合法表达只有两种：**(a) 本会话连续推**（首选，也是用户要的形态）；**(b) 会话死了的兜底一棒** = 收口时发一条一次性 `at`（`deleteAfterRun=true`）给 `0c184a29`，它做**下一批**就停，链在第二棒断 ⇒ 兜底不是循环，写台账时要老实这么标。⛔ 不许为了「看起来像自动」把它 enable 回每小时（队列铁律 16 那条「心跳间隔 < 单轮耗时会把同一 prompt 反复注入仍在跑的会话」就是这个形态的代价，09-20 实测 17.9 分钟一轮撞 5 分钟心跳的那次）。

**依据（一手读数）**：`qoder_cron action=list` 现值四条作业**全部 `enabled=false`**（Codeharness `9baf7c9e`/`93e80729`、mall-dev 收口审查 `aabbb1a6`、mall-dev 阶段执行器 `0c184a29`，最后者 `pauseReason=manual` / `nextRunAt=null` / `task_revision=21` / `lastRunAt=1790229600011`）⇒ 本次不是「关掉一个在跑的钟」，而是**把它重新定义成手动把手并改掉名字里那句"每小时一批"**。

**随之而来的三条纪律**：① 链上每批**照旧一批一收口**（§6 六件套 + 时间盒），驱动器换了形态不换验收口径；② 每批收口时 `next_run_hint` 必须写明**下一批的编号与它在哪张表的第几行**，让任何一棒（本会话续跑 / `run` 一棒 / 用户新开会话）都能冷启动接上；③ ⛔ 不许把「作业没被 enable」报成「自动化坏了」——现值就是 disabled，这是设计。

**什么情况下推翻**：① 用户要「无人值守连跑」⇒ 唯一能给的是 (b) 那一棒 + 用户手动再启，或用户自己把手工会话留着当驱动器；② 平台补上「执行会话可排程」⇒ 本条第 1、2 项证据过期，链式自续才可谈；③ 链跑完（`plan/09` §5 十二批全到终态）⇒ 把手保持 disabled，台账写「链尽」。

**指针**：链本身 = `plan/09` §5（十二批，批 293 起）；作业规则文件 `plan/automation-prompt-0c184a29.md`（顶部已加 2026-10-11 03:1x 就地同步节）；队列 `self_stop`/`mode` 两键的现行口径；上一条 **D92**（数据库操作与目录范围授权）。

## D94(A5 支付宝功能面的完工定义改判：功能与业务正常即完工，通道未验不再是欠账；凭据到位那一刻的三处/一条命令/四格已成文) 2026-10-11 03:0x 用户口径 ⇒ 批297（链上第 5 行）落档

**决的是什么**：`plan/09` §5 第 5 行与 `plan/05` 档 B1 那两处的**验收口径**。用户 10-11 03:0x 逐字：
「A5 **只要做好功能和业务正常即可**，通过的标准就是我只要给真凭据就算完工，但是目前我不给凭证，你只要**确保功能正常就算完工**。」
⇒ 本件的完工判据 = **功能与业务正常（用 `local` 桩证明）**，⛔ 不是「通道验通」。
🔴 随之而来的三条纪律：① `alipay.refund.enabled` 继续 `false`，⛔ 不许为了跑通去配凭据、⛔ 凭据进文件/对话/提交信息；
② 一切通道侧读数一律标「**通道未验**」，`docs/api/payment-refund.md` §5 表第一行**不许被这批翻绿**（D42 里 B1 那句「不许拿『进到通道』冒充『退款成功』」继续生效，本条不推翻它，只是把**完工**与**验通**分家）；
③ 凭据到位那一刻的操作单必须**当场能执行** ⇒ 已写成 §6 那张表：三处填、一条零花费自检命令（打一枚不存在的申请号读文案，不动钱）、四格勾。

**编号撞车要认**：本条里的「A5」= 10-11 03:0x 那组 15 项拍板里的 A5（**支付宝功能面**）；
**与 **D81**/D82** 里的「A5『摘要』」（M4 战役的商品评价摘要，已由批169/170/177 交付）不是同一件**。
两处同名不同义，读 `docs/` 时按日期与上下文分辨；链上第 5 行的原文在 `plan/09` §5 表，不在 `plan/04b`。

**本批读码的两条判定（一条待办判为"已交付"、一条判为"真缺"）**：
1. **已交付**：`refund_trade_no` 不存在"成功回调侧才回填"这一步 —— 号在调通道**之前**由条件更新落库
   （`AlipayRefundServiceImpl:93-105` ⇒ `PortalPaymentDao.xml:24-31`，`AND refund_trade_no IS NULL`），
   成功侧只写 `refund_status=1`（`markRefunded :133-145`，主链路与查单兜底两条成功路径共用它），
   失败/未知写 2 且**号不换**（`invokeChannel :152-172`）。IT `RefundChannelLocalIT:172-184` 库里回读钉着两格。
   ⇒ ⛔ 不许"补"成成功分支里再落一次号：换号 = 支付宝按另一笔处理 = 二次出钱。口径落 `docs/api/payment-refund.md` §4.2。
2. **真缺（本批补齐）**：`AlipayRefundChannel.ensureUsable()` 原来只答「开关开了吗」，不答「四格凭据到位了吗」。
   ① 与凭据是两个互相独立的状态 ⇒ 「开关先置 true、密钥还是仓库占位串」这种半配会被读成「通道可用」，
   然后先占掉幂等号 `RF{applyId}-1`、再撞 SDK 签名异常、最后写 `refund_status=2`：库里那一行被一个配置错误占住，
   报出来像代码坏了。新增门序 **①′**（`AlipayRefundChannel:81-85` + 清单 `:97-104` + 占位集 `:57`），
   与同族 `AliyunSmsChannel.ensureUsable`（`:99-102`「凭据留空即拒」）对齐。
   判据 6 条（`AlipayRefundChannelCredentialTest` 5 + `RefundStatusGateTest.enabledSwitchWithoutCredentialsBindsNothing` 1），
   变异三发各有牙（摘守卫 4 红 / 占位集清空 1 红 / 把 `ensureUsable` 挪到落号之后 2 红），门禁 **434 → 440**。

**什么情况下推翻**：用户给出真凭据并把 `alipay.refund.enabled` 置 true ⇒ §6.3 那四格拿到沙箱一手读数后，
`docs/api/payment-refund.md` §5 表第一行才允许翻 ✅（勾的时候带三时刻：源码 mtime、`target/classes` mtime、进程 StartTime + PID，
以及那笔沙箱订单号 —— 只有 ① 自检那一格不构成翻绿资格）。

**指针**：契约 = `docs/api/payment-refund.md` §4 表 ①′、§4.2、§6；台账 = `plan/05` 档 B1 行（本批更正）；
读数 = `docs/testing.md` §102；`plan/09` §5 第 5 行；上一条 **D92/D93**（同日 03:0x 的另两件）。

## D95(A4 积分/成长值入账时点定稿：支付成功即入账已在主干；「退款同笔冲销」未落码 ⇒ 登记为独立缺口) 2026-10-11 15:0x ⇒ 批299（链上第 7 行）落档

**决的是什么**：`plan/09` §5 第 7 行（A4）的「入账时点」口径。推荐口径写的是「支付成功即入账、退款同笔冲销」——
本批**逐半现证**：**前半已在主干、后半一处没有**（⛔ 没为了凑齐推荐口径而顺手实现冲销，见下"第二半"三条待拍）。

**编号撞车要认**：本件的「A4」= 用户 10-11 03:0x 那组 15 项里的 A4（积分/成长值入账时点）；
与 `docs/decisions.md:521` 那个「A4 最终推荐」（AI 战役 L2 精排给 top-k ≤ 10）**同名不同义**。

**第一半（已交付；本条追认 D76 的推荐口径，D76 的 🟡「待追认」状态由本条承接）**
- 入账时点 = **支付成功**：`OmsPortalOrderServiceImpl.paySuccess():390` 先过幂等闸门（`paymentIdempotentGuard.markPaidById`，
  只有把订单从「待付款」改成「已支付」的那次才继续），之后 `:404-405` 调
  `memberService.addIntegrationAndGrowth(orderDetail.getMemberId(), orderDetail.getIntegration(), orderDetail.getGrowth())`；
  实现 `UmsMemberServiceImpl:758`（两列同时加，`promoteMemberLevelIfNeeded` 按成长值顺带补晋升）。
  🔴 **注意口径**：加账**不走** `updateIntegration` —— 那三处调用点（`:212` 下单扣 / `:458` 超时退 / `:514` 取消退）全是扣/退，
  这正是 D76 09-30 读码时写下「没有一处是加」的原因；加账的唯一入口是 `addIntegrationAndGrowth`（两处调用点：本处与评价链 `:832`）。
- 未支付单永远不会经过这一行 ⇒ **不需要**"取消/超时回收赠送分"的新语义（D76 的理由 1 仍成立）。
- 秒杀单不入账：`SeckillOrderWriter:136` 写 `order.setIntegration(0)`（既有设计选择，本件不动）。
- 评价得成长值走同族入口（`:832`，`integration` delta = 0）。

**判据三条 + 时点变异实测（本批一手）**：`OrderCalcAndIdempotencyIT:594-643` ——
① 支付成功 ⇒ 两列按本单可得值增加（逐值比；夹具把 `gift_growth/gift_point` 抬到非 0，否则 +0 是恒真）；
② 连调两次 `paySuccess` ⇒ 只入一次（带阳性对照）；③ **未支付 ⇒ 一分不动**。
变异两发（`.qoder-tmp/b299/mutate.py`，按字节改、还原在 `finally`、起点 == 复原 sha256 `7586589ed1c00596a679a7c013d3fd48a0072b405b8173c01109a9187e8a4956`）：
**M1** 把入账**挪到下单处** ⇒ **①③ 红**（③ 当场红 ⇒ 它咬的正是"入早了"）；**M2** 只从 `paySuccess` **摘掉**调用 ⇒ ①② 红、**③ 绿**
⇒ 两发互为对照，③ 的牙专指时点，⛔ 不是"随便红一条"。

**第二半（未落码，如实登记 + 归属解法）**：退款链路上**没有**任何积分/成长值冲销（全仓 `grep 冲销` 零命中；
`addIntegrationAndGrowth` 仅上面两处调用点）。落点现成：`AlipayRefundServiceImpl.markRefunded():133-145` 是退款成功的**唯一收口**
（主链路 + 查单兜底共用，批176 收的口），且已带"副作用不打断主流程"的范式（券退还那段就是）。
⛔ 本批**没有**顺手实现 —— 三处口径归用户/需单独设计，**不是"以后再说"，是待拍清单**：
1. **负数策略**：会员可能已把积分花掉 ⇒ 冲销会把 `integration` 冲成负数（或不够冲）——允许负数、截零、还是挂欠账？
2. **幂等口径**：一张订单可能有多张退货申请 ⇒ 「按 apply 冲一次」≠「按 order 冲一次」；无 DDL 下只能靠 `refund_status` 的 CAS
   （`updateRefundStatus` 现在是无条件写）或换列（换列 = DDL，按 **D92** 四步硬序）。
3. **退多少**：现行退货流程是整单退还是支持部分退 —— 决定冲 `order.integration/growth` 全额还是按比例。
⇒ **归属解法**：单独成批（判据至少三条：「退款成功冲销一次」「重复回调不冲两次」「冲销失败不阻断退款」）。

**代价照记**：真通道退款下，"钱退了而积分未冲销"的那个窗口今天**没有任何账能看见**（与券那条同族，见 **D82①** 的失败账讨论）。

**取证**：`logs/2026-10-11-批299-A4入账时点判据与变异复证.md`、`docs/testing.md` §104。

### 🔴 D95 第二半已交付（2026-10-11 · 欠账批②，**三处待拍按推荐代定、待认可**）

🔴 **2026-10-12 用户令「③按推荐做」⇒ 三处代定口径追认生效**（批315 落档；读数见 `logs/2026-10-12-批315-拍板九件处置.md`）。

上面那三条待拍**已按推荐落码**（用户令「完成剩余欠账」；口径若与你的判断不同，改的是参数不是结构）：
1. **负数策略 = 允许冲成负数** ⇒ 落成"同一入口的负数调用"（`UmsMemberServiceImpl.reverseIntegrationAndGrowth` → `addIntegrationAndGrowth(id, -i, -g)`）。
   **为什么不允许截零**：会员可先花掉积分再退款 ⇒ 截零会让「赚分 → 花分 → 退款」变成**净赚**（套利）；负数表示欠账，花不了。
2. **幂等口径 = 按退款申请冲一次**，靠**新加的 CAS**（`PortalPaymentDao.markRefundSuccessOnce`：`WHERE id=? AND (refund_status IS NULL OR refund_status <> 1)`）——
   只有"把 `refund_status` 从非 1 改成 1"的那一次返回 1，冲销挂在这个返回值上（与 `markPaidByOrderSn` 同形）。
   ⚠️ **无 DDL 下的残余**：同一张订单若有多张退货申请且各自退成功，就各冲一次（`refund_status` 是**申请级**的状态位，订单级没有幂等位）。
   现行流程是"按订单项算退款额、一张申请一次退款"，该残余今天不可达；要根治得加订单级的"已冲销"位 = DDL，按 **D92** 四步硬序另议。
3. **退多少 = 按 `return_amount / order_pay_amount` 比例冲**（不是无条件全额）：退款额是**按订单项**算的
   （`OmsPortalOrderReturnApplyServiceImpl:87` 的 `refundAmountOf`）⇒ 整单退时比例恰为 1（逐值等于订单原值、⛔ 不走除法），部分退按比例（`HALF_UP`，缺任一格 ⇒ 冲 0）。

🔴 **2026-10-13 批345 注记（入账改原子口，时点口径不变）**：`addIntegrationAndGrowth` 从"读现值 → Java 相加 → 覆盖写"改为 `UmsMemberDao` 的 **`SET integration = IFNULL(integration,0)+?` 原子自增**（`reverseIntegrationAndGrowth` 传负增量走同一口）——同会员两笔入账（两个订单并发支付 / 支付与评价两链）不再互相覆盖（blind write 丢失更新）。本条定的是**时点与金额口径**，一个字没动；改动只把算术搬进 SQL 由行锁串行化。真库现证：`PaymentCallbackIT` 新格（积分 100→110 / 成长 200→230）；接线方向钉在 `MemberIntegrationAtomicAddTest`（入账只许走 dao、不许读-改-写）。

**落点**：`AlipayRefundServiceImpl.markRefunded`（CAS + 冲销，**失败只 warn、不阻断退款**，与券退还那条同口径）+
`reverseIntegrationAndGrowth` / `proportionalPoints` 两个私有方法；`RefundContext` 加 `memberId/orderIntegration/orderGrowth` 三格
（都从 `oms_order` 取，⛔ 不现读 `ums_member` —— 那是"现在有多少"，不是"本单当初挣了多少"）。
**判据**：`RefundIntegrationReversalTest` **6 条**（整单逐值 / 部分按比例 / CAS 抢输不冲 / 冲销失败不阻断 / 会员读不到跳过 / 0 分照调不特判）+
`RefundChannelLocalIT` 新增**真库**一格（退款后会员 `integration/growth` 按 -99/-49 变动，**前后差值**断言）。
**变异三发全有牙**（摘 CAS 门 / 让冲销失败穿透 / 部分退也按全额冲），复原 sha256 逐字相等。
**读数**：门禁 **443 → 449**；IT 合跑照引 279（**单跑** `RefundChannelLocalIT` **10/10**，含新格）。取证 `logs/2026-10-11-欠账批2-*.md`、`docs/testing.md` §108。

## D96(网关层 Sentinel 只能到路由粒度：路径级 `**/seckill/**` 在网关拦不了，归 portal MVC 层；网关侧规则源已接 Nacos) 2026-10-11 批305 落档
**背景**：批305（用户令「只做①：Sentinel 网关层 + Nacos 持久化」）接线时按用户口径先实现了**路径级** `GatewayFlowRule`（API 分组 `seckill_api -> /seckill/**` + `resourceMode=CUSTOM_API_NAME`），**实测不生效**。
**现证（逐层读数，非推断）**：API 分组已注册、`GatewayApiMatcherManager.getApiMatcherMap()` 里也确实有 `seckill_api`、`GatewayRuleManager.getRules()` 里也有那条规则 —— 三者全在，请求仍不拦；网关指标里的资源名始终是 routeId `mall-portal`。真因：SCG 过滤器 `SentinelGatewayFilter:1.8.9` 的资源名取自 `GATEWAY_ROUTE_ATTR.get().getId()`（字节码现证），**是 routeId 不是请求路径** ⇒ API 分组模式在该过滤器里没有落点。
**决定**：分层分工写死 —— **网关拦路由粒度**（`resource=routeId`，如 `mall-portal`），**portal MVC 层拦路径粒度**（如 `/seckill/sessions`）。网关规则源接 **Nacos**（`spring.cloud.sentinel.datasource.flow.nacos.*`，dataId `mall-gateway-flow-rules.json`，D22 第 7 组已授权）⇒ 收口 **D17 的网关侧半幅**。
**为什么不用自定义 GlobalFilter 去凑路径粒度**：那要自己 `SphU.entry(path)` + 自管 API 分组，属于在标准适配器之外另造一套；而路径粒度本就有 portal MVC 层在守（既有），两层分工已覆盖「粗口径省下游 + 细口径兜底」，不为此加复杂度。
**何时推翻**：① 若某条路由下**多条**路径要各自不同阈值，那得给网关写路径级自定义过滤器（届时本决策改写为「需自定义过滤器」）；② ~~portal MVC 层的规则源也接 Nacos 时，D17 才算**双侧**收口（本批只收了网关侧）~~ ⇒ ✅ **2026-10-11 批306 已完成**：portal MVC 层接 Nacos（dataId `mall-portal-flow-rules.json`，`rule-type: flow`），**D17 双侧收口**（取证 `logs/2026-10-11-批306-portalMVC规则源接Nacos.md`、`docs/backend/observability.md` §3.5）。
**判据（批305 实测）**：秒杀口 8 并发 → `429×7 + 503×1`（真 HTTP 429）；负向对照 `/mall-search/**` 全 503；重启后规则仍在（`getRules().size()==1`）。取证 `logs/2026-10-11-批305-网关Sentinel限流与Nacos规则持久化.md`、`docs/backend/observability.md` §3.4。


## D97(2026-10-12 用户拍板九件处置：无运营侧定稿 / 补扫开关与失败账均已在 / pool=30 维持 20 / RL1 本地完工口径 / 网关侧新缺陷 G1) 2026-10-12 批315 落档

**决的是什么**：用户对「待拍板九件」的逐条批示 + 三条长期口径。原话（2026-10-12）：
「①的1，2点，没有什么运营和运维，按推荐做好，3点等下加入任务列表，4点既然做了就打开，你可以建表我说了多少次了，你可以安全的操作数据库，②里的按推荐做，没有另一台机，只要能起作用就算完工，③按推荐做」。

**逐条处置（批315 全数一手核对后落；核对中更正了三处过期台账行）**：
1. **D87/D89 业务复核格关闭**（无运营/运维侧 ⇒ 本会话按推荐定稿）：六值名单与禁词表 15 词 + 8~200 字，**代码现值逐字一致**（`comment_analysis.py:36` / `reply_suggestion.py`）。
2. **D80「退款退券」= 已交付，不是待办**：批176（`fcec4ee`）已落码、判据已反写（`successfulRefundReturnsTheUsedCouponExactlyByOrderId`）；D80 行头注过期（停在"语义未改"）已更正；用户「等下加入任务列表」按核实结果回报：**无待办可加**。
3. **评价补扫开关早已在开**：2026-10-05 用户裁「补扫开」后翻 true（D82①，yml 与 `@Value` 两处）；本次核 Nacos `mall-portal-dev.yaml` **无覆盖** ⇒ 生效值 = true。
4. **失败账表早已建好**：`pms_comment_ai_fail_log` 由批199（2026-10-06）执行于云机 dev，随 10-10 回搬进本机库；批315 现证 **11 列 + 4 行真实失败账**（`attempts` 已至 5 ⇒ `bumpPending` 在跑）。**本批零 DDL** ⇒ 不触发 D92；⛔ 加强项（虚拟列唯一索引）仍属"要拍"未做。
5. **pool=30 维持 20**（②"按推荐做" = 先补测、按跑前定的阈值自决）：N=30 生产口径中位 **2658 ms** = N=20（同日 1539 ms）的 **1.727 倍** > 1.5× 落码线 ⇒ 不落码；读数进 `量化效果/2026-10-12-RAG链与错误契约.md` §8。
6. **RL1 本地完工口径**（用户令「没有另一台机，只要能起作用就算完工」）：portal 三条**已现证咬合**（1206 rps ⇒ 1466×429 + block 日志行 + 轻流量不误伤）；网关那条被 **G1** 挡住 ⇒ `plan/08` 卡·RL1 注记（portal ✅ / 网关→G1）。⛔ 仍不把 dev 读数外推成生产值。
7. **D95/D81 追认生效**（③"按推荐做"）。
8. 🔴 **新发现缺陷 = `plan/08` 卡·G1**：网关路由级 Sentinel 条目自 10-11 20:51 起**静默不再创建** ⇒ gw-flow 规则（含 600）不生效（批305 曾生效；证据链与 3 分钟复现在卡里）＋ observability §3.4 警示。

**三条长期口径（自本决策起生效）**：① **本仓没有"运营/运维"对接方** —— 业务文案类格子由本会话按推荐定稿（D87/D89 是首例）；② **本机 `mall` 库的建表/DDL 有常备授权**（D92 四步硬序是**流程**不是请示）—— 原话「你可以建表我说了多少次了，你可以安全的操作数据库」；③ **限流/容量类无专环境时以"能起作用"为完工线**，⛔ 但不外推生产值。

**什么情况下推翻**：① 用户另设运营/运维复核方 ⇒ 第①条作废；② D92 被收回 ⇒ 第②条作废；③ RL1 有专环境 ⇒ 按原卡走生产校准。


## D98(卡·G1 结案：网关路由级限流恢复 + 启动自检行；坏态不复现、根因未归因) 2026-10-12 批316 落档

**决的是什么**：批315 发现的静默缺陷（网关路由级 Sentinel 条目自 10-11 20:51 起不再创建 ⇒ gw-flow 规则不拦）的处理收口。
**处置**：① 验收三判据 + 轻流量不误伤全部现证（读数表在 `docs/testing.md` §124；429 正负对照 = count=1 vs resource 改名，四条读数见 `logs/2026-10-12-批316-G1修复.md`）；② 新增启动自检行 `mall-gateway` 的 `config/SentinelScgStartupCheck.java`（规则 N 条 INFO / 0 条 WARN，`[sentinel-scg]` 可 grep）—— G1 的真正伤害是**静默**（无异常/无条目/无日志）；③ Nacos 的 `mall-gateway-flow-rules.json` 实验值已还原 **600**（读回一致）。
**⚠️ 根因未归因（如实记）**：坏态在重建 + Nacos 重启后三连冷启动全健康、**不复现**；已排除 yml/依赖/内容/共享构建面/字节码空规则短路；剩两个无直接证据的环境候选（重建前 target/classes 态 / Nacos 重启前实例态）。残留 = 若复发，启动日志会明文报 `0 条`（不再静默）。
**什么情况下推翻**：坏态复现且自检行抓到 ⇒ 以那一枪的进程内 dump 为准重新归因。


## D99(RL3 第一层落地：来源轴 = `limitApp=other` + `RequestOriginParser(getRemoteAddr)`；卡面 `grade=2/paramItem` 形状被前置字节码实测更正) 2026-10-12 批317 落档

**决的是什么**：`plan/08` 卡·RL3 第一层的实现形状——卡面写「改 `grade=2`（热点参数）+ `paramItem`」，**前置现证推翻了它**。
**前置（字节码，⛔ 非文档）**：本仓实际解析 = SCA **2025.0.0.0** + `sentinel-spring-webmvc-v6x-adapter:1.8.9`；该适配器 entry = `SphU.entry(String,int,EntryType)`（**无参数数组**）⇒ 热点参数在 MVC 层无从取参；`parseOrigin` 产物进 `ContextUtil.enter(ctx, origin)`，`FlowRuleChecker` 的 `other` 分支取 `context.getOriginNode()`（每来源一桶）、`default` 取 clusterNode（全局桶）⇒ **正确的轴 = 流控 `limitApp`**。
**判定**：① 新增 `AdminRequestOriginParser`（来源 = `getRemoteAddr()`；🔴 **不读 XFF**，D27 钉进判据）⇒ SCA 的 `SentinelWebAutoConfiguration` 从容器注入 `Optional<RequestOriginParser>`（缺省无实现 ⇒ origin 恒空、来源轴失效）；② 规则 `limitApp: default → other`（count 20 不变 = 每来源 20/s）；③ 两发变异（规则回 default / 解析器固定值）都退化成「另一个来源也被挡」；读数 `docs/testing.md` §125、卡·RL3 注记、门禁 449→451。
**边界（写死）**：证的是**已配置来源之间**的隔离（来源 = TCP 对端地址），⛔ 不是任意 IP 动态分桶；经网关时 origin = 网关地址；按客户端分桶 + 可信代理 = 第二层（Redis 多维，触发 D85 复议、归用户拍）。多源攻击者 = N×20/s 上限，第二层治它。
**什么情况下推翻**：① 定义出可信代理策略（届时 origin 可改由 XFF/真实客户端 IP 推导 —— 那是第二层的事）；② 适配器升级到 entry 带参的版本且热点参数被选为机制。


## D100(colloquial「生产差 9%」定位 = 评测池污染；对照口径建议：池限制到标注 id 空间) 2026-10-12 批318 落档

**决的是什么**：RAG4~RAG5 一路登记并两次证伪的「colloquial −9%」嫌疑链（category_name → 文档集 → 嵌入/索引设置），本批用**受控实验**收口。
**受控实验（4 臂同会话连跑、同一管线 k=10、零生产码改动）**：往 bench 池里**只加 20 条真商品**（id 26-45、无标注）—— full 池下 colloquial **−9.02%**（历史 −9.08% 复现到 0.06pp；绝对值 0.6102 vs 0.6098）；live 池下 **−4.87%**；其他切片最大偏离 ≤0.13%（attr/paraphrase）。
**判定**：**差距 = 评测池污染**（自然语言查询与人工文案的真商品匹配强 ⇒ 无标注文档占掉 top-10 席位）——⛔ **不是**生产检索更差（真实流量里它们是合法结果）；RAG5 的反驳（改 category_name 不动分）在此得到解释。
**排除表（一手读数）**：嵌入文本公式 / 模型与端点 / 两索引 mapping（逐字段）/ pms 列宽 / 字段名链 / 评测参数 —— 全部逐字一致。
**残留（登记）**：历史生产枪绝对值 0.6883 比同构池重建 0.7322 低 0.044（−6.0%）——已回滚索引复不上；要一锤须重灌（含共享库副作用，归下批）。
**建议（评测器侧，另批）**：prod-vs-bench 对照前把候选池限制到**标注 id 空间**（如 id≥900000 过滤）——否则对照系统性带上占席效应。
**什么情况下推翻**：重灌复跑显示同构池重合、或某个新变量补上那 0.044 ⇒ 以那一枪为准更新本结论。

🔴 **2026-10-12 批321 注记（「池限制到标注 id 空间」已落码；用不用它已定）**：评测器侧落 `filter_overrides` 接缝 + CLI `--pool-min-id`（缺省 0=关 ⇒ 请求体与生产逐字同形；`app/main.py` 不传它——判据源码级钉死；pytest 850→856）。**何时用**：prod-vs-bench 对照（含四臂实验复跑）带上 `--pool-min-id 900000`；要"生产全池"口径时留 0。**复跑读数**（九档，`docs/testing.md` §127）：过滤把 +20real 的 colloquial 差 **−9.27% / −4.87%** 收成 **0.000%**（prodlike 对精确）/ **−0.205%**（plusreal 对；拆解 = 重建漂移 −0.282% + 20 条边际 **+0.077%** ⇒ 消去）；不带过滤四档里三档与批318 档案逐位复现。⚠️ 顺带现证：**交叉索引绝对读数自带 ±0.3%（colloquial 级）重建漂移**（`ai_bench_refresh_only` 对照：同组成、同查询、只是被重建）。

🔴 **2026-10-12 批322 更新（本条的推翻条件已触发 · 残留定案）**：重灌复跑（D92 全步，`docs/testing.md` §128）显示 ——
① **文档面逐位相同**：同 id 余弦 **58/58 = 1.000000000**、maxAbsDiff **0.0**（`_source` 逐字段 0 不一致；单条 vs 批量嵌入亦 0.0 ⇒ 关批268 🟡）⇒ 残留**不是**文档/向量/嵌入路径；
② **其因 = 对照组索引的 mapping 混淆**：`ai_bench_live_only`（收尾轮 `_reindex` 直建）为 ES **动态推断** mapping（standard 分词、vec 无 `int8_hnsw` 量化、price=float；sha `7639a147…` vs bench/生产 `acc7394b…`），批318 的 `prod_like` 由 `_reindex` 继承之（0.7322）；
③ **同 mapping 对照臂**（`ai_bench_prod_like_pm` = live_only 以生产 mapping 重建 + 20 真商品）读数 vs 真索引 = **−0.19% / +0.14%**（f0）、**−0.20% / +0.01%**（f900000）⇒ **0.044 归零**（在 ±0.3% 重建漂移带内）；
④ 🔴 **池过滤在真索引上直接得证**：真索引带 `--pool-min-id 900000` ⇒ colloquial **0.670794** vs bench **0.670696**（+0.015%）、overall 0.6985 vs 0.6970 ——「同尺 + 同池口径」下 prod≡bench。
**本条结论（20 条无标注真商品 = 池污染）不变且三面加强**（bench 臂 −9.02% / 历史 −9.08% / 真索引过滤复得 **+10.0%**）；被更正的是「同构池重建 0.7322 可比」这个对照选择 —— 它量在 ad-hoc mapping 尺上。⚠️ live_only/prod_like 家族读数（0.7395/0.7322/0.6655/0.6332）与 bench/prod 家族（0.6970/0.6883/0.6707/0.6708）**不可横向直接比**（跨 mapping）；两家族**内部**比较照旧有效（批318 关键对照全部是家族内）。

🔴 **2026-10-12 批323 注记（「重试封顶」已落地 · 本条①段那笔待办结清）**：本条第①段登记的「重试封顶（要么建账记次数，要么另设时间/次数闸）——列入待办」**已实现**：配置键 `mall.ai.comment-sweep.max-attempts`（缺省 **5** = 现账已见最高 attempts；Nacos 可覆盖）+ 候选 SQL 追加 `<if> NOT EXISTS(PENDING attempts >= K)`；**未迁移库 fail-open**（探表守卫，表不在 ⇒ 不封顶、SQL 退回批166 形状）。同时失败账表加**唯一兜底**（虚拟列 `pending_key` + `uk_pending_comment`，D92 四步已执行于本机 dev；撞键 ⇒ 服务侧降级回 `bumpPending`）。⇒ 「确定性失败被每轮重试」那条残余**就此有闸**（可复议：K=5 是现账读数的推荐值，⛔ 不是业务拍板；`<=0` 一键退化成批166 行为）。判据/读数：`docs/testing.md` §129、`docs/api/ai.md` §10.3「批323 更新」块。
## D101(RL3 第二层：「甲 · 可信代理」被实测否决 —— SCG 4.3.4 不会洗掉客户端 XFF ⇒ admin 不采信末跳；「乙 · Redis 多维」设计过线待落) 2026-10-12 批325 落档

**决的是什么**：卡·RL3 第二层的原设计 = 网关配 trusted-proxies + admin 解析器改回取 XFF 末跳（执行 D27 的推翻条件）。**按卡面纪律「先实测语义再写解析器」，四条语义全部现证 ⇒ 原设计的把关前提被推翻。**

**实测（本机 dev：网关 :8201 + admin :8080 + cm-nacos/cm-mysql/cm-redis；探针绑源 127.0.0.2/.3 + admin 侧 DEBUG 留痕 `login-origin peer=… xff=… ⇒ …`）**：

| 网关配置 | 输入（客户端源 → 头） | admin 收到的 XFF | 结论 |
|---|---|---|---|
| **未配** trusted-proxies | .2 无头 / .2+伪造 8.8.8.8 | `null` / `8.8.8.8` | 零改写，伪造**原样透传**（D27 当年读数复现） |
| `127.0.0.1` | .2/.3（不匹配）带伪造 | `8.8.8.8` | 对端不匹配 ⇒ 零改写 |
| `127[.]0[.]0[.][23]`（匹配 .2/.3） | .2 **无**头 | **`127.0.0.2`（真实对端）** | 只在"客户端没带"时**填入**真跳 |
| 同上 | .2/.3 **带**头（单值 / 多跳 `1.1.1.1, 2.2.2.2`） | **原样透传** | 🔴 **带了一概不追加、也不洗** |

**字节码两条更正（⛔ 不照文档/卡面抄）**：① 真键 = **`spring.cloud.gateway.server.webflux.trusted-proxies`**（`TrustedProxies.PROPERTY` 常量；卡面写的扁平键是 3.x 旧位，本仓 SCG = spring-cloud-gateway-server **4.3.4**）；② 值语义 = **正则**（`TrustedProxies.from` → `Pattern.matches` 整串），不是逗号白名单；③ 守卫在 `XForwardedHeadersFilter.filter`：对端不匹配 ⇒ 直接返回原头（trace 一行 "Remote address not trusted"）。

**fail-closed 的判据（洞的现场复现）**：把 admin `mall.security.trusted-proxies=192.168.100.1`（网关在 Nacos 注册的局域网地址 = admin 侧真实对端）后，**经网关**带伪造 XFF `8.8.8.8` ⇒ 日志 `peer=192.168.100.1 xff=8.8.8.8 ⇒ 8.8.8.8` —— 伪造值**成了限流桶键**（每请求换值 ⇒ 无限桶）⇒ 在网关不洗头的前提下采信末跳，**比不做更坏**。

**裁决**：
1. **甲按现证否决采信路**。解析器的可信路径机制**已落码并判过**（`AdminRequestOriginParser`：可信集精确匹配 + **全量 XFF 头行取末跳**（servlet `getHeader` 只回第一行——实测 C2 据此抓出）+ IP 字面量守卫；判据 2→9 条、含负面钉子），但 **`mall.security.trusted-proxies` 默认留空** ⇒ admin 行为与批317 **逐字相同**。**网关键不落**（它给不了要的保证）。
2. **两条启用路径（明面交回用户拍）**：a) 真 LB/可信代理**代填/洗掉** XFF —— 网关 `trusted-proxies`=LB 地址、admin 可信集=LB 地址（本版 SCG 的语义就是为这种拓扑设计的）；b) 网关自建 **sanitizing filter**（客户端头一律丢弃、只写真实对端）—— 新代码、单独成卡。
3. **D27 注记**：其推翻条件「网关配好 `trusted-proxies` 并实测确认它**追加真实跳**」—— **实测不成立**（只在无头时填、有头不追加不洗）⇒ D27 口径**维持**，热搜防刷继续 `getRemoteAddr()`。

**乙 · Redis 多维奇（设计过线；落地排下一批）**：
- **维与形状**：`IP` / `账号` / `IP+账号` 三键，TTL 固定窗（60 s）；Lua `INCR`+`EXPIRE` 单脚本原子；账号键先归一（小写、截 64）防基数失控；键前缀 `mall:admin:rl:login:`。
- **隔离设计**：计数器落**独立 logical DB（5）**（Sa-Token 会话在 DB 0）；⛔ 禁 FLUSH（含 FLUSHDB/FLUSHALL）写入运维纪律；Redis 不可达 ⇒ **fail-open**（放行并 WARN）= 退化成第一层 Sentinel 的每对端 20/s。
- **爆炸半径表**：见下。

| 对象 | 动作后 | 回滚性 | 谁受影响 |
|---|---|---|---|
| 计数键（DB 5） | 窗口滑过自然过期；或误删 | **完全**（只需重新计数 ≤60 s） | 仅登录限流；Redis 停/键丢 ⇒ fail-open 声明在案 |
| Sa-Token 会话（DB 0） | ——不触碰—— | —— | `FLUSHDB 5` 不影响会话；`FLUSHALL` 双杀（同实例残余风险 ⇒ 由 fail-open + 双隔离兜底，运维纪律禁 FLUSH） |
| mall-admin 进程 | 新过滤器 `preHandle` 一进一出 | 删过滤器即回第一层 | 登录口延迟 +1 次 Redis 往返（本机 ≈0.2 ms 量级，落码后取实测） |

- **D85 复议点**：D85 当年拒 Redis 的理由 =「会话态与限流**同库** ⇒ 一次误 FLUSH 双杀」；计数器是**可重数状态**且 fail-open 声明在案 ⇒ **隔离到 DB 5 后该否决不再适用**（会话 DB 0 不动）。

**✅ 2026-10-12 批326 落地读数（乙半落码；本节设计照旧为上）**：
- **落码**：`mall-admin/component/AdminLoginRateLimiter`（Lua 单脚本三键 INCR+EXPIRE；**独立 logical DB 5** 自建连接、⛔ 不进容器 —— 做成第二枚 ConnectionFactory bean 会让 Boot 自配退让、动到别的 Redis 使用者；键前缀 `mall:admin:rl:login:`）+ `UmsAdminController.login` 前置闸（命中 ⇒ **真 HTTP 429 + code:42901**，维度名只进日志不进响应体）+ `application.yml` 键族（`timeout-ms:250` / `window-seconds:60` / `acct:10` / `ip:40` / `ip+acct:5`；单维 ≤0 = 关该维）。
- **判据**：单测 **7**（边界 ==cap 放行 / cap+1 挡、三维修归因、fail-open 抛与形状、cap≤0 关维、键形/归一/截断）+ 真 Redis IT **3**（30 发并发 ⇒ **恰好放行 5**（=最小维上限；先读后写会超放）、dead-port fail-open **且带 <3 s 时延断言**、TTL 真被 EXPIRE 挂上）⇒ 门禁 **461 → 468**。
- **真栈活体（本机 admin + cm-redis）**：同账号连打 8 发 ⇒ 1~5 放行进鉴权、**6~8 = HTTP 429 + `{"code":42901}`**；换账号不被挡（阳性对照）；**DB5 现读三键 + TTL 53s、DB0 零命中（隔离现证）**。
- 🔴 **活体抓出一个真缺陷并已修**：Redis 停服后请求**挂到 60 s**（Lettuce 默认命令超时；fail-open 名义在、体感是"登录口死了"）⇒ 本组件连接显式钉 **命令/建连 250 ms** ⇒ 复测 **183 ms / 8 ms 快速放行 + WARN 落日志**；IT 加了时延回归断言。⚠️ 另两处现场记录：① 双构造子又踩一次「Spring 退回找无参构造」（批260 同族）⇒ 生产构造子显式 `@Autowired`；② admin **启动期**本就 fail-loud 依赖 Redis ⇒ 活体流程是"带 redis 起 → 再停 redis"。
- **变异**：M1（边界 `>`→`>=`）红 1；M2（摘 fail-open 外抛）红 1；**终态 sha256 `727134fbcd8f29ff` 复原逐字相等**。
- 收口：本节设计与此前四项（隔离/原子/fail-open/爆炸半径）**全部按现证落地**；`baseline_it_combined` 下枪真数应 **+3**（新 IT 3 条已单类现证 3/3；合跑照引 280 + 差账）。

**✅ 2026-10-12 批329 落地读数（启用路径 b 已执行 · 用户令「按推荐帮我完工，我给你权限去做」）**：
- **落码**：`mall-gateway` 新增 `ForwardedHeadersSanitizer`（WebFilter）：**丢弃客户端自带的 `X-Forwarded-For`、改写为本跳对端地址（单一值）**；order=1（字节码现读内置 XFFHF 缺省 order=0 ⇒ 本改写在它之后 = 最终值）；取不到对端 ⇒ 删头。只动 XFF（⛔ 不碰 Proto/Host；门前加真 LB 的拓扑要改 append 语义——边界已写进类注释）。
- **下游接线**：`mall-admin.security.trusted-proxies` 的本机 dev 值（`192.168.100.1` = 网关经 Nacos 连入时 admin 侧对端，批325/329 两度现证）**只活在 Nacos `mall-admin-dev.yaml`**（发布 1919→2224 B、落盘字节核对）；仓库内缺省恒为空（安全可移植，env 可覆盖）。
- **活体判据（全过）**：① 经网关两源（.2/.3 绑源）⇒ admin 解析器现读 `peer=192.168.100.1 xff=127.0.0.2 / 127.0.0.3 ⇒ origin=各自真值`（32 行 / 6 行）；② 经网关带伪造 `8.8.8.8` ⇒ **`xff=8.8.8.8` 且经网关的行 = 0 条**（全部被洗回真值）；③ 直连 .2 带伪造 ⇒ `origin=127.0.0.2`（对端不可信 ⇒ 忽略 XFF，负面钉死）；④ **分桶行为**：A 臂（.2 经网关）30 并发 0.08s ⇒ **21×200 + 9×429**、同窗 B 臂（.3 经网关）**5×200** —— 「一个攻击者打满只挡他自己」**经网关复现**（批325 时该能力为 0；本句即 ②-6 卡判据①的达成读数）。
- **变异**：M1 净化器变 no-op ⇒ 单测红 4；M2 `set` 改 `add` ⇒ 红 2；复原 sha256 `98e6ee63d5e3200c` 逐字相等。
- 门禁 **468 → 474**（+6 = 新 `ForwardedHeadersSanitizerTest`；BUILD SUCCESS / 30.042 s；逐模块 `32+0+149+37+240+0+16` 求和自证）。
- ⚠️ **未跟着翻的**：`mall-search` 热搜去重仍 `getRemoteAddr()`（D27 口径维持）—— 它现在**技术上可翻**（同一净化器已保证末跳=真值），但其解析器没有"对端∈可信集"判据，属独立件，⛔ 本批不顺手做（登记可选后续）。

**✅ 2026-10-13 批332 落地读数（那条「未跟着翻的」已翻 ⇒ 启用路径 b 的消费侧从 1 个服务变 2 个）**：
- **上面那条 ⚠️ 已过期**：`mall-search` 新增 `config/SearchClientIpResolver`，口径与 admin 的 `AdminRequestOriginParser` **逐条同形**（对端 ∈ `mall.security.trusted-proxies` 才取 XFF **末跳**；不可信/无头/非 IP 字面量 ⇒ 退回对端；缺省空集 ⇒ 恒取对端 = 与翻面前逐字相同）。`EsProductController` 的私有 `resolveClientIp()` 删除、调用点改为委托（`:72`）。
- **接线**：仓库 `mall-search/application.yml:86` 缺省恒空；dev 真值 `192.168.100.1`（**本批活体量出来的**：A 臂桶键 = `dedup:192.168.100.1:<词>`）只发进 Nacos `mall-search-dev.yaml`（577→743 B、读回同尺寸、原有两行 `ENC(...)` 逐字保留），⛔ 不进仓库。`refreshEnabled=false` ⇒ 发布后重启 search JVM 才生效。
- **活体判据（全过）**：A 臂（可信集空 = 翻面前对照）两源经网关各搜一词 ⇒ **共用一枚** `quota:192.168.100.1`，留痕 `peer=192.168.100.1 xff=127.0.0.2 ⇒ 192.168.100.1`；B 臂（可信集=网关地址）同形状 ⇒ `dedup:127.0.0.2:*` 两枚 + `dedup:127.0.0.3:*` 一枚 + **两枚按源 quota**，留痕 `⇒ 127.0.0.2 / 127.0.0.3`；负面·直连 `.2` 带伪造 `8.8.8.8` ⇒ `⇒ 127.0.0.2`、**伪造值进桶键命中 0**；负面·经网关带伪造 ⇒ 净化器先洗掉（到本服务的 `xff` 已是真值）。
- **变异**：M1 摘「对端 ∈ 可信集」⇒ 单测红 **2**（正是两条负面判据）；M2 末跳改首跳 ⇒ 红 **3**；两次复原 sha256 `096c819851a86465…ebe1a86` 逐字相等。
- 门禁 **474 → 485**（+11 = 新 `SearchClientIpResolverTest`；BUILD SUCCESS / 52.318 s；逐模块 `32+0+149+48+240+0+16` 求和自证）。
- 🔴 **两处刻意不共享代码**：`looksLikeIpLiteral` 与末跳解析在 admin / search 各有一份同形实现 ⇒ 提到 `mall-common` 会牵动全部下游工件（§5 的 install 纪律）却只省十几行，故**不提取**；改口径要两处同改（已写进类注释）。
- ⛔ ~~**仍未翻的（另一格，非本件）**：日志面旋钮 `mall.log.trust-forwarded-for` 三个服务都还是 `false`（`WebLogAspect:61` 取的是 XFF **第一跳**，与本件的末跳口径不同 ⇒ 打开前要单独裁）。~~ ⇒ 🔴 **批334 已翻**（见下）。

**✅ 2026-10-13 批334 落地读数（用户令「做完①② 这两个项目就算彻底完工」⇒ ① 的两格 = 限流旋钮 + 日志面旋钮，同批翻）**：
- **①a 登录限流 ip 维翻面**：`UmsAdminController` 现传 `AdminRequestOriginParser.clientIp(request)`（**对端 ∈ `mall.security.trusted-proxies` 才取 XFF 末跳**），⛔ 不再传 `request.getRemoteAddr()`。**这不是"改值"而是修洞**：经网关时对端恒为网关地址 ⇒ 三维里的 ip 维（40/min）退化成**全体用户共享的全局上限**（一个人打满 = 全场登录被挡）；其前置（网关会洗 XFF）已由批329 兑现 ⇒ 与热搜去重（批332）**同一类翻面**。给解析器加了**不带留痕**的 `clientIp(request)`、`parseOrigin` 委托它（避免每请求两条 DEBUG）；两者**必须同口径**，否则会出现"挡的是 A、日志记的是 B"。
- **①b 日志面翻面**：`mall-common` 的 `WebLogAspect.resolveClientIp` 旧形是「开关一开就取**第一跳**」—— 伪造 `8.8.8.8, 9.9.9.9` 就记成 8.8.8.8（**旧测试正钉着这个不安全形态**，本批改掉）。现改为与另两轴同形：枚举**全部** XFF 头行、取**末跳**、仅当对端 ∈ 可信集且末跳是 IP 字面量。三服务 `mall.log.trust-forwarded-for` **false → true**（缺省空可信集 ⇒ 与 false 逐字相同 ⇒ 仓库缺省写 true 安全）；`mall-portal` 补 `mall.security.trusted-proxies` 键。
- **①c 限流四值显式化**：四值（window 60 / acct 10 / ip 40 / ip+acct 5）此前**只存在于代码缺省**（运维在配置中心看不见）⇒ 显式落进 Nacos `mall-admin-dev.yaml`（2224→2903 B）。🔴 **本组件在构造期读这四个值（无 `@RefreshScope`）⇒ 改完必须重启 mall-admin**。**数值本身未改**（无流量证据支持移动它们）—— 本批改的是它们**作用的维度**。
- **判据**：单测 `WebLogClientIpTest` **13** 条（新增）+ `WebLogSanitizerTest` 那条旧断言改形；**变异三发**各有牙且互不相交 —— M1 摘「对端 ∈ 可信集」⇒ 红 **3**（两条负面 + 旧测试那条）、M2 末跳改首跳（单行）⇒ 红 **2**、M3「枚举全部头行」换成 `getHeader()` ⇒ 红 **1**（多行头那条）；三次复原 sha256 `83739e8b…` 逐字相等。
- **活体**（起 mysql/redis/nacos/mongo/rabbitmq + 网关/portal/admin 三 JVM）：portal 经网关两源 ⇒ 日志 `ip=127.0.0.2 / 127.0.0.3`（**同屏对照** admin 的 `login-origin peer=192.168.100.1` ⇒ 对端确是网关、记的却是真客户端）；直连带伪造 `8.8.8.8/9.9.9.9` ⇒ 记**对端**、伪造值进日志 **0** 行；限流键两源两枚 `ip:127.0.0.2`/`ip:127.0.0.3`（网关地址当键 **0** 枚）；**旋钮现证可调** —— 临时把 `ip-per-window` 设 2、重启 admin，同源 3 发 ⇒ **200/200/429**（`dim=ip ip=127.0.0.4`、`code:42901`），随后把值还原成 40。
- 门禁 **485 → 498**（+13 = 新 `WebLogClientIpTest`；`mall-common` 32 → 45；BUILD SUCCESS / 38.529 s / F=E=S=0）。改过 `mall-common` ⇒ 已 `mvn -o install -pl mall-common,mall-mbg`（真仓 jar 现读 01:41），且**工件预检**证过 portal fat jar 内嵌的 `mall-common-1.0-SNAPSHOT.jar` 是 01:41 新件、`WebLogAspect` 是新三参签名。
- ⚠️ **三轴仍是三份同形实现**（admin 解析器 / search 解析器 / mall-common 的日志解析）：本批**刻意不合并**（合并要动两个已落地且带判据的类，收益只是少两份十几行）⇒ 登记为点名债：**改口径要三处同改**。

**✅ 2026-10-13 批335 注记（② 种子 `mall.sql` 的"落后"已修 —— 但修法不是重灌）**：
本仓批332 登记"种子落后现库（`ums_menu` 无 28 / `ums_role_menu_relation` 35 vs 54）⇒ 重灌会丢菜单入口"。**逐表量完漂移面后，判明"整份重灌"是错的做法，且真实范围只有 2 行**：
- 种子是 **2023 上游 Navicat 样板**（文件头 `Source Server Version : 50719`、`Date: 11/05/2023`；76 张表 / 53 张有数据 / 1,653 行）。现库 83 基表 + 2 视图。
- **重灌会做三件坏事**：① 把 339 行 `ums_admin_login_log`、测试订单/购物车/会员/评论/失败账灌进**测试夹具基线**；② 改写 schema 段 ⇒ IT 夹具链 `AdminItMiddleware` / `MallMysqlContainer` / `SearchItMiddleware` 随后要跑的 `upgrade-*.sql` 会因"重复列"而失败；③ `EXPECTED_TABLES` 的算式（base + upgrade）失去意义。
- 🔴 **一条重要的反向结论**：现库 `ums_role_menu_relation` 比种子多的 19 行里，**18 行是孤儿**（role 7/8/9 的绑定，而现库 `ums_role` 只有 1/2/5 —— `LEFT JOIN` 现证 18 行对不上角色）。`ums_role_resource_relation` 同形再 18 行。⇒ **种子不收孤儿**：这 18 行是**现库的脏数据**，不是"该同步的基线"；种子在这点上比现库干净。
- **实际改动 = 2 行**（`document/sql/mall.sql`，各带一条 `--` 注释解释"这是 2023 文件里的 2026 行"）：`ums_menu` 加 `(28, 12, '2026-10-04 19:15:00', 'AI 营销助手', 1, 5, 'aiMarketing', 'product-list', 0)`；`ums_role_menu_relation` 加 `(156, 5, 28)`。其余 26 张表的行数差全是运行时数据（订单/购物车/会员/评论/失败账）或由专门升级脚本补的（`cms_help` 一族），**一律不进种子**。
- **判据**：静态集合比对（种子 menu id 集 **25 ≡ 现库 25**、pair 差集**恰好 = 18 枚孤儿**、种子独有 = **空**）+ **装载证明**（`ApiDocCoverageIT` 2/2 现跑，中间件灌完 12 份脚本后断言表数 **83**，异常即抛）+ **语句现证**（种子里那两行**原样**打现库 ⇒ 正好 `ERROR 1062 Duplicate entry '28' for key 'ums_menu.PRIMARY'` = 语句合法且指向的正是已存在那行；`ROLLBACK` 后 25/1/1 不变）+ 门禁 **498 不回退**（零 Java 改动）。
- ⚠️ **行号未漂**：本文件与两个 IT 类引用的 `mall.sql:760 / 2002-2003 / 2706 / 2775-2778` 都在插入点（2980+ / 3166+）**之前**，逐行读过原内容确认。

## D102(AI 会话 id 绑会员登录会话：`sessionId` 从「一票一会话」改为「登录会话语义」) 2026-10-13 用户已拍 ⇒ 批344 落档

**来源**：批336 三仓审查 D 段 30 行（`plan/09` §6）：`AiTicketService.java:74` 每次换票 `UUID.randomUUID()` + agent-web `useAiChat.ts:53-64` 剩 &lt;30 s 主动换票并采纳新 sessionId ⇒ 换票即换 thread ⇒ 空闲 &gt;4.5 分钟再问一句历史全丢且零提示。用户拍板口径 =「**后端把 sessionId 绑会员登录会话**」（不是前端兜）。

**落法**：`AiTicketService.loginSessionScopedSessionId(memberId, loginToken)` —— 指纹 = `UUID.nameUUIDFromBytes("mall-ai-session:{memberId}:{token}")`；token 由 `AiTicketController` 从 `StpMemberUtil.getTokenValue()` 取。**同一登录态内换票恒等；重新登录换新**（`sa-token.is-share:false` ⇒ 每次登录新 token ⇒ 登录会话语义成立）。形状仍是 UUID（下游「opaque + UUID 形状」的既有假设不动）；指纹里**不落 token 原文**（只当 hash 输入）。缺登录态 fail-loud（⛔ 不退回"每次随机"静默作废修复）。

**为什么在服务端**：换票口是唯一会改动 sessionId 的地方；把"会话连续性"放前端兜（存旧值、换票不采纳）会让「服务端权威」这条既有口径开天窗 —— thread_id 由 mall-ai 按票解析，前端说什么都不算。

**代价**：① 多设备同账号 = 多会话（各自 token）—— 视为正确语义（不同设备不同对话）；② 运营票（`issueForOperator`）**未绑定**（admin 没有"会员登录会话"；它每次发票仍是新 UUID）—— 本次范围外，如实记边界。

**判据**：gate `AiTicketSessionBindingTest` 5 格（同登录恒等 / 换 token 换新 / 换会员换新 / 缺登录态 fail-loud / 契约形状阳性对照）+ IT `AiTicketIT` J6（连续换票 sessionId 恒等）+ J7（重登换新）；变异 M21（退回随机）/ M22（去 token）各红 1 单测 + 1 IT；前端配契格（agent-web `ai-chat.spec`：同值续票不清状态，本地提交 `028bfcb`）+ 八道门禁 664。

**推翻条件**：若要做「跨设备同账号共享一个 AI 会话」⇒ 改绑账号级（去掉 token 因子），届时重登不清历史是**特性**不是洞；或 mall-ai 侧自建会话账管理 thread 生命周期（那时本函数退化成"给个种"）。

## D103(`logs/` 停写停读 + MallOps 线自动接力改口径 + 甲档扩围) 2026-10-16 用户令 ⇒ 本会话落档

**背景**：用户在 2026-10-16 会话中三条裁决 —— ① `logs/`「不需要写也不需要读」；② 允许**自动开新会话并注入提示词**，条件是进行计划的会话上下文到 **80%**，但**只在任务交接点触发、不中断任务**，且会话模型须为 **`deepseek4.1flash`**；③ 拍板走**「甲」**（口径类按推荐直接做）。

**落地**：
- `logs/` **停写停读**（历史文件原样不动，67+ 处引用未授权删除）：各读链（`AGENTS.md` §1/§4/§5/§6、`Plan1/AUTOPILOT.md`、`Plan1/NEXT_SESSION_PROMPT.md`、`plan/README.md`）已摘除；收口 **六件套→五件套**。过程证据改挂四落点：`Plan1/AUTOPILOT_STATE.md` §3 一手读数 + 队列 `cursor` 注记 + `docs/` + commit message。
- **自动接力**：覆盖 2026-10-15 那条「⛔ 不自动接力」令（改写 `Plan1/AUTOPILOT.md` §5）。三条硬条件 = 仅在**原子批收口边界**换棒 / 驱动会话上下文 **≥80%**（收不到 context 块时用代理信号：压缩提示｜已收口 ≥3 批｜想不起早期改动落点）/ 派生会话模型 **`deepseek4.1flash`**。机制 = `Schedule action=trigger` 派新会话（本环境无 `create_chat_session`；`Schedule` schema 无模型字段 ⇒ 首棒当场验证，不符改走 `new_context` 原地换窗口）。
- **甲档扩围**：改提示词/评测集由原 `00 §4` 黄线（乙）**改归甲**（按推荐直接做 + 标 🟠「用户未点头可翻案」）。

**代价 / 推翻条件**：① 派生会话模型不受本工具链程序保证 ⇒ 若实测非 `deepseek4.1flash`，以 `new_context`（同会话，模型天然保持）为准；② `logs/` 停用后历史证据仍只读可查；③ 乙档硬禁区（`git push` / D92 外 DDL / 凭据 / 别人的容器 / 真实资金副作用 / IT 合跑冻结 / `pms_sku_stock` 红线）一条未松动。
## D104(MallOps 后端线九件批复：1-5 全做且按最完善口径、6 待 1 验收、7 提到第一、退款档不翻、演示数据保留、阶段出口改由开发方判定) 2026-10-17 用户令 ⇒ 本会话落档

**来源**：用户对我呈报的八问逐条批复，原话「1到5当然要做啊，如果你不做我的项目都是漏洞，为什么这些问题都要我拍板，你是全栈工程师，这种影响项目的问题当然要按最完善的方式处理」「6等第1条写完并验收过再开」「7先做」「①先不要着急删演示数据啊，等项目完全落地了再说啊」「8这一点你不知道算不算验收通过吗，你没有进行判断再做决定吗」。

**逐条落定（🔴 「最完善」= 推翻我方三处保守推荐：2 只补收货 / 3 先建一枚 / 4 整件不办）**：
1. **库存锁定账修复口的写半**开工（原登记名 MO-M11-6b）：portal 受控写口按未付款订单重算并 CAS 回写 `pms_sku_stock.lock_stock`；证据行 sku 98/102 在 SQL 的 `WHERE` 里硬拒；开发批内**不执行现库净化**。
2. **三处缺守卫的业务代码全部补齐**（不是一处）：收货确认 `OmsPortalOrderServiceImpl` 的全行无条件 UPDATE、后台商品软删「任意状态可删」、退货申请处理「无事务且只处理 status=1」。每处＝一条状态 CAS + 判据 + 变异证明；这是**改交易/售后主流程既有行为**，本条即授权，⛔ 不许借机扩到别的路径。
3. **三枚缺接口的动作全部建口**：退款结果查询、库存偏差复算、券额度补发/回收。第一枚（退款查单）与第 4 条同件，见下。
4. **`execute_approved_refund` 的 `enabled` 维持 `false`** ⇒ 这条按「最完善」的正确解法**不是**拿本地桩跑绿再翻档（假绿＝把未验通道登记成已验），而是补**真通道查单对账口** `alipay.trade.fastpay.refund.query`：让「请求已发出、响应未写回」那个窗口由我方自己有对账能力（今天的实情是 `AlipayRefundChannel.queryRefunded` 恒答 `null`，只靠支付宝按 `out_request_no` 去重兜）。`mall.alipay.refund.enabled` 依 §2 禁令保持 `false`，凭据仍不配 ⇒ 读数一律标「通道未验」，翻 `enabled` 等真凭据到位那一刻。
5. **Q6 活动态取消落 (甲)**：新受控过程 `ops_request_cancel(run_id)` ⇒ 走 D92 四步硬序（备份先行→只动本机 `cm-mysql.mall`→两栏验证→三格全 ✅ 才删临时备份）+ `Plan1/03 §5.1` 受控对象清单 6→7；前端解除 503 降级归用户那侧。
6. **C1 检测器的 `repairable=False` 暂不翻**，等第 1 条写完并通过验收判据后单独议。
7. **支付域事件化（M9）提到第一**（覆盖我方「不急着开」的推荐）。执行边界照卡：细化稿本身要先过一次黄线 ⇒ 第一棒＝**勘察 + 施工细化稿（零代码改动）**，落码要用户一句「开工」，因为它改 `paySuccess` 的副作用编排＝交易主流程。
8. **阶段 4 出口认可改由开发方判定**（用户反问「你不知道算不算验收通过吗」⇒ 这条不再等人）。本会话判：**暂判未过** —— 刚拍板的第 1/2/3 条本身就是缺口，且第 4 条的通道格未验；判据 = 第 1、2、3、5 条各自「判据先行 + 变异证明 + 端到端读数」交完后，由接手会话把这一格改判「通过」并写明依据，⛔ 不许只凭「批都收完了」勾。
9. **演示残留订单 9000021（`MO-M5H-DEMO-1`）保留不删**，等项目完全落地再议。⚠️ 副作用要记账：它是现库唯一 `status=0` 的单 ⇒ 「Σ在途」全库读 0 这一条判据读数会持续受它影响（它没有订单行，所以 Σ在途仍是 0，但夹具选取要显式排除它）。

**顺序（现行，写入 `Plan1/AUTOPILOT_STATE.md` §7）**：`D104-7a` 支付域事件化勘察与细化稿（零代码）→ `D104-1` 库存锁定账写半 → `D104-2a/2b/2c` 三处守卫 → `D104-3a/3b/3c` 三枚建口（3a 与第 4 条合并）→ `D104-5` `ops_request_cancel` → `D104-6` C1 翻不翻 → `D104-8` 阶段出口判定。

**代价 / 推翻条件**：① 第 2 条动主流程 ⇒ 若任一处的 CAS 让既有合法调用路径拿 0 行，必须回滚那一处并单独重议语义（不是放宽判据）；② 第 4 条若用户日后给凭据 ⇒ 补一次真通道验收再翻 `enabled`，本条的「不翻」当场作废；③ 第 7 条细化稿若与 `Plan1/04`（他人持有的契约件）冲突 ⇒ 冲突归计划线裁，⛔ 本线不改那份文件；④ 第 8 条把「用户明确验收」这道卡面门槛改成了开发方自判（卡 M8 §前置写的是用户认可）⇒ 属**卡面口径变更**，翻案 = 用户说一句「仍要亲自验收」。

> 🔴 **2026-10-17 19:0x · D104 第 8 条判定（会话 `mallops-d104-8-manual-20261017-1840`）：阶段 4 出口 = ✅ 通过**。按第 8 条原文「第 1、2、3、5 条各自判据先行 + 变异证明 + 端到端读数」逐条核；本次复跑 portal 5 类 **72/72**（2:00）+ admin 3 类 **33/33**（4:16）+ 门禁 **650**，零失败。三条附注：① 2a 的判据先行结构性不适用（产品码 `7590bd43` 早于 D104 拍板交付，本批只补第⑤格 + 三刀）；② 3a 的真通道零手（无凭据；动作层 `REFUND_CHANNEL_UNVERIFIED` 已下发，`enabled` 按第 4 条维持 false）；③ 若干条只有 service/IT 级无 HTTP 档 —— 该族 🟡 不阻塞出口（第 5 条的 HTTP 档已由 `WO-2.6` 补上）。⇒ 第 6 条（C1 翻不翻）现等用户对**本判定**点头。读数原文见 `Plan1/AUTOPILOT_STATE.md` §3 顶部 MO-D104-8 节。

> 🔴 **2026-10-17 19:4x · D104 第 6 条落定（用户 19:0x 按推荐批「甲：翻」；会话 `mallops-d104-6-20261017-1926`）：C1 检测器 `repairable` 由 `False` 翻 `True`**，`tier` 同批按 08 §2 口径由 `READ-ONLY` 改 `REUSABLE`（写口 = D104-1 的 `/internal/ops/reconcile/stock-lock-ledger`，注册表 `reconcile_stock_lock_ledger` 现读 `enabled=true`）。证据行 sku 98/102 的硬拒原样保留（`lock_rule` 的 `WHERE id NOT IN (98,102)` + 服务层预检两道），翻档 ⛔ 等于放开一手证据行。判据：新格 2 条（C1 可修复 + 「tier/repairable 同口径」不变式）；先红恰 1 → 首绿 → M1 整块回退恰红 1、M2 A2 造档位漂移恰红 1 → 按字节还原 sha256 全等；`mall-ai` pytest **1026 → 1028 passed / 22 skipped**（+2 = 新格）；评测集离线重跑 **32 例 / 34 跑 / passed=True**（七判据全满）。⚠️ 读码事实：`repairable` 目前**无运行期消费者**（起草白名单读的是 `actions.yaml` 的 `enabled`）⇒ 本条可见效果 = 检测器档位与文档口径对齐，⛔ 不是新开执行口。`Plan1/08` 矩阵 C-1 行的 `READ-ONLY` 字样与注② 未改（计划正文归计划线，交接挂在 `AUTOPILOT_STATE.md` §7）。

## D105(MallOps 后端线改由排程作业推进 + 「SKU 改库存不刷 ES」单独成批) 2026-10-17 用户令 ⇒ 本会话落档

**来源**：用户 2026-10-17 01:5x 原话「改库存不刷搜索索引单独排一批，现在将任务做成自动化任务进行推进，建立流程和计划」。

**落定**：
1. **批队列与流程真源** = 新文件 `plan/2026-10-17-D104-批队列与自动化推进流程.md`（§1 一行一批的队列含前置/判据/时间盒/状态、§2 每批四拍、§3 收口五件套、§4 锁协议、§5 换棒阈值与接力、§6 链尽自停、§7 三条已知失败形状、§8 观测口）。
2. **作业 `89c4f3d7-5190-4481-9614-e58820d4c0b8`（MallOps 后端线批次驱动器）正文改为薄壳**：只留读件顺序、认现场、互斥、领批口径、现行硬边界与禁令，⛔ 不复制批号表/基线数字/卡序 —— 那些只在盘上那份流程件里（本仓现证「把数字抄进纪律文件就必然每批一次地过期」）。同步 `expiresAt` = 2026-11-01 00:00（原值 2026-10-22 21:00 会在链跑到一半时静默停摆）、改名「D104 批队列，一棒多批，链尽自停」。
3. **节拍维持 `every 30min`**，但口径钉死：心跳只是**接力失败的兜底，不是节拍器**；锁被占（`renewed` <90 分钟）那一拍**自动跳过**，所以不存在两个会话写同一工作区。执行会话没有排程工具（累计 7 次现证）⇒ 自续只能一棒，链尽自停靠流程件 §6 的「先 list 现读再 disable 再回读」。
4. **「SKU 改库存不刷 ES」= 独立一批 `D104-ES`**（一手出处：`ProductIndexSyncServiceImpl` 的触发点只有商品写 `PmsProductServiceImpl.java:126,238,514,527,539,551,606,699`，SKU 侧改 `stock`/`lock_stock` 一个都不刷 ⇒ 搜索页读到旧库存/旧价的根因）。**判据**：改库存后 ES 读数在限期内跟上 + 开关关/开对照 + 变异证明；**形制**：照 D53/D54 的「失败落账 + 重放」，⛔ 不新造第二套同步器、⛔ 不改队列拓扑。排位在 `D104-1` 之后（用户令「单独排一批」⇒ 不塞进 M9，否则违反 M9「只做加法」的边界）。
5. **`Plan1/NEXT_SESSION_PROMPT.md` 由驱动器自己覆写**（现值过期在 10-16 MO-M10c 那一棒，本条同时把它列成每批收口的必更项）。

**代价 / 推翻条件**：① 排程会话跑在 Full Access 档 ⇒ 它会在本机起容器、跑 DDL（只在 D92 四步内）；不想要就说一句「disable 89c4f3d7」，⛔ 我不会替你把作业删掉；② 30 分钟节拍若与实际批时长（含收口 ≤50 分钟）错拍，会连续几拍只报「被谁占」不干活 ⇒ 想快就让人手会话接着当驱动器（本仓唯一有排程能力的形态，AGENTS §4 决策 D93）；③ 流程件 §1 那张表是**唯一批次真源**，凡在对话里加需求都要同批改那张表的那一行，⛔ 只改台账不改执行单位＝没任何环节会读到（本仓现证过的静默掉范围）。
## D106(MallOps 后端线两改：自动化运行单位 = **一张任务卡**（⛔ 一行批次）+ 作业提示词立**薄壳规约**) 2026-10-17 用户令 ⇒ 本会话落档

**来源**：用户 2026-10-17 21:3x 两道原话 —— ①「自动化任务不是一次只做一个批次，是每次做一个任务卡」；②「提示词只当『薄壳』：它负责定位、顺序、边界和停止条件；规则真值全部放在盘上，并由它每次首读」，并附「放／不放」清单与十步结构（顺序本身是刻意的：认现场排在判锁之前、自停排在最后且要先 list 现读 jobId）。

**落定**：
1. **运行单位 = 一张卡**：新规则真源 = `plan/2026-10-17-D104-批队列与自动化推进流程.md` **§1bis 卡队列**。卡 = `Plan1/cards/Mn-*.md`；顺位 = 卡号升序里第一张 `OPEN`；⛔ 跳序、⛔ 挑活、⛔ 一轮两张、⛔ 半途换卡。交卡标准 = 卡面「判据／收口核对单」逐条贴得上出处，或剩件全部转 `GATED`。三档（`CLOSED`/`OPEN`/`GATED`）**每轮现算**，只用三个来源：卡面核对单能否贴出处 + 台账里归属本卡的行是否到终态 + `AUTOPILOT_STATE.md` §5 挂本卡的行是否已定。§1 那张表不废，降为**勾账台账**（新件仍落行、行尾仍贴读数，注记带卡号如 `MO-M1k`）。
2. 🔴 **「先复算、后施工」入规（§1bis 末条）**：卡面核对单有未勾、但台账对应行已 DONE ⇒ 该卡本轮第一件是逐条复算勾账，⛔ 把过期未勾读成「没做」再发一遍 DDL／再建同名写口／再翻一次注册表 —— 那是事故不是产出。此条的直接动因是本轮现算抓到两例（`M9` 细化稿 §9 五条未勾 vs `D104-7a/7b/7c` 已 DONE；`M11` 的 11-6 格 vs `D104-1` 已交付）。
3. **薄壳规约入规（同件 §9）**：提示词**放**八样（身份与工作目录/分支、读件顺序与裁决优先级、互斥协议、领活顺位、每件固定拍序、硬边界与禁令、换棒与停止条件、汇报格式）；**不放**批号表／基线数字／判据原文／卡面细节（归盘上三处：流程件 §1·§1bis、`plan/automation-queue.md` 状态头、`Plan1/cards/*`）、⛔ 凭据与内网路径、⛔「上一轮做完了什么」。改作业硬序 = `list` 现读全字段 → 只改 `prompt`、其余字段原值同带 → `list` 回读逐字段比对。**结构 = 第 0 步…第 9 步 + 汇报**（0 读件顺序｜1 认现场｜2 互斥｜3 领活｜4 每件固定拍｜5 硬边界｜6 环境｜7 禁令｜8 换棒｜9 自停）—— 步名与作业正文统一，⛔ 一套规则两套词汇。三处刻意细节入规：① **第 1 步的第一项 = 现读本条作业自己的运行时字段**（`enabled`/`lastRunStatus`/`lastError`/`consecutiveFailures`/`nextRunAt`），执行会话没有前文记忆，读不到就不知道自己第几拍、上一拍成没成、工作区是不是半截的（22:00 那一拍现证：本会话 21:56 落锁 ⇒ 它跑 161 s、**零产物**、按第 2 步只读退出，「被占那一拍自动跳过」从此有一手证据）；② **第 1 步排在第 2 步之前**（先确认没有半截工作树与残留 JVM 再判锁，反过来会把别人的在途当可抢僵尸锁）；③ **第 7 步禁令一行一条**、**第 9 步自停在最后且先 `list` 现读 jobId**，汇报走**三段式**且 ⛔ 只报百分比不报读数。
4. **作业 `e16bad24-904b-4e49-8d84-694dfcb02710` 按规体重写**：改名「MallOps 后端线驱动器 · 每小时领一张任务卡（链尽自停）」，正文换成**第 0~9 步 + 汇报**的十步壳（机检：六类禁抄逐类 = 0，其中「主机名」类自查抓到 1 处后改掉；壳体量 4,248 字符 / 52 行）；`revision 1 → 5`（3 = 改名与首轮重写，5 = 按用户十步法重写并机检），回读 `trigger=cron 0 * * * * Asia/Shanghai` / `cwd=E:\java-agent\mall-dev` / `model=dfmodel` / `permissionMode=bypassPermissions` / `outputMode=independent` / `enabled=true` / `expiresAt=1793462400000` 逐项未漂。旧正文里那句「当前进度（2026-10-17 19:0x）：WO-1~WO-9 全部 DONE…」就是本规约要消灭的**进度副本**，已删。同步 `Plan1/AUTOPILOT.md` §2（运行规则件）与 `Plan1/NEXT_SESSION_PROMPT.md` §0/§2。
5. **链尽口径改成「两本账同时见底」**（流程件 §6）：台账每行到终态 **且** 十三张卡逐张现算只剩 `CLOSED`/`GATED`；只有台账齐、卡面还有 `OPEN` ⇒ ⛔ 判链尽。本轮现算：`CLOSED` = M2/M3/M5/M7｜`OPEN` = M1（余件 = 台账行 `D104-PRIV`）/M9/M10/M11/M13｜`GATED` = M8（卡面前置「阶段 4 出口**经用户认可**」，开发方判定已于 MO-D104-8 交 = 通过，认可那一半在用户）/M12（8.48 已拍「暂不实现」）/M4（卡头自标已拆给前端线）｜⚪ M6 未定（状态件里 `grep 卡 M6` 零命中收口字样）。

🔴 **2026-10-17 22:5x 加注（同一件的第二拍之后）**：用户令「自动化任务每半小时一次」⇒ 作业 `schedule` 现为 `*/30 * * * *`（Asia/Shanghai），`revision 5 → 6`，改名「MallOps 后端线驱动器 · 每半小时领一张任务卡（链尽自停）」；上文第 4 条引的「每小时领一张任务卡」是 21:5x 那一刻的现值，按历史原样留着不改。节拍与「一卡一轮」叠加的效果要先说清：一张卡常超 30 分钟，所以**中间那些拍会读到锁、按第 2 步只读退出**（22:00 那一拍现证 = 跑 161 s、零产物、`lastRunStatus=succeeded`）—— 这是设计效果，⛔ 报成「自动化没干活」；真要更快只有两条：让人手会话当驱动器（AGENTS §4 D93 那条），或把卡拆细（改 §1bis 的顺位口径）。另注：D93（本文件 10-11 那节）当年说的「不要每一个小时执行一次，做完一批就开下一批」讲的是**会话内连跑优先**，与本条不冲突 —— 半小时拍只是接力失败的兜底心跳，从来不是节拍器。

**代价 / 推翻条件**：① 一卡一轮 ⇒ 单轮墙钟显著变长，M10 那类卡（9 条动作各需 portal 执行件）一轮收不完，只能靠交接件把下一棒续在**同一张卡**上；嫌慢就回到「一棒一批」，改一处 = 流程件 §1bis 与本条。② `GATED` 三张等的是用户一句话与另一仓，⛔ 执行会话绕过去 —— 想一次性放行就说「M8 细化开工」这类明示令。③ 薄壳里不再有任何进度快照 ⇒ 想知道跑到哪只认盘上三处（队列 `cursor` 注记、状态件 §3/§7、台账 §1 状态列）；换来的是规则翻面只改盘上一处（D105 那条「只改台账不改执行单位＝没任何环节会读到」的反面教材就是本条要防的）。④ 本批工装自纠：台账插入脚本**跑了两遍**（旧版 + 修正版各插一节，旧版还把 M1/M11 同时列进 `CLOSED` 与 `OPEN`）⇒ 已按唯一锚点删旧留新，读数与 `MO-CHAIN-CARD` 标题计数 = 1 见 `Plan1/AUTOPILOT_STATE.md` §3 顶部那一节的自纠条。

## D107(MallOps 三件翻案续：M8 黄线确认到账并按推荐执行 —— 场景 B 乙档落档 / 评测集扩容 45 / 对照实验预注册 / G-1·G-2 立批) 2026-10-18 用户令 ⇒ 本会话落档
- **拍板链**：用户 2026-10-18 14:3x 令三件 GATED「开工做这些」→ 17:0x 对五项拍板菜单回「**按推荐做**，做完再汇报」= M8 细化稿黄线确认 + 场景 B 选乙 + 评测集 45 + 实验三抽样档 + G-1/G-2 各自立批。
- **场景 B（乙档）勾账**：01 §5 场景 B 的【待定】（预占台账 or 对账思路）**已由 `MO-M11-6a`（`b66584b8`，2026-10-17）落地解掉**——对账口 `GET /internal/stock/anomalies` 扩成双向（`lock_drift` = lock_stock ≠ Σ在途，谓词与写口 `selectSkuInflightQuantity` 逐字同源）+ 写口 D104-1（`casReconcileSkuLockStock`）在位；本决策只做**勾账与命名**（= 乙），甲档（订单维度预占台账 = 第 11 张 ops 表）**翻案条件** = 需要「按订单归因的历史占用明细/审计」时另批，⛔ 检测/修复现有能力不以此为前提。
- **场景 C 实测（源码级）**：`markRefundSuccessOnce` 只 SET `refund_status`（`PortalPaymentDao.xml:41-46`），`apply.status`/`handle_time` 无推进者 ⇒ 01 §5 场景 C 异常组合成立；检测格 **B6**（只读，tier=READ-ONLY）落 `mall-ai` 冻结清单 16→**17**（`ca31aba6`）；收口仍归 `close_refund_request`（L3 审批链，enabled=false；`alipay.refund.enabled=false` 口径不动）。
- **评测集 32→45**（`bda11bd4`）：组合轴 = 重复消息 / 正常延迟 / 通道不可用 / 反幻觉；离线七判 **45/45**；**乱序与并发变化两轴未登记**（SCRIPT_TABLE 无此两轴，硬造 = 造不出判据；要补 = 剧本表扩轴另批）。两个先红后改的负结果记 `量化效果/2026-10-18-MallOps评测集扩容与场景C检测.md`。
- **对照实验**：PREREG 落 `mall-ai/evals/ops_experiment_PREREG.md`（抽样 10 案分层、判停与费用上限 2 元、免费离线档已跑）；🟡 **真模型两臂未跑**（两道门：PREREG 已过 + 实跑前把费用读数报用户）。
- **M12 前置缺口立批**：G-1（已支付订单无受控取消写口）= `Plan1/cards/M12a-已支付订单受控取消写口-占位.md`；G-2（item 级无出库载体）= `Plan1/cards/M12b-item级出库载体-占位.md`；两卡占位，⛔ 未拍板不施工。
- **零 DDL / 零现库写**；门禁与 IT 基线不动（无 Java 改动）；`baseline_mallai_pytest: 878` 冻结键不动（旁记 1031/23）。

## D108(MallOps 三件全做 + 卡 M8 收口 + `Q12` 按 (c) 登记) 2026-10-18 用户令「这三件事全都按推荐做」+「按推荐做，现在继续」⇒ 本会话落档
- **批准链**：`MO-M8-D4` 收口件 §5 三件待拍 ⇒ 用户 2026-10-18 19:4x 令「全都按推荐做，全部做完再汇报」；随后 21:0x 对新增的 `Q12` 三选回「按推荐做，现在继续」⇒ **Q12 = (c) 维持红并登记已知缺口**。
- **① 协调器解析层容错（甲：⛔ 不改提示词语义）**：病根 = `COORDINATOR_SYSTEM`（`app/agents/ops_diagnosis.py:43-51`）只示范 `{"tasks":[...]}`、从不要求 `rationale`，而 `ops_state.TaskPlan.rationale` 原为**必需** ⇒ 真模型照提示词输出 10/10 `parse_failed`、整单降级 `default-A/B/E`（M8-D2/D3d 的「多 Agent 臂」因此名不副实）。修法 = `rationale: str = ""`（展示/审计字段显式可选；⛔ 未补其他必需键、⛔ 未做同义映射）；判据 `test_coordinator_plan_parses_prompt_shaped_tasks_without_rationale`（含「给了照留」反向断言），三发制 + 变异刀 + sha256 还原全等。读数：探针 **0/10 → 10/10**；真模型 8 案降级 **8/8 → 0/8**、交接 4/8 → **8/8**、Top-1 1/8 → **2/8**、费用 0.2526 → **0.1835 元**（`量化效果/2026-10-18-MallOps协调器解析修复前后.md`）。
- **② 实验二真执行档**：`OpsRepairGatewayIT` 新增**组19**（专属 mall 容器 + 直构网关 + `StubPortal` 建模通道侧），把真模型**真产出过**的 3 条计划送真执行 + 独立验证器 ⇒ **VERIFIED 2/3 · 受控拒绝 1（`error_code=409`）· 对照组 `NO_EFFECT` 1 · 需人工 5/8**。🔴 **结论**：独立验证器只判「副作用是否落地」、不判「该不该修」—— 正常延迟案被修成 VERIFIED 且 incident RESOLVED；拦住误修的是 portal 前提闸 ⇒ 「修复成功率」必须与「误诊率/过度修复」成对读（`量化效果/2026-10-18-MallOps检测三率与实验二执行档.md` §2）。
- **③ 异常检测三率**：M2 台账 10 场景逐案造最小库态 → 跑 A 域五格 SQL + `classify` ⇒ **检出 8/8（100%）· 严格类型命中 5/8（62.5%）· 误报 0/2（0%）**；3 案类型不符的归属逐条写明（场景 3 台账/注册表词汇不一致；场景 4/5 台账自注「没有直接出处、可翻案」）。⛔ B/C/D/E 十四格仍「未测」，理由 = 台账无对应标注行（扩标注行 = 改评测事实源，需另批）。
- **实验三复跑（协调器修复后同口径 · 三枪取均值）**：多 Agent Top-1 = 1 / 2 / **5**（均值 **2.67**，极差 1~5）；单图 = 5 / 3 / 3（均值 **3.67**，3~5）⇒ 🔴 **极差重叠，8 案判不出优劣**（第三枪多 Agent 反超单图；本会话上一版「结论方向不变」的说法**自我更正**）；✅ **成本优势稳健**：调用 ≈5.0×（70.7 vs 14.0）、token ≈3.0×（163.7k vs 55.2k），三枪内该比值不受抽样波动影响。费用三枪≈0.9 元 ⇒ PREREG 累计 ≈1.2/2 元；扩样本判优劣 = 另批。
- **卡 M8 收口**：`plan/2026-10-18-M8-阶段5-细化稿.md` §9 八条全勾 ⇒ **M8 由 GATED 转 CLOSED**；十三张卡现算 = **CLOSED 11**（M1/M2/M3/M5/M6/M7/M8/M9/M10/M11/M13）+ **GATED 2**（M4 另一仓 / M12 已拍暂不实现）⇒ 本线再度链尽。
- **`Q12`（分派「域集不齐」）**：解析修好后 `degraded=False` 8/8，但模型选的域集（`A/B`×6、`A/B/C/E`×1、`A/B/C/D/E`×1）与剧本 `expect_domains`（多为 `A/B/E`）不一致 ⇒ `score_dispatch` 仍 0/8。**按 (c) 登记为已知缺口**：⛔ 未改判据、⛔ 未改提示词、⛔ 未改剧本；复评条件 = 出现「协调器按什么规则选域」的产品口径时另批。
- **基线**：门禁 **650 / 0 / 0 / 0 / BUILD SUCCESS / 56.065 s**；`mall-ai` pytest **1040 → 1042 passed / 23 skipped**（各批 +1/+1）；实验二 IT 单方法 **1 / 0 fail / 31.06 s**（未合跑）。零 DDL / 零现库写（一次性库已销毁）/ ⛔ 未 push。

## D109(MallOps 跨仓对账批 MO-F4bv 五条契约裁决 + M12a 安全验收翻 enabled + M12b 拍乙) 2026-10-19 用户令「现在做这个文件的内容再按你安排的1到3做」⇒ 本会话落档
- **A 九处行号债**：按前端仓 `git show HEAD:` 现读重取后同步本仓 —— `PmsProductServiceImpl.java`（4 处代码注释）、`ProductUpdateGuardIT.java:39`、`docs/api/product-admin.md:49`、`docs/decisions.md:618`、`docs/security-review.md:232`、`docs/backend/t48-return-tracking-guard-design.md:84`、`plan/09:15`（coupon 三处）。
  - 🔴 **两处「不是差几行」的更正**：① 第 3 条的 `mergeProductAttrValue` 整段挪位（前端 `:415-433`，置空行 `:416`；原写的 `:404-421`/`:405` 现已落到**别的函数**）；② `decisions.md`/`security-review.md` 引的「改前 splice `:448-455`」**已不可寻**（现代码里 splice 只在 `:471`/`:479`）⇒ 已按「改前位置已不可寻，现行见 `:475`/`:478-479`」改写。
  - 🟠 **口径新增**：跨仓引用一律写**带目录**的路径（前端仓有两枚 `ProductAttrDetail.vue`：`components/` 648 行 = 真正宿主，`productAttr/` 237 行 = 另一页）⇒ 本批起本仓引用全部带目录。
- **B 五条契约面**：落 `Plan1/04§H` + `docs/api/error-codes.md`（04 由 v1.20 升 **v1.21**）。
  - B-1 `ai/help` 删除口保持 **GET**（后端 `CmsHelpController.java:76` 本就是 GET，两端一致 ⇒ ⛔ 列为缺陷；REST 化要三处同步 + 回归判据，单独立批）。
  - B-2 `data:null`（没读到）vs `[]`（确实没有）分档 —— **后端认**；背书 = 聚合失败走 `DASHBOARD_AGGREGATION_FAILED`、服务健康走单格 UNKNOWN、全仓无「异常咽成空数组」的口（两搜 0 命中）。
  - B-3 错误码形状：① 半角/全角冒号**两种都算**（`OpsDiagnosisController` 七处是全角）；② `WRITE_FAILED：<SUBCODE> <reason>` 语义码取**子码**（通用族名顶在专名前的写法登记待修债）；③ `OpsRepairPlanController` 那族 `message` = **裸码**（`CodeResult(code,resultCode,data)`），⛔ 期待中文；④ 本清单只管 `/ops/**` + §C 四枚，旧链不推广。
  - B-4 `POST /comment/{id}/status` 契约改为「回 `int count`，`count==0` ⇒ 409 + `COMMENT_STATUS_NOT_CHANGED`」；**代码本批不改**（对账件边界），实施另批，码已预登记。
  - B-5 前端报的四条 404 经现读**更正**：`/ops/dashboard`、`/ops/incidents/{incidentNo}/notes`、`/{incidentNo}/close`、`POST /ops/diagnosis-tickets/{runId}` **后端都已存在**（原因多为**路径键用 id 而契约是 incidentNo**、或 method 不符）；`POST /ops/incidents`（人工报障）**确实未落**（零 `@PostMapping` 于集合口）；WO-1/WO-6 仍开。
- **M12a 安全验收（MO-M12a-3）**：`OpsRepairGatewayIT` 组20 —— 批准→执行→**独立验证 C1** 全绿（202 / VERIFIED(4) / `outcome_code=RECONCILED` / 订单 4 · 计划 7 · 事件 4 / 判定集恰 C1 / 同键重放不重调桩）⇒ `close_paid_order` **`enabled: true`**（`status` 仍 `candidate`，同 M11 翻档口径）；`ActionRegistryIT` 19→20 条、未启用 9→10 条。
  - 🔴 首跑三红都是真缺陷：`JSON_UNQUOTE` 出 String 却用 `number()`（`(Number)` 强转）⇒ `ClassCastException` ⇒ 网关把明确拒绝误记 `REMOTE_UNKNOWN`（改 `parseLong`）；断言误把网关四分词表当 portal 业务 `result`；注册表未启用条数未跟改。
- **M12b 拍乙**：维持整单级出库口径，`oms_order_item` **不加**出库状态列 ⇒「部分出库」永久降维；零 DDL、零夹具复核；翻案条件 = 出现「同单多 item 分批出库」真实需求（D92 四步另批）。
- **边界**：⛔ 未动前端仓任何文件；⛔ `git push`；⛔ 未动后端**行为**代码（只改注释/契约文档；唯一的执行器修正是本批自己新加的 `closePaidOrder` 路由）。

## D110(MallOps ①② 收尾授权令落档：阶段 4 出口经用户认可 + 六批前提复核「五批已由主干交付」+ 唯一真缺口 7d 撞拓扑禁令待一句) 2026-10-26 用户令「全部将①②进行完成」⇒ 本会话落档
- **授权面（用户 2026-10-26 原话，逐批给权）**：A `MO-M10b-1/2/3` 三枚 portal 侧执行件｜B `MO-M10b-4` 出口认可 + 逐动作翻档｜C `MO-M11-6c` 库存修复口激活｜D `MO-M9-1` 起支付域事件化（**含 `D104-7d` relay 与真消费者，本次解锁**）｜E `MO-W2-1/2` 小件两枚｜F `MO-M8-P5` 剩余段落开卡。每批按 `AGENTS.md` §6 五件套原子收口，⛔ `git push`。
- **阶段 4 出口**：`MO-D104-8` 开发方判定 = ✅ **通过**（2026-10-17 18:40~19:0x，复跑 portal 5 类 72/72 + admin 3 类 33/33 + 门禁 650）**经用户 2026-10-26 本令认可** ⇒ 卡 M8 卡面前置里「阶段 4 出口**经用户认可**」那一半由此结清（10-18 的 D107 只算开工令，认可那一半今天补齐；此后 M8 不再有 GATED 理由）。
- **前提复核（一手读数，替换交接件的过期口径）**：`Plan1/NEXT_SESSION_PROMPT.md`（`1657e24a`，10-26 17:35）对六批的描述与主干不符 —— 逐批现证：
  - **A 三条前提全不成立**：① 三动作名在 Java 侧**不是零命中**（`return_coupon_by_order` = `OpsRepairGateway.java:153,315` + `OpsReconcileServiceImpl.java:57`；`reconcile_seckill_stock` = `:155,327`；`replay_es_sync_failure` = `:157,344`）；② `OpsRepairGateway.java:343` 现落在 **ES 重放执行器体内**（`reconcile_order_payment` 在 `:295`），不是"写死唯一的动作"；③ `PortalOpsClient` 现读 **9 个远端方法**（`:64/:82/:101/:119/:137/:160/:181/:199/:217`），不是"只有一个"。判据侧同在位：`OpsRepairGatewayIT` 组15 券归还（`:954`）/ 组16 秒杀 Redis↔DB（`:1047`）/ 组17 ES 异步轮询（`:1157`），三枚 `enabled=true`（`actions.yaml:288/:223/:369`）。
  - **B 翻档半已完**：注册表现读 **20 动作 / 16 `true` / 4 `false`**，四枚 `false` 全是刻意（`:157` `execute_approved_refund` = D104 第 4 条 + 支付宝凭据禁令；`:174` `reconcile_refund_status` = 通道未验；`:190` `close_refund_request`、`:336` `reconcile_member_integration` = `l3_forbidden`）⇒ 无待翻动作；**doc 半由本条补齐**。
  - **C 已激活**：`reconcile_order_stock_delta` = `enabled: true` + `status: enabled`（`actions.yaml:255-257`，`MO-WRAP-R1` 2026-10-20 端到端真机，提交 `f0daee92`）。
  - **D 的 ①②③⑤ 已交、④ 未交**：`ops_trade_event` DDL 有件（`document/sql/upgrade-trade-event-ledger.sql`，D104-7b，`docs/database/schema-changes.md` 有登记节）；三处入账 = `TradeEventRecorder.java:49/57/69`；T1~T5 = `TradeEventOutboxIT.java:242/151/176/204/221`，T6 由 10-17 23:5x 补成运行时档（`ops_reader` 读本表 1142，阳性对照 `oms_order_item` 151）；7c = `InternalOpsTradeEventController` + `mall-ai/app/tools/ops_tools.py:600` + `Plan1/08:77`（H2 从 `unknown` 转实）。
  - **E 两枚均已交**：`/cancel` 真 HTTP 202 + `Location`（`OpsDiagnosisController.java:436-483`，`:480` 出 202），IT 六格（`OpsDiagnosisIT.java:362/371/389/414/438/457`）；`cancel_check` 已接进进程档 `main()`（`mall-ai/jobs/ops_diagnose.py:859`，实现 `:492`）。
  - **F 已收口**：`plan/2026-10-18-M8-阶段5-细化稿.md` §9 八条全勾 + §10 判 **卡 CLOSED**（2026-10-18 21:2x）；本批只补卡面状态行（原仍挂「占位卡」）。
- **唯一真缺口 = `D104-7d`（relay + 真消费者）**：全仓 `relay` 零命中；且 `QueueEnum` 现读只有 order/seckill 两族（6 项），**没有事件族拓扑** ⇒ 「真消费者」必然要新增交换机 + 队列 + 绑定 = **改队列拓扑**，与本令同段的「⛔ 不改队列拓扑（T-18）」硬冲突；`M9` 细化稿 §6-D2 的翻案条件「出现第二个真实消费者」也未出现。⇒ **停手报用户，⛔ 不造半成品**。解扣三选一（待一句）：① 准新增**隔离**拓扑 `mall.trade.event.*`（不动既有两族参数）+ relay/消费者默认关；② 维持 D2「库即真源、不投 MQ」；③ 指定一个真实下游消费者（如 SKU→ES 刷单，D9）再补。
- **顺带修掉的一条真红（基线，非本令范围但阻塞一切判据）**：`mvn -o test` 首跑 1 Errors —— `AdminCredentialAndSessionTest.listHidesTheHashForEveryRow` NPE（`UmsAdminServiceImpl.list:179` 取 `adminRoleRelationDao`，而 `c3cdc53e`（10-26 11:38）新增的角色名聚合没同步到该纯单测的替身）。修法 = 测试侧补 `UmsAdminRoleRelationDao` mock（⛔ 不动产品码），单类 6/6 绿；全量门禁复跑 **799 / 0F / 0E / 55.783 s / BUILD SUCCESS**（common 54 + admin 351 + search 48 + portal 330 + gateway 16）。🔴 交接件写的「门禁 650 全绿」是 10-17/10-18 的读数，**已过期 149 条**；基线现值以本条 799 为准。
- **明确不做（登记，别当漏）**：`execute_approved_refund.enabled` 维持 `false`（真通道 `queryRefunded` 恒 `null` + 支付宝三凭据在禁令内，读数只能标「通道未验」，等你单独点名）；M12/M12a/M12b 纸面保留（已拍暂不实现）；24h 耐久 / 独立巡检常驻 / L1c-e trace 凭据 / 检测器账号拆分 = 运维耐久类，登记未排。
- **新发现（🟡 归下一批，⛔ 本令范围外）**：受控例程清单三方漂移 —— `Plan1/03 §5.1` 的「唯一口径」仍写 **7 过程 + 1 函数**，`document/sql/upgrade-ops-user.sql` 实际建 **10 过程 + 1 函数**（多出 `ops_run_append_evidence` / `ops_run_draft_plan` / `ops_detect_upsert_incident`，三者均被 mall-ai 真 CALL），而 `OpsRepairGatewayIT:395` 断言仍写 8 ⇒ 该类 provision 默认必红。本批只做取证（临时放行 → 三链 IT 3/3 绿 59.13 s → 按字节还原 sha256 `c73b8d7…66fb9ee3`），**判据/清单的正式修正在下一批**。
- **边界**：本会话只动测试替身 1 个文件 + 台账/决策/交接/卡面 5 份文档；⛔ 未碰 `pms_sku_stock` 98/102、⛔ 未起/停任何人的容器、⛔ 未动前端两仓、⛔ 未配置任何凭据、⛔ 未 push。

## D111(`D104-7d` 裁决 = **维持 D2「库即真源、不投 MQ」**：无第二个真实消费者 + 撞 T-18 拓扑禁令；翻案条件与施工前置登记) 2026-10-26 用户令「按推荐做」⇒ 本会话落档
- **问题**：用户 2026-10-26 的授权句里解锁了 `D104-7d`（Outbox→broker 的 relay 与**真消费者**），但同一段的硬边界是「⛔ 不改队列拓扑（T-18）」——两条互斥。
- **一手事实**：① `relay` 在 Java 主码 **0 命中**；② `QueueEnum` 只有 order / seckill 两族（6 项，`QueueEnum.java:13-36`），**无事件族拓扑**；③ M9 细化稿 §6-D2 的翻案条件「出现**第二个真实消费者**」不成立（唯一候选下游 D9「SKU 改库存不刷 ES」已按 `D104-ES2` 拍「维持现状 + 活门判据」）；④ 诊断线要的是「查得到」，已由只读口 + `trade_events` 工具满足。
- **裁决**：**维持 D2** —— `ops_trade_event` 即真源，读法只走 `GET /internal/ops/trade-events` 与 mall-ai `trade_events(order_id)`；`published_at` **恒 `NULL`** 是「第一跳不投 MQ」的物理证据，⛔ 不写假值。`D104-7d` 状态记 **已裁决不实现**（不是"漏了"）。
- **为什么不选另两支**：① 新增隔离拓扑 = 新增 exchange+queue+binding，而消费者无业务动作 ⇒ 空管道 + 越过 T-18；③ 先点名下游 = D9 已裁定维持现状，另找属新立项。
- **翻案条件（三条同时成立才立批）**：① 出现**有业务动作**的第二消费者（⛔ 只 ack 不算）；② 接受 at-least-once 并复用 `idempotency_key` 去重；③ 用户**单独一句**准新增**隔离**拓扑（`mall.trade.event.*`，不动既有两族任何参数）。
- **施工前置已落纸面**：`plan/2026-10-26-D104-7d-维持D2与翻案前置.md`（拓扑形态 / relay 抢占-确认为 at-least-once 的状态机 / T7~T10 判据 / 回滚 “先关开关再删队列”）。
- **边界**：零代码、零 DDL、零拓扑改动；`M9` 的 T1~T6 与 `ops_trade_event` 一律不动。

## D112(两枚退款动作按用户口径「功能正常即验收，不需要真支付宝验证」翻 enabled —— 审批链端到端真机补齐，真通道对账降级为「凭据到位后另行补读数」) 2026-10-28 用户令「②只要功能正常就算验收成功了，不需要真支付宝验证；其他的按推荐做」⇒ 本会话落码

- **裁决内容**：`execute_approved_refund`（原 demo/REFUND_CHANNEL_UNVERIFIED）与 `reconcile_refund_status`（原 candidate）翻 `enabled=true / status=enabled`；MO-WRAP-W4/W5 时代写下的翻档前置「三样凭据配齐 + 真通道一手读数」自本令起**不再作为验收阻塞**，替换为「local 桩通道功能验收（IT 形状档 + 审批链端到端）」；真通道对账读数改为**可选项**，等用户配置支付宝凭据时按 D92 纪律另行补一批，⛔ 不因它挂账。
- **L3 禁令不动**：`close_refund_request` / `reconcile_member_integration` 两枚 l3_forbidden 照旧永不自主执行；`alipay.refund.enabled` 照旧 false、三凭据照旧不配（AGENTS §2）。
- **一手读数（2026-10-28，真栈 admin 8080 / portal 8085 / cm-mysql / local 桩）**：两链各走完 precheck(7/7、6/6 全 passed) → 挑战 → 批准(test，四列一原子) → 职责分离(m1exec 执行，202 受理) → 终态：链 1 `execute_approved_refund` = execution 30 RECONCILED / V1 `refund_status=1` / V2 未归还券=0 / 幂等号 `RF995910-1` 落库 / plan RESOLVED(7)；链 2 `reconcile_refund_status` = 崩窗夹具（桩先收下 `RF995911-1` 再把 `refund_status` 复位 0）→ 通道查询 TRUE → CAS 回填 0→1 → execution 31 RECONCILED / plan RESOLVED(7)；两链审计行各 8 行（PRECHECK/SUBMIT_APPROVAL/APPROVE/EXECUTE…），夹具与临时账号清零。脚本 = `.qoder-tmp/m28-r9/e2e_refund.py`。
- **同步面**：`document/ops/actions.yaml` 两行翻档；`ActionRegistryIT`（16→18 / 4→2 / disabledStatuses 只剩 l3_forbidden / m11RefundStatusRow 改判）；`OpsRepairGatewayIT` 与 `OpsPrecheckActionGuardIT` 的 disabled 反证锚点换 `close_refund_request`；mall-ai `test_ops_actions`（白名单 16→18）/ `test_ops_plan_draft`（负样本换锚）/ `test_ops_workflow_runner` 与 `test_ops_workflow_routes`（未启用负样本 S1→S3）；前端 `src/apis/ops.mock.actions.ts` 演示数据同步。
- **翻案条件**：用户重新要求「真通道读数才算验收」⇒ 走 D92 配凭据补一批，两行 status_reason 已写明落点。

## D113(评测遗留「提高判定果断度」维持现状 + 四件运维耐久项继续挂账、巡检常驻部署待用户明示) 2026-10-28 用户令「其他的按推荐做」⇒ 本会话落档

- **③ 果断度调优 = 维持现状**：六枪数据已齐（multi Top-1 2.83 vs single 3.67，unknown 倾向为主要失分形状），修法撞「改提示词语义」黄线 + PREREG「⛔ 工具面/判分器不动」，用户选择不立项；登记为已知缺口，复评条件 = 出现产品口径「弱证据下该不该敢判 supported」时另行成批。
- **⑥ 四件运维耐久项继续挂账**：24h 耐久（已随 L1g 功能验收口径豁免）、检测器账号拆分、L1e 采样率/容量/保留期实测、（见 §R9）——无新授权不排期。
- **独立巡检常驻部署**：部署包已交但**不在用户机器上擅自挂常驻**（先例 = 批287 每日备份计划任务按用户令删除、「要挂由用户明说」）；部署需要目标环境与用户明示授权，本线只保持部署包可用。
- **同日顺手收口**：① ActionRegistryIT 欠跑补齐（17/17，M12a 卡面欠账清零）；② IT 合跑按用户令解冻一枪重取基线（读数见 §R9 与 docs/testing.md）。

## D114(C 端 AI 客服/导购对话主链路整体剔除：mall-ai `/chat/stream` 与对话图 20 个模块 + Java 偏好链 + 运营对话票口与 AI 营销确认口 + 对话评测资产；票系统/AI 搜索/MallOps/评论分析/text2sql 全保留) 2026-11-08 用户令「我现在想要将本项目中的对话Agent主链路进行剔除」⇒ 本会话落码

- **范围（Python 侧）**：删 `app/agents/{cs,intent_nn,shopping_guide,query_rewrite}`、`chains/marketing`、`state/checkpoint/retention/frames/langfuse_report`、`tools/order_tools`、`memory/preference`、`retrieval/rerank_l2` 共 13 模块；`main.py` 摘 `/chat/stream` 与对话装配（routes_ops 懒 import 的 `_internal_token_matches/_reject_ticket/_request_id/_stream_headers/TICKET_EXPIRED_CODE` 五符号保留）；删 jobs 6（harvest_cases/problem_stats/intent_*/multi_turn_gen/query_rewrite_batch）+ probes 6（p1/p4/p6/p9/p10/p14）+ 对话测试 20 文件；`nightly_eval` 裁 chat/marketing/rerank_l2 三臂；evals 删 golden_set/intent_set/multi_turn/query_rewrite_* 七件并裁两份 nightly 语料。
- **范围（Java 侧）**：删 portal 偏好链五件 + Dao.xml（表 `ums_member_ai_preference` **本批不动**，删表另批走 D92 四步硬序）；删 admin `AiTicketController`（运营对话 UI 换票口）、`AiMarketingController` + `MarketingCouponBuilder` + `AiMarketingConfirmRequest`（生产者是对话图 marketing 节点）；**保留** `AiMarketingCouponWriter`/`SmsCouponDiscountWriter`（券域核心在用）与 `AiTicketOperatorRequest`/`PortalAiTicketClient`（MallOps 在用）。
- **两条保留决策**：① 偏好表暂留（IT 夹具 `it-fixture-member-ai-preference.sql` 摘除、`MallMysqlContainer` EXPECTED_TABLES 100→99）；② `AiTicketService.ISSUED_SCOPE` 收窄为 `(search,)`（AI 搜索够用），`OPERATOR_SCOPE` 与 MallOps 验票一字不动；Python `auth.py` 删 `SCOPE_CHAT/SCOPE_OPERATIONS/is_operator_id`。
- **连带孤儿登记**：`app/problem_ledger.py` 与 `app.security.redact` 失去生产写入方/唯一 import 方，按决策保留并在 `tests/test_reachability.py` `DEBT_ALLOWLIST` 登记（owner=批剔除对话链）；`app.cost.CAPABILITIES` 的 chat/marketing/rerank_l2 三行是记账命名空间，保留（死行恒 0）。
- **读数（一手）**：mall-ai pytest **1396 → 1097 passed**（+33 skipped 不变，26.24s，2026-11-08 实测）；门禁 **823 → 786**（common 54 + admin 348 + search 48 + portal 320 + gateway 16，F=E=skip=0，BUILD SUCCESS / 48.587s；-37 = admin -27 [AiTicketControllerPermissionTest 7 + AiMarketingControllerTest 8 + AiEndpointsShapeTest 3 + MarketingCouponBuilderTest 9] + portal -10 [AiPreferenceGuardTest 3 + MemberAiPreferenceWhitelistTest 7]，**因功能剔除非回归**）；IT 合跑 628 照引、下一枪校准。
- **前端影响**：mall-app-web 的客服 UI 与 `ai-sse.ts` 失去后端（另一仓，不在本批范围）。

## D115(mall-ai 服务化边界：保持 Python + 静态路由 + 健康/降级/契约三件套；注册中心维持 D43 否决) 2026-12-06 方案起草、2026-12-07 用户令「现在对照任务栏中的流程进行任务」⇒ 本会话落档

- **边界内（本方案要做）**：① 保持 Python 旁挂进程，不迁 Java（AI 生态、26 秒 pytest、故障隔离三个理由，见 `方案/mall-ai服务化/00-方案总览.md` D1）；② 网关地址仍写死 `http://127.0.0.1:8000`，不注册 Nacos（沿用 D43 裁决 3，见同文件 D2）；③ 用三件套补服务化：`/ready` 就绪检查（配置 + checkpoint 目录可写 + 只读库 `SELECT 1`，每项带超时）、网关双路由（SSE 620 秒 / 普通 API 10 秒）加 503 降级信封、Java 与 Python 契约双向比对；④ 部署形态加可选容器 `cm-ai`（compose profile `ai`、`restart: "no"`、健康检查打 `/ready`），开发形态仍是 venv + uvicorn。
- **边界外（本方案不做）**：不引入 Resilience4j / Prometheus / Nacos SDK（零新依赖，降级用 admin 侧轻量熔断 + 网关 fallback）；不做多实例注册发现、自动扩缩；不改数据库与业务表结构；`/ready` 不检查 Nacos / ES / Redis（避免中间件抖动把整个服务判死）。
- **为什么现在动**：mall-ai 已是 agent 价值最高的一块（MallOps 诊断/工作流/检索），但只有 `/health`（进程活着），挂了网关要等 150 秒才报错，长诊断会被 150 秒路由超时掐断 ⇒ 服务化边界先钉死，再按统一任务栏 A-P1~A-P7 施工。
- **执行入口**：`方案/01-统一任务栏.md` 的 A 线；本决策只定边界，具体批次状态只看任务栏。回退方式 = 删 `/ready` 路由、网关恢复单条路由、`mall.ai.circuit-breaker.enabled=false`，均不影响 `/health` 与现有接口。

## D116(A-P4 数据通路收敛 = 登记 + 审计，不改执行路径；`/ops/actions` 不动) 2026-12-11 用户转达 minimax-m4 八条结论 ⇒ 本会话落码

- **规则**：业务事实优先走 Java 内部只读接口；直连数据库只补"Java 没有接口的跨表对账"，每张表、每条 SQL 必须登记理由。
- **本轮做**：新增 `mall-ai/app/data_paths.py` 作为唯一登记处（业务表理由 / 工具来源分组 / 写审计豁免）；`Rule` 加 `data_path_reason`，16 条 SQL 规则逐条写；17 个工具按 `db_readonly` / `java_http` / `middleware` 三档分组并标"生产是否接线"；工具信封新增 `source_group` / `source_wired`（只增不改）；新增 `tests/test_ops_data_paths.py` 审计。
- **已核实规模**：规则 23 条（16 SQL / 3 HTTP / 3 指标 / 1 别名）；工具 17 个（12 条只读查询 + 5 个具名）；运行期 SQL 实际打到业务表 **10 张**（规则 8 张 + 工具查询目录补充 2 张）。`ops_*` 控制面账表按前缀整体处理，不逐张登记。
- **本轮明确不迁移**：`pms_es_sync_fail_log`、`pms_comment_ai_fail_log` 的 Java 列表口已存在，但按本轮裁决只登记、不改 SQL 执行路径，迁移留待后续批次；`order_timeline`（生产装配传 None）、`search_runbook`（生产只装 A~E 五域）、`redis_stock_mismatch`（生产未注入 redis_query）登记 `wired=false`，本轮不补接线。
- **`/ops/actions` 不动**：它是"能修什么动作"的目录，不是"事实从哪来"；给它加来源字段会牵动 `actions.yaml` 十二格契约、`docs/api/ops-api.yaml` 与 Java 启动校验，记到 A-P7 再定。
- **判据**：业务表集合与登记表双向相等（少登记红、多登记也红）；SQL 规则理由非空、≥10 字、不是占位词；17 个工具全部有分组；写语句目标表必须是 `ops_*`，否则文件必须在 3 条豁免内（`jobs/ops_live16.py`、`jobs/corpus_gen.py`、`tests/`）。
- **回退**：删 `tests/test_ops_data_paths.py` 与 `app/data_paths.py`、去掉 `data_path_reason` 字段即回到改前；本轮不改任何 SQL 文本、写模板、Java 文件、`actions.yaml` 或前端。
- **读数（一手）**：`mall-ai` pytest **1358 passed + 33 skipped / 85.55 s**（2026-12-11，`.qoder-tmp/ap4/pytest-full.log`；队列基线 1347）；三发变异（未登记表 / 删理由 / 写业务表）均红，逐字恢复后复绿（`.qoder-tmp/ap4/L3-*.log`）。Java 零改动，门禁 848 照引。
- **登记说明**：[backend/ops-data-paths.md](backend/ops-data-paths.md)。

## D117(mall-ai 模型通道切 OpenCode Go (Chat)：`https://opencode.ai/zen/go/v1` / `deepseek-v4.1-flash`；旧 StepFun/ARK 作废) 2026-12-11 用户令「现在新通道是 opencode go订阅的…废弃以往的」⇒ 本会话落配置与代码

- **通道**：base `https://opencode.ai/zen/go/v1`（Chat Completions 形）、model `deepseek-v4.1-flash`；key 只存仓外 `E:\_mall-secrets\mall-ai-env.sh` 的 `MALL_AI_LLM_API_KEY`，⛔ 不进仓库、对话或提交信息。
- **Nacos**：`mall-ai-dev.yaml` 的 `mall.ai.llm.base-url` / `model` 两键已改并回读；其余键不变（`es/portal/search/admin` 基址、检索与成本参数零改动）。
- **代码**：`app/llm.py` 在目标含 `opencode.ai` 时自动附 `x-opencode-session`（缺该头网关回 400 `MissingSessionID`）；可用 `MALL_AI_LLM_SESSION_ID` 固定会话号；其它通道不加这个头。
- **读数（一手）**：裸 HTTP 200（`deepseek-v4.1-flash`，usage 36 tokens）；mall-ai `LlmStream` 200（正文 2 字符、usage 43、`finish=stop`）；`/ready` 200；启动日志 `llmBaseHost=opencode.ai`、`llmModel=deepseek-v4.1-flash`。
- **回退**：Nacos 两键改回旧值 + 换回旧 key 并重启；代码的会话头只对 `opencode.ai` 生效，回退不影响其它通道。
- **登记**：`config/ai/mall-ai-dev.yaml`、`docs/api/ai.md` 同步；旧 StepFun/ARK 的读数保留为历史，不再作为现值。

## D118(mall-ai 部署形态与进程看护定稿：当前形态 = venv + uvicorn、容器化暂缓；web 进程崩了不自动拉起，靠 /ready 探测告警 + 人工重启) 2026-12-08 用户决定容器化先不做、2026-12-11~12 用户裁决 A-P6 各项 ⇒ 2026-12-12 A-P7 落档

- **形态**：`mall-ai` 用 venv + uvicorn 跑在本机 `127.0.0.1:8000`，不注册 Nacos，网关写死地址转发（两条路由，见 D115）。容器化（原 A-P5）2026-12-08 用户决定先不实现，不进入当前顺序。
- **存活与就绪分开**：`/health` 只证明进程活着；`/ready` 回答"现在能不能干活"（配置已加载、断点存档目录可写、只读库 `SELECT 1`，各 1 秒超时；不查 Nacos / ES / Redis）。
- **看护结论**：`jobs/ops_supervisor.py` 只看护 detect / worker / workflow / health / ready_probe 五个后台作业，**不看护 web 进程**。web 进程崩了**不自动拉起**：`jobs/ops_ready_probe.py` 每 10 秒探一次 `/ready` 并写心跳，连续 3 次失败建系统类事件；恢复后只补恢复证据、不自动关单；重启由人按手册操作。
- **日志**：`mall.ai.log-ship.enabled` 打开后，日志经 Vector（TCP 4560）进搜索库的 `ops-logs-*` 索引，和 Java 侧同一条通路。
- **验收口径（2026-12-12 用户同意改写）**：A-P6 第 1 条"持续 3 分钟"按 **SSE 连接保持 3 分钟不断**算，诊断本身持续多久如实记录——新通道的模型更快，两次真实诊断只有 38 秒和 22 秒，不人为拖慢。那 190 秒的一枪是诊断结束后靠保活帧保持的连接，不是诊断进行中。
- **代价与翻案条件**：不自动拉起 ⇒ 从崩溃到有人重启之间，运维诊断不可用，网关和后台侧统一回 50301。当前是单机开发形态，接受。翻案条件 = 用户明确要求容器化，或当前形态满足不了部署、隔离、内存要求（恢复 A-P5 时补容器内的看护）。
- **没有做的**：真实前端页面的断线重连（用脚本带 `Last-Event-ID` 重放代替）；真实管理员登录触发诊断（建行用受控插入复刻）。
- **手册与读数**：[operations/mall-ai-service.md](operations/mall-ai-service.md)；一手读数在 `方案/01-统一任务栏.md` 的 A-P1 / A-P2 / A-P6 三项。

## D119(R 线缓存防护定稿：共享严格缓存组件 + 键分级 + 逻辑过期只交组件能力) 2026-12-12 用户八条拍板、2026-12-14~15 各批裁决 ⇒ 2026-12-15 R-P0~R-P8 落档

- **实例与状态键**：本机原生 Redis（共用实例）改为 `maxmemory 256mb`、`maxmemory-policy volatile-lru`、`appendonly yes`、`requirepass`（口令走 `MALL_REDIS_PASSWORD`，⛔ 不进仓库/对话）；别项目无 TTL 键淘汰不掉，256MB 是整实例硬约束。每个状态键都要做到「丢失或被淘汰也不出事」：订单号计数先按库里当天最大序号只升不降补种子再自增（`OrderSnSequence`），再以 `oms_order.order_sn` 唯一索引兜底；下单防重复加 `oms_order.submit_request_no` + 唯一索引（只覆盖带 `X-Mall-Order-Idem` 的客户端）；秒杀余量靠自愈并补判据；其余状态键后果写进 `docs/backend/cache-guard.md` §4 的结论表。
- **两个身份缓存**：后台用户与会员都迁到 `mall-common` 的 `StrictCacheClient`（键 `mall-dev:cache:<业务名>:<编号>`），统一信封 JSON 不写 Java 类名、重建锁 10 秒且脚本比对令牌、空值标记 60 秒、有效期 ±10% 抖动、带锁回源名额 32、`invalidateAfterCommit` 事务提交后失效。旧前缀 `mall-dev:ums:*` 自然过期，不做批量删除；只删本项目前缀，⛔ 不用 `FLUSH`。
- **旧类名存法收紧**：公共序列化只放行 `com.dev.mall.`；sa-token 的 Jackson 模板同样加白名单；权限路径表读写改 `StringRedisTemplate` 纯文本，发布时先后台重写再切网关；删 `RedisCacheManager`/`@EnableCaching` 与秒杀订单缓存，静态检查 + 阳性对照钉住。
- **逻辑过期（R-P6）只做组件能力、不接业务数据**：`CacheSpec.display` + `DisplayCacheValue` 展示标记；读旧值立刻返回并排一次后台刷新，固定 2 线程/队列 256、进程内去重 + Redis 刷新锁、写回版本比较、失效原子加版本号、物理过期默认 24 小时、`mall.cache.stale-enabled` 总开关；身份/权限/库存/订单/支付类规格调逻辑过期读取抛参数异常。
- **检索缓存（R-P7）**：`mall-ai/app/retrieval/cache.py` 同步与异步读取入口按查询键合并并发未命中（同一键只算一次；失败共享异常且登记清掉；不同键互不等待），仍为进程内缓存，不引 Redis。
- **内存告警（R-P8）**：后台指标快照 `MetricsSnapshotCollector` 增加 `redis.used_memory/maxmemory/utilization`（`INFO memory` + `CONFIG GET maxmemory`，缺失/异常报 `missing` 不冒充 0）；检测线新增 M4 `REDIS_MEMORY_HIGH`（`utilization > 0.7` 命中，=0.7 不误报，陈旧/缺项/上限为 0 失败关闭）。
- **代价与边界**：回源名额只限带锁回源，彻底堵严格路径的旧值写回仍需后续把版本守卫接入身份缓存；`invalidateAfterCommit` 只缩小竞态窗口；会员 `addIntegrationAndGrowth` 两表无事务维持现状；空值标记活体缺口由单测证明；逻辑过期未接业务数据；多实例时回源名额按进程各 32。
- **文档与证据**：现状见 `docs/backend/cache-guard.md`（R-P5 重写）；观测读数见 `docs/backend/observability.md` §8；变更单与 R-P4-1 事故见 `docs/operations/native-primary-docker-backup.md` §7；逐批判据/变异读数在 `方案/02-已完成项证据归档.md` 的 R-P0~R-P8 段。

## D120(商家=租户：共享库单 schema + `merchant_id` 判别；`merchant_id=0` 平台自营不建行) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：商家 = 租户（不是买家、不是平台）；采用共享库、单 schema、`merchant_id` 判别，不做分库/多部署/只加筛选框。平台自营用保留值 `merchant_id=0`，不建 `ums_merchant` 行，代码常量 `PLATFORM_MERCHANT_ID = 0L`；这样不依赖 MySQL `NO_AUTO_VALUE_ON_ZERO` 模式。
- **边界**：多租户的强制点在商家面接口的归属过滤（`@MerchantScoped` / 服务端取 `MerchantContext`）与 MT6 的负向 IT/静态扫描；请求体或查询参数自报的 `merchantId` 一律忽略。⛔ 不采用全局 SQL 重写拦截器。
- **落地**：表与字段草案见 `docs/database/schema-changes.md`「B-MT0 草案区」；隔离规则与接口清单见 `方案/商家维度与多租户/specs/接口清单与测试矩阵.md`。

## D121(父单+子单模型：父单 `oms_order` 是支付单位，子单 `oms_sub_order` 是履约/退款单位) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：买家一次支付对应 1 个父单；按商家拆出 N 个子单（`oms_sub_order`），每个商家一单；`oms_order_item.sub_order_id` 把明细挂到子单；`oms_order_return_apply` 增加 `sub_order_id`、`merchant_id`、`order_item_id`、`return_quantity` 与幂等请求号。父单继续跨商家，⛔ 不在 `oms_order` 加 `merchant_id`。
- **金额**：父单六项金额（商品额/运费/促销/券/积分/实付）不变；子单六项之和逐分等于父单六项；运费与平台券的分摊规则、尾差吸收规则唯一落点见 `方案/商家维度与多租户/specs/金额分摊规格.md`。
- **状态**：子单状态是真源，父单状态由 `deriveParentStatus(subs)` 投影（业务上支付后三态：进行中/已完成/已关闭；落库沿用 `oms_order.status` 现有数值）；合法组合、转换表、履约/取消/售后阻断见 `方案/商家维度与多租户/specs/状态投影规格.md`。
- **支付与退款**：支付回调入口仍按父单；支付成功后全部子单 0→1、库存只扣一次；退款按子单/订单明细/退货数量，累计上限 = 已成功 + 处理中退款；幂等绑定售后单或退款请求号（不绑定子单）。券/积分/成长值处理与失败记录规则见 `金额分摊规格.md` §5。

## D122(存量订单回填 `legacy=1` 子单，不保留永久父单-only 分叉；报表单列) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：每个存量 `oms_order` 回填 1 条 `oms_sub_order`：`merchant_id=0`、`legacy=1`、状态按父单映射、六项金额取父单；`oms_order_item.sub_order_id` 回填到该子单；售后单回填 `sub_order_id/merchant_id/order_item_id/return_quantity/refund_request_no`。全部回填 SQL 必须幂等（`WHERE NOT EXISTS` / `LEFT JOIN ... IS NULL`）。
- **兼容**：`legacy=1` 子单及存量订单退款继续走旧父单路径，新代码对 `legacy=1` 子单不得走按子单退款的新路径；已发生子单退款（新路径）的订单禁止退回父单-only 退款路径。切换步骤、校验与回滚条件见 `方案/商家维度与多租户/specs/迁移与切换规格.md`。

## D123(商家账号独立表 `ums_merchant_user` + 独立登录态 `StpMerchantUtil`) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：新增 `ums_merchant`（商家主数据，`status` 0待审核/1正常/2禁用）与 `ums_merchant_user`（账号，`role` OWNER/OPERATOR），⛔ 不复用 `ums_admin`。商家登录态为 Sa-Token 多账号体系的独立 loginType `merchantLogin`（`StpMerchantUtil`）；平台管理员继续用现有 `StpUtil`；商家令牌访问平台接口 403，平台令牌访问商家接口 403。
- **菜单**：商家菜单用后端 `ums_menu.realm`（默认 `platform`，商家菜单 `merchant`），不建前端静态树；第一版不做店铺主页、不做平台代商家操作。
- **接口契约**：`/mall-merchant/**` 网关新路由（StripPrefix=1 → mall-admin），服务内路径 `/merchant/**`；平台面 `/mall-admin/merchant/**` 沿用现有 admin 路由；未登录/失效/禁用 401，非本商家资源一律 404，平台管理员不受限。逐接口清单见 `方案/商家维度与多租户/specs/接口清单与测试矩阵.md`。

## D124(售后归属：商家处理自己子单的售后、拒绝后转平台仲裁；时限 48 小时可配置，第一版不做自动超时退款) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：售后单带 `sub_order_id` 与 `merchant_id` 快照；会员按订单明细和退货数量发起；商家（归属自己的子单）可审核通过/拒绝/确认收货/发起退款，平台管理员可看全部并仲裁（商家自行审核售后，平台可仲裁；第一版不做平台代商家操作）。商家拒绝后，会员可转平台仲裁；仲裁时限 48 小时可配置，第一版不做自动超时退款（超时只进入人工/平台列表）。
- **权限**：商家 A 访问 B 的售后按资源不属于当前商家返回 404；平台管理员不受限；售后/退款执行入口与归属过滤落点见接口清单。

## D125(平台券先用；第一版不做商家券与商家秒杀) 2026-12-06 用户令「按推荐默认」、2026-12-15 用户按建议裁定 ⇒ 2026-12-15 B-MT0 落档

- **口径**：第一版券只支持平台券，`sms_coupon`/`sms_coupon_history` 不加 `merchant_id`，商家券与商家秒杀放后续单独立项；平台券按各子单商品实付比例分摊，尾差按子单号升序吸收；平台券补贴由平台承担（不扣商家结算）。部分退款不返还整张券，整单全退只返一次；返回动作条件更新幂等，失败落可重试失败记录。
- **与现有链路关系**：现有整单下单/退款路径（开关关闭、`legacy=1` 订单）保持原行为；开关打开的新拆单路径按 `方案/商家维度与多租户/specs/金额分摊规格.md` 的券分摊与退款规则执行。未来结算输入沿用 `方案/商家维度与多租户/specs/结算输入说明.md`，第一版不做真实商家结算（归 MT9）。

## D126(B-MT1 商家面鉴权落地：独立 loginType + 每次请求复查商家/账号状态 + 禁用吊销会话 + 跨面 403 服务/网关两层) 2026-12-15 B-MT1 落码

- **登录态**：`StpMerchantUtil` 用独立 loginType `merchantLogin`（`StpLogicJwtForSimple`），会话里存 `MerchantContext.Identity`（含 merchantId/merchantUserId/role）；登录归属只从 `ums_merchant_user.merchant_id` 反查，忽略请求体/查询参数自报的 merchantId。密码 BCrypt 校验，商家状态必须为 1（正常）、账号状态为 1 才能登录；失败回真 HTTP 401（`MERCHANT_UNAUTHENTICATED` / `MERCHANT_DISABLED`）。
- **请求隔离**：`MerchantAuthInterceptor` 作用于服务内 `/merchant/**`（排除 `/merchant/login`）；通过后写 `MerchantContext`，请求结束清理。每次请求都回查数据库里的商家/账号状态（即便会话未吊销、状态被别的路径改了也会 401 `MERCHANT_DISABLED`）；平台禁用商家时同时吊销该商家所有账号的商家令牌——状态复查是变异证明要钉的守卫（摘掉后禁用商家仍能访问，测试红）。
- **跨面拒绝**：平台拦截器排除 `/merchant/**` 并用 `StpUtil` 守 `/admin/**`；商家令牌打平台面回 403 `MERCHANT_REALM_FORBIDDEN`，平台令牌打商家面回 403；网关 `SaTokenConfig` 对 `/mall-admin/**` 与 `/mall-merchant/**` 做同样跨面判定（两层一致）。
- **路径与菜单**：服务内商家面 `/merchant/**`，网关 `/mall-merchant/**`（StripPrefix=1，登录口进白名单）；平台商家管理网关外部 `/mall-admin/merchant/**` 经独立路由 RewritePath 到服务内 `/admin/merchant/**`（避免与 `/merchant/**` 撞车）。菜单用 `ums_menu.realm`（默认 platform，商家查询固定 `realm='merchant'`，MT1 已随 `document/sql/upgrade-merchant-mt1.sql` 建列）。
- **表**：`ums_merchant`、`ums_merchant_user` 两表与 `ums_menu.realm` 按 D92 四步执行（schema-changes 第 43 行；备份 `H:\mall-cloud-backup\daily\2026-12-15\mall-native-before-mt1-merchant-20261215-224520.sql`，1,588,307 B）。契约见 `docs/api/merchant.yaml`，拒绝码见 `docs/api/error-codes.md` §F。

## D127(B-MT2 商品与库存加商家：merchant_id 归属隔离 + 换商家保护 + 门户/搜索店名) 2026-12-16 B-MT2 落码

- **数据**：`pms_product` 加 `merchant_id bigint NOT NULL DEFAULT 0` + `idx_merchant_status(merchant_id,publish_status)`；`pms_sku_stock` 不加列、只加 `idx_product_id(product_id)`；`document/sql/mall.sql` 同步列、索引与 38 条种子 INSERT 的默认值 0；现有库按 D92 执行 `document/sql/upgrade-merchant-mt2.sql`（schema-changes 第 44 行，备份 1,591,386 B）。
- **商家隔离**：`/merchant/product/**` 与 `/merchant/sku/**` 的归属统一走 `PmsProductDao.listOwnedProductIds` 的 `merchant_id = ?` SQL 条件（单条/批量混入他人 id 整批 404）；`MerchantHttpStatusAdvice` 把商家前缀的 body code 落成真 HTTP 状态（401/403/404/409）。商家创建强制取上下文 merchantId（忽略 body 自报）；商家更新不得改 merchantId（403 `MERCHANT_FORBIDDEN`）；`/merchant/minio/upload` 对象 key 固定 `merchant/{merchantId}/` 前缀。平台管理员 `/product/**`、`/sku/**` 不受限，创建可显式指定 merchantId。
- **换商家保护**：平台修改 `pms_product.merchant_id` 前检查有效购物车（未删除且 quantity>0）与在途订单（父单 delete_status=0 且 status ∈ {0,1,2}），命中返回 409 `PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED` 且不改库；完成/关闭订单不阻断。
- **展示与搜索**：门户 `PmsProduct` 返回 `merchantId/merchantName`（merchant_id=0 显示「平台自营」）；搜索 `EsProduct` 加 `merchantId/merchantName`，`EsProductDao.xml` 左连接 `ums_merchant` 取店名。
- **验证**：MerchantProductIT 6/6、PortalProductMerchantIT 2/2、SearchEsChainIT 店名用例 1/1 与既有导入用例 1/1；回归 AdminAuthGuardIT 9/9、ProductDeletePaidOrderGateIT 6/6、ProductUpdateGuardIT 4/4、SkuDeleteGuardIT 3/3、SkuStockLockGuardIT 7/7、PortalSearchFaceIT 5/5；变异摘掉 `listOwnedProductIds` 的 merchant_id 条件 ⇒ 越权用例红、逐字还原后 6/6 绿；门禁 952 持平；`mall-ai` pytest 1376 照引。

## D128(B-MT3 购物车与结算按商家分组：购物车行存商品归属快照 + 结算前重校验归属 + 分组小计券前口径) 2026-12-16 B-MT3 落码

- **拍板**：① `oms_cart_item.merchant_id` 只作加购时从 `pms_product.merchant_id` 取的服务端快照，客户端提交的 `merchantId` 无条件覆盖（延续 P-25 服务端快照口径）；② 购物车分组 `GET /cart/grouped` 返回 `groups[{merchantId,merchantName,items,subtotal}]` + `totalSubtotal`，`subtotal` 统一为「券前小计 = 商品额 − 活动优惠」，结算确认与试算同口径（组内再给 coupon/integration/payAmount，明细给行合计 couponAmount，承接 MT4 子单分摊）；③ 结算入口（`generateConfirmOrder` / `calcAmount` / `generateOrder`）在算钱前重新读取商品当前 `merchant_id` 与购物车快照比对，不一致抛 `ORDER_MERCHANT_CHANGED`（body code 409）并整单拒绝，不沿用旧快照下单；④ 旧 `/cart/list`、`/cart/list/promotion` 与 `generateConfirmOrder` 既有顶层形状保留，只新增字段。
- **代价/边界**：分组依据是快照，商品被改归属后购物车页仍显示旧组，直到结算被拒并提示刷新（合并加购不刷新旧行快照，需删行重加/刷新）；正常换商家路径仍由 MT2 的「有有效购物车禁止换商家」先挡；店铺名按分组缓存查询 `ums_merchant`，查不到展示「未知商家」；第一版父单运费默认 0，组 `freightAmount` 恒 0，按商家运费分摊随 MT4 子单落地。拒单/事务异常时释放 pending 幂等占位（`OrderSubmitIdempotentGuard.releaseClaim:87`，Lua 比较并删除，已写首单 id 的键不动），避免用户 120 秒内同键重试被「正在处理中」误拦。
- **落地**：`mall-mbg` `OmsCartItem.merchantId` + `OmsCartItemMapper.xml` 全语句列；`mall-portal` `OmsCartItemServiceImpl.applyServerSnapshot:183` / `listGrouped:212`、`OmsPortalOrderServiceImpl.assertMerchantUnchanged:1503` / `buildSettlementGroups:1527`、`OmsCartItemController:59`；`mall-common` `MerchantErrorCode.ORDER_MERCHANT_CHANGED:21`；DDL `document/sql/upgrade-merchant-mt3.sql`（schema-changes #45）。

## D129(B-MT4 下单拆单与子单履约落地：1 父+N 子、六项守恒、父单状态投影、子单履约与整父单取消) 2026-12-16 B-MT4 落码

- **拍板**：① 新表 `oms_sub_order` 存子单，`oms_order_item.sub_order_id` 归属；一次下单 1 父单 + N 子单（按购物车商家快照分组），`legacy=0` 为新订单子单、未来 `legacy=1` 留给存量回填；子单号 `父单号-19位零填充商户id`，保证尾差吸收按子单号升序与商户 id 升序一致。② 六项金额守恒：子单商品额/运费/促销/券/积分/实付之和逐项等于父单（折扣恒 0）；平台券先按子单券前商品实付权重分到子单、再按明细权重分到明细，尾差固定升序逐分吸收；运费分摊按 §2.4 落地（父单运费当前恒 0）；守恒断言不全则整笔回滚。③ 父单状态不独立维护，由 `ParentOrderStatusProjector.derive` 按 §3.1 投影（含 55 行合法组合与 4/5 同类）；每次子单状态变化同事务重算父单，非法组合回滚；`confirm_status` 仅父单投影 3 时置 1。④ 支付成功把全部新子单 0→1；支付前只允许整父单取消（含超时），父单 CAS 0→4 后全部新子单 0→4、库存仍按原整父单逐 SKU 释放一次；⛔ 不提供单独取消子单。⑤ 发货按子单 CAS 1→2（商家只能改自己子单，非本商家 404，状态冲突 409 `SUB_ORDER_STATUS_CONFLICT`；平台管理员可代发货）；会员按子单确认收货 CAS 2→3并重算父单；旧 `confirmReceiveOrder` 仅存量订单（无 `legacy=0` 子单）兼容；自动确认收货按子单扫描并排除有处理中售后的子单（只跳过该子单，不影响兄弟子单与旧父单路径）。⑥ 开关 `mall.merchant.enabled` 默认 `true`，置 `false` 只建父单不建子单作为回退。
- **代价/边界**：`oms_order_item.coupon_amount` 为单件 decimal(10,2)，当行券额无法被数量整除时按单件四舍五入写回，子单层守恒以子单分摊额为准（如规格 §6 的 C 行 qty3 单价分摊 2.35；单件×数量与行分摊额差异不超过数量×0.5 分，规格 §2.3/§3 已同步）；零权重子单/商品不承接尾差、单件实付不得为负（`planSplit` 抛 `ApiException` 整笔回滚）、拆单新路径商品价/促销/积分/券单件额先按分位对齐、支付入账前校验 Σ 子单实付=父单实付；`legacy=1` 回填与旧退款路径分离留 MT8；父单运费分摊算法已实现但当前父单运费默认 0；自动确认售后阻断在 MT4 用 `order_id+product_id` 关联子单明细（MT5 加 `sub_order_id` 后收口到直接过滤）。旧父单级 `/order/update/delivery` 与自动确认 SQL 均排除存在 `legacy=0` 子单的新订单，避免绕过子单状态。
- **落地**：`mall-common` `MerchantAmountAllocator`/`ParentOrderStatusProjector`/`MerchantErrorCode.SUB_ORDER_STATUS_CONFLICT`；`mall-mbg` `OmsSubOrder`+mapper XML、`OmsOrderItem.subOrderId`；`mall-portal` `OrderSplitService:69/249/317/335/395/410/428`、`OmsPortalOrderServiceImpl:276/400/594/659/728/951/985/1030`、`OmsPortalOrderController:126`；`mall-admin` `MerchantSubOrderController:26`/`MerchantSubOrderServiceImpl`/`OmsOrderController:46`；DDL `document/sql/upgrade-merchant-mt4.sql`（schema-changes #46）。

## D130(B-MT5 支付、售后与退款按子单落地：明细+数量退款、累计额度与幂等、券/积分/成长值副作用失败账、商家售后与平台仲裁) 2026-12-17 B-MT5 落码

- **拍板**：① 售后申请按 `order_item_id` 关联明细，服务端从明细所属子单推导 `sub_order_id` 与 `merchant_id` 快照（忽略请求体自报）；按 `return_quantity`（兼容旧 `productCount`）乘明细单件 `real_amount` 计退款金额，存量无子单/旧明细走旧父单路径。② 累计额度校验放在 `mall-common` `RefundQuotaGuard`：明细行上限 = 单件实付 × 购买数量、子单上限 = 子单商品实付（`total_amount − promotion_amount − coupon_amount − integration_amount`），统计同明细/同子单「非拒绝（已成功 + 处理中）」累计额与数量；创建售后与退款执行前各校验一次，失败 `RETURN_APPLY_OVER_REFUND`；同内容 `refund_request_no` 幂等返回成功，异内容 `RETURN_APPLY_DUPLICATE_REQUEST`；同一售后单退款沿用 `bindRefundTrade` 条件更新 + 通道幂等键，只允许抢到幂等号的一方调通道。③ 券/积分/成长值在子单新路径按「累计退款 / 订单实付」比例处理：抵扣积分 `use_integration` 按累计目标退回（`REFUND_POINTS_RETURN=5`）；赠送积分/成长值按累计目标分别冲销、允许负余额；部分退款不返券，整父单全部明细全部数量均成功退款才调用条件更新退券一次；失败不阻断退款，落 `oms_refund_side_effect_fail_log`（四类 effect，唯一键 apply+effect）并支持后台按条/批量重试，重试成功置 `status=1` 写 `replay_time`。④ 子单 `refund_status` 由售后与成功退款累计投影（1 处理中 / 2 部分退 / 3 全部退 / 4 拒绝），退款不重算父单状态；自动确认收货堵售后改用 `sub_order_id` 直接过滤（旧售后无 `sub_order_id` 时按商品回退）。⑤ 商家面 M5-01~M5-04 `/merchant/return-apply/**` 归属只认 `MerchantContext`（列表按 `merchant_id` SQL 过滤、详情/更新/退款非本商家 404、更新 `WHERE id+merchant_id+status IN 合法来源`、退款归属校验后才经 Feign 转 portal）；平台 A5-01 列表/详情带子单/退款字段，A5-02 `POST /returnApply/{id}/arbitrate` 仅允许状态 3 + 已申诉 + 未超时（默认 48h `mall.merchant.return-appeal-hours`），通过置状态 2 并触发退款，驳回写 `REJECT`；会员 P5-05 `POST /returnApply/{id}/appeal` 仅本人已拒绝且未超时，幂等。⑥ 失败账后台查/重试经内部接口 `/internal/returnApply/side-effect-fail/list|{id}/retry`，admin 对应 `/returnApply/side-effect-fail/**`。
- **代价/边界**：`oms_order_return_apply` 在草案 5 列外补 `appeal_time` 与 `arbitrate_result` 两列支撑申诉/仲裁（随 MT5 行 47 一起执行，schema-changes 已记）；`oms_refund_side_effect_fail_log` 新建 11 列表；`document/sql/mall.sql` 同步 21 条存量售后 INSERT 默认值，`oms_refund_side_effect_fail_log` 表加入夹具（portal/admin/search 表数 106/109/82）。子单 `refund_status` 在累计算法上以成功退款金额 ≥ 子单商品实付判全部退；当前父单运费恒 0，未单独做运费随最后一次退款退还分支（留待真实运费落地批次）。存量订单（无子单）退款、旧券/旧积分冲销保持原路径（`RefundChannelLocalIT` 等回归绿）；失败重试按 apply 的累计成功退款次序重算增量，可重入不重复。商家面返回新增 `merchant` 错误码与 HTTP 状态映射沿用 `MerchantHttpStatusAdvice`。
- **审查修复（提交 `d10219b2`）**：平台仲裁去掉本地事务包裹并先提交状态（`arbitrateCas` 条件 `status=3 + appeal_time 非空 + arbitrate_result 为空`）再 Feign 调 portal 退款，驳回写回 `status=3/REJECT`；平台审核/删除、退款失败、退款副作用异常后都刷新子单 `refund_status`；失败账重试先原子抢占 `status 0→3`（成功 3→1、失败 3→0 累加 attempts），并发重试只执行一次副作用；创建售后前对同子单/同明细 `SELECT ... FOR UPDATE` 串行化并让 `selectByRefundRequestNo` 加锁，唯一键冲突兜底按同内容幂等返回/异内容 `RETURN_APPLY_DUPLICATE_REQUEST`；商家面非法来源状态返回 409 `RETURN_APPLY_STATUS_CONFLICT`。审查遗留的已知边界：当前父单运费恒 0，未启用「最后一次退款退运费」分支；`real_amount × quantity` 与子单商品实付的 MT4 分位尾差沿用已知舍入边界（规格 §2.3/§3）。
- **落地**：`mall-common` `RefundQuotaGuard`/`MerchantErrorCode` 四个新码 + `RefundQuotaGuardTest` 5/5；`mall-mbg` `OmsOrderReturnApply` 新列/退款列、`OmsSubOrderMapper.refreshRefundStatus`、`OmsRefundSideEffectFailLog` 模型/Mapper；`mall-portal` `OmsPortalOrderReturnApplyServiceImpl`（创建/额度/请求号/申诉）、`RefundSideEffectService`（四类副作用 + 失败账 + 重试）、`AlipayRefundServiceImpl`（子单路径执行前额度复核、legacy 分流）、内部副作用接口；`mall-admin` `MerchantReturnApplyController`/`OmsOrderReturnApplyServiceImpl` 新增商家方法/仲裁/失败账接口与 `PortalRefundClient`；DDL `document/sql/upgrade-merchant-mt5.sql`（schema-changes #47）；集成测试 `OrderRefundBySubOrderIT` 4/4、`RefundSideEffectFailIT` 2/2、`MerchantReturnApplyIT` 3/3、旧退款/门户回归 `ExecuteApprovedRefundStubIT` 4/4 + `RefundChannelLocalIT` 10/10 + `RefundStatusRepairIT` 4/4 + `PortalReadEndpointsIT` 8/8 + `OmsReturnApplyGuardIT` 8/8、MT4 拆单回归 `OrderSplitLifecycleIT` 8/8；三发变异（摘子单退款状态投影 / 摘额度守卫 / 跳过副作用）均红后逐字还原；门禁 977 全绿。

## D131(B-MT6 权限与数据隔离加固：@MerchantScoped 真闸门 + 清单静态扫描阳性对照 + 商家操作审计表) 2026-12-17 B-MT6 落码

- **拍板**：① `@MerchantScoped` 全面生效——`MerchantAuthInterceptor` 入口核对方法/类注解，缺声明 500 `MERCHANT_SCOPE_MISSING`、误标 `@PlatformOnly` 按跨面 403；`MerchantScopeContract` 启动期扫描全部 `/merchant/**`（公开 `POST /merchant/login` 豁免）与 `/admin/merchant/**`，缺注解抛 `IllegalStateException` 让启动/测试上下文失败；平台商家管理接口显式标 `@PlatformOnly`。② 静态闸 `MerchantScopeScanTest` 以 `方案/商家维度与多租户/specs/接口清单与测试矩阵.md` §2 的 22 条商家面接口为输入，清单↔源码双向核对，要求每个 handler 带 `@MerchantScoped` 且方法体取 `MerchantContext.require()`（三个委托白名单：`MerchantAuthController#logout`、`#menus`、`MerchantMinioController#upload` 委托 `uploadForMerchant`）；阳性对照用内存夹具证明缺注解 / 不取上下文 / 清单外新增都会被报出。③ 商家操作审计落新表 `ums_merchant_audit_log`（8 列：`merchant_id`/`operator_user_id`/`operator_username`/`action`/`target_id`/`http_status`/`create_time` + 主键；`idx_merchant_create(merchant_id,create_time)`、`idx_create(create_time)`），由 `MerchantAuditInterceptor` 在商家面每个非 GET 写请求结束后同步旁路落一行（含失败 4xx/5xx 越权尝试；写失败只告警不阻断业务）；`action=控制器简名#方法名`，`target_id` 取路径变量与批量 `ids`（截断 255）。平台只读口 `GET /admin/merchant/audit`（`@PlatformOnly`）按商家/操作人/动作/对象 id 分页查询。④ 商家面不新增导出接口：所有 `/merchant/**` 由清单双向核对穷举，未登记路径（如 `/merchant/product/export`）实测 404；异步 ES 刷新只对当前商家商品调用 `refreshAfterCommit`（`MerchantIsolationIT` 断言）；上传对象 key 固定当前商家前缀；商家令牌打平台搜索/管理/审计口一律 403。⑤ 新表按 D92 四步执行：schema-changes #48，备份 1,599,123 B，对象 110→111（109 表+2 视图），`ums_merchant_audit_log` 8 列 / 0 行，数据指纹不变。
- **代价/边界**：审计是同步旁路插入（请求完成后的 `afterCompletion`，不包在业务事务里），高并发下每个写请求多一次短 insert；表随写操作增长，无归档/清理；审计不存请求体/响应体与凭据原文。`merchantId` 只信商家令牌上下文，请求体/查询参数自报值被忽略；`@PlatformOnly` 先按跨面 403 判，商家面若误标会让该接口对商家自身 403。静态闸委托白名单三条由扫描测试显式维护，新增豁免必须改测试并写理由；`/admin/merchant/audit` 的 `pageSize` 未做 1~100 入参守卫（平台只读口，按现状与既有平台列表同形）。
- **落地**：`mall-common` `annotation/PlatformOnly.java`（新）；`mall-admin` `component/MerchantScopeContract.java`（新）、`component/MerchantAuthInterceptor.java`（改：注解校验/PlatformOnly 拒绝）、`component/MerchantAuditInterceptor.java`（新）、`service/MerchantAuditService.java` + `impl/MerchantAuditServiceImpl.java`（新）、`dao/MerchantAuditDao.java` + `resources/dao/MerchantAuditDao.xml`（新）、`dto/MerchantAuditLog.java`（新）、`controller/PlatformMerchantController.java`（`@PlatformOnly` + `GET /admin/merchant/audit`）、`config/MerchantAuthWebConfig.java`（注册审计拦截器）；DDL `document/sql/upgrade-merchant-mt6.sql`（schema-changes #48）；测试夹具三处表数同步（`AdminItMiddleware` 109→110、`MallMysqlContainer` 106→107、`SearchItMiddleware` 82→83，均挂 `upgrade-merchant-mt6.sql`）；`MerchantScopeScanTest` 4/4、`MerchantIsolationIT` 3/3、`MerchantAuthIT`/`MerchantProductIT`/`MerchantSubOrderIT`/`MerchantReturnApplyIT` 回归 21/21；变异摘 `MerchantProductServiceImpl.requireOwned` 归属数量校验 → `MerchantIsolationIT` 对应断言 404→200 红、逐字还原复绿；门禁 981 全绿（common 95 + admin 448 + search 48 + portal 364 + gateway 26）。

## D132(B-MT9 结算模型与余额账本：子单完成即入账 + 月结单按入账月汇总 + 负余额兜底) 2026-12-19 设计定稿、B-MT9-1 落码

- **拍板**：① 子单到可结算时点（`status=3` 且无处理中售后/在途退款，`merchant_id>0`、`legacy=0`）即写结算行并入账商家可提现余额；平台自营（`merchant_id=0`）与 `legacy=1` 永不结算；不按父单 `delete_status` 过滤。② 余额变动全部写 `oms_merchant_balance_ledger`（`biz_no` 唯一幂等：`SETTLE:{subOrderId}` / `REFUND:{applyId}` / `WITHDRAW_APPLY|CANCEL|REJECT|PAYOUT:{withdrawalId}`），余额恒等式 `available+frozen = total_settled − total_reversed − total_withdrawn`；冲减可把 `available` 扣成负数=欠款，新申请提现要求 `available>0` 且 `amount≤available`。③ 月结单按账本 `create_time` 自然月汇总（只生成已结束月份），时间统一数据库 `NOW()`；发票只做平台向商家开具佣金/服务费发票的申请与登记，买家商品发票不做。④ 扫描在 `mall-admin`：`SettlementScheduleConfig`（`@EnableScheduling` + 调度池 2）+ `SettlementSweepTask`（默认 60s、initialDelay 15s；`mall.settlement.sweep.enabled` 默认 false，dev/prod 开；按 id 游标分批默认 200，取满推进游标/未满回绕，单条失败记日志不挡后面）+ 平台手动触发 P9-06；`configured=0` 时扫描不结算、手动触发 409 `SETTLEMENT_CONFIG_NOT_INITIALIZED`。⑤ 历史补算：首次开扫描对全部可结算历史子单幂等补算（用当时有效费率快照），上线前只读核对候选数量/金额。⑥ 已结算后新开售后不预扣，终态退款成功按实际净额冲减、拒绝不变；结算行 `status`：1 已结算 / 2 已全额冲回 / 3 无可结算金额。
- **代价/边界**：结算/冲减只新增行，不改订单/售后/子单表（退款运费列只由退款执行阶段写）；扫描延迟至多一个间隔；退款冲减可造成负余额，后续结算自动抵扣；月结单按入账时间而非下单/完成时间归月。
- **落地（B-MT9-1）**：DDL `document/sql/upgrade-merchant-mt9-settlement.sql`（9 表 + `ums_merchant` 2 列）与 `upgrade-merchant-mt9-return-freight.sql`（`oms_order_return_apply.freight_refund_amount` 1 列）按 D92 四步执行（schema-changes #51/#52；备份 `H:\mall-cloud-backup\daily\2026-12-19\mall-native-before-mt9-settlement-20261219-192509.sql` 1,685,427 B / SHA-256 `d639c1e9…afd0002a74` / 109 CREATE TABLE；对象 109→118，既有表行数与关键列 md5 零差异，9 新表 0 行）；`mall-mbg` 9 模型/Mapper + `OmsOrderReturnApply` 运费列；`mall-common` `MerchantErrorCode` 两码；`mall-admin` `PlatformSettlementConfigController` + `MerchantSettlementConfigServiceImpl` + 4 DTO；夹具 admin 110→119（+9）、portal 107 不变；`MerchantSettlementConfigIT` 6/6；门禁 1041 持平（common 95 + admin 508 + search 48 + portal 364 + gateway 26）。

- **落地（B-MT9-2b，提交 `20267ec3`）**：`MerchantSettlementCalculator` + `MerchantSettlementEngine` + `MerchantSettlementSweepService` + `SettlementScheduleConfig`/`SettlementSweepTask` + `PlatformSettlementController` P9-06 + `SettlementErrorCode.SETTLEMENT_CONFIG_NOT_INITIALIZED`（409）；`MerchantSettlementDao` 游标双批 200/上限 1000、单条失败跳过、取满推进/未满回绕；`MerchantSettlementCalculatorTest` 6/6、`MerchantSettlementIT` 6/6、门禁 1048（common 96 + admin 514 + search 48 + portal 364 + gateway 26）；`docs/backend/settlement.md` 新建。

## D133(佣金/平台服务费基数、费率覆盖与舍入冲减) 2026-12-19 B-MT9-1 落码

- **拍板**：① 计佣基数 = 子单商品额 − 子单促销（不含运费）；② 费率来源 = 全局默认 + 单商家覆盖（`ums_merchant.commission_rate`/`service_fee_rate`，NULL=继承全局）；校验 `0≤rate≤1`（scale 4）且**生效两费率之和 ≤ 1**；改全局默认时复核全部设了覆盖的商家，任一越界整次拒绝（不截断、不部分生效）；单商家可只设一个费率，字段缺省=不改、`clearCommissionRate`/`clearServiceFeeRate` 布尔=清覆盖（普通 null 分不清“没传/传 null”）；每次成功修改写 `oms_merchant_rate_log`（全局 `merchant_id=0`；记生效费率、操作人取 `STP_ADMIN_INFO` 用户名、备注）。③ 首次配置守卫：`oms_settlement_config.configured` 默认 0，P9-02 首次保存置 1 前不结算；费率变更只影响之后结算，结算行快照费率。④ 舍入 `HALF_UP` 2 位：`commission = round(rate × 基数)`；`service_fee = min(round(fee_rate × 基数), max(0, 基数 − commission))`；退款冲减按累计目标差额并设 delta 0 下限与 `gross_a` 上限，`net_reversal ≥ 0`，冲减封顶原佣金/服务费；`settled_net` 永不为负。
- **落地（B-MT9-1）**：P9-01~P9-05（`GET/PUT /admin/merchant/settlement/config`、`GET/PUT /rate/{merchantId}`、`GET /rate-history`），`SettlementConfigParam/View`、`MerchantRateParam/View` DTO；`MerchantSettlementConfigIT` 6/6（默认行自动创建、非法值 400、改全局复核、覆盖语义、历史分页、401/403）；`docs/api/merchant.yaml` 与 `docs/api/error-codes.md` §F 两码同步。
- **代价/边界**：改费率不追溯已结算子单；空 PUT 不改不记日志；平台面校验失败与状态冲突走 body code（HTTP 仍 200）。

## D134(整子单全退运费：退款执行时复核补记，不改创建阶段) 2026-12-19 设计定稿、B-MT9-1 落列

- **拍板**：① 创建售后时 `return_amount` 仍只算商品金额、`freight_refund_amount` 落 0，创建阶段额度校验不变；② 退款执行时（`AlipayRefundServiceImpl.refund`，排在 `validateNewPathQuota` 与 `bindRefundTrade` 之前）锁子单复核：本次 `freight_refund_amount=0` 且无其他非拒绝申请带运费 > 0、其他非拒绝申请 `refund_status` 都已等于 1、全部非拒绝申请（含本次）按明细的 `return_quantity` 合计等于该子单全部明细 `product_quantity`、`sub_order.freight_amount>0` 才补记 `return_amount += sub_order.freight_amount` 与 `freight_refund_amount = sub_order.freight_amount`（条件更新 `WHERE id=? AND freight_refund_amount=0`），再重读上下文；③ `RefundQuotaGuard` 改“商品金额 / 含运费金额”双入参重载（明细上限只算商品、子单上限 = 商品金额 + 本笔运费），`RefundContext`/`selectRefundContext` 带 `freightRefundAmount`，积分/成长值比例基数 = `return_amount − freight_refund_amount`；④ 被拒绝申请不计入全退判定，拒绝后仲裁通过重新复核；已绑定后金额冻结不回头补；包邮（运费 0）无变化。
- **落地（B-MT9-1）**：`oms_order_return_apply.freight_refund_amount` 列已按 D92 执行（schema-changes #52；默认 0，既有 26 行业务列指纹不变）；`OmsOrderReturnApply` model 与 `OmsOrderReturnApplyMapper.xml` 全语句同步（顺带修复 `insertSelective` 既有错位的新列 values 块）；门户夹具挂 `upgrade-merchant-mt9-return-freight.sql`（表数 107 不变）。退款执行复核代码见 B-MT9-2a（提交 `7afe87fb`）：`SubOrderFreightRefundService` 短事务锁子单复核补记、`RefundQuotaGuard` 双金额重载、积分/成长值比例去运费；`SubOrderFullRefundFreightIT` 6/6、退款回归 25/25、`LegacyBackfilledOrderIT` 3/3、门禁 1042。
- **代价/边界**：最后一笔先按商品金额绑定后其他申请才成功、或其他申请退款失败且不再重试 ⇒ 运费不自动退，由平台按“运费补退”人工处理，不在自动链路改已绑定金额。

## D135(提现状态机、打款通道与发票范围) 2026-12-19 设计定稿、B-MT9-1 落表

- **拍板**：① 提现状态 0 待审核 / 1 审核通过待打款 / 2 已打款 / 3 已拒绝 / 4 已取消；申请冻结（`available−=X`、`frozen+=X`）、取消或拒绝解冻、打款扣冻结（`frozen−=X`、`total_withdrawn+=X`）；申请幂等 `request_no`（同商家同号同金额返回已有申请、异金额 409 `WITHDRAWAL_DUPLICATE_REQUEST`）；状态流转 CAS，冲突 409 `WITHDRAWAL_STATUS_CONFLICT`；打款幂等（状态已 2 直接返回，不重复扣/不重复调通道）。② 打款只校验状态=1 与 `frozen_amount ≥ amount`，**不校验 `available_amount`**——审核后余额被退款冲成负数仍照常打款，欠款留负余额后续抵扣；新申请提现才要求 `available>0` 且 `amount≤available` 且 `amount≥min_withdrawal_amount`。③ 打款落地 = 平台财务线下转账 + 后台登记凭证（`offline` 必须带 `voucher`）；另留 `PayoutChannel` 接口 + `LocalStubPayoutChannel`（`mall.settlement.payout.channel=local` 时装配，日志标「【通道未验】」，`queryPaid` 本项不做）；真支付宝转账适配器本项不写（凭据不配）；单号撞唯一键重试最多 3 次。④ 发票只做平台向商家开具佣金/服务费发票的申请与登记：`invoice_type=COMMISSION_SERVICE_FEE`，金额取月结单 `net_service_charge`（≤0 不可开），状态 0 待开票 / 1 已开票 / 2 已拒绝；买家商品发票不做。
- **落地（B-MT9-1）**：`oms_merchant_withdrawal`、`oms_merchant_invoice` 及提现/余额/账本/结算/冲减/月结单/费率记录/配置共 9 张表已建（schema-changes #51，0 行）；提现与发票接口见 B-MT9-3/B-MT9-4。
- **代价/边界**：本地模拟通道不代表真实打款；线下打款需平台人工核验凭证；发票登记不含税控系统对接。

## D136(月结单口径与发票申请并发：账本归月、已结束月份、月结单锁行串行化) 2026-12-19 B-MT9-4 落码

- **拍板**：① 月结单按 `oms_merchant_balance_ledger.create_time` 归自然月（数据库 `NOW()` 时钟），`opening_* = create_time < start` 累计、`closing_* = opening + 当月变动`；只允许生成 `month < 当前数据库月`，未结束月份 409 `STATEMENT_MONTH_NOT_CLOSED`、格式非法 400 `STATEMENT_MONTH_INVALID`。② `net_service_charge = settled_commission + settled_service_fee − refund_reversal_commission − refund_reversal_service_fee`（可为负，≤0 不可开票）。③ 同 `(merchant_id, statement_month)` 唯一键 upsert，重复生成同月覆盖重算（以当时流水为准），不新增第二行；不指定商家时只对当月有流水或有期初余额的商家批量生成。④ 发票申请先锁月结单行（`SELECT ... FOR UPDATE`，按 `id + merchant_id`），金额取月结单净服务费；同商家同月已有 `status IN (0,1)` 409 `INVOICE_ALREADY_EXISTS`，被拒绝（2）后可重申；`invoice_no` 时间戳+随机数撞唯一键重试 3 次，仍失败 409 `INVOICE_NO_GENERATE_FAILED`；开票/拒绝仅 `status=0` 可处理，否则 409 `INVOICE_STATUS_CONFLICT`，开票必须带 `invoiceCode` + `invoiceNumber`。⑤ 定时任务 `SettlementStatementTask`（cron 默认每月 1 日 01:30 生成上月）由 `mall.settlement.statement.enabled` 单独控制（默认 true，不受结算扫描开关影响）；回滚时两个开关一起关。
- **落地（B-MT9-4）**：`MerchantStatementService`、`MerchantInvoiceService`、`SettlementStatementTask`、`StatementGenerateParam`/`StatementAggregate`/`InvoiceApplyParam`/`InvoiceIssueParam`/`InvoiceRejectParam`；`MerchantSettlementDao` + XML 新增 `selectDbMonth`、`aggregateStatement`、`selectStatementMerchants`、月结单 upsert/查询、发票锁行/CAS；`SettlementErrorCode` 新增 `STATEMENT_MONTH_INVALID`/`STATEMENT_MONTH_NOT_CLOSED`/`INVOICE_AMOUNT_ZERO`/`INVOICE_ALREADY_EXISTS`/`INVOICE_STATUS_CONFLICT`/`INVOICE_NO_GENERATE_FAILED`；控制器新增 M9-08~M9-12（商家面）与 P9-15~P9-21（平台面）；清单 §2.4.2 新增 5 行（M9 共 12 行，商家接口清单 35 条）。
- **代价/边界**：月结单是快照，重算会覆盖旧快照（按最新账本）；`oms_merchant_invoice` 未做唯一索引兜底同月唯一（由月结单行锁 + 查询保证，单实例事务内成立）；发票仅登记，不对接税控系统；月结单只按账本口径，不追溯调整已生成的发票金额。

## D137(前端结算两 realm 页面与菜单种子：商家 6 页走 ums_menu、平台 5 页走静态 links、契约测试覆盖写流程) 2026-12-19 B-MT9-5 落码

- **拍板**：① 商家 realm 在 `mall-admin-web` 增加 6 个路由/页面（`/merchant/settlement` 总览、`/merchant/settlement/ledger` 余额流水、`/merchant/settlement/detail` 子单结算明细、`/merchant/settlement/withdrawal` 提现管理、`/merchant/settlement/statement` 月结单、`/merchant/settlement/invoice` 发票管理），路由 name 与 `MerchantLayout.vue` 的 `defaultMenus`/`nameToPath`、`document/sql/seed-merchant-settlement-menus.sql` 的 `ums_menu.realm='merchant'` 种子三处同名；种子幂等（按 `(realm,name)` 判重），已在原生库执行并登记 schema-changes。② 平台 realm 增加 5 个静态路由/页面（`/platform/settlement/config` 结算配置、`/accounts` 商家结算账户、`/withdrawals` 提现审核、`/statements` 月结单管理、`/invoices` 发票管理），入口加入 `PlatformMerchantMenu.vue` 的 `links`，不往 `ums_menu` 加 platform 行。③ 页面只调真接口（商家 `merchantHttp` 不带 `merchantId`；平台走 `http` `/mall-admin` 前缀），金额一律过 `money()`、时间过 `formatDateTime()`、状态文案走 `merchantDisplay`，详情/配置加载用 `createLatestGuard` 防迟到响应覆盖；本地模拟打款界面标「通道未验」。④ 契约测试 `contract/merchant-contract.spec.ts` 追加 3 条：商家结算查询形状与未登录 401、平台结算查询形状与未登录 401、写流程（`CONTRACT_SETTLEMENT_WRITE=1` 开关控制：提现申请/取消/审核/线下打款、月结单生成、发票申请/登记开票）；静态路径核对把 YAML 与前端 API 双向对齐。
- **落地（B-MT9-5）**：`mall-admin-web` 本地提交 `a09b28c`（18 文件：6 个商家页 + 5 个平台页 + `src/apis/merchant.ts` 结算 API + `src/types/merchant.ts` 类型 + `src/utils/merchantDisplay.ts` 文案 + `src/router/merchant.ts` 路由 + `MerchantLayout.vue`/`PlatformMerchantMenu.vue` 菜单 + 契约测试）；`mall-dev` 提交 `acdbc54f`（`docs/api/merchant.yaml` 增 30 路径与 6 schema、`docs/api/error-codes.md` 增 13 码、`docs/database/schema-changes.md` 登记菜单种子与夹具、`document/sql/seed-merchant-settlement-menus.sql`）。`npm run type-check`/`build-only`/改动文件 `eslint` 均 exit 0；真接口契约 9/9（含新增 3 条与写流程）通过；静态守卫 `money-binding`/`stale-write` 等全绿（`no-plaintext-credentials` 2 条为既有基线：`contract` 第 138 行与工作区既有 logs 删除，非本批引入）。
- **代价/边界**：`npm run test:unit` 4 个失败在既有 `ops-*` 用例与并行会话的运维页面改动，本批未触碰；前端页面只做静态构建/类型/lint 与真接口契约验证，未做浏览器点击级 e2e；`CONTRACT_SETTLEMENT_WRITE=1` 写流程会在库内留下 9101 的测试提现/发票/月结单行（已登记 schema-changes）。
