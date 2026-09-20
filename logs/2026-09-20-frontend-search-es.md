# 2026-09-20 C 端搜索接 ES 链路（队列 Q4）

时区 +08:00，会话窗口 18:35–19:0x（`date` 实测 19:02:06）。接手依据：`plan/automation-queue.md` 状态头 `next_run_hint`（Q3b 收口时已把热搜契约与前端要点写进去）。
相关提交：前端仓 **`mall-app-web e1e4b42`**（8 文件 +162/-12）；本仓文档与日志 **`mall-dev` 见 §6**。

---

## 1. 实现前先测接口，查出分页两套基并存（已修并实测）

**现象**：交接与队列都只说「前端直连 `/mall-search/esProduct/search`，约 5 行」。但结果页 `pages/product/list.vue` 的翻页状态是全站统一的 **1 基** `pageNum`，而该接口实测是 **0 基**。

**排查过程**（写任何前端代码之前先跑）：

```
GET :8201/mall-search/esProduct/search?keyword=小米&pageSize=6&pageNum=0 → total=6，list 6 条
GET ...&pageNum=1 → total=6，list=[]      ← 空列表
GET ...&pageNum=2 → total=6，list=[]
CommonPage.restPage(Page) 回填的 pageNum = page.getNumber() → 返回体里也是 0 基
```

同时确认 `EsProduct` 的返回字段覆盖页面用到的全部（`id/pic/name/subTitle/price/sale` + `highlightName`），且 `totalPage` 字段名与前端 `types/common.d.ts` 一致。

**根因**：portal 侧分页走 PageHelper（1 基），mall-search 走 Spring Data `Pageable`（0 基），但两者外面套的是**同一个 `CommonPage` 壳**——从返回体结构上看不出差异常，只有「第一页恰好空列表」这一种表现，极易被当成数据问题。

**解决方案**：换算收在 API 边界一处，`src/apis/product.ts`：
```ts
params: { ...params, pageNum: Math.max((params.pageNum || 1) - 1, 0) }
```
页面状态保持 1 基不动（分类浏览那条腿仍要 1 基）。

**解决后效果**：浏览器网络面板实测页面**实际发出**的是 `…esProduct/search?pageNum=0&pageSize=6&sort=0&keyword=%E5%B0%8F%E7%B1%B3` → 200 且首屏 6 条商品，无「第一页空」。

---

## 2. 搜索页不再只有 MySQL 一个源，按「有无关键词」分流（已实测）

**现象**：结果页同时承担关键词搜索与分类浏览（首页分类带 `?sid=` 进来）。若整页切 ES，分类浏览的商品可见集会被索引口径改掉——`mall-search` 只索引 `delete_status=0 and publish_status=1` 的 **20 个商品**（MySQL `total=38`）。

**排查过程**：先核口径（`docs/api/search.md` §3 已实测过 20 这个数字），再核两源字段是否等价。同一 `keyword=小米` 下逐条比对：

```
ES     id=27 price=2699.0 sale=99 | id=28 649.0/98 | id=33 2499.0/0 | id=40 2999.0/0 ...
PORTAL id=27 price=2699.0 sale=99 | id=28 649.0/98 | id=33 2499.0/0 | id=40 2999.0/0 ...
两边 total 都是 6，price/sale 逐条相等
```

**根因**：无（这是口径选择，不是缺陷）。页面上出现的 `已售 0` 是种子数据本身如此 —— **一开始我怀疑是切 ES 造成的回归，比对后排除**。

**解决方案**：`list.vue` 的取数处按 `currentKeyword` 分流（有关键词→ES，无关键词→portal），两源共用新加的展示子集类型 `ProductListItem`（`subTitle` 可选、`highlightName?` 只有 ES 有）；模板 `v-if="item.highlightName"` 走 `<rich-text>`，否则回落 `<text>{{item.name}}`。取舍登记为 **D28**。

**解决后效果**：分类浏览实测仍打到 `/mall-portal/product/search?productCategoryId=19&pageNum=1&...`，渲染 6 条且 `.goods-item em` 节点数为 0（没有误走高亮分支）。

---

## 3. 生产环境变量缺网关服务段（已修，⚠️ 真实生产无法验）

**现象**：给 `VITE_API_SEARCH_BASE_URL` 补 `.env.production` 时，发现既有 `VITE_API_BASE_URL` 生产值是 `https://api.your-domain.com`，**不带 `/mall-portal`**，而开发值带。

**排查过程**：网关按 `/<服务名>/**` + `StripPrefix=1` 路由（`docs/architecture.md` §2），所以缺服务段=命不中任何路由；再查消费点，`src/pages/money/pay.vue:86-89` 用同一基址拼支付宝跳转 `apiBaseUrl + '/alipay/webPay?...'` → 支付那条链路会一起断。开发环境之所以正常，是因为它的值恰好带了服务段。

**根因**：占位值当初按「站点根」写，没跟着网关的路由形状走。

**解决方案**：补成 `https://api.your-domain.com/mall-portal`，并把新变量按同形写成 `…/mall-search`；两处仍是占位，注释里说明上线时一起替换。

**解决后效果**：**未实测** —— 生产域名不存在，无法验。能在本机验的部分已验：同一份代码在开发环境下确实分别打到 `/mall-portal` 与 `/mall-search` 两个前缀（§4）。上线前必须按 `docs/operations/runbook.md` 复核这一项。

---

## 4. 端到端实测（H5 → 网关 → mall-search）

`npm run build:h5` → `DONE Build complete.`，exit 0（本仓 `vue-tsc` 本身坏了，构建门禁只认 `build:h5`）。`npm run dev:h5` 起在 :5174。

热搜是空的（Q3b 收尾时清了键），于是**经网关真实搜索**了 4 个词把数据喂出来（不是伪造数据，就是接口的正常输入），再走 UI：

| 判据 | 实测到的事实 |
|------|--------------|
| 请求打到搜索服务且分页正确 | `GET http://localhost:8201/mall-search/esProduct/search?pageNum=0&pageSize=6&sort=0&keyword=%E5%B0%8F%E7%B1%B3` → 200；同页 `categoryTreeList` 仍是 `…/mall-portal/…` → 两条前缀共存 |
| 高亮真渲染成斜体而非字面标签 | 标题节点 `tag=UNI-RICH-TEXT`、`class="title clamp"`，内含 `<em>` 且 `emText="小米"`；`getComputedStyle(em).fontStyle === "italic"`；`textContent` **不含 `<` 字符**（6 条商品全部如此） |
| 「猜你想搜」出词 | 搜索页快照：`猜你想搜` + `手机 / 小米手机 / 小米平板 / 小米 / 华为手机`，顺序即接口返回顺序；此时无历史词，「暂无搜索记录」不再出现（`v-else-if` 生效） |
| 排序切换走 ES | 点「销量优先」后渲染 `27/99 → 28/98 → 33/0`，与直接调 `…&sort=2` 的返回顺序一致 |
| 分类浏览仍走 MySQL | 整页加载 `#/pages/product/list?sid=19` → 请求是 `/mall-portal/product/search`，6 条商品，`em` 节点 0 |
| 无脚本报错 | 控制台只有 vite debug、`vue-router` esm-bundler 弃用 warn、App Launch/Show，**无 error** |

⚠️ **截图没取到**：内置浏览器面板未前置（`visibilityState=hidden`、`viewport=0x0`），`take_screenshot` 与可信 `click` 都被挡。上表是 `evaluate_script` 取的 DOM/计算样式/网络结构断言，比截图更强的证据是 `fontStyle=italic` 与 `textContent` 不含 `<`；但**视觉效果我本人没有看到**，你要看图就把那个面板点开来再看一眼。

---

## 5. 非代码问题与本轮自纠

**不是代码问题（环境/工具/数据造成）**：

1. **分类页第一次看到 0 条商品，是我造 URL 造出来的假异常**：用了 `?sid=1`（服装），实测该分类及其叶子 7（外套）在 MySQL 里 `total=0`；有货的是 19 手机通讯=9、8 T恤=3 等。换 sid=19 正常。
2. **同路由只改 `location.hash` 不重跑 `onLoad`**：从 `list?sid=1` 改到 `sid=19` 页面不重新取数，快照仍 0 条，看着像回归。真实用户走 `navigateTo` 是新实例、正常触发。必须整页导航（重新 `navigate_page`）才是有效验证。
3. `keyword` 在地址里是 `%25E5%25B0%258F`（**双重编码**）：`search.vue` 先 `encodeURIComponent`，uni-app 路由再编一次，`onLoad` 里 `decodeURIComponent` 解回来得到 `小米` —— 行为正确，不是缺陷；我手动构造测试 URL 时应给单层编码。
4. `list_network_requests` 传 `resourceTypes:["xmlhttprequest","fetch"]` 被参数校验拒了（枚举值不匹配）→ 不带该参数取全量再肉眼筛。

**本轮自纠（自己引入的问题）**：

5. **收口复核时降级了自己刚写下的一条归因**：Q3b 日志 §5.3 我先把热搜里那条 `小米 score=2` 的杂散写入写成「已追认到驱动器作业、不再是悬案」。复查发现它那条记录**只有一次调用，只能解释 1 分**，且我 18:41 的探针是**经网关**发的（当时被我误写成「直连复现了跨桶机制」，其实它证明的是窗口内同桶只加一次）。已把日志、`docs/api/search.md` §6.5、队列变更日志三处统一降级为「极可能、数量对不严、未定案」。教训：**归因的强度不能超过证据**，一次调用不能写成两次事件的定案。
6. 为跑 dev 服务在 app 仓根目录落了临时日志文件（已被 `.gitignore` 覆盖，未进提交），收尾已删。**但 dev 服务本身故意留着**：`TaskStop` 只杀 `npm run dev:h5` 的包装器，node 子进程（PID 15952）仍监听 :5174 —— 与 §Q3b 日志里 `spring-boot:run` 的 java 子进程同一个坑。既然本轮截图没取到，就留着让你自己开面板看：`http://localhost:5174/#/pages/product/list?keyword=小米`（高亮）与 `http://localhost:5174/#/pages/product/search`（猜你想搜）。不要了就 `powershell Stop-Process -Id 15952 -Force`。

---

## 6. 文档同步与提交

按「文档同步表」：
- **新建 `docs/frontend/app.md`**（此前是「⬜ 待补」，现在有实测内容才建，不是空占位）：命令与门禁口径、两条接口基址及为什么必须是绝对地址、双源分流表、§4 的实测证据、验证陷阱、未验边界（**只验了 H5**，小程序/APP 端 `<rich-text>` 表现未测）。
- `docs/api/search.md`：§2 补 **`pageNum` 是 0 基**（含「发 1 基会 total=6/list=[]」的实测）与实际消费方；§6.5 补前端已接通。
- `docs/decisions.md`：新增 **D28**（双源分流的理由与代价）；条数 27 → 28。
- `docs/README.md`：`frontend/app.md` 行改成 🟡（Q4 部分已写、其余归 Q8），`api/search.md` 行同步「前端已接通」。
- 前端仓改动单仓提交 `mall-app-web e1e4b42`，本仓文档与本日志单独一条提交。**全程未 push。**
