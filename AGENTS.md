# AGENTS.md — 给 AI 开发代理的开工须知（mall-dev）

**适用对象**：在 `E:\java-agent\mall-dev`（分支 `dev`）上干活的任何 coding agent（Trae / Qoder / Codex / Claude Code…）与人。
**一句话规矩**：**先读本文件 → 再读 `方案/README.md` → 再读 `方案/01-统一任务栏.md`（当前指针与判据）→ 只做当前指针那一项**。不许凭记忆、上下文残片或 `docs/` 猜进度。
🔴 **推送规则（2026-12-25 用户令更新，取代原「只本地提交不许 push」）**：AI 在本地 `git commit` 后直接 `git push` 推送（功能分支可推送并开合并请求；`dev` 与 `master` 为受保护分支，禁止直接推送与强推，只能经合并请求且 CI 全绿后进入，合并由本会话通过 GitHub 接口完成）；推送不需要用户手工执行。密钥扫描钩子照旧保留。

---

## 0. 🔴 分工规则（2026-12-11 用户令更新 · 优先于下文所有口径）

- 🔴 **2026-12-12 用户令（现行，优先于本节其余口径；作废 12-11 那条「方案交给 Trae 的 minimax-m4」）**：ZCode 一肩挑——按 `方案/01-统一任务栏.md` **推进开发、执行门禁/IT/探针与收口**，并且**方案设计、技术实现路线、步骤规划、决策都由 ZCode 自己定**。⛔ 不再把问题列给 minimax-m4 或别的模型转手，⛔ 不拿「等别人定」当停工理由。定了就做；向用户交代时写清「我定了什么、为什么这么定、还剩哪些没定」。用户仍是最终裁决人，也可以随时当面定事或推翻。执行与验收仍由同一会话完成，验证与审查按 §6（superpowers 规则）执行。
- 🟠 **沿革**：2026-12-11 曾定「方案设计、技术实现、步骤、决策交 Trae 的 minimax-m4，ZCode 只列问题」；2026-12-12 用户当面作废（原话「更改掉需要 minimax 做决定的规则，现在你就可以进行裁定」）。文档里残留的「交 minimax-m4」一律按本条读成「由 ZCode 裁定」。
- **单一开发方模式（执行侧）：接手那棒会话自己开发 + 自己验证**，不再有「开发方 / 验证方」两方。用户令「现在由你接手本项目的计划开发，不需要使用 trae 开发，qoder 验证的模式了」⇒ **Qoder 会话领批写码、自跑门禁/IT/探针/端到端、并自己回写基线**，⛔ **不再产出「验证单」交给另一方执行**。
- ⛔ **但「执行者自己标绿」的口径不放松**：验证与审查按 §6 由 superpowers 的 `verification-before-completion` / `requesting-code-review` 等技能监管，⛔ 不许把未验证的事写成已验证。
- 🟠 **沿革（当时都是真实规则，别当成笔误）**：09-25「开发权只归 TraeWork、Qoder 只验」+ 同日追加「凡消耗 token 的执行动作全交验证方」→ 09-26「你可以修改后端」（当次）→ 09-27「后端代开发常态化」→ 09-28 23:2x「代开发常态授权作废，回到只验不写」→ **09-29 17:0x 全面接手（现行）**。取证：`logs/2026-09-29-批70-剩余半边-判据五六与两个可选键.md`、提交 `03809124` 里的旧会话交接件 §题注（已删）、本文件的历史版本。
- ⚠️ **不随分工翻面而放宽的东西**：§2 的门与禁令（停/重启 Docker 引擎、动别人容器与进程、碰 `pms_sku_stock` 98/102、改共享种子数据换判据绿、凭据入库/进对话）**一条不动**。🔴 唯一被用户当面改过口径的是「任何 DDL」那半句 —— 10-11 起改为「**备份先行、四步硬序**」（决策 **D92**，见 §2 第一条），⛔ 别拿它推广成「数据库随便动」；`git push` 一条按文件首部 12-25 用户令放开功能分支推送、`dev/master` 只走合并请求与 CI。
- **开发时按需起中间件**：中间件在**本机 `CommerceMind`**（`docker compose -f document/docker/docker-compose-commerce-mind.yml up -d [服务名…]`，见 §3.9）⇒ 内存紧就只起干活要用的那几件；用完把自己起的 JVM 停净（容器是否停看下一棒是否还要用，收口写清留了什么）。🔴 **10-10 23:23 + 10-11 00:0x 两道用户令合成一条规矩**：compose 里七件全 `restart: "no"`（不随引擎自起，⛔ 别改回去），要用的时候 **agent 自己起、只起点名需要的那几件、用完把自己起的停净**；用户自己在面板起的容器不代停（要停先问）。细则与任务对照见 §3.9。

---

## 1. 真值与优先级（冲突时按此顺序裁决）

| 层 | 是什么 | 用法 |
|---|---|---|
| 代码 + 实测读数 | 一手事实 | 任何结论要能落到 `文件:行号` 或一条命令的输出 |
| 🔴 `方案/01-统一任务栏.md`（**唯一执行入口**） | 当前执行项、指针、判据与打勾状态 | **先做哪一项只认这里**；子方案只作详细设计，不在子方案维护状态 |
| `方案/03-旧文档未结事项.md` | 旧文档未结事项索引 | 原计划目录与原规格目录已于 2026-12-21 删除；未结事项的索引保留在此，需要查旧文可看 git 历史 |
| `方案/` 其余（README / 路线图 / 子方案） | 新方案的详细设计 | 开发前先读 `方案/README.md`；状态只在 `方案/01` 维护 |
| `docs/`（进 git，可审） | 做完之后的**真实行为**、契约、决策、运维手册 | 改完要同步它，每条带证据 |
| `logs/`（进 git） | 🔴 **2026-10-16 起停写停读（用户令）**：⛔ 不再新建五段日志；各读链（本表 / §4 / §5）已摘除它；历史文件原样不动（67+ 处引它当证据，未授权删除） | 过程证据改挂三处：`方案/02-已完成项证据归档.md` + `docs/` + commit message（原任务状态台账只读、不再写入；原「五件套收口」已随 §6 于 2026-12-16 废止） |
| `../Plan-humun.md` | 人读投影 | 不承载判据，与上面冲突以上面为准 |
| `error/`（进 git） | 🔴 **2026-09-22 起不再新建或追加**（用户指令）。已有 26 份只读 | 欠账改记 `方案/01-统一任务栏.md`（对应项或"待讨论"）（`logs/` 已停用，原任务状态台账已删，都不再作落点） |

## 2. 禁令（越界一次就是事故，不是风格问题）

- ⛔→✅ **数据库操作（🔴 2026-10-11 用户当面改口径，见决策 **D92**）**：原「⛔ 任何 DDL —— 执行权在用户/DBA」现已下放给本会话，但**只在下述四步硬序内**有效：**① 当场新做备份（`document/sh/local-backup.sh`，exit 0 + 字节下限全过才叫备份）→ ② 只动本仓那枚库（本机 `cm-mysql` 的 `mall`；语句先登记进 `docs/database/schema-changes.md` 再发）→ ③ 两栏验证（`information_schema` 现证结构 + 逐表内容 md5/行数对备份 + 门禁/IT 不回退）→ ④ 三格全 ✅ 才删这次 DDL 的临时备份件（⛔ 当天 `daily/` 那份照旧保留 14 天）**。任一步不过 ⇒ **先用备份回滚**，回滚优先于继续修。⛔ 跨库、跨实例、动 `E:\java-agent\mall-dev` 之外的目录一律算越界（同一句授权的第二半：「只对 `E:\java-agent\mall-dev` 目录操作」）。
- ⛔ `git reset --hard`、`clean -fd`、`checkout -- `别人的改动、`--no-verify` 跳钩子；⛔ 向 `dev`/`master` 直接 `git push` 或强推（只能推功能分支、开合并请求，等 CI 全绿后由本会话通过 GitHub 接口合并）。
- ⛔ 清洗 `pms_sku_stock` 的脏值 `lock_stock=-24`（sku 98）/ `-8`（sku 102）——它们是改前无守卫 SQL 的**一手证据**，靠只读对账接口暴露。
- ⛔ 借机执行已移交运维的 ~~`T-13`~~ / `T-15`（密钥轮换）/ `T-18`（队列 DLX，队列参数建后不可改）。🔴 **`T-13` 已由用户 2026-09-25 00:4x 撤销移交**：代码面（admin 登录守卫）批28 已实施（`mall-admin` 的 `AdminAuthWebConfig`，判据读数待验证方）；**端口绑定/防火墙那半仍在部署面**，不借机做。
- ⛔ 动别人的东西：`git add -A`/`.`（必须**逐文件**点名，工作区常年挂着别的会话的未提交行）、`logs/`、`error/` 里**历史行的旧路径与旧数字不改**（那是当时的事实）、`docs/decisions.md` 等共享台账**只做带唯一锚点的定点替换**、写新决策前 `grep -n "^## D"` 重新数号（撞过一次 `D48`）。
- ⛔ 停/重启 Docker 引擎、`docker system prune`、动非本项目的容器（`milk-tea-*`/`langfuse-*`/`codeharness-*`/原生 `erl`）。只停自己起的。
- ⛔ ~~ES↔DB 同步（排到批21 之前不许做）~~ ⇒ 🔴 **批58 更正：这条已随批21/批24 结掉，不再是 live 禁令**（乙案异步刷单文档 = D53/D54；失败账新表 `pms_es_sync_fail_log` 见 `docs/database/schema-changes.md` 第 8 行；成对写实测 110 含 nested/20 根，记在 `docs/operations/cloud-middleware.md`）。**仍然禁的是"借机执行"**：任何同步类改动要单独成批、带判据，不许塞进别的事里顺手做。同一行其余两条照旧生效：`plan3_entry: false` ⇒ M4 AI 那条线不开工、**小程序（mp-weixin）已裁出范围**（不是暂缓：不排判据、不起微信 IDE、不补不删 `enableChunked` 分支）。
- ⛔ 支付宝三样凭据先不配、`alipay.refund.enabled` 保持 `false`（退款链路用 `local` 桩跑形状，读数一律标「通道未验」）。

## 3. 机器内存预算（16GB 是硬天花板，实测过炸点）

| 档 | 允许起 | 内存/耗时实测 | 收口必做 |
|---|---|---|---|
| **A 零服务** | 不起 Docker / JVM / node | 门禁 `mvn -o test` 14.7~22.7 s | 无需停 |
| **B 前端工装** | 只起 node（dev:h5 :5174 / admin :5173，两仓都**无 proxy**） | 构建 30~60 s | 停自己起的 node |
| **C IT 档（主力）** | **只起 Docker 引擎**，中间件由 Testcontainers 自起自收（ryuk） | 单 IT 类 33~46 s；🔴 **三模块合跑按 ~45 分钟记**（现值与逐枪读数只认 `docs/testing.md` §1；本行旧数「3:18~9:21 min」是 09-24 12:11 那一刻类数还少时的读数 ⇒ 已过期，10-04 批138 复核时更正；🔴 **10-08 批236 再更正**：那一档写的「~30 分钟」也过期了 —— 53 枚类/269 条那一枪实测墙钟 **47:15**，见 `docs/testing.md` §70）；瓶颈仍是 admin 那几枚类各等 ≈183 s 的 fork JVM 收尾（见 §5） | 合跑必带限内存 argLine（§5），不带会在容器起来前就 OOM；🔴 **IT 依赖本机 `mall-minio` 在位**（09-28 批60 现证：把它"归位"到 Exited 后 `MemberFileUploadIT` 以 `code:500 图片上传失败，请稍后重试` **伪装成测试失败** —— 服务端拒绝是对的、错在环境）⇒ 收口只停**自己起的** JVM/node，必需容器不停 |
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
- ℹ️ **历史（别照做）**：2026-09-24 ~ 2026-10-10 中间件曾常驻云机、本机靠 `ssh -fN mallcloud` 八口隧道访问；**2026-10-10 云机下线、隧道退役**，遇到"开工第一条命令 = `ssh -fN mallcloud`"的写法按本段无视。资产留档 `H:\mall-cloud-backup\2026-10-10\`，对账读数见 `docs/operations/cloud-middleware.md` §15。


## 3.10 `.qoder-tmp/` 临时目录的规矩（2026-12-12 立；当天已按此整理过一次）

这目录只进不出会长成灾（整理前实测 14269 个文件、4.2 GB、5951 个顶层条目，是编辑器卡的第一原因）。三层结构，照此维护：

| 层 | 放什么 | 规矩 |
|---|---|---|
| 顶层 `.qoder-tmp/<批号或名字>` | 在用的探针脚本、当批日志、启动环境 | 用完即清；连续 **14 天**没动、又没被代码或活文档引用的，挪进归档区 |
| `archive/<年-月>/` | 挪进来的历史文件（按最后修改月份分） | **只读、不再新增、不删除其中被引用的东西**；编辑器已设置成不搜索、不监听它 |
| `archive/INDEX.md` | 「旧路径 → 现在位置」对照表 | 每挪一条追加一行；老文档里的 `.qoder-tmp/xxx` 路径查这张表就能找到 |

- 🔴 **按路径被代码引用、⛔ 不许改名或挪动**：`b235/master.key`（JVM 启动密钥）、`b236/ai-env.sh`（`mall-ai` 四把钥匙）、`m1d/ops-passwords.txt`、`mall-ai.key`、`openrouter.key`、`ark-cloud-env.sh`、`m3/`、`m5d2/`（起测试库的脚本）、`m8d4/`、`mall-ai/`（uvicorn 日志）、`ops-supervisor/`（运行状态）、`faq-rows.json`、`p11-faq-face.json`、`p64/`、`p72/`。
- **怎么判「有没有被引用」**（整理前必做，不能凭名字猜）：`git grep -Il -e '.qoder-tmp/<名字>' -- docs 方案 document AGENTS.md mall-ai mall-admin mall-portal mall-search mall-common mall-gateway`；命中任一行就保留在原位。正斜杠和反斜杠两种写法都要搜。没入库的脚本和仓外笔记也要扫一遍（当天用的脚本在 `.qoder-tmp/refactor-audit/`）。
- **收口时多做一件**：当批产生的大文件（单个超过 20 MB 的日志、测试报告副本）读完读数就删，读数已写进证据归档的只留读数；⛔ 不留三套一样的报告副本（2026-12-12 现证：10-28 一次收口留了三套报告加两份合并日志，合计约 2 GB）。
- 密钥类文件（名字带 `key`/`secret`/`cred`/`password`）⛔ 不许进归档、不许删，只许原位保留。
- 同日的笔误目录 `.qoder-ttmp/` 已挪进 `archive/undated/`；`.gitignore` 里那一行可以留着。

## 4. Agent 上下文预算（这条最容易栽）

- 🔴 **驱动器形态（2026-10-11 用户令，决策 **D93**）**：**一批收口即开下一批，⛔ 不再按小时空转**。能连跑的驱动器只有**有排程能力的那个会话本身**（手工会话）；cron 拉起的执行会话**没有排程工具**（本仓现证累计 7 次），且它开出的第二棒再建会话会被策略拒（「不能继续创建嵌套会话」）⇒ 接力链**只能自续一棒**，不存在无头自循环。作业 `0c184a29` 因此改为**手动把手**（`enabled=false`、无时间槽，一次 `action=run` = 一批），⛔ 不许再 enable 成 `0 * * * *`，也不许把「作业没被 enable」报成「自动化坏了」。做什么只认 `方案/01`（旧的十二批链已废）。
- **一次只做一项（`方案/01-统一任务栏.md` 当前指针那一条）**。基线数字不抄旧台账：需要对照时现场跑，或查 `docs/testing.md` 与提交记录（原基线队列台账已于 2026-12-21 删除）。
  其余照旧：+ `方案/01` 当前项对应的子方案。**不要 `cat` 全文。**
- 台账/日志按行号片段读；探针脚本一律写到 `.qoder-tmp/*.py` 再跑（`python -c` 会把反引号和正则转义吃掉，本仓已踩 ≥4 次）。
- 大输出别吞进上下文：`mvn ... > .qoder-tmp/xxx.log 2>&1` 之后 `grep -E "Tests run:|BUILD|Total time" | tail`；Windows 控制台是 GBK，读日志用 `errors='replace'` 或设 `PYTHONIOENCODING=utf-8`。
- 汇报里的每个数字都要当场实测得到并带口径；来不及实测就写"估的"。

## 5. 命令模板（照抄，别自己发明）

```bash
# 默认门禁（不含 @Tag("integration") 的 IT）。基线数字现场跑，不抄旧值；本文件不写数字，避免过期。
mvn -o test

# IT：单类（把 -Dtest= 换成类名）
mvn -o -pl mall-portal test "-Dtest=PaymentCallbackIT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Djdk.attach.allowAttachSelf=true -Dfile.encoding=UTF-8"

# IT 合跑（三模块）。成本按 ~45~60 分钟记 —— 上面的 argLine 必须带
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

## 6. 什么才叫"做完"（🔴 2026-12-16 用户令：废除原 §6，由 superpowers 规则监管）

🔴 **2026-12-16 用户令：原 §6 全部规定作废**（时间盒、四档测试配速、阳性对照 / 变异证明 / 证据落盘 / 三分法 / 基线不回退、反向结论实例身份、五件套收口等一律不再作为硬性门槛）。

- **验证与审查**：按已安装在本仓 `.zcode/skills/` 的 superpowers 技能规则执行（`verification-before-completion`、`requesting-code-review`、`receiving-code-review`、`test-driven-development`、`systematic-debugging` 等，按技能描述触发；用户指令仍优先）。
- **保留一条**：每完成一项，立即更新 `方案/01-统一任务栏.md`（当前项状态、结论与证据指针；详细读数可按原习惯写入 `方案/02-已完成项证据归档.md`）。
- **前端视觉口径（2026-12-25 用户令）**：`mall-admin-web` 所有前端页面只应用 **GRMEB 浅色主题**（浅紫灰画布 `#eff2f9` + 近白圆角卡片 `#f9fafe` + 紫蓝主色 `#6c5ce7` + 黑色胶囊当前项）；**深色主题与主题切换暂不做**（不排进任务、不补深色样式、不按深色验收）。新页面/改版按 `mall-admin-web/plan1/02-设计系统.md` 的浅色色板执行，不再沿用旧的灰白 `#f6f7f9 / #111827` 控制台色板。
- 本节以外的规矩照旧：§2 禁令（DDL 四步硬序等）、§3 内存与中间件起停、§4 上下文预算、§5 命令模板。推送与 CI：AI 提交后直接推送、不需要用户手工推送；`dev/master` 走合并请求并须 `ci-gate` 全绿后由 AI 通过 GitHub 接口合并（见 §2 与 `.github/workflows/ci.yml`）。

## 7. 开工第一条指令（粘给新会话的模板）

> 工作目录 `E:\java-agent\mall-dev`，分支 `dev`。**中间件在本机 `CommerceMind`**（按需 `docker compose -f document/docker/docker-compose-commerce-mind.yml up -d <服务>`，见 §3.9；云机与隧道已于 2026-10-10 退役）。🔴 **手动档 + 最小必要起停**：那七件 `restart: "no"`、不随引擎自起 ⇒ 要用时**你自己起，但只起点名需要的那几件**，用完把**自己起的**停净（⛔ 默认别全起、⛔ 别改 `restart`、用户自己在面板起的先问再停）。先读 `AGENTS.md`，再读 `方案/README.md`、`方案/01-统一任务栏.md`（当前指针与判据）。**只做当前指针那一项**：遵守 §2 禁令、§3 内存档、§5 命令模板、§6 验证与审查口径；**功能分支可推送并开合并请求，`dev`/`master` 禁止直接推送**。做完按 §6 更新 `方案/01-统一任务栏.md` 并把读数报我。

🔴 **分工照 §0（2026-12-12 更新）**：方案/技术实现/步骤/决策都由 ZCode 自己定，不转给别的模型；也不再分「写码的」和「验码的」。粘模板那句「做完按 §6 更新任务栏并把读数报我」照旧。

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

## 9. 代码文件归位规范（2026-12-25 立；目录分类重构后的长期规则）

> 2026-12-25 已完成 `mall-admin`（327 类）与 `mall-portal`（207 类）从「按技术层大平铺」到「外层按业务域、内层保留技术分层」的重组（提交 `9b6c184a`）。**以后新增或修改代码，必须按本规范放到对应位置，不许把新文件直接扔在任意目录或恢复旧式平铺目录。**

### 9.1 目标目录形状（不得倒退）

- **`mall-admin`**：`com.dev.mall.admin.<业务域>.<分层>`；现有业务域：
  `auth`（登录/管理员/角色/菜单/资源）、`product`（商品/品牌/分类/属性/SKU/索引同步）、`order`、`aftersale`、`marketing`（券/秒杀/首页推荐）、`member`、`content`（CMS/帮助/专题）、`comment`、`file`、`risk`、`ai`、`inventory`、`merchant`（下分 `account`/`product`/`order`/`aftersale`/`settlement`）、`ops`（下分 `incident`/`diagnosis`/`repair`/`observability`/`assistant`/`quality`/`workflow`/`runbook`/`common`）、`shared`（下分 `config`/`client`/`observability`/`security`/`validation`）。
- **`mall-portal`**：`com.dev.mall.portal.<业务域>.<分层>`；现有业务域：
  `member`、`order`、`payment`、`aftersale`、`product`、`marketing`（含秒杀）、`comment`、`home`、`ai`、`ops`、`shared`（下分 `config`/`constant`/`sms`/`util`）。
- **每个业务域内固定分层**：`controller`、`service`、`service/impl`、`dto`、`dao`、必要时的 `config` / `channel` / `component` / `repository` / `constant` / `util`。**不允许**在 `src/main/java` 再新建 `com.dev.mall.controller`、`com.dev.mall.service`、`com.dev.mall.dto`、`com.dev.mall.dao`、`com.dev.mall.component`、`com.dev.mall.ops` 这类不带业务域前缀的平铺目录。
- **跨业务复用件**放 `shared`（admin）/ `shared`（portal）；跨模块共享仍放 `mall-common`。**不要因为图省事把业务类塞进 `shared`**（`shared` 只放真正被多个业务域引用、且无业务语义的基础设施）。
- **服务启动类**留在模块根包（`com.dev.mall.MallAdminApplication` / `com.dev.mall.portal.MallPortalApplication`）不动。

### 9.2 新功能/新业务怎么放

1. **先找已有业务域**：能归入现有域（如给营销加一个活动接口 → `mall-admin/.../admin/marketing/controller`、服务进 `marketing/service`、DTO 进 `marketing/dto`），就在该域内对应分层新增/修改；**不要新建平铺目录**。
2. **确实需要新业务域时**：新建 `com.dev.mall.admin.<新域>` 或 `com.dev.mall.portal.<新域>` 目录（如 `com.dev.mall.admin.settlement`），域内同样分 `controller` / `service` / `service/impl` / `dto` / `dao` 子包；**新域必须先落入本文件 §9.1 清单或在本节补记一行**，并同时处理下方配套项。
3. **新增/移动业务域时必须同步的配套**：
   - `mall-admin/.../admin/shared/config/MyBatisConfig.java` 或 `mall-portal/.../portal/shared/config/MyBatisConfig.java` 的 `@MapperScan` 里补新域的 `dao` 包（当前是显式枚举，不是通配）；
   - 业务域控制器自动被 `com.dev.mall.admin` / `com.dev.mall.portal` 的 springdoc `packages-to-scan` 覆盖、被 `WebLogAspect` 的新切点 `execution(public * com.dev.mall..*Controller.*(..))` 覆盖，通常无需改配置；
   - MyBatis XML 仍放 `src/main/resources/dao/<Xxx>Dao.xml`，`namespace` 与 `resultType`/`parameterType` 改成新包全限定名；
   - 新增 `@Component`/`@Service`/`@Mapper` 类放在业务域子包内即可被现有包扫描扫到；**不要再新建独立于业务域的“公共 component 包”**。
   - 新增 `Ops*` 日志类/权限类沿用 `com.dev.mall.admin.ops.common` 下的既有约定（权限用 `OpsPermissionChecker` 的 `Kind.EXECUTE`/`APPROVE`，不要新资源位）。
4. **测试放哪**：测试类跟被测主类**同包**放 `src/test/java` 对应目录（例如主类在 `com.dev.mall.admin.marketing` 下，测试放 `src/test/java/com/dev/mall/admin/marketing/...`）；IT 仍在 `src/test/java/com/dev/mall/it` 或 `com.dev.mall.admin.it` 现有位置，不新建散落的根测试。
5. **文件命名**：沿用现有前缀约定（`Ops*` 运维、`Oms*` 订单、`Pms*` 商品、`Ums*` 会员/管理员、`Sms*` 营销、`Cms*` 内容、`Merchant*` 商家）并保持简洁业务名；一文件一顶层类。
6. **禁止事项**：⛔ 在 `mall-admin/src/main/java/com/dev/mall/` 根或 `controller`/`service`/`dto`/`dao`/`component`/`ops` 旧平铺目录下新增文件；⛔ 把某业务域文件放进别的业务域（例如把订单类放到 `auth`）；⛔ 不迁移就把测试包写成与主类不同的旧包名。

### 9.3 改动前自查（提交前必过）

- 用 `find mall-admin/src/main/java -name '<新类>.java'` 核对：新文件落在对应业务域与分层目录、包声明与目录一致；没有产生新的顶层平铺 Java 文件。
- 跑 `mvn -o test` 确认全绿（新增/改动的 `@MapperScan`、XML、切点、权限扫描类测试也包含在内）。
- 新业务域：提交说明写清新域目录、同步的 `@MapperScan` 位置、`docs/architecture.md` 目录清单已补；不需要新表时不要动数据库。

