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
- 请求级去重：`uk_seckill_idempotency_key`，且命中时必须比对 `record.memberId == 当前 memberId`，不等不得返回他人订单（同设备换号 = 越权/资损）。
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
**已核实不会丢 Bean**：`application-dev.yml` 全文只有 Nacos 接线，无 `@Bean`、无数据源/Redis/MQ 连接信息；portal **无任何 `@FeignClient`**（全仓 grep 0 命中，虽然 pom 引了 openfeign）。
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
**授权范围（7 组新增键）**：`seckill.*`、`alipay.guard.*`、`alipay.refund.enabled`、`management.tracing.*` + `management.zipkin.tracing.endpoint`、`logging.pattern.level`、`spring.rabbitmq.listener.simple.*`、`spring.cloud.sentinel.*`（最后一组用于收口 D17 的「规则不持久」）。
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
**背景**：Q3b 原方案（`plan/2026-09-20-会话交接-Q3b热搜词.md` §3）判定「XFF 取**最后一跳**是网关追加的那跳，客户端伪造不了」，我按它写了 `resolveClientIp`。**实现后实测证伪**，故改。
**为什么**：`mall-gateway` 里没有任何 forwarded 相关配置（`grep -n -i "forwarded|trusted" mall-gateway/src/main/resources/application.yml` → 0 命中），Spring Cloud Gateway 2025.0.2 要求请求对端命中 `spring.cloud.gateway.trusted-proxies` 才会追加 XFF → 客户端自带的头被**原样透传**，最后一跳仍由攻击者决定。而防刷闸门 `setIfAbsent(dedupKey)` 的键里嵌的正是这个 IP，于是每请求换一个 XFF 值就能拿到全新去重桶，加分不受限制。
**实测证据**（带 `-H "X-Forwarded-For: 8.8.8.8, 9.9.9.9"` 经网关 `:8201` 搜 `伪造测试词`，改前/改后各跑一次）：
- 改前 → `mall-dev:search:hotword:dedup:9.9.9.9:伪造测试词`
- 改后 → `mall-dev:search:hotword:dedup:192.168.100.1:伪造测试词`（与不带伪造头的请求落同一桶）
**代价（明说）**：经网关的匿名流量共用网关这一个源 IP，去重口径从「每客户端每词 60s 一次」退化为**「全局每词 60s 一次」**。防刷属性变强（不可绕过），热度信号分辨率变低。
**为什么不顺手把网关 `trusted-proxies` 配上**：那是影响**所有**下游服务的网关变更（各服务会突然开始采信 XFF），且属安全边界调整，不在 Q3b「一轮一项」范围内 → 登记为独立待办。
**推翻条件**：网关侧配好 `spring.cloud.gateway.trusted-proxies` 并实测确认它追加真实跳之后，本服务改回解析 XFF 最后一跳即可恢复每客户端粒度。

## D28 C 端搜索页按「有无关键词」分流两个数据源，不整体切到 ES
**为什么**：`mall-search` 的索引只装 `delete_status=0 and publish_status=1` 的商品，实测 **20 条**（MySQL `pms_product total=38 / published=20`，`EsProductDao.xml:41`）。而结果页 `pages/product/list.vue` 同时承担**关键词搜索**和**分类浏览**两件事（首页分类带 `?sid=` 进来）。若整页切到 ES，分类浏览的可得集就被索引口径悄悄改写 —— 那是拿一个未经业务确认的搜索口径去改全站的商品可见性。故只让**带关键词**的那条腿走 ES（要的就是它的 ik 分词与 `highlightName`），分类浏览仍走 `mall-portal` 的 `/product/search`。
**代价（两条，都已在代码里显式处理）**：① 两套分页基并存 —— ES 是 **0 基**、portal 是 **1 基**，且 `CommonPage.restPage(Page)` 回填的 `pageNum` 也是 0 基，换算只能放在 API 边界（`mall-app-web/src/apis/product.ts` 的 `searchEsProductListAPI` 里 `pageNum-1`）；实测不换算时 `keyword=小米&pageSize=6` 发 `pageNum=1` 会得到 `total=6` 但 `list=[]`，即「第一页就空」。② 渲染分支要按字段存在性走（`v-if="item.highlightName"` → `<rich-text>`，否则 `<text>`），两源共用一个 `ProductListItem` 展示子集类型。
**已验一致的部分**：同一关键词下 6 个商品的 `price`/`sale` 两源逐条相等，`已售 0` 是种子数据本身如此，不是切 ES 造成的回归。
**推翻条件**：业务确认「分类浏览也只应看到已发布商品」→ 那时整页切 ES 才是对的；或 ES 侧改为按分类建索引/补全未发布商品的浏览视图。在此之前不要为了少一个分支而合并两条腿。

## D29 高亮斜体由内联样式表达，不依赖各端对 `<em>` 的 UA 默认样式
**为什么**：后端 `highlightName` 直接给的是 `<em>…</em>` 字符串，前端用 `<rich-text :nodes>` 渲染。查 uni-app 官方 `rich-text` 文档得到三条口径：① `em` 在**受信任标签表**内（不会被剥掉）；② **全局支持 class 与 style 属性**；③ **「仅自定义组件的 css 样式对 rich-text 中的 class 生效」**，且文档**从未承诺会应用 UA 默认样式**。H5 端 `<em>` 恰好斜体是浏览器默认行为，**小程序/APP 端由原生渲染，不保证有这条默认样式** → 把「看起来是斜的」当成跨端结论是赌运气。故 `src/utils/highlight.ts` 把 `<em>` 改写成 `<span style="font-style:italic">`，斜体由**各端都认的内联样式**表达。
**代价**：前端多一处与后端高亮标签的耦合（后端若换 `preTags/postTags`，转换要同步改）；内联样式写死在 JS 里，改样式不再是改一个 class 那么轻。
**已验 / 未验（2026-09-20 21:4x 已用小程序实测收口，本条结论被修正过一次）**：先用 `font-style:italic` 单独表达，小程序模拟器里中文「小米」**仍是正体** —— 于是加 `color:#f63c41` 做对照，模拟器渲染成**红色但依然不斜**。这说明：内联 style 在 `<rich-text>` 里**是生效的**（color 为证），但 **`font-style:italic` 不被微信渲染器应用到中文字形**；H5 端同一份数据既红又斜（浏览器合成 oblique）。故最终样式定为 `font-style:italic;color:#f63c41`，**可辨性由颜色承担，斜体只是 H5 加成**。小程序运行时判据：`.goods-item` 6 个、`.hotword-item` 5 个、图 `logs/attachments/2026-09-20-q4/mp-highlight.png`（红而正体）对照 `h5-highlight-color.png`（红且斜体）。**App 端（Android/iOS 打包）与真机仍未验。**
**推翻条件**：若某端连 `color` 也不生效，就得改用 `nodes` 数组形式（`[{type:'element',name:'span',attrs:{style:...},children:[...]}]`）或退化为「高亮词加粗 + 前置标记符号」；若各端确认 italic 对中文有效，可去掉颜色只留斜体。⚠️ 反向的红线：**不要把可辨性退回只依赖 `italic`** —— 那在小程序端等于「高亮没做」，而且不会报任何错。

## D30 免付支付与全站超时取消改成「配置门控」，不用 `@Profile`
**为什么**：`T-05`（`POST /order/paySuccess`，本人对自己待付订单不付钱即置已支付 + 真实扣库存）与 `T-41`（`POST /order/cancelTimeOutOrder`，定时器 `OrderTimeOutCancelTask.java:13` 是 `//@Component` → 这条会员接口成了全站超时取消的**唯一活入口**）是同一个形状：**系统/运维级写操作挂在已登录会员接口上**。两者都不能直接下线——前端 `mall-app-web/src/pages/money/pay.vue:41,100-104` 在 `VITE_USE_ALIPAY!=='true'` 时就是拿 `paySuccess` 当支付主路径（支付宝沙箱凭据仍未到位，见下表「支付宝真实通道」），下线即断掉 dev 全部下单-支付链路；`cancelTimeOutOrder` 则是联调超时取消的唯一驱动手段。用户 2026-09-21 在三个口径里选了「两者都门控」。
**落法**：两条映射整体移进 `mall-portal/.../controller/OmsPortalOrderDevOpsController.java`（`:24` 的 `@ConditionalOnProperty(name = "mall.order.dev-endpoints.enabled", havingValue = "true")`），基线 `application.yml` 写 `false`、只有 `application-dev.yml` 写 `true`；**路径不变**故网关路由与 Sa-Token 白名单零改动。**没有用 `@Profile("dev")`**：基线 `application.yml:6-7` 就把 `spring.profiles.active` 写死成 `dev`，用 profile 做门等于「忘了改 profile 就默认开着」；开关键与本仓既有惯例（`alipay.refund.enabled`、`mall.member.auth-code-echo`）一致 —— **默认关，要开必须显式写**。
**代价（三条）**：① 🔴 生产环境这两条实测 **HTTP 404**（映射根本不存在）→ **超时订单取消在 prod 没有任何入口**：定时器是死的、HTTP 入口被门控，待付订单会长期占着 `pms_sku_stock.lock_stock`。这是本条**明确留给业务/运维的未决项**（恢复 `@Component` 定时器、或按 Q9 口径做成带独立凭据的内部接口），不是「已彻底解决」。② dev 联调支付流程依赖这个键，谁删掉 `application-dev.yml` 那行，H5 非支付宝分支就静默变 404。③ 真支付宝回调**不受影响** —— `AlipayServiceImpl.java:101,152` 走 `paySuccessByOrderSn` → Service 层 `paySuccess`，不经过这条映射（已读码确认，防止误判门控把生产支付也关了）。
**推翻条件**：支付宝沙箱凭据到位、或业务确认生产不需要模拟支付 → 直接删掉这个控制器而不是留着开关；若改走「内部接口 + 独立凭据」（Q9 口径），本条作废并按那条重记。

## D31 网关权限层：默认保持现网可用，收紧留给配置开关 + 先补 `ums_resource` 登记
**为什么**：`BUG-B2` 的 `T-09` 实测下来，「fail-open」不是全链路开着的洞 —— 登录层每条路由前缀都强制，缺的是**权限层只覆盖登记进 `ums_resource` 的路径**，缺口精确到 **6 条**（`comment/list`、`comment/{id}/status`、`aliyun/oss/policy`、`aliyun/osscallback`、`minio/upload`、`minio/delete`）。把「未登记即 403」直接改成默认行为，看着更严，实际会（a）让这 6 条对应的功能在补齐登记前对所有账号不可用，（b）让运维侧一次误操作（规则表被清空）从「瞬时放行」变成「瞬时全站拒绝」—— 本轮就实测到这一步：`deny=true` 期间我手工 `del` 了规则表，**连超管的 `/mall-admin/brand/list` 都变 403**，而重建入口本身也在 `/mall-admin/**` 里，只能靠重启网关退回默认策略才恢复。
**落法**：加开关 `mall.auth.deny-admin-path-without-rule`，**基线 false**（保持现网行为，不加静默拦截）；同时把权限表重建改成「先覆盖写再删陈旧 field」（`UmsResourceServiceImpl`），消除 `del → hSetAll` 之间的空窗 —— 这才是那 6 条之外真正会瞬时放大权限的问题。CORS 同批改成配置项（`mall.cors.allowed-origin-patterns`，默认只本机），actuator 暴露清单从 `'*'` 收成 `health,info,metrics,loggers,threaddump`。
**代价**：① 那 6 条在开关打开前仍对**任意已登录后台账号**放行（含零权限账号，已实测拿到评价数据）；② 开关打开后功能可用性依赖 `ums_resource` 数据的完整性，且规则表一旦被清空会从「静默放行」变成「全站 403」，所以**恢复入口不能也在被它保护的路径里**（现网确实如此，见本条「为什么」末）；③ `show-values: never` 的注释语义变了（env 端点已不暴露，这条只对 Nacos 侧临时放开时兜底）。
**推翻条件**：补完 6 条 `ums_resource` 登记并给角色绑定后，把基线改成 true（这是数据播种 + 业务确认，需用户/运维认可）；若决定给后台加业务层 `@SaCheckPermission`（纵深，`T-13` 的根治方向），本条的开关只是过渡态。


## D32 秒杀时间窗与余量校准统一到「绝对时间 + 按 DB 差值」，不动 MQ 队列与限购规则
**为什么**：BUG-B3 八条里有三种性质完全不同的东西被混在一张任务单里 ——（a）**真缺陷**：时间窗按 `HH:mm:ss` 字符串比较，跨零点场次判错（实测 `ENDED`），库存键 TTL 算成负数被夹到 60 秒（实测 58~59），`readStock` 遇脏值把会场页打成整页 500；（b）**设计如此**：Redis 是热路径活动额度、DB `pms_sku_stock` 是账务，两边靠 `reconcile` 对齐；（c）**需要口径或运维动作**：取消后能否重买（`T-19`）、给主队列加 DLX（`T-18`）。
**落法**：(a) 全收在 `SeckillWindow`（`statusAt/endAt/secondsToEnd`，`end<=start` 记次日）+ `SeckillSessionService`（`ensureStock`/`reconcile` 共用一个 `correctRemaining` = 场次量 − 未取消已占用；`readStock` 对脏值返回 null 让上层校准）+ `seckill-grab.lua` 的 `tonumber` 判空。**没有**顺手统一 (b) 的两套口径（那是重写链路），也**没有**做 (c) 的两件事：改队列参数要先删重建（`docs/backend/mq-queues.md` §6 第 1 条），放开限购要业务认。
**代价（三条，都已实测）**：① `ensureStock` 的重建值不再等于 `flash_promotion_count` —— 校对窗口内（每 5 分钟）刚下单未落 `cancelled=0` 之外的量会让余量看起来「少几件」，这是**故意的**；② Redis 余量仍是可被外部写大的软额度 —— 实测灌 9999 能建成订单 95，**没有任何一处校验「值 ≤ 场次量」**，收口要业务侧写入也走 admin 那把 CAS Lua（登记在 security-review §5 T-20 行）；③ 消息丢失仍靠 60 秒兜底扫描（实测有效），**但普通订单的 `mall.order.cancel` 没有等价兜底**（它依赖的那个定时器 `@Component` 是注释掉的，见 D30 代价①）。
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

**✅ portal 侧的逐服务读数（2026-09-22 13:4x 真跑；凭据值走本机环境变量，收口即删，不落仓库与日志）**：直连 `:8085/internal/returnApply/4/refund` —— 无凭据 **真 HTTP 401** `缺少内部凭据`、错凭据 **401** `内部凭据无效`、对凭据进到业务层（`code:500 退款通道未开启`）；C 端旧路径直连 **404**；带对凭据**经网关**打 `/mall-portal/internal/...` 仍是 `401 暂未登录` ⇒ 凭据不能替代登录态。同轮清掉 D40 那条硬账：改了 `mall-common` 之后网关照常启动（Netty 8201）。⚠️ **另两台服务自己的 `/internal/**` 守卫尚未单独验** —— admin 目前没有内部接口，search 的写侧仍挂在 `T-13`，这条"逐服务"的账没全清。

🔴 顺带纠正一条判据写法：**阳性对照本身要先证明它是活的**。第一次经网关的对照拿到 503，我差点据此写"网关路由不通"——真实原因是我那时已经把 portal 停了；重起 portal 才拿到 200。跑反证之前必须先看对照是否真的通过。

**2026-09-22 14:1x 用户批复与四条落地边界**：① **批准发布** `MALL_INTERNAL_TOKEN` 到 Nacos，理由「属于内部服务间凭据，与 D22 的 7 组业务配置同级」⇒ 这一枚不再逐次请示，但仍走 D22 四条硬条件；② 用户同时**确认 T-45 的修复必须保留**（`status=2` 才可退款是资损底线），除非业务方书面确认"确认退货即退款"是风控策略（如极速退款），否则不得回退，真要回退必须同步加"退货物流单号校验 + 签收回调"双保险；③ 三条 Checklist 在本机**不成立、已如实登记**：没有 prod namespace 可发（本机只有 public 下 6 个 `mall-*-dev.yaml`）、Nacos OSS 版没有内置配置加密/ KMS（见 `docs/decisions.md:243` 的实测）、「大规模 401 时降级为无鉴权 + 告警」这一条**与 D41 的 fail-loud 直接冲突**⇒ 默认不加该开关，等价做法是"改回正确值 + 重启 + 期间保持 401 并告警"，要真加必须显式、默认关闭、启动期 WARN 且带审计，需用户单独确认；④ 🔴 **轮换语义与 ③ 那把 jwt 密钥相反**：拦截器在构造期取到的 token 不是 `@RefreshScope` 对象 ⇒ **改 Nacos 里的值不生效，必须重启两侧服务**，否则 admin 会带着旧值全线 401。这条与「改密钥不会话不失效」正好是一对反例，做 runbook 时别照搬。

**2026-09-22 17:2x 用户选定口径 A（挪前缀，不给守卫加第二条 pattern），17:3x search 侧已接上**：`MallSearchApplication` 的`@Import` 加上 `InternalAuthConfig.class`，四个 ES 写端点从 `/esProduct/*` 整体挪进新的 `EsProductInternalController`（类级前缀 `/internal/esProduct`）⇒ 与 portal 的 `/internal/returnApply/**` 共用 `PATH_PATTERN = "/internal/**"` 这一条**结构性规则**，覆盖面不靠逐端点登记（"新增内部接口只往 `/internal/` 放"这条注释的语义边界没有被扩大）。路径契约由 `EsProductInternalGuardTest` 3 条钉住（反射读注解，改回旧前缀当场 1 红 —— 阳性对照做过）。🔴 **一处与 admin/portal 不同，运维必须知道**：那两个服务的真值由各自 dataId 下发，而 `mall-search-dev.yaml` 不在已授权的 Nacos 写入范围内 ⇒ **本机起 mall-search 必须给 `MALL_INTERNAL_TOKEN`**（env 或 `-D`），不给即 `Application run failed: Could not resolve placeholder 'MALL_INTERNAL_TOKEN'`（实测，fail-loud 与另两个服务同形）。要让 search 也"零 env 起得来"，需另外批准把同名键发布进 search 的 dataId。调用面复核：`mall-admin/src/main` 与两个前端仓 `src` 对`importAll`/`esProduct/delete`/`esProduct/create` 全 **0 命中**（前端只用 `/esProduct/search*`），网关白名单也只放行`/mall-search/esProduct/search/**` ⇒ 挪路径不破坏现有调用方。

**待决（依赖）**：被拒计数目前只有 WARN 日志；要做成 Micrometer 计数器需把 `io.micrometer:micrometer-core` 以 `provided` 加进 `mall-common`（新依赖，未擅自加；本仓 `management.endpoints.web.exposure.include` 已有 `metrics`，加完即可在 `/actuator/metrics` 看）。

✅ **14:5x 已加完（用户批准后），并踩到一个只能靠真环境发现的装配坑**：`ObjectProvider<MeterRegistry>.getIfAvailable()` 在 Boot 同时注册 `compositeMeterRegistry` 与具体 registry、且都不带 `@Primary` 时**静默返回 null** —— 现象是「WARN 日志有 3 条拒绝、`/actuator/metrics/internal.auth.fail` 永远 404」，不让任何测试变红、也不影响启动。现改为**优先绑 `CompositeMeterRegistry`**（只有绑到它，计数才会同时出现在端点与各导出器上）；实测读数 `COUNT=2.0`、`availableTags` 只有 `reason` 两个枚举值、tag 内无凭据也无带 id 路径。⚠️ 单测里是手工 `new` 注册表，**盖不到装配** —— 这条只有起服务验得到，别拿"64 条全绿"当它已验。

**代价**：① admin/portal/search 从此**必须有 Nacos 才起得来**（与 ③ 同族的刻意 fail-loud，离线 `spring-boot:run` 会失败）；② 真值不得进 git/日志/提交信息，`document/sh/secret-scan.sh` + `.git/hooks/pre-commit` 已在位；③ 内部凭据担保之后，**C 端退款接口必须同时摘掉**（D-2 与 D-3 是一对，只做一半等于开后门）。

---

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
| 评价图片上传 | 未做 | H5 侧无可用上传通道（只有 admin 有 minio 上传） |
| 「忘记密码」流程 | 后端有接口、无短信通道 | 产品决定是否做 |
| CORS 生产收敛 | 开发期不动 | `GlobalCorsConfig.java:21-25` 是 `allowedOriginPattern("*") + allowCredentials(true)`，**比字面 `*` + 凭据更该收**；上线前必须换显式白名单（域名清单待运维给）。另：Nacos 侧 gateway 配置是否另有 `globalcors` **尚未核实**（验证时服务停摆，curl 空输出被误记为 0） |
| 普通下单库存 TOCTOU | ✅ **已修并实测**（2026-09-21 BUG-B4 / D34 改；判据读数在 2026-09-21 统一步验 Ⓐ 提交 `f9be915`，语义于 2026-09-22 Q5-a 固化进回归网 `OrderStockGuardIT`） | `lockStock` 已从「读-改-写绝对值」改成 `lockSkuStock`（`AND stock - lock_stock >= #{count}`，0 行即失败）。**实测两档**：`stock=5` 上 20 线程各锁 1 件 → 恰好 5 行、`stock` 不动、`lock_stock=5`、无负数；`>=` 边界 = 剩 3 买 3 放行、买 4 零行且**不留部分扣减**。取证 `logs/2026-09-21-统一步验-环境与B4.md`、`logs/2026-09-22-Q5集成测试-守卫SQL进网.md`、`docs/testing.md` §12。另一半（`updateSkuStock`/`releaseSkuStockLock` 的 WHERE 守卫）故意没加，理由见 D34 |
| `PmsProductServiceImpl.update` 无 `@Transactional` | 未做（B4 净新增缺陷的半个修法） | 本批只把 SKU 归属/取值校验提到第一个写操作之前（`validateSkuStockUpdate`），避免「校验失败时八张关系表已被 `deleteByExample` 清空」。加事务会连带影响 `relateAndInsertList` 的反射异常包装，需单独一轮 |
| 后台是否有「直接改 `lock_stock`」的能力 | 待定（用户口径） | 现在两条路径都不接受调用方提交值：`/sku/update/{pid}` 的 UPSERT 不更新该列，商品更新路径显式 `setLockStock(null)`（锁定库存只归下单/支付/取消链路）。若运维确有「人工纠正锁定数」的需求，应单开一个带审计的端点而不是放开这两条 |
| `getCurrentMember()` 共享入口未收敛 | 有意不做（B3「别踩⑤」+ B4 自纠回退过一次） | 匿名到达时仍会在 `userDto.getId()` NPE 成裸 500。根因归 `T-40`（兜底缺 `NotLoginException`）与 T-13 暴露面，改法要先有全量回归网（Q5） |
| ES 与 DB 的同步链路 | 未做（**属功能范围决定，不是缺陷修复能顺手带的**） | mall-admin 完全不通知 mall-search（`grep "esProduct\|importAll\|mall-search" mall-admin/src/main/java` → 0 命中）。三档口径待用户选：(a) 现状手工 `importAll`；(b) 写操作后同步单条 `create/delete`（**Feign 走直连不经网关** ⇒ 被调方要先有鉴权形态，否则把敞口从"直连端口"扩成"服务间调用"）；(c) MQ 事件。见 `error/…B5后…` §4 |
| 匿名上传的运行时生效 | ✅ **仓库侧与运行时都已生效**（2026-09-21 统一步验实测） | 🔴 **旧稿那句「生效副本在 Nacos，需批准同步」是错的**：四个 dataId 只读核对 + `docker exec mall-nacos grep -ro 'minio/upload' /home/nacos/data/` → **0 命中** ⇒ 仓库 `mall-gateway/application.yml` 的 `secure.ignore.urls` 就是运行时白名单的**唯一真值**（注释已按实测改写，`application.yml:88-93`）。行为读数：匿名 `POST :8201/mall-admin/minio/upload` → `HTTP 200 + code:401 暂未登录`，阳性对照 = 同网关的匿名白名单路由 `seckill/sessions` 仍 `code:200`。取证 `logs/2026-09-21-统一步验-环境与B4.md:75-79` |
| 热搜词黑名单**内容** | 接缝已留，词表为空 | `search.hotword.blocklist` 默认 `''`，只有形态过滤在跑；敏感词表要业务给 |
| 直连 `:8081` 的**写侧**形态 | ✅ **已修并实测**（2026-09-22 第②步，见 D41） | 改前读侧通、写侧匿名真删得动（`T-32附带`）；改后四个写端点在 `/internal/esProduct` 下由内部凭据守卫覆盖：无凭据**真 HTTP 401**、错值 401、对值进到业务层、老路径直连四条真 404、经网关带对凭据仍 `code:401 暂未登录`。🔴 OS 入站规则仍按端口逐个配（B2 的 Q-04），**"挡得住外部"不是结论**，本步收的是"就算连上了也要凭据" |
| 未知异常的统一兜底（`T-40` 后半） | 有意不做（D37） | catch-all 会把 404/405/400 接成 `HTTP 200 + code:500`，直接推翻 B1 已实测的「门控关掉时 `paySuccess` 返回 HTTP 404」。要收得**逐类登记**且先定「4xx 是否保留 HTTP 语义」，属对外契约决定 ⇒ 交用户（`error/…B6后…` §4） |
| 凭据字段级脱敏（`@SensitiveField`） | 未做 | 现在是 `WebLogSanitizer` 的穷举表 + 子串表，**新增字段名会漏网**。长期正确形状是注解或「凭据只进专用 DTO」 |
| `mall-search` 的请求日志 | 无（现状，非本轮引入） | 它只扫 `com.dev.mall.search` ⇒ `WebLogAspect` 从未在该服务实例化。开 = `@Import` 切面配置（要先确认截断阈值够用、logstash appender 分支是否要一起开）；不开 = 至少把「搜索侧无日志」写成运维事实 ⇒ 交用户 |
| 日志 root level `DEBUG` 与保留策略 | 未处置 | `logback-spring.xml:190,211` 是 DEBUG + portal yml `logging.level.com.dev.mall=DEBUG` ⇒ `logs/java/` 量很大。生产取向该收 INFO 并定滚动保留，属日志策略，交用户（同 D37 代价段） |
| 阶段五 搜索 | 检索+高亮**已实测**（D25/D26）；热搜词与防刷**已实测**（D27、`docs/api/search.md` §6，队列 Q3b 已交付） | — |
| 热搜的**每客户端粒度** | 未做 | 去重桶只能取到网关这一个 IP（见 D27）。要先在 `mall-gateway` 配 `spring.cloud.gateway.trusted-proxies` 让它追加真实跳，再回 `SearchHotwordServiceImpl` 改解析 XFF 最后一跳 |
| 阶段六 集成测试 | ✅ **已完成并实测**（队列 Q5，2026-09-22 00:43~05:5x，提交 `9aeecc1`/`4c0c157`/`c4ea030`/`fb7d67e`/`837dd69`/`cd5fa22`/`f84d613`） | IT 网内 39 条、八类合跑 43/43（必须带限内存 argLine）、并发类整条命令连跑 3 次全绿；全程**零生产代码改动**。⚠️ **「四个步骤收齐」不等于全测**：MQ 真投递与消费端回补、三个 `@Scheduled` 真触发、网关侧 401/CORS/429、ES/MinIO 链路、`releaseSkuStockLock`/`updateSkuStock` 无 WHERE 守卫、Redis 活动额度 CAS 六块**仍在回归网外**，逐条与理由见 `docs/testing.md` §5 末 |
| 秒杀价/库存/限购数值 | 代定值 | 待业务认可（`document/sql/seed-seckill-relation.sql`） |
| H5 / 后台的 **429 提示分支** | 未做 | Sentinel 已能拦（已实测），但前端仍只按 `code` 判分支 → 见 D18；补在 Q4/Q8 的前端面里 |
| Sentinel 生产阈值取值 | 未定 | spike 只用 `count=1` 证明能力，真实 QPS 上限属业务口径 |
| 未登录**直连** `:8085/seckill/grab` 返回 HTTP 500 | 未修（既有缺陷，非 Sentinel 引入） | ⚠️ **旧版本这里写「全仓无 `@RestControllerAdvice`」是错的**（2026-09-21 12:0x 实测更正）：`mall-common/src/main/java/com/dev/mall/common/exception/GlobalExceptionHandler.java:15` 确有 `@ControllerAdvice`，且 `MallPortalApplication.java:10` 的 `@SpringBootApplication(scanBasePackages = "com.dev.mall")` 让它**在 mall-portal 里生效**（`mall-admin` 启动类在 `com.dev.mall` 包下同理；`mall-search` 在 `com.dev.mall.search` + 裸注解 → **不生效**，与 `docs/api/search.md:87` 刻意不扩扫描面互证）。但它只兜 `ApiException` / `MethodArgumentNotValidException` / `BindException` 三类（`:19,28,42`），**`NotLoginException` 不在内** → 它从 `StpMemberUtil.getSession:474` ← `UmsMemberServiceImpl.getCurrentMember:126` 裸抛成 500。走网关时被 `SaReactorFilter` 先拦成 `code:401`，只在绕过网关时暴露。**净缺陷应表述为「兜底缺 NotLoginException 与未知异常」，不是「无兜底」→ 归 T-40（BUG-B6）** |
| 生产环境的**超时订单取消入口** | 无（D30 代价①，2026-09-21 新出现） | 门控后 prod 里 `/order/cancelTimeOutOrder` 实测 404、`OrderTimeOutCancelTask.java:13` 的 `@Component` 又是注释掉的 → 待付订单会**长期占着 `lock_stock`**。需业务/运维二选一：恢复定时器（portal 一起就开始每 10 分钟扫全站，行为变化要认）或按 Q9 做成带独立凭据的内部接口。定时器 `@Scheduled` 的 `:23` 与 SQL `PortalOrderDao.xml:29-47`（**不按 `order_type` 过滤 → 秒杀待付单也在范围内**）已实测/读码定位 |
| `cancelOrder` 第二层（memberId 过滤）**只有代码证据** | 未实测 | 该层是给「绕过 HTTP 直调 Service」兜底的，本仓没有任何对外入口能传 memberId → 只能等 Q5-B6 的 MockMvc/单测固化。本轮九条断言全部是 curl 黑盒证据，**一条都还没进回归网** |
| 事务注解**仍有一半只在接口上** | 部分收口 | 本轮把 `generateOrder`（`OmsPortalOrderServiceImpl.java:98`）、`cancelTimeOutOrder`（`:292`）、`cancelOrder` 两个签名（`:325`/`:332`）显式落到实现类（实测证明接口注解确实生效过：锁库存后抛异常 `lock_stock` 回滚）。但 `OmsPortalOrderService.java:24,30,42,48,79` 的接口注解**没删** —— 摘掉会连带影响 `paySuccessByOrderSn`（实现类 `:468` **没有**注解，全靠接口 `:79` 那条）。要收干净得先给 `paySuccessByOrderSn` 补实现类注解，再统一摘接口注解 |
| 老取消队列混用不同 TTL 会**队首阻塞** | 未处置（既有设计） | `mall.order.cancel.ttl` 只有 `x-dead-letter-*` 参数、无队列级 TTL，消息 TTL 逐条设（`CancelOrderSender.java:28`）。RabbitMQ **只对队首判到期** → 实测把 `normal_order_overtime` 从 120 分钟改成 1 分钟时，新的 60s 消息排在旧的 120min 消息后面**迟迟不到期**（本轮靠 `purge_queue` 才拿到干净对照）。生产若允许改超时时长，就会重现这个现象 |
| 后台服务的**网络暴露面**（`T-13`） | 未处置（属部署面） | 实测 admin 绑 `0.0.0.0:8080`，经 `192.168.1.13`/`192.168.100.1` 直连 `/actuator/health` 均 200（无 token）；portal 同绑但被 Windows 防火墙挡住 → **暴露与否当前由主机防火墙决定，不由应用决定**。根治要 `server.address=127.0.0.1` 或容器网络隔离/防火墙规则，需运维认（业务层 `@SaCheckPermission` 全仓 0 处，是另一条更重的路） |
| **sa-token 明文密钥**（`T-15` 清单） | 未轮换 | 实测仓库常量 `sa-secret-key123` **确实是后台 JWT 的 HS256 签名密钥**（本地算出的签名与服务端签发一致），但离线伪造/篡改 `loginId`/去 `rnStr` 三种做法**全部 `code:401`**（运行时要求服务端会话存在）⇒ 不可紧急。轮换 + 从 git 历史清除属不可逆动作，等用户授权；清单与证据见 `security-review.md` §4 T-15 行 |
| `deny-admin-path-without-rule` 打开的**前置** | 未做 | 需先补 6 条 `ums_resource` 登记 + 角色绑定（业务数据播种），且要考虑「规则表被清空时超管也被挡、重建入口本身在 `/mall-admin/**` 内」这个自锁问题。本轮实测到 `hlen` 最小=0 的空窗来自旧的 `del→hSetAll`，代码已修，但**运维手工删表**仍会复现 403 |
| 网关错误响应体的字符集 | 已按启动参数处置 | Sa-Token `SaReactorOperateUtil.writeResult` 用不带字符集的 `String.getBytes()`（javap 实测）⇒ 依赖 `file.encoding`。dev 启动必须带 `-Dfile.encoding=UTF-8`（runbook §1）。若将来要彻底不依赖启动参数，得替换掉 Sa-Token 的写出路径（自己写 UTF-8 字节），本轮没做 |
| 秒杀**活动额度可被写大**（B3 实测） | 未防 | Redis 余量键没有任何「值 ≤ `flash_promotion_count`」的校验：实测灌 9999 仍能建成订单。业务侧写入路径（`ensureStock`/`reconcile`）不走 admin 那把 `seckill-stock-cas.lua`。收口 = 让所有写侧走同一把 CAS |
| 秒杀**主队列无 DLX**（`T-18`） | 未处置 | 实测 `mall.seckill.cancel` 与 `mall.order.cancel` 的 arguments 都是 `[]`。加 DLX 要新建队列 + 迁移在途消息（队列参数建后不可改），属运维动作。当前依赖每 60s 的 `sweepUnpaidExpired` 兜底（B3 实测有效：订单 95 零消息、≤75 秒被扫掉并归还库存） |
| 取消后能否重买（`T-19`） | **已拍板 A（放开）**，现**进 DBA 评审、禁止自动执行 DDL**（D42） | 现状实测：被取消后同一会员再抢同一商品 → `LIMITED`（`bought` Hash 保留 + DB 唯一索引）。放开要同时处理额度返还与唯一索引，不是删一行代码 |
| 绕过网关直连服务时的 500（B3 的 T-22 残根） | 未修（跨批） | `UmsMemberServiceImpl.getCurrentMember()` 取不到会话即 NPE → 裸 500。它同时是 B6 `T-40`（兜底缺 `NotLoginException`）与 B2 `T-13`（端口暴露面）的交点，**不要在秒杀批里单独改**：`getCurrentMember` 是全仓共用入口，改成返回 null 会把 NPE 推到各调用点上 |
