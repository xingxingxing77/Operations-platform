package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 缩略图变体 (a)（用户 2026-10-02 拍板）：会员上传口除原图外**另存一份** `!cc_350x449.<ext>` 变体
 * （MinIO 不做按需处理 ⇒ 只能上传时多存一份；键沿用库内先例 `docs/frontend/app.md`「媒体缩略图变体」节批92 取证）。
 *
 * <p>判据两条：① 真图（可解码）⇒ 原图 + 变体两枚对象都在，且变体<b>解出来就是 350×449</b>；
 * ② 不可解码的伪图（只有魔数对）⇒ 原图照旧能传、变体不产出（尽力而为，不许把主流程弄挂）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b106-placeholder-not-a-secret",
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
class MemberThumbnailVariantIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b106-" + UUID.randomUUID();
    private static final long MEMBER_ID = 997_631L;
    private static final String USER = "it_thumb_user";
    private static final String PASSWORD = "it-thumb-" + Long.toHexString(System.nanoTime());
    private static final String THUMB_SUFFIX = "!cc_350x449.png";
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

    @BeforeEach
    void fixtures() {
        removeFixtures();
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
        MallMysqlContainer.update("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + MEMBER_ID + ", '" + USER + "', '" + BCrypt.hashpw(PASSWORD, BCrypt.gensalt())
                + "', '" + USER + "', '19900007631', 1, NOW())");
    }

    @AfterEach
    void removeFixtures() {
        if (!uploadedKeys.isEmpty()) {
            MinioClient client = client();
            for (String key : uploadedKeys) {
                try {
                    client.removeObject(io.minio.RemoveObjectArgs.builder().bucket(bucketName).object(key).build());
                } catch (Exception e) {
                    System.err.println("清理对象失败（不阻断判据）key=" + key + " " + e.getClass().getName());
                }
            }
            uploadedKeys.clear();
        }
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
    }

    private MinioClient client() {
        return MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
    }

    private String login() throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", USER).param("password", PASSWORD))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private String uploadAndKey(byte[] content, String token) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "big.png", MediaType.IMAGE_PNG_VALUE, content);
        MvcResult r = mockMvc.perform(multipart("/member/file/upload").file(file)
                .header("Authorization", "Bearer " + token)).andReturn();
        String body = r.getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        assertThat(m.find() && "200".equals(m.group(1))).as("上传失败，响应=%s", body).isTrue();
        Matcher k = KEY_IN_JSON.matcher(body);
        assertThat(k.find()).as("响应里没有 key，响应=%s", body).isTrue();
        return k.group(1);
    }

    private static byte[] realPng(int w, int h) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.BLUE);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    @Test
    @DisplayName("🔴 真图上传 ⇒ 原图 + `!cc_350x449.png` 变体两枚都在，变体解出来就是 350×449")
    void uploadStoresThumbnailVariant() throws Exception {
        String token = login();
        byte[] src = realPng(700, 900);
        String key = uploadAndKey(src, token);
        uploadedKeys.add(key);
        uploadedKeys.add(key + THUMB_SUFFIX);

        assertThat(client().statObject(StatObjectArgs.builder().bucket(bucketName).object(key).build()).size())
                .as("原图没落桶").isEqualTo(src.length);

        byte[] thumb = client().getObject(GetObjectArgs.builder().bucket(bucketName).object(key + THUMB_SUFFIX).build())
                .readAllBytes();
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(thumb));
        assertThat(decoded).as("变体对象读不出图（可能根本没写）").isNotNull();
        assertThat(decoded.getWidth()).as("变体宽").isEqualTo(350);
        assertThat(decoded.getHeight()).as("变体高").isEqualTo(449);
    }

    @Test
    @DisplayName("阳性/边界：只有魔数对的伪图 ⇒ 原图照旧能传（200），变体不产出，主流程不受影响")
    void nonDecodableBufferStillUploadsWithoutVariant() throws Exception {
        String token = login();
        byte[] fake = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 1, 2, 3, 4};
        String key = uploadAndKey(fake, token);
        uploadedKeys.add(key);

        assertThat(client().statObject(StatObjectArgs.builder().bucket(bucketName).object(key).build()).size())
                .as("原图必须照旧落桶（尽力而为，不许把主流程弄挂）").isEqualTo(fake.length);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                client().statObject(StatObjectArgs.builder().bucket(bucketName).object(key + THUMB_SUFFIX).build())))
                .as("不可解码 ⇒ 不该产出变体").isNotNull();
    }
}
