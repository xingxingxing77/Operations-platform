package com.dev.mall.portal.it;

import com.dev.mall.portal.util.MemberMediaKeys;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批29 乙组 Q1-a/Q1-b/Q1-d 的<b>真点</b>：会员态上传口把图真写进了本机 MinIO，并且<b>只回对象 key</b>。
 *
 * <p>🔴 为什么必须有真 MinIO：{@code MemberMediaKeysTest} 与 {@code MemberMediaGuardWiringTest} 证的是规则与接线，
 * 而「上传到底落没落到桶里」「回显里有没有 host」这两条只有连着真存储才量得出来
 * （改前的坑正是 admin 那份回了 {@code http://localhost:9000/mall/...}，把毒 host 写进了库）。
 *
 * <p>⚪ 本机 MinIO（容器 {@code mall-minio}，非 Testcontainers 起）—— 它是 dev 既有基础设施，
 * IT 只往里写自己那几枚对象并在 {@code @AfterEach} 逐枚删掉；桶策略一律不动（卡上禁令）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b29b-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class MemberFileUploadIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b29b-" + UUID.randomUUID();
    private static final long MEMBER_ID = 997_601L;
    private static final String USER = "it_media_it_user";
    private static final String PASSWORD = "it-media-" + Long.toHexString(System.nanoTime());
    /** 真正的 1×1 PNG 头 + 一点正文：魔数判定只看前 12 字节，但内容必须是一个<b>合法形状</b>的 png */
    private static final byte[] PNG_BYTES = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 1, 2, 3, 4};
    private static final Pattern KEY_IN_JSON = Pattern.compile("\"key\":\"([^\"]+)\"");

    @Autowired
    private MockMvc mockMvc;
    @Value("${minio.endpoint}")
    private String endpoint;
    @Value("${minio.bucketName}")
    private String bucketName;
    @Value("${minio.accessKey}")
    private String accessKey;
    @Value("${minio.secretKey}")
    private String secretKey;

    private final List<String> uploadedKeys = new ArrayList<>();

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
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
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    private void ensureMember() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
        MallMysqlContainer.update("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + MEMBER_ID + ", '" + USER + "', '" + cn.hutool.crypto.digest.BCrypt.hashpw(PASSWORD)
                + "', '" + USER + "', '19900007601', 1, NOW())");
    }

    private String login() throws Exception {
        ensureMember();
        String body = mockMvc.perform(post("/sso/login").param("username", USER).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private MvcResult upload(String filename, byte[] content, String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, MediaType.IMAGE_PNG_VALUE, content);
        return mockMvc.perform(multipart("/member/file/upload").file(file)
                        .header("Authorization", "Bearer " + token))
                .andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    @AfterEach
    void cleanup() {
        if (!uploadedKeys.isEmpty()) {
            MinioClient client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
            for (String key : uploadedKeys) {
                try {
                    client.removeObject(io.minio.RemoveObjectArgs.builder().bucket(bucketName).object(key).build());
                } catch (Exception e) {
                    System.err.println("清理上传对象失败（不阻断判据）key=" + key + " " + e.getClass().getName());
                }
            }
            uploadedKeys.clear();
        }
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
    }

    // ===== Q1-a + Q1-d：真落到桶里，且回显只有 key =====
    @Test
    @DisplayName("会员上传 png ⇒ 对象真写进 MinIO（回读 statObject 证实）、响应只有 member/<自己id>/… 的 key、没有任何 host")
    void uploadWritesObjectAndReturnsKeyOnly() throws Exception {
        String token = login();
        MvcResult r = upload("photo.png", PNG_BYTES, token);
        String body = r.getResponse().getContentAsString();
        assertThat(codeOf(r)).as("上传失败，响应=%s", body).isEqualTo("200");

        Matcher m = KEY_IN_JSON.matcher(body);
        assertThat(m.find()).as("响应里没有 key 字段，响应=%s", body).isTrue();
        String key = m.group(1);
        uploadedKeys.add(key);
        assertThat(MemberMediaKeys.isOwnedKey(key, MEMBER_ID))
                .as("🔴 生成的 key 必须归属会话里这个人（入库守卫认的就是这个）").isTrue();
        assertThat(body).as("🔴 Q1-d：响应里出现 host = 又把毒 URL 往库里引").doesNotContain("http://");

        // 真点：不是"接口回了 200"，而是"桶里确实有这个对象且字节数对得上"
        MinioClient client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        assertThat(client.statObject(StatObjectArgs.builder().bucket(bucketName).object(key).build()).size())
                .as("对象没真落进桶里").isEqualTo(PNG_BYTES.length);
    }

    // ===== Q1-b：魔数闸门（文件名与 contentType 都不算数）=====
    @Test
    @DisplayName("伪装成 photo.png 的 HTML ⇒ 拒（contentType/文件名都是客户端说了算），桶里不留对象")
    void disguisedScriptIsRejected() throws Exception {
        String token = login();
        byte[] html = "<html><script>alert(1)</script></html>".getBytes();
        MvcResult r = upload("photo.png", html, token);
        String body = r.getResponse().getContentAsString();

        assertThat(codeOf(r)).as("伪装件被收下了 = 公开只读桶里能存 .html，响应=%s", body).isEqualTo("404");
        // 404 是 CommonResult.validateFailed 的 body 码（ResultCode.VALIDATE_FAILED，mall-common/api/ResultCode.java:9）；
        // HTTP 状态仍是 200 —— portal 服务侧没有拦截器，这条口径与本仓其它失败体一致
        assertThat(body).contains("只允许上传图片");
        assertThat(KEY_IN_JSON.matcher(body).find()).as("被拒时不该回 key").isFalse();
    }

    // ===== 会员态：匿名不许传 =====
    @Test
    @DisplayName("不带 token 打上传口 ⇒ 未登录失败体（这条口的设计就是「零新增放行」，网关侧 /member/** 也不在名单里）")
    void anonymousUploadIsRefused() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "photo.png", MediaType.IMAGE_PNG_VALUE, PNG_BYTES);
        MvcResult r = mockMvc.perform(multipart("/member/file/upload").file(file)).andReturn();
        String body = r.getResponse().getContentAsString();

        assertThat(codeOf(r)).as("匿名就能往桶里写东西，响应=%s", body).isEqualTo("401");
        assertThat(KEY_IN_JSON.matcher(body).find()).isFalse();
    }
}
