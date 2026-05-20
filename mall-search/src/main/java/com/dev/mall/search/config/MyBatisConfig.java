package com.dev.mall.search.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis相关配置
 */
@Configuration
@MapperScan({"com.dev.mall.mapper","com.dev.mall.search.dao"})
public class MyBatisConfig {
}
