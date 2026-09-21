package com.dev.mall.search;

import com.dev.mall.common.log.WebLogAspect;
import com.dev.mall.common.web.RequestParamGuardConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.context.annotation.Import;

@EnableDiscoveryClient
@SpringBootApplication
// 启动类只扫 com.dev.mall.search，所以 mall-common 里这两个 Bean 必须显式 import 才生效
// （admin/portal 的启动类扫到 com.dev.mall 根包，不需要这一步）：
// RequestParamGuardConfig = 分页/批量入参上下界；WebLogAspect = 请求日志（搜索侧此前一条应用日志都没有）
// 响应体不入日志由 mall.log.log-result=false 关掉，见 application.yml
@Import({RequestParamGuardConfig.class, WebLogAspect.class})
public class MallSearchApplication {

    public static void main(String[] args) {
        SpringApplication.run(MallSearchApplication.class, args);
    }
}
