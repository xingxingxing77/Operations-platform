# 开发日志 2026-09-20 13:53 ~ 14:45（+08:00）

覆盖：队列 **Q1 · 阶段四后半 mall-portal 接入 Sentinel**，及为拿判据引出的 health 探测、dashboard API 形态、规则持久性、一处既有鉴权缺陷。
时间来源：Maven 输出时间戳、portal 启动日志、dashboard 响应里的 UTC 时间（+08:00 即本表时间）、`docker ps` 的 uptime 反推。相关提交：本轮为**单条提交**，含 `mall-portal/pom.xml`、`mall-portal/src/main/resources/application.yml`、`docs/`（含并发会话新建的骨架与本轮两篇）、本日志；提交号见 `git log -1 --oneline`（本文件与代码同批入库，故此处不预写 SHA）。

---

## 1. Q1 主项：mall-portal 接入 Sentinel，四条判据全过（已修并实测）

- **时间**：14:04:19 编译通过 → 14:05:19 首次启动完成（12.31s）→ 14:11:31 规则下发成功 → 14:12 并发验证。
- **现象**：接手时 `mall-portal` 只有 tracing（`10c3463`）没有流控；`sentinel-dashboard`:8858 容器在跑但没有任何客户端注册。
- **排查过程（含命令与证据）**：
  1. 先确认依赖面：`/e/apache-maven-3.9.9/repo/com/alibaba/cloud/spring-cloud-starter-alibaba-sentinel/2025.0.0.0/` 存在，其 pom 依赖 `sentinel-spring-webmvc-v6x-adapter:1.8.9`（jakarta 版）等 → 根 pom 已 import `spring-cloud-alibaba-dependencies:2025.0.0.0`，不用写 `<version>`。
  2. `mvn -o -pl mall-portal compile` → **BUILD SUCCESS（14:04:19）**，证明全部传递依赖本地已有，**离线可解**（原计划预计要手工加两个依赖，实测一个 starter 就够）。
  3. 配置：`application.yml:8-13` 加 `spring.cloud.sentinel.{eager:true, transport.dashboard:localhost:8858, transport.port:8719}`。
  4. 判据①：`Started MallPortalApplication in 12.31 seconds`，日志 `ERROR` 计数 0，`[Sentinel Starter] register SentinelWebInterceptor with urlPatterns: [/**]`。
  5. 判据②：`GET :8858/app/mall-portal/machines.json` → `{ip:192.168.100.1, port:8719, healthy:true, version:1.8.9}`。
  6. 判据③：`POST :8858/v1/flow/rule` 下发 `/seckill/sessions` `grade=1 count=1` → 8 并发 `GET :8085/seckill/sessions` 得 **1×200 + 7×429**（body `Blocked by Sentinel (flow limiting)`）；经网关 `:8201/mall-portal/seckill/sessions` 同样 1+7；再对 `/seckill/grab` 下发同规则，8 并发 POST 得 1×（业务响应）+ 7×429；dashboard 实时指标 `passQps=1, blockQps=3/4`。
  7. 判据④：`/actuator/health` 见本日志第 4 条（mongo 环境坑），起 mongo 后 10 组件全 UP，其中新增 `sentinel` 组件 UP。
- **根因/结论**：无阻塞问题。SCA 2025.0.0.0 + Boot 3.5.14 + Sa-Token 1.42.0 + JDK17 组合下，Sentinel 的 MVC 拦截器与网关 SaReactorFilter 不冲突；资源名是 MVC 原始路径，不带网关前缀。
- **解决后效果**：限流能力可用可观测（dashboard 上看机器、指标、下发规则）。**结论文件 `plan/Sentinel-spike-结论.md`（plan 不入库）+ 入库摘要 `docs/backend/observability.md`**；取舍登记为 `docs/decisions.md` D17/D18。
- **当前运行态**：验证用的两条 `count=1` 规则**已不存在**（随第 5 条那次重启失效），未再下发 → 用户手跑秒杀流程不会被 429 挡。

## 2. `/actuator/health` 首查 `http=000`，看着像 Sentinel 把服务打挂（不是代码问题）

- **时间**：14:06:12 起，两次探测分别在 15s / 60s。
- **现象**：接入后 `curl -m 15 :8085/actuator/health` → `http=000`，而同进程的业务接口 `GET :8085/seckill/sessions` 秒回 200。第一反应是「Sentinel 的 `/**` 拦截器把 actuator 也套进去了导致卡住」。
- **排查过程**：① 业务接口快 → 容器与线程池正常；② `-m 60` 再探拿到 `{"status":"DOWN", ... "mongo":{"status":"DOWN","details":{"error":"...Timed out while waiting for a server..."}}}` → 慢的是 **mongo 组件**，它在等 MongoDB driver 的 server-selection 超时（默认 30s），不是 HTTP 层卡；③ `mall-mongo` 当时确实是停的（交接文档写明「mongo DOWN 属预期」）。
- **根因**：环境。`spring.data.mongodb` 健康指示器走完整超时才返回 DOWN，把整个 `/actuator/health` 拖到 30s+。
- **解决方案**：`docker start mall-mongo`（14:12 左右，`docker ps` 显示 healthy），随后 health → **UP**，10 个组件全 UP。
- **解决后效果（实测）**：`curl -m 45 :8085/actuator/health` → `UP`，组件集合里 `sentinel=UP`。
- **写给下一个人**：判据④要么带 `-m 45`，要么先起 mongo；`http=000` 在本机不等于服务坏了。已把这条写进 `docs/architecture.md` §4 与 `docs/backend/observability.md` §4。

## 3. dashboard 的 HTTP API：我连错三次，形态记下来（不是代码问题）

- **时间**：13:56 ~ 14:11（14:30 前的试错，dashboard 响应头里的 UTC 时间可核对）。
- **现象**：`POST /api/auth/login` 401、`POST /cluster/mall-portal/nodes` 404、`POST /v1/flow/save.json` 405、`POST /v1/flow/rule`（form）415、（JSON）400。
- **排查过程**：不再猜 URL，改为直接读镜像里的字节码 —— `docker exec sentinel-dashboard sh -c "cd /tmp/dz && javap -p -v BOOT-INF/classes/.../AuthController.class"`（jar 在 `/bladex/sentinel/app.jar`，外部 `application.properties` 与 jar 同目录且**确实生效**，因为 `Set-Cookie: sentinel_dashboard_cookie` 就是它配的）。
- **根因**：三个独立事实叠加 ① 这个 fork 的 **context path 是根**，UI 里写的 `api/` 前缀不存在；② `AuthController.login` 是 `@RequestParam`（form），发 JSON 会得到 `Login failed: ... username=null`（dashboard 日志 05:59:59 那两行 ERROR 就是我的两次错）；③ `FlowControllerV1.apiAddFlowRule` 是 `@RequestBody`（要 JSON），而 `PUT /v1/flow/save.json` 是**改**、`POST /v1/flow/rule` 才是**建**；实体字段名是 `clusterConfig`，`clusterMode` 是 boolean —— 我按直觉写 `"clusterMode":{...}` 才 400。
- **解决方案（可复现，已写进文档）**：
  ```bash
  curl -s -c cookie.txt -X POST :8858/auth/login -d "username=sentinel&password=sentinel"
  curl -s -b cookie.txt -X POST :8858/v1/flow/rule -H 'Content-Type: application/json' --data-binary "@flow-rule.json"
  ```
- **解决后效果（实测）**：建规则 200 → `GET /v1/flow/rules`（从客户端读）能取回该规则，反向证明 dashboard→客户端 `192.168.100.1:8719` 回连通畅。
- **顺带**：Windows 版 curl 读不到 Git Bash 的 `/tmp`，`--data-binary @/tmp/x.json` 直接报 `error encountered when reading a file` → 文件放仓库内并用 `"$(pwd -W)"` 拼真实路径；`-o /tmp/o.json` 同样写不出文件。

## 4. 规则不持久：客户端与 dashboard 两侧同时归零（已实测的结论，非缺陷）

- **时间**：14:19:35 重启完成 → 14:20 取证。
- **现象**：为验「内存态规则能否活过一次重启」，重启 mall-portal。
- **排查过程**：`GET :8858/v1/flow/rules?app=mall-portal&ip=192.168.100.1&port=8719`（这条是 dashboard 去问客户端）→ `data:[]`；同时 `GET :8858/v2/flow/rules?app=mall-portal`（dashboard 自己的内存仓库）→ **也是 `[]`**。
- **根因**：dashboard 默认 `InMemoryRuleRepositoryAdapter`，规则既不落库也不落 Nacos。两侧都空这一点是**实测拿到的**，不是我推断的。
- **解决方案**：本期不解决（解决它要发布 Nacos 配置 = 改共享状态，须用户授权）。登记为 D17，并把「接 `ds.flow.nacos.*` 需要发哪些 dataId」写在 `plan/Sentinel-spike-结论.md` §6 作为待批事项。
- **解决后效果**：环境处于「零规则」状态，是干净的；限流能力本身已验证可用。

## 5. 未登录**直连** `:8085/seckill/grab` 返回 HTTP 500（既有缺陷，本轮未修）

- **时间**：14:16:42（portal 日志时间戳）。
- **现象**：8 并发 POST 直连 portal，放行那一条返回 `{"timestamp":...,"status":500,"error":"Internal Server Error","path":"/seckill/grab"}`，而不是本仓约定的 `200 + code`。
- **排查过程**：读 portal 日志 808 行附近堆栈 → `cn.dev33.satoken.exception.NotLoginException: 未能读取到有效 token` → `StpMemberUtil.getSession(StpMemberUtil.java:474)` ← `UmsMemberServiceImpl.getCurrentMember(UmsMemberServiceImpl.java:126)`；再 `grep -rn "@RestControllerAdvice\|@ControllerAdvice\|GlobalExceptionHandler" mall-portal/src/main` → 0 命中。同时确认 portal 的 `config/` 下**没有**任何登录拦截器（`SaInterceptor`/`SaRouter` 0 命中），鉴权全在网关 `SaTokenConfig`。
- **根因**：鉴权异常无全局兜底 → 只要**绕过网关直连服务端口**，未登录访问需登录的接口就是 500 而不是 401 语义。走网关时被 `SaReactorFilter` 先拦（`{"code":401}`），所以正常业务链路看不到它。
- **解决方案**：**未改**。它不属于 Q1（Sentinel）范围，且新增 `@RestControllerAdvice` 会改变全站错误响应形态，应单独立项（登记在 `docs/decisions.md` 已知未做表）。
- **解决后效果**：无。仅取证与登记。
- **附带（不是代码问题）**：该异常消息在控制台里是 GBK 乱码 `δܶȡЧ token` —— `mvn spring-boot:run` 拉起的 JVM 不带 `-Dfile.encoding=UTF-8`，而 Sa-Token 的 `System.out` 直打堆栈不受 Boot `logging.charset.*` 管。日志文件本身是 UTF-8（logback 指定了 charset）。

## 6. 我自己引入的流程失误：没先读队列就动了运行态

- **时间**：13:53 接手 ~ 14:34 发现。
- **现象**：我按 `plan/handoff-2026-09-20.md`（06:00 那份）开工，直接重启了 mall-portal 并改了 `application.yml`；14:34 才注意到 `plan/automation-queue.md` 在 14:34 刚被写、`docs/` 在 14:08~14:30 一直被另一个会话创建/修改，`last_run: 14:40`。
- **排查过程**：`git status --short` 出现 `?? docs/`（我没建过）→ `ls -la --time-style=+%H:%M docs/` 看到 14:18~14:30 连续写入 → 读 `plan/automation-queue.md` 才知它已把 Q1 标为「在途，先收尾」并把**我的** pom/yml 改动记为「未提交改动」。
- **根因**：交接文档没提自动化闭环（它在 14:08 之后才建立），而我开工前只做了「容器 + 端口 + git」体检，**漏了铁律 3 的 `cat plan/.automation.lock`**（当时锁文件不存在，但更根本的是我不知道该看它）。
- **解决方案**：14:36 写入 `plan/.automation.lock` 认领 Q1 收尾，之后只做收尾不再扩面；把并发风险与本日志、队列回写一起交接。
- **解决后效果**：无破坏 —— 我改的两个文件与另一个会话写的 `docs/` 骨架不重叠（它 14:21 写的 `docs/api/seckill.md`、`architecture.md` 与我的 observability/mq-queues 是不同文件），但**存在它同时也在写 Q1 的风险**，需用户关掉另一个窗口或明确分工。

## 7. 后台启动方式：`nohup mvn ... &` 在工具调用结束后被回收（环境问题）

- **时间**：14:17 ~ 14:19。
- **现象**：第二次用 `powershell Stop-Process ... && nohup mvn -o -pl mall-portal spring-boot:run > /tmp/portal-run2.log 2>&1 &` 重启 portal，55s 后日志文件根本不存在，`:8085` 无人监听 —— portal 直接掉线。
- **排查过程**：`ls /tmp/portal-run*.log` 只有第一次的 `portal-run.log`；`Get-Process java` 只剩 gateway 的两个进程 → 后台任务链整个没存活（第一次单独一条 `nohup ... &` 存活了，这次把 `powershell && sleep && nohup` 串成一个异步列表后没存活）。
- **根因**：命令调用结束时其进程组被回收，`nohup` 在 `&&` 组合里没能脱离该进程组。属工具/环境行为，不是应用问题。
- **解决方案**：改用真正脱管的启动方式 —— `powershell Start-Process -FilePath 'mvn' -ArgumentList '-o','-pl','mall-portal','spring-boot:run' -WorkingDirectory <repo> -RedirectStandardOutput ... -RedirectStandardError ... -WindowStyle Hidden`。
- **解决后效果（实测）**：`Start-Process` 返回 PID 10876（maven 壳），14:19:35 应用起来了（`Started MallPortalApplication in 10.933 seconds`，PID 30200，`:8085` 与 `:8719` 均在 LISTENING）。→ 需要跨调用存活的宿主服务，用 `Start-Process` 而不是 `&`。

## 8. 复核并发会话写的文档，抓出一处 API 形态笔误（已修并实测）

- **时间**：14:40 左右。
- **现象**：`docs/api/seckill.md` §4 写「发送方自管 JSON 字节（`objectMapper.writeValueAsString` + `amqpTemplate.send`）」。
- **排查过程**：读 `mall-portal/.../seckill/SeckillCancelSender.java:31-33` → 实际是 `objectMapper.writeValueAsBytes(payload)` 构造 `new Message(byte[], MessageProperties)`。`writeValueAsString` 得到 String，配合默认转换器会变成带 Java 序列化包装的字符串，与消费端 `byte[]` + `readValue` 不兼容。
- **根因**：文档按记忆写、没对代码。
- **解决方案**：改成 `writeValueAsBytes` 并补 `:31-33` 行号引用；同时把 mq-queues 的引用统一为 `QueueEnum.java:13-25`（我先写 11-24，`grep -n` 复核后改正）。
- **解决后效果**：文档与代码一致；`docs/` 里所有 `file:line` 引用本轮都重新 `grep -n` 验过一遍。

## 9. 与并发会话撞了两个东西：决策编号 + Nacos 授权范围（已修并实测）

- **时间**：14:48 ~ 14:56。
- **现象**：我按 `docs/decisions.md` 现最大编号续写了两条决策 **D17/D18**；随后 14:52 再读队列，发现并发会话在 14:4x 新增了「拍板结论」表，里面写着 `B2 → docs/decisions.md D17`、`B6 → D21` —— **D17–D21 已被预定**。同时队列铁律 5 已被改写为「**Nacos 发布已授权**：6 组新增键 + 四条硬条件」，而我 D17 正文写的是「写 Nacos 须用户确认」，与现状不符（会让人以为整个 Nacos 都不可动）。
- **排查过程**：`grep -n "^## D" docs/decisions.md` 确认我这两条是文件里实际的 D17/D18（我的写入发生在它出表之前）；`grep -n -A12 "^5\. \*\*禁止清单" plan/automation-queue.md` 读到授权范围原文，逐项比对：授权 6 组 = `seckill.*`、`alipay.guard.*`、`alipay.refund.enabled`、`management.tracing.*`+`management.zipkin.tracing.endpoint`、`logging.pattern.level`、`spring.rabbitmq.listener.simple.*` —— **`spring.cloud.sentinel.*` 不在其中**；`grep -rn "D17\|D18" docs/ plan/` 找出全部需要改的引用点。
- **根因**：两个会话同时对同一份「append-only 台账」（decisions.md）续编号，编号空间没有协调机制。
- **解决方案**：① 我的两条改号为 **D22**（规则不持久、本期不接 Nacos 规则源）/**D23**（429 不包装），把 D17–D21 整段留给「拍板结论」表；② 同步下游引用 4 处：`docs/api/seckill.md` §7 第 6 行、§8 已知未验，`docs/backend/observability.md` §3.1 第 1/2 条、§5 表；③ D22 正文重写：不再写「Nacos 禁止动」，改成「用户已授权 6 组新增键，sentinel 键与规则 dataId 不在范围内，要发得单独确认」；④ 队列 Q1 的「已做到/未修」两条引用一并改号并说明改号原因。
- **解决后效果（实测）**：`grep -rn "D17\|D18" docs/` 只剩「拍板结论」表指向的空位（`docs/` 内无残留旧引用，已复核）；`grep -n "^## D" docs/decisions.md | tail` 显示 D1…D16 + D22 + D23，无重号。
- **给下一个会话的建议**：`decisions.md` 续号前先 `grep -n "^## D" docs/decisions.md | tail -3` **并且**读队列「拍板结论」表的「落点」列 —— 只看文件会把号抢到别人预留的区间上。
- **⚠️ 本轮另记**：`plan/automation-queue.md` 在我编辑期间被外部连续改写，Edit 工具两次报 `File has been modified since read`（14:52、14:54 各一次），第三次才落地。**队列不是我的写入目标时也要每写前重读**；`plan/` 不入库，所以这类冲突不会体现在 git 里，只能靠锁文件与时间戳发现。
