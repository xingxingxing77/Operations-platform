# mall-dev 项目文档（入库、可审）

> 这里是**给审查者看的工程文档**。和 `plan/` 的分工是硬性的：
>
> | 目录 | 进 git | 内容 | 谁写 |
> |------|--------|------|------|
> | `docs/` | ✅ | 系统现状、接口契约、数据模型、决策依据、运维手册 | 每次改动代码的人（含自动化任务）**必须同步** |
> | `plan/` | ❌（`.gitignore:14`） | 实施计划、排期、工作稿、交接与队列 | 干活的人自己看，不作为交付物 |
>
> 判据一句话：**「别人 clone 仓库能不能看到」——能看到的结论写 `docs/`，只在推进过程中有用的写 `plan/`。**

---

## 文档地图

| 文档 | 内容 | 状态 |
|------|------|------|
| [architecture.md](architecture.md) | 服务拓扑、端口真值、网关路由与白名单、配置生效链、中间件实跑版本与 compose 漂移 | ✅ 已按实测写 |
| [api/README.md](api/README.md) | 接口约定：响应壳、鉴权形态、分页字段、错误码归属 | ✅ 已按实测写 |
| [api/seckill.md](api/seckill.md) | 秒杀 C 端 + 管理端预热/余量/校对 | ✅ 冻结项已入库；🆕 §7 漂移表补 **7~9 条（跨零点时间窗、余量按差值校准、通行证值语义）**、§8 补跨零点与 TTL 判据（**BUG-B3**） |
| [api/comment.md](api/comment.md) | 评价：C 端提交/列表 + 管理端审核 | ✅ **Q7 按 2026-09-22 读码补写**（四个端点带 `文件:行号`、"身份字段全服务端覆盖"、`uk_order_item` 唯一键防重、`selectByExampleWithBLOBs` 才带得出正文）；行为证据属阶段二 `8919ae5` 实测，⚠️ `memberIp` 经网关是网关地址（未实测）、本模块未进回归网 |
| [api/payment-refund.md](api/payment-refund.md) | 支付回调、落账幂等、退款 | ✅ **Q7 按 2026-09-22 读码补写**：回调六道校验与 7 个 `Verdict`、幂等 CAS 在 SQL（`AND status=0 AND delete_status=0`）、查单复用同一闸门、退款五道门 + `RF{applyId}-{retry}` 单号与 `refund_trade_no IS NULL` 的一次性绑定；✅ 幂等三条已进网（`PaymentCallbackIT`），⚠️ 真实支付宝通道未验、`order_sn` 唯一索引本轮未查 |
| [api/search.md](api/search.md) | ES 检索、高亮、热搜词、**§7 BUG-B5 变更** | ✅ 检索/分词/高亮 **Q3**、热搜词与防刷 **Q3b**（§6 + D27）均已实测；**前端渲染与双源链路已按 Q4 接通**（见 [frontend/app.md](frontend/app.md) + D28）；🟡 **§7（分批导入/高亮消毒/热搜配额/`delete` 改 POST/入参上界覆盖）是 BUG-B5 的代码事实，行为未实测** |
| [api/member-order.md](api/member-order.md) | 会员订单域：下单/订单/购物车/浏览记录接口的**归属校验落点**、两条 dev 专用端点的开关、促销分摊口径、**§5 验证码限频与领券/入参上下界的契约变化**、§6 C 端「申请售后」、§7~§9 批30 三档读取口（结算试算/下单幂等/媒体回显 host 等）、§10 会员资料编辑口、🆕 **§11 会员自助注销 `POST /sso/member/cancel`（含券名额回退方向语义）** | ✅ **阶段 0 · BUG-B1 九条按 2026-09-21 真链路实测写**（含 Mongo 载体与 ObjectId 坑）；✅ §5（BUG-B4）**已黑盒实测**（2026-09-21 首验 + 2026-09-22 Q10 轮重取，含 XFF 不换桶实验）；⚠️ **索引本行此前只写到 §5** —— §6~§10 早已存在却没挂进索引（10-04 批138 复核时现证：正文有六个 `## ` 级章节、索引行零提及），已补齐；✅ §11 的判据三段（批135 回退方向 / 批136 Mongo 两格与 `idx_phone` / 批137 订单只脱敏不删）已实测|
| [api/ai.md](api/ai.md) | AI 通道（M4 最小通路 · 批66）：换票 / 对话流 SSE 四类帧 / 内部校验、错误判别表、网关静态路由与白名单读数、Nacos 五键与 fail-loud；§14/§14.1 A2.2 L1 精排 sidecar（int8 量化档 + 候选池缺省 20→10）；🆕 **§15 会员 AI 跨会话偏好（FA5 · T-53 表）** —— 四条端点的鉴权边界、三枚白名单键、软删留痕与再写复位、夹具与 DBA 包成对；🆕 **§15.6** 四条端点的**真 HTTP 端到端**（批143：会员口匿名 ⇒ body code:401 / 内部口缺凭据 ⇒ 真 HTTP 401 / 身份只从会话取 / 白名单在 HTTP 面成立）；⚠️ **本索引行此前只点到 §14**（§9~§13 五节没挂进来），10-04 批142 复核时与 `api/member-order.md` 那行同一族补上 | ✅ 批66 落码 + 三条后端判据实测；🟡 真流式三格与 H5 W1~W4 待验证方复跑（模型 key 被 StepFun 回 `401 invalid_api_key`，外部件） |
| [api/product-admin.md](api/product-admin.md) | 后台商品侧两条契约：§1~§4 **SKU 显式删除**（内部路由 + 页面路由共用一段守卫、`WHERE` 守卫）｜§6 **商品写成功后的 ES 单条刷新**（批21 乙档：afterCommit 触发、四个写口挂钩清单、重试 4 发与失败计数指标） | ✅ 按 09-24 批22/批21 实测写（`bc5fd8f`、`2a8330c`；一手读数 `logs/2026-09-24-批21-ES单条同步乙档.md`）；🔴 **§5 三条未验清单照实挂着**：浏览器真点删除按钮、经网关 `:8201` 的真 HTTP 读数、并发下单撞删除的窗口；⛔ `updateRecommendStatus`/`updateNewStatus`/`updateVerifyStatus` 三个端点**没挂钩 ES**（D53 代价 ③，已知缺口不是漏写） |
| [database/schema-changes.md](database/schema-changes.md) | DDL 台账：脚本、执行状态、回滚 | ✅ 已按实测写 |
| [decisions.md](decisions.md) | 决策台账（ADR）：为什么这么做，代价是什么 | 🔴 **条数别抄本行，现读两条命令**：`grep -c "^## D" docs/decisions.md` = **工作树 52**，`git show HEAD:docs/decisions.md | grep -c "^## D"` = **HEAD 42（D1~D42 连续无缺号，09-24 11:0x 实测）**；⚠️ **两者差的十条（D43~D53）正文目前只存在于该文件的未提交 hunk**（`git diff --numstat` = `+290/−11`，末次提交 `5306617` 09-22 18:01）⇒ 含最近三条 D51/D52/D53，仓库里 `git show HEAD:docs/decisions.md` 是读不到的；同段 **D45 缺号**（批6 的 `order` 卡降级那件，可粘贴正文在 `logs/2026-09-23-批6-D1订单卡摘白名单-改前后两档真点.md` §6，因本文件挂别会话 hunk 至今入不了库） |
| [backend/auth-satoken.md](backend/auth-satoken.md) | 会员/后台双登录态、网关 filter 七步顺序与权限层**作用域**、token 真实形态与信任边界、鉴权失败响应形态、CORS | ✅ **按 BUG-B2 实测写**（改前/改后读数在 security-review §4）；🆕 **Q7 追加 §6~§8**：三份 yml 键位差异（portal/admin `timeout=604800` vs 网关 `2592000`，且网关本地**没有** `jwt-secret-key` —— 这是现状不是事故，别去"补齐"）、服务侧两个 `@Order(0)` advice 只兜响应形状不兜鉴权（直连端口归 `T-13`）、写测试四条硬事实（会员态只能真分发、别改 `SaManager`、同名类陷阱、`is-concurrent`+`is-share:false`） |
| [backend/mq-queues.md](backend/mq-queues.md) | 队列拓扑、per-message TTL 与 DLX、两条链路序列化差异、消费端容器配置 | ✅ 已按实测写（Q1）；🆕 **§7 普通订单取消的投递/消费契约**（afterCommit 投递 + `cancelOrder(orderId, null)` 系统语义，2026-09-21 实测），§2 的队首阻塞由「推理」升级为**已实测** |
| [backend/observability.md](backend/observability.md) | Trace/Zipkin/Sentinel 接入现状与判据 | ✅ 已按实测写（Q1，含 Sentinel 四条判据证据） |
| [backend/stock-release-guard-design.md](backend/stock-release-guard-design.md) | 普通订单侧 `releaseSkuStockLock`/`updateSkuStock` **无 WHERE 守卫** 的三档改法与配套判据（M-REG 网外⑤） | 📐 **设计稿、未实施**（批9 出稿，实施属功能语义变更 ⇒ 等拍板；推荐「逐行守卫 + 0 行就抛回滚」，零 DDL） |
| [backend/t48-return-tracking-guard-design.md](backend/t48-return-tracking-guard-design.md) | `T-48`①：退款前「退货物流单号非空」门的建列方案 + 回滚脚本 + 判据形状（②签收回调按拍板 ⑦ 交运维流程） | 📐 **设计稿、未实施**（批19 出稿）；🔴 **现证前提不成立**：本仓 `oms_order_return_apply` **没有** `company`/`company_no` 列（仓库建表 + dev 库 `information_schema` + 全仓 grep 三处 0 命中）⇒ 要落必须先建列，DDL 执行权归用户/DBA |
| [backend/admin-auth-change-order.md](backend/admin-auth-change-order.md) | admin 鉴权变更单（`T-13` 本体、D52 代价① 的归属解法）：现证 sa-token 依赖与 `token-name: Authorization` 配置都在、后台前端每请求已带该头、服务端零登录拦截器 ⇒ 变更单含白名单逐条 / 会被 401 的调用面 / 五条带变异判据 / 一行回滚 | 纸面件，**未执行**（`T-13` 已移交运维，等用户撤销才落地为批28） |
| [backend/ai-marketing-discount-change-order.md](backend/ai-marketing-discount-change-order.md) | A6.2 折扣券落库的变更单：`sms_coupon` 只有满减语义（`type` 是**券的种类**；`calcPerCouponAmount:988` 拿 `amount` 按比例分摊）⇒ 加一列 `discount decimal(4,2)`（单位取「折」1.00~9.90，与 mall-ai 的 `percent` 同口径；NULL=非折扣券）+ 回滚脚本（先查 `discount IS NOT NULL` 计数，且要定「已发折扣券怎么办」）+ 五项代码侧清单+ 四条判据（含「满减行为逐字不变」的阳性对照与 `discount / 10` 变异） | 📐 **设计稿、未实施**（用户 2026-09-30 裁「扩券模型支持折扣」⇒ 出纸面件；DDL 执行权归用户/DBA。🔴 这是**订单结算**那条钱路 ⇒ 必须单独成批，⛔ 不许混做） |
| [backend/ai-marketing-admin-menu-change-order.md](backend/ai-marketing-admin-menu-change-order.md) | A6.2 片3 的菜单入口：后台菜单由 `ums_menu` 渲染，且**靠「前端名称」与路由名对齐**（`mall-admin-web/src/stores/permission.ts:42` 的 `name === menu.name`）⇒ 给「营销」root（id 12，`mall.sql:2967`）下插一行 `name='aiMarketing'`（与前端路由名**逐字一致**）+ 图标须先备料 + 一行 `DELETE` 回滚 | 纸面件，**未执行**（用户 2026-09-30 裁「片3 入口=独立对话页（需新增菜单行）」；DML 执行权归用户/DBA） |
| [backend/comment-ai-fail-log-change-order.md](backend/comment-ai-fail-log-change-order.md) | **评价 AI 分析失败账的变更单（批165）**：ES 同步链有失败账（`pms_es_sync_fail_log`，批24），评价→AI 分析这条链没有（`CommentAiService.java:42` 自陈「失败只 log+metric，与 ES 同分寸」，但 `:133` 池拒 / `:199` 非 2xx / `:202` 连不上三处无账）⇒ 失败与「分析完但没抽出维度」在库里不可区分。新表逐列、DAO 逐方法对齐 ES 那张（`EsSyncFailLogDao.java:18-40`）；重放复用已交付的 `POST /internal/comment/{id}/reanalyze`，不新写分析逻辑 | 📐 **纸面件、未执行**（§2：DDL 执行权在用户/DBA；SQL 只内联在本文，未落成 `document/sql/*.sql`、未进夹具白名单）。要拍：建不建 / 「虚拟列 + 唯一索引」加强要不要 / 谁在哪一轮执行 |
| [frontend/app.md](frontend/app.md) | C 端 `mall-app-web`：命令、接口基址、搜索双源链路、坑 | 🟡 **Q4 搜索链路已按实测写**（含两条接口基址与验证陷阱）；目录约定与其余页面状态机仍待补（Q8） |
| [frontend/admin.md](frontend/admin.md) | 后台 `mall-admin-web`：命令、鉴权头、**菜单驱动路由的真实机制**、两仓相反的风格 | ✅ **Q8 按 2026-09-22 10:0x~10:1x 真跑 + 读码写**（`npm run type-check` exit 0、`npm run build` `✓ built in 16.76s`；🔴 新增页面必须「前端路由 `name` + `ums_menu.name` 两处同名」，机制带 `permission.ts:8-12,41-42,73-81` / `guard.ts:20-27` / `UmsAdminController.java:81`；C 端相反点：本仓 `vue-tsc` **可用**、admin 靠 unplugin 自动导入而 C 端必须显式 import）。⚠️ 未验：dev server 页面级 DOM、`npm run lint`（带 `--fix`）、菜单负向用例 |
| [testing.md](testing.md) | 测试门禁（unit vs `@Tag("integration")`）、回归网覆盖矩阵 | ✅ **Q5 四步骤全部进网并按实测写**：IT 网内 39 条 / 八类合跑 43/43 / 默认门禁 50（§12~§19 是 Q5-a~i 的逐轮读数）；🔴 §5 末新增**「回归网外六块」表**（MQ 真投递、`@Scheduled` 真触发、网关侧、ES/MinIO、无守卫的 `updateSkuStock`、Redis 额度 CAS）⇒ **别把「勾完成」读成「全测了」**；§6 = BUG-B1 九条的固化进度（七条仍在网外）；🔴 **本行出现的条数一律是「当时那一轮的快照」，现行读数只认现跑**：默认门禁 **106**（09-24 11:0x 本会话 `mvn -o test` = `BUILD SUCCESS` / 15.113 s，逐模块 common 32 / admin 11 / search 13 / portal 44 / gateway 6，取证 `.qoder-tmp/s4-gate.log`；99 → 106 的上调账面在 `logs/2026-09-24-批21-ES单条同步乙档.md:56`）；IT **合跑 83 条全绿（09-24 12:11 三模块复跑现证：admin 9 / search 2 / portal 72，`BUILD SUCCESS` / 09:21 min）** ⇒ 上一版本行写的「批22 的 +3 是单测」是**错的**，那 +3 正是 `SkuDeleteGuardIT` 进了 IT 网（admin 6→9），另一个 +1 来自 `123d9f6` 的 `RefundChannelLocalIT` 6→7（该提交自述「IT 合跑 79→80」）⇒ 79 是迟了两批的账面、不是被推翻；复跑口径照 `AGENTS.md` §5 带限内存 argLine，⛔ 23:50~23:59 不跑合跑 = `T-50`）、网外六块只剩 **⑤（设计稿见上一行，实施等拍板）与 `TTL→死信` 那一跳（归已移交的 `T-18`）**；🆕 **§44 = AI 偏好四条端点的真 HTTP 端到端**（批143，`MemberAiPreferenceHttpIT` 4 条，四发变异各有牙） |
| [operations/runbook.md](operations/runbook.md) | 起停顺序、健康门禁、Nacos 发布约定、内存预算、功能开关回滚 | 🟡 **§1~§4 已按 2026-09-21 00:14–00:24 实测写**（Docker Desktop 真实路径在 E 盘、各阶段最小服务集、启动耗时、回收判据）；§0 的端口冲突（冲突面实测是 **3 台** `milk-tea-*`）已由用户执行 `restart=no` 半永久处置，读数与恢复责任写在 §0；🆕 **§4.1 BUG-B1 轮补充**：mongo 只有 legacy shell、`rabbitmqctl` 必须 `-p /mall` + `MSYS_NO_PATHCONV`、`purge_queue` 拿干净对照、`normal_order_overtime` 的双向影响、测试会员留档。Nacos 发布细则仍待补 |
| [operations/cloud-middleware.md](operations/cloud-middleware.md) | **E 线（环境线）**：6 件中间件搬到 4C8G 云机常驻 + 本机 SSH 隧道 ⇒ 本机 `localhost:<宿主端口>` 口径**一行不改**；开机五件事（`vm.max_map_count`/swap/Docker/目录/`.env`）、`mall-es-ik` 镜像传递、起停顺序、`mem_limit` 生效判据五条 + 变异证明、数据迁移两选一与 79 表/脏值判据、回退点、`T-13`/`T-15` 归属、这台机不能承担的读数、E5 十步清单 | 🟡 **批E4 纸面件（2026-09-24 15:3x 立）**：compose 已过 `docker compose config`（六件 `mem_limit` 解析值 256~1536 M，合计 4.75 GiB）；🔴 **未在真机跑过一步**，读数栏一律空 ⇒ 按 §11 清单逐步填，取证进 `logs/`。底账与批次在 `plan/07` |
| [operations/change-ticket-T13-T15-T18.md](operations/change-ticket-T13-T15-T18.md) | 批13 纸面件：`T-13`（admin 端口/内部鉴权）/ `T-15`（密钥轮换）/ `T-18`（队列 DLX 拓扑）三份**可直接执行的变更单**，每步含前置/命令/判据/回退点 | 🟡 **只出纸面、一条都没执行**（执行权在用户与运维）。`T-13` 的**代码面**已由批28 落地（`AdminAuthWebConfig`，判据读数见 `logs/2026-09-25-批28-admin鉴权实施.md`），**端口绑定那半仍在部署面**；`T-15`/`T-18` 照旧不许借机做（`AGENTS.md` §2） |
| [operations/tls-termination-handover.md](operations/tls-termination-handover.md) | **批29 丙组登记件**：全站 http 明文这件事的**现状清单 + 终结点三档选型 + 上线前七步移交单 + 换 TLS 的爆炸半径**（六处仓内回显/回调 + 三前端仓 `.env` + 网关 CORS） | 🟡 **只登记，不执行**（用户 09-25 拍板 ⑥：TLS 属上线前移交件）⇒ 本批零代码、零 yml、零 Nacos、零证书、不产生新读数。🔴 29 条 `文件:行号` 断言逐条脚本核过（唯一一处 monitor 端口行号写错已当场改掉：它的 `server.port` 在 `application.yml:15` 不在第 2 行）；与 `T-51` 是**两颗不同的雷**（那颗已按用户终裁标为已知并接受），本文不重开它 |
| [operations/dba-execution-package-T48-T19.md](operations/dba-execution-package-T48-T19.md) | **批59 送评/执行包**：`T-48①`（`company`/`company_no` 两列，含逐调用点半径表）+ `T-19`（生成列换唯一索引，含重复行预检）两件的预检/执行/验证/回滚与签字位；🔴 我方零 SQL 执行。✅ **批60 起这个半径在门禁里可见**：`UnmigratedSchemaGuardIT`（5 条，两发变异红 3 / 红 1）拿**从 mapper XML 现读**的产品 SQL 打到"只缺 `upgrade-return-tracking.sql`"的临时库上必报 `Unknown column` ⇒ 见 `| [operations/ai-self-evolution.md](operations/ai-self-evolution.md) | **批207 交付件**：AI 线自进化闭环操作规程 —— 问题账本（6 类失败轮自动进账 `mall-ai/data/problems.jsonl`，脱敏截断、5MB 轮转、落盘失败只留内存环）→ Langfuse trace（root+子span+降级自动打 degraded 分）→ `jobs/harvest_cases.py` 收敛草案（expect 恒 null）→ 人审进 golden_set → pytest+nightly 回归 | 🟡 机制全落地（批205/206/207，469 绿、变异 M1~M7 各有牙）；**未在真服务窗口跑过**（dev 未起 mall-ai）⇒ 账本/收敛的活体读数待下一次开窗；trace UI 读数仍归甲（plan/09 §2.1 第 7 行两条用户待拍板项不变） |
docs/testing.md` §34 |
| [operations/dba-execution-package-T53.md](operations/dba-execution-package-T53.md) | **批67 执行包**：`T-53` 新建 `ums_member_ai_preference`（D43 第 5 条「跨会话记忆归会员域」的唯一新增表）。红线回溯表、现库预检读数、五列设计 + **两条取舍**（`json` 本仓首例 vs `text` 备选；为什么不像 `T-19` 那样要生成列）、执行/验证/回滚顺序、签字位；🔴 **我方零 SQL 执行** | ⛔ **dev 与生产都未执行**、签字位空着；预检已在云机 dev 库只读跑过（表数 0 复证） |
| [security-review.md](security-review.md) | 越权/资损面清单与当前防护落点 | ✅ 凭据面（**Q2**）；**§3 = BUG-B1 九条**、**§4 = BUG-B2 七条 + Q-04**、🆕 **§5 = BUG-B3 八条**（每条带改前/改后实测读数）；§2 表内其余条目仍标「本轮未复验」归 **Q8** |

---

## 维护铁律

1. **改代码必改文档**：新增/修改对外接口 → 同步 `api/` 对应文件；动了表结构 → 同步 `database/schema-changes.md`；做了技术取舍 → 在 `decisions.md` 追加一条。漏同步视为本轮改动未完成。
2. **每条结论带证据**：写 `文件:行号`、命令输出或提交号。写不出证据的行为要么标 `⚠️ 未验`，要么别写。
3. **区分三态**：`已实测` / `已实现但未验（说明为什么验不了）` / `环境或工具造成的假异常`。第三份计划（AI）审查会拿这条对照，含糊处会被直接打回。
4. **不写理想态**：文档描述当前系统真实行为，包括已知缺陷（例如普通下单库存链路是 TOCTOU、`pms_comment.collect_couont` 拼写错误保留）。已知缺陷要写在哪：`decisions.md` 的「已知未做」段 + 对应 api 文档的边界说明。
5. **文档不掺水**：一页能写清的不要拆成三份；没有内容的待补文件**不要先建空文件占位**（会被判定为虚假交付）。
6. **跨仓内容标注仓库路径**：前端两个仓是独立 git 仓（`E:\java-agent\mall-app-web`、`E:\java-agent\mall-admin-web`），本文档只写「契约与约定」，不复制它们的源码细节。
