package com.dev.mall.admin.shared.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * MyBatis相关配置
 */
@Configuration
@EnableTransactionManagement
@MapperScan({"com.dev.mall.mapper", "com.dev.mall.admin.aftersale.dao", "com.dev.mall.admin.auth.dao", "com.dev.mall.admin.comment.dao", "com.dev.mall.admin.content.dao", "com.dev.mall.admin.marketing.dao", "com.dev.mall.admin.merchant.account.dao", "com.dev.mall.admin.merchant.settlement.dao", "com.dev.mall.admin.order.dao", "com.dev.mall.admin.product.dao", "com.dev.mall.admin.risk.dao"})
public class MyBatisConfig {
}
