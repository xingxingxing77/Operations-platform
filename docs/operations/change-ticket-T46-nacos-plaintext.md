# 变更单：`T-46` Nacos 配置中心明文凭据 → Jasypt / KMS（纸面件；**执行归用户/运维，我方不代跑**）

> 🔴 **状态（2026-10-07 23:0x 批234 登记）**：**已排期 = 批235**（用户令「T-46 排期…完成这些」）——批235 先做 §3 的 dev（云机 nacos）演练；生产执行另排窗口 + 公告（§4 边界不变）。
> 🔴 **进度（2026-10-08 00:0x 批235 收口）**：**dev 演练进行中**——§3 步骤 ①② ✅（主钥 `JASYPT_ENCRYPTOR_PASSWORD` 走环境变量注入通道 = `.qoder-tmp/b235/master.key`，仓库/Nacos 零命中；`mall-gateway` 样板：dataId 已换 `ENC(...)` 发布、带钥 14.404 s 起 + health UP + 鉴权 401 形状、去钥 fail-loud 起不来 ⇒ 判据两向全实证；连带把 gateway 的 `refreshEnabled` 关成 false——刷新会换入未装饰源、ENC 字面量裸回比 fail-loud 更坏）；③④⑤ ⬜ 归批236（配方与全部一手读数在 `logs/2026-10-08-会话交接-批235末-T46剩余步骤配方.md`）。⚠️ 样板取证时 `jwt-secret-key` 的值曾进过一次会话（取值脚本把整行带出）——本单 §1 说的暴露面又添一例，**轮换该值（T-15 纪律）的必要性升级**，登记于此。
> 用途：`T-46` 用户 09-22 定为**独立议题**（`plan/05` / `docs/security-review.md`）——「口令在配置中心明文可读」。
> 本文件把「现状、候选、步骤、判据、回退、边界」写清，**再排一个窗口批执行**；⛔ 别混进任何功能轮。
> 取证：批233（2026-10-07 20:5x，A 档零写入）——现状清单全部是**当场裸 GET 现读**（键名照录，值一律不打印）。

## 1. 背景与现状（为什么值得做、暴露面到底多大）

- **暴露面**：本机 `ssh -fN mallcloud` 隧道把云机 `127.0.0.1:8848` 转过来；Nacos **v1 配置接口匿名可 GET**
  （本批取证就是这么取到的，零凭据）。云机中间件七件**已只绑 127.0.0.1**（E5 口径）⇒ 公网不可达；
  真实暴露 = **能进云机/能开隧道的人 + 云机本机进程**。⛔ 但任何一次「把 Nacos 口对外」的运维动作都会把下面这份清单直接公开。
- **五份 dataId 的明文敏感键名（现读，逐份列全）**：
  | dataId | 明文键名（值一律未打印） |
  |---|---|
  | `mall-portal-dev.yaml` | `spring.datasource.password`（×3 段：主/从/slave 读？照文件顺序）之一、`alipayPublicKey`、`appPrivateKey`、`sa-token.jwt-secret-key`、`…token`、url 内嵌口令段 |
  | `mall-admin-dev.yaml` | `accessKeyId` / `accessKeySecret`（对象存储）、数据源 `password`（×3）、`accessKey` / `secretKey`（短信）、`sa-token.jwt-secret-key`、`…token`、`readonly-password` |
  | `mall-search-dev.yaml` | 数据源 `password`、`…token`（内部凭据） |
  | `mall-gateway-dev.yaml` | 数据源 `password`、`sa-token.jwt-secret-key` |
  | `mall-ai-dev.yaml` | `llm.api-key`、内部 `token`、`ticket.secret`、`langfuse.public-key` / `secret-key`（批233 刚发布） |
- **Nacos 服务器自身**：`document/docker/docker-compose-cloud.yml` 里 `NACOS_AUTH_ENABLE` / `NACOS_AUTH_TOKEN`（×2 行）/
  `NACOS_AUTH_IDENTITY_KEY`（×2 行）/ `NACOS_AUTH_IDENTITY_VALUE` —— 属 **compose 层**（v3 的必填三件），
  改它=容器 recreate，**与本单的服务侧改造是两码事**（另登记、别在本单里顺手动）。

## 2. 候选方案（推荐甲，理由写在前）

| 方案 | 内容 | 代价 | 判断 |
|---|---|---|---|
| **甲（推荐）** | Java 侧各服务引 `jasypt-spring-boot-starter`；dataId 里把敏感值换成 `ENC(<密文>)`；主钥（`jasypt.encryptor.password`）**只从运维环境变量/服务管理器注入**（systemd `EnvironmentFile` 或 NSSM env；dev 本机=启动前 export） | 每服务一次依赖+配置；**Python 侧（mall-ai）不吃 Jasypt ⇒ 单独一小支**（建议直接走环境变量注入三键，值不再进 dataId） | ✅ 改动面可控、不动云机、无外部云服务依赖 |
| 乙 | 云 KMS（凭据加密托管，应用启动时取回再解密） | 要开通 KMS、改各服务装配、测试面更大；云机凭据另需 RAM | 排期更大，收益与甲同档 |
| 丙 | 维持现状（记录为**接受风险**） | 零改动 | 若选丙，请把本文件改成「接受风险登记」并写明复审触发条件（如：Nacos 口对外之前必须重做） |

## 3. 步骤表（若拍甲；照 `T-13/T-15/T-18` 单的形制）

| 步 | 动作 | 判据（成功长什么样） | 回退点 |
|---|---|---|---|
| 1 | 生成主钥（强随机、**只在内存/运维侧**；⛔ 不进仓库/Nacos/对话），落到各部署环境的注入通道 | 各服务进程 `env` 里有一份、仓库 grep 零命中、Nacos 里零命中 | 无需（没落地到库里） |
| 2 | 选一个服务做样板（建议 `mall-gateway`，secret 面最小只有 1 条） | 该服务带 `ENC(...)` 起得来；同配置去掉主钥 ⇒ **fail-loud 起不来**（阳性对照） | 重发快照 |
| 3 | 逐 dataId 改造 + 发布（**一次一个**；发前快照+md5、发后**延迟回读**——批62/批229 的读缓存坑） | 服务日志无解密错；敏感键的值读回=密文；功能读数不回退（门禁/单接口探针） | 重发该 dataId 快照（逐份可退） |
| 4 | Python 侧（`mall-ai`）单独半步：三键（llm key / internal token / langfuse sk）改**环境变量注入**，dataId 里删掉 | mall-ai 起得来 + `/health` 的 `…KeysSet` 读数不变；dataId 里 grep 零命中 | 把键发回 dataId（临时）+ 重启 |
| 5 | 全链复跑：门禁 + 一条真链（登录/下单任一） | 与改造前同形 | —— |

## 4. 风险与边界

- **轮换性质**：把值加密 ≠ 轮换值本身。要真正作废旧明文，需**同时换值**（然后按 `T-15` 同一纪律：构造期取值的东西必须重启，见批229 OPS-1 读数）。
- **语言分叉**：Jasypt 只覆盖 Java 侧；Python 侧要么 env、要么 KMS（**别引入 python-jasypt 之类非标库**）。
- **fail-loud 是特性**：主钥缺失时服务必须起不来（与 `SA_TOKEN_JWT_SECRET` / `mall.internal.token` 的现有口径一致，⛔ 别加默认值）。
- **dev/prod 两套库**：本单步骤先在 dev 演练（云机 nacos），生产执行要另排窗口 + 公告。
- ⛔ **本单不动**：`NACOS_AUTH_*`（compose 层）、任何 DDL、`pms_sku_stock` 种子数据。

## 5. 未交付声明（照实写）

本文件**全部是纸面**：§1 的清单是批233 当场 GET 现读（键名），§2~§4 没有一步执行过。
执行方负责把 §3 的判据跑出真实读数，并回写 `docs/decisions.md`（若拍板方案）与队列状态头。
