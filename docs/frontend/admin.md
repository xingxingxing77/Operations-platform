# 管理端前端 `mall-admin-web`（命令、鉴权头、菜单驱动路由的真实机制、两仓相反的风格）

> 仓库在 **`E:\java-agent\mall-admin-web`**（与本仓 `mall-dev` 平级的独立 git 仓库 ⇒ **改动要 `cd` 进去单独提交，不要混进本仓的 commit**）。
> 本文的每条命令读数出自 **2026-09-22 10:0x 真跑**（原文日志 `.qoder-tmp/admin-typecheck.log`、`admin-build.log`，本仓 gitignore）；结构事实带 `文件:行号`。

## 1. 仓库与命令（实测过）

| 项 | 实测值 |
|---|---|
| `package.json` 版本 | `mall-admin-web@3.0.0`，`"type": "module"` |
| Node 约束 | `engines.node = ^20.19.0 \|\| >=22.12.0` |
| `npm run type-check`（`vue-tsc --build`） | ✅ **exit 0**（10:0x，日志末行 `type-check exit=0`）—— 🔴 与 C 端相反：**`mall-app-web` 的 `vue-tsc` 是坏的**（历史用 `build:h5` 绕），本仓 type-check 可用，别把两边口径混用 |
| `npm run build`（`run-p type-check "build-only {@}"`） | ✅ **exit 0，`✓ built in 16.76s`**，产物 `dist/assets/*.js`（最大 chunk `index-CPM4i1Lv.js` **532.51 kB / gzip 180.95 kB**）；vite 自己给了 500 kB 警告（两条建议：动态 `import()` 或 `manualChunks`）——**现状，不是回归** |
| `npm run lint` | ⚠️ **本轮没跑**：脚本是 `eslint . --fix --cache`，`--fix` 会**改工作树文件**。要跑得先确认工作树干净并接受被改 |
| `npm run dev` / `preview` | ⚠️ 本轮没起 dev server ⇒ 页面级 DOM 验证不在本文口径内（阶段七 §12 的 `T-34`/`T-36` 两条子句仍待办） |
| 副作用 | 跑 build 会在**前端仓**生成/刷新 `dist/`。✅ 收口后补测：该仓 `git status --short` **空输出**、`git log -1` 仍是它自己的 `2c47324`（我零 commit 零编辑），且 `dist` 就在它自己的 `.gitignore:12`（下一行 `dist-ssr`）⇒ 产物本被忽略，**零污染，无需清理** |

## 2. 接口基址与鉴权头

- **基址来自 env**：`src/utils/http.ts:8` `baseURL: import.meta.env.VITE_BASE_SERVER_URL`；值见 `.env:2` 与 `.env.development:2` = **`http://localhost:8201/mall-admin`**，文件里的注释就是理由：「统一走网关（8080 直连会绕过鉴权）」。`.env.production:2` 是占位域名 `https://admin-api.your-domain.com` ⇒ **上线前必须换**，别当配置真值读。
- **token 的拼法**：登录响应 `res.data.tokenHead + res.data.token` 直接拼成一个字符串存起来（`src/stores/user.ts:22`），请求时 **原样塞进 `Authorization` 头**（`src/utils/http.ts:19`）。⇒ 与 C 端不同：这里**没有**在前端再补 `"Bearer "` 前缀的空间，前缀已经烤在存下来的串里。后端侧口径见 `docs/backend/auth-satoken.md` §2（`token-name: Authorization` + `token-prefix: Bearer`）。
- **上传**：`.env:4` `VITE_USE_OSS = false`（默认走 MinIO），`.env:6` 的 bucket 是**占位值**，`.env:8` `VITE_MINIO_UPLOAD_URL = /minio/upload`。🔴 **旧稿那句「MinIO 上传端点在后台白名单里、走不到权限层」已过期**：`T-36` 已把 `/mall-admin/minio/upload` 从网关白名单摘掉，实测 `mall-gateway/src/main/resources/application.yml:90-95` 只剩注释、且匿名经网关上传回 `HTTP 200 + code:401`（取证 `logs/2026-09-21-统一步验-环境与B4.md:75-79`、`docs/security-review.md` 的 `T-36` 段）⇒ **上传控件必须带后台态**，不带就是 401。另：MinIO 分支返回的是**指向本机的绝对 URL**（`http://localhost:9000/...`，`docs/operations/runbook.md` §8，2026-09-23 批8 端到端实测），换台机器看图会裂，属回显 host 不是权限问题。

## 3. 🔴 菜单驱动路由的真实机制（`ums_menu` 是唯一开关）

后台**能进哪些页面**不是由前端路由表决定，而是由数据库 `ums_menu` 经角色关系表发下来，前端按名字**匹配**：

| 环节 | 落点 | 行为 |
|---|---|---|
| 登录返回 | `mall-admin/.../controller/UmsAdminController.java:81` | `data.put("menus", roleService.getMenuList(umsAdmin.getId()))` |
| 服务端取菜单 | `mall-admin/.../service/impl/UmsRoleServiceImpl.java:72-73` → `.../dao/UmsRoleDao.java:16` | 按 `adminId` 走角色关联查 `UmsMenu` 列表（另有 `:20` 按 `roleId` 的变体） |
| 前端生成路由 | `src/stores/permission.ts:73-81` | `generateRoutes({menus, username})` 遍历**静态路由表**，`hasPermission(menus, route)` 为真才收 |
| 匹配规则 | 同文件 `:8-12, 41-42` | `getMenu(route.name)` = `menus.find(menu => name === menu.name)` —— **比的是 `route.name` 与 `ums_menu.name` 两个字符串** |
| 挂载 | `src/router/guard.ts:20-27` | 首次导航且 `addRouters.length === 0` 时逐个 `router.addRoute(route)` |
| 路由模式 | `src/router/index.ts:359-360`（`createWebHashHistory`，`:357-358` 有两条模式的注释） | **hash 模式**：地址形如 `http://domain/#/home`；换 history 模式要服务器配 fallback |

由此得到三条会反复咬人的结论：
1. **新增页面必须同时改两处**：在前端静态路由表加 `name`，并在 `ums_menu` 插一条 `name` 完全相同的记录（且挂到该角色）。只改前端 ⇒ 菜单里看不见；只改 `ums_menu` ⇒ 点进去 404。
2. 名字匹配是**大小写敏感的字符串相等**（`menu.name === route.name`），没有别名机制。
3. 权限层的第二重在后端：网关按 Redis 里登记的路径规则判（`docs/backend/auth-satoken.md` §1 第 7 步），**前端隐藏菜单不等于接口受保护**；`ums_resource` 只登记了 31 条而后台有 165 条方法级路径（同文件 §1 的注释），未登记路径的收紧靠 `mall.auth.deny-admin-path-without-rule`（默认 false，属已移交的 `T-13` 口径，本文不动它）。

## 4. 与 C 端 `mall-app-web` 相反的代码风格约束

| 维度 | `mall-admin-web`（本仓） | `mall-app-web`（C 端） |
|---|---|---|
| 自动导入 | ✅ 有：根目录存在 `auto-imports.d.ts` 与 `components.d.ts`，`vite.config.ts` 装 `unplugin-auto-import` + `unplugin-vue-components`（`ElementPlusResolver`）⇒ `ref`/`computed`/`ElMessage` **不写 import 也能用** | ❌ 无（`grep -rn "unplugin-auto-import\|AutoImport" package.json vite.config.ts` 零命中）⇒ 必须显式 import，照抄 admin 的写法会编译失败 |
| 组件写法 | ✅ 全组合式：`src/views` 下 `<script setup>` **44 个文件**、`defineComponent` **0 个** | 组合式 + uni-app 页面生命周期（`onLoad` 等），且路由/请求层是 uni 的 API |
| 类型检查 | `npm run type-check` 可用（本轮 exit 0） | `vue-tsc` **坏**，历史上用 `npm run build:h5` 兜 |
| 路由 | `createWebHashHistory`，静态表 + 动态 `addRoute` | `pages.json` 驱动，无 history 模式 |
| 接口层 | 单一 `src/utils/http.ts`（baseURL 带 **`/mall-admin`** 服务段，见 §2） | `src/utils/http.ts` 的 baseURL **带服务段**，且两套分页基共用一个壳（见 [app.md](app.md)） |
| 分页参数 | `pageNum`/`pageSize` 直传（本仓各 api 文件在 `src/apis/`，22 个模块） | C 端 `pageNum` 在 ES 侧是 **0 基**、portal 是 1 基（`docs/api/search.md` §7.3 与 D28） |

⇒ **跨仓复制代码前先确认这两列**，最典型的翻车是「把 admin 的免 import 写法搬进 C 端」。

## 5. ⚠️ 未验清单（别把本文当已验证）

| 项 | 状态 |
|---|---|
| 页面级 DOM/交互（含登录、菜单渲染、`T-36` 上传控件） | 🟡 **部分已验（批57/批58 无头 Chrome + 原生 CDP）：后台登录真点、评价管理面板逐行像素档到手**（表头 12 列含新增「评价图片」、key 行 `naturalWidth=8/1`、坏图行 `imgN=0` 且单元格显「加载失败」、空 pics 显「无图」、`?productId=1` 回 0 行做阴性对照）。菜单渲染与其余页面仍起 dev server（5173）也没开浏览器 |
| `npm run lint` | ⚠️ 未跑（`--fix` 会改工作树） |
| 菜单权限的**负向**用例（去掉某角色的一条 `ums_menu` 后该页面是否真进不去） | ⚠️ 未实测，只做了读码推断（§3 的匹配规则） |

## 6. 商品页「删除规格」= 点名调端点（批22，2026-09-24）

`ProductAttrDetail.vue` 的 `handleRemoveProductSku` 不再是纯本地 `splice`：

- 行已有 `id`（已入库）⇒ `await productDeleteSkuAPI(pid, skuId)`（`apis/product.ts` 新增，打 `DELETE /sku/delete/{pid}/{skuId}`），**成功之后**才 `splice`；被后端拒（在途锁定 / 账面异常）时列表保持原样，提示由 `utils/http.ts` 的响应拦截器统一弹（后端给的是「为什么没删」那句话）。
- 行没有 `id`（本次新增、还没保存过的规格）或商品本身没有 `id`（新建商品页）⇒ 没有远端行可删，直接本地摘掉。
- 为什么必须改：后端自批15 起把「提交里少一行 SKU」判成「这一行不碰」，旧写法会表现成「提示保存成功、规格还在」。契约与守卫见 [api/product-admin.md](../api/product-admin.md)。
- 读数：`npm run type-check`（`vue-tsc --build`）退出 0、无 error 输出；⚠️ 未起 `:5173` 真点（本仓无 proxy，真点要打网关 8201 才有后端）。
| `dist/` 是否被前端仓 gitignore | ✅ **收口后补测：该仓 `git status` 空输出、`dist` 就在它自己的 `.gitignore:12`** ⇒ 产物本被忽略，无需清理，我也没在那个仓 commit 或改文件 |
| 生产 env 的真实域名 | ⚠️ `.env.production:2` 是占位符，不是配置 |

## 批53-3/批57/批58 同步：评价管理面板的「评价图片」列

- **库里是什么**：`pms_comment.pics` 是**逗号连接的对象 key**（后端 `OmsPortalCommentServiceImpl.java:59-63`：先 `MemberMediaKeys.assertOwnedKeys`，只收本账号从 `/member/file/upload` 传出来的 key，再 `String.join`）；旧种子行是全 URL ⇒ **两形态并存**。
- **读侧口径**：`src/utils/media.ts`（`mediaUrl/splitMedia/mediaBaseConfigured`，env 键与 PC 仓同名同义：`VITE_MEDIA_BASE`、`VITE_MEDIA_LEGACY_PREFIX`）。🔴 缺 base 或仍是 `CHANGE_ME` ⇒ 判「未配置」并**给可见提示**，不许静默出空图；上传口 `VITE_MINIO_UPLOAD_URL` 本轮**没动**。
- **面板行为**（`views/pms/comment/index.vue:106-114/159-183`）：第 4 列缩略图 44×44 + Element Plus 自带预览，三档互斥 = 有图 / 未配置媒体基址 / 无图；取不到对象时渲染「**加载失败**」（批57 现证 ⇒ 后端仓 `T-52` 因此把范围缩到只剩 H5 一处，批58 已结）。
- **一条测量纪律**：该页在 `onMounted` 读 `route.query.productId`（`:15`），**换查询参数必须整页重挂**；不重挂会连着几次拿到同一行数据，看起来像"筛选坏了"，实际是探针自己的错（批57 现证，已写进队列 `next_run_hint`）。
- **读数与门禁**：`node --test` 45→48、`vitest` 41→52、type-check 0、build ✓、audit pass（`cssBytes` 为工作区口径，含另一会话未提交的那 24 行 ⇒ 报数必须带口径）；提交 `9cc6987`。取证 `logs/2026-09-28-批57-*.md` §4。
