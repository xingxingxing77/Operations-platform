# `T-46` 生产执行单（批237 递送件 · **照着打完 §5 的勾就算完**）

> **这份是什么**：`T-46`（Nacos 明文凭据 → Jasypt / 环境变量）在 **prod** 的执行件。
> dev 那一遍已于 2026-10-08 跑完并留全读数：进度与五步读数在 [`change-ticket-T46-nacos-plaintext.md`](change-ticket-T46-nacos-plaintext.md) 文首，
> 过程/踩坑/工装在 `logs/2026-10-08-批236-T46dev演练收尾.md`（含续推段、续推二）。**本单不重复读数，只给可执行步骤与判据。**
>
> ⛔ **执行者**：持有 prod 配置中心读写权限的人。**我方会话做不了**——不是没权限，是**这台云机上不存在 prod 配置**
> （现证见 §0.1）。⇒ 本单的用途是「你方拿到 prod 位置后可直接执行」，⛔ 不是等我去找。

---

## 0. 开工前置：Q1 已由开发方自答（**本项目当前没有 prod 环境**），Q2/Q3 由用户 2026-10-08 回复定档

> 🔴 **Q1 自答 = 「prod 配置中心在哪」这个问题现在没有答案，因为 prod 这一形态还不存在**。四条现证（2026-10-08 03:5x）：
> ① 云机 `mall-nacos` 的 `tenant-config-data/public/DEFAULT_GROUP/` 只读 ls = **只有七份 `-dev` dataId**；
> ② 本机与云机 `docker ps -a` = **没有任何在跑的 app 容器**（本机只有四个 `mall-{portal,admin,search,gateway}` 处于 `Exited (143) 4 weeks ago`，
>    那是 mall-swarm 遗留的旧容器，不是 prod）；
> ③ `document/docker/docker-compose-app.yml` 是**模板**（六枚 `image: mall/mall-*:1.0-SNAPSHOT`，里面**没有 `SPRING_PROFILES_ACTIVE`**）⇒ 从没在这两台上起过；
> ④ 🔴 **`application-prod.yml` 里 `server-addr` 写的是 `localhost:8848`，与 dev 指向同一台 nacos**（gateway/portal 两份现证同值）
>    ⇒ 将来真按 prod profile 起服务，它会去**同一台** nacos 找 `mall-*-prod.yaml`（不存在）⇒ 起不来或读到空配置。
>    **这一条是 prod 上线前必须先解决的架构问题**（prod 到底用哪台配置中心、dataId 怎么建），⛔ 不是加密这件事能替它答的。

| # | 事项 | 用户回复（2026-10-08）| 定档 |
|---|---|---|---|
| **Q2** | 主钥注入通道 + 本机两枚备份 / 四份明文回滚件的处置 | 「**不用管**」 | ⇒ **全部原地保留**：`.qoder-tmp/b235/master.key`、`E:\_mall-secrets\t46-jasypt-master.key`、`.qoder-tmp/b235|b236/*.before*` 一律不删；**复议触发点 = 真要部署 prod 或做值轮换（T-15）时**（届时要先把主钥收进正式保管位）。 |
| **Q3** | 是否与换值同批（加密 ≠ 作废） | 「**无偏好**」 | ⇒ **按推荐执行：只加密、不换值**。⇒ 已知并接受：旧明文仍在 git 历史与 Nacos 历史里可读；要作废只能换值，而换值属 `T-15` 窗口（⛔ 我方不借机做，§2 禁令）。 |

### 0.2 所以这份单现在算什么
它**不是**一张待执行的工单，而是**将来真的搭 prod 时照着做的参考件**（五步、五条硬规矩、八条收工判据都在 dev 现证过，形状不会过期）。
⇒ 触发条件写在 `next_run_hint` 里：**要上线 = 先答「prod 用哪台配置中心」（含 上面四证的 ④ 那个 localhost 冲突），再回到本单从 §1 开始跑**。

### 0.1 反向结论的身份（按 §6.6 四档里的「现库级 + 运行时级」写清）
「prod 配置不存在」= 云机那台 nacos 的 `public` 命名空间 + `DEFAULT_GROUP`，时刻 03:2x，取法只读 `docker exec ls`；
「无 prod 部署」= 本机与云机 `docker ps -a` 同刻现证 + compose 模板无 profile 行。⇒ 结论的边界是**这两台机器与这份仓库**，
如果 prod 其实跑在别处（我方看不到的环境），请把它的位置与凭据给出来，本单 §1~§5 可直接对它执行。
## 1. 代码侧其实已经就绪（不必等本单）

| 项 | 状态 | 说明 |
|---|---|---|
| 四枚 Java 的 jasypt 依赖 | ✅ **已在仓库** | `mall-{gateway,portal,admin,search}/pom.xml` 各带 `jasypt-spring-boot-starter:3.0.5`（gateway=批235，其余=批236）⇒ 随**下次发版**自然到 prod，不需要 prod 单独改代码 |
| 四枚 `application-dev.yml` 的 `refreshEnabled=false` | ✅ 已改 | ⚠️ 但 **`application-prod.yml` 四份仍是 `refreshEnabled=true`**（现证：gateway:11 / portal:11 / admin:11 / search:11）⇒ **必须与 prod 数据加密同一批改**（理由见 §4 规矩 4） |
| `mall-ai` 的四把环境变量 | ✅ 代码已就位 | `app/config.py` 的 `ENV_KEY_SOURCE`：`MALL_AI_LLM_API_KEY`、`MALL_AI_INTERNAL_TOKEN`（必填）+ `MALL_AI_LANGFUSE_SECRET_KEY`、`MALL_AI_TICKET_SECRET`（可选）⇒ prod 启动**与所有 `jobs/*`** 都要注入，缺必填 = 起不来（这是设计） |
| 工作树明文 | ✅ 已清零 | 批236 改 `config/` 副本 11 行、批237 改两枚 `application.yml` 的 redis 口令（现证：全仓跟踪文件命中 0 处）⇒ **历史里的旧值仍在**，那要 Q3 换值才作废 |

---

## 2. 五步（prod 版）

| 步 | 动作 | 命令 / 形状模板 | 判据（成功长什么样） | 回滚点 |
|---|---|---|---|---|
| **1** | 定主钥并落到 Q2 的通道 | 强随机 ≥32B（dev 用的是 64 hex 字符一枚）；**只进通道，不进仓库/Nacos/工单正文** | 各实例进程 env 里有它；`git grep`、Nacos 全文检索 = 零命中 | 无（没落地即无残留） |
| **2** | 挑 secret 面最小的一份做样板 | dev 用 `mall-gateway`（只有 1 条敏感值）；prod 先按 §3 盘完再挑 | **正向**：带主钥起服 ⇒ `Started ... in N s` + `/actuator/health` `db UP` + 一条只读功能探针与改前同形；**反证**：去掉主钥 ⇒ `APPLICATION FAILED TO START`（dev 现证触发层：gateway 在 `SaTokenConfig` 绑定、portal/admin 在 `spring.datasource.password` 绑定） | 重发该份快照 |
| **3** | 逐 dataId 改造 + 发布，**一次一份** | 每份：`§3 盘点 → 内存内加密 → decrypt 回读逐字节比对 → 发布 → sleep 30 → GET 回读 cmp` | 发布回执 `true`；**延迟回读逐字节相等**；该服务带钥起得来 + 功能读数不回退；`EncryptionOperationNotPossible/cannot decrypt` 计数 = 0 | 逐份独立：重发该份 `*.before` |
| **4** | `mall-ai` 半支：四把值出 dataId 改环境变量 | 删 `llm.api-key` / `internal.token` / `langfuse.secret-key` / `ticket.secret` 四行；注入四个 env | `/health` 的 `apiKeyLength` / `internalTokenLength` / `langfuseKeysSet` / `ticketSecretSet` **逐项与改前相等**；dataId 里 grep 这四键零命中；**变异**：摘必填 env ⇒ 起不来（uvicorn 退码 3）且点名缺哪把 | 把键发回 dataId（临时）+ 重启（⚠️ 会被反向守卫拒 ⇒ 回滚要**同时**摘掉代码守卫或先把 env 也给上，见 §4 规矩 5） |
| **5** | 全链复跑 | 单测档 + 一条真链（登录/下单任一） | 与改前**同形**（不求新功能）；dev 侧对照数：门禁 424 / IT 269 / pytest 491 | —— |

---

## 3. 先盘后动（prod 的敏感键清单是未知的，别照 dev 表抄）

dev 的教训就写在这里：**§1 那张 dev 表有四处与实况不符**（gateway 没有数据源段、portal 的 jdbc url 不含内嵌口令、
admin 的 `accessKey/secretKey` 在 `minio:` 段而不是短信段、redis 口令是空值）。⇒ prod 动手前**必须现读盘点**。

盘点纪律（三句话，都是 dev 现证过的坑）：
1. **只报键名/长度/md5，⛔ 值不进对话/工单/命令行**（批235 曾因"列键名"的脚本把整行含值打出来，导致该值轮换必要性升级）。
2. 解析按**第一个冒号**切值（批237 因手算键名长度多切一个字符，把口令发成了"多一个冒号"，回 1045 差点被写成"库里没这个账号"）。
3. 短值（<12 字符）的"明文残留"子串扫描**没有判据力**（dev 现证：4 字符值命中 6 处全是库名/用户名/vhost）⇒ 硬断言用「目标行已是 `ENC(`」。

---

## 4. 五条硬规矩（每条都是 dev 跑出来的，不是规范洁癖）

1. **加密器参数必须与 starter 默认对齐**：`PBEWITHHMACSHA512ANDAES_256` + `RandomIvGenerator` + base64。
   自造工具解得出、应用解不出 = 白干一场（dev 用 `.qoder-tmp/b235/EncryptHelper*` 对齐并 round-trip 自证）。
2. **带引号的值先剥引号再喂加密器**。YAML 解析会剥掉引号，而工具若喂"原始文本"就会把引号一起加密 ⇒
   解出来多一对引号 = **静默错值**（比 fail-loud 更坏）。dev 现证 15 处全部不带引号 ⇒ 侥幸没踩；prod 未知，**必查**。
3. **空值不要造 `ENC()` 空密文**（dev 的 redis `password:` 为空 ⇒ 跳过并写明）。
4. **`refreshEnabled` 必须与加密同批改 false**：nacos 运行时刷新会换入一枚**未过 jasypt 装饰**的新 PropertySource ⇒
   `ENC(...)` 字面量被**裸回**给应用（静默错值）。加密配置的变更走「发布 + 重启」，与 OPS-1「构造期取值必须重启」同纪律。
5. **反向守卫会让"把明文发回去"这种回滚失效**：`mall-ai` 的 `config.py` 见到那四把键在 dataId 里出现就**拒绝启动**（防误发明文）。
   ⇒ prod 若要回滚第 4 步，必须**同时**给回 env 或临时摘守卫，⛔ 别只发 dataId 就重启（那会把服务直接弄起不来，是设计不是故障）。

---

## 5. 收工判据（勾完才算完）

| # | 判据 | 通过形态 |
|---|---|---|
| 1 | 每份 dataId 都有 `*.before` 快照 + 发布前 `decrypt` 回读逐字节比对 | 每处 `BYTE-IDENTICAL`；改动行集合 == 目标行集合（不多不少） |
| 2 | 每份发布后**延迟回读**逐字节相等 | `byte_identical_to_after_file=True`（⛔ 发布后立刻读不可信） |
| 3 | 每个服务带主钥起得来 | `Started ... in N s`；`cannot decrypt` 计数 0；`ERROR` 计数 0 |
| 4 | 每个服务至少一条**功能**读数与改前同形 | 健康 `db UP` + 一条只读业务口 + 内部口三向 `401/200/401`（token 走内存，不打印） |
| 5 | fail-loud 反证**至少做一次真的** | 去主钥 ⇒ `APPLICATION FAILED TO START` + 端口从未监听；⛔ 不许从别的网关结论外推 |
| 6 | 可选性没被弄成必填 | `mall-ai` 摘 `MALL_AI_TICKET_SECRET`/`MALL_AI_LANGFUSE_SECRET_KEY` ⇒ 服务照常起、`…Set=N`（观测/能力降级，不是启动失败） |
| 7 | 测试档没被依赖改动打坏 | 单测档条数不回退 + 至少一枚吃 redis/登录的 IT 类跑绿（dev 对照：424 / 269 / 491） |
| 8 | 主钥与回滚件处置有归属 | 主钥在用户保管位；明文回滚件留到 Q3 换值完成还是当场删，**由用户写一句话定** |

---

## 6. 不在本单（越界就是事故）

- ⛔ `NACOS_AUTH_*`（compose 层，改它 = 容器 recreate；nacos v3 要三把 `NACOS_AUTH_*` 且 token 须合法 base64 解出 ≥32B —— 另案）
- ⛔ 任何 DDL（prod 库里那个 `ai_readonly` 只读用户要不要建、权限面照 dev 现证的两张视图，属 DBA 单：见 `dba-execution-package-*` 先例）
- ⛔ 值轮换（`T-15`；Q3 拍"加密+换值"才做，且要做「旧 token 全失效」那一格判据）
- ⛔ `aliyun.oss.*` 的**有效性**判据：dev 那两把是占位串，且 `OssConfig` 的 `new OSSClient(...)` **构造期不校验凭据**
  ⇒ dev 只能证到「值被真使用」这一层，**本批已把它证到**（2026-10-08 03:3x，ENC 实例 PID 25276 / `StartTime 03:35:36` / `Started in 11.676 s`）：
  `GET /aliyun/oss/policy` 匿名 = **401 缺少后台登录态**，带登录 token = **200**；回显的 `accessKeyId`（len=4、md5_8 `098f6bcd`）
  **与发前快照里那枚明文逐字相等**，`signature`（len=28）与 `policy`（len=188）非空 ⇒ 两把 ENC 值一个被回显、一个参与 HMAC 计算，**都在真用**。
  真有效性（阿里云是否接受这个签名）要 prod 真凭据 + 真 bucket ⇒ **prod 那一遍请补这条判据**：拿 `policy + signature + accessKeyId`
  按 **OSS 表单直传协议**（`POST //`  multipart 三件必带，⛔ **不要用 `OSSClient` 去"验证"**——那是另一条 API）打一次该 bucket 的 host，
  **空文件/占位字节即可**（别写真业务对象，避免在 prod 留测试数据），成功 = 两把都对；
  `InvalidAccessKeyId` ⇒ 指名是 id 那把错；`SignatureDoesNotMatch` ⇒ 指名是 secret 那把错。
  这条 dev **做不了**（dev 那两把是占位串），所以它是 prod 的必补判据，不是 dev 的欠账。
