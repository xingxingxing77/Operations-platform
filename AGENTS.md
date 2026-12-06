# AGENTS.md — 给 AI 开发代理的开工须知（mall-dev）

**适用对象**：在 `E:\java-agent\mall-dev`（分支 `dev`）上干活的任何 coding agent（Trae / Qoder / Codex / Claude Code…）与人。
**一句话规矩**：**先读本文件 → 再读 `plan/README.md`（计划目录）→ 再读 `plan/automation-queue.md` 的状态头 → 领 `cursor` 指向的那一批**。不许凭记忆、上下文残片或 `docs/` 猜进度。
🔴 **提交一律只做本地 `git commit`，不许 `git push`**（推送由用户执行；本仓推 `master` 与 `dev` 两条分支，需成对）。

---

## 0. 🔴 分工规则（2026-09-29 17:0x 用户令翻面 · 优先于下文所有口径）

- **单一开发方模式：接手那棒会话自己开发 + 自己验证**，不再有「开发方 / 验证方」两方。用户令「现在由你接手本项目的计划开发，不需要使用 trae 开发，qoder 验证的模式了」⇒ **Qoder 会话领批写码、自跑门禁/IT/探针/端到端、并自己回写基线**，⛔ **不再产出「验证单」交给另一方执行**。
- ⛔ **但「执行者自己标绿」的门一点没松**：§6 的四条硬规矩（阳性对照 / 变异证明 / 证据落盘 / 三分法）就是为「写码的人和验码的人是同一个」量身设定的，⛔ 不许因为没人交叉就降低判据口径，也不许把 🟡「已修未实测」写成 ✅。
- 🟠 **沿革（当时都是真实规则，别当成笔误）**：09-25「开发权只归 TraeWork、Qoder 只验」+ 同日追加「凡消耗 token 的执行动作全交验证方」→ 09-26「你可以修改后端」（当次）→ 09-27「后端代开发常态化」→ 09-28 23:2x「代开发常态授权作废，回到只验不写」→ **09-29 17:0x 全面接手（现行）**。取证：`logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`、`plan/2026-09-29-会话交接-批70剩余半边与批71起点.md` §题注、本文件的历史版本。
- ⚠️ **不随分工翻面而放宽的东西**：§2 的门与禁令（`git push`、停/重启 Docker 引擎、动别人容器与进程、碰 `pms_sku_stock` 98/102、改共享种子数据换判据绿、凭据入库/进对话）**一条不动**。🔴 唯一被用户当面改过口径的是「任何 DDL」那半句 —— 10-11 起改为「**备份先行、四步硬序**」（决策 **D92**，见 §2 第一条），⛔ 别拿它推广成「数据库随便动」。
- **开发时按需起中间件**：中间件在**本机 `CommerceMind`**（`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d [服务名…]`，见 §3.9）⇒ 内存紧就只起干活要用的那几件；用完把自己起的 JVM 停净（容器是否停看下一棒是否还要用，收口写清留了什么）。🔴 **10-10 23:23 + 10-11 00:0x 两道用户令合成一条规矩**：compose 里七件全 `restart: "no"`（不随引擎自起，⛔ 别改回去），要用的时候 **agent 自己起、只起点名需要的那几件、用完把自己起的停净**；用户自己在面板起的容器不代停（要停先问）。细则与任务对照见 §3.9。

---

## 1. 真值与优先级（冲突时按此顺序裁决）

| 层 | 是什么 | 用法 |
|---|---|---|
| 代码 + 实测读数 | 一手事实 | 任何结论要能落到 `文件:行号` 或一条命令的输出 |
| `plan/automation-queue.md` | **进度真值**：状态头 `mode`/`cursor`/`last_run`/`last_result`/`next_run_hint`/`verification_mode` | 🔴 **09-29 卫生轮起：状态头只有 30 行**，一条命令取六把键 + 三条基线现值（见 §4）；`*_archived_*` 归档链已整体搬到 `plan/queue-archive-状态头.md`，**别在队列里新建归档键** |
| `plan/README.md` + `plan/0X-*.md` | 计划体系（v3.0 拆分：目录 + 6 份分计划 + 任务卡 `08`） | 按目录 §1 的读取顺序取**当前那一份** |
| 🔴 `方案/`（**2026-12-06 起新方案入口**） | 新方案：mall-ai 服务化等 | 开发前先读 `方案/README.md`；`plan/` 与 `Plan1/` 保留为历史台账/施工依据，**新方案不再往这两处新增** |
| `docs/`（进 git，可审） | 做完之后的**真实行为**、契约、决策、运维手册 | 改完要同步它，每条带证据 |
| `logs/`（进 git） | 🔴 **2026-10-16 起停写停读（用户令）**：⛔ 不再新建五段日志；各读链（本表 / §4 / §5 / §6、`Plan1/` 规则件、`plan/README.md`）已摘除它；历史文件原样不动（67+ 处引它当证据，未授权删除） | 过程证据改挂四落点：`Plan1/AUTOPILOT_STATE.md` §3 一手读数 + 队列 `cursor` 注记 + `docs/` + commit message；收口**六件套→五件套**（见 §6） |
| `../Plan-humun.md` | 人读投影 | 不承载判据，与上面冲突以上面为准 |
| `error/`（进 git） | 🔴 **2026-09-22 起不再新建或追加**（用户指令）。已有 26 份只读 | 欠账改记 队列状态头 + `Plan1/AUTOPILOT_STATE.md`（🔴 2026-10-16 起 `logs/` 停用，不再作落点） |

## 2. 禁令（越界一次就是事故，不是风格问题）

- ⛔→✅ **数据库操作（🔴 2026-10-11 用户当面改口径，见决策 **D92**）**：原「⛔ 任何 DDL —— 执行权在用户/DBA」现已下放给本会话，但**只在下述四步硬序内**有效：**① 当场新做备份（`document/sh/local-backup.sh`，exit 0 + 字节下限全过才叫备份）→ ② 只动本仓那枚库（本机 `cm-mysql` 的 `mall`；语句先登记进 `docs/database/schema-changes.md` 再发）→ ③ 两栏验证（`information_schema` 现证结构 + 逐表内容 md5/行数对备份 + 门禁/IT 不回退）→ ④ 三格全 ✅ 才删这次 DDL 的临时备份件（⛔ 当天 `daily/` 那份照旧保留 14 天）**。任一步不过 ⇒ **先用备份回滚**，回滚优先于继续修。⛔ 跨库、跨实例、动 `E:\java-agent\mall-dev` 之外的目录一律算越界（同一句授权的第二半：「只对 `E:\java-agent\mall-dev` 目录操作」）。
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
| **C IT 档（主力）** | **只起 Docker 引擎**，中间件由 Testcontainers 自起自收（ryuk） | 单 IT 类 33~46 s；🔴 **三模块合跑按 ~45 分钟记**（现值与逐枪读数只认队列 `baseline_it_combined` 与 `docs/testing.md` §1；本行旧数「3:18~9:21 min」是 09-24 12:11 那一刻类数还少时的读数 ⇒ 已过期，10-04 批138 复核时更正；🔴 **10-08 批236 再更正**：那一档写的「~30 分钟」也过期了 —— 53 枚类/269 条那一枪实测墙钟 **47:15**，见 `docs/testing.md` §70）；瓶颈仍是 admin 那几枚类各等 ≈183 s 的 fork JVM 收尾（见 §5） | 合跑必带限内存 argLine（§5），不带会在容器起来前就 OOM；🔴 **IT 依赖本机 `mall-minio` 在位**（09-28 批60 现证：把它"归位"到 Exited 后 `MemberFileUploadIT` 以 `code:500 图片上传失败，请稍后重试` **伪装成测试失败** —— 服务端拒绝是对的、错在环境）⇒ 收口只停**自己起的** JVM/node，必需容器不停 |
| **D 服务档** | 4 容器（nacos/mysql/redis/rabbitmq）+ **≤2 枚 JVM** | 每枚 JVM 启动 30~45 s；🔴 3 枚 JVM 同时起就没法再打包（`mvn install` 会失败） | 按 `docs/operations/runbook.md` §3.1 停净（端口反查 PID → 确认 `StartTime` 在本轮内 → 才 `Stop-Process`），**并在日志写"留了什么在跑、PID、怎么重启"** |
| **E 全家档** | D + ES / MinIO / mall-search | **独占一批，不许挂第二件**（search 启动期强依赖 ES，还得 env 注入 `MALL_INTERNAL_TOKEN`） | 同 D |

- 端口/容器/口令的现状**看 `docs/operations/runbook.md`**（宿主端口与项目冲突、milk-tea 抢端口、原生 RabbitMQ 占 5672 等都在那），本文件不复制数字以免漂移。真实口令只在 Nacos / 环境变量 ⇒ **绝不写进文件、对话或提交信息**；仓库里出现的是 `CHANGE_ME` / `${SA_TOKEN_JWT_SECRET}` 这类无默认值占位，**别"好心补默认值"**（缺配置起不来是刻意的 fail-loud）。
- Docker Desktop 在 **`E:\Docker`**（不在 C 盘）。

## 3.9 🔴 运行时形态（**2026-10-10 起：中间件回到本机，云机与 SSH 隧道已退役**）

**2026-11-24 用户令翻面：日常主库已改为 Windows 原生中间件，Docker `bk-*` 只在用户通知同步时启动。现行端口、启停、备份与恢复只看 `docs/operations/native-primary-docker-backup.md`；下面 `CommerceMind` 段保留为迁移前回滚历史，不要再把它当默认启动形态。**

**本机自有栈 = `CommerceMind`（Docker compose project）**，7 件：`cm-mysql` / `cm-redis` / `cm-rabbitmq` / `cm-nacos` / `cm-es` / `cm-mongo` / `cm-minio`。
宿主端口与 `config/` + `application*.yml` 里那 22 处 `localhost:<port>` **同号**（3307 / 6380 / 5673+15673 / 8848+9848+8850 / 9200 / 27017 / 9000+9001），所以**配置一行都不用改**。
🔴 **手动档 + 最小必要起停（10-10 23:23 用户令 + 10-11 00:0x 补充令，两条合成一条规矩）**：compose 里七件全部 `restart: "no"` ⇒ **不随 Docker 引擎自恢复**（用户不要"一开 Docker 就七件全起"）；而开发/测试要用的时候 **agent 自己起，但只起必须的那几件**（`... up -d mysql redis nacos` 这种点名式），**用完把自己起的停净**。四条口径：① ⛔ **别把"默认全起七件"当习惯**——按任务点最小集（纯 `mvn -o test` 一件都不用起；IT 只要引擎 + MinIO 在位；text2sql 要 mysql + 补好的 `ai_readonly`）；② 收口写清「谁起了什么、还剩什么在跑、怎么停」；③ **用户自己起的容器不代停**（那是他的手柄，停之前问一句）；④ ⛔ **别把 `restart` 改回 `unless-stopped`/`always`**；那份 compose 改动由用户持有、未提交（`git status` = `M document/docker/docker-compose-commerce-mind.yml`），⛔ 别替他点名提交。数据在卷不在容器：`commercemind_{mysql,es,mongo,nacos,rabbitmq,redis}-data` + 复用的 `mall-minio-data`，`stop` 不丢数据，⛔ `docker volume rm` 才是销毁。

```bash
# ⛔ 全起（默认别用这条；只在用户明说"整套起"或内存有余时用）
docker compose -f document/docker/docker-compose-commerce-mind.yml up -d
# ✅ 默认档 = 只起点名要用的那几件（最小必要集，用完 `stop` 掉自己起的这几件）
docker compose -f document/docker/docker-compose-commerce-mind.yml up -d mysql redis nacos
# 验收（⚠️ 按你**点名起的那几件**量；最小集下其余端口本就该是不通，别拿"11 口不全通"判成环境坏了）
python -c "import socket;print({p:('通' if socket.socket().connect_ex(('127.0.0.1',p))==0 else '不通') for p in (3307,6380,5673,15673,8848,9848,8850,9200,27017,9000,9001)})"
```

- 🔴 **判据口径（2026-10-10 翻面）**：**一切判据以本机库为准**（`cm-mysql` 的 `mall` 库）。上一版那句"以云机库为准"随云机下线作废。
- 🔴 **内存是这台机的第一约束**：七件常驻时容器实占 **≈2.7 GiB**（`cm-es` 1.03 GiB / `cm-nacos` 0.72 / `cm-mysql` 0.40 / `cm-minio` 0.25 / `cm-mongo` 0.16 / `cm-rabbitmq` 0.14 / `cm-redis` 0.005），实测**七件全起后宿主可用物理只剩 0.54 GB**（`GlobalMemoryStatusEx`）⇒ 要起 JVM 就先停不用的件（ES 最值钱）：`docker compose … stop elasticsearch`。
- 🔴 **JVM 起法**（两把钥匙缺一不可，缺了起不来是判据、不是环境坏）：
  `JASYPT_ENCRYPTOR_PASSWORD=$(cat .qoder-tmp/b235/master.key) mvn -o -pl mall-portal spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m -Dfile.encoding=UTF-8"`
  `mall-ai` 与其 `jobs/*` 另需四把 `MALL_AI_*`（dev 通道 `source .qoder-tmp/b236/ai-env.sh`）；两把钥匙的仓外备份在 `E:\_mall-secrets\`。
- ⚠️ **IT 档依赖本机 MinIO 在 9000 上在位**（批60 现证：缺位会让上传类 IT 以 `code:500` 伪装成测试失败）。现在由 `cm-minio` 提供（它复用旧卷 `mall-minio-data`，239 个对象在位）；旧的 `mall-minio` 容器已停。
- ⚠️ **数据重灌流程**（云机已下线，这是唯一的数据来源纪律）：`docker volume rm commercemind_mysql-data` → 起空库 → `docker exec -i cm-mysql … mysql -uroot mall < mall-<日期>.sql` → **`mysql < document/sql/upgrade-ai-readonly-user.sql`**（`mysqldump <库>` 不带用户/授权，漏这步 text2sql 读路径必挂）。
- **备份**：本机现在是唯一数据点 ⇒ 跑 `document/sh/local-backup.sh`（MySQL 全量 + Nacos 7 份 + Mongo mall-port + MinIO 对象 + ES 结构 → `H:\mall-cloud-backup\daily\<日期>\`，保留 14 天；每次跑往同目录 `backup.log` 追加一行 `ok/fail/skip`）。🔴 **批287 挂过一条每日计划任务 `MallDev-LocalBackup`，已于 10-11 01:4x 按用户令删除**（用户没有要这条自动化 ⇒ ⛔ agent 不要再自行挂回去；要挂由用户明说，命令在 `docs/operations/cloud-middleware.md` §17.2）。**脚本本身三处静默缺陷的修复保留**（停着的栈上旧版打"成功"并 `exit 0` = 一份看着像成功的空备份；`tar czf -` 那个 `-` 被 MSYS 换成盘符路径 ⇒ 0 字节产物却 [OK]；ES mapping 同天叠双份）⇒ 手工跑同样受益，且现在有 `backup.log` 一行可查。收口顺手跑一次照旧。
- ℹ️ **历史（别照做）**：2026-09-24 18:5x ~ 2026-10-10，中间件曾常驻一台云机、本机靠一条 `ssh -fN mallcloud` 的八口 `LocalForward` 隧道访问（`~/.ssh/config`）。**2026-10-10 云机下线，隧道退役**：`ssh mallcloud` 与那份 ssh config 不再需要；遇到任何文档里"开工第一条命令 = `ssh -fN mallcloud`"的写法，按本段口径无视。云机侧资产已全量回搬并留档：`H:\mall-cloud-backup\2026-10-10\`（含 MySQL/Nacos/Mongo/MQ/Redis/ES 与云机自己的历史备份），对账读数见 `docs/operations/cloud-middleware.md` §15。


## 4. Agent 上下文预算（这条最容易栽）

- 🔴 **驱动器形态（2026-10-11 用户令，决策 **D93**）**：**一批收口即开下一批，⛔ 不再按小时空转**。能连跑的驱动器只有**有排程能力的那个会话本身**（手工会话）；cron 拉起的执行会话**没有排程工具**（本仓现证累计 7 次），且它开出的第二棒再建会话会被策略拒（「不能继续创建嵌套会话」）⇒ 接力链**只能自续一棒**，不存在无头自循环。作业 `0c184a29` 因此改为**手动把手**（`enabled=false`、无时间槽，一次 `action=run` = 一批），⛔ 不许再 enable 成 `0 * * * *`，也不许把「作业没被 enable」报成「自动化坏了」。批次序列见 `plan/09` §5（十二批链）。
- **一次只做一批**。队列文件 1000+ 行、本轮起 625 KB（曾 1,183,049 bytes）：状态头**按锚点读、不按行数**——
  `grep -n "^mode:\|^cursor:\|^last_run:\|^last_result:\|^next_run_hint:\|^self_stop:\|^verification_mode:\|^baseline[a-z_]*:" plan/automation-queue.md`
  这七把键 + 三条 `baseline_*` 现值就是全部进度真值（卫生轮实测：原口径「只读 ~130 行」时状态头实际是 **330 行 / 432 KB**，
  且 `next_run_hint`（下一批做什么）根本在那 ~130 行之外 ⇒ 按原口径读等于**必读段读不到、必读段吞掉新会话三分之一上下文**）。
  🔴 归档链（每轮上一轮的 `cursor`/`last_run`/…）在 **`plan/queue-archive-状态头.md`**（append-only）；⛔ **收口不许在队列里把上一轮改名成 `*_archived_*` 留着** ——
  那一个动作产出了三类缺陷（键名 off-by-one 错位、丢冒号导致 `grep "^key:"` 读不到、重名键导致归档链不可寻址），协议去掉它缺陷类就没了。
  其余照旧：+ `plan/08-任务卡.md` 里对应那一张卡 + `plan/0X` 相关那一份分计划。**不要 `cat` 全文。**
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

# IT 合跑（三模块，基线 150 = admin 21 + search 3 + portal 126；09-27 22:24:49~22:42:22 实跑 BUILD SUCCESS / **墙钟 17 分 33 秒** / F=E=skip=0，🔴 第二次现证 09-28 01:08:13~01:24:52 = 135 且 `Total time: 16:38 min`（同一枚代码、两法交叉相等），🔴 第三次现证 09-28 02:23:41~02:41:39 = **142**（P-20 落码当批收口前跑的那一枪，portal 111→118，增量唯一来源 = 新建的 `MemberProfileUpdateIT` 七发），🔴 第四次现证 09-28 16:2x~17:1x = **150**（25 枚类，portal 118→**126**；+8 分两笔不同归属 = 批60 未迁移形态负向夹具 `UnmigratedSchemaGuardIT` 5 条 + 另一会话批55 把 `OrderCalcAndIdempotencyIT` 8→11；第一枪那一发 `MemberFileUploadIT` 红是**环境因**（本机 MinIO 被停），起回后该类 3/3、portal 整体复跑 126 全绿）⇒ 🔴 **2026-10-01 批99 更正：成本按 ~27 分钟记**（当日两枪：批82 = 27:25 / 批99 = 27:22；「17~18 分钟」是本文件更早的读数，已过期）；🔴 **2026-10-03 批126 实测 = 30:35 / 34 类（195 条）⇒ 按 ~30 分钟记**（四枪：17m33s / 16m38s / 18m00s / 17m58s），两法交叉：reactor 各模块汇总行与 surefire `TEST-*IT.xml` 逐类求和第四枪都 = 150（25 个类，🔴 XML 那法**先把 mtime cutoff 落盘再取集合**，否则会串进上一枪的报告；🔴 第五枪 09-28 18:5x~19:0x = 150 / 17:39 min，与第四枪逐字相同 ⇒ 数没漂、代码改动（批64 改了 RabbitMqConfig 主干）没减断言）；沿革 88→95 批28、95→115 批29 第三步、115→118→124 批30 P0、124→129 批30 P1、129→132 批30 P2、132→134 批33、134→135 批44（+1 = 批37 那条 `offShelfProductCannotBeOrdered`）、135→142 批54（+7 = `MemberProfileUpdateIT`）、142→150 批60（+8 = 负向夹具 5 + 另一会话批55 那 3）—— 取证 `logs/2026-09-28-批54-P20会员资料写口与七发IT与IT真数142.md`、`logs/2026-09-27-批44-IT合跑真数135与反向结论硬口径.md` 与 `logs/2026-09-27-三模块IT合跑真数与门禁复跑.md`；⚠️ **交叉核对脚本的日志路径以前是硬编码上一跑那份**（09-28 批54 先量出 135 vs 142 不相等才暴露），现已改成 `sys.argv[2]` 传参 ⇒ 复跑必带日志路径，别回去信"上次那个数"）—— 上面的 argLine 必须带
#   🔴 **合跑成本不是 60~90 分钟**（那句推算已被本轮现证推翻）：185~189 s 只有 admin 那 4 枚类（`EsSyncFailLogIT`/`MinioUploadEchoIT`/`ProductUpdateGuardIT`/`SkuDeleteGuardIT`，各自新建 Spring context），portal 的 17 个类多在 1.5~43 s ⇒ 拿最慢那几枚乘类数会把成本夸大三倍
#   🔴 **批53-1 已修 T-50，那条「23:50~23:59 不许跑合跑」的窗口限制撤销**：`SeckillConcurrencyIT.windowGate` 不再拿固定钟点当「未来场次」，
#      改成相对当前时刻取窗（未来窗 `[now+60s, 23:59:59]`、已收窗 `[00:00:00, now-15s]`）并**先证前置**。残余的表达能力边界只剩两段、且**报的是夹具原因不是产品**：`23:59:00~23:59:59`（`now+60s` 绕回零点）与 `00:00:00~00:00:15`（`now-15s` 绕回前一天）——撞上了前置断言当场红并写明「换个时刻重跑」；场次表那两列是 TIME 无日期（`document/sql/mall.sql:2002-2003`），这是表达能力边界不是缺陷。
mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=<同上>"
```
- 🔴 `-Dtest.excludedGroups=` 必须带 `test.` 前缀；门禁别用 `-q`（会把统计信息一起吞掉）。
- 改过 `mall-common` / `mall-mbg` ⇒ `mvn -o install -pl mall-common,mall-mbg` **必须排在下游 JVM 全部停掉之后**（Windows 换 jar 会让在跑的 JVM 懒加载 `ClassNotFoundException`，看着像代码坏了）。
- 所有 JVM 带 `-Dfile.encoding=UTF-8`（🔴 2026-10-01 批86 起，**网关 401/403 那一支已从代码面修掉**（P-34：`SaTokenConfig` 把 body 的非 ASCII 先转义成反斜杠-u，字节与平台编码无关），该参数对网关不再必需；其余舱面（日志文件等）仍按此纪律带上）。
- `MSYS_NO_PATHCONV=1` 只内联给单条 `curl`，**绝不能与 mvn 同条命令**（java 拿不到 classpath，报得像 OOM 但不是）。
- 前端：`npm run build:h5` 才是构建门（该仓 `npm run tsc` 本身是坏的）；🔴 vite 吞模板编译错还 `exit 0` ⇒ 必须 `grep` 输出里的 `error`；路由是 hash 模式。

## 6. 什么才叫"做完"（时间盒：动手 ≤40 分钟 / 含收口 ≤50 分钟，到点立刻收口不硬撑）

🔴 **2026-09-29 17:0x 起：本节由接手那棒会话自己执行**（§0 现行口径）—— 免凭据自检、端到端、真点、IT、用到 token 的验证**都由本会话跑并当场落盘读数**，不再写验证单交另一方。⛔ 正因为没有交叉方，本节四条硬规矩一条不许省；跑不完判据就老实标 🟡 并写"恢复后第一条命令"。

每条判据都要：**先证明请求真发对了 / 前置真成立，再谈结果**。

🔴 **测试配速（2026-11-23 用户拍板：按风险点菜，⛔ 不再每批全套仪式）**——四档：
① **每批必跑（有代码改动时）**：门禁 + `mall-ai` pytest + 静态闸（不启动程序、只查代码写法的自动检查），合计约 1~2 分钟；只改一侧就只跑那一侧的全量快速测试，另一侧照引；**纯台账/纯文档批零代码 ⇒ 不跑，写明"零代码"并照引基线**。
② **改到才跑**：SQL/DAO、HTTP 接口、新表/新接口/新事件 ⇒ 受影响的那一类 IT（单类约 40~50 秒）；没碰这些面就照引基线，不重跑。
③ **节点才跑**：三模块 IT 合跑（约 45~60 分钟/次）每 3~4 批或里程碑（阶段验收、发版前）取一次真数；活体（真实例上手工打枪）只在新表 DDL（D92 四步）、端到端验收、零写/禁动作承诺三类节点做。
④ **变异证明**（故意把被测守卫改坏，看测试会不会红）只对新写的**负向守卫**（零写、禁动作、权限、失败关闭）做一次；普通逻辑断言不重复变异（见第 2 条）。
止损指标：每层记「真问题/小时」；连续 10 批零真 catch 且耗时高的层，降频或删除——由台账读数决定，不靠习惯。
代价（明示）：跨模块回归可能晚 3~4 批才发现，由「改到哪测哪」+ 静态闸兜底；⛔ 不许把本配速当成跳过门禁/pytest/静态闸的借口。

1. **阳性对照**：反证类断言（"没生效/没删/没回滚"）不配正向对照就等于没测。
2. **变异证明**：新写的断言要把被测那处守卫摘掉/改坏重跑一次——**仍全绿说明断言恒真**。⚠️ 本仓两次现证：一条只断"值没变"的判据在摘掉 `@Transactional` 后照样全绿（因为"库里没动"与"这条链路压根没写进库"读出来一样）；一条"红了两处"的预期本身是错的（JUnit 一个方法在第一条断言就抛）。🔴 **2026-11-23 配速**：本条只对**新写的负向守卫**（零写/禁动作/权限/失败关闭）做一次；普通断言不重复变异（见本节「测试配速」④）。
3. **证据落盘**：报任何读数之前先 `ls -la` + 看 `target/surefire-reports/` 有没有对应报告文件。⚠️ 曾把一份**磁盘上不存在**的日志的读数当实测结果汇报过。
4. **三分法写进日志**：✅ 已实测（一手读数）｜🟡 已修未实测（并写"恢复后第一条命令"）｜⚪ 非代码问题。归因强度不得超过证据，收口时**敢降级自己上一轮写下的结论**。
5. **基线不回退**：门禁 **205**（沿革 99→106 批21、106→117 批25、117→120→136→147→150 批29~批30 P2、150→165→166→178 批31~批33、178→185 批35、185→193 批36、193→198 批37、198→202 批38；09-27 19:1x 复跑 BUILD SUCCESS / 24.610 s；🔴 09-28 02:44:18 批54 复跑仍 **202 / 27.836 s** ⇒ P-20 那七发只进 IT 档、单测档没动，202 不变是预期；🔴 09-28 03:1x 批53-1 复跑 **205 / 30.256 s**，增量唯一来源 = 新建 `SeckillWindowRelativeFixtureTest` 3 条（T-50 那套装窗规则的**不依赖墙钟**判据，三发变异 M1/M2/M3 各有牙：M1 摘未来窗 ⇒ 红 2 条、M2/M3 摘回绕检测 ⇒ 边界那条红），portal 123→126）/ IT 合跑 **150**（09-28 16:2x~17:1x 第四枪现证 = admin 21 + search 3 + portal 126，25 枚 IT 类，**墙钟 17:58**、portal 单模块复跑 03:19，F=E=skip=0，两法交叉 150=150、异常类 0；🔴 **同日 18:5x~19:0x 第五枪再现证 150 / 25 类 = 完全相同**（`BUILD SUCCESS / Total time 17:39 min`，cutoff 先落再取 XML，两法 150==150；这一枪的动机是校批61~64 的欠账，批64 改了主干代码 ⇒ 同批门禁复跑 205 / 21.218 s）；🔴 本批只动测试码与一处可见性 ⇒ 门禁没复跑、仍引 **205**；沿革 88→95→115→118→124→129→132→134→135→142（批54 +7 = `MemberProfileUpdateIT`，`portal 111→118`，24 类）→**150**（批60 +8 = 未迁移形态负向夹具 5 条 + 另一会话批55 的 3 条，`portal 118→126`，25 类）。🔴 上一档那句「期望 135 是推算」到批44 已变成读数 ⇒ **合跑每 3~4 批取一次真数，别让它回到推算状态**；批57~58 那笔欠账已由批60 这枪结清；批61~64 那笔已由批64 第五枪结清 ⇒ **下一枪校批65~68**）/ 前端 `npm run lint` 0 errors。🔴 **第三条基线（M4 那条线）以前在本文件零命中**：`mall-ai` 的 pytest，取法 =｜🔴 **2026-10-01 更正**：本行留的「门禁 **205** / IT 合跑 **150**」是 **09-28 那一刻**的读数，早已过期 —— 三条基线现值**只认队列** `baseline_gate` / `baseline_it_combined` / `baseline_mallai_pytest`（2026-10-01 16:3x 现读：**291 / 176 / 342**）。⛔ 别把这三个数抄回本文件（`plan/README` §3 同一口径：写进纪律文件的基线数值必然以「每批一次」的速度过期）。
   `mall-ai` 内 `.venv\Scripts\python.exe -m pytest -q`，现值只读队列 `baseline_mallai_pytest`（**本文件刻意不写它的数值** ——
   09-29 卫生轮内这一条自己漂了两次 116→119→125，凡把基线数值抄进纪律文件就必然以「每批一次」的速度过期；上面那两条历史数值属**沿革**，别再新增副本）。
   新判据进来后数字只许涨，且涨了要写清为什么。
   ⚠️ **低内存档位**：本机提交可用只剩 ~2 GiB 时，把上面 argLine 的 `-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m` 换成 **`-Xmx448m -XX:MaxMetaspaceSize=224m -XX:ReservedCodeCacheSize=32m`**（09-26 现证：这档在单类、两模块、三模块合跑里都跑得动）；`-Xmx768m` 档在提交可用 1.6~2 GiB 时会 fork 不起来。🔴 `-Djdk.attach.allowAttachSelf=true` **一个都不能少**，漏了有 5 条 Mockito 用例假红。
6. 🔴 **反向结论进台账必须带实例身份**（09-27 立；代价现证：`PC-03` 一句 09-25 的「N-1~N-6 五条全部真 404」量在一枚比批30 更旧的实例上 ⇒ 前端五格 `VITE_FEAT_*` 白关两天、`plan/04` 乙档五行把**已交付功能**登记成缺口）。凡写「接口不存在 / 功能没做 / 库里没有这行 / 服务没起」，同一条里必须写量它的三时刻：**源码 mtime、`target/classes/*.class` mtime、进程 StartTime（+ PID）**；缺任一项就只能写成「这一枚实例里没有」，不许写成「后端没有」。同族两条：数元素个数不算渲染证据（要量 `naturalWidth`/`src`）、空匹配不证明任何事（要配阳性对照）。
   🔴 **09-27 批46 复验把这条细化成四档**（逐条读数在前端仓 `E:\java-agent\mall-agent-web\plan\04-后端缺口与待拍板.md` 末「批46 · 反向结论台账核」一节）：**源码级**（只依赖 revision ⇒ 写 commit 短 hash + 语句片段，不需要三时刻）｜**现库级**（写"哪一枚库"加同形状阳性对照；🔴 **种子 dump 的 grep 不算现库读数**）｜**运行时级**（三时刻缺一不可）｜**仓内级**（前端仓 grep，要同搜 `x` 与 `@x` 两种写法）。再补一条：**"没有 X" 先问 X 指哪一层工件**（后端口 / 后台页 / 前端组件）——本仓 `docs/decisions.md` 的 **D43 ①** 就是被这条抓出来的过期结论，更正记在 **D64**。

**收口（🔴 2026-10-16 起为五件套：原六件套的 `logs/` 那件已废弃）**：① 队列状态头回写（`cursor` 前移；🔴 **09-29 卫生轮改协议**：上一轮的 `cursor`/`last_run`/`last_result`/`next_run_hint`/`mode`/`self_stop` **整行原文追加**进 `plan/queue-archive-状态头.md`，⛔ 不在队列里新建 `*_archived_*` 键——那是键名 off-by-one／丢冒号／重名三类台账缺陷的共同来源）；② 🔴 **2026-10-16 起废弃（用户令「`logs/` 不写不读」）**：原「`logs/` 一份五段日志 + `logs/README.md` 索引行」不再执行；过程证据改挂四落点（`Plan1/AUTOPILOT_STATE.md` §3 一手读数 + 队列 `cursor` 注记 + `docs/` + commit message）；③ 逐文件 `git add` 自己的改动 + 一条中文 conventional commit（**不 push**）；④ `docs/` 同步被改到的行为面（`docs/README.md` 是索引）；⑤ 环境停净 + 在 `Plan1/AUTOPILOT_STATE.md`/交接件里写重启方式；⑥ 删 `plan/.automation.lock`（锁格式：`session/batch/taken/renewed/note`；>90 分钟不刷会被当僵尸锁抢走；🔴 上下文见底要交棒时**先删锁**再写交接）。

## 7. 开工第一条指令（粘给新会话的模板）

> 工作目录 `E:\java-agent\mall-dev`，分支 `dev`。**中间件在本机 `CommerceMind`**（按需 `docker compose -f document/docker/docker-compose-commerce-mind.yml up -d <服务>`，见 §3.9；云机与隧道已于 2026-10-10 退役）。🔴 **手动档 + 最小必要起停**：那七件 `restart: "no"`、不随引擎自起 ⇒ 要用时**你自己起，但只起点名需要的那几件**，用完把**自己起的**停净（⛔ 默认别全起、⛔ 别改 `restart`、用户自己在面板起的先问再停）。先读 `AGENTS.md`，再读 `plan/README.md`、`plan/automation-queue.md` 的**状态头**、`plan/08-任务卡.md` 里 `cursor` 指向那一批的卡。**只做那一批**：遵守 §2 禁令、§3 内存档、§5 命令模板、§6 验收口径与六件套；`plan/.automation.lock` 先落锁再动手；**只本地提交，不 push**。做完按 §6 收口并把读数报我。

🔴 **分工照 §0（2026-09-29 起）**：接手那棒会话**既领批写码也自己验证**，不再有「Trae 写码 / Qoder 只验」的分工。粘模板那句「做完按 §6 收口并把读数报我」照旧。

## 8. 本机已知陷阱（省你几小时）

- WMI 查询会整体卡死（`platform.system()` / `Get-CimInstance` 可能永不返回）⇒ 内存读数用 `GlobalMemoryStatusEx`，诊断用 `faulthandler`/直连 socket。
- 起过 IDE（微信开发者工具 / Electron）后可能"能读写文件但起不了新进程"（fork EAGAIN）⇒ 安装/杀进程一律排在起 IDE 之前；起不了进程时改做**纯文件型**推进并留"恢复后第一条命令"，别空转硬试。
- PATH 上的 `node` 可能是旧版（缺 `node:zlib` 的 zstd 导出）⇒ 报奇怪的模块错误时先核对 `node -v` 与安装目录。
- 本机没有 `jq`；`grep -c` 在中文路径/多模式下会给假计数 ⇒ 判据脚本用 Python，并交叉验证。
- 看到 `@Scheduled`/`@Async`/`@Transactional` 先确认宿主类是不是 bean、注解在接口上还是实现上（本仓两次因此误判过："定时器不跑" 与 "update 无事务"）。
- 判据"全部没红 / 输出为空"时，第一动作是怀疑自己的工装（`git status` + 读回文件 + `wc -c` 日志），不是宣布通过。
- 🔴 **判 Docker 死活别用 `docker info --format "{{.Server.Version}}"`** —— `docker info` 的模板对象里没有 `.Server.Version` 这个字段，引擎**健康时它也照样报** `can't evaluate field Server in type system.dockerInfo`（09-26 16:2x 在 27.5.1 活着的时候现证）。有效的两条：`docker version --format '{{.Server.Version}}'` 或 `docker info | grep "Server Version"`；而「死没死」的真信号是 `error during connect ... open //./pipe/dockerDesktopLinuxEngine` 这一行**在不在**，别把它和上面那条模板错混成一锅（混了就永远判"起不来"）。
- ⚠️ IT 夹具里"一页装得下全量"的写法会被自家入参守卫挡：`RequestParamGuardInterceptor` 对 `pageSize` 上界是 **100**（`T-29`/D33 的已实测行为），发 `pageSize=500` 拿到的是 `code:404 pageSize 必须在 1~100 之间`。判据要比的是 `CommonPage` 的 `total`（与 pageSize 无关），把 pageSize 想到 500 是夹具错、不是守卫错。
- 🔴 **改过 `mall-mbg` / `mall-common` 却没 `install` ⇒ 不带 `-am` 的命令会命中真仓里的旧 jar（运行期 `NoSuchMethodError`，编译期看不出来）**（2026-10-04 批155 现证，代价一整枪 33 分钟的合跑）。
  §5 那条「改过 `mall-common`/`mall-mbg` ⇒ `mvn -o install -pl mall-common,mall-mbg`」原先只写了"下游 JVM 懒加载会 `ClassNotFoundException`"这一个理由；**第二个理由是同一件事的另一面**：§5 的三模块合跑命令是 `-pl mall-portal,mall-search,mall-admin`（**没有 `-am`**）⇒ 这三个模块的 `mall-mbg` 依赖从**真仓**解析，而**真仓不在 `~/.m2`**（本机 = `E:\apache-maven-3.9.9\repo`，由全局 `settings.xml` 指定；`mvn -o help:evaluate -Dexpression=settings.localRepository` 一条命令问出来）。
  ⇒ 症状：批152 给 `SmsCoupon` 加了 `discount`，`mall-mbg/target/classes` 是新的、编译也过，**只有运行期那一份是 10-02 的旧 jar** ⇒ 整个 admin 的 IT 以 `java.lang.NoSuchMethodError: 'void com.dev.mall.dto.SmsCouponParam.setDiscount(java.math.BigDecimal)'` 全红（**看着像代码坏了，其实是工件旧**）。
  ⇒ 判旧/判活一条命令：解开真仓 jar 后 `javap -p …/com/dev/mall/model/SmsCoupon.class | Select-String discount`（空 = 旧），或直接比 jar 的 `LastWriteTime` 与源码 mtime。
  ⇒ 纪律：**凡动过 `mall-mbg`/`mall-common`，跑任何不带 `-am` 的命令（尤其三模块合跑）之前先 install**；收口写读数时把它写进"环境"那一栏。
- 🔴 **Docker Desktop 的 Resource Saver 在本机"挂得起、醒不来"（2026-11-11 两次现证 + 日志铁证；用户已把空闲档 600s→1800s）**：cm 容器**全停净**后引擎空闲，idle 管理器自动 pause Linux VM（第一次停净后 **15 秒**就发起，日志 `Docker Desktop is pausing...`；第二次 pause 本身挂死 57.7s 超时 `context deadline exceeded`）⇒ 此后 docker daemon（192.168.65.7:2375）报 `no route to host`、**管道在而 API 全 500**，自动唤醒路径失灵，⛔ 不会自愈，只有重启 Docker Desktop 能恢复（实测各 ~20 秒，容器零损失）。识别（与上面那条模板错区分）：`docker version --format '{{.Server.Version}}'` **空输出** + API 报 `Internal Server Error` = 真半死；那条报 `can't evaluate field Server` = 引擎健康。日志证据：`%LOCALAPPDATA%\Docker\log\host\com.docker.backend.exe.log.*` 里 grep `PauseHDL` / `pausing VM`（⚠️ 日志持续滚动，档号内容会移位，要按时间戳全档原子扫；行首不一定是时间戳，用 search 别用 match）。
