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

5. **收口复核时降级了自己刚写下的一条归因**：Q3b 日志 §5.3 我先把热搜里那条 `小米 score=2` 的杂散写入写成「已追认到驱动器作业、不再是悬案」。复查发现它那条记录**只有一次调用，只能解释 1 分**，且我 18:41 的探针是**经网关**发的（当时被我误写成「直连复现了跨桶机制」，其实它证明的是窗口内同桶只加一次）。已把日志、`docs/api/search.md` §6.5、队列变更日志三处统一降级为「极可能、数量对不严、未定案」。教训：**归因的强度不能超过证据**，一次调用不能写成两次事件的定案。→ **本轮 §7.3 已把它定案**（真相是「经网关 + 直连」两次探测，不是一次），三处措辞已同步更新。
6. 为跑 dev 服务在 app 仓根目录落了临时日志文件（已被 `.gitignore` 覆盖，未进提交），收尾已删。**但 dev 服务本身故意留着**：`TaskStop` 只杀 `npm run dev:h5` 的包装器，node 子进程（PID 15952）仍监听 :5174 —— 与 §Q3b 日志里 `spring-boot:run` 的 java 子进程同一个坑。既然本轮截图没取到，就留着让你自己开面板看：`http://localhost:5174/#/pages/product/list?keyword=小米`（高亮）与 `http://localhost:5174/#/pages/product/search`（猜你想搜）。不要了就 `powershell Stop-Process -Id 15952 -Force`。

---

## 6. 文档同步与提交

按「文档同步表」：
- **新建 `docs/frontend/app.md`**（此前是「⬜ 待补」，现在有实测内容才建，不是空占位）：命令与门禁口径、两条接口基址及为什么必须是绝对地址、双源分流表、§4 的实测证据、验证陷阱、未验边界（**只验了 H5**，小程序/APP 端 `<rich-text>` 表现未测）。
- `docs/api/search.md`：§2 补 **`pageNum` 是 0 基**（含「发 1 基会 total=6/list=[]」的实测）与实际消费方；§6.5 补前端已接通。
- `docs/decisions.md`：新增 **D28**（双源分流的理由与代价）；条数 27 → 28。
- `docs/README.md`：`frontend/app.md` 行改成 🟡（Q4 部分已写、其余归 Q8），`api/search.md` 行同步「前端已接通」。
- 前端仓改动单仓提交 `mall-app-web e1e4b42`，本仓文档与本日志单独一条提交。**全程未 push。**

---

## 7. 三条「未验」的逐条收口（19:1x–19:4x，应要求排查）

追加提交：前端仓 **`mall-app-web e8d0838`**（高亮内联样式转换，2 文件 +23/-2）；本仓文档 + 两张截图见 §7.5 的提交。

### 7.1 截图：拿到了，但第一次失败的原因不是「面板 hidden」

**现象**：内置面板 `take_screenshot` 被挡（`visibilityState=hidden`、`viewport=0x0`）→ 改用自起无头 Chrome。第一次用 `chrome --headless=new --screenshot --virtual-time-budget=15000` 拍出来是**导航栏 + 空列表**的半张页面（12KB），看着像功能坏了。

**排查过程**：改走 CDP（`--remote-debugging-port=9222` + Node 22 的全局 `WebSocket` 连 `webSocketDebuggerUrl`），先轮询 `.goods-item` 再拍。探针同时抓控制台与网络，拿到真因：

```
[console.error] 加载分类树失败 Object
[console.error] 加载商品列表失败 Object
[failed] net::ERR_CONNECTION_REFUSED   ×4
manual fetch: FETCH-ERR Failed to fetch
```

**根因**：**`mall-gateway` 已经不在了**（`netstat` 查不到 8201，原 PID 8828 消失），与无头浏览器无关。`--virtual-time-budget` 不等真实网络这一点也成立，但**它不是本次空白页的原因** —— 先查环境再怪工具。

**解决方案**：重启网关（`mvn -o -pl mall-gateway spring-boot:run -Xmx512m`，PID **29704**，`Started … in 5.427 seconds`，`GET :8201/mall-search/esProduct/search/hotwords` → 200），再用 CDP 轮询拍图。

**效果（真看到了）**：
- `logs/attachments/2026-09-20-q4/search-highlight.png`（836KB）：6 个商品标题开头的「小米」**全是斜体**，第三条是「*小米*（MI）*小米*电视4A」**双段高亮**，页面上没有任何字面 `<em>`；图片、价格、销量正常。
- `logs/attachments/2026-09-20-q4/search-hotwords.png`（39KB）：「猜你想搜」下 5 个粉底热词 chip，且无历史词时不再出现「暂无搜索记录」。

### 7.2 跨端 `<rich-text>`：消除 UA 依赖 + 编译产物验证

**现象**：`<em>` 在 H5 恰好斜体，但小程序/APP 端不保证。

**排查过程**：查 uni-app 官方 `rich-text` 文档，得到三条口径 —— `em` 在**受信任标签表**内（不会被剥）；**全局支持 class 与 style 属性**；**「仅自定义组件的 css 样式对 rich-text 中的 class 生效」**，且**文档从未承诺应用 UA 默认样式**。

**根因**：把「H5 看起来是斜的」当成跨端结论，依据只有一条浏览器默认样式，而 rich-text 在非 H5 端是原生渲染。

**解决方案**：新增 `src/utils/highlight.ts`，把 `<em>` 转成 `<span style="font-style:italic">` 再交给 `:nodes` —— 斜体由**各端都认的内联样式**表达。取舍登记 **D29**。

**效果**：
- `npm run build:h5` exit 0、`npm run build:mp-weixin` exit 0。
- **产物级证据**：`dist/build/mp-weixin/utils/highlight.js` 内含 `font-style:italic">').repla…`；`dist/build/mp-weixin/pages/product/list.wxml` 编译成 `<rich-text wx:if="{{item.b}}" class="title clamp" nodes="{{item.c}}">`。
- **H5 DOM 级证据**（转换后）：`hasEm=false`、`span[style]="font-style: italic;"`、`getComputedStyle(span).fontStyle==='italic'`、`textContent` 不含 `<`，双段那条拆成 **2 个 span**。
- ⚠️ **仍未验的部分要说清**：本机**没装微信开发者工具**（`C:\Program Files (x86)\Tencent\微信web开发者工具` 不存在）也无真机/模拟器 → 小程序与 APP 端的**运行时渲染**没跑过。这条只能到「编译产物形状正确 + 不再依赖 UA」为止。

### 7.3 热搜杂散写入归因：**定案，而且是我自己触发的**

**现象**：`小米 score=2` 上一轮被我写成「已追认」，收口时降级为「未定案」。本轮查实到可以定案。

**排查过程与证据（四步，互相咬合）**：

1. **排程作业字段直接否掉了「心跳醒来」**：`qoder_cron list` 显示两个作业都 `enabled:false`、`pauseReason:"manual"`、`nextRunAt:null`；驱动器的 `lastRunAt=1789897210915`（**17:40:11**）+ `lastDurationMs=1360881`（22m40s）= **18:02:51**，与它的 `updatedAt=1789898571796`（18:02:52）同一秒 —— 即最后一次运行在 18:02:51 结束、作业随即被 disable。**18:13 不可能有驱动器槽醒来。**
2. **找到真正的作者**：`read_chat_session 44ceacf3-…`（标题「启动自动化开发执行」，即 16:40 那轮 Q3 的会话）有第三个 turn，时间戳 `2026-09-20T10:11:20.237Z` = **18:11:20**，其内容正是那条「18:13 只读观测」的写入过程。它的工具输出里有两次探测：一次 `=== 经网关 ===  code= 200 操作成功`，一次 `=== 功能身份判据 ===` 打出 `code=200 total=6` + `highlightName=<em>小米</em>8 全面屏…`（直连 `:8081`）。
3. **机制可复现**：清键后，同一个词**一次经网关 + 一次直连 `:8081`** →

```
score = 2
mall-dev:search:hotword:dedup:192.168.100.1:双桶验证词
mall-dev:search:hotword:dedup:127.0.0.1:双桶验证词
```

   两个来源地址各占一个 60s 去重桶，**正好解释 2 分**。
4. **时间自洽**：那两次探测在 18:11–18:12，键 TTL 60s；我 18:14:00 扫描时只剩 18:13:14 创建的 `…192.168.100.1:小米手机` 一条 —— 与「`小米` 的两个键已过期」完全一致。

**根因（因果链）**：**我** 18:11 为重启 mall-search 而 `Stop-Process` 掉了 PID 20216，而那个 JVM 是 16:40 那轮自动化会话用 `mvn spring-boot:run` 起的 → 它的 mvn 在 18:11:19 报 `Process terminated with exit code: -1` → **后台任务失败通知把那个已经冷掉的会话唤醒** → 它按 `mode: halted` 做只读核对，期间用 `keyword=小米` 打了两次探测（经网关 + 直连），写下 `score=2`，并追加了那条观测。

**结论与措辞修正**：
- 该写入**定案**为「被自身后台任务失败通知唤醒的旧自动化会话的两次探测」，不再是「未定案」。
- 那条观测自称「**下一个驱动器槽醒来**」是**错的** —— 醒来的不是排程槽，而是一个冷会话；它自己也不知道自己为什么醒。
- **上一轮我把它当成「心跳噪声」并写进 `next_run_hint` 的那句「19:1x 后驱动器作业可能再次醒来」同样不成立**（作业已 disable，`nextRunAt:null`），本轮一并纠正。

### 7.4 环境后果与新增坑（照实记）

- **网关静默死亡原因未追到**：PID 8828 在 18:4x（我的 Q4 实测当时全部经它成功）到 19:2x 之间消失，`.qoder-tmp` 里没有它的 stdout（是更早的会话起的），未追到退出码。当前可用内存 4.77GB、6 容器 healthy。**已重启，现 PID 29704。** 这条对 Q5 有意义：集成测试前必须重新核对 JVM 清单，不能沿用上一轮的「在跑」结论。
- **新坑（值得进禁止清单级别）**：**杀掉不是本会话起的 JVM，会通过「后台任务失败」通知唤醒那个会话**，而它带着一小时前的认知回来写共享文件（队列）。以后停别人的服务前，先确认它是谁起的；本会话起的 `spring-boot:run`/`dev:h5` 子进程也不会随 `TaskStop` 死，需按端口反查 PID 单独停。
- 我这次诊断里用 `keyword=小米` 做过一次 in-page `fetch` 探测（19:27），所以热搜里又出现了一条 `小米` —— 这次来源明确，是我自己。

---

## 8. 小程序运行时验证：跑通了，而且跑出一个会静默退化的事实（21:0x–21:4x）

用户装好微信开发者工具并开了服务端口后接手。提交：`mall-app-web 7c8ab92`。取证全文另见 `error/2026-09-20-Q5前-mp-weixin-appLaunch-timeout.md`（本目录约定：未解决时先记在 `error/`，解决后不删、在文末追加结论）。

**三个根因是叠加的**，所以逐个单独试都试不通：

1. **appid 不匹配**。`src/manifest.json` 写 `wx89f2e44c834bb7c9`，而 `cli auto` 输出 `Using AppID: wx2fac19d9633053ff` → 模拟器不启动，只反复 `routeTo appLaunch timeout`，`getApp()` 为空。改 appid 后 `getApp()` 才为真。
2. **IDE 编译缓存不跟磁盘失效**。改完产物后 `cli close`→`open`→`auto` 甚至整个 IDE 退出重启，运行时读到的还是旧常量。定位手段是在 IDE 数据目录里 grep 旧值：`WeappCache/WeappCompileCache/<hash>/` 命中 `your-domain` → 删掉该 hash 目录才真正重编。（`cli cache clean` 参数形态不对，报 `Missing required argument: clean`。）
3. **`uni build -p mp-weixin` 默认 production 模式**，把 `.env.production` 的占位域名烘进产物 → 页面请求全打到不存在的域，且返回 200 + 非 JSON，前端表现为 `code=undefined` → 「加载商品列表失败」。改用 `npx uni build -p mp-weixin --mode development` 才落到 `localhost:8201`。

**跑通后的判据**（`miniprogram-automator` 连 `ws://localhost:9420`）：`.goods-item` = 6、`.hotword-item` = 5、无历史词时空态不存在；在页面里 hook `wx.request` 后三条请求 `status=200 code=200`。

**⚠️ 新发现（这条比「跑通」重要）**：小程序 `<rich-text>` **不把 `font-style:italic` 应用到中文字形**。我用 `color:#f63c41` 做对照 —— 模拟器里「小米」渲染成**红色但仍是正体**，H5 同一份代码同一份数据是**既红又斜**。也就是内联 style 生效、但斜体这条路在小程序端是死的。

**据此改的代码**：`toRichTextNodes` 的样式定为 `font-style:italic;color:#f63c41`，**可辨性交给颜色，斜体只当 H5 加成**。若不加这一条，§4/§4.1 里「已消除 UA 依赖」的结论只成立一半 —— 小程序端看起来跟「高亮没做」一模一样，而且**不报任何错**。D29、`docs/frontend/app.md` §4.1/§5.1/§6、`docs/api/search.md` 的 `highlightName` 行都已同步。

**过程中的自纠**：第一次看小程序截图我差点直接下「斜体没生效 = bug」的结论，改成先做 color 对照实验才分清是「内联样式被丢弃」还是「斜体不被支持」—— 这两种失败模式的修法是相反的，靠肉眼猜会修错方向。另外 `page.setData()` 注入对照行**没有生效**（被 Vue 的重渲染覆盖），所以 A/B 最终是靠改真实代码 + 重新构建做的，不是靠改运行时状态。

**仍未验**：App 端（Android/iOS 打包）与真机；本机只有模拟器。
