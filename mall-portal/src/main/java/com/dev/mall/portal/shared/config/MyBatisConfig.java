package com.dev.mall.portal.shared.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * MyBatis相关配置
 */
@Configuration
@EnableTransactionManagement
@MapperScan({"com.dev.mall.mapper", "com.dev.mall.portal.aftersale.dao", "com.dev.mall.portal.comment.dao", "com.dev.mall.portal.home.dao", "com.dev.mall.portal.marketing.dao", "com.dev.mall.portal.member.dao", "com.dev.mall.portal.ops.dao", "com.dev.mall.portal.order.dao", "com.dev.mall.portal.payment.dao", "com.dev.mall.portal.product.dao"})
public class MyBatisConfig {
}
