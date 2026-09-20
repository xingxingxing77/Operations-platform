# mall-dev 开发日志目录

约定（每次开发都要遵守）：

1. 文件名：`YYYY-MM-DD-<主题>.md`，一次开发会话一份，时间用 24 小时制并带时区（本机 +08:00）。
2. 每条记录五段：**现象 → 排查过程（含实际命令与证据）→ 根因 → 解决方案 → 解决后效果**，末尾标相关提交号。
3. 时间只写有日志/命令输出佐证的时间；推断出来的时间要写明「约」。
4. 必须区分三种结论：**已修并实测**、**已修但未实测（说明为什么）**、**不是代码问题（环境/工具造成的假异常）**。不允许把「看起来好了」写成「已解决」。
5. 自己引入的问题（笔误、凭印象写不存在的变量/API）照实记录，不粉饰。

索引：

| 文件 | 覆盖范围 |
|---|---|
| `2026-09-20-seckill-comment-payment.md` | 阶段一秒杀、阶段二评价、阶段三支付退款、阶段七评价前端，及其全部排查过程 |
| `2026-09-20-automation-and-docs.md` | 自动化开发闭环与 `docs/` 入库文档约定的建立；进度叙述与 git 漂移的取证；查出的 4 处文档/代码漂移；本轮自纠（虚假时间戳、提示词笔误） |
| `2026-09-20-sentinel-observability.md` | 队列 Q1：mall-portal 接入 Sentinel（四条判据实测）、health 首查超时的真因、dashboard HTTP API 真实形态、规则不持久取证、未登录直连 grab 返 500 的既有缺陷、后台启动被回收与并发会话撞车的自纠 |
| `2026-09-20-frontend-credential-residue.md` | 队列 Q2：H5 把账号与明文密码驻留 localStorage 的取证与修复（build:h5 + 真实登录/登出往返断言）；顺带查出并修掉的 `docs/decisions.md` D22/D23 撞号与 D17/D18 空洞、以及「Nacos 授权只 6 组」的过期陈述；三类非代码问题（面板 hidden 挡可信点击、shadow DOM 选择器空、15:01 锁交接窗口） |
| `2026-09-20-search-highlight.md` | 队列 Q3：`document/es` 五步 spike → `function_score` 顶层无 query 导致**高亮静默丢失**的真因与 per-field `highlight_query` 修法（含被否的 bool.should 方案与分值回归）；`searchAnalyzer=ik_smart` 靠 DELETE+重导落地并用「9 命中 vs 7 命中」做行为侧证据；importAll 实测 **20 个商品**，并自纠本轮一度把 `_cat/indices` 的 `docs.count=110`（= 20 父 + 90 nested 子文档）误读成「110 个商品、重导后收敛」的假结论；四类非代码假异常（本机无 jq、`MSYS_NO_PATHCONV=1` 撞 mvn、bulk 后 1s NRT、`&` 绑定整条 `&&` 链）；本轮凭猜写 API 与笔误的自纠 |
| `2026-09-20-search-hotwords.md` | 队列 Q3b：mall-search 热搜（ZSET + Top N 裁剪 + fail-open）落地与两阶段实测（5 次同一词只加 1 分、按分降序 `3/2/1`、`zcard=3`、`size=0` 不返回全集、`redis=UP`）；**主要缺陷**：交接方案「XFF 取最后一跳即网关追加、伪造不了」被伪造头实测**证伪**（网关未配 `trusted-proxies` → 原样透传），改取 `getRemoteAddr()` 并记 D27，代价是去重退化为全局每词一次；空载 40s 对照排除了一个来源未追认的杂散写入；三类非代码坑（`taskkill` 被 UNC 校验拦、`TaskStop` 杀不掉 `spring-boot:run` 的 java 子进程、`actuator/env` 值被遮罩只能用 `source` 判覆盖）+ 把新文件写成空骨架就往下走的自纠 |
| `2026-09-20-frontend-search-es.md` | 队列 Q4：C 端搜索接 ES。**主要坑是接口口径**：ES 的 `pageNum` 是 0 基而 portal 是 1 基，外面套的是同一个 `CommonPage` 壳 → 不换算就是「total=6 但 list 为空」的第一页空列表，换算收在 `searchEsProductListAPI` 一处；结果页按「有无关键词」双源分流（分类浏览仍走 MySQL，理由是索引只有 20 条已发布商品，记 D28）。顺带查出 `.env.production` 的基址**缺网关服务段**（照此上线全部接口命不中路由，`pay.vue` 拼支付宝跳转一起断），已补齐但真实生产无法验。端到端实测：页面实发 `pageNum=0`、标题节点 `uni-rich-text` 内嵌真 `<em>` 且 `getComputedStyle` 为 italic、`textContent` 不含 `<`、分类页仍走 `/mall-portal` 且 0 个 `em`、控制台无 error；**截图未取到**（面板 hidden）故视觉效果本人未见。四类假异常（`sid=1` 本就 0 商品、改 hash 不重跑 `onLoad`、keyword 双重编码属正常、`resourceTypes` 枚举不接受）+ **自纠：把一条「已追认」的杂散写入归因降级为「未定案」**（一次调用只能解释 1 分，归因强度不得超过证据）；§7 追加三条收口：无头 Chrome+CDP 真取到图（第一次空页真因是**网关静默死亡**不是工具）、跨端 `<rich-text>` 改内联样式（D29）、杂散写入**定案**为「被自身 mvn 失败通知唤醒的旧会话经网关+直连各占一桶」 |
| `2026-09-20-integration-test-t0.md` | 队列 Q5 第一步（T0 容器冒烟门禁）：先打最高风险项 —— **5.7 的 `mall.sql` + 三份 upgrade 能零报错灌进 `mysql:8.0`**，且因每表带 `DROP TABLE IF EXISTS` 必须灌独立库（现库会被清空），表数 76→78 与现库精确对齐；`ContainerSmokeIT` 4/4 绿（32.26s，MySQL `SELECT 1`、Redis `PING`、Rabbit `queueDeclarePassive`、schema 断言），ryuk 回收残留 0，默认 `mvn -o test` 仍 20 条。**三条自纠**：① 按 `~/.m2/repository` 判「构件缺失」是查错目录（真实 `localRepository` 是 `E:\apache-maven-3.9.9\repo`，判断离线可得性前必须先 `help:evaluate`）；② `mvn ... \| tail; echo $?` 取到的是 `tail` 的退出码，把失败读成成功；③ 凭猜写 Lettuce `StatelessRedisConnection`（不存在）与手工拼 `getJdbcUrl()+"&..."`（参数被当成库名，报得像权限问题）。选型上因 Testcontainers 无官方 `RedisContainer` → **统一走 `@DynamicPropertySource`、不引 `spring-boot-testcontainers`**，避免混用两种写法 |
| `2026-09-20-plan-reorganize.md` | `plan/` 目录重整：三份实施计划**逐字节合并**成唯一总纲（脚本拼接 + sha256/包含校验，产物尾部自带校验表，不缩减是可复核而非口头保证），原文归档 `_archive/`（`plan/` 无 git 兜底故不删）；命名统一 `YYYY-MM-DD-开发方向.md` 且**日期取正文而非 mtime**；`automation-queue.md` 等三个机器契约文件名保留为例外。改名连带用 `qoder_cron update` 同步两个排程作业的 prompt（仍 `enabled:false`）并补进三条新规则。**两条自纠**：① 批量替换污染了 15:40 的历史变更日志行（活引用可改、历史记录只能追加）；② 更新 prompt 时打错一个字，发现后二次修正。另记：小程序工程已 `cli close`，mongo/rabbitmq 容器按新规则停着未启，App 端与真机验证按用户指示推迟 |
| `2026-09-21-auto-env-bootstrap-runbook.md` | 给自动化作业配上「自启环境」：先真跑一遍拿到可照抄命令与实测耗时（Docker Desktop 在 **`E:\Docker`** 不在 C 盘；gateway 14.744s / portal 13.629s；健康门禁 redis PONG + mysql 78 表 + 网关→portal 200），落成 `docs/operations/runbook.md`（各阶段最小服务集、停止纪律、处置边界），作业第 1 步改为引用它。**阻塞性发现**：`mall-redis`/`mall-mysql` 起不来不是自己坏了，是隔壁项目 `milk-tea-redis`/`milk-tea-mysql` 声明了**同一对宿主端口 6380/3307**，`unless-stopped` 下谁先起谁赢 → 停掉占用方后恢复，但每次重启复发，永久解法三选一待用户拍板（已进 `error/`）；并把「停或改其他项目容器」列入作业禁止清单，让它在无人值守时**停下问人而不是静默停别人的服务**。四条非代码/自纠：C 盘路径找不到 exe、`powershell -Command "..."` 里 `$_` 被 bash 展开（改单引号）、`Get-CimInstance` 查内存引入无谓风险、以及**上一轮把「谁启动环境」当 A/B 选择题推回给用户，正确答案是写进作业**——能自动化的运维步骤不该每天早上等人手动准备。另按记忆陷阱改排程配置时同带 `schedule`+`expiresAt:null` 并回读 `nextRunAt` 核对 |
