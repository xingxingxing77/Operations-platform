# 批233 · `oms_order.member_username` 注销后「遮」—— 用户拍板落地 —— 2026-10-07

> 授权与裁决：`plan/09` 第 9 行（批137 发现、挂账待拍）——用户 2026-10-07 选 **「遮（推荐）」**：注销时订单行 `member_username` 一并遮罩，`member_id` 保留不动（它指向的会员行本就已匿名化，订单可追溯性不变）。
> 档位：A+IT（零常驻服务；IT 走 Testcontainers 自起自收）。

## 一、改动面（恰三文件 + 两文档）

| 文件 | 改什么 |
|---|---|
| `mall-portal/.../service/impl/UmsMemberServiceImpl.java` | `maskOrderReceiverInfo(memberId)` → `(UmsMember)`：selective UPDATE 增加 `member_username = maskUsername(原名)`；新增 `static String maskUsername`（留首字符 + `***`；空/缺 → `***`，⛔ 不让 `charAt(0)` 抛） |
| `MemberCancelCascadeIT`（判据④扩） | 前置：A 的 `member_username` 起手 `it_mc_a`；注销后 = `i***`；**阳性对照**：B = `it_mc_b` 不许连坐；`member_id` 不改写的既有断言原样保留 |
| `MemberCancelTest`（+1 格 + 扩 1 格） | 新增 `usernameMaskEdges`（alice→`a***` / 单字 / 空 / null）；既有订单脱敏格补 `member_username=a***` 断言 |
| `docs/api/member-order.md` §11 | 级联第 2 步补「含 member_username」+ 批233 补注（三件判据） |
| `plan/09` 第 9 行 | 已拍「遮」+ 批233 已交付，行内翻 ✅ |

## 二、一手读数

- `MemberCancelTest`（单测）：**9/9 绿**（8→9）。
- `MemberCancelCascadeIT`：**4/4 绿**（52.14 s；改后复跑 448m 档亦绿 —— 中间一次 `The forked VM terminated…` 是**低内存 fork 失败**（与并发会话同报 `os::commit_memory` 同源），停自家 langfuse 栈腾内存后复跑即绿，⛔ 非测试问题）。
- **变异**（只摘 `masked.setMemberUsername(...)` 一行）：单测 `1 failed` + IT `1 failed`（两处断言原文都是 `expected: "i***"`）⇒ 两格各有牙；还原后复绿（MUTANT 标记残留复核 0）。
- 门禁 `mvn -o test` = **424 / 0 failures / 0 errors / BUILD SUCCESS**；逐类对账（python 现读）：417→424 的 +7 = **+6 并发批232 的 `AliyunSmsRequestShapeTest`**（顺带证绿）+ **+1 本批**；it_combined 无新方法 ⇒ 265 不动。

## 三、三分法

- ✅ 已实测：代码 + 单测 + IT + 变异 + 门禁（上表全部一手）。
- 🟡 无。
- ⚪ 无（零共享库写入；IT 夹具号段 997_6xx/970_6xx 自清自净，`@AfterEach` 双端清理）。
