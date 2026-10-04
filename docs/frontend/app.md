# C 端前端 `mall-app-web`（uni-app + Vue3 + Vite）

> 状态：**搜索链路已按 Q4 接通并实测**（2026-09-20 18:4x–18:5x，H5）。其余页面状态机与目录约定仍属 **Q8** 补写范围。
> 🔴 **验收面只有 H5**（用户 2026-09-22 22:1x：「以后开发不用管小程序，只做 web 端」）。本文里所有 `mp-weixin` 相关小节（§4 末两行、§5.1、§6 相应条）是**已停止补验的历史实测证据**，保留只为解释当年为什么那样写代码，**不再据它们排任何工作**；口径见 `plan/README.md（原总纲 v2.10，已按节拆成 plan/01~06 六份分计划）` §8。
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
| **小程序端运行时实测（21:4x 已做）** | 微信开发者工具 2.02.2608070 + 基础库 3.17.2，`cli auto --auto-port 9420` + `miniprogram-automator` 驱动：列表页 `.goods-item` **6 个**、搜索页 `.hotword-item` **5 个**（`小米/手机/小米手机/小米平板/华为手机`）、无历史词时空态区块不存在。**关键发现**：`<rich-text>` 的内联 style **生效**（`color:#f63c41` 把「小米」渲染成红色），但 **`font-style:italic` 不被应用到中文字形**（截图里是正体）。图见 `logs/attachments/2026-09-20-q4/mp-highlight.png` |
| H5 同数据对照 | 同一份代码、同一条数据，H5 里「小米」**既红又斜**（浏览器会合成 oblique）→ 差异在渲染器不在代码。图见 `logs/attachments/2026-09-20-q4/h5-highlight-color.png`。故高亮的**可辨手段定为颜色**，斜体只是 H5 加成（`docs/decisions.md` **D29** 已按此改写） |
| 无脚本报错 | 控制台只有 vite 连接 debug、`vue-router` esm-bundler 弃用 warn、App Launch/Show 日志，**无 error** |

### 4.1 高亮由内联样式表达，且**可辨手段必须是颜色**

`<rich-text>` 的 `nodes` 各端独立渲染。官方口径（`uniapp.dcloud.net.cn/component/rich-text.html`）三条：**`em` 在受信任标签表内**（不会被剥）、**全局支持 class 与 style 属性**、但**「仅自定义组件的 css 样式对 rich-text 中的 class 生效」** —— 文档**没有承诺会应用 UA 默认样式**。所以 `src/utils/highlight.ts` 不能直接把 `highlightName` 丢给 `:nodes` 就完事，必须转成带内联样式的 `<span>`。

⚠️ **但内联样式能表达什么，各端不等价**（2026-09-20 小程序实测）：`font-style:italic` 在微信渲染器里**不会作用到中文字形**上（同一份数据 H5 是斜的、小程序是正的），而 `color` 两端都生效。因此当前样式定为 **`font-style:italic;color:#f63c41`** —— **颜色负责「看得见」，斜体只当 H5 的加成**。如果只写 `italic`，小程序端的表现与「高亮功能没做」完全一样，这是个会静默退化的点。取舍见 **D29**。

## 5. 本轮踩到的验证陷阱（不是应用缺陷）

- **同路由只改 `location.hash` 不会重跑 `onLoad`**：从 `list?sid=1` 改 hash 到 `list?sid=19` 时页面不重新取数，快照里 0 条商品，看着像回归。真实用户走 `navigateTo` 是新页面实例、`onLoad` 正常触发。验分类页必须**整页导航**（重新 navigate 带新 URL）。
- **`?sid=1` 本身无商品**：分类 1（服装）与其叶子 7（外套）在 MySQL 里 `total=0`；有货的是 19 手机通讯=9、8 T恤=3、29 男鞋=2 等。空列表先查数据再查代码。
- **`keyword` 会被双重编码**：`search.vue` 已 `encodeURIComponent`，uni-app 路由再编一次 → 地址里是 `%25E5%25B0%258F`，`onLoad` 解码一次后 `decodeURIComponent(options.keyword)` 拿回 `小米`，行为正确。手动构造测试 URL 时用**单层**编码即可。
- **内置浏览器面板未前置时截图/可信点击会被挡**（`visibilityState=hidden`、`viewport=0x0`）。解法：**自起无头 Chrome 走 CDP** —— `chrome --headless=new --remote-debugging-port=9222 --user-data-dir=<临时目录>`，再用 Node（≥22 有全局 `WebSocket`）连 `webSocketDebuggerUrl`，`Page.captureScreenshot` 前先**轮询** `document.querySelectorAll('.goods-item').length > 0`。两张图就是这么拿到的。
- ⚠️ **别用 `chrome --screenshot --virtual-time-budget=N` 拍 uni-app 页面**：虚拟时间预算**不等真实网络**，跨域 XHR 还没回来就拍了 —— 实测拍出来是「导航栏 + 空列表」的半张页面，看着像功能坏了。必须走上面的轮询。
- **截图空白先怀疑环境，不是代码**：19:2x 第一次拍出来列表是空的，CDP 抓到的不是渲染问题而是 `net::ERR_CONNECTION_REFUSED` —— **`mall-gateway`(PID 8828) 在 18:4x 之后静默消失**（死因未追到，重启后正常，见 `logs/2026-09-20-frontend-search-es.md` §7.4）。同一次诊断里 `加载分类树失败`/`加载商品列表失败` 两条 console.error 也是同一原因。

### 5.1 小程序侧三条（2026-09-20 21:0x–21:4x 实测，每一条都会伪装成「功能坏了」）

1. **appid 不匹配 → 小程序根本不启动**。`src/manifest.json` 里写的 appid 与开发者工具登录账号实际用的不是一回事时，IDE 日志只会反复报 `routeTo appLaunch timeout`，`getApp()` 为空、`getCurrentPages()` 为 0，**没有任何一处会告诉你原因是 appid**。判据：`cli auto` 输出里的 `Using AppID: xxx` 与 `project.config.json` 的 `appid` 不一致。
2. **IDE 的编译缓存不跟磁盘产物失效**。改了 `dist/build/mp-weixin` 里的 JS 之后，`cli close`/`open`/`auto` 甚至**整个 IDE 退出重启都不重编**，运行时里读到的仍是旧常量。定位方法：在 IDE 数据目录里 grep 旧值 —— `WeappCache/WeappCompileCache/<hash>/` 命中即确诊；**删掉那个 hash 目录**再 open 才会真正重编。（`cli cache clean` 的参数形态不对，实测报 `Missing required argument: clean`。）
3. **`uni build -p mp-weixin` 默认走 production 模式，读 `.env.production`**。本仓生产基址是占位域名，于是产物里烘的是 `https://api.your-domain.com/...`，小程序里所有请求都打到不存在的域上（还返回 200 + 非 JSON，表现为 `code=undefined` → 「加载…失败」）。**要在模拟器里验，必须 `npx uni build -p mp-weixin --mode development`**（或 `npm run dev:mp-weixin`）。这也是 `.env.production` 那两条基址唯一被真正跑到的地方。

## 6. 未验 / 待补

- ✅ **`mp-weixin` 运行时已实测**（2026-09-20 21:4x，见 §4 末两行与 §5.1）。⚠️ **仍未验的是 `app` 端（Android/iOS 打包）与真机**：`build:app` 只证明能编译，`<rich-text>` 在 App-vue（webview）里对 `font-style:italic` 的支持与小程序不同，发布前要复验。另外**任何「只靠 italic 表达高亮」的改动都会在小程序端静默失效**（§4.1），改这块必须同时看两端截图。
- ⚠️ 商品图依赖外部 `macro-oss.oss-cn-shenzhen.aliyuncs.com`，实测 200 是走了公网；离线/内网环境图片会缺，不影响本节判据。
- 🔴 **本机 MinIO 桶里曾有 7 个「库里引用了、对象却不在」的种子图**（2026-10-01 修，PC 仓批29 全站联调照出来的）：3 张**名字被截断**（`images/20180607/timg (3).jpg` / `timg (4).jpg` / `timg(6).jpg` 在桶里存成了 `timg` / `timg(6`，那一轮的抓取清单本身按空格/括号断了名 ⇒ 抓上游 404 ⇒ 只在错名下留了占位图）⇒ 品牌 4 格力 / 5 方太 / 21 OPPO 的 logo 与首页品牌条共 4 处裂图。**已按真名从上游抓真图补回**（逐字节相同）；另 3 个上游也 404 的引用（`a.png` 评论图 / 测试品牌 59 的两张）用同形状占位图补。补法 = `docker exec mall-minio mc`（凭据取容器自身 env，不进任何文件）+ `mc cp`。⇒ **换桶/重建桶后要重跑这一步**；工装与读数在 `mall-agent-web/logs/2026-10-01-第二十九批-*.md`。
- 🔴 **库里引用的图不像"看页面"那样只出现在上方**：商详的**评价图在页签里**（`ProductView` 的 `tab==='comment'`），不点开就量不到 ⇒ 联调巡检若不上翻页签/滚动，会把裂图漏成 0。
- 「猜你想搜」目前**只展示词、不展示热度数值**，也不区分用户是否登录；`score` 字段已在类型里但页面没用。
- 其余页面（首页、商详、购物车、订单、秒杀、评价）的组件树与状态机文档仍属 **Q8**。

## 7. M1 前端两件（2026-09-23 01:2x~01:3x，`mall-app-web`）

### 7.1 真 HTTP 429 的提示分支（M1①）

`src/utils/http.ts` 的非 2xx 分支原先只读 `(res.data as CommonResult).message || '请求错误'`，而 **Sentinel 拦截返回的是真 429 + 纯文本**（本仓 `200+code` 约定的唯一例外，`docs/backend/observability.md` 与 D18 都定死**不许把后端改成 200 壳**）⇒ 用户看到的永远是「请求错误」。
现按状态码单独分支：文案 **「人太多了，稍后再试」**、**不解析 body**、**不自动重试**，口径与仓内既有实现 `src/apis/ai.ts` 的 `statusError`（那句注释写着「429 只按 status 判、不解析 body（与秒杀限流同口径，且不自动重试）」）完全一致。

| 判据 | 状态 |
|---|---|
| `npm run build:h5` | ✅ **exit 0，`DONE Build complete.`**（01:30:11，日志 `.qoder-tmp/app-build-m1b.log`） |
| 真限流下的端到端表现 | ⚠️ **未实测**：要起 gateway + portal 且**现场推一条 Sentinel 规则**（D17 记着规则不持久，重启即清零）。复跑命令：`curl -i "http://localhost:8201/mall-portal/search?keyword=小米"` 连打 8 次，期望 **1×200 + 7×429**，再在 H5 页面上看 toast 文案是否为「人太多了，稍后再试」 |

### 7.2 搜索高亮的第二道白名单（M1③ 的 `T-34` 子句）

`src/utils/highlight.ts` 原来只做 `<em>`→`<span>` 替换，**其余标签原样透传**进 `<rich-text :nodes>`。后端 `sanitizeHighlight`（`mall-search/.../EsProductServiceImpl.java:61-68`，整体 `htmlEscape` 后只还原 `<em>`）确实挡住了，但那道注释本身就点明了前端的透传口子 ⇒ 安全性押在"服务端永不出回归"上。
现改为**在浏览器侧再走一次白名单**，且刻意用"删除"而不是"转义"：

1. `<em 任意属性>` 与 `</em >` 先规范化成精确的 `<em>`/`</em>`（**摘属性而不是删标签**——直接删带属性的 `<em>` 会让配对的 `</em>` 变成悬空 `</span>`，这个缺陷是我第一版实测时自己的用例抓出来的）；
2. 其余活动标签一律删除；
3. 再 `<em>`→`<span style="font-style:italic;color:#f63c41">`。

🔴 为什么不用转义：后端已经把 `&` 转成 `&amp;`，前端再转一层会变成 `&amp;amp;`，商品名里的 `&` 会显示成字面量 `&amp;`。这条**做了阳性对照**（用例 `红米&amp;Pro <em>旗舰</em>` ⇒ 必须保住 `&amp;` 且不出现 `&amp;amp;`）。

**实测（真跑模块本体，不是复制正则）**：`node --experimental-strip-types .qoder-tmp/check_highlight.mjs` ⇒ **ALL GREEN 8 条**（01:30 前），含 `script`/`img onerror`/`<a href=javascript:>`/带属性 `em`/`<iframe>` 五类注入、`<em>` 正常成 span、`&` 实体阳性对照、空值返回 `undefined`；脚本内另有一条**全局结构断言**：输出里 `<span` 与 `</span>` 数量必须相等（防悬空闭标签）。
⚠️ **部分已验**（批56/批58 用本机无头 Chrome + 原生 CDP，登录走应用自身表单写 storage）：登录态、商详页评价区渲染、评价图三档（好图 naturalWidth=8/1、坏图「图片加载失败」且槽位不塌、空 pics 无图）都拿到一手 DOM 读数。🔴 批58 之后**仍未验**：页面级 DOM（真机上 `rich-text` 实际生成的节点树）与 `T-34` 的另一半「图片一律绝对地址」——种子数据的 `pms_product.pic` 实测是**绝对 http 地址**（`document/sql/mall.sql` 内 `http://macro-oss.oss-cn-shenzhen.aliyuncs.com/...`），🔴 **批58 查掉了这条尾巴**：入库形态已现证为**逗号连接的对象 key**（`OmsPortalCommentServiceImpl.java:59-63` 先过 `MemberMediaKeys.assertOwnedKeys` 再 `String.join`），现库 `pms_comment` 4 行 = 空 1 / 全 URL 1（旧种子）/ `member/` key 2（新链路）⇒ 两形态并存是常态，展示侧一律走 `src/utils/media.ts` 的 `splitMedia`；后台 `minio/upload` 那条口（`MinioController.java`）回的是 `ENDPOINT + "/" + bucket + "/" + object` 形态的 URL，与会员口只回 key 不同 ⇒ 两口的返回形状别互相假设。取证 `logs/2026-09-28-批56-*.md` §4 与 `logs/2026-09-28-批58-M4之前收尾轮.md` §4。

### 7.3 真 4xx / 5xx 的提示分支（2026-09-23 批16）

`src/utils/http.ts` 在 429 之外补了三条**按真实状态码**判断的分支（后端口径：D37 代价段③ + 拍板 #7「未知异常不统一转 body 码」⇒ 404/405 **保持真状态码**，响应体是 Boot 原生 error body，**没有 `code`/`message`**）：

| 状态 | 文案 | 为什么要单独一条 |
|---|---|---|
| 404 | 「接口不存在（404）」 | 路径写错、dev 端点被门控关掉（实测：`paySuccess` 关掉即 HTTP 404，`docs/api/member-order.md` 键表）都会落这里；读 body 只会得到通用「请求错误」 |
| 405 | 「请求方法不允许（405）」 | 实测形状：`GET /esProduct/delete/26` ⇒ HTTP 405（`docs/api/search.md`） |
| ≥500 | 有 body 文案就用它（依赖不可用那一族给「服务暂时不可用，请稍后重试」，D39），没有才用「服务异常，请稍后再试」 | 与**网络层失败**分开：5xx = 服务端答了话，网络失败（断连/超时）走 `fail(err)` 的「网络错误，换个网络试试」（重试/降级提示） |

**一手读数（08-换工装：本地 http 服务真返回状态码 + esbuild 打出真模块 bundle 供 node import，`.qoder-tmp/b16-http-probe.mjs`）**：

| 用例 | 改前 | 改后 |
|---|---|---|
| 200+code:200（阳性对照） | resolve，payload `{"code":200,"message":"操作成功","data":{"id":7,"name":"ok-item"}}` | **同一个 payload**（改前改后逐字节一致） |
| 真 404 / 真 405（Boot 原生体） | `请求错误`（通用，读不出区别） | `接口不存在（404）` / `请求方法不允许（405）` |
| 真 500 无文案 / 有文案 | `请求错误` / `服务暂时不可用，请稍后重试` | `服务异常，请稍后再试` / `服务暂时不可用，请稍后重试` |
| 网络层失败（端口没人听 / 真超时） | `网络错误，换个网络试试` | 同（**未变**，证明没被 5xx 分支抢走） |
| 真 429 纯文本 | `人太多了，稍后再试` | 同（回归） |
| `HTTP 200 + body code:500`（批11 形状） | 后端文案原样透出（`释放库存锁定被守卫挡住…订单仍是待付款…`） | 同（**批11 那条 app 侧分支本来就在 2xx 判 `code` 的那一支里**，本轮实测确认，不是新缺的活） |

**合计**：改前 **6/9**（三条红）→ 改后 **9/9**；改前那三条红同时充当**变异证明**（新断言在旧代码上不是恒真）。
构建门：`npm run build:h5` exit 0 + `DONE Build complete.`，产物 `assets/http.DIKTltCz.js` 里三条新文案各命中 1 次；`npm run lint -- --no-fix` ⇒ **0 errors / 56 warnings**（与批12 基线一致；🔴 用 `--no-fix` 是因为本仓有第二个写手，`--fix` 会去动他的文件）。

⚠️ **本轮未做**：浏览器网络面板里的真页面复跑（批5 W1~W4 / 批6 D-1）—— 改动面证明不在回退半径内（唯一改动文件 `src/utils/http.ts`，而 AI 链路走 `src/apis/ai.ts` 的全局 `fetch`，**不经** `http.ts`），但要拿页面读数仍需 mock `:8099` + `dev:h5` + 真点击。

## AI 前端（C 端）现状 · 2026-09-23 批12 起已入仓

🔴 之前整套 AI 前端是**未跟踪在制品**（批5/批6 因此只能把改动留在工作树、把 diff 抄进交接文档漂流），
用户 09-23 15:5x 拍板 #2 给了「按文件分批提交」的许可 ⇒ 批12 分四批入仓：
`575e7c4`（`tools/` 三份工装 + `.eslintrc.cjs`/`.eslintignore`）、
`eda5510`（`src/apis/ai.ts`、`src/utils/ai-sse.ts`、`src/types/ai.d.ts`、`src/composables/useAiChat.ts`）、
`7302b6c`（`src/pages/ai/chat.vue` + `ai-ask-bar`/`ai-bubble`/`ai-card-product` 三组件）、
`649386d`（`pages.json` 注册路由、`env.d.ts`、三份 `.env` 的 `VITE_API_AI_BASE_URL`、商详「问一问」、
`set.vue` 的 AI 偏好清除、`member.ts` 换号清 `ai:sessionId`）。

**两条实现口径**（改前端时要一起想起来）：
- `utils/ai-sse.ts` 的 `CARD_KINDS` **不含 `order`** —— 未知 `kind` 一律降级成 `note` 文本，不猜结构（D-1，批6 实测出「有载荷无渲染」）。
- `composables/useAiChat.ts` 的「空气泡不留台」由 `isEmptyAnswer(m)` 谓词统一，**`onFinish` 与 `handleCancel` 共用**（D-4：
  原来只挂 `onFinish`，取消那一轮会留一个 `length===0` 的框永久在台面上）。`pages/ai/chat.vue:39` 绑的就是 `handleCancel`。

**门禁**：构建只认 `npm run build:h5`（该仓 `npm run tsc` 本身坏了），且 🔴 vite 吞模板编译错**仍 exit 0** ⇒ 必须
`grep` 输出里的 `error` 并排除 Sass `DEPRECATION WARNING`；`npm run lint` 自批12 起是真判据（配置进仓了），现状 0 errors / 56 warnings。
⚠️ 该仓**存在并发写手**（批12 现证 16:51:37 另有 8 项被改，含 `tools/ai-mp-probe.mjs`）⇒ 动它之前先 `git status`。

## 批53-2/批56/批57/批58 同步：评价图片这一条链的行为契约（H5 侧）

改的是行为，不是文案，所以逐条落到 `文件:行号` 与读数：

- **发起侧**（`mall-app-web` `06a9679`）：选图即传 → `POST /member/file/upload`（`src/apis/member.ts:66-101`，字段名 `file`、不手设 Content-Type、走 `src/utils/http.ts:37` 既有的 `uploadFile` 拦截器带 `Authorization`）→ **提交只交裸 key**（`pages/comment/publish.vue:181`）。前端 `src/utils/upload.ts` 的五档类型/10MB/最多 5 张只是**提前拦一次省一次往返**，🔴 不是安全边界：服务端按文件头定档（现证 HTML 伪装 `.png` ⇒ `code:404 只允许上传图片（jpg/png/gif/bmp/webp）`）并自己命名（真 PNG 配 `.txt` 名 ⇒ `code:200` 且 key 落 `.png`）。
- **展示侧**（同批 + `798c317`）：`pics` 列里**新老两种形态长期并存**（新数据 = 裸 key `member/<id>/yyyyMMdd/<32hex>.<ext>`；旧种子 = 全 URL，含只在上传那台机器可达的 `http://localhost:9000/mall/`）⇒ 一律过 `src/utils/media.ts` 的 `splitMedia`（拆串 + 拼 `VITE_MEDIA_BASE` + legacy 换 host + 去重滤空），🔴 **不许再把切开的字符串直接当 `:src`**（那正是批56 现证的图裂机制）。
- **取不到图时**（`798c317`）：每枚图包一层 `.pic-slot`（尺寸与间距归槽位）+ `<image @error>` 按 src 记一档 + 叠一行「图片加载失败」。口径照 PC 仓批42 那条裁决：**保留占位、不谎报成无图**；行为上刻意不挂 `ds-button`/`ds-image` 的禁用档位，因为组件内会 `return` 掉点击（`components/ds/ds-button.vue:44`，契约 C4 §2.1）。
- **订单详情三按钮**（M2b-4 收尾）：`:127` 申请售后（只发 8 个键，金额/快照/状态一律服务端覆盖）、`:143` 评价商品（跳 `comment/publish`）、`:132` 查看物流 = **视觉置灰 + 轻提示「暂未接入物流查询」**（`0de66bc`）。🔴 物流轨迹不补：本仓无轨迹查询设施，接第三方属外部件，不借这个口子引。
- **读数**：无头 Chrome 1286×900 前后对比 —— 坏图行 before = 零 `img` 节点、无提示；after = `hasImg=false / brokenText=「图片加载失败」/ 槽位 70×70`，好图行 `naturalWidth=8/1` 不动；`npm run build:h5` exit 0 且日志 `grep -i error` 0 命中；`npx eslint` 点名文件 0 errors。全链路取证 `logs/2026-09-28-批56-*.md` §4、`logs/2026-09-28-批58-M4之前收尾轮.md` §4。
- 🔴 **一条易踩的前提**：量渲染之前必须先证后端实例在位、登录态真建立（本批第一次量到 `slots=0`，真因是 portal 被上一轮收口停了 + 网关/admin/MinIO 不在，`token=false` + 「加载商品详情失败」才揭穿）。空输出在前置不成立时证明不了任何事。


## 媒体缩略图变体：桶里的**先例**与**机制**（2026-10-01 批92 只读取证）

**为什么记**：admin「评价图列 44px 缩略图搬原图全量字节（`encodedBodySize 720683`）」与 PC 的 P-10 同属媒体面，长期挂在「**约定未定**」。
本批做了一次只读取证（活库 + 桶各一发），把"能怎么定"从空口变成有据。

| # | 读数（可当场复跑） | 说明了什么 |
|---|---|---|
| 1 | 活库 `pms_product.pic` 的 `id=30/31` = `http://localhost:9000/mall/images/20180615/5ad83a4fN6ff67ecd.jpg!cc_350x449.jpg`（dump 里 `!cc_` 共 **2** 处） | 后缀是**对象键的一部分**，不是查询参数 |
| 2 | 同一张图：`…5ac98b64N70acd82f.jpg` → **HTTP 404**；`…5ac98b64N70acd82f.jpg!cc_350x449.jpg` → **HTTP 200 / 60034 B / image/jpeg** | ⇒ 桶里存的是**独立对象**；那两行**只有缩略图、没有原图** |
| 3 | 另有 `…jpg!q70.dpg.webp` 一族（seed-jd 图片自带原站处理串） | 同一机制：**整串就是对象名** |

**⇒ 结论（给"约定未定"一个选项空间，⛔ 不是替谁拍板）**
- **MinIO 不做按需处理** ⇒ 任何"缩略图变体"都必须是**桶里另存的一份对象**（后缀进键），⛔ 不是"给 URL 加个参数"。
- 所以 mall-dev 侧只有两条路：**(a) 上传时多存一份**（服务端出变体，要引图像处理/加一步）；**(b) 不做缩略图**（现状：搬原图）。
- 数据里**已有 (a) 的先例** ⇒ 若选 (a)，键沿用 `!cc_<w>x<h>.<ext>` 与现有数据同构，不会长出第二套命名。

🔴 **2026-10-02 批106 已交付 (a)**（用户拍板取 (a)、尺寸 350×449）：会员上传口 `MemberFileController.upload` 上传时**另存一份** `!cc_350x449.<ext>` 变体（键 = `<原key>!cc_350x449.<ext>`），实现用 **JDK `javax.imageio`**（⛔ 不引新依赖；缩放至覆盖 350×449 后居中裁剪），**尽力而为**（webp 等 JDK 写不了的格式 ⇒ 只不产出变体、不影响原图）。判据 `MemberThumbnailVariantIT` 2 条（真图 ⇒ 变体解出来 350×449；伪图 ⇒ 不产出）+ 一发变异（跳过变体写入 ⇒ 恰好 1 红）有牙。✅ **2026-10-02 批108 已补 admin 上传口**：逻辑抽到共享类 `mall-common/.../common/util/ImageThumbnails`（`variantKey` + `coverCrop`），`MinioController`（商品图）与会员口同口径另存变体（判据 `MinioUploadEchoIT` 3/3，变异有牙）⇒ **两个上传口都齐了**。

⚠️ 一条只读观察（**不是缺陷**）：`id=30/31` 的 `pic` 指向"只有缩略图"的对象 —— 谁把后缀剥掉去取原图，这两张会 404。

🔴 **2026-10-04 批148 · 存量 backfill 盘点（只读）—— 结论：不做（有据）**：

- 全桶现读 **209** 个对象 = **207 原图 + 2 变体**，**成对 0**（任何原图都没有对应的 `!cc_350x449` 变体）；那 **2 个变体是孤儿**（其原图 `images/20180615/5ac98b64N70acd82f.jpg` / `5ad83a4fN6ff67ecd.jpg` **都不在桶里** ⇒ 与上面那条只读观察一致，**也无法靠 backfill 修复** —— 没有原图可生成）。
- 字节面：207 原图合计 **20,030 KB**；其中 **59 张 ≥128KB**（合计约 **16.1 MB**，多为种子商品/广告大图）、124 张 <128KB。
- 🔴 **消费者面（这才是决定项）**：三个前端仓现读 `thumbUrl|thumbSrc` ⇒ **只有 `mall-admin-web` 的评价图列**（`pms/comment/index.vue` + `utils/media.ts`）是**产品链**消费点；H5（`mall-app-web`）**零命中**；PC 那条在 `src/dev/GalleryView.vue` 且**未挂路由**（dev 草稿，非产品链）。
- ⇒ **判"不做"的三条理由**：① 唯一产品链消费者展示的是 `pms_comment.pics`，而活库那 3 张带图原图合计仅 **2,158 B**（批㊾ 现证）⇒ 350×449 变体大概率**比原图还大**，净收益为负；② 桶里那 59 张 ≥128KB 大图**没有任何 `thumbUrl` 消费点**（是种子商品/广告图）⇒ 给它们生成变体是**纯浪费**（约 207×45KB ≈ 9 MB 落桶而无人读）；③ 2 个既有变体是**孤儿**、其原图 404，backfill 无从修。
- **复议信号**（要动才动）：① 出现**新的产品链 `thumbUrl` 消费点**且它渲染的图 ≥128KB；② 或 `pms_comment.pics` 里出现大图（现读 3 张合计 2,158 B）；③ 或运维要求"桶内变体齐套"（运维口径，非本仓判据）。
- 🔴 **一处自纠**：第一版盘点把变体键规则写成"去扩展名再拼"⇒ 假报"成对 0 / 孤儿 2"；真规则 = `<完整原key>!cc_350x449.<ext>`（`mall-common/.../util/ImageThumbnails.java:29` 现证）。改对后**结论不变**，且那个错读数**没进台账**前就抓住了。
- 复跑配方：`docker cp mall-minio:/data/mall <tmp>`，按"含 `xl.meta` 的目录 = 一个对象键"枚举（`.qoder-tmp/b148-inventory.py` / `b148-sizes.py`；⚠️ `.qoder-tmp/` 被 gitignore，故配方写在这里）。取证 `logs/2026-10-04-批148-缩略图backfill盘点与不做判定.md`。
