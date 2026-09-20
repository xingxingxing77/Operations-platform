# 2026-09-20 · 队列 Q2：H5 登录凭据明文残留 + 一处文档撞号缺陷

时间口径：改动时间用文件 mtime 佐证；浏览器交互断言没有逐条日志，只给区间并标「约」。

---

## 1. 前端把账号与明文密码长期驻留在本地存储

**分类：已修并实测。**

### 现象
队列 Q2 记着 `mall-app-web` 登录时把 `username`/`password` 明文写进 storage、登出只清 `token`。开工前先取实况 —— 内置浏览器停在 `http://localhost:5174/#/pages/public/login`，页内执行 `uni.getStorageInfoSync()`：

```
keys = ["__DC_STAT_UUID","member","password","username"]
uni.getStorageSync('username') → "test"
uni.getStorageSync('password') → 明文，长度 6，前缀 "12"
```

即**残留是真实存在的**，是旧构建在这台浏览器上留下的，不是假想的场景。

### 排查过程（含实际命令与证据）
1. 定位引用面（全仓）：
   ```bash
   cd /e/java-agent/mall-app-web
   grep -rnE "(setStorageSync|getStorageSync|removeStorageSync)\(\s*['\"](username|password)['\"]" src/
   ```
   命中 4 处，**恰好就是队列点名的 4 处**：`src/stores/member.ts:30,31`（写）、`src/pages/public/login.vue:44,46`（回读自动填充）。
   ⚠️ 队列里写的行号是 `login.vue:46,48`，**实际是 44 与 46** —— 队列的笔误，按内容定位没受影响，照实记在这里。
2. 另 grep `memberLogout` 调用方，发现 `src/utils/http.ts:106` 在鉴权失败时也会调它 → 自动登出路径同样需要清理，一处改完两条路径都覆盖。
3. `src/types/member.d.ts:32,40` 里的 `password` 是登录请求 DTO 的字段，与存储无关，**不动**。

### 根因
`memberLogin()` 把入参原样持久化，唯一目的是给登录页做「下次帮你填好」的自动填充；而 `Authorization` 头只需要 token —— 也就是**存密码换不到任何功能收益**，只换来「任何能读 localStorage 的途径都拿到一个可复用口令」。（同源 XSS、浏览器扩展、共用/丢失的设备。）

### 解决方案
三处，全在 `mall-app-web`（独立 git 仓）：

| 文件:行 | 改动 |
|---|---|
| `src/stores/member.ts:29-32` | 只写 `token`；两次 `setStorageSync` 换成 `removeStorageSync('username'|'password')` |
| `src/stores/member.ts:43-46` | `memberLogout()` 补清这两个 key |
| `src/pages/public/login.vue:44-46` | `ref(uni.getStorageSync(...) || '')` → `ref('')` |

登录路径也清一次，不是多余：只在登出清，则**已经**存了明文的老客户端要等一次登出才干净，而用户可能永远不点登出。

### 解决后效果（实测）
1. 复跑步骤 1 的 grep → set/get 侧 **0 命中**，只剩 4 处 `removeStorageSync`。
2. `cd /e/java-agent/mall-app-web && npm run build:h5` → `DONE Build complete.`，`EXIT=0`（产物 `dist/build/h5/index.html` mtime `15:07:30`；构建前 `NODE_OPTIONS=--max-old-space-size=3072`，当时可用内存 3402MB，没有 OOM）。**没用 `npm run tsc`** —— 该仓 vue-tsc 与 typescript 版本不匹配，本来就跑不了。
3. 起 dev server（`npm run dev:h5`，`ready in 1264ms`，端口 5174），约 15:08~15:20 在页面内断言：
   - **不再自动填充**：storage 里仍有 `username`/`password` 时，穿透 shadow DOM 枚举 `INPUT` → `{inputCount:2, inputs:[{type:"text",value:""},{type:"password",value:""}]}`。第一次用 `document.querySelectorAll('uni-input input, input')` 查到 0 个 input，是**选择器没穿 shadow root**，不是页面没渲染（`take_snapshot` 显示两个 textbox 正常存在）。
   - **登录真实成功**：`test/123456` 经网关 `:8201` → portal `:8085`，路由跳回 `#/`，`token` = `Bearer eyJ...`（198 字符），且 `keys = ["__DC_STAT_UUID","member","token"]` → 两个明文凭据 key 已被登录路径清掉。
   - **登出全清**：「我的-设置」→ 退出登录 → 确认弹窗点确定 → `keys = ["__DC_STAT_UUID","member"]`，`token`/`username`/`password` 均不存在。

### 未验的边界
`token` 本身仍在 `localStorage`，同源 XSS 依然能窃取会话。迁 HttpOnly Cookie 需后端配合（Sa-Token 现在按 `Authorization` 头读），本期不做，已写进 `docs/security-review.md` 残余风险段。

---

## 2. `docs/decisions.md` D22/D23 撞号 + D17/D18 空洞（顺带查出并修掉）

**分类：已修并实测（实测＝可复核的文件状态，非运行态）。**

### 现象
本轮要往 `docs/decisions.md` 追加一条 ADR，取编号时发现：

```bash
grep -nE "^## D[0-9]+" docs/decisions.md | sed -n '16,25p'
# ... D16 → D22(Sentinel 规则不接 Nacos) → D23(429 不包装) → D19 → D20 → D21 → D22(Nacos 按范围授权) → D23(rerank)
grep -oE "^## D[0-9]+" docs/decisions.md | sort | uniq -d
# ## D22
# ## D23
```

即 **D22、D23 各有两条**，而 **D17、D18 根本不存在**。更糟的是有一处引用是悬空的：D22（Nacos 按范围授权）正文写着「最后一组用于收口 **D17** 的『规则不持久』」，但当时文件里没有 D17 —— 它被改号成 D22 了。

### 根因
Q1 手工会话的收尾自述（队列 Q1「已做到」第 ④ 条）写着：「初稿编号写的是 D17/D18，已改到 D22/D23 —— D17–D21 被『拍板结论』表预定给 B1–B6 落点，撞号会指错条目」。**这个前提是错的**：队列「拍板结论」表的实际落点是 B2→D19、B3→D20、B4→D21、B5→D22、B6→**D23**，B1 不占编号 → D17/D18 是空的，而 D22/D23 正是 B5/B6 的落点。改号方向反了，于是为了「避免撞号」而制造了撞号。

### 解决方案
把 Sentinel 那两条改回 **D17（规则不接 Nacos 持久源）/ D18（429 不包装）** —— 它们在文件里正好夹在 D16 与 D19 之间，改号后 D1–D24 **连续、无重复、无需搬动位置**，且让「收口 D17」那句既有引用重新指对。B5/B6 的 D22/D23 保持不动（那是用户拍板表指定的落点）。同步改掉的下游引用：

- `docs/api/seckill.md:95` `D23` → `D18`；`:117` `D22` → `D17`
- `docs/backend/observability.md:45` `D23` → `D18`；`:46` `D22` → `D17`；`:72` 同一行
- 本文件「已知未做」表 429 那行 `D23` → `D18`
- `docs/README.md` 地图：决策条数 `18 条` → `24 条`（实况）

### 顺带查出的第二处过期陈述
`docs/decisions.md:79`（旧 D22）与 `docs/backend/observability.md:46,72` 都写着「用户授权范围只有 **6 组**新增键，`spring.cloud.sentinel.*` **不在其中** → 要发得先取得授权」。但同文件 D22（B5）正文和队列铁律 5 都写明是 **7 组、第 7 组就是 `spring.cloud.sentinel.*`**。→ 已按实况订正为「**已授权、未排期**」（`spring.cloud.sentinel.*` 那条发布动作本身已可直接执行，仍须走四条硬条件）。这是**审查时会被当成授权边界误判**的一类错误，所以按第 0 步「以代码/实况为准」处理了。

---

## 3. 不是代码问题（环境/工具造成的假异常）

1. **内置浏览器可信点击被挡**：`mcp__browser-use__click` 报 `NATIVE_BROWSER_VIEWPORT_UNAVAILABLE ... visibilityState=hidden` —— 面板没显示时不接受指针操作。绕过：`evaluate_script` 派发 `btn.click()` / `uni-modal__btn_primary.click()`，仍走应用自身的 `@click` handler 与真实网络链路，所以断言有效；但严格说这不是「可信用户手势」。**页面本身没问题。**
2. **`querySelectorAll('uni-input input, input')` 返回空**：uni-app H5 的 input 在 shadow root 里，常规选择器穿不进去 → 递归 `el.shadowRoot` 枚举后才拿到 2 个 input。工具用法问题，非渲染问题。
3. **15:01 的锁看起来像"上一轮卡住"**：开工第一动作 `cat plan/.automation.lock` 读到 `14:36 手工会话接手 Q1`（未超 90 分钟，铁律 3 要求退出）；但 `git log` 显示 Q1 已在 **15:01:33** 提交（`71981d3`），15:04 再查锁文件已消失 —— 手工会话恰在我取证期间跑完收尾并释锁。按铁律 15「与手工会话共存」，它是**先写队列、再提交、最后删锁**的顺序，队列里 Q1 已勾选且 `cursor: Q2`，故判定本轮已结束、可接管，未与它争抢。
4. **作业 prompt 被重复投递到同一会话**（3 次逐字相同）：因为 prompt 第 0 步要求「每次都是全新会话、必须重建上下文」，所以每次投递都像在从头开始。实际未重做已完成的改动，后续投递是接着往下验的。这条记在这里，是给驱动器的观察（详见队列变更日志）。

---

## 4. 本轮自己引入的问题（照实记）

**误删 §12 「阶段四」段落标题与首句。** 在 `plan/implementation-plan-stages-1-6-v2.md` 插入 Q2 段落时，我把 `old_string` 取成了「`**阶段四 可观测性 —— 已完成并实测（2026-09-20）** Tracing 部分提交 \`10c3463\`」整行，而 `new_string` 结尾没把它带上 —— 结果该行被替换掉，正文以「（gateway + portal 各加 `micrometer-tracing-bridge-brave`...」裸开头，提交号 `10c3463` 一度丢失。**Edit 工具的回显里立刻发现了**，随后单独一次编辑补回原文（现文件里该段已完整）。教训：插入型编辑的 `old_string` 应尽量只取锚点行、并在 `new_string` 里原样重复锚点。这条与代码无关，属我自己造成的文档损坏，已确认修好。

**同一类失误本轮犯了两次。** 第二次是在第 4 节末尾追加内容时，`old_string` 取成了 `---\n\n## 相关提交`，`new_string` 结尾只写了 `---\n` → 「## 相关提交」这个标题被吃掉，下面的清单变成裸列表。同样在 Edit 回显里发现，`tail` 复核确认后补回。→ 记这条是为了防第三次：**追加式编辑一律用「文件末尾的唯一内容」做锚点，不要用「分隔线 + 下一个标题」这种要被保留的结构**。

---

## 相关提交
- `mall-app-web`（master）`cb54ae9`：`fix(login): 不再把账号与明文密码写进本地存储`
- `mall-dev`（dev）：本轮文档/日志提交，见 `git log -1`
- 上一轮相关：`71981d3`（Q1 Sentinel，手工会话，15:01:33）
