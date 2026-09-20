# 小程序运行时验证被 `appLaunch timeout` 挡住

- **记录时间**：2026-09-20 20:5x（`date` 实测 20:51 后那批日志）
- **出现阶段**：阶段五/六之间 —— Q4（C 端搜索接 ES）交付后的**跨端补验**，即「小程序/APP 端 `<rich-text>` 是否真把关键词渲染成斜体」这一条未验边界
- **状态**：✅ **已解决**（21:4x，见文末「✅ 已解决」与「新发现」两节）。三个叠加根因：appid 不匹配 / IDE 编译缓存不失效 / `uni build` 默认 production 模式烘进占位域名
- **影响面**：**不影响任何已交付功能的正确性判定**（H5 端已用截图 + DOM + 计算样式三重证据确认斜体生效、无字面标签；`mp-weixin` 编译通过且产物形状正确）。只是「各端不依赖 UA 默认样式」这个设计意图，还差小程序运行时的最后一次眼见为实。

## 1. 现象

微信开发者工具已安装、已启动、已登录，CLI 服务端口已开，自动化端口能连上，**但小程序从未真正启动**：

```
mp.evaluate(() => ({pages: getCurrentPages().length, app: !!getApp()}))
  → {"pages":0,"app":false,"routes":[]}
mp.pageStack()  → []
mp.reLaunch('/pages/product/list?keyword=…')
  → FAILED: Cannot destructure property 'rawPath' of 't.getPageMetaByWebviewId(...)' as it is null
```

IDE 侧日志反复报同一个错（`WeappLog/logs/2026-09-20-20-51-21-950.log`）：

```
[2026-09-20 20:51:32.904][ERROR] routeTo appLaunch timeout
[2026-09-20 20:51:40.683][ERROR] routeTo appLaunch timeout
```

同一错误在 20:36:34、20:37:16(×2)、20:43:51、20:44:05 也各出现过 —— 是**稳定失败**，不是偶发。

## 2. 已排除的原因（都实测过，别重复查）

| 怀疑 | 排查命令/依据 | 结论 |
|------|----------------|------|
| CLI 服务端口没开 | `User Data/<hash>/Default/.ide-status` 内容为 `On`；`cli islogin` → `{"login":true}`；IDE HTTP server 在 `127.0.0.1:19325` | ❌ 已排除，闸口是开的 |
| 需要「构建 npm」 | `dist/build/mp-weixin` 下**无 `miniprogram_npm`**，`app.js` 只 `require("./common/vendor.js")`（uni-app 自打包含） | ❌ 已排除 |
| 页面表缺页 | `app.json` 有 28 个页面，含 `pages/product/list`、`pages/product/search` | ❌ 已排除 |
| 打开的是错误工程（源码根不是合法 mp 工程） | 日志里 `DevtoolsFileWatcher` 同时列了 `mall-app-web` 与 `mall-app-web/dist/build/mp-weixin`；执行 `cli close --project E:\java-agent\mall-app-web` + `cli open/auto --project <dist>` 后**仍超时**，watcher 仍列两个路径 | ❌ 排除（但这条最可疑，见 §3） |
| 内存不足导致模拟器起不来 | 停掉本阶段用不到的 `mall-mongo`+`mall-rabbitmq`，可用内存 1730MB → **2425MB**，重试**仍超时** | ❌ 排除（顺带确认：这两个容器对搜索/秒杀验证确实不需要，已按「只开必要服务」的规则停着） |
| 产物本身有问题 | `npm run build:mp-weixin` exit 0；产物内 `utils/highlight.js` 含转换、`pages/product/list.wxml` 是合法 `<rich-text nodes=…>` | ❌ 排除 |

## 3. 当前最可能的怀疑（需要用户在 GUI 里看一眼才能定）

**AppID 不匹配**。CLI 两次都报：

```
- Fetching AppID () permissions
✔ Using AppID: wx2fac19d9633053ff
```

而 `dist/build/mp-weixin/project.config.json` 里写的是 **`wx89f2e44c834bb7c9`**。IDE 实际用的是另一个 appid —— 若该 appid 不属于当前登录账号、或项目未通过该 appid 的权限校验，模拟器可能拒绝启动 app（表现就是 appLaunch 超时而不是明确报错）。

次要怀疑：IDE 窗口里可能有**编译错误提示或需要手工点「编译」**，而 CLI 的 `open/auto` 不会替用户点。

## 4. 需要谁做什么

**用户**（约 30 秒）：

1. 看开发者工具那个项目窗口的**模拟器区域**：是白屏、还是显示了「编译错误/请输入 AppID」之类的提示？把那行文字告诉我。
2. 看 **详情 → 项目配置 → AppID**：是不是 `wx89f2e44c834bb7c9`？如果不是（或是「测试号」），点「重新选择」改成项目自己的 appid，或直接改用**测试号**再点编译。
3. 若模拟器已出画面：直接在搜索框输入「小米」，看商品标题里的「小米」**是否右倾斜体**、有没有字面 `<em>` 或 `<span style=...>`。截一张图即可定案 —— **这一步人工做比脚本更快**。

**Agent 侧**（用户放行后我立刻接上）：`.qoder-tmp/mp-verify/run.cjs` 已写好，连上 9420 就能自动跑「列表页高亮 + 搜索页猜你想搜 + 两张模拟器截图」，脚本会输出 `goods-item 数量`、标题 `text()`（断言不含字面标签）、`.hotword-item 数量`。

## 5. 备选方案（若小程序端始终起不来）

`docs/decisions.md` **D29** 的推翻条件本来就允许降级：把斜体表达从「内联 `font-style:italic`」换成**颜色 + 字重**（`color` 与 `font-weight` 在小程序 rich-text 里的支持度比 `font-style` 更常见），或改用 `nodes` 数组形式（`[{type:'element',name:'span',attrs:{style:...},children:[...]}]`）。但**这两条都必须先有运行时事实才可选**，否则就是在没证据的情况下改代码。

---

## ✅ 已解决（2026-09-20 21:4x）

**提交**：`mall-app-web 7c8ab92`（appid + 高亮样式）；本仓文档/图一条提交。

**三个叠加的根因**（缺一个都跑不起来，这也是为什么前面按单一假设逐个试都没通）：

1. **appid 不匹配**（本文 §3 的怀疑成立）。`src/manifest.json` 写的是 `wx89f2e44c834bb7c9`，开发者工具实际用 `wx2fac19d9633053ff` → 模拟器根本不启动，只反复报 `routeTo appLaunch timeout`。改成实际使用的 appid 后 `getApp()` 才为真。
2. **IDE 编译缓存不跟磁盘失效**。改完产物后 `cli close/open/auto` 甚至整个 IDE 退出重启，运行时读到的仍是旧常量。定位靠 grep IDE 数据目录：`WeappCache/WeappCompileCache/<hash>/` 里命中旧值 `your-domain` → **删掉那个 hash 目录**才真正重编。
3. **`uni build -p mp-weixin` 默认 production 模式**，把 `.env.production` 的占位域名烘进产物 → 页面所有请求打到不存在的域（还返回 200 + 非 JSON，前端表现为 `code=undefined` → 「加载商品列表失败」）。改用 `npx uni build -p mp-weixin --mode development` 后请求才落到 `localhost:8201`。

**跑通后的判据**（`miniprogram-automator` 连 `ws://localhost:9420`）：列表页 `.goods-item` = **6**、搜索页 `.hotword-item` = **5**（`小米/手机/小米手机/小米平板/华为手机`）、无历史词时空态区块不存在；在页面里 hook `wx.request` 后三条请求均为 `status=200 code=200`。

## 新发现（比「跑通」更有价值的一条）

**小程序 `<rich-text>` 不把 `font-style:italic` 应用到中文字形**。用 `color:#f63c41` 做对照实测：模拟器里「小米」渲染成**红色但仍是正体**，而 H5 同一份代码同一份数据是**既红又斜**。即内联 style 生效，但斜体这条路在小程序端是死的。

**后果**：D29 原本「改用内联 `font-style:italic` 就跨端一致」的结论**只完成了一半** —— 若不加颜色，小程序端看起来和高亮没做完全一样，且不报任何错。故可辨性改由**颜色**承担，斜体降为 H5 加成；`docs/decisions.md` **D29**、`docs/frontend/app.md` §4.1/§5.1、`docs/api/search.md` 的 `highlightName` 行都已按此改写。

**仍未验**：App 端（Android/iOS）与真机。
