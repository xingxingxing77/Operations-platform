package com.dev.mall.it;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.util.List;

/**
 * 给四张 admin 集成测试提供「已登录」的默认请求头。
 *
 * <p>mall-admin 接上登录守卫后，MockMvc 直发的请求（不带 Authorization）会全部 401，而
 * {@code ProductUpdateGuardIT} / {@code SkuDeleteGuardIT} / {@code MinioUploadEchoIT} / {@code EsSyncFailLogIT}
 * 验证的是业务守卫而不是鉴权本身。本类为它们的每个请求默认补一个真会话的 token：
 * {@code StpUtil.createLoginSession(id)} 写入集成测试夹具的 Redis（由 {@code AdminItMiddleware} 启动），
 * 与拦截器 {@code StpUtil.checkLogin()} 读的是同一份会话。
 *
 * <p>刻意不关闭拦截器：关掉之后测到的是「鉴权没生效时的业务行为」，与真实链路不符。
 * 鉴权本身由 {@code AdminAuthGuardIT} 覆盖，那个类不引用本类（它测的正是没有登录态的一侧）。
 *
 * <p>之所以不逐请求手加头：四张测试类共几十处 {@code perform}，逐处添加必然有遗漏；
 * {@code defaultRequest} 是 MockMvc 的缺省机制，只在请求未显式带同名头时补齐，
 * 各类自己构造的 {@code InternalAuthInterceptor.HEADER} 等专用头不受影响。
 */
@TestConfiguration
public class AdminItAuthSeam {

    /** 测试用管理员 id：998_999_xxx 是集成测试夹具的保留号段，不会与任何种子 ums_admin 记录冲突。 */
    static final long IT_ADMIN_ID = 998_999_001L;

    @Bean
    MockMvcBuilderCustomizer adminAuthSeamCustomizer() {
        return builder -> {
            // createLoginSession 为账号创建登录会话并返回 token 值，不依赖 web 上下文
            // （测试线程没有 SaHolder 的 request/response，StpUtil.login 会卡在"写 cookie"那条路上）。
            // 放在 lambda 里（MockMvc 构建期）而不是 bean 方法体里：那时上下文已完全就绪，
            // 不依赖本 bean 与 sa-token 各 bean 的创建顺序。
            String token = StpUtil.createLoginSession(IT_ADMIN_ID);
            // 业务写口还读取会话中的资源位快照；仅有 token 不构成完整的运营账号。
            UserDto user = new UserDto();
            user.setId(IT_ADMIN_ID);
            user.setUsername("it-ops-operator");
            // R2 把运维写口拆成「运维审批 / 运维执行」两个资源位（OpsPermissionChecker）；
            // 只给「优惠券管理」会让全部 ops 写口 403。这里给运营账号补齐，鉴权本身仍由 AdminAuthGuardIT 覆盖。
            user.setPermissionList(List.of("13:优惠券管理", "26:运维审批", "27:运维执行"));
            StpUtil.getSessionByLoginId(IT_ADMIN_ID).set(AuthConstant.STP_ADMIN_INFO, user);
            builder.defaultRequest(
                    MockMvcRequestBuilders.get("/").header("Authorization", "Bearer " + token));
        };
    }
}