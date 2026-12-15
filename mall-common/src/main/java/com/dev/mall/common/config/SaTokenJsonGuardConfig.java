package com.dev.mall.common.config;

import cn.dev33.satoken.json.SaJsonTemplate;
import cn.dev33.satoken.json.SaJsonTemplateForJackson;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 给 sa-token 的 Jackson JSON 模板收紧类型白名单（R-P4-7 第 (j) 步）。
 *
 * <p>sa-token 1.42.0 的 {@code SaJsonTemplateForJackson} 默认把 {@code objectMapper} 设成
 * {@code activateDefaultTyping(validator, NON_FINAL, As.PROPERTY)}，而它给的 validator 是
 * {@code allowIfSubType(Object.class) + allowIfBaseType(Object.class)} —— 等价于对任意类放行，
 * 登录会话的 JSON 里可以带 {@code @class} 按类名还原任意类。这里把同一个 mapper 的默认类型校验换成
 * 只允许：本项目类（{@code com.dev.mall.}）、sa-token 自己的会话类（{@code cn.dev33.satoken.}）、
 * 以及会话数据里必然出现的 JDK 容器/时间类（{@code java.util.}/{@code java.time.}/{@code java.lang.}）。
 *
 * <p>通过 {@code @Bean SaJsonTemplate} 注入：sa-token 的 {@code SaBeanInject} 会把容器里的模板
 * 设回 {@code SaManager}，覆盖 SPI 插件装上的默认实现。
 */
@Configuration
@ConditionalOnClass(name = "cn.dev33.satoken.json.SaJsonTemplateForJackson")
public class SaTokenJsonGuardConfig {

    static final BasicPolymorphicTypeValidator ALLOWED_TYPES = BasicPolymorphicTypeValidator.builder()
            .allowIfSubType("com.dev.mall.")
            .allowIfSubType("cn.dev33.satoken.")
            .allowIfSubType("java.util.")
            .allowIfSubType("java.time.")
            .allowIfSubType("java.lang.")
            .build();

    @Bean
    public SaJsonTemplate saJsonTemplate() {
        SaJsonTemplateForJackson template = new SaJsonTemplateForJackson();
        // 在它原有配置上重设默认类型校验（保留 JavaTime 格式等原设置）
        template.objectMapper.activateDefaultTyping(ALLOWED_TYPES,
                ObjectMapper.DefaultTyping.NON_FINAL, JsonTypeInfo.As.PROPERTY);
        return template;
    }
}
