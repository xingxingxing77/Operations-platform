package com.dev.mall.portal.it;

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
