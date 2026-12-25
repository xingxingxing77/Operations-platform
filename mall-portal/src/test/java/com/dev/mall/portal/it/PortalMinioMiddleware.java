package com.dev.mall.portal.it;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * 会员上传用例要用的 MinIO：Testcontainers 自起一个临时实例并在里面建好桶。
 *
 * <p>与 {@link PortalItMiddleware} 分开：portal 的集成测试里只有上传两个类真的连对象存储，
 * 放进共享中间件会让其余 60 多个类也白等一次容器启动。
 *
 * <p>不依赖本机常驻的 {@code mall-minio}，也不复用共享桶：对象只写进这个一次性实例，
 * 用例结束随容器销毁。MinIO 镜像没有 HEALTHCHECK，就绪判据用 {@code /minio/health/live}。
 */
final class PortalMinioMiddleware {

    static final String ACCESS_KEY = "minioadmin";
    static final String SECRET_KEY = "minioadmin";
    static final String BUCKET = "mall";

    private static final GenericContainer<?> MINIO = new GenericContainer<>("minio/minio:RELEASE.2025-03-12T18-04-18Z")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", SECRET_KEY)
            .withCommand("server /data")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).forStatusCode(200));

    private static boolean started;

    private PortalMinioMiddleware() {
    }

    static synchronized void start() {
        if (started) {
            return;
        }
        MINIO.start();
        try {
            MinioClient client = MinioClient.builder().endpoint(endpoint()).credentials(ACCESS_KEY, SECRET_KEY).build();
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(BUCKET).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());
            }
        } catch (Exception e) {
            throw new IllegalStateException("初始化 MinIO 桶失败：" + e.getMessage(), e);
        }
        started = true;
    }

    static void register(DynamicPropertyRegistry registry) {
        start();
        registry.add("minio.endpoint", PortalMinioMiddleware::endpoint);
        registry.add("minio.bucketName", () -> BUCKET);
        registry.add("minio.accessKey", () -> ACCESS_KEY);
        registry.add("minio.secretKey", () -> SECRET_KEY);
    }

    static String endpoint() {
        return "http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000);
    }
}
