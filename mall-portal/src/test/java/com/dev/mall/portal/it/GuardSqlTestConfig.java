package com.dev.mall.portal.it;

import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.MemberAiPreferenceService;
import com.dev.mall.portal.service.UmsMemberCouponService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.service.impl.MemberAiPreferenceServiceImpl;
import com.dev.mall.portal.service.impl.UmsMemberCouponServiceImpl;
import org.mybatis.spring.annotation.MapperScan;
import org.mockito.Mockito;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.mybatis.spring.SqlSessionFactoryBean;

import javax.sql.DataSource;

/**
 * 「守卫 SQL + 事务回滚」用例的**最小** Spring 上下文。
 *
 * 刻意不起 {@code MallPortalApplication}：那台上下文要 Nacos 配置与注册（测试实例不得注册进共享 Nacos）、
 * sa-token 的 Redis 会话、RabbitMQ vhost，而被测的东西只需要三样 —— 真 MySQL、真 MyBatis 映射、真事务代理。
 * 数据源/mapper 扫描面/mapper-locations 都照生产配置（{@code MyBatisConfig.java:12} 与
 * {@code application.yml:54-57}），唯一被替换的是「当前会员」：真实现从 sa-token 请求会话里取，
 * 测试线程没有请求上下文（docs/testing.md §5 定的就是「直调 Service 并显式传 memberId」这条路），
 * 所以这里按线程给身份；<b>领券的两道闸门（{@code decreaseCount} 守卫与 {@code @Transactional} 回滚）全是真的</b>。
 *
/**
 * 🔴 **刻意不写 `@Configuration`**：本类在 `com.dev.mall.portal.it` 包下，而 {@code MallPortalApplication} 的
 * {@code scanBasePackages = "com.dev.mall"} 连 target/test-classes 一起扫 ⇒ 带上 `@Configuration`（它是 `@Component`
 * 的派生注解）就会让这份测试配置被**生产上下文**吃进去，`@SpringBootTest` 起 portal 时撞上
 * 「No qualifying bean of type UmsMemberService: found 2: umsMemberServiceImpl, umsMemberService」
 * （实测：`PortalHttpChainIT` 第一次就是这么死的）。`@SpringJUnitConfig` 显式列出的类按 lite 配置类处理，
 * `@Bean`/`@MapperScan`/`@EnableTransactionManagement` 照常生效，不需要那个注解。
 *
 * 事务代理用 CGLIB（{@code proxyTargetClass = true}），与 Boot 默认一致，
 * 这样「注解写在实现类方法上还能不能生效」这件事本身就是被测对象（B1 的 T-04 修法就是这个口径）。
 */
@EnableTransactionManagement(proxyTargetClass = true)
@MapperScan({"com.dev.mall.mapper", "com.dev.mall.portal.dao", "com.dev.mall.portal.seckill"})
class GuardSqlTestConfig {

    /** 队列 Q5 指定的并发档位：hikari 32，够 20 线程抢同一条 SKU */
    private static final int MAX_POOL_SIZE = 32;

    @Bean
    DataSource dataSource() {
        MallMysqlContainer.ensureSchemaLoaded();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(MallMysqlContainer.jdbcUrl());
        config.setUsername(MallMysqlContainer.username());
        config.setPassword(MallMysqlContainer.password());
        config.setMaximumPoolSize(MAX_POOL_SIZE);
        config.setPoolName("mall-guard-it-pool");
        return new HikariDataSource(config);
    }

    @Bean
    SqlSessionFactoryBean sqlSessionFactory(DataSource dataSource) throws IOException {
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        List<Resource> locations = new ArrayList<>();
        locations.addAll(Arrays.asList(resolver.getResources("classpath:dao/*.xml")));
        locations.addAll(Arrays.asList(resolver.getResources("classpath*:com/**/mapper/*.xml")));
        factory.setMapperLocations(locations.toArray(new Resource[0]));
        return factory;
    }

    @Bean
    PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    ItMember itMember() {
        return new ItMember();
    }

    /** 只顶掉「当前登录会员」这一处取数，其余（SQL、事务）都不做替身 */
    @Bean
    UmsMemberService umsMemberService(ItMember itMember) {
        UmsMemberService memberService = Mockito.mock(UmsMemberService.class);
        Mockito.when(memberService.getCurrentMember()).thenAnswer(invocation -> itMember.requireCurrent());
        return memberService;
    }

    @Bean
    UmsMemberCouponService umsMemberCouponService() {
        return new UmsMemberCouponServiceImpl();
    }

    /**
     * 🔴 批142：会员 AI 偏好（T-53 那张表）的活体判据要真 DAO + 真 MySQL，但不要 sa-token/Redis/MQ，
     * 所以挂进这枚最小上下文。⛔ 别改成 mock —— 本批那几条判据量的就是 `uk_member_id` 的 upsert、
     * `delete_status` 的读写两侧与 json 列，mock 出来的都是桩的形状。
     */
    @Bean
    MemberAiPreferenceService memberAiPreferenceService() {
        return new MemberAiPreferenceServiceImpl();
    }

    /** 测试线程的「当前会员」，替代真实现里的 sa-token 会话读取 */
    static final class ItMember {
        private final ThreadLocal<UmsMember> current = new ThreadLocal<>();

        void use(long id, String nickname) {
            UmsMember member = new UmsMember();
            member.setId(id);
            member.setNickname(nickname);
            current.set(member);
        }

        UmsMember requireCurrent() {
            UmsMember member = current.get();
            if (member == null) {
                throw new IllegalStateException("测试线程没设当前会员，先调 ItMember.use(...)");
            }
            return member;
        }

        void clear() {
            current.remove();
        }
    }
}
