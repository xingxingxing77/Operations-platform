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
- **失败语义**：重试共 4 发、退避 1s/5s/15s；仍失败 ⇒ `LOGGER.error` + 计数 `product.index.sync.fail{action=index\|remove\|dropped}`，**业务写不回滚、不报错**（本批实测：停掉 mall-search 后改价仍 `HTTP 200 + code 200`、DB 落了新值、ES 保持旧值）。
- **开关**：`mall.search.index-sync.enabled`（默认 `true`）；`false` ⇒ 退回改前行为（只写 DB）。
- **兜底不变**：`POST :8081/internal/esProduct/importAll`（要带内部凭据）仍是全量收口手段；队列丢弃、进程重启丢任务都靠它。
- **判据**：`ProductIndexSyncServiceTest` 7 条（afterCommit 时机 / 下架软删走删除 / 失败体 `code:500` 与传输异常各重试 4 发后放弃 / 中途成功即停 / 关档不发调用），两处变异各咬一条；E 档端到端读数见 `logs/2026-09-24-批21-ES单条同步乙档.md`。
