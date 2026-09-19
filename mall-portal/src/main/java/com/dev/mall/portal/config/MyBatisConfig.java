package com.dev.mall.portal.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * MyBatis相关配置
 */
@Configuration
@EnableTransactionManagement
@MapperScan({"com.dev.mall.mapper","com.dev.mall.portal.dao","com.dev.mall.portal.seckill"})
public class MyBatisConfig {
}
