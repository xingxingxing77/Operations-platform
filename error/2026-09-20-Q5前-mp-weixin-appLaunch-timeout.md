# 小程序运行时验证被 `appLaunch timeout` 挡住

- **记录时间**：2026-09-20 20:5x（`date` 实测 20:51 后那批日志）
- **出现阶段**：阶段五/六之间 —— Q4（C 端搜索接 ES）交付后的**跨端补验**，即「小程序/APP 端 `<rich-text>` 是否真把关键词渲染成斜体」这一条未验边界
- **状态**：⬜ 未解决，卡在需要用户在 IDE 图形界面里确认一件事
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
