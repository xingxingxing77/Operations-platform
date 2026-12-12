package com.dev.mall.portal.it;

import org.springframework.test.context.DynamicPropertyRegistry;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.RabbitMQContainer;

/**
 * 「HTTP 链路」用例要起的三样中间件：MySQL（含夹具）+ Redis（sa-token 会话）+ RabbitMQ（监听容器要连上）。
 *
 * 与 {@link MallMysqlContainer} 一样是 JVM 内单例 —— 一次 mvn 只起一套。镜像必须写本地已有的标准短名
 * （{@code redis:7}、{@code rabbitmq:3.9.11-management}），本机 Docker Hub 直连不通。
 * RabbitMQ 一律用容器默认的 {@code /} vhost：主配置里的 {@code /mall} 是共享实例上的 vhost，新容器里没有
 * （docs/testing.md §3.3）。
 */
final class PortalItMiddleware {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7").withExposedPorts(6379);

    private static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.9.11-management");

    private static boolean started;

    private PortalItMiddleware() {
    }

    static synchronized void start() {
        if (started) {
            return;
        }
        MallMysqlContainer.ensureSchemaLoaded();
        REDIS.start();
        RABBIT.start();
        started = true;
    }

    /**
     * 把本模块集成测试要用的连接信息一次性登记给 Spring（地址、账号、中间件端口）。
     * F-P2a：各测试类里重复 6~12 行的这套登记收在这里；额外要加的键由调用方自己补。
     */
    static void register(DynamicPropertyRegistry registry) {
        start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
    }

    static String redisHost() {
        return REDIS.getHost();
    }

    static int redisPort() {
        return REDIS.getMappedPort(6379);
    }

    static String rabbitHost() {
        return RABBIT.getHost();
    }

    static int rabbitPort() {
        return RABBIT.getAmqpPort();
    }

    /** 新容器只有默认的 guest 账号（主配置里的 mall/mall 是共享实例上的用户） */
    static String rabbitUsername() {
        return RABBIT.getAdminUsername();
    }

    static String rabbitPassword() {
        return RABBIT.getAdminPassword();
    }
}
