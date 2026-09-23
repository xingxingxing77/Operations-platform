# 批20 · 发布 `mall.internal.token` 进 `mall-search-dev.yaml`

> D22 四条硬条件：① 一次一个 dataId 且**发布前**把 diff 写进 `logs/`（本文件，下面这段就是发布前写的）② 内容纯 ASCII 无注释（脚本里 `assert new.isascii()` + `assert "#" not in new` 硬校验）③ 记下可回退版本号 ④ 发布后判据 `MalformedInputException` 增量为 0 且出现 `Refresh keys changed: [...]`

## 1 发布前快照

- `mall-search-dev.yaml`：**322 字节**，md5 `3ef8c64d8ddefdfeab9e6055c182de37`
- 取 token 的来源：`mall-portal-dev.yaml` 的 `mall.internal.token`（**长度 64**，值全程不落盘、不进对话）
- 可回退版本号（发布前那版）：`n/a（Nacos v3：v1/v2 history=410，v3/admin history=403 需控制台登录）`

## 2 发布前写下的 diff（token 值已遮蔽）

```diff
 spring:
   datasource:
     url: jdbc:mysql://localhost:3307/mall?useUnicode=true&characterEncoding=utf-8&serverTimezone=Asia/Shanghai
     username: root
     password: 1234
   elasticsearch:
     uris: localhost:9200
 logging:
   level:
     root: info
     com.dev.mall: debug
 logstash:
   host: localhost
   enableInnerLog: false
 
+mall:
+  internal:
+    token: ***MASKED***
```

## 3 发布与判据（实测）

- `POST /v1/cs/configs` -> `true`
- 发布后容器内文件：**417 字节**，md5 `72e4862003f80da69fcf3cee67796dac`，与新内容逐字节一致 **True**
- v1 回读与新内容一致 **True**（本轮实测 v1 GET 不是旧的，与容器文件相符）
- `MalformedInputException` 计数（文件数/行数）：发布前 `0 / 0` → 发布后 `0 / 0`
- `Refresh keys changed`：

```
（未找到）
```

## 4 可回退物

- 本机快照：`mall-search-dev.yaml` 原内容 **322 字节**、md5 `3ef8c64d8ddefdfeab9e6055c182de37`（阶段A 已记）；回退 = 用该内容再 POST 一次同一个 dataId
- 版本号：n/a（Nacos v3 的 v1/v2 history=410、v3/admin=403 需控制台登录）

## 5 三分法

**✅ 已实测（一手读数）**
- 发布前快照：`mall-search-dev.yaml` **322 字节**、md5 `3ef8c64d8ddefdfeab9e6055c182de37`；token 取自 `mall-portal-dev.yaml` 的 `mall.internal.token`（长度 64、纯 hex）。
- 新内容 **417 字节**：只多了 3 行（`mall:` / `  internal:` / `    token: …`），既有键一个没动；脚本内硬校验 `isascii()` + 无 `#` 通过。
- `POST /nacos/v1/cs/configs` → **`true`**；发布后容器内文件 **417 字节**、md5 `72e4862003f80da69fcf3cee67796dac`，与新内容**逐字节一致**。
- `v1 GET` 回读与新内容**一致**（⚠️ 与 2026-09-21 那轮「回读是旧的」不同，本轮三者相符，照实记）。
- `MalformedInputException` 计数：发布前 `0 文件 / 0 行` → 发布后 **`0 文件 / 0 行`**（D22 条件④前半）。

**🟡 已做未实测**
- 🔴 **`Refresh keys changed` 没取到**（D22 条件④后半）。查清了归属：这条是**客户端**日志（`logs/2026-09-21-统一步验-环境与B4.md:104` 记的是「三个服务的日志同一时刻打出」），服务端不会打 ⇒ 必须起一个订阅该 dataId 的客户端。
  唯一订阅者是 `mall-search`（E 档），**两跑都因本机内存不足起不来**（`avail_pagefile` 0.6 GB；JVM native memory commit 失败，`DOS error 1455`，崩溃产物已删）。**不是代码问题**。
  **恢复后第一条命令**（内存宽松时跑；重点看 `Refresh keys changed` 与 `Started MallSearchApplication`，且**不要**注入 `MALL_INTERNAL_TOKEN`）：
  ```bash
  docker start mall-nacos mall-mysql mall-redis mall-es
  mvn -o -pl mall-search spring-boot:run "-Dspring-boot.run.jvmArguments=-Xmx512m -XX:MaxMetaspaceSize=256m -Dfile.encoding=UTF-8"
  ```
  判据：search 日志出现 `Refresh keys changed: [mall.internal.token]` **且**能 `Started MallSearchApplication` —— 后者同时证明「search 不再需要 env 注入 token」这件事真成立（批20 的目的）。

**⚪ 非代码问题（环境）**
- 本机内存：起 search 前实测 `avail_phys` 0.8 GB / 页面文件 0.6 GB；两次尝试分别以 `G1 virtual space` 与堆预留的 native commit 失败告终。收口时 `docker ps` 只剩别项目的 `codeharness-qdrant`、无 java 进程。
- Nacos v3.0.3 的 v1/v2 `history` 接口都是 **410**、v3/admin 的 **403**（需控制台登录）⇒ 「可回退的历史版本号」这一项只能用**本机快照 + md5** 交账（与批20 行原文「可回退物 = 本机快照 + md5」一致）。

## 6 影响面与未做

- 本次只**新增**了一个键（`mall.internal.token`），没有改数据源/账号/密码，没有整份覆盖导入（D22「仍在禁止内」三条都没碰）。
- ⚪ **未做**：真起 search 验端到端（见 §5 🟡）；仓库 `config/search/mall-search-dev.yaml` 那份**已脱敏成 `CHANGE_ME` 的副本**没动（它是仓库里的样子，不是 Nacos 真值）。

