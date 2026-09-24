# AGENTS.md — 给 AI 开发代理的开工须知（mall-dev）

**适用对象**：在 `E:\java-agent\mall-dev`（分支 `dev`）上干活的任何 coding agent（Trae / Qoder / Codex / Claude Code…）与人。
**一句话规矩**：**先读本文件 → 再读 `plan/README.md`（计划目录）→ 再读 `plan/automation-queue.md` 的状态头 → 领 `cursor` 指向的那一批**。不许凭记忆、上下文残片或 `docs/` 猜进度。
🔴 **提交一律只做本地 `git commit`，不许 `git push`**（推送由用户执行；本仓推 `master` 与 `dev` 两条分支，需成对）。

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
- ⛔ 借机执行已移交运维的 `T-13`（端口暴露面）/ `T-15`（密钥轮换）/ `T-18`（队列 DLX，队列参数建后不可改）。
- ⛔ 动别人的东西：`git add -A`/`.`（必须**逐文件**点名，工作区常年挂着别的会话的未提交行）、`plan/`、`logs/`、`error/` 里**历史行的旧路径与旧数字不改**（那是当时的事实）、`docs/decisions.md` 等共享台账**只做带唯一锚点的定点替换**、写新决策前 `grep -n "^## D"` 重新数号（撞过一次 `D48`）。
- ⛔ 停/重启 Docker 引擎、`docker system prune`、动非本项目的容器（`milk-tea-*`/`langfuse-*`/`codeharness-*`/原生 `erl`）。只停自己起的。
- ⛔ ES↔DB 同步（排到批21 之前不许做）、`plan3_entry: false` ⇒ M4 AI 那条线不开工、**小程序（mp-weixin）已裁出范围**（不是暂缓：不排判据、不起微信 IDE、不补不删 `enableChunked` 分支）。
- ⛔ 支付宝三样凭据先不配、`alipay.refund.enabled` 保持 `false`（退款链路用 `local` 桩跑形状，读数一律标「通道未验」）。

## 3. 机器内存预算（16GB 是硬天花板，实测过炸点）

| 档 | 允许起 | 内存/耗时实测 | 收口必做 |
|---|---|---|---|
| **A 零服务** | 不起 Docker / JVM / node | 门禁 `mvn -o test` 14.7~22.7 s | 无需停 |
| **B 前端工装** | 只起 node（dev:h5 :5174 / admin :5173，两仓都**无 proxy**） | 构建 30~60 s | 停自己起的 node |
| **C IT 档（主力）** | **只起 Docker 引擎**，中间件由 Testcontainers 自起自收（ryuk） | 单 IT 类 33~46 s；三模块合跑 **3:18~9:21 min**（09-24 12:11 复跑 = 09:21，瓶颈是 admin 两类各等 ≈183 s 的 fork JVM 收尾，见 §5） | 合跑必带限内存 argLine（§5），不带会在容器起来前就 OOM |
| **D 服务档** | 4 容器（nacos/mysql/redis/rabbitmq）+ **≤2 枚 JVM** | 每枚 JVM 启动 30~45 s；🔴 3 枚 JVM 同时起就没法再打包（`mvn install` 会失败） | 按 `docs/operations/runbook.md` §3.1 停净（端口反查 PID → 确认 `StartTime` 在本轮内 → 才 `Stop-Process`），**并在日志写"留了什么在跑、PID、怎么重启"** |
| **E 全家档** | D + ES / MinIO / mall-search | **独占一批，不许挂第二件**（search 启动期强依赖 ES，还得 env 注入 `MALL_INTERNAL_TOKEN`） | 同 D |

- 端口/容器/口令的现状**看 `docs/operations/runbook.md`**（宿主端口与项目冲突、milk-tea 抢端口、原生 RabbitMQ 占 5672 等都在那），本文件不复制数字以免漂移。真实口令只在 Nacos / 环境变量 ⇒ **绝不写进文件、对话或提交信息**；仓库里出现的是 `CHANGE_ME` / `${SA_TOKEN_JWT_SECRET}` 这类无默认值占位，**别"好心补默认值"**（缺配置起不来是刻意的 fail-loud）。
- Docker Desktop 在 **`E:\Docker`**（不在 C 盘）。

## 4. Agent 上下文预算（这条最容易栽）

- **一次只做一批**。队列文件 1000+ 行、500KB 量级：只读**状态头**（`grep -n "^mode:\|^cursor:\|^last_run:\|^last_result:\|^next_run_hint:" plan/automation-queue.md` 拿到行号，读那 ~130 行）+ `plan/08-任务卡.md` 里对应那一张卡 + `plan/0X` 相关那一份分计划。**不要 `cat` 全文。**
- 台账/日志按行号片段读；探针脚本一律写到 `.qoder-tmp/*.py` 再跑（`python -c` 会把反引号和正则转义吃掉，本仓已踩 ≥4 次）。
- 大输出别吞进上下文：`mvn ... > .qoder-tmp/xxx.log 2>&1` 之后 `grep -E "Tests run:|BUILD|Total time" | tail`；Windows 控制台是 GBK，读日志用 `errors='replace'` 或设 `PYTHONIOENCODING=utf-8`。
- 汇报里的每个数字都要当场实测得到并带口径；来不及实测就写"估的"。

## 5. 命令模板（照抄，别自己发明）

```bash
# 默认门禁（不含 @Tag("integration") 的 IT；基线 106 条全绿 = common 32 + admin 11 + search 13 + portal 44 + gateway 6，09-24 08:28 实跑 14.375 s）
mvn -o test

# IT：单类（把 -Dtest= 换成类名）
mvn -o -pl mall-portal test "-Dtest=PaymentCallbackIT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" \
  "-DargLine=-Xmx1024m -XX:MaxMetaspaceSize=320m -XX:ReservedCodeCacheSize=96m -Xss512k -XX:+UseSerialGC -Dspring.test.context.cache.maxSize=1 -Dfile.encoding=UTF-8"

# IT 合跑（三模块，基线 83 = admin 9 + search 2 + portal 72；09-24 12:11 实跑 BUILD SUCCESS / 09:21 min / F=E=0）—— 上面的 argLine 必须带
#   🔴 别在 23:50~23:59 之间跑合跑：`SeckillConcurrencyIT.windowGate` 拿固定时刻 23:50:00~23:59:59 当「未来场次」，
#      那 10 分钟内窗口会判成 IN_PROGRESS 而必红（异常是 SaTokenContext 未初始化，与真实缺陷无关）。已登记 T-50
mvn -o -pl mall-portal,mall-search,mall-admin test "-Dtest=*IT" "-Dtest.excludedGroups=" \
  "-Dsurefire.failIfNoSpecifiedTests=false" "-DargLine=<同上>"
```
- 🔴 `-Dtest.excludedGroups=` 必须带 `test.` 前缀；门禁别用 `-q`（会把统计信息一起吞掉）。
- 改过 `mall-common` / `mall-mbg` ⇒ `mvn -o install -pl mall-common,mall-mbg` **必须排在下游 JVM 全部停掉之后**（Windows 换 jar 会让在跑的 JVM 懒加载 `ClassNotFoundException`，看着像代码坏了）。
- 所有 JVM 带 `-Dfile.encoding=UTF-8`（否则网关 401/403 响应体是 GBK 字节）。
- `MSYS_NO_PATHCONV=1` 只内联给单条 `curl`，**绝不能与 mvn 同条命令**（java 拿不到 classpath，报得像 OOM 但不是）。
- 前端：`npm run build:h5` 才是构建门（该仓 `npm run tsc` 本身是坏的）；🔴 vite 吞模板编译错还 `exit 0` ⇒ 必须 `grep` 输出里的 `error`；路由是 hash 模式。

## 6. 什么才叫"做完"（时间盒：动手 ≤40 分钟 / 含收口 ≤50 分钟，到点立刻收口不硬撑）

每条判据都要：**先证明请求真发对了 / 前置真成立，再谈结果**。

1. **阳性对照**：反证类断言（"没生效/没删/没回滚"）不配正向对照就等于没测。
2. **变异证明**：新写的断言要把被测那处守卫摘掉/改坏重跑一次——**仍全绿说明断言恒真**。⚠️ 本仓两次现证：一条只断"值没变"的判据在摘掉 `@Transactional` 后照样全绿（因为"库里没动"与"这条链路压根没写进库"读出来一样）；一条"红了两处"的预期本身是错的（JUnit 一个方法在第一条断言就抛）。
3. **证据落盘**：报任何读数之前先 `ls -la` + 看 `target/surefire-reports/` 有没有对应报告文件。⚠️ 曾把一份**磁盘上不存在**的日志的读数当实测结果汇报过。
4. **三分法写进日志**：✅ 已实测（一手读数）｜🟡 已修未实测（并写"恢复后第一条命令"）｜⚪ 非代码问题。归因强度不得超过证据，收口时**敢降级自己上一轮写下的结论**。
5. **基线不回退**：门禁 **106**（09-24 批21 由 99 上调：admin 4→11 新增 `ProductIndexSyncServiceTest`）/ IT 合跑 **83**（09-24 12:11 三模块复跑现证：账面 79 迟了两批 —— 批22 `SkuDeleteGuardIT` +3、`123d9f6` 的 `RefundChannelLocalIT` 6→7，取证 `logs/2026-09-24-见底自停第5轮-IT合跑复跑83与三格基线定稿.md`）/ 前端 `npm run lint` 0 errors。新判据进来后数字只许涨，且涨了要写清为什么。

**收口六件套（缺一不算收口）**：① 队列状态头回写（`cursor` 前移、旧 `last_run`/`last_result` **改名存档**不覆盖）；② `logs/` 一份五段日志（真实 `date` 时间，`# 现象 / 排查过程 / 交付物 / 一手读数 / 三分法`）+ `logs/README.md` 索引行；③ 逐文件 `git add` 自己的改动 + 一条中文 conventional commit（**不 push**）；④ `docs/` 同步被改到的行为面（`docs/README.md` 是索引）；⑤ 环境停净 + 日志里写重启方式；⑥ 删 `plan/.automation.lock`（锁格式：`session/batch/taken/renewed/note`；>90 分钟不刷会被当僵尸锁抢走；🔴 上下文见底要交棒时**先删锁**再写交接）。

## 7. 开工第一条指令（粘给新会话的模板）

> 工作目录 `E:\java-agent\mall-dev`，分支 `dev`。先读 `AGENTS.md`，再读 `plan/README.md`、`plan/automation-queue.md` 的**状态头**、`plan/08-任务卡.md` 里 `cursor` 指向那一批的卡。**只做那一批**：遵守 §2 禁令、§3 内存档、§5 命令模板、§6 验收口径与六件套；`plan/.automation.lock` 先落锁再动手；**只本地提交，不 push**。做完按 §6 收口并把读数报我。

## 8. 本机已知陷阱（省你几小时）

- WMI 查询会整体卡死（`platform.system()` / `Get-CimInstance` 可能永不返回）⇒ 内存读数用 `GlobalMemoryStatusEx`，诊断用 `faulthandler`/直连 socket。
- 起过 IDE（微信开发者工具 / Electron）后可能"能读写文件但起不了新进程"（fork EAGAIN）⇒ 安装/杀进程一律排在起 IDE 之前；起不了进程时改做**纯文件型**推进并留"恢复后第一条命令"，别空转硬试。
- PATH 上的 `node` 可能是旧版（缺 `node:zlib` 的 zstd 导出）⇒ 报奇怪的模块错误时先核对 `node -v` 与安装目录。
- 本机没有 `jq`；`grep -c` 在中文路径/多模式下会给假计数 ⇒ 判据脚本用 Python，并交叉验证。
- 看到 `@Scheduled`/`@Async`/`@Transactional` 先确认宿主类是不是 bean、注解在接口上还是实现上（本仓两次因此误判过："定时器不跑" 与 "update 无事务"）。
- 判据"全部没红 / 输出为空"时，第一动作是怀疑自己的工装（`git status` + 读回文件 + `wc -c` 日志），不是宣布通过。
