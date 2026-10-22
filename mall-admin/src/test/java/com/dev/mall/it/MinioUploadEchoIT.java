package com.dev.mall.it;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MinIO 上传链路的集成测试：把「上传 → 回显 URL → 取回对象」三步从手工 curl 验证搬进 JVM。
 *
 * <p>钉的缺陷形状是<b>回显串的 host</b>：{@code MinioController.java:95} 用
 * {@code ENDPOINT + "/" + BUCKET_NAME + "/" + objectName} 拼出给前端的 {@code data.url}，
 * 而 {@code minio.endpoint} 在 {@code application.yml:72} 写的是 {@code http://localhost:9000}，
 * 换任何非本机入口部署就会上传成功但图打不开。所以这里<b>刻意把 endpoint 指到容器随机映射出来的地址</b>
 * （端口必然不是 9000），断两件事：① 回显 host 跟着配置走；② 那个地址真能取回逐字节相同的对象。
 *
 * <p>断言的有效性验证过：把 {@code MinioController} 的拼接处换成硬编码 {@code http://localhost:9000/...} 后，
 * 本类第一条用例必须失败——否则说明断言恒真，测不到目标缺陷。
 *
 * <p>上下文配置同 {@code mall-portal} 的 {@code PortalHttpChainIT}：profile 用 {@code it} 绕开
 * {@code application-dev.yml:12} 那条<b>没有 optional: 前缀</b>的 {@code spring.config.import: nacos:}；
 * {@code sa-token.jwt-secret-key} 与 {@code mall.internal.token} 都刻意无默认值（fail-loud），测试只给临时占位串，
 * 不把任何像凭据的字面量写进仓库。admin 侧有登录拦截器：本类靠 {@code AdminItAuthSeam}
 * （类级 {@code @Import}）给每个请求补一个真会话，上传用例在<b>已登录态</b>下执行，业务语义与匿名调用一致。
 * 鉴权本身的验证在 {@code AdminAuthGuardIT}，不要混进本类。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-trans-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
        "minio.bucketName=" + MinioUploadEchoIT.BUCKET,
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 登录 seam：本类请求默认带已登录 token（业务断言不受鉴权拦截影响）
class MinioUploadEchoIT {

    /** 桶名也刻意不沿用仓库默认 {@code mall}：回显 URL 的路径段必须跟着 {@code minio.bucketName} 走 */
    static final String BUCKET = "mall-it";

    private static final String TEST_ONLY_JWT_SECRET = "it-transient-" + UUID.randomUUID();

    /** 头 8 字节是 PNG 签名 —— detectImageExtension 只看魔数（{@code MinioController.java:119-140}）；
     *  余下 56 字节互不相同，好让「取回的字节完全一致」这条断言不是恒真 */
    private static final byte[] PROBE_PNG = probePng();

    /** 服务端生成的对象名形状：日期段 + 32 位无横线 UUID + 按魔数判出的扩展名 */
    private static final Pattern OBJECT_KEY = Pattern.compile("^(\\d{8})/([0-9a-f]{32})\\.(png|jpg|gif|bmp|webp)$");

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
        // 这一条是整组断言的支点：仓库配置写死 localhost:9000，这里换成容器映射地址，回显必须跟着变
        registry.add("minio.endpoint", AdminItMiddleware::minioEndpoint);
    }

    @Test
    void uploadedUrlHostFollowsConfiguredEndpointInsteadOfTheRepoDefault() throws Exception {
        String configured = AdminItMiddleware.minioEndpoint();
        URI endpoint = URI.create(configured);
        // 前提守卫：容器端口若恰好是 9000，那条「host 跟着配置走」就退化成恒真
        assertThat(endpoint.getPort()).as("夹具端口不能撞上仓库默认值 9000，否则反证失效").isNotEqualTo(9000);

        String body = mockMvc.perform(multipart("/minio/upload")
                        .file(new MockMultipartFile("file", "b9-probe.png", "text/plain", PROBE_PNG)))
                .andExpect(status().isOk())
                // 该服务的失败体形状：HTTP 200 也会带着 code:500/404，所以必须同时读 body 的 code
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();

        String url = JsonPath.read(body, "$.data.url");
        assertThat(url)
                .as("data.url 的 host 必须来自 minio.endpoint（当前注入 = %s）", configured)
                .startsWith(configured + "/" + BUCKET + "/");
        assertThat(URI.create(url).getPort())
                .as("回显串里不该出现仓库默认的 9000")
                .isEqualTo(endpoint.getPort());
        // 对象名由服务端重写、扩展名按文件头魔数判定（与早期黑盒验证得到的形状一致）
        String objectKey = url.substring((configured + "/" + BUCKET + "/").length());
        Matcher m = OBJECT_KEY.matcher(objectKey);
        assertThat(m.matches()).as("对象名形状 yyyyMMdd/32位hex.扩展名，实测 " + objectKey).isTrue();
        assertThat(m.group(3)).as("客户端 contentType 报 text/plain，扩展名只能由文件头决定").isEqualTo("png");
        String echoedName = JsonPath.read(body, "$.data.name");
        assertThat(echoedName).isEqualTo("b9-probe.png");
    }

    @Test
    void returnedUrlServesTheSameBytesFromThePublicReadBucket() throws Exception {
        String url = uploadAndReturnUrl();
        HttpResponse<byte[]> fetched = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

        // 匿名可读 = 首次上传时那段桶策略真被应用了；这条同时是上一条用例的正向对照
        // （链路坏 / 桶没建起来 / host 不对，它一定取不到 200）
        assertThat(fetched.statusCode()).as("回显 URL 匿名可读：" + url).isEqualTo(200);
        assertThat(MediaType.parseMediaType(fetched.headers().firstValue("Content-Type").orElse(""))
                .includes(MediaType.IMAGE_PNG)).isTrue();
        assertThat(fetched.body()).isEqualTo(PROBE_PNG);
    }

    private String uploadAndReturnUrl() throws Exception {
        String body = mockMvc.perform(multipart("/minio/upload")
                        .file(new MockMultipartFile("file", "b9-probe.png", "text/plain", PROBE_PNG)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.data.url");
    }

    @Test
    void uploadAlsoStoresThumbnailVariantAtCcKey() throws Exception {
        // 缩略图变体：后台上传口与会员上传口行为一致——上传时另存 `!cc_350x449.<ext>`。
        // 用真图（可解码）：伪图走 best-effort 不产出变体，测不到这条。
        byte[] src = realPng(700, 900);
        String body = mockMvc.perform(multipart("/minio/upload")
                        .file(new MockMultipartFile("file", "big.png", MediaType.IMAGE_PNG_VALUE, src)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn().getResponse().getContentAsString();
        String url = JsonPath.read(body, "$.data.url");

        HttpResponse<byte[]> fetched = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(url + "!cc_350x449.png")).timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(fetched.statusCode()).as("变体对象匿名可读（桶策略）：%s!cc_350x449.png", url).isEqualTo(200);
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(fetched.body()));
        assertThat(decoded).as("变体对象读不出图（可能根本没写）").isNotNull();
        assertThat(decoded.getWidth()).isEqualTo(350);
        assertThat(decoded.getHeight()).isEqualTo(449);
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

    private static byte[] probePng() {
        byte[] probe = new byte[64];
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            probe[i] = (byte) signature[i];
        }
        for (int i = signature.length; i < probe.length; i++) {
            probe[i] = (byte) (i * 7 + 1);
        }
        return probe;
    }
}
