package com.dev.mall.common.security;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 服务间调用的内部凭据校验（T-13 落地形态，决策记录 D41）。
 *
 * <p>只保护 {@link #PATH_PATTERN} 下的内部接口：Feign 走服务发现<strong>直连、不经网关</strong>，
 * 所以网关的登录态与白名单在这里一律不适用；后台「隐藏菜单」更不是接口保护
 * （{@code docs/security-review.md} §10）。同一套机制后面还要覆盖 mall-search 的写侧，
 * 因此这里只做「路径 + 凭据」两件事，不与 Sa-Token 的会员/后台会话混判。
 *
 * <p><strong>构造即校验</strong>：token 为空或全空白时直接抛 {@link IllegalStateException} 让服务起不来。
 * 这是刻意设计——如果允许空值通过，「配置没配」就会静默变成「凭据等于空字符串」，
 * 而空字符串是可以被调用方原样带上的，内部接口等于裸奔。取值优先级：环境变量 {@code MALL_INTERNAL_TOKEN}
 * &gt; Nacos 同名键（真值不落仓库，仓库里只有占位符）。
 *
 * <p>比较用 {@link MessageDigest#isEqual}（定长时间比较），避免用 {@code String.equals} 短路比较
 * 带来的逐字节计时差异。
 */
public class InternalAuthInterceptor implements HandlerInterceptor {

    /** 内部调用凭据的请求头名。调用方（mall-admin 的 Feign）与提供方（mall-portal）共用这一个常量。 */
    public static final String HEADER = "X-Mall-Internal-Token";

    /** 内部接口的统一路径前缀。新加内部接口只往这个前缀下放，守卫不必逐个登记。 */
    public static final String PATH_PATTERN = "/internal/**";

    private static final Logger LOGGER = LoggerFactory.getLogger(InternalAuthInterceptor.class);

    /** 被拒次数指标名（用户 14:1x 批准加 Micrometer 计数器）；tag 只放 reason 枚举，见 {@link #reject} */
    public static final String METRIC_REJECTED = "internal.auth.fail";

    /** 指标 tag：凭据缺失 */
    public static final String REASON_MISSING = "missing-header";
    /** 指标 tag：凭据不匹配（含"配了但值不对"，不外泄期望值） */
    public static final String REASON_MISMATCH = "token-mismatch";

    private final byte[] expectedToken;
    /**
     * 可为 {@code null}：本模块以 {@code provided} 依赖 micrometer-core，
     * 没带 actuator 的服务（或纯单测）拿不到 MeterRegistry ⇒ 仍然鉴权，只是不出指标。
     * 🔴 不能做成必填：那会让"可观测性"变成"起不来"的新原因（D40 同一族教训）。
     */
    private final MeterRegistry meterRegistry;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public InternalAuthInterceptor(String expectedToken) {
        this(expectedToken, null);
    }

    public InternalAuthInterceptor(String expectedToken, MeterRegistry meterRegistry) {
        if (expectedToken == null || expectedToken.trim().isEmpty()) {
            throw new IllegalStateException("mall.internal.token 未配置或为空 ⇒ 拒绝启动。"
                    + "内部凭据是部署必需凭据，任何环境都不提供默认值（见 docs/decisions.md D41）");
        }
        this.expectedToken = expectedToken.getBytes(StandardCharsets.UTF_8);
        this.meterRegistry = meterRegistry;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String provided = request.getHeader(HEADER);
        if (provided != null && MessageDigest.isEqual(expectedToken, provided.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        String reason = provided == null ? REASON_MISSING : REASON_MISMATCH;
        reject(request, response, reason);
        return false;
    }

    /**
     * 回真 HTTP 401。本仓对外失败体是「HTTP 200 + body code」，但内部接口这条要的是<strong>调用方能程序化判别</strong>的语义：
     * Feign 默认只对 4xx/5xx 抛 {@code FeignException}，返回 200 会让后台点「发起退款」把被拒当成成功。
     *
     * <p>🔴 指标与日志都<strong>只记 reason 枚举与路径</strong>，绝不记凭据值 —— 被拒请求的 header 里带着一个
     * 疑似密钥的字符串，打进日志等于把"别人试过的值"扩散给所有日志读者（B6 的脱敏同源）。
     * 路径不做 tag：内部路径含 {@code {id}}，做成 tag 会让时间序列基数无上限，它留在日志里供 ELK 关键字告警即可。
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, String reason) throws IOException {
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_REJECTED, "reason", reason).increment();
        }
        LOGGER.warn("内部接口拒绝：path={}, reason={}", request.getRequestURI(), reason);
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(objectMapper.writeValueAsBytes(
                CommonResult.failed(ResultCode.UNAUTHORIZED, REASON_MISSING.equals(reason) ? "缺少内部凭据" : "内部凭据无效")));
    }
}
