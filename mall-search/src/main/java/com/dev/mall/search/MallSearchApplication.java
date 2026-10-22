package com.dev.mall.search;

import com.dev.mall.common.exception.GlobalExceptionHandler;
import com.dev.mall.common.log.WebLogAspect;
import com.dev.mall.common.security.InternalAuthConfig;
import com.dev.mall.common.web.RequestParamGuardConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.context.annotation.Import;

/**
 * mall-search 搜索服务启动类。
 */
@EnableDiscoveryClient
@SpringBootApplication
// 启动类只扫 com.dev.mall.search，所以 mall-common 里这几个 Bean 必须显式 import 才生效
// （admin/portal 的启动类扫到 com.dev.mall 根包，不需要这一步）：
// RequestParamGuardConfig = 分页/批量入参上下界；WebLogAspect = 请求日志（搜索侧此前没有任何请求日志）
// InternalAuthConfig = 内部凭据守卫，只护 /internal/**。因此 ES 索引的四个写端点必须放在
//   EsProductInternalController（/internal/esProduct）下，写侧若留在 /esProduct 前缀里等于没守
// GlobalExceptionHandler = 服务里的业务校验走 Asserts.fail 抛 ApiException，而这个模块原先没有
//   任何 @ControllerAdvice，那些校验会一路抛成 HTTP 500 + Boot 默认错误页（前端只读得到 "请求错误"，
//   分不清是入参区间写错还是 ES 故障）。补上它后统一为本站响应格式 HTTP 200 + code:500 + message。
// 响应体不入日志由 mall.log.log-result=false 关掉，见 application.yml
@Import({RequestParamGuardConfig.class, WebLogAspect.class, InternalAuthConfig.class, GlobalExceptionHandler.class})
public class MallSearchApplication {

    public static void main(String[] args) {
        SpringApplication.run(MallSearchApplication.class, args);
    }
}
