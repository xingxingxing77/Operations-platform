package com.dev.mall.portal.it;

import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.portal.constant.AuthCodeScene;
import com.dev.mall.portal.service.UmsMemberCacheService;
import com.dev.mall.portal.service.sms.LoggingSmsChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批29 第三步 C-2/C-3 <b>找回密码链路的端到端形状</b>（契约 {@code E:\java-agent\mall-agent-web\plan\06}
 * §2/§3/§4/§5，判据 J3/J4/J5/J6 的 B 链路那半）。真 MySQL + 真 Redis（{@link PortalItMiddleware}）。
 *
 * <p>🔴 为什么这几条必须真上下文：J3 断的是<b>两个分支的响应字节相同</b>（假对象测不到 HTTP 序列化），
 * J5 断的是<b>Redis 侧原子消费</b>（自己写的桩必然恒真），J6 断的是<b>会话真的被踢</b>
 * （{@code StpMemberUtil} 要 sa-token 上下文，纯单测里抛出来的异常形状跟真缺陷一模一样）。
 *
 * <p>🔴 夹具纪律（沿用第二步那次假红的教训）：<b>每个用例一台新手机号</b> —— 发码与找回都过 60s 间隔闸门，
 * 复用同号会在断言之前先被产品行为挡下。{@code SEQ} 必须 static（JUnit5 每条方法新建实例）。
 *
 * <p>⚪ 台账口径：本类跑绿只证明<b>我方代码形状</b>。通道是 {@code logging}（凭据进日志不进接口），
 * 真投递「通道未验」；且两条新口<b>没进网关白名单</b> ⇒ 经网关打它们仍是 401，那是第 4 步的事。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b29c3-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
        // 凭据只进日志的本地通道（06 §6 废掉 auth-code-echo 之后的正规开发口子）
        "mall.sms.channel=logging",
        "seckill.preheat-scan-ms=3600000",
        "seckill.cancel-sweep-ms=3600000",
        "seckill.reconcile-scan-ms=3600000",
})
@AutoConfigureMockMvc
class PasswordResetFlowIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b29c3-" + UUID.randomUUID();
    private static final long MEMBER_ID = 997_501L;
    private static final String SEED_PASSWORD = "it-seed-" + Long.toHexString(System.nanoTime());
    private static final String NEW_PASSWORD = "it-reset-new-1";
    /** 号段与本仓其它 IT 错开：本类用 199 + 2xxxxxxx */
    private static final AtomicInteger SEQ = new AtomicInteger((int) (System.nanoTime() % 500));

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private LoggingSmsChannel loggingSmsChannel;
    @Autowired
    private UmsMemberCacheService cacheService;

    private final List<String> phones = new ArrayList<>();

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

    /** 落一台会员，返回它的手机号（每个用例一台，避开 60s 间隔闸门） */
    private String newMember() throws Exception {
        String phone = freshPhone();
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
        MallMysqlContainer.update("INSERT INTO ums_member (id, username, password, nickname, phone, status, create_time)"
                + " VALUES (" + MEMBER_ID + ", 'it_reset_user', '"
                + BCrypt.hashpw(SEED_PASSWORD, BCrypt.gensalt()) + "', 'it_reset_user', '" + phone + "', 1, NOW())");
        cacheService.delMember(MEMBER_ID); // 上一台号的会话缓存可能还带着旧手机号，必须清
        return phone;
    }

    private String freshPhone() {
        String phone = "199" + String.format("%08d", 20_000_000 + SEQ.incrementAndGet());
        phones.add(phone);
        return phone;
    }

    private MvcResult requestReset(String telephone) throws Exception {
        return mockMvc.perform(post("/sso/password/reset/request")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"telephone\":\"" + telephone + "\"}"))
                .andReturn();
    }

    /**
     * 从通道那一侧取回刚下发的凭据。
     * 🔴 只能从通道取，不能从响应体取 —— 「凭据印进 HTTP 响应」正是第三步要消灭的那个形状。
     * 先 {@code forget()} 是为了让「读到码」等价于「<b>这次</b>请求真投递了」，而不是上一步的残留
     * （被频控挡下时通道不会收到东西，不清就会拿旧码继续跑，判据变假绿）。
     */
    private String requestAndTakeToken(String phone) throws Exception {
        loggingSmsChannel.forget();
        MvcResult r = requestReset(phone);
        assertThat(codeOf(r)).as("C-2 这一步失败，响应=%s", r.getResponse().getContentAsString()).isEqualTo("200");
        String token = loggingSmsChannel.lastCredential(AuthCodeScene.PWD_RESET);
        assertThat(token).as("通道没收到 reset 凭据 ⇒ 后面所有断言都没有对象").isNotNull();
        return token;
    }

    private MvcResult confirmReset(String telephone, String token, String newPassword) throws Exception {
        return mockMvc.perform(post("/sso/password/reset/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"telephone\":\"" + telephone + "\",\"resetToken\":\"" + token
                                + "\",\"newPassword\":\"" + newPassword + "\"}"))
                .andReturn();
    }

    private static String codeOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-CODE:" + r.getResponse().getContentAsString();
    }

    private static String messageOf(MvcResult r) throws Exception {
        Matcher m = Pattern.compile("\"message\":\"([^\"]*)\"").matcher(r.getResponse().getContentAsString());
        return m.find() ? m.group(1) : "NO-MESSAGE:" + r.getResponse().getContentAsString();
    }

    private String login(String password) throws Exception {
        String body = mockMvc.perform(post("/sso/login").param("username", "it_reset_user").param("password", password))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"token\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("登录没拿到 token，响应=%s", body).isTrue();
        return m.group(1);
    }

    private int infoCodeOf(String token) throws Exception {
        String body = mockMvc.perform(get("/sso/info").header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString();
        Matcher m = Pattern.compile("\"code\":(\\d+)").matcher(body);
        assertThat(m.find()).as("/sso/info 没回 CommonResult 形状，响应=%s", body).isTrue();
        return Integer.parseInt(m.group(1));
    }

    @AfterEach
    void cleanup() {
        MallMysqlContainer.update("DELETE FROM ums_member WHERE id=" + MEMBER_ID);
        for (String phone : phones) {
            cacheService.delResetToken(phone);
            cacheService.delAuthCodeAllScenes(phone);
        }
        phones.clear();
    }

    // ===== J3 · 反枚举：两种手机号的响应<b>逐字节相同</b> =====
    @Test
    @DisplayName("J3：已注册与未注册手机号打 C-2，响应字节完全相同；但只有已注册的那个真拿到凭据（阳性对照）")
    void requestResponseIsByteIdenticalForBothBranches() throws Exception {
        String registered = newMember();
        String ghost = freshPhone(); // 库里没有这台号，也不发码 ⇒ 走「静默返回」那一支

        loggingSmsChannel.forget();
        MvcResult hit = requestReset(registered);
        String token = loggingSmsChannel.lastCredential(AuthCodeScene.PWD_RESET);
        assertThat(token).as("前置不成立：已注册的号没拿到凭据，那 J3 的『相同』就是两个空响应比大小").isNotNull();
        assertThat(token).as("256bit token = base64url 43 字符").hasSize(43);

        loggingSmsChannel.forget();
        MvcResult miss = requestReset(ghost);
        assertThat(loggingSmsChannel.lastCredential(AuthCodeScene.PWD_RESET))
                .as("🔴 未注册的号也产了凭据 = 白送一次投递，且两分支的行为差异会从配额上漏出来").isNull();

        assertThat(miss.getResponse().getContentAsByteArray())
                .as("🔴 两条响应的字节必须完全一致（含 message），差一个字符就是账号枚举器")
                .isEqualTo(hit.getResponse().getContentAsByteArray());
        assertThat(messageOf(hit)).isEqualTo("若该手机号已注册，重置凭据已发送");
        assertThat(hit.getResponse().getContentAsString())
                .as("凭据绝不出现在响应体（那是 auth-code-echo 那颗雷的形状）").doesNotContain(token);
    }

    // ===== 端到端：申请 → 确认 → 新密码可登录、旧密码失效、旧会话被踢（J5/J6 的 B 链路那半）=====
    @Test
    @DisplayName("B 链路跑通：改到库里、旧口令登不进、新口令能登、改前的 token 立刻 401（J6-B）")
    void resetChainWorksEndToEnd() throws Exception {
        String phone = newMember();
        String liveToken = login(SEED_PASSWORD);
        assertThat(infoCodeOf(liveToken)).as("前置：改密前这条会话是活的").isEqualTo(200);

        String credential = requestAndTakeToken(phone);
        MvcResult confirmed = confirmReset(phone, credential, NEW_PASSWORD);
        assertThat(codeOf(confirmed)).as("确认步骤失败，响应=%s", confirmed.getResponse().getContentAsString())
                .isEqualTo("200");

        assertThat(infoCodeOf(liveToken))
                .as("🔴 找回改完密，改前那条 token 还能用 = 改了等于没改（06 §4）").isEqualTo(401);
        assertThat(infoCodeOf(login(NEW_PASSWORD))).as("阳性对照：新口令能登录并读到信息").isEqualTo(200);
        String staleLogin = mockMvc.perform(post("/sso/login")
                        .param("username", "it_reset_user").param("password", SEED_PASSWORD))
                .andReturn().getResponse().getContentAsString();
        assertThat(staleLogin).as("🔴 旧口令还能登 = 库里根本没改过来，响应=%s", staleLogin).doesNotContain("\"token\"");
    }

    // ===== J5 · 同一枚凭据不能用第二次 =====
    @Test
    @DisplayName("J5：同一枚 reset 凭据消费两次，第二次必须红，且第二次不许把密码又改掉")
    void tokenIsSingleUse() throws Exception {
        String phone = newMember();
        String credential = requestAndTakeToken(phone);

        assertThat(codeOf(confirmReset(phone, credential, NEW_PASSWORD))).isEqualTo("200");
        MvcResult second = confirmReset(phone, credential, "attacker-pass-9");
        assertThat(codeOf(second)).as("🔴 同一枚凭据消费两次 = 不是原子 GETDEL，链路被重放").isEqualTo("500");
        assertThat(messageOf(second)).isEqualTo("重置凭据无效或已过期，请重新申请");

        assertThat(infoCodeOf(login(NEW_PASSWORD))).as("第二次没改掉密码（新口令仍是第一次那个）").isEqualTo(200);
    }

    // ===== J4 · 场景隔离的<b>服务层完整形态</b>（第二步只钉了缓存层那半）=====
    @Test
    @DisplayName("J4：register 场景的 6 位码喂进 C-3 必须被拒（两场景凭据不通用），且失败文案与「没这号」同一句")
    void registerCodeCannotOpenTheResetConfirmDoor() throws Exception {
        String phone = newMember();
        loggingSmsChannel.forget();
        mockMvc.perform(get("/sso/getAuthCode?telephone=" + phone + "&scene=" + AuthCodeScene.REGISTER)).andReturn();
        String sixDigit = loggingSmsChannel.lastCredential(AuthCodeScene.REGISTER);
        assertThat(sixDigit).as("前置：注册场景确实取到了码").isNotNull();

        MvcResult r = confirmReset(phone, sixDigit, "crossed-the-line-9");
        assertThat(codeOf(r)).as("注册码喂进找回口居然通过 = 混淆代理").isEqualTo("500");
        assertThat(messageOf(r))
                .as("🔴 与「token 不对」同一句 —— 不能从文案区分出「这台号有在途凭据」").isEqualTo("重置凭据无效或已过期，请重新申请");
    }

    // ===== 06 §3 弱绑定：来源 IP 变了不拒 =====
    @Test
    @DisplayName("弱绑定：申请与确认来自不同 IP 仍能改成（现状匿名流量共用源 IP，硬绑会挡死真实用户）")
    void ipChangeDoesNotBlockConfirm() throws Exception {
        String phone = newMember();
        String credential = requestAndTakeToken(phone);

        MvcResult r = mockMvc.perform(post("/sso/password/reset/confirm")
                        .with(req -> {
                            req.setRemoteAddr("9.9.9.9"); // 申请那一步是 127.0.0.1
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"telephone\":\"" + phone + "\",\"resetToken\":\"" + credential
                                + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}"))
                .andReturn();

        assertThat(codeOf(r)).as("IP 变了就被拒 = 把「源 IP 不可信」这件事算在用户头上").isEqualTo("200");
        assertThat(infoCodeOf(login(NEW_PASSWORD))).isEqualTo(200);
    }

    // ===== 06 §4 · A 链路改密要作废在途的找回凭据 =====
    @Test
    @DisplayName("A 链路改完密，手上那枚还没用掉的找回 token 必须失效（否则旧钥匙留着）")
    void loggedInPasswordChangeRevokesInFlightResetToken() throws Exception {
        String phone = newMember();
        String session = login(SEED_PASSWORD);
        String credential = requestAndTakeToken(phone);

        mockMvc.perform(post("/sso/password/update").header("Authorization", "Bearer " + session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"oldPassword\":\"" + SEED_PASSWORD + "\",\"newPassword\":\"" + NEW_PASSWORD + "\"}"))
                .andReturn();

        assertThat(messageOf(confirmReset(phone, credential, "third-device-pass-9")))
                .as("🔴 改过密码之后那枚在途 token 还能用 = 换锁没换钥匙").isEqualTo("重置凭据无效或已过期，请重新申请");
    }
}
