# 接口约定（读任何一份 api/ 文档前先看这页）

## 响应壳

所有接口统一 `CommonResult`：`{code, message, data}`。

| 情况 | HTTP | body |
|------|------|------|
| 成功 | 200 | `{"code":200, "data":...}` |
| **未登录/无权限** | **200** | `{"code":401}` ← 不是 HTTP 401（`ResultCode.java:7-11`） |
| 业务失败 | 200 | `{"code":<非200>, "message":"..."}` |
| Sentinel 限流 | **429** | 不保证是 JSON → 客户端**只按 HTTP status 判 429，绝不解析其 body** |

> 判据一律 `jq .code`；`curl -i` 看状态码在本仓会得出错误结论。成功码是 `200`，**不是 `0`**。

## 路径规则

- 对外一律 `http://<gateway>:8201/<服务前缀>/<controller 路径>`；网关 `StripPrefix=1` 剥掉服务前缀后转发。
- C 端前端（`mall-app-web`）的 `baseURL` 已含 `/mall-portal`，所以代码里只写二级路径（`/seckill/grab`）；直连 ES 检索时才需要绝对根址。
- 后台前端（`mall-admin-web`）`baseURL` 含 `/mall-admin`，同理。

## 鉴权与白名单

免登录接口 = 命中 `mall-gateway/src/main/resources/application.yml` 的 `secure.ignore.urls`（全文见 [architecture.md §2](../architecture.md)）。
**新增免登录接口是配置改动**：要同时改仓库路由配置的可读版与 Nacos 上的运行版（纯 ASCII 无注释），并计入产出物。

会员态取 `StpMemberUtil.getLoginIdAsLong()`；**异步线程（MQ 消费、定时任务）没有请求上下文，绝不能调 `getCurrentMember()`** → 需要 memberId 的消息必须显式把 memberId 放进消息体。

## 分页

`CommonPage<T>`：字段是 `pageNum, pageSize, totalPage(单数), totalCount, list`。注意是 **`totalPage`** 不是 `totalPages`。

## 身份字段一律服务端填

昵称、头像、memberId、商品名、价格、数量等**不接受前端传**，由服务端从会话与 DB 取（防伪造）。已落地的两处：评价 `memberNickName/memberIcon`、退货申请的 `return_amount/productPrice/member_username`。

## 订单日报（后台首页「交易趋势」折线用 · 2026-10-04 批149 落）

- **端点**：`GET /order/daily-trend?days=N`（`mall-admin`，**后台登录态**；`days` **1~365、缺省 7** —— 越界在**服务端夹逼**，⛔ 不是 400）。
- **返回**：`data` = 数组，每项 `{date, orderCount, orderAmount}`；**长度恒等于夹逼后的 N**（**零单的日子补 0**，不是缺行 ⇒ 前端可直接当横轴，折线不会跳过没单的日子）。
- 🔴 **口径三件（唯一落点 = `mall-admin/src/main/java/com/dev/mall/dto/OmsOrderDailyTrend.java` 的类注释）**：
  1. 按 **`create_time`（下单日）** 分组 —— **不是支付日**；未支付单也计入「订单数」；
  2. **只算 `delete_status = 0`** —— 与后台订单列表（`OmsOrderDao.getList`）同口径；
  3. `orderAmount = SUM(pay_amount)` ⇒ **未支付单计 0**（实付口径，不是下单金额）。
- **窗口**：`[今天-(N-1) 的 00:00, 明天 00:00)` 左闭右开（⛔ 不给 datetime 列拼 `23:59:59`）。
- **判据**：`OmsOrderDailyTrendTest` 3 条（A 档桩 DAO：夹逼 / 零单补零 / 窗口半开）+ 一发变异（摘掉补零 ⇒ **2 红**，`expected: <7> but was: <2>`）；门禁 **321 → 324**（admin 68→71）。
- ⚠️ **现库读数（云机 dev / 2026-10-04 只读）**：`oms_order` 100 行 / `delete_status=0` **83** 行 / `create_time` 范围 **2018-09-13 ~ 2026-09-27**；按日分组样例 `2026-09-27 → 2 单 / 7393.00`、`2026-09-25 → 11 单 / 43736.40` ⇒ 分组正确。🔴 **最近 7 天（09-28~10-04）恰好 0 单**（最新单在 09-27）⇒ 该端点今天在 dev 上会回**7 个全 0 的日子**，这是**如实**、不是缺陷。
- **消费方**：`mall-admin-web` 的 `src/views/home/index.vue` 的 `getLineChartData()`（现读是批57 拿掉写死假数据后的空态 + 显式空态）—— 端点落地后该处只需「改成发真请求 + 按 `datePickerRange` 传参」，其余绑定不动。

## 文档清单与状态

| 文件 | 覆盖 | 状态 |
|------|------|------|
| [seckill.md](seckill.md) | 秒杀 C 端 + 管理端预热/余量/校对 | ✅ 已按代码实测 |
| [product-admin.md](product-admin.md) | 后台 **SKU 显式删除**两条路由 / 四类拒绝文案 / 与批15「少提交不删」的分工 | ✅ 三条判据 + 两处变异各咬一条（09-24 批22，`SkuDeleteGuardIT` 3/3）；⚠️ 真点与经网关未验 |
| [comment.md](comment.md) | 评价提交/列表/审核 | ✅ **已补**（2026-09-22 逐文件读码，行号当场核过；行为侧端到端证据属 `8919ae5`）。🔴 **2026-10-01 批104 更正：原写「⬜ 待补」是陈账 —— 文件已在（8.2 KB）** |
| [payment-refund.md](payment-refund.md) | 支付回调、落账幂等、退款 | ✅ **已补**（2026-09-22 逐文件读码；幂等三条已进回归网 `PaymentCallbackIT`）。🔴 **2026-10-01 批104 更正：原写「⬜ 待补」是陈账 —— 文件已在（13.4 KB）**；⚠️ 真实支付宝通道仍未验 |
| [search.md](search.md) | ES 检索、高亮、热搜词、**§7 BUG-B5 变更（分批导入/高亮消毒/热搜配额/`delete` 改 POST）** | ✅ 检索/分词/高亮（Q3）与热搜词/防刷（Q3b §6）均已实测；🟡 **§7 是 BUG-B5 的代码事实，行为未实测** |
| [member-order.md](member-order.md) | 下单、订单列表/详情/取消、购物车、浏览记录、促销分摊、**§5 验证码/领券/分页批量入参的契约** | ✅ **归属校验与 BUG-B1 九条按 2026-09-21 实测**；✅ §5（BUG-B4）**已黑盒实测**（验证码三档 09-21/09-22 两轮读数 + XFF 不换桶实验、分页批量 `T-29`/`T-30`、领券原子性有 `CouponGuardIT`）；登录/地址只列了鉴权前提，细目按需再补 |
| [ai.md](ai.md) | **AI 通道（批66）**：换票 `POST /member/ai/ticket`、对话流 `POST /mall-ai/chat/stream`（SSE 四类帧）、内部校验 `/internal/ai/ticket/verify`；错误判别表、网关静态路由与白名单读数、Nacos 五键与 fail-loud | ✅ 批66 代码已落 + 三条后端判据已实测（文中 §6）；🟡 真流式三格与 H5 W1~W4 待验证方复跑（模型 key 被 StepFun 回 401，外部件） |
| [api-doc-knife4j.md](api-doc-knife4j.md) | **接口文档面自身**：Knife4j/springdoc 的装配形状、**314/314 的注解覆盖率**、三处已知缺口（portal 扫描包 / 五处查询 POJO 未摊平 / 文档口匿名可达）与归属批 241/242/243 | 🟡 2026-10-08 审查轮立。覆盖率数字属**源码级实测**（脚本逐文件比对）；三处缺口的**后果**未起服务读数，等批241 的 IT 才翻 ✅ |


## 后台批量关单与发货的两道同集守卫（2026-10-13 批337）

| 口 | 改前 | 现在 | 判据 |
|---|---|---|---|
| `POST /order/update/close`（`mall-admin` `OmsOrderServiceImpl#close`） | 只按 `delete_status=0 AND id IN ids` 就置 4 ⇒ **已付款/已发货的单也能被静默关掉**，而这条路径不放库存、不退券、不退积分、不退款（钱已收） | ① 前置查询与 **UPDATE 的 WHERE 都带 `status=0`**（CAS 只写在读的一侧等于没写：两句之间支付回调把单改成 1，照样关得掉）；② CAS 少改到行 ⇒ 点名「哪些单在提交期间被支付」并**整笔作废**（新增 `@Transactional(rollbackFor=Exception.class)`，历史行一起回滚）；③ 空 `ids` 直接返回 0（MBG 的 `andIdIn(空列表)` 会抛成裸 HTTP 500） | `OrderCloseStatusCasTest` 5 条 + 既有 `OrderCloseSameSetIT`（真表钉「已删单不留幽灵历史」）；变异 M6（去掉 UPDATE 的 `status=0`）⇒ 红 1/5 |
| `POST /order/update/delivery`（同文件 `#delivery`） | `AND status = 1` 只在 SQL 里，历史行却对**全部提交 ids** 照插 ⇒ 未付款/已关闭的单被记成「完成发货」（库里 0 行改动、操作日志里发货完成）。批181 给 `close()` 修过同一形状，这一支漏了 | 先按 `id IN ids AND status = 1` 圈出真会被改到的那批，UPDATE 与历史行**严格同集**；一条都不合法 ⇒ 业务失败（⛔ 不再回 `code:200`）；空提交 / 订单号全空 ⇒ 当场拒 | `OrderDeliverySameSetTest` 5 条（含"抓 `orderDao.delivery` 实参列表"那半，防"整个请求没执行"被判成过）；变异 M7（历史行退回全量）⇒ 红 1/5 |

⚠️ **用户 2026-10-13 拍板**：关单这一批**只加守卫、不做释放** ⇒ 「后台关掉的未付款单要靠超时取消 / 会员取消那条路才放货」这条口径没变；要不要把两条取消路径统一（含释放与退款语义）是另一个决定，登记在 `原收尾清单 09` §6 A 段第 4 行。
