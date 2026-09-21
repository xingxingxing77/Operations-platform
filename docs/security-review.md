# 安全与资损面台账

> 这份是**逐条带证据的现状台账**，不是理想态清单。每条只允许三种判定：
> **已防（本轮实测）** / **已防（本轮未复验，指向既有证据）** / **未防**。
> 判据一律指到 `文件:行号` 或可复跑的命令，写不出证据的标 `⚠️ 未验`。

---

## 1. 前端明文凭据驻留本地存储 —— 已防（本轮实测，2026-09-20 15:0x~15:2x）

**面**：H5 C 端曾把账号与**明文密码**写进 `localStorage`，并在登录页回读自动填充。任何能读该存储的途径（同源 XSS、浏览器扩展、共用/丢失的设备）拿到的都是**可复用的口令**，而不是一个会过期的 token。

**改前实测**（`http://localhost:5174/#/pages/public/login`，浏览器内执行 `uni.getStorageInfoSync()`）：

```
keys = ["__DC_STAT_UUID","member","password","username"]
username = "test"   password 为明文、长度 6、前缀 "12"
```

即残留是**真实存在的**（旧构建写入），不是假设。

**改的三处**（仓 `E:\java-agent\mall-app-web`，独立 git 仓）：

| 位置 | 改动 |
|------|------|
| `src/stores/member.ts:29-32` | 只写 `token`；删除 `setStorageSync('username'|'password')`，改为 `removeStorageSync` 两个历史 key（让已中招设备下次**登录**即清掉，不必等登出） |
| `src/stores/member.ts:43-46` | `memberLogout()` 在 `token` 之外补清 `username` / `password` |
| `src/pages/public/login.vue:44-46` | 两个 ref 初值由 `uni.getStorageSync(...)` 改为空串 → 不再回读 |

全仓复核：`grep -rnE "(setStorageSync|getStorageSync)\(\s*['\"](username|password)['\"]" src/` → **0 命中**（仅剩 `removeStorageSync` 四处）。

**验收证据**：

1. `npm run build:h5` → `DONE Build complete.`，exit 0（**不用 `npm run tsc`**，该仓 vue-tsc 与 typescript 版本不匹配跑不了）。
2. 输入框不再自动填充：storage 里有 `username`/`password` 时，页面两个 `<input>` 的 `value` 仍为空串（穿透 shadow DOM 枚举：`{inputCount:2, inputs:[{type:"text",value:""},{type:"password",value:""}]}`）。
3. 真实登录链路（`test/123456` 经网关 `:8201` → portal `:8085`）成功：路由跳回 `#/`，`token` = `Bearer eyJ...`（198 字符），**`username`/`password` 两个 key 已消失** → `keys = ["__DC_STAT_UUID","member","token"]`。
4. 真实登出（「我的-设置」→ 退出登录 → 确认弹窗）后：`keys = ["__DC_STAT_UUID","member"]`，`token`/`username`/`password` 全部不存在。

**残余风险（未防）**：`token` 本身仍存 `localStorage`，同源 XSS 依然能窃取会话。本期口径是「只存会过期的凭证，不存可复用口令」——把 token 迁到 HttpOnly Cookie 需要后端配合（Sa-Token 目前按 `Authorization` 头读），**未做**，见 `docs/backend/auth-satoken.md`（⬜ 待补，队列 Q7）。

**顺带**：`src/utils/http.ts:106` 在鉴权失败时也会调 `memberLogout()` → 自动登出路径同样享受本次清理，无需另改。

---

## 2. 其余面（指向既有证据，**本轮未复验**，队列 Q8 负责逐条复做判定）

| 面 | 判定 | 证据位置 |
|----|------|----------|
| 幂等命中返回他人订单（换号串单） | 已防：命中必须比对 `record.memberId == 当前 memberId` | `docs/decisions.md` D4 |
| 退货金额/商品由客户端决定 | 已防：金额与商品服务端封顶 + `getItem` 判空 | `docs/decisions.md`（阶段三加固 6 项）、`docs/api/payment-refund.md`（⬜ 待补） |
| 退款触发权在会员侧 | **未防**（现挂 C 端 `POST /mall-portal/returnApply/{id}/refund`，`OmsPortalOrderReturnApplyController.java:46-48`），靠归属+状态+`alipay.refund.enabled` 三重限制兜 | D20、队列 Q9 |
| 免登录验证码接口可被无限刷 | **未防**（`UmsMemberCacheServiceImpl.setAuthCode():50-53` 无频次限制、无图形验证，且 `/sso/getAuthCode`、`/sso/updatePassword` 免登录） | D21、队列 Q10 |
| CORS `allowedOriginPattern("*") + allowCredentials(true)` | **未防**（开发期容忍，上线前必须换显式白名单）；Nacos 侧是否另有 `globalcors` 尚未核实 | `GlobalCorsConfig.java:21-25`，D 表「已知未做」段 |
| Sentinel 命令端口 8719 无鉴权 | **未防**（宿主 `LISTENING`，规则下发/指标查询可直接调；容器化前必须限可达范围） | `docs/backend/observability.md` §3.1 第 4 条 |
| 未登录**直连** `:8085/seckill/grab` 返回 HTTP 500 | **未修**（既有缺陷：`mall-common/.../GlobalExceptionHandler.java:15` 确有 `@ControllerAdvice`，但只兜 `ApiException`/两类校验异常，**不含 `NotLoginException`**；走网关时被 `SaReactorFilter` 先拦成 `code:401`，只在绕过网关时暴露） | `docs/decisions.md` 「已知未做」表末行（含 2026-09-21 对「全仓无 Advice」这一旧错表述的更正取证） |
