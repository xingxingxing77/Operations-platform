# 后台 SKU 显式删除（`mall-admin`，批22）

> 一句话：**「删一条规格」从 2026-09-24 起是点名调用，不再是「提交里少一行」。**
> 一手读数见 `logs/2026-09-24-批22-SKU显式删除端点与前端点名调用.md`；取舍见 [decisions.md D52](../decisions.md)。

## 1. 两条路由、一段守卫

| 路由 | 谁调 | 鉴权 |
|---|---|---|
| `DELETE /internal/product/{pid}/sku/{skuId}` | 服务间 / 运维 / 自动化 | `X-Mall-Internal-Token`（mall-common 的 `InternalAuthConfig` 对 `/internal/**` 统一拦截，缺/错凭据 = **HTTP 401**） |
| `DELETE /sku/delete/{pid}/{skuId}` | 后台页面（`mall-admin-web` 商品页删除按钮） | 与 `/sku/update/{pid}` **同一档**：admin 自身没有登录鉴权（`T-13` 既有未修项） |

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
| 批15 判据① | `POST /product/update/{id}` | payload **没带**那一类 ⇒ 整类不碰（少一行 SKU 不删，`T-42` 的收口） |
| 批15 判据② | 同上 | 带了但是 `[]` ⇒ 整类清空 |
| **批22** | `DELETE /sku/delete/{pid}/{skuId}` | **点名**删一行 ⇒ 只删那一行 |

页面侧因此改成了：删除按钮先点名删、成功后才把行从本地列表摘掉（`ProductAttrDetail.vue:448-468`）。旧写法 `splice` 之后随整份表单提交，在批15 之后会表现成「提示保存成功、规格还在」。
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
