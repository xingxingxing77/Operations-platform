# 批62 · OPS-1 那两件：①「search 要 env」是条假欠账（批20 就发了、口径没跟），③ 轮换实演练双向做完

**时间**：2026-09-28 18:0x~18:2x（探针产物 mtime 现证：发布 `18:13:11`、三枚实例日志 `18:15:00` / `18:16:12` / `18:17:20`；`date` 现证 18:21:16）
**档**：D 服务档 —— 中间件全在云机（隧道 `localhost:3307/6380/8848/9200` 在位），本机只起 **1 枚** JVM（`mall-search`，8081），起了三发（换值前后各一次 + 复原一次）
**授权来源**：用户 09-28 令「`T-13` 端口那半、支付宝凭据、短信凭据 三件暂时不办，**其余都按推荐做**」；Nacos 配置改动的免请示授权 = **D50**
🔴 **红线**：零 DDL；口令值全程只在内存变量与云端 `/root/b62`（0600，用完 `rm -rf` 并 root 复证 `No such file`），**不进对话、不进文件、不进提交信息**

---

## 1. 现象

`plan/05` 的 OPS-1 行一直挂着「① `MALL_INTERNAL_TOKEN` 发布进 `mall-search-dev.yaml` —— 该 dataId 不在已授权 7 组内，**我没写**」，`docs/operations/runbook.md:55` 与 `:150`、`mall-search/src/main/resources/application.yml:52-54` 三处也都写着「起 `mall-search` **必须**先注 env，不给值按设计起不来」。

开工第一件事是把 Nacos 里那四枚 dataId 拉下来看结构（值掩掉只打键名）——**结果 `mall-search-dev.yaml` 第 16-18 行就是 `mall: internal: token:`**（417 字节、md5 `72e4862003f8`）。也就是说①这件事**早就做完了**：`logs/2026-09-24-批20-发布mall-search-dev的internal-token.md` 就是那一次发布的工单（D22 四条硬条件逐条走过），**只是没人回头翻面那三处口径** ⇒ 一条假欠账挂了四天。

## 2. 排查过程

①「已完成」不能只靠看见配置里有这行就宣布——那可能是另一枚值、也可能服务压根没吃它。所以按 §6 的口径补两层：

1. **跨服务同值**：三枚 dataId（search/portal/admin）的 `token:` 行取 md5 比对 ⇒ 全 = `c921a21afc39`（同一个值，不是各写各的）。
2. **运行时真吃**：`env -u MALL_INTERNAL_TOKEN -u SA_TOKEN_JWT_SECRET mvn -o -pl mall-search spring-boot:run`（本会话 `env | grep -c` 先证两枚 env 都不存在）⇒ **起来了**，`Started MallSearchApplication in 12.59 seconds`（PID 33408，18:10:56）⇒ 「必须注 env」这句不再成立。
3. 守卫真在工作：同一 URL 同一方法、只换请求头打三格（见 §4）。

然后做 ③ 的实演练：生成一枚 64 字符强随机值（云端 `openssl rand -hex 32`）⇒ 发布进三枚 dataId ⇒ **不重启**测一次 ⇒ 重启再测一次 ⇒ 复原 ⇒ 再重启测一次。

## 3. 交付物

| # | 落点 | 内容 |
|---|---|---|
| 1 | `docs/operations/runbook.md:55` | 那句「但 `mall-search` 是例外，仍要 env」划线翻面成实况（批20 发布 + 批62 零 env 实测），**旧的 09-22 读数照原样留着**（那是当时那枚 dataId 的事实） |
| 2 | `docs/operations/runbook.md:150` | 同一条表格里「必须先给 `MALL_INTERNAL_TOKEN`（它的 dataId 里没有该键）」补批62 翻面 |
| 3 | `mall-search/src/main/resources/application.yml:52-54` | 注释块改成实况：真值由 Nacos 下发、不必注 env、**但它不是 `@RefreshScope`**；`token: ${MALL_INTERNAL_TOKEN}` 那一行**一个字没动**（保留 fail-loud 层） |
| 4 | `docs/operations/runbook.md` §1 末 | 新增两条轮换判据纪律（本批现证）：① 发布回执 `true` **不等于**立刻能读回新值；② 判据要么隔 N 秒重读、要么从**服务侧行为**取，别拿"紧接的 GET 读到旧值"当发布失败 |
| 5 | `plan/05` OPS-1 行 / `plan/01` 批62 追加段 / 队列四键 / `logs/README.md` | ①勾账（假欠账结案）、③标完成并带读数 |
| 6 | 工装 `.qoder-tmp/b62-{nacos-read,publish,restore,recheck,j3b,j5,guard}.sh` + `b62-search-{1,2,3}.log` + `b62-publish.out` | 复跑姿势；脚本里不含任何口令值（值只进变量） |

## 4. 一手读数

**①结案三件**：`mall-search-dev.yaml` = 417 字节 / md5 `72e4862003f8` / 第 16-18 行 `mall:` → `  internal:` → `    token: <64 字符>`；三枚 dataId 的 token 行 md5 一致 = `c921a21afc39`；零 env 启动 = `Started MallSearchApplication in 12.59 seconds`（PID 33408，18:10:56；`Tomcat started on port 8081`）。

**守卫三格（实例 A，`POST /internal/esProduct/delete/999999999`）**

| 格 | 请求头 | HTTP | 响应体 |
|---|---|---|---|
| A | 无 | **401** | `{"code":401,"message":"缺少内部凭据","data":null}` |
| B | 错值 | **401** | `{"code":401,"message":"内部凭据无效","data":null}` |
| C | 正确值（从 Nacos 现取，长度 64） | **200** | `{"code":200,"message":"操作成功","data":null}` |

C 格与 A/B 是**同一个 URL、同一个 POST、只换那一个头** ⇒ 这一格就是变异proof（不需要再摘码重跑；摘了只会多花一次重启）。

**③ 双向翻转（这是本批真正要的读数）**

| 阶段 | 实例（PID / StartTime） | 旧值 | 新值 | 判读 |
|---|---|---|---|---|
| 发布前 | A `33408` / 18:10:43 | **200** | — | 基线 |
| 发布新值到三枚 dataId，**不重启** | A `33408` / 18:10:43 | **200** | **401** | 🔴 **改了 Nacos 不重启 = 等于没换**（拦截器构造期取值，非 `@RefreshScope`） |
| 重启 | B `33036` / 18:15:29（Started 18:15:41 / 11.333 s） | **401** | **200** | 重启才吃新值 ⇒ 与上一行构成**双向**证据，不是单边的"看起来生效" |
| 复原 + 重启 | C `22636` / 18:16:43 | **200** | **401** | 环境回到原样（试验值当场作废） |

**发布回读的坑（新纪律的出处）**：三条 `POST` 全回 `resp=true`，但同一条脚本里紧接着的 `GET` 回读——search 与 portal 的整文件 md5 **仍等于改前**（`72e4862003f8` / `7a8da512c85a`），只有最后发的 admin 等于新值（`5f812039694e`）。隔 2~3 分钟重读 ⇒ **三份全等于我发的新内容**（`f8445edc3c0b` / `f26bf4a24681` / `5f812039694e`）。⇒ 结论是「**读后写陈旧**」而不是「写入丢失」；判据必须延后取或从服务侧取。复原阶段就照这条做：发完 `sleep 12` 再读，三份 md5 与改前**逐字相等**。

**调用方侧（admin 的 Feign 发送端）**：源码级现证 `mall-admin/src/main/java/com/dev/mall/feign/PortalRefundFeignConfig.java:22` 与 `SearchIndexFeignConfig.java:22` 都是 `@Bean internalTokenRequestInterceptor(@Value("${mall.internal.token}") String internalToken)` ⇒ 同一套构造期绑定、同样没有 `@RefreshScope` ⇒ **推定同样"不重启不生效"**。⚪ 本批**没起 admin 实测这一侧**（16GB 下 D 档只留一枚 JVM 更稳，且 provider 侧已双向证明），要补的话一条命令：起 admin ⇒ 后台点一次「发起退款/同步」⇒ 在只改 Nacos 不重启的状态下应出现 Feign 401。

**成本**：`mall-search` 启动 12.59 s / 11.333 s；三发起停合计墙钟约 7 分钟；Nacos 发布 6 次（3 换 + 3 复原）。

**门禁复跑（本批改了两处文件，所以量两把分清先后）**：`mvn -o test` 第一把在**改 yml 注释之前**跑 = `BUILD SUCCESS / Total time 22.435 s`（`.qoder-tmp/b62-gate.log`）；台账与 yml 注释落完之后**再跑第二把 = `BUILD SUCCESS / Total time 28.389 s`**（`.qoder-tmp/b62-gate-2.log`），逐模块汇总行 `32 + 22 + 16 + 126 + 9` = **205**、F=E=S=**0**（解析工装 `.qoder-tmp/b62-parse-gate.py`，只取模块级汇总行、不把逐类行一起加）⇒ **基线不回退**。另加一条 YAML 自检：`yaml.safe_load` 解析 `mall-search/src/main/resources/application.yml` 通过，`mall.internal.token` 仍是 `${MALL_…}` 占位符形态 ⇒ 注释改动没弄坏那份配置（CRLF 行尾也保持原样：改前 `CR=100`、改后 `CR=100`）。IT 未跑（零 Java 逻辑改动）⇒ 仍引 **150 / 25 类**。

## 5. 三分法

- ✅ **已实测**：①的结案三件、守卫三格、③的双向翻转（含实例身份 PID + StartTime + 启动耗时）、复原的逐字 md5 相等、"回执 true 但立刻读回旧值"这一条（现证两次：第一次读到旧、延后读到新）。
- 🟡 **已推定未实测**：调用方（admin/portal Feign）侧的同一惰性——只有源码级证据（两处 `:22`），复跑命令写在 §4 末。
- 🔴 **我自己两处程序错，都记下来**：
  1. **停进程用了 `Stop-Process -Name java`（按映像名）** —— 违反本仓「按 PID 杀」的纪律。这次侥幸无害：停之前先列过 `java` 只有两枚（`25036`/`22636`，`StartTime` 都是本轮 18:16:3x/4x），且机器上没有别人的 JVM。但**正确顺序是先按 PID 停**，先列再按名字杀等于把安全性押在"恰好没人同时在跑"上。
  2. **ES 判据用错索引名**：拿 `pms_product` 去 `_count` 得 `index_not_found_exception`，`_cat/indices` 现证真名是 **`pms`（110 docs）**。差点把"索引不存在"写成结论——那是工装错不是环境错。（那发 `delete/999999999` 本来也不会命中任何文档，不构成数据风险。）
- 🔴 **又一条自报：我把队列状态头写坏过一次（`last_result` 键丢了前缀）** —— `rotate()` 的新行必须自带键名，我给 `cursor`/`last_run`/`next_run_hint` 三条都写了 `key: value`，唯独 `last_result` 那条只传了正文 ⇒ 落盘后**这个键在状态头里直接消失**，正文变成一条裸行。发现方式不是看 diff，是接着做下一处替换时 `startswith(`last_result:`)` 命中 0 才暴露 ⇒ **补上前缀后重新数六个键（`cursor`/`last_run`/`last_result`/`next_run_hint`/`baseline_gate`/`baseline_it_combined` 各恰好 1 条活键）**才算修完。🔴 纪律：**轮换状态键之后必须当场数一遍活键是否存在**，别信"脚本打了 ROTATED 就是写对了"。该缺陷从发现到修好都在同一轮内，未提交过任何坏版本。
- ⚪ **凭据面两条，一条自报一条清账**：
  1. `.qoder-tmp/` 里躺着 **3 份含真值的 dataId 快照**（`nacos-search-dev.new` 09-24 01:46、`nacos-snap/mall-{admin,portal}-dev.yaml.after` 09-22 15:10）—— 那是**前两轮 OPS 发布的输入件**，`grep` 全仓**无任何台账引用**、`.gitignore:18` 内从未入库。本批已 `rm` 并复扫「`token: <64hex>`」形态 **0 命中**，同时证明云端 `/root/b62` root 视角 `No such file`。⚠️ 残留事实：Nacos 里那枚值继续用是对的，**作废它的与否归用户**（这些文件在 `.gitignore` 内、没进过任何提交，但本机磁盘上存在过）。
  2. 另有 5 份老 `mvn` 运行日志含 JWT 会话串（`.qoder-tmp/admin2.log` 等），**被台账点名的我没动**，只登记路径；要清的话需要先核引用。
- 🔴 **账面更正（本批最有价值的一句）**：`plan/05` 那条「① 我没写、等范围」是**假欠账**——事情 09-24 批20 就做完了，缺的只是三处口径没翻面。⇒ 今后领这类"等外部授权"的格子，**先拉一次现值再认领**（一次 `curl` 的成本，抵四天挂着一条不存在的待办）。
- ⚪ **环境留档**：本批起的三枚 `mall-search` 全部停净（`Get-Process java` 计数 0、`netstat` 8081 无监听）；Docker 引擎、本机 `mall-minio`、云机七件按 §3.9 留在位；隧道未动。门禁 **已复跑 = 205 / BUILD SUCCESS / 22.435 s**（见 §4 末，`.qoder-tmp/b62-gate.log`）；IT 未跑（零 Java 改动）⇒ 仍引 **150 / 25 类**。`token: ${MALL_INTERNAL_TOKEN}` 那一行**一个字没动**（fail-loud 层保留），改动只有它上面三行注释。
