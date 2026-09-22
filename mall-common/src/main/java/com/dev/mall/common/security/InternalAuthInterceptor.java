package com.dev.mall.common.security;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    private final byte[] expectedToken;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public InternalAuthInterceptor(String expectedToken) {
        if (expectedToken == null || expectedToken.trim().isEmpty()) {
            throw new IllegalStateException("mall.internal.token 未配置或为空 ⇒ 拒绝启动。"
                    + "内部凭据是部署必需凭据，任何环境都不提供默认值（见 docs/decisions.md D41）");
        }
        this.expectedToken = expectedToken.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String provided = request.getHeader(HEADER);
        if (provided != null && MessageDigest.isEqual(expectedToken, provided.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        // 日志只记「有没有头」与路径，绝不记头的值——凭据不进日志是仓库既有约定（B6 的日志脱敏同源）
        LOGGER.warn("内部接口拒绝：path={}, reason={}", request.getRequestURI(), provided == null ? "missing-header" : "token-mismatch");
        reject(request, response, provided == null ? "缺少内部凭据" : "内部凭据无效");
        return false;
    }

    /**
     * 回真 HTTP 401。本仓对外失败体是「HTTP 200 + body code」，但内部接口这条要的是<strong>调用方能程序化判别</strong>的语义：
     * Feign 默认只对 4xx/5xx 抛 {@code FeignException}，返回 200 会让后台点「发起退款」把被拒当成成功。
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(
                objectMapper.writeValueAsBytes(CommonResult.failed(ResultCode.UNAUTHORIZED, message)));
    }
}
