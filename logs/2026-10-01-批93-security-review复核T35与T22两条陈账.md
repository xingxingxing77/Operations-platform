# 批93 · `security-review` 复核：**T-35** 与 **T-22** 两条陈账

> 开工 `2026-10-01 22:0x`。T-35 是源码级复核；T-22 **只起 portal 一枚 JVM** 做了真复现，跑完即停。
> 🔴 **零代码改动**。

## 1. 现象

批88（那条「直连 portal 未登录回 500」）与批89（`decisions.md` 的两条）已经在这批台账里揪出过陈账
⇒ 顺着 `security-review` 里仍标着「未防 / 未修 / 未做 / 待定」的行继续核。

## 2. 排查过程

- **T-35**「ES 与 DB 不同步 / 变更类接口用 GET」：行内原写「`grep -rn "esProduct\|importAll\|mall-search" mall-admin/src/main/java` → **零命中**，
  商品增删改完全不通知 ES（D26 的「手工 `importAll` 重建」就是现状）」。**现读同一 `grep` ⇒ 5 文件命中** ⇒ 后一句过期
  （与批89 在 `docs/decisions.md`「已知未做」表改掉的是**同一个事实**，这张表当时漏了）。
- **T-22**「memberId 为 null 拼出共享键」：行内写「实测直连 `:8085/seckill/pass` 无 token 得到 **HTTP 500**」、末格写「500 → 500（未变）」。
  **起 portal 一枚真发一发**：`POST /seckill/pass` 无票 ⇒ **HTTP 200** + `{"code":401,"message":"暂未登录或token已经过期"}`；
  同口带 `Authorization: Bearer fake` ⇒ 200（阳性对照：口是活的）。

## 3. 交付物

| 文件 | 改了什么 |
|---|---|
| `docs/security-review.md` | **T-35** 与 **T-22** 两行更正（带读数 + **原文整段删线存照**） |
| （代码） | 🔴 **零改动** |

## 4. 一手读数

| 行 | 旧口径 | 现读（2026-10-01 批93） |
|---|---|---|
| **T-35** | `grep … mall-admin/src/main/java` → **零命中**（商品增删改完全不通知 ES） | 同一 `grep` ⇒ **5 文件命中**（`feign/SearchIndexClient` / `feign/SearchIndexFeignConfig` / `service/ProductIndexSyncService` / `service/impl/ProductIndexSyncServiceImpl` / `service/impl/PmsProductServiceImpl`）= 该行自列的 (b) 单条同步档 + D53/D54 失败账 |
| **T-22** | 直连 `:8085/seckill/pass` 无 token ⇒ **HTTP 500** | `POST /seckill/pass` 无票 ⇒ **HTTP 200** + `{"code":401,…}`（带假票 ⇒ 200，阳性对照） |

## 5. 三分法

- ✅ **已实测**：§4 两条（一条源码级、一条真 HTTP）。
- 🔴 **更正**：T-35 的「零命中/不同步」与 T-22 的「无 token ⇒ 500」两条降级。
- 🟡 **边界（不许混）**：T-22 行里那条**真正的 NPE**（`getCurrentMember()` 在**会话存在 / `userDto` 空**时抛）与本次测的「无 token」路径**不是一回事**，
  **仍未测** —— 已写进行内，防止下一位读成"这条整个结掉了"。
- ⚪ **非代码问题**：无。
- **环境停净**：portal 已停（`:8085` 无监听、无残留 java）；⚠️ Docker + `mall-minio` 未动、⛔ 未碰隧道。
