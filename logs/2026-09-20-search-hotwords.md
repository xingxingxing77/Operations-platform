# 2026-09-20 热搜词与防刷（队列 Q3b）

时区 +08:00。会话窗口 18:0x–18:3x。接手依据：`plan/handoff-2026-09-20-q3b.md`（§2 八条实测约束、§3 定档方案、§4 两阶段验收）。
本轮工作树起点 HEAD `ed87821`、`git status` 干净、`plan/.automation.lock` 不存在（自动化已由用户停用）。

相关提交：见本文末尾 §6。

---

## 1. 按交接方案落地 mall-search 热搜（已修并实测）

**现象**：Q3b 的前置调研上一轮已做完，直接按 §3 的路径 A 写码即可。

**排查过程**：写码前先复核了五条会决定实现的现场事实（不重复调研，只验证交接还成立）：

| 复核项 | 命令 | 结果 |
|---|---|---|
| Redis 键前缀 | `docker exec mall-redis redis-cli -p 6379 --scan` | `mall-dev:seckill:stock:5:44`、`mall-dev:ums:member:1` → 交接 §2.1 成立 |
| `redis.database` 消费方式 | `grep -rn "redis.database" --include=*.java` | 7 处 `@Value("${redis.database}")`（portal 4 / admin 2 / SeckillKeys 1）→ 沿用该惯例 |
| `StringRedisTemplate` 是否本仓已有用法 | `grep -rn "StringRedisTemplate" --include=*.java` | portal `SeckillSessionService:51`、admin `SeckillStockAdminServiceImpl:36` 已在用 → 决策与既有风格一致 |
| redis 配置在 Boot 3 下的键路径 | `sed -n '30,40p' mall-portal/src/main/resources/application.yml` | portal 写在 `spring.data.redis`（`:35-40`），不是 `spring.redis` → mall-search 同形 |
| 网关白名单形状 | `sed -n '60,80p' mall-gateway/src/main/resources/application.yml` | 只有 `/mall-search/esProduct/search/**` 与 `recommend/**` → 命名 `search/hotwords` 零改动 |

**根因**：无（本轮为实现项）。

**解决方案**：动了 7 个文件，与 §3 表格逐条对应：
- `mall-search/pom.xml` 删掉对 `mall-mbg` 的 `spring-boot-starter-data-redis` `<exclusions>` 块（该 starter 经 `mall-mbg → mall-common/pom.xml:31` 传递）；
- `mall-search/src/main/resources/application.yml`：`spring.data.redis`（`:28-33`，端口 **6380**）+ 顶层 `redis.database=mall-dev`（`:41`）+ `search.hotword.top-n=1000` / `dedup-seconds=60`（`:43-45`）；
- 新建 `domain/EsHotwordVO.java`（手写 getter/setter，与同目录 `EsProductVO.java` 一致，search 模块不用 Lombok）、`service/SearchHotwordService.java`、`service/impl/SearchHotwordServiceImpl.java`（构造注入 `StringRedisTemplate` + 三个 `@Value`；归一化 → `setIfAbsent` → `ZINCRBY` → `ZREMRANGEBYRANK 0 -(topN+1)`，整体 `catch(DataAccessException)` fail-open）；
- `controller/EsProductController.java`：新增 `GET /esProduct/search/hotwords`（`:101`）、在综合搜索（`:84`）返回前记数、加私有 `resolveClientIp`；
- 新建 `src/test/java/.../SearchHotwordPolicyTest.java`（4 条纯单测，不打 `@Tag("integration")`）。

**解决后效果**：`mvn -o -pl mall-search -am compile` EXIT=0；`mvn -o test` 全绿，**mall-search 4 条 + mall-portal 16 条 = 20 条**（基线 16 → 20，本轮无失败无跳过）。

---

## 2. 【本轮主要缺陷】`X-Forwarded-For` 取最后一跳被实测证伪，防刷可绕过（已修并实测）

**现象**：交接 §3 写的 `resolveClientIp` 是「有 XFF 取**最后一个**（网关加的那跳，客户端伪造不了）」。我照写后在阶段 1 顺手加了一条伪造头的对抗测试，结果：

```
带 -H "X-Forwarded-For: 8.8.8.8, 9.9.9.9" 经网关搜 keyword=伪造测试词
→ mall-dev:search:hotword:dedup:9.9.9.9:伪造测试词
```

键里嵌的是 **9.9.9.9**，即客户端自己给的最后一个值。

**排查过程**：

```
grep -n -i "forwarded\|trusted\|x-forwarded" mall-gateway/src/main/resources/application.yml   # 0 命中
grep -n "spring-cloud.version" pom.xml   # 2025.0.2
```

对照实验（18:14:57 清键 → 空载 40s → 18:15:37 复查）：

```
docker exec mall-redis redis-cli -p 6379 del mall-dev:search:hotwords
docker exec mall-redis redis-cli -p 6379 zrevrange mall-dev:search:hotwords 0 -1 withscores   # 空
```
→ 无任何写入，排除「别的进程在持续打搜索」这一干扰因素。

**根因**：Spring Cloud Gateway 2025.0.2 的 `XForwardedHeadersFilter` 只有在请求对端命中 `spring.cloud.gateway.trusted-proxies` 时才追加真实跳；本仓网关从未配过该键 → 网关**既不追加也不剥离**，客户端自带的 XFF 原样透传到 mall-search。于是「取最后一跳」= 取攻击者控制的值，而它正是 `setIfAbsent` 去重键的组成部分 —— 每请求换一个 IP 就能拿到全新去重桶，加分完全不受限。交接那条判断的前提（网关会追加）不成立。

**解决方案**：`resolveClientIp` 改成只返回 `request.getRemoteAddr()`，注释写明实测过程与恢复路径；取舍登记为 `docs/decisions.md` **D27**，并在 `docs/api/search.md §6.3` 留改前/改后对照。

**解决后效果**（重启实例 PID 6724，18:20:06）：同一伪造头重跑 →

```
改后：mall-dev:search:hotword:dedup:192.168.100.1:伪造测试词   # 与不带伪造头的请求同桶
```

绕过口子关闭。**代价已明说并记账**：经网关的匿名流量共用网关这一个源 IP，去重从「每客户端每词 60s 一次」退化为「全局每词 60s 一次」。要恢复每客户端粒度，前置是网关侧 `trusted-proxies`（影响所有下游服务，不属 Q3b），已进 `docs/decisions.md` 的「已知未做」表。

---

## 3. 阶段 1 验收：不被 401 挡 + 60s 去重 + redis 接上（已实测）

**现象/过程**：`mvn -o -pl mall-search spring-boot:run -Dspring-boot.run.jvmArguments="-Xmx512m"` 拉起（`Started … in 5.512 seconds`）。停旧进程前一律 `netstat -ano -p tcp | grep LISTENING | grep :8081` 反查 PID，并先用 `GET :8081/v3/api-docs/mall-search` 的 `title:"mall搜索系统"` 确认 8081 身份（交接 §1 的教训：Windows PID 会复用，误杀过网关）。

**判据（18:1x–18:2x，先清键再测）**：

| 判据 | 命令 | 结果 |
|---|---|---|
| 匿名不被 401 挡 | `GET :8201/mall-search/esProduct/search?keyword=小米手机&pageSize=1` ×5 | `code` = `[200,200,200,200,200]` |
| 60s 去重 | `redis-cli -p 6379 zscore mall-dev:search:hotwords 小米手机` | **`1`**（5 次只加 1 分） |
| 读接口 | `GET :8201/mall-search/esProduct/search/hotwords?size=10` | `code:200 data:[{"keyword":"小米手机","score":1.0}]` |
| starter 真接上 | `GET :8081/actuator/health` | `status=UP`，`components.redis=UP` |
| 只有综合搜索计分 | 跑 `GET …/esProduct/search/simple?keyword=小米手机` 后复查 ZSET | 无新增 → `simple` 不记数成立 |
| `size` 夹取 | `GET …/esProduct/search/hotwords?size=0` | `data: []` → 未踩 `0..-1` 返回全集那个坑 |

**顺带取到的真实行为**：正常（不伪造）经网关的请求，去重键是 `mall-dev:search:hotword:dedup:192.168.100.1:<词>`，TTL 实测 46s（窗口 60s）→ 证明 `getRemoteAddr()` 在本链路拿到的是网关出网地址（mall-search 监听面含 `192.168.100.1:8081`），也就是 §2 里那个「全局一个桶」的代价的具体来源。

---

## 4. 阶段 2 验收：按热度降序 + Top N 裁剪（已实测）

**过程**：清键 → 以 `--search.hotword.dedup-seconds=2 --search.hotword.top-n=3` 重启（PID 20164，18:21:31）。覆盖生效证据：`GET :8081/actuator/env/search.hotword.dedup-seconds` 返回 `"source":"commandLineArgs"`（值被 `show-values: never` 遮成 `******`，故用来源字段判定）。

按计划注入：词 A×3、B×2、C/D/E×1，每次间隔 3s（跨过 2s 窗口）。

**效果**：

```
zrevrange mall-dev:search:hotwords 0 -1 withscores
小米手机 3 / 华为手机 2 / 苹果手机 1        ← 按分数降序，非时间序
zcard = 3                                  ← top-n=3 生效，三星、OPPO 被 ZREMRANGEBYRANK 裁掉
GET hotwords?size=10 → 3 条，score 分别 3.0 / 2.0 / 1.0
```

score 是个位计数（3/2/1）不是 epoch 秒 → 队列里「上游把 score 写成时间戳」那个 bug 在本仓不存在的反证成立。
测完已按 §4 要求收尾：清掉 `mall-dev:search:hotwords` 与全部 `mall-dev:search:hotword:dedup:*`，并**不带**那两个 `--` 参数重启回默认配置（PID 15972，18:23:23，`redis=UP`，末次冒烟 `search code=200 / hotwords code=200`，随后再次清键，残留 `[]`）。

---

## 5. 非代码问题与本轮自纠

**不是代码问题（环境/工具造成）**：

1. `taskkill //PID 20216 //F` 被本工具的 UNC 路径校验拦下（`Command contains a UNC path that is not allowed`）→ 改 `powershell Stop-Process -Id <PID> -Force`，PID 一律先 `netstat` 反查、再 `(Get-Process -Id).ProcessName` 确认是 `java` 才停。
2. 三次收到「Background command failed, exit code 1」通知，**都不是应用启动失败**：我先 `TaskStop` 了 mvn 包装器，而 `spring-boot:run` 的 java 子进程**不会**随之退出（实测 `8081` 仍由旧 PID 持有），随后手动 `Stop-Process` 掉子进程时 mvn 以非零码收尾。停 JVM 必须**直接停 java 子进程**，`TaskStop` 只杀包装器。
3. 首次阶段 1 读数里出现一个预期外成员 `小米 score=2` 且**没有**对应 dedup 键（键 60s 过期，事后无法回读写入者）。先做排除：18:14:57 清键 → 空载 40s → 18:15:37 复查 ZSET 为空 → 确认**无持续外部流量**。
   **定案（在 Q4 之后的排查里完成，全过程见 `logs/2026-09-20-frontend-search-es.md` §7.3）**：写入者是**那个 16:40 起的自动化会话本身**，而它醒来的原因不是排程心跳 —— 我 18:11 为重启 mall-search 而 `Stop-Process` 掉的 PID 20216 正是它的 `mvn spring-boot:run` 子进程，mvn 于 18:11:19 报 `Process terminated with exit code: -1`，**后台任务失败通知把这个冷会话唤醒了**。它按 `mode: halted` 做只读核对，期间对 `keyword=小米` 打了**两次探测：一次经网关、一次直连 `:8081`** → 两个来源地址各占一个 60s 去重桶，正好是 2 分。
   **机制已复现**：清键后同一词「一次经网关 + 一次直连」→ `score=2`，dedup 键分别是 `…:dedup:192.168.100.1:<词>` 与 `…:dedup:127.0.0.1:<词>`。**时间也自洽**：那两次在 18:11–18:12，TTL 60s，所以我 18:14:00 扫描时只剩 18:13:14 创建的 `小米手机` 那一条。
   ⚠️ 顺带纠正两处旧措辞：① 本条在收口复核前曾写成「已追认」又被降级为「未定案」，现在是**定案**；② 那条 18:13 观测自称「下一个驱动器槽醒来」是**错的**（排程字段证明两个作业 18:02/17:52 就已 `enabled:false`、`nextRunAt:null`）。受控测量都在「先清键」前提下重跑，**受控数据不受影响**。

**本轮自纠（自己引入的问题）**：

4. `SearchHotwordServiceImpl.java` 第一次 `Write` 写成了带空方法体的骨架（`record`/`list` 是空实现、构造器签名和注入字段都对不上），我没有拿它继续往下走，立即整文件重写。教训：新文件落盘后要在编译前扫一眼实际内容，而不是只看 `Write` 返回成功。
5. 临时脚本 `.qoder-tmp/q3b_stage2.py` 里留了一行写废的 `hot = json.loads(...) if False else None`，运行前删掉。临时脚本不在 git 里（`.qoder-tmp` 已 gitignore），但同样说明「跑之前读一遍」比「跑不通再猜」省时间。

---

## 6. 文档同步与提交

按 `plan/automation-queue.md` 的「文档同步表」同步了：`docs/api/search.md`（新增 §6 热搜全量口径 + 接口表行号按实况修正 + 命名约束块改结论）、`docs/architecture.md`（§3 配置来源清单、§4 `mall-redis` 行）、`docs/decisions.md`（新增 **D27**；「已知未做」表两行更新）、`docs/README.md` 与 `docs/api/README.md`（状态行，其中 `api/README.md` 里 `search.md` 还挂着「⬜ 待补（阶段五）」是 Q3 时就滞后的账，一并订正）。

顺手修掉了交接 §5 点名的 4 处 `mall-swarm` 文档漂移（照抄即查不到键），并多修 1 处同类：
- `docs/api/seckill.md:42`（正文口径）、`:92`（漂移表第 3 行补真实值）、`:112`（`redis-cli keys` 命令前缀）
- `docs/architecture.md:77`（中间件表 `redis.database` 那格）
- `docs/decisions.md:65`（D13「必须保留」那格，交接未点名但同错）
