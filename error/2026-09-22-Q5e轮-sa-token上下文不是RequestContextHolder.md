# 2026-09-22 Q5-e 轮 · 会员态接线的**第二种**阻塞：sa-token 的上下文不是 RequestContextHolder

所处阶段：`cursor: Q5-集成测试·剩余子项` 的下一段（服务级真并发 A/B/E）。本轮**未收口**（半截项，队列 `last_result: in-progress-*`，工作树已回到 `fb7d67e` 干净态），本文件记的就是**没解决的那一件**。

## 1. 现象

按 02:4x 交接与 `docs/testing.md` §15 约束 2 写的方案接线：

```java
RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
StpMemberUtil.login(memberId);           // ← 就是这一行抛
```

在 `SeckillConcurrencyIT` 里加 A/B/E 三条用例后跑：

```
Tests run: 11, Failures: 0, Errors: 3, Skipped: 0        ← 原 8 条仍全绿
concurrentGrabSellsExactlyFlashCount  <<< ERROR
sameMemberConcurrentGrabOnlyOnce      <<< ERROR
timeoutCancelReplenishesOnlyOnce      <<< ERROR

cn.dev33.satoken.exception.SaTokenContextException: SaTokenContext 上下文尚未初始化
    at cn.dev33.satoken.context.SaTokenContextForThreadLocalStaff.getModelBox(SaTokenContextForThreadLocalStaff.java:73)
    at cn.dev33.satoken.context.SaTokenContextForThreadLocal.getModelBox(SaTokenContextForThreadLocal.java:55)
    at cn.dev33.satoken.context.SaTokenContext.getStorage(SaTokenContext.java:86)
    at cn.dev33.satoken.context.SaHolder.getStorage(SaHolder.java:69)
    at cn.dev33.satoken.stp.StpLogic.setTokenValueToStorage(StpLogic.java:224)
    at cn.dev33.satoken.stp.StpLogic.setTokenValue(StpLogic.java:204)
    at cn.dev33.satoken.stp.StpLogic.login(StpLogic.java:464)
```
日志原文留在 `.qoder-tmp/it-q5e-1.log` 与 `.qoder-tmp/q5e-blocker.txt`（含三条用例的全部栈）。

## 2. 已排除的原因（都带证据）

1. ❌「`MockHttpServletRequest` 没建对 / spring-test 缺类」——不是：类能编译、`RequestContextHolder` 已 set；异常发生在 sa-token 内部**自己的**上下文实现里，根本没走到读 `RequestContextHolder` 的那一步。
2. ❌「测试线程问题（多线程才有）」——不是：单线程的前置 `issuePass` 循环里第一次 `bindMemberContext()` 就抛（`timeoutCancelReplenishesOnlyOnce` 2.508s 那条就是单线程路径）。
3. ❌「`StpMemberUtil` 引错包」——确实错过一次（`com.dev.mall.util` 是 **mall-gateway** 的同名类，portal 的是 `com.dev.mall.portal.util.StpMemberUtil`），但那是**编译期**错误，改对之后仍是同一个 `SaTokenContextException`。
4. ✅ **真因定位（读栈即可确定）**：本项目的 sa-token 版本里 `SaManager` 装的上下文实现是 **`SaTokenContextForThreadLocal`**，它要求有人先调 `SaTokenContext` 的初始化（生产里由 web 过滤器/拦截器在请求进入时建 `ModelBox`）；`StpLogic.login()` 第一步就是 `setTokenValueToStorage → SaHolder.getStorage() → getStorage()`，此时 `ModelBox` 不存在 ⇒ 直接抛「上下文尚未初始化」。
   ⇒ **`RequestContextHolder` 不是 sa-token 的上下文来源**（它是 Spring MVC 的），所以上一轮交接与 `docs/testing.md` §15 约束 2 给的方案**证伪**。

## 3. 当前最可能的怀疑（下一步该试什么，按成本排序）

1. **走真 HTTP 分发**（推荐，成本最低且语义最真）：`PortalHttpChainIT` 已证明 `@AutoConfigureMockMvc` 的上下文能起得来。MockMvc 的一次 `perform()` 会走完整的 `DispatcherServlet` → 过滤器 → sa-token 的上下文初始化 ⇒ **A/B/E 改成「每线程一次 MockMvc 打 `/seckill/pass` + `/seckill/grab`」**，而不是直调 Service。
   代价：要真会员口令。绕法 = 夹具插一行 `ums_member`，`password` 直接抄 `document/sql/mall.sql:2740` 那枚共用的 BCrypt 串（种子会员全用同一个 hash），登录走 `/sso/login` 拿 token 后再打秒杀接口；若 plaintext 判不出，就在 `it` profile 里把 `mall.member.*` 相关开关按需配好，**或**改用 `/sso/register`（要验证码，dev 有 `auth-code-echo` 可回显 ⇒ 但那会把 `T-44` 扯进测试，不优先）。
2. 显式初始化 sa-token 上下文（`SaManager.setSaTokenContext(...)` 或直接给 `SaTokenContextForThreadLocal` 塞 `ModelBox`）：**不改生产代码做不到干净**，且会污染同一 Spring 上下文里的其它用例 ⇒ 除非 1 走不通，否则不试。
3. 给「当前会员」留可注入接缝（生产侧改动）：B3 的「别踩⑤」明令禁止动 `getCurrentMember()` ⇒ 不选。

## 4. 需要谁做什么

- **不需要用户决定**：这是测试接线方式问题，方案 1 在下一轮可直接做（约等于把 A/B/E 三条重写成 MockMvc 版）。
- 队列已按 `in-progress` 记录断点，`next_run_hint` 里写明「先删掉直调 Service 的会员态接线，改走 MockMvc 分发」，并给出可照抄的口令/hash 来源。
- 🔴 顺带更正两处**已被本轮实测推翻的书面说法**（以代码/栈为准）：`docs/testing.md` §15 约束 2 与本项前一份交接 `plan/2026-09-22-会话交接-Q5剩余真并发与支付回调.md` §2 —— 两处都写了「`RequestContextHolder + MockHttpServletRequest` 即可」，实测不成立，已在 `docs/testing.md` 就地改正。

## 5. 本轮另外两条值得记的（都不是故障）

1. 编译期踩到**同名类两个包**：`com.dev.mall.util.StpMemberUtil`（mall-gateway）≠ `com.dev.mall.portal.util.StpMemberUtil`（mall-portal）。写测试时按 portal 的 import。
2. 加完 3 条新用例后原 8 条仍 8/8 绿（`Failures: 0`，只有 3 个 ERROR）⇒ `@AfterEach` 号段清理没有互相污染，接线失败与夹具无关。

## ✅ 2026-09-22 04:1x 已解决（Q5-g），但解法不是本文 §3 猜的那两条

- 走的是**第 3 条路径**：既然 sa-token 的上下文只由 web 过滤器建立，那就**让请求真走一遍 `DispatcherServlet`** —— `@AutoConfigureMockMvc` + `POST /sso/login`（hutool `BCrypt` 现算口令，不猜种子 hash）取 token → 带 `Authorization: Bearer` 打 `/seckill/pass`、`/seckill/grab`。A/B/E 三条进网、整条命令连跑 3 次全绿（04:18/04:20/04:21），六类合跑 38/38。
- **没有**动 `SaManager`，也没有给「当前会员」留生产接缝（两条被否的方案保持被否）。
- 顺带三条实测语义（都写进了用例注释，避免以后有人把它们当 bug 或当契约）：①并发失败方拿到 `FAILED/-1` 而非 `SOLD_OUT/-1`（`fromLua` 的映射取决于进 Lua 前读到的余量）；②同 token 并发第二单是 `NO_PASS/-2`（通行证 `GETDEL` 一次性消费先于限购与唯一键）；③`applyTimeoutCancel` 的闸门是 `markCancelled(idempotencyKey)` —— 消息里漏传该键时第一次取消就返回 false。
- 🔴 另记一次自己的收尾错：本轮第一次跑 IT 直接 11 条全 `Could not find a valid Docker environment`，因为上一轮我按 §3.1 停了 Docker Desktop 而本轮开工没起。⇒ 起 IT 前先 `docker version` 确认引擎在。
