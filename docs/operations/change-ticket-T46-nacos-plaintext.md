# 变更单：`T-46` Nacos 配置中心明文凭据 → Jasypt / KMS（**dev 演练已执行完 = 批235~批236；生产执行仍归用户/运维**）

> 🔴 **状态（2026-10-07 23:0x 批234 登记）**：**已排期 = 批235**（用户令「T-46 排期…完成这些」）——批235 先做 §3 的 dev（云机 nacos）演练；生产执行另排窗口 + 公告（§4 边界不变）。
> 🔴 **进度（2026-10-08 00:0x 批235 收口）**：**dev 演练进行中**——§3 步骤 ①② ✅（主钥 `JASYPT_ENCRYPTOR_PASSWORD` 走环境变量注入通道 = `.qoder-tmp/b235/master.key`，仓库/Nacos 零命中；`mall-gateway` 样板：dataId 已换 `ENC(...)` 发布、带钥 14.404 s 起 + health UP + 鉴权 401 形状、去钥 fail-loud 起不来 ⇒ 判据两向全实证；连带把 gateway 的 `refreshEnabled` 关成 false——刷新会换入未装饰源、ENC 字面量裸回比 fail-loud 更坏）；③④⑤ ⬜ 归批236（配方与全部一手读数在 `logs/2026-10-08-会话交接-批235末-T46剩余步骤配方.md`）。⚠️ 样板取证时 `jwt-secret-key` 的值曾进过一次会话（取值脚本把整行带出）——本单 §1 说的暴露面又添一例，**轮换该值（T-15 纪律）的必要性升级**，登记于此。
> 🔴 **进度（2026-10-08 01:4x 批236 收口）：dev 演练五步全部走完** ——§3 步骤 ③④⑤ ✅：
> **③** 三份 dataId 逐份加密并发布（各带发前快照 + md5、内存内加密后 `decrypt` 回读逐字节比对、发布回执 true + 延迟 30 s 回读逐字相等、带主钥起对应服务 + 只读功能探针不回退）：
> `mall-portal-dev.yaml` md5 `7a8da512`→`056b1104`（5 键；`Started MallPortalApplication in 12.466 s`、`/actuator/health` db UP、`/home/hotProductList` 200、内部 token 三向 `401/200/401`）；
> `mall-admin-dev.yaml` `fdd0b781`→`cbd55cc8`（8 键；`11.22 s` 起、db UP、`/admin/login` 200 + token 183 字符（与改前 runbook:352 那条读数同形）、带 token 的 `/admin/info` 200 / 篡改 token 401、内部口三向 `401/200/401`）；
> `mall-search-dev.yaml` `72e48620`→`e0d004cf`（2 键；`9.796 s` 起、db UP、`/esProduct/search/simple` 200 命中 2 条、热搜 200）。
> 三份各带 `pom.xml` + jasypt-spring-boot-starter 3.0.5、`application-dev.yml` `refreshEnabled` 关 false（理由见批235 §二.3）。
> **fail-loud 反证做在 portal**（数据源口令那一层，⛔ 不从 gateway 的 sa-token 结果外推）：去主钥 ⇒ `APPLICATION FAILED TO START` + `Failed to bind properties under 'spring.datasource.password' to java.lang.String`，8085 从未监听。
> **④** `mall-ai-dev.yaml` `fafb7a97`→`4f010d04`：三键（`llm.api-key` / `internal.token` / `langfuse.secret-key`）的值改环境变量注入（`ENV_KEY_SOURCE`）、dataId 里删掉；`/health` 的 `apiKeyLength=65 / internalTokenLength=64 / langfuseKeysSet=Y / ticketSecretSet=Y` **逐项与改前相等**；变异 = 不带 env 起 uvicorn ⇒ `exit=3 / Application startup failed`（点名缺哪两把）+ 8000 从未监听；反向守卫 = dataId 里再出现这三键即拒绝（pytest 3 发参数化钉住）。pytest **483→489**。
> **⑤** 门禁 `mvn -o test` BUILD SUCCESS / 23.968 s = **424 不回退**（逐模块 32+0+126+37+219+0+10）；真链 = 上面 admin 那一条（改前后同形）。
> ⚠️ **本批附查（新暴露面，见 §6）**：`config/*-dev.yaml` 那批「仓库脱敏副本」里有 6 行的值 = Nacos 现值（明文进 git），本批已改回 `CHANGE_ME` 占位；另有 6 行既非占位也不等于任何现值，已登记等拍。
> 🔴 **进度（2026-10-08 03:0x 批236 续推段）**：dev 这半再收三格 —— ① **IT 合跑真数 269 坐实**（法一 reactor 62/5/202 与法二 53 枚 XML 逐类求和两法交叉相等，F=E=skip=0，墙钟 **47:15** ⇒ 成本口径由「~30 分钟」改「~45 分钟」，见 `docs/testing.md` §70）；② **第四把环境变量**：`mall.ai.ticket.secret` ⇒ `MALL_AI_TICKET_SECRET`，dataId `4f010d04→0e1df9f1`（693 字节，本步回滚件 `.before2`），必填性保持「可选=降级不炸」，pytest **489→491**；③ **admin 的 ENC 实例功能面补齐**（PID 7448 / `StartTime 02:56:41`，在全部发布之后）：登录 200/token 183、带 token `/admin/info` 200、篡改 401、`/internal/help/faq` 三向 401-200-401、**MinIO 写-读-删-反读 200-200-200-404**（两个探针对象已删净）；§6 附查的文档副本五处已改占位（定性：那枚 redis 串在 dev 被空值影子 ⇒ 死值；prod 判不了所以两枚 `application.yml` 没动）。**一处归属降级 + 一条假结论撤回到入账前**：主批那句「admin 真链同形」量在一枚 `StartTime 01:20:53` 的实例上，而 admin dataId 的发布时刻本机定标不了（Nacos v1 history 在 v3 上四个 dataId 全 410）⇒ 已改写成「不能确认读到 ENC」，ENC 路径的 admin 功能面由本条 ③ 补；另一条「dev 库 admin 口令被改」是我自己探针把口令写成占位串所致，只读 JDBC 现证哈希未变、`BCrypt.checkpw=true` ⇒ 撤回。
> 🔴 **进度（2026-10-08 03:5x 批237）**：T-46 的 **dev/工作树这一侧全部收尾** —— ① 全仓明文**清零**：`find-shape.py` 从 HEAD 取那枚 20 字符 redis 口令（内存内，值不外打）扫 git 跟踪的 1511 枚文本文件 = 命中 2 处（`mall-admin/application.yml:29`、`mall-portal/application.yml:43`），改成仓库既有形状 `${MALL_REDIS_PASSWORD:}` 后**重扫 0 处**；跟跑的回归 = 门禁 424 / 33.862 s + `AdminSessionGuardIT` **3/3**（吃 redis + 登录那条路；IT 夹具只覆盖 redis host/port、没覆盖 password ⇒ 若改成无默认值的 `${MALL_REDIS_PASSWORD}` 会让每一枚吃 redis 的 admin IT 起不了上下文，这条是本次改动唯一有真实风险的地方）。② OSS 两把的**使用层判据**补上（ENC 实例 PID 25276 / 03:35:36 起）：匿名 `GET /aliyun/oss/policy` = 401、带 token = 200、回显 `accessKeyId`（len=4、md5 `098f6bcd`）**与发前快照明文逐字相等**、`signature` len=28 非空（`accessKeySecret` 参与 HMAC）⇒ 补齐了「`OSSClient` 构造期不校验凭据 ⇒ 启动读数覆盖不到这两把」那个洞；**有效性**（阿里云接不接受签名）dev 判不了，写进递送单让 prod 补。③ **prod 执行件已出**：[`t46-prod-change-order.md`](t46-prod-change-order.md)（三问 + 五步 + 五条硬规矩 + 收工判据 8 条）。
> 🔴 **收口（2026-10-08 04:0x 批237 · 用户回复后定档）**：**`T-46` 至此没有待执行项**。① **prod 那半自答完毕** = 本项目当前**不存在 prod 环境**（四证：云机 nacos 只有七份 `-dev`；两台机都没有在跑的 app 容器；`docker-compose-app.yml` 是无 profile 行的模板；🔴 `application-prod.yml` 的 `server-addr` 与 dev 同为 `localhost:8848` ⇒ 上线前必须先定「prod 用哪台配置中心」，这条不是加密能替它答的）⇒ 递送单转为**将来参考件**；② Q2 主钥与明文回滚件 = 用户「不用管」⇒ **原地全留**，复议触发点 = 真部署 prod 或做 T-15 换值时；③ Q3 换值 = 用户「无偏好」⇒ **按推荐：只加密、不换值**，并显式接受「旧明文仍在 git/Nacos 历史可读」这一条已知风险。
> 🔴 **归属复核（2026-10-17 09:0x，工单 `WO-1` 附带那一问：「portal 的 dataId 是不是本该由批236 那一步生成、这一步是否还悬着」）：不悬着，且与本单不是同一件事** —— 一手读数：`mall-portal-dev.yaml` 现值 1633 B / sha256 `6402f9874d97a952…` / **`ENC(` 恰 5 处**（与本单上面 ③ 那句「5 键」与 `runbook.md` 那句「portal 5 键」逐字对得上）；`application-dev.yml:12-14` 的 `refreshEnabled=false` 配对也在位（批235 §二.3 那半支）。md5 与批236 当时记的 `056b1104` **已不同**（现算 full md5 `d22ae3a0…`）⇒ 这枚 dataId 在批236 之后被后续批次行级改过（同族改动如批248 的 redis 口令、D17 的 sentinel 规则源），**这是「产物继续演进」不是「步骤没做」**；本单 §3 的 ①~⑤ 在 dev 仍是全绿终态 ⇒ ⛔ 不为 `WO-1` 新开批次号。portal 起不来那半的根因在启动方式不在本单，见 `runbook.md` 那条 `file.encoding` 承重注记。
> 🔴 **仍未交付 = 生产那半**：§3 五步在生产（`mall-*-prod.yaml`）的执行要另排窗口 + 公告；`jwt-secret-key` 等值的**轮换**（T-15）没做也不在本单里做（加密 ≠ 作废旧明文，见 §4）。
> 用途：`T-46` 用户 09-22 定为**独立议题**（`原待拍板与移交件 05` / `docs/security-review.md`）——「口令在配置中心明文可读」。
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

- 🔴 **批236 现读更正（2026-10-08 01:3x，五份 dataId 逐份快照，只报键名/长度/md5）**——上面 §1 那张表是批233 的盘点，四处与实况不符，按实况改：
  ① `mall-gateway-dev.yaml` **没有数据源段**（ redis `password:` 为空，敏感键只有 `sa-token.jwt-secret-key` 一条）——批235 已记过一次，本批复证；
  ② portal 的 `spring.datasource.url`（143 字符）**不含内嵌口令**（`jdbc:...?...` 里没有 `user:pass@` 也没有 `?password=` 查询参数，正则现证）⇒ §1 那句「url 内嵌口令段」对 dev 三份都不成立；
  ③ admin 的 `accessKey`/`secretKey` 在 **`minio:` 段**（本地 MinIO 凭据），不是 §1 写的「短信 accessKey/secretKey」——这份 dataId 里**没有阿里云短信键**；
  ④ portal/admin 的 `spring.data.redis.password` **值为空**（无口令）⇒ 没有可加密的东西，跳过并写明，不造一条 `ENC()` 空密文；
  ⑤ `alipayPublicKey`（对端公钥，20 字符）按配方 §3.2 **不列入加密集**（公开件，密文化只添噪音）。
  实加密数：portal 5 处、admin 8 处、search 2 处、gateway 1 处（批235）= **16 处 `ENC(...)`**；mall-ai 三键改环境变量（见 §3 步骤④ 与 `docs/api/ai.md` §5）。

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

> 🔴 本行自批236 起过期：**§3 的 ①~⑤ 已在 dev（云机 Nacos）全部执行完并带读数**（见文首进度行）。
> 仍是纸面的只有「生产那半」（§4 dev/prod 两套库那条边界）。

## 6. 批236 附查：`config/` 那批「仓库脱敏副本」自己漏了明文（**本单之外的第二处暴露面**）

服务对象读的是 Nacos，`config/*/mall-*-dev.yaml` 是**给人看的仓库副本**（`docs/api/ai.md` §5 早写明「仓库脱敏副本在 `config/ai/mall-ai-dev.yaml`」，AGENTS.md §3 的口径是「仓库里出现的是 `CHANGE_ME` / `${...}` 这类无默认值占位」）。批236 收口前用 `.qoder-tmp/b236/scan-final.py`（值只哈希、不外打）逐行核了一遍，两档结论：

1. **已在本批改掉（6 行）**：`config/admin/mall-admin-dev.yaml` 的 `oss.accessKeyId/accessKeySecret`、`minio.accessKey/secretKey` 与 `config/portal/mall-portal-dev.yaml` 的 `rabbitmq.password`、`alipay.appPrivateKey` —— 这 6 行的值与四份 dataId 发前快照里的现值**逐字相等**（md5 命中：`098f6bcd`/`fbf0be1a`/`2ee385d4`/`a3909049`）⇒ 是「副本没脱敏」而不是「占位」，已按同文件既有形状改回 `CHANGE_ME` 并写明真值去处。改完重扫 = 零 `EQ-LIVE`。 ✅ **批237 把同一族剩下的运行时那半也收了**：两枚 `application.yml` 改 `${MALL_REDIS_PASSWORD:}` ⇒ 全仓跟踪文件扫描 = **命中 0 处**（今天这枚串在仓库里一共出现过六处：四份文档副本 + 两枚运行时 yml，前一批收文档、本批收 yml，形状找齐靠 `find-shape.py` 不靠记忆）。
2. **同批已处置一半，剩一半等生产窗口（6 行）**：`config/{admin,demo,gateway,portal}/**-dev.yaml` 里那条 20 字符的 redis `password` 四处 + `mall-{admin,portal}/src/main/resources/application.yml` 各一处（六处同一枚 md5 `f81293da`），再加 `config/admin` 的 `readonly-password`（md5 `41bb3d97`）。 🔴 **续推二把「prod 判不了」升级为「prod 配置不存在」**：云机 `mall-nacos` 的 `tenant-config-data/public/DEFAULT_GROUP/` 里只有七份 `-dev` dataId（只读 ls 现证）⇒ 生产那半的第一步不是排窗口，而是先定 prod 配置中心在哪（归用户/运维）。
   🔴 **续推轮的定性（02:0x 现读，`diagnose-redis-value.py`）**：这枚串是 `spring.data.redis.password`；它在 **dev 三枚 dataId 里被显式定义为空**（gateway L7 / portal L15 / admin L23 = EMPTY）⇒ **dev 运行时用的是「无口令」，仓库那行是被影子掉的死值**（现库级证据，不是推断）。
   ⇒ 已改：五处**纯文档副本**（四份 `config/*-dev.yaml` 的 redis `password` + `readonly-password`）按同文件既有约定改成 `CHANGE_ME`，重扫只剩 `readonly-url`/`readonly-username` 两行（URL 与用户名，非机密档，与这些副本里其它 datasource url/username 同形状 ⇒ 不动）。
   ⇒ **没改的两行是有理由的**：`mall-admin/application.yml:29`、`mall-portal/application.yml:43` 是**运行时工件**，而 `mall-{portal,admin,gateway}-prod.yaml` 在这台 nacos **读不到**（HTTPError 现证）⇒ prod 那侧该键有没有定义、会不会让这两行成为生效值，**本机判不了**。生产窗口执行 T-46 那一批时一并处理（判法 = 先看 prod dataId 是否有 `spring.data.redis.password`；有则这两行改 `${MALL_REDIS_PASSWORD}` 无默认值，无则先换值再收，都要重跑一次 admin/portal 的起服读数）。
3. 🔴 **共同的收口口径**：改副本 ≠ 改历史。上面这些串（含批235 会话外打过一次的 `jwt-secret-key`）都在 git 历史里，**唯一能作废旧明文的手段是换值**（T-15），而换值属用户/运维窗口，本单一律不借机做（§2 禁令）。
4. ✅ **已做（续推轮 02:0x）· mall-ai 的第四把**：`mall.ai.ticket.secret` 也收进环境变量（`MALL_AI_TICKET_SECRET`），dataId 由 784 → **693 字节**（md5 `4f010d04→0e1df9f1`，发布回执 true + 延迟 30 s 回读逐字节相等），本步回滚件 = `.qoder-tmp/b236/mall-ai-dev.yaml.before2`（原始那份 `.before` 未动）。
   必填性**照批70 原口径保持 False**（给了 ⇒ 票本地验签；不给 ⇒ `ticketSecretSet=N` 且服务照常起、票回源问 Java）⇒ 换的是通道不是性质，两向各有判据；`ENV_KEY_SOURCE` 的 dataId 反向守卫随之多一发参数化（pytest **489→491**）。
   ⚠️ 交叉验证两条：原始快照与现网那枚值逐字相等（md5 `07070b1d`、64 字符两处一致）；Java 侧**不读这把键**（`grep -rn "ticket.secret\|TicketSecret" mall-*/src/main` = 0 命中）⇒ 从 dataId 删它不影响网关/portal/admin 任何一条链路。
   删完后 `mall-ai-dev.yaml` 里剩的敏感形态只有 `langfuse.host` 与 `public-key`（主机与关联 id，非机密）。
