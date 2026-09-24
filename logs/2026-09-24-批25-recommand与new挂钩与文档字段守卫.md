# 批25 · `recommand_status` / `new_status` 两个写口接进 ES 同步链（解 D53 代价③）

**日期**：2026-09-24 15:0x~15:2x（`date` 实测 14:14:09 开工对账，批24 之后连做）｜**档**：A（零服务，只跑门禁）+ 变异跑单测

## 现象 / 要解决的问题

D53 代价③ 原文：「`updateRecommendStatus` / `updateNewStatus` / `updateVerifyStatus` **没挂钩** ⇒ `recommand_status`、`new_status` 会漂 = 已知缺口，登记不做」。
本轮用户口径是「①要找到解决方案」⇒ 开工先证"该挂哪几个"而不是照原文挂三个。

## 排查过程（含实际命令与关键现证）

1. **先证前置**：`grep -n "recommand_status\|new_status\|verify_status" mall-search/src/main/resources/dao/EsProductDao.xml`
   ⇒ 取数 SQL 第 27/28 行取 `p.new_status`、`p.recommand_status`，**`verify_status` 全文件 0 命中**
   ⇒ 结论修正：**该挂的是两个**，`updateVerifyStatus` 挂了就是空转（还多占 200 上界的队列）。D53 那行的"三个"是当时按方法名凑的，没对文档字段。
2. 试过用"扫源码数花括号切方法"做结构判据（探针 `.qoder-tmp/` 内联跑）⇒ **不成立**：
   注释与字符串里的 `{` 会带偏计数，实测把 `updateVerifyStatus` 切成 **4531 字**的胖方法，于是"所有写口都挂了"这种结论是**恒真**读出来的。
   ⇒ 改判据形状：用 Mockito 直接验调用（行为断言），文档字段那一条降级为"读一份已知路径的文件、断三个具体列名"。
3. 挂钩形状照 `updatePublishStatus:385-395`（同为"没有 `@Transactional` ⇒ 走 `runAfterCommit` 的当场分支"），
   把 `return productMapper.updateByExampleSelective(...)` 改成先取 `count` 再挂钩再返回。

## 交付物

- `PmsProductServiceImpl.updateRecommendStatus` / `updateNewStatus`：各加一行 `productIndexSyncService.refreshAfterCommit(ids)` + 注释写明依据在 `EsProductDao.xml:27-28`。
- 新增 `ProductIndexHookCoverageTest` 4 条：① recommand 挂钩且**返回值透传**（受影响行数不许被同步掺手）② new 挂钩 ③ **阴性对照 + 依据**：`verify_status` 不在 ES 文档里 ⇒ `updateVerifyStatus` 不许挂同步（将来谁把它加进文档，这条就红并逼他补钩）④ 老路径 `updatePublishStatus`/`updateDeleteStatus` 各挂一次没被本轮带掉。
- 不新增 search 侧端点（`EsProductInternalGuardTest:54` 钉死写端点恰为 4 条）；不给这两个方法补 `@Transactional`（批15 现证"注解在接口上≠代理生效"，另判）。

## 一手读数

- 默认门禁 `mvn -o test`：**117 条全绿 / BUILD SUCCESS / 26.967 s**（逐模块 common 32 / admin **22**（原 18，+4）/ search 13 / portal 44 / gateway 6）。基线 106 → 113（批24）→ **117**（本批）。
- 变异 **M-E**（`PmsProductServiceImpl` 摘掉 recommand 那句挂钩）⇒ `mvn rc=1`，红的正是 `recommendStatusWriteRegistersSync`（`Wanted but not invoked ... zero interactions with this mock`）；还原逐字节相同=True。
  工装两条改进已内建：`mvn.cmd`（本机 shell=False 不查 PATHEXT）、还原放进 `finally`（批24 现证变异态会留在盘上）。

## 三分法

- ✅ **已实测**：门禁 117；变异 M-E 咬一条且只咬一条；`verify_status` 不在 ES 取数 SQL（一手 grep 读数）。
- 🟡 **已修未实测**：后台真点"推荐/新品"开关之后 ES 里的值真的跟着变 —— 要 D/E 档（4 容器 + admin + search + ES），排到下一次真起服务那批；
  IT 三模块合跑同样未复跑（批24 预计 88，本批没动测试夹具以外的 IT 面）。恢复后第一条命令在 `docs/testing.md` §31/§32。
- ⚪ **非代码问题**：结构判据（扫源码切方法）在本仓不成立这件事是工装结论，不是缺陷；已把"注释里的花括号会带偏计数"记进本日志 §排查 2。

## 环境与停净

零容器、零常驻 JVM（只有短命 `mvn`）。批24 起的 `mall-mysql` 已在其收口时 `docker stop`，本批没再起。重启方式：`docker start mall-mysql`。

**提交号**：本批收口提交（见 `git log` 顶部）。
