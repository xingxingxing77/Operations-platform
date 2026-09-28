# AGENTS.md — 给 AI 开发代理的开工须知（mall-dev）

**适用对象**：在 `E:\java-agent\mall-dev`（分支 `dev`）上干活的任何 coding agent（Trae / Qoder / Codex / Claude Code…）与人。
**一句话规矩**：**先读本文件 → 再读 `plan/README.md`（计划目录）→ 再读 `plan/automation-queue.md` 的状态头 → 领 `cursor` 指向的那一批**。不许凭记忆、上下文残片或 `docs/` 猜进度。
🔴 **提交一律只做本地 `git commit`，不许 `git push`**（推送由用户执行；本仓推 `master` 与 `dev` 两条分支，需成对）。

---

## 0. 🔴 分工与验证规则（2026-09-25 用户令 · 优先于下文所有「开发方自验」口径）

- **开发权只归 TraeWork**：只有 TraeWork 会话可以写代码（含改配置/测试/脚本）；**Qoder 会话只负责验证并给出验证结果，不许开发**。
- **验证要交出去**：TraeWork 不自行起服务做端到端/真点式验证；凡需要验证的（端到端、真点、IT 合跑、**凡用到 token / 登录态 / 凭据的验证**），交付时写成**验证单** ——「前置（要起什么）→ 步骤 → 预期读数（含阴性对照要求）」—— 交验证方（Qoder）执行并回报。
- 🔴 **凡「消耗 token」的执行类动作都交给验证方（用户 2026-09-25 追加规则）**：编译、`mvn -o test` 门禁、跑 IT、起服务、跑探针/脚本、读运行日志 —— **一律写进验证单交 Qoder 执行并回报**。开发方（TraeWork）只保留**开发产出**：读码、写码、改配置/测试代码、写文档/计划/**验证单本身**。验证红了 ⇒ 验证方回报读数，开发方据此修，修完再出下一份验证单。基线数字照旧要维护（验证方跑出的读数由开发方回写状态头）。**任何特例以用户当次指令为准**。
- 🔴 **09-27 起：后端代开发是常态授权，不再需要每轮取当次指令**（用户 09-27 令「你可以补后端缺失的内容，以后都可以做，现在继续推进」）。沿革：09-25 20:5x「允许你在这里完成 M4 之前的所有任务」（逐件）→ 09-26「你可以修改后端，都交给你开发」「先补后端，然后继续按计划推进」（当次）→ **09-27 常态化**。⇒ Qoder 会话可以直接写码 + 自跑门禁/IT/探针 + 回写基线；取证从 `logs/2026-09-26-前端交接轮-网关与购物车四条修复.md` 起往后每一批都带授权来源。
  ⚠️ **不变的那半**：§2 的门与禁令（任何 DDL、`git push`、停/重启 Docker 引擎、动别人容器与进程、碰 `pms_sku_stock` 98/102、改共享种子数据换判据绿、凭据入库/进对话）**一条不随授权放宽**；`plan3_entry: false` ⇒ M4 仍不开工。
- ⚪ 09-25 20:5x 那次逐件授权（批29/批30 段）作为沿革留档：取证 `logs/2026-09-25-批29甲组-会员改密与登录反枚举.md` 与本行之后的本地提交（哈希自己 `git log --oneline` 现查，别照抄别人的）。
- **开发时只起对应的 JVM 服务**：中间件已在云机（`ssh -fN mallcloud`，见 §3.9）⇒ 不起本机 Docker/中间件；用完把自己起的 JVM 停净。

---

## 1. 真值与优先级（冲突时按此顺序裁决）

| 层 | 是什么 | 用法 |
|---|---|---|
| 代码 + 实测读数 | 一手事实 | 任何结论要能落到 `文件:行号` 或一条命令的输出 |
| `plan/automation-queue.md` | **进度真值**：状态头 `mode`/`cursor`/`last_run`/`last_result`/`next_run_hint`/`verification_mode` | 只读**状态头那 ~130 行**（见 §4 上下文预算），别整文件读 |
| `plan/README.md` + `plan/0X-*.md` | 计划体系（v3.0 拆分：目录 + 6 份分计划 + 任务卡 `08`） | 按目录 §1 的读取顺序取**当前那一份** |
| `docs/`（进 git，可审） | 做完之后的**真实行为**、契约、决策、运维手册 | 改完要同步它，每条带证据 |
| `logs/`（进 git） | 过程：每批一份五段日志 | 收口必写，不等人催 |
| `../Plan-humun.md` | 人读投影 | 不承载判据，与上面冲突以上面为准 |
| `error/`（进 git） | 🔴 **2026-09-22 起不再新建或追加**（用户指令）。已有 26 份只读 | 欠账改记 `logs/` + 队列状态头 |

## 2. 禁令（越界一次就是事故，不是风格问题）

- ⛔ **任何 DDL**（`ALTER`/`CREATE INDEX`/建列）——需要改表结构的（如 `T-19` 那条虚拟列唯一索引）只出**纸面方案 + 回滚脚本**，执行权在用户/DBA。
- ⛔ `git push`、`git reset --hard`、`clean -fd`、`checkout -- `别人的改动、`--no-verify` 跳钩子。
- ⛔ 清洗 `pms_sku_stock` 的脏值 `lock_stock=-24`（sku 98）/ `-8`（sku 102）——它们是改前无守卫 SQL 的**一手证据**，靠只读对账接口暴露。
- ⛔ 借机执行已移交运维的 ~~`T-13`~~ / `T-15`（密钥轮换）/ `T-18`（队列 DLX，队列参数建后不可改）。🔴 **`T-13` 已由用户 2026-09-25 00:4x 撤销移交**：代码面（admin 登录守卫）批28 已实施（`mall-admin` 的 `AdminAuthWebConfig`，判据读数待验证方）；**端口绑定/防火墙那半仍在部署面**，不借机做。
- ⛔ 动别人的东西：`git add -A`/`.`（必须**逐文件**点名，工作区常年挂着别的会话的未提交行）、`plan/`、`logs/`、`error/` 里**历史行的旧路径与旧数字不改**（那是当时的事实）、`docs/decisions.md` 等共享台账**只做带唯一锚点的定点替换**、写新决策前 `grep -n "^## D"` 重新数号（撞过一次 `D48`）。
- ⛔ 停/重启 Docker 引擎、`docker system prune`、动非本项目的容器（`milk-tea-*`/`langfuse-*`/`codeharness-*`/原生 `erl`）。只停自己起的。
- ⛔ ~~ES↔DB 同步（排到批21 之前不许做）~~ ⇒ 🔴 **批58 更正：这条已随批21/批24 结掉，不再是 live 禁令**（乙案异步刷单文档 = D53/D54；失败账新表 `pms_es_sync_fail_log` 见 `docs/database/schema-changes.md` 第 8 行；成对写实测 110 含 nested/20 根，记在 `plan/07` 与 `docs/operations/cloud-middleware.md`）。**仍然禁的是"借机执行"**：任何同步类改动要单独成批、带判据，不许塞进别的事里顺手做。同一行其余两条照旧生效：`plan3_entry: false` ⇒ M4 AI 那条线不开工、**小程序（mp-weixin）已裁出范围**（不是暂缓：不排判据、不起微信 IDE、不补不删 `enableChunked` 分支）。
- ⛔ 支付宝三样凭据先不配、`alipay.refund.enabled` 保持 `false`（退款链路用 `local` 桩跑形状，读数一律标「通道未验」）。

## 3. 机器内存预算（16GB 是硬天花板，实测过炸点）

| 档 | 允许起 | 内存/耗时实测 | 收口必做 |
|---|---|---|---|
| **A 零服务** | 不起 Docker / JVM / node | 门禁 `mvn -o test` 14.7~22.7 s | 无需停 |
| **B 前端工装** | 只起 node（dev:h5 :5174 / admin :5173，两仓都**无 proxy**） | 构建 30~60 s | 停自己起的 node |
| **C IT 档（主力）** | **只起 Docker 引擎**，中间件由 Testcontainers 自起自收（ryuk） | 单 IT 类 33~46 s；三模块合跑 **3:18~9:21 min**（09-24 12:11 复跑 = 09:21，瓶颈是 admin 两类各等 ≈183 s 的 fork JVM 收尾，见 §5） | 合跑必带限内存 argLine（§5），不带会在容器起来前就 OOM；🔴 **IT 依赖本机 `mall-minio` 在位**（09-28 批60 现证：把它"归位"到 Exited 后 `MemberFileUploadIT` 以 `code:500 图片上传失败，请稍后重试` **伪装成测试失败** —— 服务端拒绝是对的、错在环境）⇒ 收口只停**自己起的** JVM/node，必需容器不停 |
| **D 服务档** | 4 容器（nacos/mysql/redis/rabbitmq）+ **≤2 枚 JVM** | 每枚 JVM 启动 30~45 s；🔴 3 枚 JVM 同时起就没法再打包（`mvn install` 会失败） | 按 `docs/operations/runbook.md` §3.1 停净（端口反查 PID → 确认 `StartTime` 在本轮内 → 才 `Stop-Process`），**并在日志写"留了什么在跑、PID、怎么重启"** |
| **E 全家档** | D + ES / MinIO / mall-search | **独占一批，不许挂第二件**（search 启动期强依赖 ES，还得 env 注入 `MALL_INTERNAL_TOKEN`） | 同 D |

- 端口/容器/口令的现状**看 `docs/operations/runbook.md`**（宿主端口与项目冲突、milk-tea 抢端口、原生 RabbitMQ 占 5672 等都在那），本文件不复制数字以免漂移。真实口令只在 Nacos / 环境变量 ⇒ **绝不写进文件、对话或提交信息**；仓库里出现的是 `CHANGE_ME` / `${SA_TOKEN_JWT_SECRET}` 这类无默认值占位，**别"好心补默认值"**（缺配置起不来是刻意的 fail-loud）。
- Docker Desktop 在 **`E:\Docker`**（不在 C 盘）。

## 3.9 🔴 运行时形态（2026-09-24 18:5x 起：E 线 E0~E5 已落地）

**中间件不再跑在本机。** 6 件（mysql / redis / rabbitmq / nacos / elasticsearch / mongo）+ 第 7 件 `zipkin`（2026-09-24 20:1x 加装）常驻一台云机，
本机只跑 JVM、前端和按需起的 Docker；访问方式是**一条 SSH 隧道**——
`~/.ssh/config` 里的 `mallcloud` 用**八条** `LocalForward` 按**宿主端口同号**转发（3307/6380/5673/8848/9848/9200/27017 + 9411），
所以 `config/` 与 `application*.yml` 里那 22 处 `localhost:<port>`（含 gateway:104 / portal:66 指向 `localhost:9411` 的 zipkin endpoint）**一行都没有改**。
MinIO 仍留在本机（prod 口径本来就是 OSS，MinIO 只是本机替身）。

- **开工第一条命令**：`ssh -fN mallcloud`（幂等；报 `Address already in use` 就说明隧道已经在跑，别重复起）。
  复证两条：`curl -s localhost:9200` 要回 JSON（`version.number = 8.12.0`）、`ssh mallcloud docker ps` 要见**七件** `(healthy)`。
  🔴 **改/重启这条隧道之前先 `tasklist | grep -i java`（不带 `/fi`！）确认没有别的会话在用**：带 `/fi` 的过滤器在本机会**假返回空**（20:1x 现证），
  我据此在人家 8 枚 JVM 连着的时候重启了隧道。自愈证据有（`actuator/health` 三项 UP + 上报恢复），但顺序是错的。
- ⚠️ **那台云机不是空机**：镜像自带**宝塔面板**（`BT-Panel:0.0.0.0:8888` 公网 TCP 可连、`nginx:80/888`、**原生 `mysqld:3306/33060`**）。
  中间件七件已只绑 `127.0.0.1` ⇒ 对外不通；面板那个口**不是我起的、也不许我停**（§2「只停自己起的」）⇒ 登记在 `plan/05` 档 B `T-51`，交回用户。

- 🔴 **隧道与本机旧中间件容器互斥**：本机 `docker start mall-mysql` 会因 **3307 已被 ssh 占着** 起不来
  （18:4x 做数据对账时就是「先停隧道 → 起本机 mysql → 用完停掉 → 复原隧道」）。
  确实要用本机那套旧容器，必须先杀隧道：**用 `tasklist | grep -i ssh.exe` 拿真 pid**（🔴 2026-09-24 20:1x 现证：`tasklist /fi "IMAGENAME eq ssh.exe"` 会**假返回空**，别拿它的空当证据）
  ——⚠️ `netstat` 报的 pid 可能是已死父进程的失效归属，按它杀会杀错或杀不掉（本会话栽过一次，误杀了正在服务的隧道）。
- 🔴 **本机 `mall-*` 那套旧容器的数据不再更新**，一切判据以**云机库**为准（云机库已与 dev 库逐表对齐，见下）。
- **IT 仍必须用本机 Docker**（Testcontainers 在「跑测试那台机器」上自起容器），`mvn -o test` 门禁零服务不受影响；
  ⛔ 不许把 IT 改去连云机库（`docs/testing.md:143`：共享 MySQL 做并发判据会互相污染）。
- **别在云机上出性能/并发/P99 读数**（u1 是共享算力池，有抖动）。
- 🔴 **出向流量预算 15 GB**：`入向免费、出向收费` ⇒ 往云机灌（镜像、SQL、代码、apt 装包）随便做；
  从云机取必须先压缩或在云机侧筛完只回读数；**⛔ 禁止 `docker save` 云机镜像回本机**（一趟 2.12 GB = 预算 14%）。
  计量口径：`ssh mallcloud cat /sys/class/net/eth0/statistics/tx_bytes`（字节数，除以 1048576 得 MB）。
  隧道侧已开 `Compression yes`：实测单次 API 请求出向从 29,730 字节降到 1,599 字节（**18.6 倍**）。
- 细节、判据与踩坑：`docs/operations/cloud-middleware.md`；本轮一手读数：`logs/2026-09-24-环境线E5-云机中间件宿主跑通与本机内存回收.md`；
  计划与批次沿革：`plan/07-环境线-中间件宿主外置与本机内存回收.md`。

## 4. Agent 上下文预算（这条最容易栽）

- **一次只做一批**。队列文件 1000+ 行、500KB 量级：只读**状态头**（`grep -n "^mode:\|^cursor:\|^last_run:\|^last_result:\|^next_run_hint:" plan/automation-queue.md` 拿到行号，读那 ~130 行）+ `plan/08-任务卡.md` 里对应那一张卡 + `plan/0X` 相关那一份分计划。**不要 `cat` 全文。**
- 台账/日志按行号片段读；探针脚本一律写到 `.qoder-tmp/*.py` 再跑（`python -c` 会把反引号和正则转义吃掉，本仓已踩 ≥4 次）。
- 大输出别吞进上下文：`mvn ... > .qoder-tmp/xxx.log 2>&1` 之后 `grep -E "Tests run:|BUILD|Total time" | tail`；Windows 控制台是 GBK，读日志用 `errors='replace'` 或设 `PYTHONIOENCODING=utf-8`。
- 汇报里的每个数字都要当场实测得到并带口径；来不及实测就写"估的"。

## 5. 命令模板（照抄，别自己发明）

```bash
# 默认门禁（不含 @Tag("integration") 的 IT；基线 **205** 条全绿 = common 32 + admin 22 + search 16 + portal **126** + gateway 9，09-28 03:1x 实跑 BUILD SUCCESS / 30.256 s（🔴 批53-1 新建 `SeckillWindowRelativeFixtureTest` +3 条 portal 判据；上一档 202 = portal 123，09-27 19:1x 实跑 24.610 s）（沿革：147→150 批30 P2；150→165 批31；165→166 批32；166→178 批33；178→185 批35 购物车状态列；185→193 批36 券门槛逐值比；193→198 批37 下单闸门；198→202 批38 满减选档同族（portal 119→123，+4 条 `CartFullReductionThresholdTest`）；取证 `logs/2026-09-27-满减选档同族截断-批38.md`））
mvn -o test

# IT：单类（把 -Dtest= 换成类名）
mvn -o -pl mall-portal test "-Dtest=PaymentCallbackIT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"

# IT 合跑（三模块，基线 150 = admin 21 + search 3 + portal 126；09-27 22:24:49~22:42:22 实跑 BUILD SUCCESS / **墙钟 17 分 33 秒** / F=E=skip=0，🔴 第二次现证 09-28 01:08:13~01:24:52 = 135 且 `Total time: 16:38 min`（同一枚代码、两法交叉相等），🔴 第三次现证 09-28 02:23:41~02:41:39 = **142**（P-20 落码当批收口前跑的那一枪，portal 111→118，增量唯一来源 = 新建的 `MemberProfileUpdateIT` 七发），🔴 第四次现证 09-28 16:2x~17:1x = **150**（25 枚类，portal 118→**126**；+8 分两笔不同归属 = 批60 未迁移形态负向夹具 `UnmigratedSchemaGuardIT` 5 条 + 另一会话批55 把 `OrderCalcAndIdempotencyIT` 8→11；第一枪那一发 `MemberFileUploadIT` 红是**环境因**（本机 MinIO 被停），起回后该类 3/3、portal 整体复跑 126 全绿）⇒ 成本按 **17~18 分钟** 记（四枪：17m33s / 16m38s / 18m00s / 17m58s），两法交叉：reactor 各模块汇总行与 surefire `TEST-*IT.xml` 逐类求和第四枪都 = 150（25 个类，🔴 XML 那法**先把 mtime cutoff 落盘再取集合**，否则会串进上一枪的报告；🔴 第五枪 09-28 18:5x~19:0x = 150 / 17:39 min，与第四枪逐字相同 ⇒ 数没漂、代码改动（批64 改了 RabbitMqConfig 主干）没减断言）；沿革 88→95 批28、95→115 批29 第三步、115→118→124 批30 P0、124→129 批30 P1、129→132 批30 P2、132→134 批33、134→135 批44（+1 = 批37 那条 `offShelfProductCannotBeOrdered`）、135→142 批54（+7 = `MemberProfileUpdateIT`）、142→150 批60（+8 = 负向夹具 5 + 另一会话批55 那 3）—— 取证 `logs/2026-09-28-批54-P20会员资料写口与七发IT与IT真数142.md`、`logs/2026-09-27-批44-IT合跑真数135与反向结论硬口径.md` 与 `logs/2026-09-27-三模块IT合跑真数与门禁复跑.md`；⚠️ **交叉核对脚本的日志路径以前是硬编码上一跑那份**（09-28 批54 先量出 135 vs 142 不相等才暴露），现已改成 `sys.argv[2]` 传参 ⇒ 复跑必带日志路径，别回去信"上次那个数"）—— 上面的 argLine 必须带
#   🔴 **合跑成本不是 60~90 分钟**（那句推算已被本轮现证推翻）：185~189 s 只有 admin 那 4 枚类（`EsSyncFailLogIT`/`MinioUploadEchoIT`/`ProductUpdateGuardIT`/`SkuDeleteGuardIT`，各自新建 Spring context），portal 的 17 个类多在 1.5~43 s ⇒ 拿最慢那几枚乘类数会把成本夸大三倍
#   🔴 **批53-1 已修 T-50，那条「23:50~23:59 不许跑合跑」的窗口限制撤销**：`SeckillConcurrencyIT.windowGate` 不再拿固定钟点当「未来场次」，
#      改成相对当前时刻取窗（未来窗 `[now+60s, 23:59:59]`、已收窗 `[00:00:00, now-15s]`）并**先证前置**。残余的表达能力边界只剩两段、且**报的是夹具原因不是产品**：`23:59:00~23:59:59`（`now+60s` 绕回零点）与 `00:00:00~00:00:15`（`now-15s` 绕回前一天）——撞上了前置断言当场红并写明「换个时刻重跑」；场次表那两列是 TIME 无日期（`document/sql/mall.sql:2002-2003`），这是表达能力边界不是缺陷。
mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=<同上>"
```
- 🔴 `-Dtest.excludedGroups=` 必须带 `test.` 前缀；门禁别用 `-q`（会把统计信息一起吞掉）。
- 改过 `mall-common` / `mall-mbg` ⇒ `mvn -o install -pl mall-common,mall-mbg` **必须排在下游 JVM 全部停掉之后**（Windows 换 jar 会让在跑的 JVM 懒加载 `ClassNotFoundException`，看着像代码坏了）。
- 所有 JVM 带 `-Dfile.encoding=UTF-8`（否则网关 401/403 响应体是 GBK 字节）。
- `MSYS_NO_PATHCONV=1` 只内联给单条 `curl`，**绝不能与 mvn 同条命令**（java 拿不到 classpath，报得像 OOM 但不是）。
- 前端：`npm run build:h5` 才是构建门（该仓 `npm run tsc` 本身是坏的）；🔴 vite 吞模板编译错还 `exit 0` ⇒ 必须 `grep` 输出里的 `error`；路由是 hash 模式。

## 6. 什么才叫"做完"（时间盒：动手 ≤40 分钟 / 含收口 ≤50 分钟，到点立刻收口不硬撑）

🔴 **2026-09-25 起：本节「实测 / 真点 / IT / 端到端」类动作按 §0 分工执行** —— 开发方（TraeWork）只跑免凭据自检；端到端、真点、**用到 token 的任何验证**写成「验证单」交验证方（Qoder）执行并回报，开发方不自行起服务验证。

每条判据都要：**先证明请求真发对了 / 前置真成立，再谈结果**。

1. **阳性对照**：反证类断言（"没生效/没删/没回滚"）不配正向对照就等于没测。
2. **变异证明**：新写的断言要把被测那处守卫摘掉/改坏重跑一次——**仍全绿说明断言恒真**。⚠️ 本仓两次现证：一条只断"值没变"的判据在摘掉 `@Transactional` 后照样全绿（因为"库里没动"与"这条链路压根没写进库"读出来一样）；一条"红了两处"的预期本身是错的（JUnit 一个方法在第一条断言就抛）。
3. **证据落盘**：报任何读数之前先 `ls -la` + 看 `target/surefire-reports/` 有没有对应报告文件。⚠️ 曾把一份**磁盘上不存在**的日志的读数当实测结果汇报过。
4. **三分法写进日志**：✅ 已实测（一手读数）｜🟡 已修未实测（并写"恢复后第一条命令"）｜⚪ 非代码问题。归因强度不得超过证据，收口时**敢降级自己上一轮写下的结论**。
5. **基线不回退**：门禁 **205**（沿革 99→106 批21、106→117 批25、117→120→136→147→150 批29~批30 P2、150→165→166→178 批31~批33、178→185 批35、185→193 批36、193→198 批37、198→202 批38；09-27 19:1x 复跑 BUILD SUCCESS / 24.610 s；🔴 09-28 02:44:18 批54 复跑仍 **202 / 27.836 s** ⇒ P-20 那七发只进 IT 档、单测档没动，202 不变是预期；🔴 09-28 03:1x 批53-1 复跑 **205 / 30.256 s**，增量唯一来源 = 新建 `SeckillWindowRelativeFixtureTest` 3 条（T-50 那套装窗规则的**不依赖墙钟**判据，三发变异 M1/M2/M3 各有牙：M1 摘未来窗 ⇒ 红 2 条、M2/M3 摘回绕检测 ⇒ 边界那条红），portal 123→126）/ IT 合跑 **150**（09-28 16:2x~17:1x 第四枪现证 = admin 21 + search 3 + portal 126，25 枚 IT 类，**墙钟 17:58**、portal 单模块复跑 03:19，F=E=skip=0，两法交叉 150=150、异常类 0；🔴 **同日 18:5x~19:0x 第五枪再现证 150 / 25 类 = 完全相同**（`BUILD SUCCESS / Total time 17:39 min`，cutoff 先落再取 XML，两法 150==150；这一枪的动机是校批61~64 的欠账，批64 改了主干代码 ⇒ 同批门禁复跑 205 / 21.218 s）；🔴 本批只动测试码与一处可见性 ⇒ 门禁没复跑、仍引 **205**；沿革 88→95→115→118→124→129→132→134→135→142（批54 +7 = `MemberProfileUpdateIT`，`portal 111→118`，24 类）→**150**（批60 +8 = 未迁移形态负向夹具 5 条 + 另一会话批55 的 3 条，`portal 118→126`，25 类）。🔴 上一档那句「期望 135 是推算」到批44 已变成读数 ⇒ **合跑每 3~4 批取一次真数，别让它回到推算状态**；批57~58 那笔欠账已由批60 这枪结清；批61~64 那笔已由批64 第五枪结清 ⇒ **下一枪校批65~68**）/ 前端 `npm run lint` 0 errors。新判据进来后数字只许涨，且涨了要写清为什么。
   ⚠️ **低内存档位**：本机提交可用只剩 ~2 GiB 时，把上面 argLine 的 `-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m` 换成 **`-Xmx448m -XX:MaxMetaspaceSize=224m -XX:ReservedCodeCacheSize=32m`**（09-26 现证：这档在单类、两模块、三模块合跑里都跑得动）；`-Xmx768m` 档在提交可用 1.6~2 GiB 时会 fork 不起来。🔴 `-Djdk.attach.allowAttachSelf=true` **一个都不能少**，漏了有 5 条 Mockito 用例假红。
6. 🔴 **反向结论进台账必须带实例身份**（09-27 立；代价现证：`PC-03` 一句 09-25 的「N-1~N-6 五条全部真 404」量在一枚比批30 更旧的实例上 ⇒ 前端五格 `VITE_FEAT_*` 白关两天、`plan/04` 乙档五行把**已交付功能**登记成缺口）。凡写「接口不存在 / 功能没做 / 库里没有这行 / 服务没起」，同一条里必须写量它的三时刻：**源码 mtime、`target/classes/*.class` mtime、进程 StartTime（+ PID）**；缺任一项就只能写成「这一枚实例里没有」，不许写成「后端没有」。同族两条：数元素个数不算渲染证据（要量 `naturalWidth`/`src`）、空匹配不证明任何事（要配阳性对照）。
   🔴 **09-27 批46 复验把这条细化成四档**（逐条读数在前端仓 `E:\java-agent\mall-agent-web\plan\04-后端缺口与待拍板.md` 末「批46 · 反向结论台账核」一节）：**源码级**（只依赖 revision ⇒ 写 commit 短 hash + 语句片段，不需要三时刻）｜**现库级**（写"哪一枚库"加同形状阳性对照；🔴 **种子 dump 的 grep 不算现库读数**）｜**运行时级**（三时刻缺一不可）｜**仓内级**（前端仓 grep，要同搜 `x` 与 `@x` 两种写法）。再补一条：**"没有 X" 先问 X 指哪一层工件**（后端口 / 后台页 / 前端组件）——本仓 `docs/decisions.md` 的 **D43 ①** 就是被这条抓出来的过期结论，更正记在 **D64**。

**收口六件套（缺一不算收口）**：① 队列状态头回写（`cursor` 前移、旧 `last_run`/`last_result` **改名存档**不覆盖）；② `logs/` 一份五段日志（真实 `date` 时间，`# 现象 / 排查过程 / 交付物 / 一手读数 / 三分法`）+ `logs/README.md` 索引行；③ 逐文件 `git add` 自己的改动 + 一条中文 conventional commit（**不 push**）；④ `docs/` 同步被改到的行为面（`docs/README.md` 是索引）；⑤ 环境停净 + 日志里写重启方式；⑥ 删 `plan/.automation.lock`（锁格式：`session/batch/taken/renewed/note`；>90 分钟不刷会被当僵尸锁抢走；🔴 上下文见底要交棒时**先删锁**再写交接）。

## 7. 开工第一条指令（粘给新会话的模板）

> 工作目录 `E:\java-agent\mall-dev`，分支 `dev`。先读 `AGENTS.md`，再读 `plan/README.md`、`plan/automation-queue.md` 的**状态头**、`plan/08-任务卡.md` 里 `cursor` 指向那一批的卡。**只做那一批**：遵守 §2 禁令、§3 内存档、§5 命令模板、§6 验收口径与六件套；`plan/.automation.lock` 先落锁再动手；**只本地提交，不 push**。做完按 §6 收口并把读数报我。

🔴 **分工照 §0**：TraeWork 会话才领批写码；**Qoder 会话只按验证单执行验证并回报结果** —— 不改代码、不领批、不提交。

## 8. 本机已知陷阱（省你几小时）

- WMI 查询会整体卡死（`platform.system()` / `Get-CimInstance` 可能永不返回）⇒ 内存读数用 `GlobalMemoryStatusEx`，诊断用 `faulthandler`/直连 socket。
- 起过 IDE（微信开发者工具 / Electron）后可能"能读写文件但起不了新进程"（fork EAGAIN）⇒ 安装/杀进程一律排在起 IDE 之前；起不了进程时改做**纯文件型**推进并留"恢复后第一条命令"，别空转硬试。
- PATH 上的 `node` 可能是旧版（缺 `node:zlib` 的 zstd 导出）⇒ 报奇怪的模块错误时先核对 `node -v` 与安装目录。
- 本机没有 `jq`；`grep -c` 在中文路径/多模式下会给假计数 ⇒ 判据脚本用 Python，并交叉验证。
- 看到 `@Scheduled`/`@Async`/`@Transactional` 先确认宿主类是不是 bean、注解在接口上还是实现上（本仓两次因此误判过："定时器不跑" 与 "update 无事务"）。
- 判据"全部没红 / 输出为空"时，第一动作是怀疑自己的工装（`git status` + 读回文件 + `wc -c` 日志），不是宣布通过。
- 🔴 **判 Docker 死活别用 `docker info --format "{{.Server.Version}}"`** —— `docker info` 的模板对象里没有 `.Server.Version` 这个字段，引擎**健康时它也照样报** `can't evaluate field Server in type system.dockerInfo`（09-26 16:2x 在 27.5.1 活着的时候现证）。有效的两条：`docker version --format '{{.Server.Version}}'` 或 `docker info | grep "Server Version"`；而「死没死」的真信号是 `error during connect ... open //./pipe/dockerDesktopLinuxEngine` 这一行**在不在**，别把它和上面那条模板错混成一锅（混了就永远判"起不来"）。
- ⚠️ IT 夹具里"一页装得下全量"的写法会被自家入参守卫挡：`RequestParamGuardInterceptor` 对 `pageSize` 上界是 **100**（`T-29`/D33 的已实测行为），发 `pageSize=500` 拿到的是 `code:404 pageSize 必须在 1~100 之间`。判据要比的是 `CommonPage` 的 `total`（与 pageSize 无关），把 pageSize 想到 500 是夹具错、不是守卫错。
