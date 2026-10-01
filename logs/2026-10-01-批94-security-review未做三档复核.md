# 批94 · `security-review`「未做（不掩饰，分三档）」逐项复核 —— ② 里两项已不成立

> 开工 `2026-10-01 22:1x`。**A 档零服务**（只读码 + `grep`）。🔴 **零代码改动**。

## 1. 现象

同一张表里那条「**未做**（不掩饰，分三档）」的 ② 写着「只缺我方实现：`PmsProductServiceImpl.update` 的事务、`updateSkuStock` 的 `stock >= qty` 守卫、`getCurrentMember()` 收敛」。
其中前两项在别处（`docs/decisions.md` 的「已知未做」表）**已被判掉过**——那张表当时没同步 ⇒ 疑似同一处陈账的两个副本。

## 2. 排查过程（现读源码，不再靠台账）

| 旧口径 | 现读 | 判定 |
|---|---|---|
| `PmsProductServiceImpl.update` 的事务「只缺我方实现」 | `mall-admin/.../service/PmsProductService.java:**31**` = `@Transactional` 挂在**接口**方法上 | ❌ 不成立（与批15 那次变异判掉的是同一条） |
| `updateSkuStock` 的 `stock >= qty` 守卫「缺」 | `PmsProductServiceImpl.java:**275**` = `Asserts.fail("库存不能小于已锁定数量 …")` | ❌ 不成立（守卫在） |
| `getCurrentMember()` 共享入口收敛 | 无改动，且台账标「禁止项，须配全量回归」 | ✅ 仍成立（有意不做） |

## 3. 交付物

| 文件 | 改了什么 |
|---|---|
| `docs/security-review.md` | 该行 ② 更正：前两项标「已不成立」+ 行号，原文删线存照；第三项保持 |
| （代码） | 🔴 **零改动** |

## 4. 一手读数

`PmsProductService.java:31` = `@Transactional` / `int update(...)`；`PmsProductServiceImpl.java:275` = `Asserts.fail("库存不能小于已锁定数量 " + exist.getLockStock() + "：" + sku.getSkuCode());`

## 5. 三分法

- ✅ **已实测（源码级）**：§4 两行。
- 🔴 **更正**：② 里两项由「只缺我方实现」降级为「已具备」。
- 🟡 **未做**：不声称这两处有**运行时**判据（本次只做了源码级复核；`@Transactional` 的运行时行为由既有 IT/变异覆盖，不在本批范围）。
- ⚪ 无。**环境**：零服务。
