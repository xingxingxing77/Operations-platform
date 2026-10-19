# 后台 SKU 显式删除（`mall-admin`，批22）

> 一句话：**「删一条规格」从 2026-09-24 起是点名调用，不再是「提交里少一行」。**
> 一手读数见 `logs/2026-09-24-批22-SKU显式删除端点与前端点名调用.md`；取舍见 [decisions.md D52](../decisions.md)。

## 1. 两条路由、一段守卫

| 路由 | 谁调 | 鉴权 |
|---|---|---|
| `DELETE /internal/product/{pid}/sku/{skuId}` | 服务间 / 运维 / 自动化 | `X-Mall-Internal-Token`（mall-common 的 `InternalAuthConfig` 对 `/internal/**` 统一拦截，缺/错凭据 = **HTTP 401**） |
| `DELETE /sku/delete/{pid}/{skuId}` | 后台页面（`mall-admin-web` 商品页删除按钮） | ✅ **09-25 批28 起已收口**：admin 自身接上登录守卫（`AdminAuthWebConfig`：直连端口匿名 ⇒ 真 HTTP 401，D52 代价① 的归属解法）。~~与 `/sku/update/{pid}` **同一档**：admin 自身没有登录鉴权（`T-13` 既有未修项）~~ —— 旧口径存档，判据读数待验证方 |

两条都进 `PmsSkuStockService.deleteSku(pid, skuId)`（`PmsSkuStockServiceImpl.java:101-136`），守卫只有一份实现 —— 换一条路**不能**绕过判定。
浏览器不可能拿到内部凭据（后台前端的既有口径：`mall-admin-web/src/apis/returnApply.ts:47`），所以页面走的是第二条；这条不是"新造的匿名写入口类别"，它替代的是页面上本来就在发的 `/sku/update` 匿名写。

## 2. 响应壳与语义

| 情况 | HTTP | body |
|---|---|---|
| 删成功 | 200 | `{"code":200,"data":1}`（`data` = 受影响行数，恒 1） |
| 被拒（下面四种之一） | **200** | `{"code":500,"message":"<为什么没删>"}` |
| 内部路由缺/错凭据 | **401** | 不是 200+code（内部接口要的是可程序化判别的状态码，`InternalAuthInterceptor.java:85`） |

被拒的四类，`message` 逐类不同（刻意不合并成一句"删除失败"）：
1. 商品不存在或已删除；
2. `SKU 不存在或已被并发删除：<id>`；
3. `SKU <id> 不属于商品 <pid>`；
4. 锁定量非零：`>0` ⇒ `该 SKU 仍有锁定库存 N（在途订单占用），不能删除：<skuCode>`；`<0` ⇒ 账面异常行，本入口不删（那是 `/internal/stock/anomalies` 要点名暴露的一手证据，见 D51 代价段②）。

## 3. 三条硬边界（每条都有在网断言）

| 边界 | 实现位置 | 断言 |
|---|---|---|
| **只删点名的那一行**：不改 `pms_product` 任何账面、不级联兄弟行 | `PmsSkuStockDao.xml` 的 `deleteByIdIfIdle`（`WHERE id AND product_id AND IFNULL(lock_stock,0)=0`） | `SkuDeleteGuardIT#namedDeleteRemovesExactlyThatRow` |
| **判定与删除在同一句话里**：先 SELECT 再 DELETE 会在两句之间被下单插进来锁住货，删掉的就是在途订单的货 | 同上（守卫写在 WHERE，不写在前置查询）；归类原因只在删到 0 行时回读一次 | 变异 M-B 摘掉 `product_id` ⇒ 该判据当场红 |
| **`lock_stock` 无写入口**（拍板 #5 照旧） | `deleteSku` 只 DELETE 单行，`lock_stock` 不出现在任何 SET 里 | `SkuDeleteGuardIT#inFlightAndAnomalyRowsCannotBeDeleted`；变异 M-A 摘掉锁定条件 ⇒ 判据2、判据3 各红一条 |

`IFNULL` 不是可省的装饰：`lock_stock` 可空，NULL 参与比较会因三值逻辑让该行**静默删不掉**（服务层的报错文案会误指成"锁定中"）。`SkuDeleteGuardIT` 里 `lock_stock IS NULL` 的行断的是**允许删**。

## 4. 与批15 的分工（🔴 两条语义并存，不许互相覆盖）

| | 钉的接口 | 语义 |
|---|---|---|
| 批15 判据①（**批298 补齐到七类**） | `POST /product/update/{id}` | payload **没带**那一类 ⇒ 整类不碰（少一行 SKU 不删，`T-42` 的收口）。⚠️ 受同一守卫的**七类** = SKU + 阶梯 + 满减 + 属性值 + 会员价 + **专题关联**（`cms_subject_product_relation`）+ **优选专区关联**（`cms_prefrence_area_product_relation`）；后两类此前是"守卫在、判据不在"（夹具里没有它们的行，摘掉那两处守卫判据照样全绿）⇒ 批298 补夹具 + 两向断言（`ProductUpdateGuardIT:182-235` / `:209-235` 两条各自有牙：只摘专题红 1、只摘优选专区红 2） |
| 批15 判据②（批298 补一类） | 同上 | 带了但是 `[]` ⇒ 整类清空（批298 把 `cms_subject_product_relation` 也纳入断言的清空档，并拿**未提交**的优选专区做同一次调用里的反向对照） |
| **批305 · T-42 同族的第三处** | `POST /productCategory/update/{id}` | payload **没带** `productAttributeIdList` ⇒ 该分类的筛选属性**保持原样**（改前是"缺键"与"空数组"挤在同一支 ⇒ **静默清空**）；带了 `[]` ⇒ 清空；带了非空 ⇒ 替换。落点 `PmsProductCategoryServiceImpl.update`，判据 `PmsProductCategoryUpdateGuardTest` **3 条**（缺键不删 / 空数组删不插 / 非空替换，两发变异各自有牙）。⚠️ 同族里**另两处判为非缺陷**：`UmsRoleServiceImpl.allocMenu/allocResource`（**专用 alloc 端点**，参数本身就是全量关系表；且 `null ⇒ NPE 500` 响亮，事务在接口上）、`SmsCouponServiceImpl.update:140-154`（`useType` 门控 + `null ⇒ NPE 500`，**响度不同**） |
| **批22** | `DELETE /sku/delete/{pid}/{skuId}` | **点名**删一行 ⇒ 只删那一行 |

页面侧因此改成了：删除按钮先点名删、成功后才把行从本地列表摘掉（`src/views/pms/product/components/ProductAttrDetail.vue:459-479`）。旧写法 `splice` 之后随整份表单提交，在批15 之后会表现成「提示保存成功、规格还在」。
`[]` 那一档仍然有效且与本条不冲突：全删就是逐条点名删完，此时提交 `[]` 清的是空集。

## 5. 未验清单

- ⚠️ 浏览器真点一次删除按钮（含被拒时的 toast 文案与"列表不摘行"）：本轮只跑了 `npm run type-check`（退出 0），没起 `:5173`。
- ⚠️ 经网关 `:8201/mall-admin/...` 的真 HTTP 读数：判据走的是 MockMvc 上下文内分发 + 真 MySQL（Testcontainers）。
- ⚪ 并发下单撞删除的窗口：WHERE 守卫在结构上排除了它，但本轮没有真并发用例（16GB 档不支持再起一轮 D 档）。

---

## 6. 商品写成功后的 ES 单条刷新（批21 乙档，机制与取舍见 [decisions.md D53](../decisions.md)）

| 写口 | 会不会刷 ES | 刷成什么 |
|---|---|---|
| `POST /product/update/{id}` | ✅ 事务**提交之后**（afterCommit） | 该行 `delete_status=0 且 publish_status=1` ⇒ `POST /internal/esProduct/create/{id}`；否则 ⇒ `POST /internal/esProduct/delete/{id}` |
| `POST /product/create` | ✅ | 同上（新建未发布的商品会走删除那一支，幂等） |
| `POST /product/update/publishStatus`（批量上下架） | ✅ 逐个 id | 下架 ⇒ **删文档**；上架 ⇒ 重建 |
| `POST /product/update/deleteStatus`（批量软删） | ✅ 逐个 id | 同上 |
| `updateRecommendStatus` / `updateNewStatus` / `updateVerifyStatus` | ⛔ 没挂钩（D53 代价 ③，已知缺口） | 靠手工 `importAll` 兜底 |

- **调用方是 mall-admin 不是页面**：走 Feign + 服务发现，🔴 不经网关，带 `X-Mall-Internal-Token`（`SearchIndexFeignConfig` 注入，值只在 Nacos/环境变量，仓库里是 `${MALL_INTERNAL_TOKEN}`）。**这条凭据绝不进前端产物**（D52 同一条理由）。
- **失败语义**：重试共 4 发、退避 1s/5s/15s；仍失败 ⇒ `LOGGER.error` + 计数 `product.index.sync.fail{action=index\|remove\|dropped}` + **落一行 `pms_es_sync_fail_log`（`status=PENDING`）**，**业务写不回滚、不报错**（本批实测：停掉 mall-search 后改价仍 `HTTP 200 + code 200`、DB 落了新值、ES 保持旧值）。
- **开关**：`mall.search.index-sync.enabled`（默认 `true`）；`false` ⇒ 退回改前行为（只写 DB）。🔴 开关**只关"自动刷"**，§7 那条运维重放照旧走得通（批24 单测钉住）。
- **兜底**：`POST :8081/internal/esProduct/importAll`（要带内部凭据）仍是全量收口手段；批24 起「队列满丢弃」「停机时队列里没跑完」也各落账 ⇒ 可以用 §7 逐条补，不必每次拉全量。
- **判据**：`ProductIndexSyncServiceTest` 14 条（afterCommit 时机 / 下架软删走删除 / 失败体 `code:500` 与传输异常各重试 4 发后放弃 / 中途成功即停 / 关档不发调用 / 批24 新增七条见 §7），两处变异各咬一条；E 档端到端读数见 `logs/2026-09-24-批21-ES单条同步乙档.md`。

## 7. ES 同步失败账与重放（批24，取舍见 [decisions.md D54](../decisions.md)）

表 `pms_es_sync_fail_log`（`document/sql/upgrade-es-sync-fail.sql`，台账 `docs/database/schema-changes.md` 第 8 行）。
一句话：**「ES 现在欠谁一次刷新」从一句日志变成一张可对账的表**。

| 路由 | 谁调 | 鉴权 | 语义 |
|---|---|---|---|
| `GET /internal/product/index-sync/failures?status=&limit=` | 运维 / 巡检 / 自动化 | `X-Mall-Internal-Token` | 读失败账。`status` 只认 `PENDING`/`RESOLVED`，**拼错一律归一成"不限状态"**（拿它当条件就是静默查空）；`limit` 上界 200 |
| `POST /internal/product/index-sync/replay?limit=` | 运维 | 同上 | 把 PENDING 的商品**重新入队**（异步，最坏 4 发 21 s 不在请求线程里等）。返回 `{pendingProducts, enqueued, stillPending}` = 入队那一刻的读数，**不是终态**；销账由刷成功那一刻自己做 |

- **落账的四个出口**：`give_up`（重试到上限）/ `queue_full`（队列满被丢弃）/ `task_error`（任务自己抛）/ `shutdown`（停机时队列里的残留）。
- **一个商品最多一条 PENDING**：先 `UPDATE` 命中就不 `INSERT` ⇒ 反复重放不把表撑大；`RESOLVED` 是历史，不再被累加。
- **销账范围**：某商品刷成功 ⇒ 它名下 PENDING 全部标 `RESOLVED`（`replay_time` 落时刻），**行不删**（留"什么时候欠过、欠几次"）。
- 🔴 **旁账不许带倒主链路**：`queue_full` 那条的写入发生在**业务线程**上（拒绝回调就跑在调用方线程），所以整个落账包在 `try/catch` 里 —— 表没建、库挂了，最差退化成本批之前的"只告警"。
- **为什么不做成定时自动重放**：丢刷新的两个触发条件（重启、一次改上千商品）都是**事件**而不是**周期**，自动重放只会引入一条没人看的定时链路；判据与代价记 D54 代价段。
- **判据与变异**：`ProductIndexSyncServiceTest` 批24 新增 7 条 + `EsSyncFailLogIT` 5 条（真表：列名↔字段、累加语义、销账范围、去重取数、守卫）。变异 **M-C**（摘 mapper XML `bumpPending` 的 `AND status='PENDING'`）⇒ IT 一条红；**M-D**（`executor.execute` 改回 `submit`）⇒ 单测两条红（拒绝回调拿不到商品 id）。取证 `logs/2026-09-24-批24-ES同步失败账与重放.md`。

### 7.1 ✅ 真服务端到端（2026-09-24 23:0x）

批24 那五条 IT 是 `MockMvc` + Testcontainers 真表 ⇒ **表是真的，但 search 那一跳不是真进程间的 HTTP**；这一格补的就是那一跳，外加端点走真 socket、真 `X-Mall-Internal-Token`。

**形态：不停任何人的服务。** 本机那四枚（gateway :8201 / portal :8085 / admin :8080 / search :8081）是并发会话在跑的，停不得 ⇒ 改为**另起一枚 admin**：`--server.port=18080 --spring.cloud.nacos.discovery.enabled=false`。这一枚解析不到 `mall-search`，同步**必然**失败；已在跑的 :8080 那枚可达，充当"故障恢复之后"的重放方。目标商品 `id=27`（SQL 现证：0 条会员价、4 条 sku、上架未删）；触发用 `POST /product/update/recommendStatus` 而**不是** `/product/update/{id}` —— 后者是先删后插语义，最小 payload 会静默删掉兄弟行。

| 步骤 | 一手读数 |
|---|---|
| 阴性对照：:8080 置 `recommendStatus=0`（search 可达） | `http=200 code=200 data=1`；DB `recommand_status=0`；ES `pms/_doc/27.recommandStatus=0`；**失败账 0 行** ⇒ 成功路径不落账（这条不跑，"落账"就恒真是噪声） |
| 落账：:18080 置回 1（search 不可达） | 业务写照样提交（DB=1）、**ES 停在 0** = 真偏差；30 s 后 `PENDING=1`：`product_id=27 reason=give_up action=index attempts=4`，`last_error=ServiceUnavailable: [503] during [POST] to [http://mall-search/internal/esProduct/create/27]` |
| 读账：`GET .../failures?status=PENDING` | `http=200` + 1 行（凭据是 Nacos `mall-admin-dev.yaml` 的 `mall.internal.token`，64 字符，不进仓库不进对话） |
| 重放：`POST :8080/.../replay?limit=20` | 返回 `{pendingProducts:1, enqueued:1, stillPending:1}` ⇒ 🔴 **`stillPending` 是入队那一刻的读数，实测确认不是终态**；8 s 后 `PENDING=0 / RESOLVED=1`、`replay_time=23:05:07`、**ES 回到 1 = 与 DB 一致** |
| 🔴 变异：在**不可达**那枚上 replay | 行仍 `PENDING`、`attempts` 4→**8**、不新增行 ⇒ 证明 replay 真去打了 search，不是"盖章已解决" |
| 同一条欠账再失败一次 | `attempts` 8→**12**，仍然**只有一条**行 ⇒ `bumpPending` 的先 UPDATE 再 INSERT 在真表上成立 |

两条纸面没有、本轮才有的运维口径：
1. 🔴 **重放必须挑「search 可达」的那枚实例调**。账在共享库里，但执行的是**被调实例自己的**线程池与自己的服务发现 —— 在解析不到 search 的实例上 replay，只会把 `attempts` 越滚越大（实测 4→8），且响应码照样 200。
2. **API 参数名 `recommendStatus` 与 DB 列名 `recommand_status` 不同形**：拼成列名得到 `http=400` + Spring 默认错误体（不是 `CommonResult`），别读成"鉴权失败"。

留下的账面：云机 `pms_es_sync_fail_log` 有 **2 条 `RESOLVED`**（都是商品 27，`attempts` 4 与 12）⇒ 按设计**行不删**，那是"什么时候欠过、欠几次"的历史；`PENDING=0`。商品 27 的 DB 与 ES 都已回到开工值（`recommand_status=1`、`price=2699.00`、`pms.price` 全程未动）。

## 核验记录只读口（批173）

`GET /mall-admin/product/vertifyRecord/{productId}` —— 后台商品页「核验详情」的数据源。

- 返回：`data: [{id, productId, createTime, vertifyMan, status, detail}]`，**按 `create_time` 倒序**（最近一次在最前）。
- 商品不存在/已删除 ⇒ `data: []`（⛔ 不 500、不 NPE；且服务层**一次都不查子表**）。
- ⛔ 无分页：单件商品的核验记录条数是个位数（真要分页另立一批）。
- 数据面：表 `pms_product_vertify_record`（T-54 之外的既有表，⛔ 本批零 DDL）；写侧早就在 `PmsProductServiceImpl.java:368-380`（改核验状态时 `insertList` 落记录）。

**批174 活体读数（2026-10-05，真 JVM :8080）**：商品 1/2 各回 1 行与库原行逐格一致；不存在 999999 ⇒ 空表；无 token ⇒ `http=401`。⚠️ `createTime` 序列化成 **UTC ISO**（库 `2018-04-27 16:36:41`（+08:00）= JSON `2018-04-27T08:36:41.000+00:00`）——同一时刻两种写法，不是错位；展示时区转换归前端。取证 `logs/2026-10-05-批174-活体读数轮.md`。

## 商品转移写口（批175）

`POST /mall-admin/product/update/productCategory?sourceCategoryId=&targetCategoryId=` —— 分类页「转移商品」按钮的数据落点（前端现为 `console.log` 空壳，接线形状见本文档与跨仓提示词）。

- **语义**：把 `sourceCategoryId` 分类下的商品**整体**移到 `targetCategoryId`（**含回收站**：不按 `delete_status` 过滤——分类撤并后回收站商品不许挂空分类）；`@RequestParam` form 参数，同 `update/deleteStatus` 族。
- **守卫**（违反回 `code:500` + **原话**，批159/172 同口径）：① 两枚 id 必填；② 源 ≠ 目标；③ 目标分类必须真实存在——守卫失守**一次都不写**（⛔ 不许把 `product_category_id` 写悬空/清空）。
- **幂等**：回放同一对参数（源下已无商品）⇒ `code:200 data:0`，**0 行也是成功**（⛔ 不照抄 `update/deleteStatus` 的 count>0 否则 failed）。
- **两列同改**：`product_category_id` + 冗余列 `product_category_name`（不同步就滞留旧分类名）；移动的行随后刷 ES 文档（`EsProduct` 两格都带分类字段）。
- **事务**：`@Transactional(rollbackFor = Exception.class)`（impl 上，同 `update()` 族）。
- 判据 `ProductCategoryTransferTest` 4 条 + 变异 M1/M2 各有牙（还原核 4/4）；门禁 370→**374**。HTTP 档零写四格已实测（401 / 两条守卫原话 / 空源 success(0)）；**正写格未量**（要写共享 dev 库，待授权）。取证 `logs/2026-10-05-批175-商品转移写口.md`。


## 价检操作日志（批178）

`GET /mall-admin/product/operateLog/{productId}` —— 商品「改价历史」的数据源（后台商品详情可挂时间线）。

- **表**：`pms_product_operate_log`（宏原设计四维价检：`price_old/new`=市场价、`sale_price_old/new`=销售价、`gift_point_old/new`、`use_point_limit_old/new` + `operate_man`）。
- **写侧**（批178 补上）：`POST /product/update/{id}` 时四维任一**真**变化 ⇒ 记一行 old→new + 操作人（当前后台登录 id，系统内调用 ⇒ `system`）。🔴 selective 语义：表单没提交的维度（null）不算变化；BigDecimal 按 `compareTo` 判等（scale 不是变化）。
- **范围**：⛔ 表里没有库存/上下架列——那两类操作的日志不在这张表（要做得另立设计，DDL 归 DBA）。
- **读侧口径**：商品不存在 ⇒ `data: []`（一次都不查子表）；按 `create_time` 倒序；⛔ 无分页。
- 判据 `ProductOperateLogTest` 6 条 + 变异 M1/M2 各有牙（还原核 6/6）；门禁 379→**385**。活体零写三格已实测（401/空表形状/表计数 0/0）；**正写格未量**（真实改价或授权后补）。取证 `logs/2026-10-05-批178-商品价检操作日志.md`。

## 商品转移写口·按 ids 形态（批180）

`POST /mall-admin/product/update/productCategoryByIds?ids=&categoryId=` —— 商品列表「批量操作→转移到分类」的落点（批175 的 `/update/productCategory` 是「整类→整类」形态，两者并存服务同一功能的两种勾选面）。

- **语义**：把勾选商品移到目标分类（两列同改 + ES 刷，同批175）。
- **守卫**：ids 非空、目标分类存在，违反回 `code:500` 原话；0 行（勾选商品已在目标分类）⇒ `code:200 data:0`，幂等。
- 🔴 UPDATE 条件 = `(id IN ids AND category ≠ target) OR (id IN ids AND category IS NULL)` —— SQL 三值逻辑下只写 `<>` 会漏掉分类为 NULL 的商品。

## 「查看」按钮的数据源（批180 决策：复用 updateInfo，不另加端点）

`GET /mall-admin/product/updateInfo/{id}`（`:42`）返回完整 `PmsProductResult`（商品主档 + sku/阶梯/满减/会员价/属性全量集合）——查看与编辑是同一份数据的两种渲染，⛔ 不再开第二个只读端点（多一个接缝多一份判据债）。前端「查看」直接复用该口，只读渲染即可。

## MinIO 删除级联缩略图变体（批180）

`POST /mall-admin/minio/delete` 删原图时**级联删** `key!cc_350x449.ext` 变体（上传侧成对写入的对象）。变体删除尽力而为：失败只 warn 不回滚请求（原图已删除，重试无意义），孤儿留给对账。objectName 本身含 `!cc_`（即变体）时不级联。活体验证：真上传 1x1 PNG ⇒ 原图+变体都 200 ⇒ 删 ⇒ 双双 404（改前变体留孤儿 200）。

## 阶梯价行与 SKU 改库存的下限（批336 · 三仓审查第一批）

两条都是**资损面**，判据进门禁档：`PmsProductLadderRowGuardTest` 5 条 + `PmsSkuStockConcurrentLockTest` 4 条（admin 侧）、`LadderPickUsableRowTest` 5 条（portal 读侧）。

| 面 | 现行口径 | 落点 |
|---|---|---|
| 阶梯价提交 | `product/create` 与 `product/update/{id}` 的 `productLadderList`：**每行 `count >= 1` 且 `0 < discount < 1`**，否则当场业务失败并报出「阶梯价格第 N 行」；`null` / 空列表按 T-42「只改不删」放行（= 这次不动阶梯价） | `PmsProductServiceImpl#assertLadderRowsUsable`，`create()` 与 `update()` 各调一次，**都排在任何写之前** |
| 阶梯价算价 | 门户命中前先滤坏行：`count<1`、`discount` 为 `0` / `1` / `>1` / `NULL` 的行不参与命中 | `OmsPromotionServiceImpl#pickLadder` + `#isUsableLadder`（`docs/api/member-order.md` 的促销口径不变） |
| SKU 改库存 | 守卫的**下限写在 SQL 里**：`stock = IF(VALUES(stock) >= IFNULL(lock_stock,0), VALUES(stock), stock)`（失败方向 = 保持原值）；服务层写后回读，发现「没生效」就报错并**整笔回滚** | `dao/PmsSkuStockDao.xml#updateList` + `PmsSkuStockServiceImpl#update`（新增 `@Transactional(rollbackFor = Exception.class)`） |

**为什么读侧还要挡一道**：写侧守卫只管今后的提交，而库里已有的占位行、被直接 SQL 改坏的行仍然在算价路径上。命中条件是「购买数量 >= 行的 count」，`count=0` 对任何数量都成立 ⇒ 优惠额 = 原价 − `discount`×原价 ⇒ `discount=0` 就是**整件免单**、`discount=NULL` 就是 NPE 成结算 500。后台商品页新增/删空阶梯行时填进去的正是 `{count:0,discount:0,price:0}`（`mall-admin-web` 的 `ProductSaleDetail.vue`），所以这条不是假想形状。

🟡 **`IF(...)` 那一半未实测**：单测档没有容器，MySQL 才评估得了这条表达式（Java 回读那一支有变异证明 M4：摘掉 ⇒ 2 条红）。补它的命令见 `logs/2026-10-13-批336-资损三件.md` 的三分法一节，或直接并入 IT 合跑那一枪。

⚪ **种子数据：量过，不清洗**：`document/sql/mall.sql` 的 `pms_product_ladder` 35 行里有 **21 行**是 `count=0 且 discount=0.00`（属 21 个商品：22/23/24/26/28~44）。逐行配对现读（`.qoder-tmp/b336/ladder_audit2.py`，含阳性对照）：这 21 个商品的 `promotion_type` 只有 `0/1/2/4`，**没有一个是 3** ⇒ 门户的阶梯分支根本不进它们 ⇒ 种子今天不构成活免单；阳性对照那一格 = 种子里确有 `promotion_type=3` 的商品 **27**，而 27 名下的阶梯行是合法的（不在坏行集合里），所以"零命中"是量出来的、不是空匹配。按 §2「共享种子不借机动」原样留着，读侧滤网已经让坏行算不出钱。真正的暴露面是**后台写路径**（`ProductSaleDetail.vue` 的占位行），那由 ① 服务端拒掉。


## 删除级联与券更新的「键在才动」（批340）

| 口 | 现在的口径（改前） | 落点 / 判据 |
|---|---|---|
| `POST /productCategory/delete/{id}` | 必须先过三关：**分类在**、**名下在册商品 = 0**（消息里带数量并指向转移口）、**子分类 = 0**；过关后**同批清** `pms_product_category_attribute_relation` 再删行。（改前：一句裸 `deleteByPrimaryKey` ⇒ 商品悬空、子分类孤儿、关系表留悬空行）| `PmsProductCategoryServiceImpl#delete`；`DeleteCascadeAndFullRowWriteTest` ①a~①d |
| `GET /brand/delete/{id}` 与 `POST /brand/delete/batch` | 名下有在册商品 ⇒ 拒（计数口径与 `/brand/counts` 同源，只算 `delete_status=0`）；批删**任一**枚不合格 ⇒ **整批拒**；空 `ids` 直接拒（⛔ 走不到 MBG `andIdIn(空列表)` 那颗裸 500）| `PmsBrandServiceImpl#assertBrandHasNoProducts`；同上 ②a~②d |
| `POST /coupon/update/{id}` | ① 先确认券在（改前不查 ⇒ 给不存在的 id 照删关系表）；② **`updateByPrimaryKeySelective`** —— 没提交的列不动（改前全行写 ⇒ 只改名把 `count/platform/type/publish_count/use_type/start_time/end_time` 清 NULL 还回 `code:200`）；③ 两支关系表：**`null` = 本次不动**、**空列表 = 显式清空（只删不插）**、非空 = 先删后插且 `couponId` 由服务端盖；④ `use_type` 判定取「本次提交优先、没提交按库里现值」（改前 `couponParam.getUseType().equals(2)` 漏传即 NPE）| `SmsCouponServiceImpl#update`；同上 ③a~③e（批158 的 7 格在改动后仍全绿）|

**为什么这套口径不新造**：分类 `update()` 里批298 已经写了「键在才动、键不在不碰」，商品侧是 `replaceOnlyWhenSubmitted`（T-42），本批只是把同一把刀补到**删除**与**券**这两个还没吃到它的口上。
🟡 **仍未证的一格**：分类/品牌删除与「同时有人把商品挪进来」之间的并发窗口是先查后改 —— 要把守卫写进 SQL 的 WHERE 需要新 DAO 方法，登记为独立一件（⛔ 不借机做）。

## SKU 账面只读对账 `/internal/stock/anomalies`（批15 拍板 #5；🔴 MO-M11-6a 扩成**双向**）

`GET /internal/stock/anomalies?limit=`（`X-Mall-Internal-Token` 守卫，`limit` 上界 = `MAX_ANOMALY_ROWS`）——
巡检用的只读口，一行 = 一个账面与「Σ在途」对不上的 SKU。`anomaly` 列三种标签（可逗号拼接）：

| 标签 | 判据 | 说明 |
|---|---|---|
| `negative_lock` | `IFNULL(lock_stock,0) < 0` | 改前无守卫 SQL 留下的一手证据（种子 sku 98 = `-24` / sku 102 = `-8` **硬跳过、不清洗**） |
| `negative_sellable` | `stock - lock_stock < 0` | 可售量为负 —— 方向是**超卖**（凭空多出库存） |
| `lock_drift` | 🆕 `lock_stock >= 0` 且 `sellable >= 0` 且 `lock_stock <> Σ在途` | 锁定值与「未支付未取消」的在途单量**对不上**（含 `lock_stock=0` 而 Σ在途 `>0` 的**欠锁**一侧，故谓"双向"） |

**Σ在途 口径（唯一真源，落点 `dao/PmsSkuStockDao.xml#selectStockAnomalies` 的 LEFT JOIN 子查询）**：
`Σ(oms_order_item.product_quantity)`，条件 = 该行所属 `oms_order.status = 0` 且 `IFNULL(oms_order.delete_status,0) = 0`，
按 `product_sku_id` 分组。🔴 **普通单与秒杀单一并覆盖** —— 秒杀下单同样落 `oms_order`/`oms_order_item`
（`SeckillOrderWriter.java:107-108`）⇒ 无需第二张表、也无需拼 Redis。
**两条口径边界（刻意）**：① `lock_stock < 0` 的行**不**叠加 `lock_drift`（否则会掩盖证据行）；
② `sellable < 0` 的行也不叠加 ⇒ 既有两类标签的读数**逐字不变**。

**读数（2026-10-17 现库 `cm-mysql.mall`，MO-M11-6a 当场实测）**：恰 **6 行** —— `98`（85/-24）、`102`（99/-8）、
`103`（99/-8）、`106`（99/-8）全 `negative_lock`（🔴 **全部来自种子** `document/sql/mall.sql:1682/1686/1687/1690`）；
`110`（lock=5）与 `229`（lock=2）为 **`lock_drift`**（两者种子 `lock_stock` 均为 `0` ⇒ **运行期漂移**，真·账实不符）。
🟠 清洗归**受控写口**（M11-6 写半）+ 用户处置；本口仍**只读**（`PmsSkuStockServiceImpl.anomalies` 注释：
「这里没有、也不该有『顺手把 lock_stock 改对』的写方法」）。
⚠️ 下游 **C1 检测器**（`ops_rules.py:148`，`source=http`）**复用本口** ⇒ 扩口后 `110/229` 会被 C1 报成
`STOCK_LOCK_LEDGER_MISMATCH` 事件。🔴 **2026-10-17 D104-6 起 C1 = `tier=REUSABLE / repairable=True`**（D104-1 写半 `/internal/ops/reconcile/stock-lock-ledger` 已启用 ⇒ 可起草修复）；证据行 98/102 仍由写口在 SQL `WHERE` 与服务层预检硬拒，⛔ 翻档不等于放开一手证据行。

**判据**：`ProductUpdateGuardIT#reconcileEndpointIsGuardedAndReadOnly` —— 无凭据 401 / 三类标签各断言 / 干净行不混入 / 报完账面原样；
**两发变异各恰红 1**（M1 摘掉 WHERE 里扩口那半 ⇒ `Expected size: 1 but was: 0`；M2 摘掉 `lock_drift` 标签那半 ⇒ `expected: "lock_drift"`），
两刀按字节还原 `sha256 93058ef9…5306` 全等 + 复跑绿 **4/0/0/0**；门禁 **614 不变**。
（`logs/` 已停用 ⇒ 取证落在 `Plan1/AUTOPILOT_STATE.md` §3 + 队列 `cursor` 注记 + 本条。）

## SKU 锁定账受控写口 `/internal/ops/reconcile/stock-lock-ledger`（MO-M11-6b / D104-1，2026-10-17）

`POST`（双门 = `/internal/**` 前缀要 `X-Mall-Internal-Token` + 整类 `@ConditionalOnProperty(mall.ops.enabled=true)`）；
注册表动作 `reconcile_stock_lock_ledger`（domain C，`risk_level=2`，`approval_required=true` ⇒ 走审批链，不是 L1 免审批档）。

```
body {"sku_id":110}
→ 200 {result:"RECONCILED|ALREADY_CONSISTENT", sku_id, lock_stock_before, inflight, updated_rows, outcome_code}
→ 409 {code:"EVIDENCE_ROW_PROTECTED|CONCURRENT_STATE_CHANGE|PRECONDITION_FAILED", failed:[…]}
→ 404 {code:"SKU_NOT_FOUND"}
```

- 🔴 **目标值不由请求体给**：`params_schema` 只声明 `sku_id` —— 「修哪个 SKU」可以点，「修成几」点不出来，
  要写成多少由写口按 Σ在途 重算（落点 `PortalOrderDao.xml#selectSkuInflightQuantity`，谓词与上面只读口
  **逐字同源**：`status=0 AND IFNULL(delete_status,0)=0`，普通单 + 秒杀单一并覆盖）。
- **证据行有两道守卫**（AGENTS.md §2）：① 服务层预检 ⇒ 给调用方一个可分辨的 `EVIDENCE_ROW_PROTECTED`；
  ② SQL 的 `WHERE … AND id NOT IN (98, 102)` ⇒ 给「以后别的调用路径」兜底。⛔ 二者不许合并成一道，
  判据也各有一条腿（走服务口的钉错误码，**直调 DAO 的那条**绕开预检、唯一承重的就是 SQL 里那一句）。
- **CAS**：`AND IFNULL(lock_stock,0) = <本事务刚读到的现值>` ⇒ 读后被人动过账面就 0 行 ⇒ 409 `CONCURRENT_STATE_CHANGE`，
  ⛔ 拿旧值当成功；现值已等于 Σ在途 ⇒ 不写、回 `ALREADY_CONSISTENT`（重复调用幂等）。
- **网关与验证**：执行器 `OpsRepairGateway#buildExecutors`（C-1）；`params.sku_id` 冻结进
  `ops_repair_execution.order_id`（列名沿用、语义 = 目标对象主键，与 C-2 的 `relation_id` 同族）；
  判定集 **L1/E**（`OpsRepairVerifier#verifyStockLockLedger`）—— L1 = 该 SKU 的 `lock_stock` == Σ在途
  （验证器**独立重算**，⛔ 不复用 portal 的 DAO），E = 证据行 98/102 的 `lock_stock` 仍**逐字**是 -24 / -8。
- **读数（本批，2026-10-17）**：portal `StockLockLedgerReconcileIT` 桩档**先红 6 格/5 红** → 首绿 **6/0/0/0 / 39.60 s**
  → **M1**（摘 SQL 的 `id NOT IN`）**恰红 1**（只有直调 DAO 那条腿红，服务层预检仍挡得住另一条 ⇒ 两道各承重）；
  **M2+M3+M4**（摘服务层预检 / 摘 CAS 现值 / 摘 Σ在途 的 `delete_status` 那半）**恰红 3**（③④⑥）→ 两枚文件按字节还原
  sha256 全等（XML `3f325719…` / Impl `9b1e7f26…`）→ **复绿 6/0/0/0 / 43.24 s**。
  admin：`OpsRepairGatewayIT` 新增**组19 三腿** ⇒ **19/0/0/0**、`ActionRegistryIT` **12/0/0/0**（启用档 9→10 / 未启用 10→9）；
  **N1**（摘「`sku_id` 下发到执行口」）与 **N2**（摘判定集 E 那格，读数 `but was: 4` = 洗了证据行还判 VERIFIED）各恰红 1，
  按字节还原 sha256 全等（GW `94d1e888…` / VER `43f7d195…`）⇒ **复绿 31/0/0/0**。
  门禁 `mvn -o test` **BUILD SUCCESS / 623**（逐模块 45+0+219+48+295+0+16；+4 的唯一来源 = `OpsRepairVerifierTest` 12→16 格）；
  `mall-ai` 同一条 `pytest -q` **1026 passed / 22 skipped**（本批只把新动作登记进起草白名单 `_ENABLED`，零新增判据格）。
- ⚠️ **开发批 ⛔ 不执行现库净化**：当场读数 = 现库 `110`(stock 448 / lock **5**)、`229`(99 / **2**) 两行**原样在位**，
  红线 `98`=85/**-24**、`102`=99/**-8** 逐字未动，`information_schema.tables` = **95**（零 DDL）。
  把 110/229 回写现库属**运行期 ops 动作**（走审批链 + 该动作自己的验收），归用户处置。

## SKU 改库存**不刷** ES —— 因为文档不带 SKU 级字段（MO-D104-ES，2026-10-17）

流程件 §1 那行「admin 改 `pms_sku_stock.stock`/`lock_stock` 后 `mall-search` 索引文档要跟上」的因果**不成立**，
本批因此**没有补触发点**，改为把这条因果钉成一枚双向活门判据。三条一手取证（档位 = 源码级 + 现库级）：

| 取证 | 读数 | 出处 |
|---|---|---|
| 文档内容的唯一来源只读商品表 | `esProductJoinSelect` 里是 `p.stock stock` / `p.price price`，`from pms_product p` 只再 join `pms_product_attribute_value` + `pms_product_attribute`；全份 `EsProductDao.xml`（含 `importAll` 走的 `getEsProductListByIds`）里 `pms_sku_stock` 出现 **0** 次 | `mall-search/src/main/resources/dao/EsProductDao.xml`（HEAD 时的 sha256 `3dc9e538…6c6f`） |
| 没有隐藏的回写路径把 SKU 库存搬进商品表 | `mall` 库 `information_schema.triggers` = **0**；`routines` = **7** 且其中读写 `pms_sku_stock` / `pms_product` 的各 **0** 条；`views` 含 `pms_sku_stock` 的 **0** 条（阳性对照：同形状查 `tables` 回 **95**，所以"零"是量出来的） | 2026-10-17 04:2x 直连 `cm-mysql` 现读 |
| 两个数本来就**不是同一口径** | 有 SKU 的商品 **20** 个，其中 `pms_product.stock ≠ Σ pms_sku_stock.stock` 的 **18** 个（种子即如此：商品 27 的 `stock=100`，名下 SKU 合计 **382**；sku 110 名下商品 `stock=1000` 而该 SKU `448/lock 5`） | 同上一条命令 |

⇒ 改 `pms_sku_stock` 不改动那篇文档的任何一个字节。按字面「补触发点」得到的是**把同一篇文档重刷一遍**：
占走容量 200 的待刷队列、多打一次 search 侧的取数 SQL，而该行自己的判据「ES 读数在限期内跟上」仍然满足不了
（那个读数压根不由 SKU 表决定）。这与批25 给 `verify_status` 立的那条阴性对照是同一件事：
**该不该挂的依据来自 mall-search 的取数 SQL，不是来自本仓的记忆**（`ProductIndexHookCoverageTest`，同形制）。

**在网判据**：`SkuStockIndexSyncCausalTest` 5 条（`mall-admin` 单测档，零容器）。规则只有一条 ——
「文档读不读 SKU 级库存」必须与「SKU 写口挂不挂钩」**同侧**：
文档开始 join `pms_sku_stock` 或按 SKU 聚合库存（认 `SUM(别名.stock)`，表名藏在子查询里也认得出）而没挂钩 ⇒ 报**缺触发点**；
文档仍只读商品表却挂了钩 ⇒ 报**空转挂钩**。所以将来真要把 SKU 库存/聚合价做进搜索文档，这条会当场拦住"只改 SQL 不补触发点"。

🔴 **真缺口另立一行**（本批 ⛔ 不自行实现，属产品口径）：搜索页那个库存/价格数字与 SKU 账面不同源 ——
要么把 SKU 级数据做进文档（动 `mall-search` 的取数 SQL + `EsProduct` + `pms` 索引结构 + 全量重灌），
要么把 `pms_product.stock` 做成 Σ SKU 的镜像（动后台写口语义，现库 18 行会跳变，且门户下单只扣 SKU 不扣商品表那列）。
两者都要单独授权与单独成批；见 `plan/2026-10-17-D104-批队列与自动化推进流程.md` §1 的 `D104-ES2` 行。

**三发制读数（本批）**：判据先行取「变异构造红」形态（本批零产品码可桩，如实标注）——
**M1**（往 `EsProductDao.xml` 加一行 `left join pms_sku_stock`）⇒ **5 格/3 红**（现状格 + 依据格 + 空转活门格，活门①② 保持绿）；
还原后首绿 **5/0/0/0 / 12.047 s**；**M2**（给 `PmsSkuStockServiceImpl` 注入一枚 `ProductIndexSyncService` 协作者）⇒ **恰红 1**（现状格）
⇒ 判据的两半（盘上 SQL 文本、类加载后的协作者形状）各自承重；两枚文件按字节还原 sha256 **全等**
（`3dc9e538…6c6f` / `17600949…2fa79`）⇒ **复绿 5/0/0/0 / 16.436 s**。
⚠️ 首绿那一枪先前报的 1 红是我自己的桩字符串写坏（`agg.stock_sum` 里下划线属单词字符 ⇒ `\.stock\b` 不成立），
改的是**判据的桩**、不是产品码，并已给那格补上「桩本身要真换成聚合形状」的自证断言。

## 商品软删的状态门与状态 CAS（MO-D104-2b，2026-10-17）

- **入口**：`POST /product/update/deleteStatus`（`PmsProductController:146`）⇒ `PmsProductServiceImpl.updateDeleteStatus(ids, deleteStatus)`。改前形态 = `WHERE id IN (...)` 一句话：任意状态都能软删（含头上挂着已付款订单的商品），且**重复点名第二发照样返回 1 行**。
- **门（只在「删」的方向）**：`PmsProductDao.listIdsWithPaidUnfinishedOrder(ids)` 查 `pms_product ⋈ oms_order_item ⋈ oms_order`，命中条件 = `o.delete_status = 0 and o.status in (1, 2)`（待发货/待收货）。命中 ⇒ 整批 `Asserts.fail("以下商品存在已付款未完成的订单，不能删除：[...]")`，⛔ 不出现「拒一半、另一半已经删掉」。**未付款(0)/已完成(3)/已关闭(4) 不挡** —— 前者会被超时任务关单并释放锁定，后两者已无履约风险；`deleteStatus=0`（恢复）不查门。
- **CAS**：UPDATE 的 example = `(id in ids and delete_status <> 目标值) or (id in ids and delete_status is null)`。第二组存在是因为这列 `IS_NULLABLE=YES` 且 admin `create()` 从不写它 ⇒ 裸 `<>` 会把 NULL 行判成「已经是目标值」而**静默删不掉**。效果：重复点名第二发返回 **0 行**（控制器仍走 `failed()`，⛔ 本批不改那层响应形状）。
- **判据**：`ProductDeletePaidOrderGateIT`（6 格，Testcontainers 真 MySQL，夹具号段 998_3xx/995_9xx）。变异读数：摘门 ⇒ 恰红 ①⑥；摘 CAS ⇒ 恰红 ④；两枚都没落的判据先行形态 ⇒ 红 ①④⑥。
- **⚪ 残余边界**：门是「先查后写」，两句之间新落的一单挡不住（软删商品不动库存账、订单靠自身快照履约，没有 `pms_sku_stock` 删除那种资损面，故未把判定塞进 UPDATE 的 WHERE —— 要收这个口需另立一批自定义 UPDATE）；ES 侧挂钩与失败账未动（仍照 D53/D54）。

## 逐单库存偏差复算口 `/internal/ops/reconcile/stock-delta`（MO-D104-3b，2026-10-17）

- **它管的是注册表里 `reconcile_order_stock_delta` 那枚动作的「复算半」**，⛔ 不是写口：该动作 `document/ops/actions.yaml:225-240` 今天仍是 `status: needs_api` / `enabled: false`，`lock_rule` 要的那枚「带 `stock>=n AND lock_stock>=n` 双守卫的写口」**本批没有建**（要建得单独成批 + 安全验收，⛔ 不许拿下面这九格的绿去翻档）。
- **与上一枚写口的分工**：`stock-lock-ledger`（D104-1）按 **sku** 重算 Σ在途 并 CAS 回写；本口按 **order** 归因——同一张 sku 上「这单该占多少」与「账面压了多少」并排放，回答的是「110/229 那类偏差是哪单带出来的」。🔴 两处的 Σ在途 **必须同源**：本口直接复用 `PortalOrderDao.selectSkuInflightQuantity`（同一条 SQL），⛔ 不另写一份求和——一分叉就变成「只读口报的偏差」与「写口算出的目标值」对不上，修一次脏一次。
- **形状**：`GET /internal/ops/reconcile/stock-delta?order_id=` ⇒ `200 {result: CONSISTENT|DEVIATION_FOUND|NO_STOCK_ROWS, order_status, order_delete_status, rows:[{sku_id, quantity, expected_lock_contribution, inflight, lock_stock, lock_delta, protected_evidence_row}]}`；`409 ORDER_ID_REQUIRED|ORDER_ID_INVALID`；`404 ORDER_NOT_FOUND`。读 SQL 的驱动表是 `oms_order` 并 `LEFT JOIN oms_order_item` ⇒ **零行 = 订单不存在**、**有行但 `sku_id` 为 NULL = 这单没有商品行**，两种形状分得开（反过来 `FROM oms_order_item` 就把它们读成同一个结论）。
- **「不出结论」三档一律 `lock_delta=null`**（⛔ 不是 0 —— 报 0 会被读成「账面已核对过」）：证据行 sku **98/102**（`protected_evidence_row=true`，AGENTS §2 的一手证据，本口只读不写）、SKU 行已不存在、以及二者都不参与 `result` 判定 —— 证据行既不许把干净的账报成偏差，也不许替真偏差遮掉。
- **判据**：`OrderStockDeltaRecomputeIT`（9 格，Testcontainers 真 MySQL，夹具号段 997_0xx/997_1xx/997_3xx，⛔ 不碰种子行与 98/102 的账面）。①未付款一致（阳性对照）②已付款而账面还压着 ⇒ `DEVIATION_FOUND` ③已关闭释放干净 ⇒ `CONSISTENT` ④软删单「本单贡献」与「Σ在途」两处都得排掉 ⑤证据行标 protected 且 `lock_delta=null`、跑完 98 的 `-24` 逐字未变 ⑥**只读 + 可复现**（连调两次逐字段相等，`pms_sku_stock`/`oms_order` 前后逐字不动）⑦真偏差报得出来（账面 5、Σ在途 3 ⇒ `-2`）⑧入参三形状 ⑨同 sku 两行合并。变异读数：M1「恒占锁定账」⇒ 恰红 ②③④；M2「证据行不特殊对待」⇒ 恰红 ⑤；M3「复算顺手回写一笔」⇒ 恰红 ⑥；M4「同 sku 不合并」⇒ 恰红 ⑨。
- ⚠️ **残余边界（如实登记，⛔ 不写成已完成）**：本批判据走 **service 直调**，没有 HTTP 档 ⇒ 门控 `mall.ops.enabled`、`/internal/**` 前缀令牌、参数守卫这三件对本口只有结构级成立（并入本线 🟡 第 ⑧ 格那一族）；「已付款单该不该扣 `stock`」这半句**本口算不出**——支付实扣没有可比的台账，只有 `lock_stock` 这一侧能被复算，那半件属注册表 `lock_rule` 缺的写口。
