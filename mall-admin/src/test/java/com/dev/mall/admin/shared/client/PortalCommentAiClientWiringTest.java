package com.dev.mall.admin.shared.client;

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
 * 评论重分析跨服务调用的接线测试。
 *
 * <p>mall-admin 通过 Feign 客户端 {@code PortalCommentAiClient} 调用 mall-portal 的内部接口，
 * 这里不起 Spring 上下文，验证这条调用的两端接线是否正确：
 * <ol>
 *   <li>注解侧：客户端指向 {@code /internal/comment/{id}/reanalyze}（POST），目标服务是 mall-portal，
 *       配置类是 {@link PortalRefundFeignConfig}，并声明了独立的 {@code contextId}；</li>
 *   <li>行为侧：该配置类的拦截器确实会往请求里写入内部令牌请求头 {@code X-Mall-Internal-Token}。
 *       仅断言"挂了配置类"不能证明请求头会被写出，所以直接调用拦截器验证一次。</li>
 * </ol>
 *
 * <p>{@code contextId} 不能省略：项目里已有另一个名为 {@code mall-portal} 的
 * {@code PortalRefundClient}，两个同名 {@code @FeignClient} 不区分 contextId
 * 会在启动期产生 {@code FeignClientSpecification} 的 bean 命名冲突。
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
