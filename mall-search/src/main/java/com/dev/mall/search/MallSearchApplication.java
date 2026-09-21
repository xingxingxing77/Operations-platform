package com.dev.mall.search;

import com.dev.mall.common.web.RequestParamGuardConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.context.annotation.Import;

@EnableDiscoveryClient
@SpringBootApplication
// 启动类只扫 com.dev.mall.search，所以 mall-common 里的入参守卫配置必须显式 import 才生效
// （admin/portal 的启动类扫到 com.dev.mall 根包，不需要这一步）
@Import(RequestParamGuardConfig.class)
public class MallSearchApplication {

    public static void main(String[] args) {
        SpringApplication.run(MallSearchApplication.class, args);
    }
}
