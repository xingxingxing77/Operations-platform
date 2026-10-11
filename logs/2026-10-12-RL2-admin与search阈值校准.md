# RL2 — admin / search 限流阈值校准（`/admin/login`、`/esProduct/search`）

> 用户令（2026-10-12 00:0x）「领 RL2」。按 `plan/08` 卡·RL2 执行。
> 起：2026-10-12T00:05（落锁）｜收：2026-10-12T00:3x。

## 现象

`mall-admin` 的 `/admin/login`（count=**20**）与 `mall-search` 的 `/esProduct/search`（count=**300**）是批310 接入时拍的**未校准占位值** —— 本轮唯一「没实测就配上」的规则。

## 排查过程

1. **先核副作用（决定要不要走 D92）**：读 `UmsAdminServiceImpl.login` ⇒ `BCrypt.checkpw` 失败即 `Asserts.fail("密码不正确！")`，而 `insertLoginLog(admin)` 在**其后**（`:117` vs `:98`）、且**无失败计数/锁号逻辑** ⇒ **错口令登录零副作用（不写库）** ⇒ RL2 **不需要 D92 备份**。
2. 起 `cm-nacos`/`cm-redis`/`cm-rabbitmq`/`cm-es` + admin/search 两枚 JVM；把两枚 dataId 的 `count` 摘到 `1000000`（否则测的是限流器）。
3. **🔴 自伤一次**：首轮 login 扫描用**不存在的账号** `bob` ⇒ 停在「找不到该用户」，**BCrypt 根本没跑** ⇒ 量出 1330 rps 的**假快路径**。换 `admin` + 错口令后掉到 145 rps（**差 9 倍**）。
4. **🔴 又一条现证**：`transport.port` 被**抢占后自动 +1** —— 配置写 `admin=8720 / search=8721`，但 8720 被另一个 java 进程先占 ⇒ admin 实绑 **8721**、search 实绑 **8722**（`netstat -ano` 现证）。我一开始从 8721 读到 admin 的规则、误以为 search 没生效。

## 交付物

| 文件 | 改动 |
|---|---|
| `config/search/mall-search-flow-rules.json` | `/esProduct/search` 300 → **420** |
| Nacos dataId `mall-search-flow-rules.json` | 发布 420 |
| Nacos dataId `mall-admin-flow-rules.json` | 恢复 20（压测时摘过；**结论是保留**，见下） |
| `docs/backend/observability.md` §3.7 | 换掉「阈值未校准」段：+实测表 +「错口令才跑 BCrypt」+「端口自动+1」两条 |

## 一手读数（2026-10-12 00:1x~00:3x，本机 dev；⚠️ 另一会话的 Testcontainers 在同机跑 ⇒ 读数是**下界**）

**`/esProduct/search`（GET，经 ES）**：

| 并发 | 1 | 2 | 4 | 8 | **16** | 32 | 64 |
|---|---|---|---|---|---|---|---|
| rps | 69 | 178 | 374 | 566 | **597（峰）** | 522 | 478 |
| p50 (ms) | 13.2 | 10.3 | 9.3 | 11.8 | 18.8 | 24.2 | 85.0 |

⇒ 取 **597 × 70% = 420**。

**`/admin/login`（POST，真实账号 + 错口令 ⇒ 跑 BCrypt）**：

| 并发 | 1 | 2 | 4 | 8 | 16 | 32 | 64 |
|---|---|---|---|---|---|---|---|
| rps | 12.7 | 28.8 | 44.0 | 79.9 | 125.9 | 136.9 | **144.6（平台）** |
| p50 (ms) | 73.3 | 67.5 | 90.3 | 99.0 | 122.0 | 213.8 | 416.9 |

⇒ 容量 ≈ **145 rps**，是现值 20 的 **7 倍**。
**🔴 判定：`/admin/login` 保留 20** —— 它不是容量值，而是**防爆破取向**的保守值（卡上写的"不依赖容量、语义上就低"经实测**成立**）；把全局口抬到 100 只会让全局暴力破解快 5 倍，而真正的按来源限流是 **RL3** 的事。
⇒ **卡的前提被实测部分更正**：卡说「20 是未校准占位」——"未校准"属实，但"该按容量重定"**不成立**。

**复验**（从**实际端口**读、非固定端口）：8721（admin）= `/admin/login` 20 ✓、8722（search）= `/esProduct/search` **420** ✓；两端口轻流量均 200。

## 三分法

- ✅ **已实测**：两处容量、错口令零副作用（`Asserts.fail` 早于 `insertLoginLog`）、端口自动+1、新值已发布并从**实际端口**读回。
- 🟡 **未做**：RL2 只动限流阈值；`/admin/login` 的**按来源**限流归 RL3（未做）。
- ⚪ **非代码问题**：① 8720 被另一个 java 进程占用 ⇒ 我的两个服务端口整体+1（**环境**，不是配置错）；② 另一会话的 Testcontainers 同机跑 ⇒ 读数偏低。
- 🟠 **自伤一处，照实记**：首轮 login 用**不存在的账号**测，BCrypt 没跑，量出 1330 rps 的假快路径；**换真实账号后差 9 倍**。⇒ 口径：**测一条链路要先用阳性/阴性输入确认"真工作量被执行了"**（这里"找得到用户"才是 BCrypt 的前提）。

## 环境

- 起：`cm-nacos`/`cm-redis`/`cm-rabbitmq`/`cm-es` + admin JVM + search JVM。
- ⛔ 未动另一个会话的 Testcontainers（`sharp_robinson`/`silly_chandrasekhar`/`cool_allen`/`ryuk`）。
- 收口：两个 JVM 与自起容器停净；`cm-mysql` 是用户的，未动。
