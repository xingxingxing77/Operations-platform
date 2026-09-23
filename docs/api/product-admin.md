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
