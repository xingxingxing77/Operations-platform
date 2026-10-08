# 商品评价接口（C 端提交/展示 + 后台审核）

> 素材来源：2026-09-22 09:0x~09:1x 逐文件读码（`文件:行号` 全部当场核过）；行为侧的端到端证据属**阶段二 `8919ae5`（2026-09-20，已实测）**，本轮没有重跑接口。
> 全仓约定：失败体是 **`HTTP 200` + body `code:500`**（`Asserts.fail` → `ApiException`），只有网关/Sentinel 拦截才是真非 2xx。

## 1. 接口清单

| 方法 | 路径 | 登录态 | 代码落点 |
|---|---|---|---|
| 提交评价 | `POST /mall-portal/comment/create` | **需要会员 token** | `mall-portal/.../controller/PortalCommentController.java:32-36`（类上映射 `:25` = `/comment`） |
| 商品评价列表 | `GET /mall-portal/comment/list/{productId}` | **匿名可读写**（在网关白名单内） | 同文件 `:39-45`；白名单行 `mall-gateway/src/main/resources/application.yml:82` = `"/mall-portal/comment/list/**"` |
| 🔴 **我的评价** | `GET /mall-portal/comment/my?pageSize=&pageNum=` | **需要会员 token**（批239 新增，⛔ 不在网关匿名白名单） | `PortalCommentController.java:55-61` → `OmsPortalCommentServiceImpl.java:123-126` → `dao/PortalCommentDao.xml:63-83`（`selectByMember`） |
| 🔴 **待评价的订单商品行** | `GET /mall-portal/comment/pending?pageSize=&pageNum=` | **需要会员 token**（批239 新增） | `PortalCommentController.java:66-73` → `OmsPortalCommentServiceImpl.java:134-137` → `dao/PortalCommentDao.xml:36-54`（`selectPendingOrderItems`） |
| 后台评价分页 | `GET /mall-admin/comment/list` | 需要后台 token | `mall-admin/.../controller/AdminCommentController.java:29-36` |

| 后台评价分页**按品牌筛** | `GET /mall-admin/comment/list?brandId=`（批172 新增位；不传时与改前逐字同结果） | 需要后台 token | 参数落点 `AdminCommentController.java`（`@RequestParam(required = false) Long brandId`）；SQL 口径 `dao/PmsCommentAiListDao.xml` 里那条 `EXISTS`（⛔ 不用 JOIN：JOIN 会让分页行数与 total 虚高） |
| 品牌行的两个数字 | `GET /mall-admin/brand/counts?ids=1,2,3`（批172 新增，**只读**） | 需要后台 token | `PmsBrandController.counts` → `PmsBrandServiceImpl.countProductsAndComments`（守卫：去重、空集合零查询、>200 个 id **明确拒**且原话递到调用方）→ `dao/PmsBrandCountDao.xml`；口径：商品侧 `delete_status=0`、评价侧 `show_status=1` 且必须经 `pms_product` 找品牌 |
| 上/下架评价 | `POST /mall-admin/comment/{id}/status` | 需要后台 token | 同文件 `:39-44`（`showStatus` 0=不显示、1=显示） |

`create` 的请求体是 JSON（`@RequestBody`），`list` 的 `pageSize` 默认 5、`pageNum` 默认 1（**1 基**，`PageHelper.startPage(pageNum, pageSize)`，`OmsPortalCommentServiceImpl.java:76`）。

### 1.1 批239（P-42 G-2）两个 C 端读口：口径刻意与匿名列表不同

| 口 | 返回什么 | 关键口径 |
|---|---|---|
| `GET /comment/my` | 当前会员写过的评价，**含 `show_status=0`（审核中/已下架）的行** | 🔴 与商详页那条「只回 `show_status=1`」是**刻意不同**：这一条要让买家看得见"我评过的在哪"；`member_id` 只从登录态取（`OmsPortalCommentServiceImpl.java:124` 的 `getCurrentMember()`），⛔ 不许改成请求参数。返回体**不含 `member_ip`**（`PortalCommentDao.xml:57-58` 写明：那是服务端审计列，读者不需要） |
| `GET /comment/pending` | 当前会员**还能评价**的订单商品行（含商品名/图/规格/数量/单价与订单号、下单时间） | 🔴 「能不能评价」的谓词**只有一份**：`PortalCommentDao.xml:11-15` 的 `<sql id="commentablePredicate">`（`o.member_id = #{memberId}` + `o.status IN (1,2,3)` + `o.delete_status = 0`），提交口的 `selectOrderItemForComment` 与列表的 `selectPendingOrderItems` 都 `<include>` 它 ⇒ 结构上排除「列表说有、提交时说没有」的漂移。再叠加 `NOT EXISTS (SELECT 1 FROM pms_comment c WHERE c.order_item_id = oi.id)`（`:52`）排掉已评行；⛔ 不用 `LEFT JOIN ... IS NULL`（NULL 处理与 PageHelper 包 COUNT 都更易漂） |

- **未登录形态**：两口都走 `memberService.getCurrentMember()` ⇒ 抛 `NotLoginException`，由 `PortalSaTokenExceptionHandler` 转成 **`HTTP 200` + body `code:401`**（全站"未登录"口径一致，不是 401 状态码）。
  🔴 **批240 现证两层同形**（2026-10-08 15:5x，D 档真链路：portal PID 6464 + gateway PID 2316）：匿名经网关 `GET :8201/mall-portal/comment/my`、`/comment/pending`（以及 `/order/list`、`POST /cart/add`）四条都是
  `http=200 code=401 message=暂未登录或token已经过期`，**同一枪里的阳性对照** `GET /comment/list/26` 匿名 `code=200`（证明 401 是白名单判定而不是服务没起）；
  会员态带 `Authorization: Bearer <token>` ⇒ 两口 `code=200`、`data.total=0`；`POST /sso/member/cancel` 注销后同一 token 再打 ⇒ `code=401`（会话作废）。取证 `logs/2026-10-08-批240-批239三把读口的网关档.md`。
- ⚠️ **实现约束（本批第一枪现证的坑）**：`selectByMember` 的列名**必须起 camelCase 别名** —— 本仓未开 mybatis 的 `map-underscore-to-camel-case`（`PortalCommentDao.xml:60-61` 注释），不起别名会**静默回 0/null**（字段在、值没进来），那种形状最容易被断言放过。
- 判据：`mall-portal/src/test/java/com/dev/mall/portal/it/CommentReadAndOrderSearchIT.java` 六发（B 的「我的评价」里不许有 A 的行 / `pending` ⊕ `create` 同源 ⟹ 已评与不可评行都不出现 / 两口未登录都 401 / `show_status=0` 行只在我这里出现），三发变异（M1 摘通配符转义、M2 摘 `NOT EXISTS`、M3 摘 `member_id` 过滤）各有牙。取证 `logs/2026-10-08-批239-P42纯读口三件.md`。

**批174 活体读数（2026-10-05，真 JVM :8080，`brand/counts` 与 `comment/list?brandId=` 两枚口过了 HTTP 档）**：`?ids=6,51,3,58,999999` ⇒ 4 行（不存在的 999999 自然丢弃）且与库独立重算**逐格相等**；无 token ⇒ `http=401 {"code":401,"message":"缺少后台登录态"}`；`comment/list?brandId=6` total=2=库、51/999999 ⇒ 0、**不带 brandId total=4**（改前行为回归对照）。取证 `logs/2026-10-05-批174-活体读数轮.md`。

## 2. 入参与「不接受前端传」的字段

`CommentCreateParam` 只有四个字段：`orderItemId`（`@NotNull`）、`star`（`@NotNull @Min(1) @Max(5)`）、`content`、`pics`（`List<String>`）—— `mall-portal/.../domain/CommentCreateParam.java:20-34`，类注释 `:12-15` 明写「memberId/memberNickName/memberIcon 一律服务端取，防止伪造他人评价」。

落库时这些字段**全部服务端覆盖**（`OmsPortalCommentServiceImpl.java:47-65`）：`productId`、`productName`、`productAttribute` 取自订单项，`memberId`/`memberNickName`/`memberIcon` 取自登录会员，`memberIp` 取请求地址，`showStatus=1`、`readCount/replayCount/collectCouont=0`、`createTime=now`。
⇒ **前端传任何身份字段都不会生效**，这是防「给别人的订单刷好评」的主防线。

## 3. 三条校验与两层防重复

1. **订单项归属 + 可评价状态**：`portalCommentDao.selectOrderItemForComment(orderItemId, member.getId())` 返回 null 即失败，文案「该订单项不可评价：不属于当前会员，或订单未支付/已取消」（`:43-46`）⇒ 归属与支付状态一条 SQL 内判完，不给「越权评价他人订单项」留缝。
2. **应用层之外的唯一索引**：`insertSelective` 捕获 `DuplicateKeyException` → 「该订单项已评价过」（`:66-70`）。类注释 `:26-27` 把分工写死了：**应用层查重只为友好提示，真正防并发重复的是 `pms_comment.uk_order_item`**。
3. **列表可见性**：C 端列表只出 `show_status = 1`，按 `create_time desc` 排序（`:78-79`）⇒ 后台 `/{id}/status` 置 0 后匿名列表立刻归零（阶段二实测过：下架后匿名列表归零、上架恢复）。

⚠️ 一个易踩的实现细节：`content` 在 MBG 里属 **BLOB 列**，列表必须走 `selectByExampleWithBLOBs` 才带得出正文（`:80-81`）；换成 `selectByExample` 会得到「有列表但正文全空」。

## 4. 表结构变更（已执行，勿重复）

`document/sql/upgrade-comment.sql:7-11` 给 `pms_comment` 加 `member_id`、`order_item_id` 两列 + `idx_member_id` + **唯一键 `uk_order_item(order_item_id)`**；文件头 `:2` 记着原表 15 列且两者皆无、`:5` 是加唯一键前必须先跑的历史重复检查、`:6` 是回滚语句。
🔴 该 DDL 属**已批准且已执行**的历史变更（阶段二），本轮不新增任何 DDL。

## 5. 已知现状（不是缺陷，但会误导人）

- `memberIp` 用 `request.getRemoteAddr()`（`OmsPortalCommentServiceImpl.java:85-88`）⇒ **经网关访问时这是网关的地址**，不是客户端真实 IP；要落真实 IP 需网关传 `X-Forwarded-For` 并在此处改取值口径（与 `WebLogAspect` 的 `T-37`/IP 口径同源问题，见 `docs/backend/observability.md`）。本轮只读码确认，**未实测**。
- 🔴 **批53 更正本行两处过期口径**（旧句原文照留，按 `AGENTS.md` §6 第 6 条分档给依据）：`pics` 存的**不是 URL、是对象 key**，逗号拼接一列 —— 源码级现证 `OmsPortalCommentServiceImpl.java:59-63`（先过 `MemberMediaKeys.assertOwnedKeys(param.getPics(), member.getId())`：只收本账号从 `/member/file/upload` 传出来的 key，外链/别人的 key/带查询串的 URL 全拒，再 `String.join(",", ...)` 入库）；现库级现证（09-28 03:2x，**云机库 `mall`** 一条只读聚合 `select`）：`pms_comment` 共 **4** 行 = 空 1 / `http%` 全 URL **1** / `member/%` 新 key **2** / 其它形态 0 ⇒ **两种形态并存**，展示侧必须兜「key 拼 host / 已是绝对地址原样 / 历史 host 前缀改写」。🔴 而「**H5 侧没有可用上传通道**」这句已作废：C 端会员态上传口早在后端批29 乙组落地（`mall-portal/.../MemberFileController.java:43` = `POST /member/file/upload`，只回 key），第三个前端仓 `mall-agent-web` 已消费（`src/apis/member.ts:112-115`）⇒ 缺的一直是**前端接线**，不是后端口；连带现证一处真缺陷：H5 展示侧 `mall-app-web/src/components/comment-section.vue:28` 把 `pics.split(",")` 直接当 `:src` ⇒ **库里那 2 行 key 今天在 H5 是图裂的**（该更正记在 `docs/decisions.md` D66）。旧句：「`pics` 目前只是『把 URL 逗号拼接存一列』（`:57-59`），H5 侧没有可用上传通道（阶段七待办：评价图片上传）。」 🔴 **批56 升档**：本行结论从「源码级 + 现库级」升到**运行时级** —— 经网关实测 `POST /member/file/upload` 匿名 `code:401`、会员态只回裸 key（`member/12/20260928/81792a5e…png`）、HTML 伪装 `.png` 被 `code:404` 按文件头拒、真 PNG 配 `.txt` 名仍成功且服务端自己命名；`POST /comment/create` 带外链 pics 被 `code:500 图片地址不合法：只允许引用本账号上传的图片` 拒、带真 key 成功（新行回库 `pics` 为裸 key），`GET /comment/list/{productId}` 的 `data.list[].pics` 原样回 key；H5 无头 Chrome 实测三枚 key 图 `naturalWidth = 1/2/8` 全 > 0 ⇒ **D66 那条图裂已实测修复**。⚪ legacy 全 URL 那一支无可测样本（`pms_comment.id=1` 指的对象在 MinIO 里本就 404），该分支只有离线判据覆盖，不许写成已实测。读数在 `logs/2026-09-28-批56-带图发评价端到端与像素档并翻面plan03三条过期口径.md` §4。 🔴 **批57 补后台读侧档**：`mall-admin-web` 评价面板（`views/pms/comment/index.vue`，表头 12 列含第 4 列「评价图片」）整页重挂后逐行现证 —— key 形态行 `naturalWidth = 8 / 1`（与对象真实尺寸一致）、legacy 404 行显「加载失败」且 `imgN=0`、空 `pics` 行显「无图」，`?productId=1` 回 0 行做阴性对照（证明筛选生效、也证明上一版探针「三次同一枚图」是没重挂而非应用缺陷）⇒ **M1「评价图片上传通道」三格全结**。 🔴 **批58 补齐最后两格**：① H5 展示侧对"取不到的图"不再留白 —— `comment-section.vue` 加 `.pic-slot` + `@error` + 「图片加载失败」，无头 Chrome 前后对比现证（before 零节点无提示 / after 槽位 70×70 且文案可见，好图行 `naturalWidth=8/1` 不动）；② PC 的**写侧**在页面上真点通 —— 登录 200 → `#/member/order/97` 的「评价」按钮 → `DOM.setFileInputFiles` 喂 4×4 真 PNG → 缩略图 `naturalWidth=4` → 提交 `comment/create` 200 → 库里 `order_item_id=133` **只有 1 行**且 `pics` 是裸 key（探针发了两次 create ⇒ 这条同时现证**后端去重真挡住重放**）。读数在 `logs/2026-09-28-批58-M4之前收尾轮.md` §4。
- 本模块**没有进回归网**：`docs/testing.md` §5 的 Q5 清单不含评价链路，重复评价的唯一索引防重目前只有阶段二的黑盒证据 + 代码证据。
