package com.dev.mall.feign;

import com.dev.mall.common.security.InternalAuthInterceptor;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批76a · 重分析代理**跨服务那一跳**的接线判据（不起上下文，随 {@code mvn -o test} 默认可跑）。
 *
 * <p>两件事各有一侧读数，合起来才是判据④ 的"后端侧确实带得上"：
 * <ol>
 *   <li>注解侧：{@code PortalCommentAiClient} 指到了 {@code /internal/comment/{id}/reanalyze}（POST）、
 *       挂的是 {@link PortalRefundFeignConfig}（凭据注入器）+ 独立的 {@code contextId}；</li>
 *   <li>行为侧：那个注入器**真的**往请求里写了 {@code X-Mall-Internal-Token} 头
 *       —— 光断"挂了配置类"不证明头写得出来。</li>
 * </ol>
 *
 * <p>🔴 {@code contextId} 不是装饰：本仓已有 {@code PortalRefundClient} 也叫 {@code mall-portal}，
 * 两个同名 {@code @FeignClient} 不区分 contextId 会在启动期撞 {@code FeignClientSpecification} 的 bean 名。
 */
class PortalCommentAiClientWiringTest {

    @Test
    void reanalyzeHitsTheInternalEndpointWithPost() throws Exception {
        RequestMapping mapping = PortalCommentAiClient.class
                .getMethod("reanalyze", Long.class).getAnnotation(RequestMapping.class);
        assertThat(mapping).isNotNull();
        assertThat(mapping.value()).containsExactly("/internal/comment/{id}/reanalyze");
        assertThat(Arrays.asList(mapping.method())).contains(RequestMethod.POST);
    }

    @Test
    void clientIsBoundToPortalWithItsOwnContextIdAndTheSharedCredentialConfig() {
        FeignClient annotation = PortalCommentAiClient.class.getAnnotation(FeignClient.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.name()).isEqualTo("mall-portal");
        assertThat(annotation.contextId()).isEqualTo("portalCommentAi");
        assertThat(annotation.configuration()).containsExactly(PortalRefundFeignConfig.class);
    }

    @Test
    void theSharedInterceptorActuallyWritesTheInternalTokenHeader() {
        RequestInterceptor interceptor =
                new PortalRefundFeignConfig().internalTokenRequestInterceptor("it-placeholder-not-a-secret");
        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);
        assertThat(template.headers().get(InternalAuthInterceptor.HEADER))
                .containsExactly("it-placeholder-not-a-secret");
    }
}
