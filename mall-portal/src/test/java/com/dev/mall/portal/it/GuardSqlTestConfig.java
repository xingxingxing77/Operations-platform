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
 * 为「守卫 SQL + 事务回滚」类用例提供的最小 Spring 上下文。
 *
 * 刻意不启动 {@code MallPortalApplication}：完整上下文需要 Nacos 配置与注册（测试实例不得注册进共享 Nacos）、
 * sa-token 的 Redis 会话、RabbitMQ vhost，而被测对象只需要三样 —— 真 MySQL、真 MyBatis 映射、真事务代理。
 * 数据源、mapper 扫描包、mapper-locations 都照生产配置（{@code MyBatisConfig.java:12} 与
 * {@code application.yml:54-57}），唯一被替换的是「当前会员」：真实现从 sa-token 请求会话里取，
 * 测试线程没有请求上下文（测试约定是「直调 Service 并显式传 memberId」），
 * 所以这里按线程提供身份；<b>领券的两道闸门（{@code decreaseCount} 守卫与 {@code @Transactional} 回滚）全是真的</b>。
 *
/**
 * 刻意不写 {@code @Configuration}：本类在 {@code com.dev.mall.portal.it} 包下，而 {@code MallPortalApplication} 的
 * {@code scanBasePackages = "com.dev.mall"} 连 target/test-classes 一起扫；带上 {@code @Configuration}（它是 {@code @Component}
 * 的派生注解）就会让这份测试配置被生产上下文扫进去，{@code @SpringBootTest} 启动 portal 时会撞上
 * 「No qualifying bean of type UmsMemberService: found 2: umsMemberServiceImpl, umsMemberService」
 * 的重复 bean 冲突（PortalHttpChainIT 第一次启动就是这么失败的）。{@code @SpringJUnitConfig} 显式列出的类按 lite 配置类处理，
 * {@code @Bean}/{@code @MapperScan}/{@code @EnableTransactionManagement} 照常生效，不需要那个注解。
 *
 * 事务代理用 CGLIB（{@code proxyTargetClass = true}），与 Boot 默认一致，
 * 这样「注解写在实现类方法上还能不能生效」这件事本身就是被测对象之一。
 */
@EnableTransactionManagement(proxyTargetClass = true)
@MapperScan({"com.dev.mall.mapper", "com.dev.mall.portal.dao", "com.dev.mall.portal.seckill"})
class GuardSqlTestConfig {

    /** 并发用例的连接池上限：hikari 32 连接，够 20 线程同时抢同一条 SKU */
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

    /** 只替换「当前登录会员」这一处取数，其余（SQL、事务）都用真实实现 */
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
     * 会员 AI 偏好用例需要真 DAO + 真 MySQL（要验证 {@code uk_member_id} 的 upsert、
     * {@code delete_status} 的读写两侧与 json 列的行为），但不需要 sa-token/Redis/MQ，
     * 所以挂进这个最小上下文。不要改成 mock —— mock 出来的只是桩的形状，替代不了真数据库的约束。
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
