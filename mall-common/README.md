# mall-common

放的是**所有服务共用**的东西：统一返回体（`CommonResult`/`ResultCode`）、统一失败异常（`ApiException` + `Asserts`）、请求日志与脱敏（`log/WebLogAspect`、`log/WebLogSanitizer`）、入参守卫（`web/RequestParamGuardInterceptor`）、服务间内部凭据守卫（`security/InternalAuthInterceptor`）。

## ⚠️ 加东西之前先看这条（D40，实测踩过）

`mall-gateway` 的启动类也在 `com.dev.mall` 包下并依赖本模块 ⇒ **本模块里任何带 `HttpServletRequest` 之类 servlet 签名的组件，都会被反应式网关扫到**，而网关 classpath 没有 `jakarta.servlet`，Spring 在装配期 `getDeclaredMethods()` 急切解析签名 → **网关直接启动失败**（`NoClassDefFoundError: jakarta/servlet/http/HttpServletRequest`）。

规则：**只有 servlet 栈有意义的 bean 一律加 `@ConditionalOnWebApplication(type = SERVLET)`**，且注册类要能被下游"按不扫描的方式接入"（`mall-search` 只扫自己的包，靠 `@Import`）。现成的两个样板：`web/RequestParamGuardConfig`、`security/InternalAuthConfig`。

## 服务间内部凭据（`security/InternalAuthInterceptor`）

机制与决策见 `../docs/decisions.md` **D41**，这里是用法。

### 我要新增一个内部接口，怎么做

1. **路径必须放在 `/internal/` 前缀下**，例如 `@RequestMapping("/internal/returnApply")` + `@PostMapping("/{id}/refund")`。守卫按前缀覆盖（`InternalAuthInterceptor.PATH_PATTERN`），**不需要在配置里逐个登记端点**——新增接口忘记登记这种失败模式被结构性排除了。
2. 调用方（另一个服务）走 Feign：

   ```java
   @FeignClient(name = "mall-portal", configuration = PortalRefundFeignConfig.class)
   public interface PortalRefundClient {
       @RequestMapping(value = "/internal/returnApply/{id}/refund", method = RequestMethod.POST)
       CommonResult<PortalRefundResult> refund(@PathVariable("id") Long id,
                                               @RequestParam("operator") String operator);
   }
   ```

   **凭据头由 `RequestInterceptor` 统一注入，不要在方法上手写 `@RequestHeader`**——手写漏一个参数，就等于开了一个没有凭据的内部接口。样板：`mall-admin/src/main/java/com/dev/mall/feign/PortalRefundFeignConfig.java`（该类**不加** `@Configuration`/`@Component`，它只由 `@FeignClient(configuration=…)` 使用，加了会被所有客户端共享）。
3. 被调方所在服务要有配置项：

   ```yaml
   mall:
     internal:
       token: ${MALL_INTERNAL_TOKEN}   # 无默认值：没配就起不来（刻意）
   ```

### 三条不能改的行为

- **无默认值 + fail-loud**：`mall.internal.token` 缺失、为空、全空白，服务**起不来**（占位符解析失败或 `IllegalStateException`）。给空值放行 = "内部接口接受空凭据"，因为空串是调用方可以原样带上的。
- **被拒回真 HTTP 401**，不是本仓对外那套 `HTTP 200 + body code`。原因：Feign 只对 4xx/5xx 抛异常，回 200 会让调用方把"被拒"当成"成功"。
- **凭据不替代登录态**。带对凭据经网关打内部接口仍会被 Sa-Token 挡（实测 `code:401 暂未登录`）；内部接口只该被服务直连调用，不该从公网入口可达。

### 接入新服务（如 `mall-search` 的写侧）怎么做

它只扫 `com.dev.mall.search` ⇒ 需要在启动类上 `@Import(InternalAuthConfig.class)`，并在自己的 yml 里加上面那个键。**逐服务单独验一次 fail-loud**——`docs/decisions.md:255` 记着先例的坑：网关从来没配过 `sa-token.jwt-secret-key` 而四种走法全通，所以「Nacos 里有这个 dataId」不等于「服务读到了」。

## 被拒计数（2026-09-22 14:1x 批准，已落地）

`internal.auth.fail`（Counter），**tag 只有 `reason`**，取值就两个枚举：`missing-header`（没带头）/ `token-mismatch`（值不对）。
被拒同时打一条 WARN：`内部接口拒绝：path=..., reason=...` —— 路径进日志不进 tag（内部路径带 `{id}`，做成 tag 会让时间序列基数无上限）。

- 🔴 **凭据值绝不进指标标签、日志、异常信息**。被拒请求的 header 里是一个疑似密钥的字符串，记下来等于把"别人试过的值"扩散给所有日志读者。
- 依赖是 `provided` 且不写 version（运行时由带 actuator 的服务提供 `micrometer-core`）；`MeterRegistry` 走 `ObjectProvider` 取，
  **取不到就只出日志不出指标** —— 可观测性不得变成新的启动失败原因。
- 🔴 **注册表必须优先绑 composite**：`getIfAvailable()` 在多候选（composite + 具体 registry、都无 `@Primary`）时返回 null，于是「日志有拒绝、指标查不到」而且不报错（2026-09-22 OPS-1 实测踩过，改法见 `InternalAuthConfig` 注释）。
- 现成可读点：`GET :8085/actuator/metrics/internal.auth.fail`（`management.endpoints.web.exposure.include` 已含 `metrics`）。
  接 Prometheus 抓 `/actuator/prometheus` 还需要 `micrometer-registry-prometheus`（**新依赖，未加**）；
  在那之前，告警走日志关键字 `InternalAuthInterceptor` + `401`。
