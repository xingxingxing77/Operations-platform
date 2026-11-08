# AI 前端详细设计（总纲第三部分 §九 的展开）
> 🔴 **2026-11-08 剔除对话链（见 `docs/decisions.md` D114）**：SSE 帧（delta/ask/card/done）与卡片契约的消费方（前端客服 UI + `/chat/stream`）已整体摘除；前端仓（mall-app-web）的客服入口属另一仓，另行处理。本文契约正文为历史设计，照旧保留。

> **入口**：`plan/README.md`（计划目录）。本文件是 **分计划 `04-AI能力与RAG.md` 的展开件**——AI 前端可见面的设计正文（SSE 载荷与卡片契约、三仓令牌、H5 落地形状），不单独承载排期。
> 原名 `plan/2026-09-22-AI前端详细设计.md`，2026-09-23 21:1x 计划体系重组时更名并挂到 04 之下；**正文未改写**。


> 生成：2026-09-22 17:5x｜性质：**设计文档，不排期**（`plan3_entry: false` 未变，本文不开工）
> 取证范围：`E:\java-agent\mall-app-web`、`E:\java-agent\mall-admin-web` 两仓**字面令牌** + `mall-dev` 后端接口/表的存在性。凡未跑过的标 **[待验]**，集中在 §8。
> 与 §九 的分工：§九 是红线与索引，本文是可直接抄进代码的规格。**冲突以本文为准并回写 §九**。

---

## 0. 三条把 §九 推翻的实况（先说坏消息）

| # | §九 上一轮的话 | 取证实况（带出处） | 影响 |
|---|---|---|---|
| 1 | 「B 端三只读面板**挂进已有页面的操作列**」 | admin-web **没有评价管理页**：`src/views/` 下无 comment 目录、`src/apis/` 30 个文件里 comment **零命中**；「评价」只出现在 `views/pms/brand/index.vue:245`（假计数按钮）、`oms/order/orderDetail.vue:374`、`oms/order/setting.vue:105`。但**后端接口现成**：`mall-admin/.../AdminCommentController.java:12,29,39` = `GET /mall-admin/comment/list?productId=`（返回 `CommonPage<PmsComment>`）+ `POST /comment/{id}/status` | 评价面板＝**新建页**。顺带订正：计划 A5 写的 `PmsCommentController.java` 不存在，实为 `AdminCommentController` |
| 2 | 「`ums_risk_event` 只读列表」 | 该表**在本仓不存在**：`document/sql/*.sql` 零命中、Java/XML 零引用 | 风控面板依赖「建表 + 建 Controller + 建页」三件新活 |
| 3 | 「新页面不插 `ums_menu` 记录就**根本看不到**」 | 机理不准确。真分支在 `stores/permission.ts`：`hasPermission` 按 `route.name` 在 menus 里 find（`:42`），未命中则看 `hidden`（`:28-30`）——**不带 `hidden` 且无同名记录 ⇒ 路由根本不注册、连 URL 都 404**；**带 `hidden: true` 且无记录 ⇒ 可直接访问路径、只是不进侧栏**（`router/index.ts:140-145` 的 `orderDetail` 即此形状） | 结论（本期零 `ums_menu` 改动）**不变**，实现路径换成「隐藏路由 + 页面内入口」 |

---

## 1. C 端设计令牌：**不引入任何新色值**，全部复用现值

| 语义 | 值 | 出处 |
|---|---|---|
| 主色（**本仓语义＝价格色**） | `$base-color` / `$uni-color-primary` = `#fa436a` | `src/uni.scss:82,105`（覆盖 uni 默认 `#007aff:18`） |
| 页面底色 | `$page-color-base` = `#f8f8f8` | `uni.scss:80` |
| 浅底 | `$page-color-light` = `#f8f6fc` | `uni.scss:81` |
| 文字四级 | `$font-color-dark #303133` / `-base #606266` / `-light #909399` / `-disabled #c0c4cc` | `uni.scss:90-93` |
| 链接/信息蓝 | `$font-color-spec` = `#4399fc` | `uni.scss:94` |
| 分割线三级 | `#dce1e6` / `#e4e7ed` / `#ebeef5` | `uni.scss:97-99` |
| 图片占位底 | `$image-bg-color` = `#eee` | `uni.scss:102` |
| 字号 | `$font-sm 24rpx` / `$font-base 28rpx` / `$font-lg 32rpx`；**惯用 `+2rpx` 微调** | `uni.scss:85-87`；全仓高频实际值 `26/30/34/40rpx` |
| 价格字号 | `34rpx`（`$uni-color-primary` + `:before{content:'￥'}`） | `list.vue:616`、`product.vue:938-955` |
| 圆角 | 卡片 `16rpx` / 缩略 `3px`、`10rpx` / 胶囊 `100px` / 头像 `50%` | `product.vue:1355+`、`list.vue:559+`、`user.vue:414+` |
| 页边距 / 卡片内边距 | `$page-row-spacing 30rpx`；`20rpx 24rpx`、`28rpx 0` | `uni.scss:79` |
| 行高先例 | `1.6`（评论）、`46rpx`、标题 `80rpx` | `comment-section.vue:175` |
| 全局工具类 | `.clamp` `.ellipsis` `.b-b` `.b-t`（hairline＝`1px solid #e4e7ed` + `scaleY(0.5)`） | `App.vue:44-80` |
| 深色模式 | **无**（全仓无 darkmode / themeLocation / prefers-color-scheme） | grep 空 |
| CSS 框架 | **无** tailwind / uno / CSS 变量，纯 SCSS 变量 | `vite.config.ts:1-13`、`package.json` |
| tabBar | `selectedColor #fa436a`、`color #C0C4CC`、4 项固定 | `pages.json:290-321` |

### 1.1 两条身份色取舍（本文的核心决定）

- **AI 气泡不用主色 `#fa436a`**——该色在本仓语义已经是「价格」，用它会让每条 AI 消息都像报价，且与「立即购买」渐变条撞色。⇒ **AI 侧**：白底 `#fff` + `1px solid #ebeef5` 描边；身份标识（「AI 导购」角标、打字光标、思考中、追问条左竖线）统一用现成的链接蓝 **`$font-color-spec #4399fc`**。
- **用户气泡**用现成浅底 **`$page-color-light #f8f6fc`**。
- 代价：辨识度靠描边与左右对齐，不靠新色。换来的是全站调性不破、且**设计里没有任何一个未出现过的色值**。

---

## 2. 对话页 `pages/ai/chat.vue` 逐控件规格

### 2.1 页面注册（规范 12.6:963 强制，不注册即不可达）

```json
{
  "path": "pages/ai/chat",
  "style": { "navigationBarTitleText": "AI 助手" }
}
```
不用 `navigationStyle:"custom"`（那是 login/register/product 三页特例，`pages.json:92,99,136`）；**不开** `enablePullDownRefresh`（全仓仅 9 页开，对话页语义不对）；标题硬编码中文（全仓惯例），`globalStyle` 的 `navigationBarTextStyle: black` + `backgroundColor:#f8f8f8` 自然继承（`pages.json:284-289`）。

### 2.2 结构与类名（**kebab 平铺语义 + SCSS 嵌套 + scoped**；本仓不是 BEM 也不是原子类）

```
.content                背景 $page-color-base；display:flex; flex-direction:column; height:100vh
├── .msg-list           flex:1；<scroll-view scroll-y scroll-anchoring :scroll-into-view>
│   ├── .msg-row.ai / .msg-row.me
│   │   ├── .avatar     56rpx×56rpx；border-radius:50%；底色 $image-bg-color
│   │   ├── .ai-badge   「AI 助手」$font-sm+2rpx；色 $font-color-spec
│   │   └── .bubble     max-width:520rpx；padding:20rpx 24rpx；font-size:$font-base；line-height:1.6
│   │                     .ai → background:#fff; border:1px solid #ebeef5; border-radius:16rpx 16rpx 16rpx 4rpx
│   │                     .me → background:#f8f6fc; border-radius:16rpx 16rpx 4rpx 16rpx
│   ├── .msg-card       ← card 事件（2.3）
│   └── .msg-thinking   ← 思考中（2.6）
├── .ask-bar            ← ask 事件（2.4）
├── .fallback-bar       .b-t；$font-sm+2rpx；色 $font-color-disabled
└── .input-bar          fixed 底部（2.5）
```
`max-width:520rpx` 是**减法得来的、不新造尺度**：750 − 2×30（页边距）− 56（头像）− 2×20（间隙）＝ 594，留 74rpx 右边距给时间戳/滚动条视觉余量。

### 2.3 `card` 事件：商品卡直接复用列表项那一套

- 两列 `width:48%` + `&:nth-child(2n+1){margin-right:4%}`；图 `mode="aspectFill"`、`.image-wrapper` 高 `330rpx`、`border-radius:3px`、底 `$image-bg-color`
- 标题 `.title.clamp`（`$font-lg`、`line-height:80rpx`）+ 副标题 `.title2.clamp`
- 价格 `.price{color:$uni-color-primary}`，**`&:before{content:'￥'}` 已存在** ⇒ 数据里不再拼 ￥
- **载荷必须自带渲染字段**（`productId/标题/图/价/副标题`），前端不为渲染卡片再发一次请求
- 点击 → `uni.navigateTo('/pages/product/product?id=…')`，只允许站内白名单
- 懒加载：全仓仅 `cart.vue:27` 一处 `lazy-load` ⇒ AI 卡片**不引懒加载**（消息量小，保持简单）；无占位组件可复用

### 2.4 `ask` 事件（追问条，对应 §3.1 `pending_topic`）

`.ask-bar`：底 `#f8f6fc`、左竖线 `6rpx solid #4399fc`、`padding:20rpx 24rpx`。
标题「还需确认：预算」用 `$font-base`；已收集项 `.ask-collected` 用 `$font-sm+2rpx` + `$font-color-light`，逗号串（`预算 500 以内 · 用途 跑步`）。
取消 `.ask-cancel`：**文本按钮**（`$font-sm+2rpx`、`#4399fc`，不做成按钮形状，避免和主操作抢视觉）。
候选答案 chips：`height:56rpx; padding:0 24rpx; border-radius:100px; border:1px solid #ebeef5; font-size:$font-sm+2rpx`，点击＝填入输入框并发送。

### 2.5 输入区

`.input-bar`：`background:#fff; padding:16rpx 30rpx` + `padding-bottom: calc(16rpx + env(safe-area-inset-bottom))` **[待验 1]**。
`<textarea auto-height :maxlength="500" placeholder="想问什么，直接说">`（`$font-base`、`line-height:1.6`），右侧发送按钮 `height:64rpx; border-radius:100px`；**可发送态 `#fa436a`、禁用态 `#c0c4cc`**。
流式中该按钮换成「停止」，点击 `abort()`（同时给 A1 的 disconnect detection 当测试对象）。

### 2.6 流式 / 思考中 / 降级（首字延迟是真约束）

- 「思考中」：`.msg-thinking` 三个点 + `$font-color-light`，出现即滚到底。**不做骨架屏**（全仓无骨架组件；规范 §6:342 列的 `mix-loading.vue` 在 `src/components/` 已不存在）。
- 打字机光标：`.bubble.typing::after{content:'▍'; color:#4399fc; animation:ai-blink .9s steps(2) infinite}` —— **全文唯一新增动效**。
- **伪流式与真流式必须同一渲染函数**（喂片段 vs 一次喂整块），视觉不可分辨 ⇒ 见 §4.1。
- 降级（`fallback:true`）：顶部 `.fallback-bar` 一条「AI 暂不可用，已按普通搜索结果展示」，色 `$font-color-disabled`，**不弹 toast**（它不是错误）。
- 超时/429：同一位置换「网络较慢，点此重试」，**不自动重试**（与第二部分 F8 口径一致）。

### 2.7 空态

现成 `<empty>`（`components/empty.vue:10-19`，props 仅 `src?`）样式是 **`position:fixed` 全屏 + `#f5f5f5`**（`:23-40`）⇒ **只能在"首屏 0 条消息"时用**，列表中途用会盖住输入栏。首屏：`你好，我是 AI 助手` + 三条 chips（`帮我找 500 元以内的耳机` / `我的订单到哪了` / `这个能退货吗`）。

---

## 3. 三处入口的具体改法

### 3.1 「我的」页（`pages/user/user.vue:55-122`，样式 `:414-444`）

现状：`.order-section > .order-item` **硬编码 4 个 view**（`width:120rpx; height:120rpx; border-radius:10rpx`，图标 `<text class="yticon icon-xxx">`）；另有列表式 `.history-section` 用现成 `mix-list-cell`。

**方案 A（已拍板的金刚区）**：加第 5 个 `.order-item`。算术：容器内宽 690rpx，5×120＝600rpx 容得下，但现排布是固定宽 + 手写间距 ⇒ 须把 `.order-section` 改 `display:flex; justify-content:space-between` 并去掉手写 margin。图标**只能从 `src/styles/fonts.scss` 那 ~95 个 `.icon-*` 里挑**（不新增 ttf 字形；远端 `at.alicdn.com/t/font_1078604_…ttf` 是外部资源，别加）。
**方案 B（零新样式，建议与 A 同批做打底）**：

```html
<mix-list-cell icon="icon-kefu" iconColor="#4399fc" title="AI 助手"
               @eventClick="handleNavTo('/pages/ai/chat')" />
```
`iconColor` 既有用法是 `#5fcda2 / #e07472 / #54b4ef / #ee883b` 一组，`#4399fc` 与 AI 身份色一致。跳转**全走 `uni.navigateTo`**，未登录会被 `handleNavTo`（`:205-212`）改跳 `/pages/public/login` ⇒ **AI 页天然带登录门，不用自己写鉴权**。

### 3.2 商详页「问一问」（`pages/product/product.vue:125-147`，样式 `:1355-1443`）

**硬约束：底栏是固定宽度，不是 flex 比例。** `.page-bottom` = `position:fixed; left:30rpx; width:690rpx; height:100rpx; border-radius:16rpx`，子项 = 3 个 `.p-b-btn`（各 `96rpx×80rpx`）+ `.action-btn-group`（两个 `.action-btn` 各 `180rpx`，中间 `:after` 画 1px 线）⇒ 已占 `3×96 + 2×180 = 648rpx`，**再加一个 96rpx = 744 > 690，必爆**。

| 解 | 算术 | 评 |
|---|---|---|
| **① 推荐** | 四个 `.p-b-btn` 统一 `width:80rpx` → `4×80 + 360 = 680 ≤ 690` | 改动集中在一处样式；**不动**那个 `linear-gradient(to right,#ffac30,#fa436a,#f56c6c)` 的购买组 |
| ② | `.action-btn` 各 `168rpx` → `288+336=624` | 余量最大，但要动渐变组与 `:after` 分隔线定位 |
| ③ 并入 `.action-btn-group` 作第三枚（180→150rpx） | — | **否决**：购买/加购是转化主路径，不能被弱化 |

插入位置：`.p-b-btn 收藏`（`:134-137`）与 `.action-btn-group`（`:139`）之间，复用 `.p-b-btn` 类与一个 `yticon` 图标。带上下文跳转：

```ts
uni.navigateTo({ url: `/pages/ai/chat?productId=${id}&keyword=${encodeURIComponent(name)}` })
```
**小程序端 URL 参数必须 encode**；对话页把 `productId` 拼进**首轮消息文本**（不塞 header、不塞本地存储），让购物助手 Agent 天然拿到上下文。

### 3.3 搜索页 AI 洞察（`pages/product/list.vue`）

在 `.search-bar`（`:2-13`）与 `.navbar`（`:15-30`）之间插 `.ai-insight`：底 `#f8f6fc`、`$font-sm+2rpx`、左竖线 `6rpx solid #4399fc`、`padding:16rpx 24rpx`；内容＝`aiInsight` 一句结论 + 右侧「按此条件筛选」文本按钮（`#4399fc`）。降级时同位换「AI 筛选暂不可用」（`$font-color-disabled`）。
**高亮仍只能绑 `highlightName`**——`T-34` 实测响应体里 `name` 是原文裸标签（`list.vue:51-55` + `utils/highlight.ts:17-24` 只正则换 `<em>`）。

---

## 4. 请求层：三条会咬人的实况（全出自 `mall-app-web/src/utils/http.ts`）

1. **`:20` `options.timeout = options.timeout ?? 10*1000`＝10 秒**，而一轮 LLM 常超 ⇒ AI 请求必须显式 `timeout: 60000`，否则被自家前端层掐断。
2. **`:27-30` `options.header.Authorization = token`，不带 `Bearer ` 前缀**（Sa-Token 裸 token）。而计划 §3.1 写 `Bearer aiTicket`、网关透传 `X-AI-Ticket` ⇒ **定稿：AI 通道只用 `X-AI-Ticket: <ticket>`，绝不复用 `Authorization`**，避免两套凭据在同一头上互相覆盖。**「绝不复用 `Authorization`」这半句按用户 2026-09-22 19:0x 的裁定订正为「双头同发」**：`Authorization` 给网关（白名单不含 `/mall-ai/**`，D41 又已证凭据不替代登录态）、`X-AI-Ticket` 给 mall-ai，各管一段。原意「不要让两套凭据挤在同一个头上」保留。收口条件见 §8.1 的 [待验 4]。
3. **`http()` 只 resolve `data.code === 200`**，`401` 直接 `memberLogout()` + 跳登录（`:103-108`）⇒ **流式不走 `http()`**（SSE 帧里没有 `code`，会被判失败并弹错）。换票是标准 `CommonResult`，**可以**走 `http()`。
4. 拦截器只挂 `uni.addInterceptor('request'|'uploadFile')`（`:35-37`）⇒
   - **H5**：全局 `fetch` 天然绕过 ⇒ 必须**手工拼** baseURL + `X-AI-Ticket` + `source-client`（现拦截器注入的是 `'source-client': 'miniapp'`，`:23`，H5 侧要跟后端确认取什么值 **[待验 3]**）。
   - **mp-weixin**：`uni.request({enableChunked:true})` **会**被拦截器改写相对路径、注入裸 `Authorization`、套 10s timeout ⇒ §8 专设一格验污染。
5. 新增环境变量（**不写相对路径**，沿用「baseURL 自带服务段」的 Q4 口径）：`VITE_API_AI_BASE_URL = http://localhost:8201/mall-ai`（现 `VITE_API_BASE_URL = …/mall-portal`，`.env:8`）；拼接结果按 §一 前缀定稿 → `…/mall-ai/chat/stream`。

### 4.1 事件解析与 IO 解耦（「伪流式＝降级路径」成立的唯一前提）

```ts
// src/utils/ai-sse.ts —— 纯函数，双端共用，可单测
export type AiEvent =
  | { type: 'delta'; text: string }
  | { type: 'card'; payload: AiCardPayload }
  | { type: 'ask'; payload: AiAskPayload }
  | { type: 'done'; fallback?: boolean }
  | { type: 'error'; message: string }

export type AiStreamParam = { ticket: string; productId?: number; text: string }

export function createAiEventParser(): (chunkText: string) => AiEvent[]
```
- 只吃「任意长度文本片段序列」→ 吐事件数组；**一次喂整块＝伪流式**，不写第二套代码。
- 不做轮询、不开第二端点（违反 §九 单入口）。
- 类型一律 `type`（规范 7.2:486 **禁 `interface`**）、参数类型**单数** `XxxParam`（5.3:138）。

---

## 5. 渲染层：AI 文本怎么显示（禁 `v-html` 的可落地形态）

现状即风险源：全仓只有两处 `<rich-text>`——`product.vue:121` 把后端 `desc` **原样 HTML 无消毒**插入，`list.vue:51-55` 只正则换 `<em>` ⇒ `T-34` 那族存储型 XSS 面。**AI 侧不再加第三条**。

- 正文一律 `<text user-select>{{ line }}</text>`，按 `\n` **预切成数组**再 v-for；H5 给 `.bubble` 加 `white-space: pre-wrap`。
- 允许的 markdown 子集**解析成结构**，绝不拼 HTML 字符串：`**粗**` → `<text class="md-strong">`（`$font-color-dark` + `font-weight:600`）、`- 项` → `<view class="md-li">`（前缀 `·`，`$font-base`）、`` `码` `` → `<text class="md-code">`（底 `#ebeef5`、`$font-sm`）。
- **不支持**：标题、图片、表格、任何 HTML 标签（一律当纯文本，`&lt;` 不解析）；链接只允许 `pages/` 白名单 + `uni.navigateTo`，**杜绝 LLM 吐外链**。
- 判据（进 §9.6 与 FA2 验收）：mock 喂 `AIprobe<script>alert(1)</script>TAIL` → H5 DOM 无 `script` 节点、小程序 `nodes` 内无该标签、页面渲染出原始字面文本。

---

## 6. B 端规范：**不许把 C 端主色带进后台**

| 语义 | 值 | 出处 |
|---|---|---|
| 主色 | Element 默认蓝 `#409eff`（**未改主题**） | `styles/element/index.scss:6`，经 `vite.config.ts:47-50` `additionalData` 注入 |
| 语义色 | success `#67c23a` / warning `#e6a23c` / danger `#f56c6c` | `element/index.scss:10-22` |
| 侧栏 | 底 `#304156` 文 `#bfcbd9` 激活 `#409EFF` | `components/Sidebar/index.vue:28` 硬编码 |
| 布局类 | `.app-container{padding:20px}` `.filter-container` `.operate-container` `.table-container` `.pagination-container` | `styles/index.scss:64-94` |
| 工具类 | `.font-title-medium` `.font-small` `.color-danger` | `styles/index.scss:124-166` |
| 输入框宽 | `.input-width{width:203px}` | `views/oms/order/index.vue:425-429` |
| `$customColor:#27ba9b` | 定义在 `styles/var.scss:2`，**全仓 0 引用** | 别拿它当"AI 色" |
| 版本 | element-plus 2.12 / vue 3.5 / pinia 3 / vite 7 / sass 1.96 | `package.json:23-57` |

**AI 语义 → Element 语义色**（不自造）：AI 摘要标签 `el-tag size="small" type="info"`；情感极性 `success`/`warning`/`danger` 三档；降级 `el-alert type="info" :closable="false" show-icon`；**SQL 拒绝** 用 `.color-danger` 文字块 + 审计表行（`#f56c6c` 由 Element 提供，不写死）。

**三段式照抄 `views/oms/order/index.vue:298-409`**：`el-card.filter-container shadow="never"` + `el-form :inline label-width="140px"` → `el-card.operate-container` 内 `<Tickets/><span>数据列表</span>` → `.table-container` + `el-table border v-loading="listLoading"`（列：定宽列写 `width`，长文本列**不写 width 即自适应**）→ `.pagination-container` + `el-pagination background :page-sizes="[5,10,15]" layout="total, sizes,prev, pager, next,jumper"`。
**按钮**：只读动作用 `size="small" type="primary" link`（ums/brand 系风格）；确认一律 `ElMessageBox.confirm`（**全仓 0 处 `el-popconfirm`**）；`v-if`/`v-show` 现两页不统一（`apply/index.vue:242` 用 `v-if`、`order/index.vue:384+` 用 `v-show`）⇒ **本期新代码统一 `v-if`**。
**弹层**：只有 `el-dialog`，宽 `30%/40%/50%`；AI 回复建议用 `width="40%"`；**不引 `el-drawer`（全仓 0 处）**。
**空态**：全仓无 `el-empty`、无 `empty-text`，靠表格默认「暂无数据」⇒ AI 面板**不自定义空态**。
**组件**：`src/components/` 只有 Breadcrumb/Hamburger/ScrollBar/SvgIcon/Tinymce/singleUpload/multiUpload，**无表格/分页通用封装**（三段式靠复制粘贴）⇒ 别指望复用，照抄结构即可；`unplugin-vue-components` 已自动注册，新组件放对目录即可免 import。
**类型**：`CommonResult<T>{code,message,data}`（`types/common.d.ts:2`）、分页只 `CommonPage<T>`（5.4），API 命名 `xxxAPI`、一表一文件（`apis/returnApply.ts:13-19` 为样）。

### 6.1 🔴 由前端反推出的后端契约（要回写 §3.2 / A6.1，已回写）

`mall-admin-web/src/utils/http.ts:29-38`：响应拦截器对 **body `code !== 200` 一律弹红色 `ElMessage` 并 `reject('error')`**，调用方 catch 按既有约定**不再弹**（`views/oms/apply/index.vue:117-119`）。
⇒ 若 Text-to-SQL 的「越权拒绝」按 `code:500` 返回，会被压成一条 toast，**面板里的「明确拒绝 + 审计留痕」永远渲染不出来**。
⇒ **定稿**：拒绝必须 `HTTP 200 + code:200 + data.status='REJECTED' + data.reason/auditId`。
**定性**：这不是体验细节——**渲染不出来 = 审计对用户不可见**，属"把体验缺陷当安全特性"的反面。

### 6.2 三个面板的落点（按 §0 实况改后）

| 面板 | 落点 | 新增文件 | 可复用接口 |
|---|---|---|---|
| 评价 AI 摘要 / 回复建议 | 新建 `views/pms/comment/index.vue` + **隐藏路由 `hidden:true`**；入口挂 `views/pms/product/index.vue:492-507` 操作列一个 `link` 按钮带 `productId` | `apis/comment.ts` | ✅ `GET /mall-admin/comment/list`、`POST /comment/{id}/status` 现成 |
| Text-to-SQL 面板 | 新建 `views/oms/aiQuery/index.vue` + 隐藏路由；入口挂首页卡片 **[待验 5]** 或订单/报表页右上 | `apis/aiQuery.ts` | A6.1 `POST /admin/ai/query`（新建） |
| 风控事件列表 | 新建 `views/ums/riskEvent/index.vue` + 隐藏路由 | 依赖建表 + Controller | ❌ 全靠 A6.1 |

⇒ **FA4 1.5 → 2.5 人日**；§九 合计 6.3 → **7.3**；总工期 29–35 → **30–36**（已回写）。

---

## 7. 文件与命名清单（逐条对齐 C 端规范硬条款）

| 类型 | 路径 / 命名 | 规范依据 |
|---|---|---|
| 页面 | `src/pages/ai/chat.vue` | 12.6:963「新页面必须在 `pages.json` 注册」 |
| API | `src/apis/ai.ts` → `aiTicketCreateAPI`、`aiChatStreamAPI`（后者**不走 `http()`**） | 5.2:123 以 `API` 结尾 |
| 类型 | `src/types/ai.d.ts` → `type ChatParam`、`type AiCardPayload`、`type AiAskPayload`、`type AiEvent` | 7.2:486 禁 `interface`；7.2:489 types 与 apis **一一对应**；5.3:138 参数类型**单数** |
| 组件 | `src/components/ai-bubble.vue`、`ai-card-product.vue`、`ai-ask-bar.vue` | 5.1:116 文件名 kebab；⚠️ **easycom 只覆盖 `^uni-`（12.7:964）⇒ 必须手写 import**（与现有 5 个组件同） |
| 解析 | `src/utils/ai-sse.ts` | 纯函数、可单测 |
| SFC | `template → script setup lang="ts" → style lang="scss" scoped`；区块用 `// ===== xxx =====` | 7.4.1:656 / 7.4.2:661 |
| 通用 | 只 `async/await`；事件 `handle` 前缀；样式 `rpx` 优先；图标 `yticon` | 7.4.3:768 / 5.5:286 / 12.3:960 / 12.5:962 |

⚠️ **规范自身有陈旧条目**：§6（`:342-345`）列的 `mix-loading.vue`、`share.vue`、`upload-images.vue` 在 `src/components/` **已不存在** ⇒ 照规范 import 会当场报错。本期可复用的只有 `empty` / `mix-list-cell` / `star-bar` / `uni-number-box` / `comment-section` 五件。
⚠️ 最新页面 `pages/seckill/index.vue` 的函数名 `switchSession` / `onGrab` **未遵守 `handle` 前缀** ⇒ AI 页按规范写，别照抄邻居页。

---

## 8. [待验] 清单（FA0 探针一次跑完，跑完前本文只算「按现状设计」）

1. `env(safe-area-inset-bottom)` 在 H5 + mp-weixin 的实际留白（**本仓无先例**）。
2. `uni.request({enableChunked:true})` 能否拿到分块、且**不被 `http.ts` 拦截器污染**（相对路径改写 / 裸 `Authorization` 注入 / 10s timeout 是否可覆盖）。
3. H5 `fetch` + `ReadableStream` 在 `VITE_API_AI_BASE_URL` 下的跨域行为，以及网关 SCG(Netty) 是否聚合响应体（`X-Accel-Buffering: no` 本机是空操作——无反代 Nginx）。
4. 只带 `X-AI-Ticket` 打 `/mall-ai/**` 的网关真实读数（白名单 `mall-gateway/src/main/resources/application.yml:62-93` 不含该路径；D41 已证内部凭据不能替代登录态）。H5 侧 `source-client` 该取什么值也在此格定。
5. `mall-admin-web` 是否有 `views/home/index.vue`（决定 SQL 面板入口挂哪）。
6. `<text>` 数组渲染在 mp-weixin 真机的换行与 `user-select` 支持度。

跑完这 6 条：本文 [待验] 清零，§九 与三处工期数字才允许再改一次。

### 8.1 执行进度（2026-09-22 18:5x 追加，另一会话的 FA0 探针轮；只追加不改动上面六条原文）

| # | 状态 | 读数 / 还欠什么 |
|---|---|---|
| 1 | ❌ 未跑 | safe-area 留白要真机/有头面板，本轮 `take_screenshot` 被面板 hidden 挡住 |
| 2 | ⚠️ 半（🔴 本行 2026-09-23 批5 按代码实况改写，旧稿「**小程序端未实现 `enableChunked`**，第一版直接按伪流式落」**与代码相反、已作废** = M2b 的 D-3） | 实况 = **真分块已实现**：`mall-app-web/src/apis/ai.ts:223` `enableChunked: true`；`:260-266` 先探测 `typeof chunkCapable.onChunkReceived === 'function'` 才挂帧回调，探测不到才退化成 `success` 整段到达（两条路喂同一个 `createAiEventParser`，注释在 `:182-183`；开了 `enableChunked` 后微信端 `res.data` 是 ArrayBuffer，`:78`/`:228` 已按此解码）⇒ **不要再照旧稿去"实现"一个已存在的东西**。⚠️ 但「污染」这一格**依旧没有读数**：小程序 09-22 22:1x 已裁出范围（不起微信开发者工具），按「故意不验」结案，本流只有 H5 侧有实测（见 #3） |
| 3 | ✅ H5 半 / 🟡 网关半 | H5 `fetch` 逐帧实测通过（字数 0→43→53→86→卡片，间隔 ~300ms 与 mock 帧距同形），跨域靠 mock 回显 ACAO；**SCG 是否聚合响应体**：批66 网关路由与整段帧序列已通（J4/J5），但「逐帧到达/不聚合」的时序读数与 66-3⑤ 同批**待真流**（被模型 key 挡）；mock 的 CORS 不能当网关会放行的证据这条照旧 |
| 4 | ✅ **已跑（批66，2026-09-28）** | 只带 `X-AI-Ticket` 经网关 `:8201` = **放行**，答话方是 mall-ai 不是网关（J4 读数 `.qoder-tmp/b66-e2e2.out`）⇒ 双头同发里**承重头 = `X-AI-Ticket`**；`Authorization` 只在换票那一步承重。凭据口径照旧：双头同发（§4.2 订正）。读数落 `docs/api/ai.md` §4 |
| 5 | ❌ 未跑 | 本轮零 admin 侧改动 |
| 6 | ❌ 未跑 | 同 #2，需真机/开发者工具 |

另外三条本轮已实测到、但不属于上面六格的：`res.on('close')` 才是断连信号（`req.on('close')` 不触发，已写成反哺 B-F8）、票过期的「重换 + 只重发一次」闭环、md 子集与 `<script>` 注入的渲染判据。明细与工装见 `plan-archive/_archive/support/2026-09-22-AI能力前端实施计划.md` §3.1/§3.2、`mall-app-web/tools/ai-stream-{mock,probe}.mjs`。
