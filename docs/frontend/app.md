# C 端前端 `mall-app-web`（uni-app + Vue3 + Vite）

> 状态：**搜索链路已按 Q4 接通并实测**（2026-09-20 18:4x–18:5x，H5）。其余页面状态机与目录约定仍属 **Q8** 补写范围。
> 仓库位置 `E:\java-agent\mall-app-web`，**独立 git 仓、独立提交**，分支 `master`。

## 1. 命令与验证口径

| 用途 | 命令 | 说明 |
|------|------|------|
| H5 开发服务 | `npm run dev:h5` | 实测起在 **:5174**（`ready in 1381ms`） |
| H5 构建（**本仓的类型/构建门禁**） | `npm run build:h5` | 实测 `DONE Build complete.`，只有 sass `legacy-js-api` 弃用告警 |
| ~~`npm run tsc`~~ | — | **本仓 `vue-tsc` 本身是坏的**，不要拿它当门禁（历史结论，见 `plan/` 前端记录），构建期类型检查由 `build:h5` 覆盖 |

H5 是 **hash 路由**：页面地址形如 `http://localhost:5174/#/pages/product/list?keyword=%E5%B0%8F%E7%B1%B3`。

## 2. 两条接口基址（Q4 新增第二条）

| 变量 | 开发值 | 用途 |
|------|--------|------|
| `VITE_API_BASE_URL` | `http://localhost:8201/mall-portal` | 会员/订单/秒杀/分类等 portal 接口 |
| `VITE_API_SEARCH_BASE_URL` | `http://localhost:8201/mall-search` | ES 综合搜索 + 热搜词（Q4） |

⚠️ **必须是完整绝对地址**：`src/utils/http.ts:16-18` 的拦截器只在 `!options.url.startsWith('http')` 时才拼 `baseURL`，而 `baseURL` 本身已经带了 `/mall-portal` 这一段服务前缀。所以想调另一个服务，**不能**写成 `url: '/mall-search/...'`（会拼成 `/mall-portal/mall-search/...`），只能给绝对地址。这就是新增一条 env 变量而不是复用 `http` 前缀的原因。三个 `.env*` 文件与 `src/env.d.ts` 已同步声明。

**顺带修掉一处生产配置缺陷**：`.env.production` 的 `VITE_API_BASE_URL` 原值 `https://api.your-domain.com` **缺服务段**，而网关是按 `/<服务名>/**` + `StripPrefix=1` 路由的（`docs/architecture.md` §2）→ 照此上线，全部业务接口命不中路由，且 `src/pages/money/pay.vue:86-89` 用同一基址拼支付宝跳转，支付也会断。已补成 `https://api.your-domain.com/mall-portal`，域名仍是占位，上线时随 `docs/operations/runbook.md` 一并替换。

## 3. 搜索结果页的两个数据源（Q4 的口径，别合并）

`src/pages/product/list.vue` 按**有没有关键词**分流，不是按页面：

| 场景 | 走哪 | 分页基 | 有无 `highlightName` |
|------|------|--------|---------------------|
| 关键词搜索 | `mall-search` `GET /esProduct/search` | **0 基**，换算在 `src/apis/product.ts` 的 `searchEsProductListAPI` 里做 `pageNum-1` | 有 → `<rich-text>` 渲染 |
| 分类浏览（`?sid=`） | `mall-portal` `GET /product/search` | 1 基，页面状态原样传 | 无 → 回落 `<text>{{name}}` |

**为什么不整体切到 ES**：ES 索引只含 `delete_status=0 and publish_status=1` 的 **20 个已发布商品**（`docs/api/search.md` §3），拿它当分类浏览的全量会把没发布的商品从分类页里抹掉。这条取舍登记为 `docs/decisions.md` **D28**。

**两源字段口径已实测一致**：同一关键词下 6 个商品的 `price`/`sale` 两源逐条相等（`id=27 price=2699 sale=99`、`id=28 649/98`、`id=33 2499/0`…），所以页面上出现的 `已售 0` 是种子数据本身如此，**不是切到 ES 造成的回归**。

## 4. 实测证据（2026-09-20 18:4x–18:5x，H5 + 网关 + mall-search 全链路）

| 判据 | 观测到的事实 |
|------|--------------|
| 请求真的打到搜索服务 | 网络面板：`GET http://localhost:8201/mall-search/esProduct/search?pageNum=0&pageSize=6&sort=0&keyword=%E5%B0%8F%E7%B1%B3` → 200；同一页 `categoryTreeList` 仍是 `http://localhost:8201/mall-portal/...` → 两条前缀共存 |
| 0 基换算生效 | 上面那条实际发出的就是 `pageNum=0`（页面状态是 1），返回 6 条；不换算会拿到 `total=6 / list=[]` |
| 高亮真渲染成斜体（**已取到图**） | `logs/attachments/2026-09-20-q4/search-highlight.png`：6 个标题开头的「小米」全是斜体，第三条「小米（MI）小米电视4A」是**双段**高亮，页面上没有任何字面 `<em>`。DOM 断言同步为：标题节点 `UNI-RICH-TEXT` 内 `hasEm=false`、`span[style]="font-style: italic;"`、`getComputedStyle(span).fontStyle==='italic'`、`textContent` 不含 `<`，双段那条拆成 2 个 span |
| 排序切换走 ES | 点「销量优先」后渲染顺序 `27/99 → 28/98 → 33/0`，与直接调 `…&sort=2` 的返回顺序一致 |
| 分类浏览仍走 MySQL | 整页加载 `#/pages/product/list?sid=19` → 请求打到 `/mall-portal/product/search`，渲染 6 条，`document.querySelectorAll('.goods-item em').length === 0` |
| 猜你想搜出词（**已取到图**） | `logs/attachments/2026-09-20-q4/search-hotwords.png`：「猜你想搜」下 5 个粉底热词 chip（顺序即接口返回顺序）；无历史词时「暂无搜索记录」不再显示（`v-else-if` 生效） |
| 小程序端编译验证 | `npm run build:mp-weixin` exit 0；产物 `dist/build/mp-weixin/utils/highlight.js` 含 `font-style:italic` 转换，`pages/product/list.wxml` 编译成 `<rich-text wx:if="{{item.b}}" class="title clamp" nodes="{{item.c}}">` |
| 无脚本报错 | 控制台只有 vite 连接 debug、`vue-router` esm-bundler 弃用 warn、App Launch/Show 日志，**无 error** |

### 4.1 斜体由内联样式表达，而不是直接用 `<em>`

`<rich-text>` 的 `nodes` 各端独立渲染。官方口径（`uniapp.dcloud.net.cn/component/rich-text.html`）三条：**`em` 在受信任标签表内**（不会被剥）、**全局支持 class 与 style 属性**、但**「仅自定义组件的 css 样式对 rich-text 中的 class 生效」** —— 文档**没有承诺会应用 UA 默认样式**。H5 里 `<em>` 是斜体属浏览器默认行为，小程序/APP 端不保证。故 `src/utils/highlight.ts` 把 `<em>` 换成 `<span style="font-style:italic">`，让斜体由**各端都认的内联样式**表达，而不是赌 UA。取舍见 **D29**。

## 5. 本轮踩到的验证陷阱（不是应用缺陷）

- **同路由只改 `location.hash` 不会重跑 `onLoad`**：从 `list?sid=1` 改 hash 到 `list?sid=19` 时页面不重新取数，快照里 0 条商品，看着像回归。真实用户走 `navigateTo` 是新页面实例、`onLoad` 正常触发。验分类页必须**整页导航**（重新 navigate 带新 URL）。
- **`?sid=1` 本身无商品**：分类 1（服装）与其叶子 7（外套）在 MySQL 里 `total=0`；有货的是 19 手机通讯=9、8 T恤=3、29 男鞋=2 等。空列表先查数据再查代码。
- **`keyword` 会被双重编码**：`search.vue` 已 `encodeURIComponent`，uni-app 路由再编一次 → 地址里是 `%25E5%25B0%258F`，`onLoad` 解码一次后 `decodeURIComponent(options.keyword)` 拿回 `小米`，行为正确。手动构造测试 URL 时用**单层**编码即可。
- **内置浏览器面板未前置时截图/可信点击会被挡**（`visibilityState=hidden`、`viewport=0x0`）。解法：**自起无头 Chrome 走 CDP** —— `chrome --headless=new --remote-debugging-port=9222 --user-data-dir=<临时目录>`，再用 Node（≥22 有全局 `WebSocket`）连 `webSocketDebuggerUrl`，`Page.captureScreenshot` 前先**轮询** `document.querySelectorAll('.goods-item').length > 0`。两张图就是这么拿到的。
- ⚠️ **别用 `chrome --screenshot --virtual-time-budget=N` 拍 uni-app 页面**：虚拟时间预算**不等真实网络**，跨域 XHR 还没回来就拍了 —— 实测拍出来是「导航栏 + 空列表」的半张页面，看着像功能坏了。必须走上面的轮询。
- **截图空白先怀疑环境，不是代码**：19:2x 第一次拍出来列表是空的，CDP 抓到的不是渲染问题而是 `net::ERR_CONNECTION_REFUSED` —— **`mall-gateway`(PID 8828) 在 18:4x 之后静默消失**（死因未追到，重启后正常，见 `logs/2026-09-20-frontend-search-es.md` §7.4）。同一次诊断里 `加载分类树失败`/`加载商品列表失败` 两条 console.error 也是同一原因。

## 6. 未验 / 待补

- ⚠️ **跨端只做到「消除 UA 依赖 + 编译产物验证」，没做到运行时渲染验证**。本机**未安装微信开发者工具**（`C:\Program Files (x86)\Tencent\微信web开发者工具` 不存在），也没有模拟器/真机 → `mp-weixin` 与 `app` 端的 `<rich-text>` 实际渲染（斜体是否生效、`clamp` 截断行数）仍未跑过。已验的部分：官方受信任标签表含 `em`、内联 `style` 各端支持、转换后产物 `dist/build/mp-weixin/utils/highlight.js` 与 `list.wxml` 形状正确。**发布前要补这一步。**
- ⚠️ 商品图依赖外部 `macro-oss.oss-cn-shenzhen.aliyuncs.com`，实测 200 是走了公网；离线/内网环境图片会缺，不影响本节判据。
- 「猜你想搜」目前**只展示词、不展示热度数值**，也不区分用户是否登录；`score` 字段已在类型里但页面没用。
- 其余页面（首页、商详、购物车、订单、秒杀、评价）的组件树与状态机文档仍属 **Q8**。
