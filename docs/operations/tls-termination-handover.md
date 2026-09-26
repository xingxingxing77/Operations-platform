# TLS 终结与 CORS 口径 —— 登记与移交（批29 丙组 · 纸面件，零代码零配置）

**这份文件是什么**：把「今天全站跑 http、密码与凭据明文过网」这件事**从口头待办变成一张有落点、有判据、有回退点的移交单**。
**这份文件不是什么**：🔴 **不是开工单**。本批（批29 丙组）**一行代码、一份 yml、一条 Nacos 配置都没改**（用户 09-25 拍板 ⑥：TLS 属上线前移交件）。要执行的是用户与运维，执行时机是「第一次要对外提供真实服务之前」。

- 立项出处：`plan/08-任务卡.md` 卡·批29「丙 · 移交与登记」那条 + `plan/01` 批29 行的 ⑥⑦。
- 本文件 2026-09-26 17:0x 落档（会话：批29 丙组登记轮），下面每条现状都带 `文件:行号` 或一条命令的输出。

---

## 1. 现状（一手，逐条可查）

| # | 事实 | 出处 |
|---|---|---|
| 1 | **全仓零 TLS 配置**：`grep -rniE "ssl\|keystore"` 扫 `mall-*/src/main`（yml/properties/java/xml），命中的只有 ① JDBC url 里的 `useSSL=false`、② SpringDoc 里的 Apache LICENSE 链接 —— **没有一处 `server.ssl.*`、没有 keystore/truststore** | `mall-admin/src/main/resources/application.yml:12`、`mall-demo/.../application.yml:12`（`useSSL=false`） |
| 2 | 业务端口全是明文 http：网关 `8201` / portal `8085` / admin `8080` / search `8081` / auth `8401` / demo `8082` / monitor `8101` | 前五枚在各自 `src/main/resources/application.yml:2`（`server.port`）；⚠️ **monitor 不在第 2 行**，它的 `server:` 在 `mall-monitor/src/main/resources/application.yml:14`、`port: 8101` 在 `:15`（那份 `application-prod.yml` 全文只有 5 行，别去那儿找端口） |
| 3 | **携带凭据的端点全在 http 上**：注册、登录、取验证码、自助找回两步、改密 | `mall-portal/.../controller/UmsMemberController.java:38`（`/sso/register`）、`:49`（`/sso/login`）、`:80`（`/sso/getAuthCode`）、`:93`（`/sso/password/reset/request`）、`:104`（`/sso/password/reset/confirm`）、`:113`（`/sso/password/update`） |
| 4 | 🔴 **手机号是 GET query 参数** ⇒ 即使上了 https，它仍会进**服务端 access log、代理日志、浏览器历史** | `UmsMemberController.java:80-82`（`/getAuthCode?telephone=`） |
| 5 | token **走请求头不走 cookie**：`token-name: Authorization` + `is-read-cookie: false` + `is-read-header: true` ⇒ **没有 `Set-Cookie` 要补 `Secure`/`HttpOnly`**（这一半天生不在射程里）；但反过来说，`Authorization: <uuid>` 在 http 下就是**明文可窃的长期凭据**（`token-style: uuid`，窃取即可复用，直到过期） | `mall-admin/.../application.yml:96,104,106,110,112`、`mall-gateway/.../application.yml:135,143,145,149` |
| 6 | CORS 只放本机：`allowed-origin-patterns: http://localhost:*,http://127.0.0.1:*`，且配了 `allowCredentials` ⇒ yml 自己的注释就写着「生产在 Nacos 换成运营给的域名清单」 | `mall-gateway/.../application.yml:57-58` |
| 7 | 仓内**硬编码的 http 回显/回调地址**共六处（换 https 时要逐条跟着改，见 §5）：`mall-admin/.../application.yml:68`（OSS 回调 `http://localhost:8201/...`）、`:72`（MinIO endpoint `http://localhost:9000`）、`mall-portal/.../application.yml:71`（zipkin）与 `:191`（MinIO 9000）、`mall-gateway/.../application.yml:109`（zipkin 同址）、`mall-monitor/.../application-prod.yml:5`（nacos 8848） | 逐条 `grep -n "http://localhost"` 现证，行号即输出值 |
| 8 | 三个前端仓的 dev 口全是 `http://localhost:8201/...`；**admin 的 `.env.production` 已经预留 `https://admin-api.your-domain.com` 占位**，PC 的 `.env.production` 用 `CHANGE_ME`（缺配置就不许起，是刻意的 fail-loud） | `mall-app-web/.env` 第 7/10/13 行、`mall-admin-web/.env.development:2` 与 `.env.production:2`、`mall-agent-web/.env.development:2-3,8` 与 `.env.production:2-5` |
| 9 | 中间件那一段**不是明文裸奔**：六件 + zipkin 常驻云机，本机按**宿主端口同号**用**一条 SSH 隧道的八条 LocalForward** 连过去（3307/6380/5673/8848/9848/9200/27017 + 9411），云机侧容器**只绑 `127.0.0.1`** ⇒ `jdbc:mysql://localhost:3307/...` 那段其实走的是 ssh 加密通道 | `AGENTS.md` §3.9、`docs/operations/cloud-middleware.md` |
| 10 | ⚪ **`minio.public-endpoint` 目前是空值** ⇒ 回显沿用内网 `endpoint`（批30 N-10 的 dev 行为）；prod 要填的是**对外可达的媒体域名**，别填 localhost | `mall-admin/.../application.yml:73` 及其行内注释 |

## 2. 今天靠什么在挡，一旦对外会响的是哪几颗

**今天（dev 单机 / 白名单内）在挡的东西**：
1. 浏览器、JVM、中间件**同机或同隧道**，公网进不来（`AGENTS.md` §3.9；云机侧唯一对外防线是**云厂商安全组按 IP 白名单**，主机 `ufw` 九条全是 `Anywhere`）。
2. token 不落 cookie，所以不存在「cookie 被中间人顺手带走」这一型；但**头里的 uuid 与请求体里的口令一样是明文**。
3. 短信/支付宝三样凭据都没配（找回通道基线 `mall.sms.channel=disabled`、`alipay.refund.enabled=false`）⇒ 现在**没有真凭据可被窃**。

**一旦对外提供真实服务就响的三颗（按爆炸半径排）**：
- 🔴 **① 口令与一次性凭据明文过网**：`/sso/login`、`/sso/register`、`/sso/password/update`（`oldPassword`/`newPassword`）、`/sso/password/reset/confirm`（**`resetToken` 是 43 字符一次性凭据，TTL 900 s、试错 5 次作废** ⇒ 明文过网等于把「知道验证码/知道 resetToken」这道锁拆成「能听见就行」）。
- 🔴 **② `Authorization` uuid 可被窃听并复用**：窃取即得一个有效会话，直到超时；admin 侧同理（后台能改价、能退款 ⇒ 这颗连着钱）。
- **③ CORS 通配 + `allowCredentials`**：现在只放 `localhost`，一旦有人把它改成 `*`（或上线时图省事不改），任意站点可带凭证跨源读接口。**这条不需要 TLS 也会响，但换 https 时是最容易顺手改错的一处**。

⚪ 归因边界：以上**没有一条是今天可利用的缺陷**（都在 dev 单机口径内，且 ③ 现在是收紧的）。它们响的条件是「对外提供真实服务」，与 `T-51` 的复议时点是同一句话。

## 3. 终结点选型（三档，先摊开再推荐）

| 档 | 做法 | 优点 | 代价 / 风险 |
|---|---|---|---|
| **甲（推荐）** | **反向代理终结 TLS**（Nginx/Caddy/云 SLB 上传证书），后端服务**继续只听 http**，代理补 `X-Forwarded-Proto`；应用侧只改两件事：§5 那六处回显/回调地址 + 网关 CORS 域名清单 | 证书轮换、SNI、HTTP→HTTPS 跳转、OCSP 全在一处；🔴 **本仓零 Java 改动**，与「不引依赖、不改 yml 语义」的现状最不冲突 | 代理到后端那一段仍在内网明文 ⇒ 要与后端**不同机或同机 `127.0.0.1`**；一旦跨可用区/跨公网必须换乙 |
| 乙 | 代理终结 + **后端也上 TLS**（`server.ssl.*` 或 mTLS） | 端到端加密 | 🔴 **要改 yml + 发证书到四枚 JVM**（gateway/admin/portal/search）；mTLS 本仓**已经判过不做**（`docs/decisions.md` 内部凭据那条的收尾原话：「本轮也不引 mTLS 与网关签名」），要做属新决策、要重新立项 |
| 丙 | Spring Security / Tomcat 自带 `server.ssl.*`，不引代理 | 少一层组件 | 证书四份要各转、HTTP→HTTPS 跳转要每个服务自己做、CORS 与静态资源域名要跟四份配置对齐 ⇒ **运维面最宽，且和本仓「配置集中在 Nacos」的现状相反** |

🔴 **不做的两条，写清楚免得下次重议**：① 本批**不引**任何证书、不生成 keystore、不改一行 yml（移交件的定义就是不做）；② mTLS 与网关签名维持「不引」的判断（同 `docs/decisions.md` 那条），要翻案请先在 `docs/decisions.md` 追加一条 D（🔴 数号前先 `grep -n "^## D"`，本仓撞过 `D48` 重号）。

## 4. 上线前移交清单（执行归用户/运维；每步给判据与回退点）

> 顺序不能反：先证书、再代理跳转、再改前端 baseURL 与仓内回显、最后收 CORS。**「只上 https 但不改 §5 那六处」的结果是页面 mixed-content，浏览器照样把请求拦掉。**

| 步 | 动作 | 判据（要能当场看出来） | 回退点 |
|---|---|---|---|
| 1 | 域名与证书到位（云证书或 ACME），代理侧 443 上传私钥 | `openssl s_client -connect <域名>:443 -servername <域名> </dev/null` 出证书链，**`issuer`/`expire` 两行都要对**；`curl -sI https://<域名>/mall-portal/sso/info` 能到应用 | 撤 443 监听（证书与私钥留在运维侧，🔴 **不进仓、不进 Nacos、不进对话**） |
| 2 | 80 → 443 永久跳转（301/308，保留 path 与 query） | `curl -sI http://<域名>/mall-portal/sso/login` 回 `30[18]` 且 `Location` 是 `https://` 同路径 | 关掉跳转规则（后端不感知，零风险） |
| 3 | 代理透传 `X-Forwarded-Proto`，并把**网关 CORS** 从 `http://localhost:*` 换成运营的 https 域名清单（**Nacos 与仓库 yml 两处同改**，见 `docs/operations/runbook.md` 的发布约定） | 匿名 `curl -s https://<域名>/mall-portal/sso/info` 拿到的是本仓失败体（`code:401`）而不是 502；带 `Origin: https://<运营域>` 预检回 `Access-Control-Allow-Origin` **恰为该域**，带 `Origin: http://evil.example` **零 ACAO + 403**（阳性/阴性成对，缺一条等于没测） | CORS 是**一处配置**，改回原值即回退；🔴 别顺手把 `allowCredentials` 关了再开——它和通配是同一颗雷的两半 |
| 4 | 改前端三处 baseURL：`mall-app-web/.env*`、`mall-admin-web/.env*`（production 已是 `https://` 占位，换成真域）、`mall-agent-web/.env.production`（`CHANGE_ME` → 真域，🔴 **别顺手提交进仓**，按各前端仓自己的规矩提） | 各仓 `npm run build:h5`（app）/`npm run build`（admin）exit 0 且**产物 grep 得到 `https://<域名>`、grep 不到 `http://localhost:8201`**；🔴 vite 会吞模板错还 exit 0 ⇒ 必须 grep 输出里的 `error` | 换回 dev 的 `.env.development` 即可（dev 面全程不动） |
| 5 | 改 §1 表第 7 行那六处仓内 http 回显/回调 + MinIO 对外媒体域名（`minio.public-endpoint` 填 https 域名） | 真上传一张图 ⇒ 回显的 host 是**媒体域且是 https**；`GET` 那个回显 URL 能取到图；后台文件列表不出现 `http://localhost:9000` | 留空 `public-endpoint` 即回到「沿用内网 endpoint」的 dev 行为（批30 N-10 就是为这一步留的口子） |
| 6 |  zipkin / nacos / monitor 那几个 `http://localhost:*` 的内部地址 | 服务起得来且 `actuator/health` 相关项 UP；trace 还能上报（`/api/v2/traces` 查得到新 span） | 这些是**内网自连**，跨机才需要改；同机部署可保持 localhost（🔴 别为了「全绿」把它们也改成公网域名，那会把内网流量绕出公网） |
| 7 | 收尾：把 `/sso/getAuthCode` 的 `telephone` 从 query 挪进 POST body（🔴 **这条是行为变更 + 前端要跟着改，属另开一批**，不在 TLS 移交单里执行） | 服务端 access log / 代理日志里 grep 不到 11 位手机号；H5 与 PC 注册与找回仍跑通 | 单独一批单独可回退 |

⚠️ **第 7 步不要和 1~6 混做**：前面六步零代码改动，那一条要动契约与两个前端。混在一起的后果是「证书出问题」和「登录坏了」分不清归因。

## 5. 换 TLS 的爆炸半径（一处不漏的清单，逐条带出处）

| 位置 | 现在写的是什么 | 上线要改成 |
|---|---|---|
| `mall-admin/.../application.yml:68` | `aliyun.oss.callback: http://localhost:8201/mall-admin/aliyun/oss/callback` | 对外网关 https 同路径（回调发起方是外部服务，localhost 必错） |
| `mall-admin/.../application.yml:72` + `mall-portal/.../application.yml` 的 `minio.endpoint` | `http://localhost:9000` | 内网可留 localhost；🔴 回显出去的那份走 `minio.public-endpoint`（`:73`，现空） |
| `mall-portal/.../application.yml` 与 `mall-gateway/.../application.yml` 的 zipkin | `http://localhost:9411/api/v2/spans` | 同机留 localhost（内网自连，见 §4 第 6 步） |
| `mall-monitor/.../application-prod.yml` 的 nacos | `http://localhost:8848` | prod 口径按实际 nacos 址填 |
| `mall-gateway/.../application.yml:57-58` | `http://localhost:*,http://127.0.0.1:*` | 运营 https 域名清单（**两处同改**） |
| 三个前端仓 `.env*` | `http://localhost:8201/...`、`VITE_MEDIA_BASE=http://127.0.0.1:9000/mall/`、`VITE_MEDIA_LEGACY_PREFIX=http://localhost:9000/mall/` | 各自对外 https 址；PC 那份 `.env.production` 现在写的是 `CHANGE_ME`，**不许编真域名填进仓** |

## 6. 已接受的风险与复议时点

- **`T-51`（云机凭据/鉴权基线）已按用户 09-24 22:0x 终裁「不需要管了」标为已知并接受**，当时靠的是「中间件只绑 `127.0.0.1` + 安全组按 IP 白名单」两道，复议时点 = 这台机第一次对外提供真实服务之前。本文件**不重开这条**（细则见 `plan/05` 档 B 的 `T-51`）。
- 本文件管的是**另一颗**：对外之后「口令/凭据明文过网」这一类。🔴 它的复议时点与 `T-51` **同一句话但不同一件事** —— 只要还是 dev 单机 + 白名单，它不响；一旦要挂公网域名，§4 那七步就是前置。
- ⚪ 本轮（批29 丙组）**只登记，不执行**：零代码、零 yml、零 Nacos、零证书、零 DDL、零前端改动，因此也**不产生任何新的门禁/IT 读数**（门禁 150 / IT 合跑 132 的现值见 `AGENTS.md` §5-§6，本轮未重跑）。
