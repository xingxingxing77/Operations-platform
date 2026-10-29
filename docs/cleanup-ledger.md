# 清理台账（删除类改动的判据与账本）

> 为什么单独开一份：本仓门禁只认「涨」，删除不会让任何一条判据变红 ⇒ 删除类改动天然缺判据。
> 每删一项都按 §1 四格留证，缺一格视为未完成；**可逆**是硬要求。
> 本台账只记**删除/收缩**；新增能力与取舍仍进 `decisions.md`。

## 1. 判据模板（每次删除必填四格）

| 格 | 要求 | 证据形态 |
|---|---|---|
| ① 零调用 | 每个被删符号全仓 grep（`*.java`、`*.xml`、`*.yml`、测试、`docs/`），命中 0 | 命令原文 + 计数 |
| ② 门禁不回退 | `mvn -o test`，条目数 = 队列 `baseline_gate` 现值，F=E=skip=0 | 日志尾部读数 |
| ③ 阳性对照 | 同模块留下的邻居仍工作（相关 IT 一发，或真链路一发） | 命令 + 读数 |
| ④ 可逆 | 写清从哪个提交/上游仓取回 | 提交号或路径 |

**变异口径**：删除类改动的「牙」= 把仍在被调用的同类东西删掉必须编译失败/测试红；只证明「删了还能编译」不算证明。
**外溢规则**：跳过项必须写进 §4 并写理由，⛔ 不许静默跳过。

## 2. 台账

| 批 | 日期 | 删除项 | 体量 | ① 零调用证据 | ② 门禁 |
|---|---|---|---|---|---|
| 351 | 2026-10-29 | `StpMemberUtil` 两份 → 只留 11 个在用方法及其重载 | 2472 → 323 行 | `grep -rho "StpMemberUtil\.[a-zA-Z]*"` 去重 = 11 个方法名；gateway 侧仅 `SaTokenConfig:61` 用 `checkLogin` | 810 |
| 351 | 2026-10-29 | `RedisService` + `RedisServiceImpl` → 只留 9 个在用方法 | 377 → 115 行 | 逐方法 `redisService.<m>(` 计数：24 个为 0；在用 = set/get/del/expire/getExpire/incr/hGetAll/hSetAll/hDel | 810 |
| 351 | 2026-10-29 | `AuthConstant` 6 个死常量（`AUTHORITY_PREFIX`/`AUTHORITY_CLAIM_NAME`/`ADMIN_URL_PATTERN`/`JWT_TOKEN_HEADER`/`JWT_TOKEN_PREFIX`/`USER_TOKEN_HEADER`） | 66 → 33 行 | 全仓 java/xml/yml/md 0 命中（排除定义处） | 810 |
| 351 | 2026-10-29 | `@CacheException` 注解 + 9 处标注 + 1 行错误注释 | −12 行 / −11 行 | 全仓唯一 `@Aspect` 是 `WebLogAspect`（切 controller）；`CacheException.class` 0 命中 ⇒ 纯 no-op | 810 |
| 351 | 2026-10-29 | 根 `src/main/resources/application.yaml` | −3 行 | 根 pom `packaging=pom` ⇒ resources 阶段不执行 | 810 |
| 351 | 2026-10-29 | `document/sh/mall-{admin,auth,gateway,monitor,portal,search}.sh` 六份 | −98 行 | docs/plan/yml/json/sh 全仓 0 引用 | 810 |
| 351 | 2026-10-29 | portal `spring-cloud-starter-openfeign` + `@EnableFeignClients` | −6 行 | portal 0 个 `@FeignClient`（全仓客户端都在 mall-admin）；无 `RestTemplate`/`WebClient`/`@LoadBalanced` | 810 |

恢复方式（以上全部）：`git show 35fe8008:<path>`；或上游 `E:\java-agent\mall-swarm` 同名文件（仅包名与署名行不同）。

## 3. 批351 一手读数

- **门禁**：`mvn -o test` → BUILD SUCCESS / **31.188 s** / **810 条**（54+0+362+48+330+0+16）/ F=E=skip=0；与队列 `baseline_gate: 810` 相等。
- **编译**：`mvn -o -pl mall-common,mall-admin,mall-portal compile` → BUILD SUCCESS / 13.702 s。
- **变异 M1**：删 `StpMemberUtil.getSession()`（仍被调用）⇒ `UmsMemberServiceImpl.java:676/875` 找不到符号，编译失败。
- **变异 M2**：删 `RedisService.incr()` ⇒ `RedisServiceImpl.java:42` 方法不会覆盖或实现超类型的方法，编译失败。
- **还原**：md5 逐字相等（portal `11fbce33cee65d633182e994e8044f08`、RedisService `6516e8b6584a73cb6ec7029bc0cd2cf2`）；复编译 BUILD SUCCESS。
- **净变更**：17 文件，+3 / −2574 行。

## 4. 本批跳过（有理由，不是漏）

| 项 | 为什么跳过 |
|---|---|
| 三个空壳 `RedisConfig extends BaseRedisConfig {}` | `BaseRedisConfig` **没有** `@Configuration`，三个子类是唯一入口。删壳并给基类加注解 ⇒ admin/portal/gateway/auth/demo/monitor 六个服务都会注册 `RedisTemplate`，属启动形状变化，不是零行为改动 |
| 网关 `spring.mvc.pathmatch.matching-strategy` | 1 行，WebFlux 不读；收益≈0，不值得动共享 yml |
| 5 份 `SpringDocConfig` 合并 | 动 5 个模块的启动配置换 232 行，收益/风险不划算 |

## 5. 待办（前端，未开工）

- `ops.mock` + `ops.mock.actions` 1258 行：**待用户拍板**（删=失去演示/离线能力，且要改盯开关的单测）。
- 30 个死 sprite：**先查 `ums_menu.icon` 库值**（侧栏图标可能来自 DB），再定删除清单。
- 其余前端死配置/依赖（OSS 分支、AutoImport、4 个 devDeps、空 tsconfig）。
- 结构合并（26 列表页 / sms 孪生页 / 上传组件 / ScrollBar）：延后，逐类提交。
