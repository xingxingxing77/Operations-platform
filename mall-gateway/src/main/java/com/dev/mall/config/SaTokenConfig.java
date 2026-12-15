package com.dev.mall.config;

import cn.dev33.satoken.context.SaHolder;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.reactor.filter.SaReactorFilter;
import cn.dev33.satoken.router.SaHttpMethod;
import cn.dev33.satoken.router.SaRouter;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.convert.Convert;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.util.StpMemberUtil;
import com.dev.mall.util.StpMerchantUtil;
import com.dev.mall.common.constant.MerchantConstant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.AntPathMatcher;
import org.springframework.util.PathMatcher;

import java.util.*;

/**
 * @description Sa-Token相关配置
 * @date 2023/11/28
 */
@Configuration
public class SaTokenConfig {

    private static final Logger log = LoggerFactory.getLogger(SaTokenConfig.class);

    /**
     * 未登记进 ums_resource（即 Redis 规则表里没有匹配项）的后台路径是否直接拒绝。
     * 默认 false 保持现网可用：后台方法级路径（165 个）只登记了 31 条资源，一上来就拒绝会让后台大面积 403。
     */
    @Value("${mall.auth.deny-admin-path-without-rule:false}")
    private boolean denyAdminPathWithoutRule;

    /** 规则表只存文字，用 StringRedisTemplate 读（键与格式同后台写入，R-P4-6）。 */
    @Autowired
    private StringRedisTemplate redisTemplate;

    /**
     * 注册Sa-Token全局过滤器
     */
    @Bean
    public SaReactorFilter getSaReactorFilter(IgnoreUrlsConfig ignoreUrlsConfig) {
        return new SaReactorFilter()
                // 拦截地址
                .addInclude("/**")
                // 配置白名单路径
                .setExcludeList(ignoreUrlsConfig.getUrls())
                // 鉴权方法：每次访问进入
                .setAuth(obj -> {
                    // 对于OPTIONS预检请求直接放行
                    SaRouter.match(SaHttpMethod.OPTIONS).stop();
                    // 登录认证：商城前台会员认证
                    SaRouter.match("/mall-portal/**", r -> StpMemberUtil.checkLogin()).stop();
                    // 登录认证：管理后台用户认证（带有效商家令牌时回 403 跨面拒绝，而不是 401）
                    SaRouter.match("/mall-admin/**", r -> checkPlatformLogin());
                    // 登录认证：商家面（独立 loginType=merchantLogin；带平台令牌时回 403）
                    SaRouter.match("/mall-merchant/**", r -> checkMerchantLogin()).stop();
                    // 兜底登录认证：其余服务前缀（mall-search/mall-demo/各服务 actuator 等）不在上面两条内，
                    // 若不显式校验，会因为匹配不到 Redis 权限规则而被直接放行
                    SaRouter.match("/mall-search/**", "/mall-demo/**", r -> StpUtil.checkLogin()).stop();
                    // 权限认证：管理后台用户权限校验
                    // 获取Redis中缓存的各个接口路径所需权限规则
                    Map<Object, Object> pathResourceMap = redisTemplate.opsForHash().entries(AuthConstant.PATH_RESOURCE_MAP);
                    // 获取到访问当前接口所需权限（一个路径对应多个资源时，拥有任意一个资源都可以访问该路径）
                    List<String> needPermissionList = new ArrayList<>();
                    // 获取当前请求路径
                    String requestPath = SaHolder.getRequest().getRequestPath();
                    // 商家面没有平台资源权限表条目，也不该走 StpUtil.checkPermissionOr（loginType 不同）
                    if (requestPath.startsWith("/mall-merchant/")) {
                        return;
                    }
                    // 创建路径匹配器
                    PathMatcher pathMatcher = new AntPathMatcher();
                    Set<Map.Entry<Object, Object>> entrySet = pathResourceMap.entrySet();
                    for (Map.Entry<Object, Object> entry : entrySet) {
                        String pattern = (String) entry.getKey();
                        if (pathMatcher.match(pattern, requestPath)) {
                            needPermissionList.add((String) entry.getValue());
                        }
                    }
                    // 接口需要权限时鉴权
                    if(CollUtil.isNotEmpty(needPermissionList)){
                        SaRouter.match(requestPath, r -> StpUtil.checkPermissionOr(Convert.toStrArray(needPermissionList)));
                    }else if(denyAdminPathWithoutRule && requestPath.startsWith("/mall-admin/")){
                        //未登记进 ums_resource 的后台路径：默认放行（保持现网可用），开关打开后按 403 拒绝
                        throw new NotPermissionException("path-without-rule:" + requestPath, StpUtil.getLoginType());
                    }
                })
                // setAuth方法异常处理
                .setError(this::handleException);
    }

    /**
     * 自定义异常处理。
     *
     * <p>本方法返回的字符串最终由 Sa-Token 写出：{@code sa-token-reactor-spring-boot3-starter:1.42.0} 的
     * {@code SaReactorOperateUtil.writeResult()} 内部调用不带 charset 的 {@code getBytes()}，取的是 JVM 默认编码
     * （中文 Windows 上是 GBK），于是响应头声明 {@code charset=utf-8}、字节却是 GBK，
     * 客户端按 utf-8 解码就得到 U+FFFD 乱码。这里不修改上游库，改为把非 ASCII 字符一律转义成 JSON 的
     * 反斜杠-u 转义形式：JSON 的语法字符全是 ASCII，转义只落在字符串内部（语义、解析结果都不变），
     * 而 ASCII 字节在 GBK 与 UTF-8 下逐字节相同，输出从此与 JVM 默认编码无关。
     */
    /** 平台面登录校验：未登录回 401；带有效商家令牌时按跨面 403 拒绝。 */
    private void checkPlatformLogin() {
        try {
            StpUtil.checkLogin();
        } catch (RuntimeException e) {
            if (StpMerchantUtil.isLogin()) {
                throw new NotPermissionException("platform-realm-forbidden", StpUtil.getLoginType());
            }
            if (e instanceof NotLoginException notLogin) {
                throw notLogin;
            }
            throw new NotLoginException("无效后台令牌", StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
    }

    /** 商家面登录校验：未登录回 401；带有效平台令牌时按跨面 403 拒绝。 */
    private void checkMerchantLogin() {
        try {
            StpMerchantUtil.checkLogin();
        } catch (RuntimeException e) {
            if (StpUtil.isLogin()) {
                throw new NotPermissionException("merchant-realm-forbidden", MerchantConstant.LOGIN_TYPE);
            }
            if (e instanceof NotLoginException notLogin) {
                throw notLogin;
            }
            throw new NotLoginException("无效商家令牌", MerchantConstant.LOGIN_TYPE, NotLoginException.INVALID_TOKEN);
        }
    }

    private String handleException(Throwable e) {
        // 跨域响应头只由 GlobalCorsConfig 的 CorsWebFilter 决定：这里再手写一个 Access-Control-Allow-Origin: *
        // 既与「带凭证」的 CORS 模式冲突，也会在错误响应上叠出第二个 ACAO 头
        SaHolder.getResponse()
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setHeader("Cache-Control", "no-cache");
        if (e instanceof NotLoginException) {
            return asciiEscaped(CommonResult.unauthorized(null).toString());
        }
        if (e instanceof NotPermissionException) {
            return asciiEscaped(CommonResult.forbidden(null).toString());
        }
        // 未知异常只回固定文案：e.getMessage() 会把内部实现细节（连接串、SQL、依赖组件版本等）直接吐给调用方
        log.warn("网关鉴权处理异常 uri={}", safeRequestPath(), e);
        return asciiEscaped(CommonResult.failed("服务处理异常").toString());
    }

    /**
     * 把 JSON 文本里的非 ASCII 字符转义成 JSON 的反斜杠-u 形式（JSON 规范允许、解析结果逐字不变），
     * 使输出字节序列与平台默认编码无关 —— 起因与取值理由见 {@link #handleException}。
     * 代理对（非 BMP）逐半转义仍是合法 JSON，两个半区拼回去就是原字符。
     */
    static String asciiEscaped(String json) {
                StringBuilder sb = new StringBuilder(json.length() + 16);
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c < 0x80) {
                sb.append(c);
            } else {
                sb.append(String.format("\\u%04x", (int) c));
            }
        }
        return sb.toString();
    }

    private String safeRequestPath() {
        try {
            return SaHolder.getRequest().getRequestPath();
        } catch (Exception e) {
            return "unknown";
        }
    }
}

