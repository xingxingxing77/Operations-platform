package com.dev.mall.portal.it;

import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.service.sms.LoggingSmsChannel;
import com.dev.mall.portal.util.AuthCodeDigest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批29 第二步 C-4：验证码**场景隔离**、**摘要存储**、**一次性消费**、**计数按场景分桶**。
 * 判据编号沿用 {@code E:\java-agent\mall-agent-web\plan\06} §11 的 J4/J5，契约在 §2/§3。
 *
 * <p>🔴 为什么必须真 Redis（不能拿假对象糊）：J4 的洞是「两个场景的键撞在一起」，
 * 用自己写的 fake 去测它，测的其实是 fake 自己的形状 ⇒ 恒真。这里跑 {@link PortalItMiddleware} 起的真 redis:7。
 *
 * <p>🔴 夹具纪律：<b>每一次取码都换新手机号</b>。60s 间隔闸门按 {@code (scene, phone)} 分桶，
 * 同一直手机号在同一场景取第二次必被「过于频繁」挡下 —— 那是产品正确行为，拿它当判据读数就是自己造红格
 * （本类第一版就栽在这：阳性对照复用同一台手机号，读数 {@code code:500 过于频繁}，一度被误判成"场景没分桶"）。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b29c4-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        // 🔴 第三步起凭据不回显：开发/判据拿码走 logging 通道（06 §6 废掉 auth-code-echo 的替身）
        "mall.sms.channel=logging",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class AuthCodeSceneIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b29c4-" + UUID.randomUUID();
    /** 号段 199 0009 98xxx 属本类独占（97xxx 被 OwnershipGuardIT / MemberPasswordGuardIT 占） */
    private static final String PHONE_PREFIX = "199000998";

    private final List<String> phones = new ArrayList<>();
    private final List<String> usernames = new ArrayList<>();
    /**
     * 🔴 必须 static：JUnit5 每个 @Test 都新建实例，实例字段会把计数归零 ⇒ 各方法拿到**同一台手机号**，
     * 于是 60s 间隔闸门在方法之间互相挡（与类注释那条「每次取码换新手机号」是同一个坑的另一种形态）。
     */
    private static final java.util.concurrent.atomic.AtomicInteger SEQ =
            new java.util.concurrent.atomic.AtomicInteger((int) (System.nanoTime() % 500));

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private UmsMemberCacheService cacheService;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private LoggingSmsChannel loggingSmsChannel;
    @Value("${redis.database}")
    private String redisDatabase;
    @Value("${redis.key.authCode}")
    private String redisKeyAuthCode;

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

    private String freshPhone() {
        // 11 位（3 位号段 + 8 位序号），与其它 IT 的 199 段夹具同形状
        String phone = "199" + String.format("%08d", 10_000_000 + SEQ.incrementAndGet());
        phones.add(phone);
        return phone;
    }

    /**
     * 取一枚新场景的码：走真 HTTP（顺带钉 controller 的 scene 接线），码从 {@link LoggingSmsChannel} 那一侧取。
     *
     * <p>🔴 这个「只能从通道取」本身就是第三步的判据：改前是 {@code mall.member.auth-code-echo} 把码印进
     * 响应体 {@code data}，谁打到这个口谁就能改任意账号密码（06 §0.2 那颗雷）。现在断两件事 ——
     * 响应体里<b>永远不该出现 6 位数字</b>，而通道<b>确实收到了</b>那枚码。
     */
    private String fetchCode(String phone, String scene) throws Exception {
        String url = scene == null
                ? "/sso/getAuthCode?telephone=" + phone
                : "/sso/getAuthCode?telephone=" + phone + "&scene=" + scene;
        String body = mockMvc.perform(get(url)).andReturn().getResponse().getContentAsString();
        assertThat(body).as("🔴 响应体里出现 6 位数字 = auth-code-echo 那颗雷又回来了").doesNotContainPattern("\\d{6}");
        String expectScene = scene == null ? AuthCodeScene.REGISTER : scene;
        String code = loggingSmsChannel.lastCredential(expectScene);
        assertThat(code).as("通道没收到码（phone=%s, scene=%s），响应=%s", phone, scene, body).isNotNull();
        loggingSmsChannel.forget(); // 一次一条：后面的断言只能拿到<b>这次</b>取的码，不会拿到上一步残留的
        return code;
    }

    private String register(String phone, String code) throws Exception {
        String username = "it_scene_" + phone;
        usernames.add(username);
        return mockMvc.perform(post("/sso/register")
                        .param("username", username)
                        .param("password", "it-scene-pass-1")
                        .param("telephone", phone)
                        .param("authCode", code))
                .andReturn().getResponse().getContentAsString();
    }

    private String keyOf(String phone, String scene) {
        return redisDatabase + ":" + redisKeyAuthCode + ":" + scene + ":" + phone;
    }

    @AfterEach
    void cleanup() {
        for (String phone : phones) {
            cacheService.delAuthCodeAllScenes(phone);
        }
        if (!usernames.isEmpty()) {
            List<String> quoted = new ArrayList<>();
            for (String u : usernames) {
                quoted.add("'" + u + "'");
            }
            MallMysqlContainer.update("DELETE FROM ums_member WHERE username IN (" + String.join(",", quoted) + ")");
        }
    }

    // ===== J4 · 场景隔离：注册码喂进改密场景必须被拒 =====
    @Test
    @DisplayName("J4：注册场景的码在改密场景消费不掉；反向（改密码喂进注册口）也被拒；同场景必须成功（阳性对照）")
    void codesAreNotPortableBetweenScenes() throws Exception {
        String phoneA = freshPhone();
        String registerCode = fetchCode(phoneA, AuthCodeScene.REGISTER);

        // 反证：注册码 + 改密场景的摘要式子 ⇒ 必须消费失败
        assertThat(cacheService.consumeAuthCode(phoneA, AuthCodeScene.PWD_RESET,
                AuthCodeDigest.of(registerCode, phoneA, AuthCodeScene.PWD_RESET)))
                .as("🔴 注册码被改密场景接受 = 混淆代理，接上短信通道就是任意账号接管").isFalse();
        // 阳性对照：同一个码在**它自己的场景**里必须消费成功（否则上面的"被拒"只是链路坏了）
        assertThat(cacheService.consumeAuthCode(phoneA, AuthCodeScene.REGISTER,
                AuthCodeDigest.of(registerCode, phoneA, AuthCodeScene.REGISTER)))
                .as("同场景必须通过").isTrue();

        // 反证②（端到端口）：改密场景取的码喂进**注册口**必须被拒
        String phoneB = freshPhone();
        String resetCode = fetchCode(phoneB, AuthCodeScene.PWD_RESET);
        assertThat(register(phoneB, resetCode)).as("改密码喂进注册口居然通过 = 隔离只做了一半").contains("验证码错误");
        // 阳性对照②：注册场景自己取的码必须能走通注册（新手机号，避开间隔闸门）
        String phoneC = freshPhone();
        assertThat(register(phoneC, fetchCode(phoneC, AuthCodeScene.REGISTER)))
                .as("注册正向对照失败 ⇒ 这一路的『被拒』读数都没有意义").doesNotContain("验证码错误");
    }

    // ===== 摘要存储：服务端不落可反读的码 =====
    @Test
    @DisplayName("摘要存储：Redis 里那条键的值是 64 位十六进制摘要、不等于明文码；且只写了自己那个场景的键")
    void storedValueIsADigestNotThePlainCode() throws Exception {
        String phone = freshPhone();
        String code = fetchCode(phone, AuthCodeScene.REGISTER);

        String stored = redis.opsForValue().get(keyOf(phone, AuthCodeScene.REGISTER));
        assertThat(stored).as("键必须带场景段：" + keyOf(phone, AuthCodeScene.REGISTER)).isNotNull();
        assertThat(stored).as("🔴 存明文码 = 任何能读 Redis 的位置（日志/监控/被入侵的从库）都能改任意账号密码")
                .isNotEqualTo(code);
        assertThat(stored).as("摘要形状").hasSize(64).matches("[0-9a-f]{64}");
        assertThat(stored).isEqualTo(AuthCodeDigest.of(code, phone, AuthCodeScene.REGISTER));
        assertThat(redis.hasKey(keyOf(phone, AuthCodeScene.PWD_RESET)))
                .as("取一个场景的码不该顺手把另一个场景也写上").isFalse();
    }

    // ===== J5 · 一次性（读+删在 Redis 侧原子做完）=====
    @Test
    @DisplayName("J5：同一凭据消费两次，第二次必须失败，且消费后键已消失")
    void sameCodeCannotBeConsumedTwice() throws Exception {
        String phone = freshPhone();
        String code = fetchCode(phone, AuthCodeScene.REGISTER);
        String digest = AuthCodeDigest.of(code, phone, AuthCodeScene.REGISTER);

        assertThat(cacheService.consumeAuthCode(phone, AuthCodeScene.REGISTER, digest))
                .as("第一次必须成功").isTrue();
        assertThat(cacheService.consumeAuthCode(phone, AuthCodeScene.REGISTER, digest))
                .as("🔴 第二次也成功 = 先 GET 再 DEL 的竞态，同一个码可以并发用两次").isFalse();
        assertThat(redis.hasKey(keyOf(phone, AuthCodeScene.REGISTER))).as("消费后键必须已删").isFalse();
    }

    // ===== 计数器也要带场景 =====
    @Test
    @DisplayName("频控按场景分桶：同一手机号在两个场景各取一次码都放行（注册侧试错不烧改密侧配额）")
    void rateLimitCountersAreSceneScoped() throws Exception {
        String phone = freshPhone();
        assertThat(fetchCode(phone, AuthCodeScene.REGISTER)).hasSize(6);
        assertThat(fetchCode(phone, AuthCodeScene.PWD_RESET))
                .as("🔴 若计数键不带 scene，这里会回 500「验证码发送过于频繁」——那是注册侧烧掉改密侧配额的同一条根因")
                .hasSize(6);
    }

    // ===== 不破坏既有形状：H5 不传 scene 必须照旧可用 =====
    @Test
    @DisplayName("默认档兼容：不传 scene 的取码（H5 现在的打法）必须落到 register 场景并走通注册")
    void absentSceneDefaultsToRegister() throws Exception {
        String phone = freshPhone();
        String code = fetchCode(phone, null);
        assertThat(redis.hasKey(keyOf(phone, AuthCodeScene.REGISTER)))
                .as("不传 scene 时必须写进 register 键，否则 H5 注册当场死").isTrue();
        assertThat(register(phone, code)).doesNotContain("验证码错误");
    }

    // ===== 批128：计数键的 TTL（补齐 Q10 注点名的那条细分支：`incrAuthCodeCounter` 的 expire 补偿）=====

    /** 与 `UmsMemberCacheServiceImpl.counterKey` 逐字同形：库名:authCode:计数名:场景:手机号 */
    private String counterKeyOf(String phone, String scene, String counterName) {
        return redisDatabase + ":" + redisKeyAuthCode + ":" + counterName + ":" + scene + ":" + phone;
    }

    @Test
    @DisplayName("批128 判据①：首次自增的计数键必须带上窗口 TTL（count==1 分支的 expire 真执行）")
    void firstIncrementGivesCounterAWindowTtl() throws Exception {
        String phone = freshPhone();
        fetchCode(phone, AuthCodeScene.REGISTER);

        Long intervalTtl = redis.getExpire(counterKeyOf(phone, AuthCodeScene.REGISTER, "sendInterval"));
        assertThat(intervalTtl)
                .as("🔴 计数键没 TTL = 这台手机号被永久锁死（此后每次取码都被判『过于频繁』）；ttl=%s", intervalTtl)
                .isNotNull().isGreaterThan(0L).isLessThanOrEqualTo(60L);
        Long dailyTtl = redis.getExpire(counterKeyOf(phone, AuthCodeScene.REGISTER, "sendDaily"));
        assertThat(dailyTtl)
                .as("日窗计数键同理（窗口 86400）；ttl=%s", dailyTtl)
                .isNotNull().isGreaterThan(0L).isLessThanOrEqualTo(86_400L);
    }

    @Test
    @DisplayName("批128 判据②：已存在但无 TTL 的计数键（incr 成功、expire 前挂掉的残留形态）必须在下次自增时补回 TTL")
    void ttlLessCounterGetsRecompensatedOnNextIncrement() {
        String phone = freshPhone();
        String key = counterKeyOf(phone, AuthCodeScene.REGISTER, "sendInterval");
        // 手工造「incr 成功但 expire 没执行」的残留：键在、值 >1、无 TTL
        redis.opsForValue().set(key, "5");
        assertThat(redis.getExpire(key)).as("前置：残留键确实无 TTL（-1）").isEqualTo(-1L);

        cacheService.incrAuthCodeCounter(phone, AuthCodeScene.REGISTER, "sendInterval", 60);

        Long ttl = redis.getExpire(key);
        assertThat(ttl)
                .as("🔴 补偿分支（ttl<0 补 expire）没执行 = 残留键永远无 TTL，该手机号永久锁死；ttl=%s", ttl)
                .isNotNull().isGreaterThan(0L).isLessThanOrEqualTo(60L);
    }
}
