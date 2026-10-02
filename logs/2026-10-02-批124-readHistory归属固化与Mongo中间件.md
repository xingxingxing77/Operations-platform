# 批124 · readHistory 删除归属固化进回归网（`docs/testing.md` §6 网外表最后一条 + 新 Mongo 中间件）

- 时间：2026-10-02 **22:41~22:56**（收口 `date` 实测 22:55:53；开工 22:41 落锁）
- 档位：**C 档**（Docker 引擎 27.5.1 在跑 + Testcontainers 自起 mysql/redis/rabbit/**mongo:4**；未起业务 JVM/node）
- 队列项：`next_run_hint` 候选①「`readHistory` 删除归属固化」；锁 `plan/.automation.lock`（owner `trae-2026-10-02-2240`，本批**先落锁再动手**，补齐上一批的纪律缺口）

## 现象

`docs/testing.md` §6 网外表自批122/123 两轮清理后**只剩最后一条**：`POST /member/readHistory/delete`
的归属判据（A 传 B 的记录 id ⇒ `code:500` 且 B 的文档仍在；混合 ⇒ `data:1`）自 09-21 起只有 curl 黑盒读数。
它也是该表**唯一要 Mongo** 的一条 —— 现有 `PortalItMiddleware` 只起 MySQL/Redis/RabbitMQ。

## 排查过程

1. **侦察（都是现读）**：Docker 引擎 `docker version --format` = **27.5.1**；`docker images` 里已有 **`mongo:4` 标准短名**（免拉取，同 `PortalItMiddleware` 注释那条 "Docker Hub 直连不通" 的约束）；portal 的 Mongo 配置键 = `spring.data.mongodb.host/port/database`（`application.yml:34-38`）。
2. **守卫本体**：`MemberReadHistoryServiceImpl.delete` 的 `Criteria.where("_id").in(objectIds).and("memberId").is(member.getId())`（`:65`）—— 注释写明「只按 _id 删就会变成任何会员拿到别人 id 就能删他人记录」；`code:500` 来自控制器「count==0 ⇒ `CommonResult.failed()`」。
3. **形态选择**：按 §6 的**预期形态**落 HTTP 级（MockMvc + 真 Mongo + 双会员 `/sso/login` 真 token），照抄 `OwnershipGuardIT` 的三条纪律（真 HTTP 建会员态 / 反证必配正向对照 / 夹具号段 997_4xx 收口清净）。
4. **细节两处**（都踩过）：① 请求参数是 `@RequestParam("ids")`（**查询参数、可重复键**），不是 body；② Mongo 夹具用**原始 `Document` + 显式 `ObjectId`**（守卫那条 Criteria 也按 ObjectId 比，走实体会因 `@Id` 是 String 而形态不一致），集合名**现场取** `mongoTemplate.getCollectionName(MemberReadHistory.class)`（与产品同源）。
5. **新类**：`ReadHistoryOwnershipIT`（`@Tag("integration")` + `@ActiveProfiles("it")` + 自带 `GenericContainer("mongo:4")` 与动态属性）。

## 交付物

- 新 IT：`mall-portal/src/test/java/com/dev/mall/portal/it/ReadHistoryOwnershipIT.java`（3 条：反证 / 正向对照 / 混合）—— **零生产代码改动**。
- 台账：`docs/testing.md` §6 再补记（表内 8 行**全部在网**；附「cancelOrder 第二层仍缺单测」那条备注照旧挂着）；`plan/09` §3 一笔；队列状态头回写（含 `baseline_it_combined` 192→**195 推算**）；本日志 + 索引行。

## 一手读数

- **单类 IT 三跑**（同一命令，`-Dtest=ReadHistoryOwnershipIT -Dtest.excludedGroups=`，带限内存 argLine）：
  - 改前：**Tests run: 3, Failures: 0, Errors: 0 / 72.29 s / BUILD SUCCESS**（`.qoder-tmp/b124/it1.log`）；
  - **变异**（摘掉 `and("memberId")` 守卫）：**恰好红 2**（`foreignIdsAreRejectedAndNothingIsDeleted` + `mixedDeleteRemovesOnlyTheOwnHalf`），**正向对照仍绿** / 58.49 s（`it2-mutation.log`）；
  - 还原后（**MD5 `A731AC61B06BCD31E62B18D6EEA091B4` 逐字节一致**，mtime 已 touch）：**3/3 / 46.50 s / BUILD SUCCESS**（`it3b-restored.log`）。
- **默认门禁**：`mvn -o test` = **BUILD SUCCESS / 25.396 s**，逐模块 32 + 0 + 68 + 37 + **161** + 0 + 10 = **308 不回退**（新 IT 带 `@Tag("integration")` ⇒ 不入默认网；`portal` 161 与批123 相同）。
- `baseline_it_combined`：旧真数 **192**（批118）**+3 条新 IT ⇒ 195（推算）**，下一枪三模块合跑校准（合跑成本 ~27 分钟，不塞进本批）。
- ⚪ **一次未定因的 fork 失败（照实记）**：还原后的第一次复跑没起来 —— `The forked VM terminated without properly saying goodbye / Error occurred in starting fork / Tests run: 0`；查残留：**无 java 进程、无测试容器**（只剩常驻 `mall-minio`）、物理可用 ≈2.8 GB；**同一命令原样重试即过**（46.5 s 3/3）⇒ 结论只到「未定因的偶发 fork 失败，重试即过」，⛔ 不写成"内存不够"（没有支撑读数）。

## 三分法

- ✅ **已实测**：IT 3/3 ×两跑 + 变异恰好红 2（正向对照有牙）；还原 MD5 逐字节；默认门禁 308 不回退；mongo 镜像/引擎/配置三处侦察读数。
- 🟡 **登记（不阻塞）**：① `baseline_it_combined` 现值 **195 是推算**，待下一次三模块合跑校准；② §6 末那条「`cancelOrder` 第二层（memberId 过滤）必须由单测直调 Service 才算覆盖」**仍未做**（2026-10-02 现查测试树：只有 HTTP 级引用，无直调 Service 用例）—— 可作下一批的 A 档小件。
- ⚪ **非代码问题**：一次偶发 fork 失败（未定因、重试即过，读数见上）；Mongo 容器由 ryuk 自动回收，收口时 `docker ps` 只剩常驻 `mall-minio`，未动它。