package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * 四张 admin IT 的「已登录」seam（批28 · admin 鉴权，T-13 代码面）。
 *
 * <p>批28 给 mall-admin 接上登录守卫后，MockMvc 直发的请求（不带 Authorization）会全 401 —— 而
 * {@code ProductUpdateGuardIT} / {@code SkuDeleteGuardIT} / {@code MinioUploadEchoIT} / {@code EsSyncFailLogIT}
 * 钉的是<b>业务守卫</b>，不是鉴权本身。本类给它们的每个请求默认补一个<b>真会话</b>的 token：
 * {@code StpUtil.createLoginSession(id)} 写进 IT 夹具的 Redis（{@code AdminItMiddleware} 起的），
 * 与拦截器 {@code StpUtil.checkLogin()} 读的是同一份会话。
 *
 * <p>🔴 刻意<b>不</b>关拦截器（那会让四张 IT 的读数变成"鉴权没生效下的业务读数"）。
 * 鉴权本身的判据在 {@code AdminAuthGuardIT} —— 它不 import 本类（它测的就是"没有登录态"这一侧）。
 *
 * <p>为什么不是逐请求手加头：四张 IT 共几十处 {@code perform}，逐处加必漏；{@code defaultRequest}
 * 是 MockMvc 的缺省机制，只在请求**未显式带同名头**时补齐 —— 各 IT 自己构造的
 * {@code InternalAuthInterceptor.HEADER} 等专用头不受影响。
 */
@TestConfiguration
public class AdminItAuthSeam {

    /** 测试用管理员 id：998_999_xxx 段是本仓 IT 夹具的保留段，不与任何种子 ums_admin 冲突 */
    static final long IT_ADMIN_ID = 998_999_001L;

    @Bean
    MockMvcBuilderCustomizer adminAuthSeamCustomizer() {
        return builder -> {
            // createLoginSession 为账号创建登录会话并返回 token 值，不依赖 web 上下文
            // （测试线程没有 SaHolder 的 request/response，StpUtil.login 会卡在"写 cookie"那条路上）。
            // 放在 lambda 里（MockMvc 构建期）而不是 bean 方法体里：那时上下文已完全就绪，
            // 不依赖本 bean 与 sa-token 各 bean 的创建顺序。
            String token = StpUtil.createLoginSession(IT_ADMIN_ID);
            builder.defaultRequest(
                    MockMvcRequestBuilders.get("/").header("Authorization", "Bearer " + token));
        };
    }
}