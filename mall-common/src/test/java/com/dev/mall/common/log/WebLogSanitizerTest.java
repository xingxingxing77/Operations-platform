package com.dev.mall.common.log;

import com.dev.mall.common.api.CommonResult;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WebLog 脱敏与客户端 IP 取值的单测：纯 JVM 运行，不需要任何中间件。
 * 这组测试保护的行为是「凭据不再明文写进日志」——这件事必须有断言兜底，而不是靠人工 review 看一眼。
 */
class WebLogSanitizerTest {

    // ── /sso/getAuthCode 的响应 data 是当次有效的验证码，明文写进日志等价于把改密凭据写进日志 ──

    @Test
    void credentialEchoUriMatchesExactlyAndIgnoringCase() {
        assertTrue(WebLogAspect.echoesCredentialInData("/sso/getAuthCode", "/sso/getAuthCode"));
        assertTrue(WebLogAspect.echoesCredentialInData("/Sso/GetAuthCode", " /sso/getauthcode , /other "));
        assertFalse(WebLogAspect.echoesCredentialInData("/sso/login", "/sso/getAuthCode"),
                "只有回显验证码的那条 URI 需要遮 data，/sso/login 的响应键名本来就是 token/tokenHead");
        assertFalse(WebLogAspect.echoesCredentialInData("/mall-portal/sso/getAuthCode", "/sso/getAuthCode"),
                "全路径相等匹配，不做后缀猜测");
        assertFalse(WebLogAspect.echoesCredentialInData(null, "/sso/getAuthCode"));
        assertFalse(WebLogAspect.echoesCredentialInData("/sso/getAuthCode", ""), "清单为空即整体关闭");
    }

    @Test
    void dataKeyIsMaskedOnlyWhenPresentedAsSensitive() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("code", 200);
        resp.put("message", "获取验证码成功");
        resp.put("data", "555615");

        Map<String, Object> plain = (Map<String, Object>) WebLogSanitizer.mask(resp,
                WebLogSanitizer.DEFAULT_EXACT_KEYS, 2000);
        assertEquals("555615", plain.get("data"), "默认表不含 data ⇒ 其它接口的响应不能被遮掉");

        Map<String, Object> masked = (Map<String, Object>) WebLogSanitizer.mask(resp,
                Set.of("data"), 2000);
        assertEquals(WebLogSanitizer.MASKED, masked.get("data"));
        assertEquals(200, masked.get("code"), "同级非敏感字段不受影响");
        assertEquals("555615", resp.get("data"), "必须返回新树，不能就地改响应对象");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void masksExactAndDerivedCredentialKeys() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", "b1probea");
        body.put("password", "Probe123");
        body.put("authCode", "123456");
        body.put("userPassword", "Probe123");
        body.put("refreshToken", "abc.def.ghi");
        body.put("code", 200);

        Map<String, Object> masked = asMap(WebLogSanitizer.mask(body, WebLogSanitizer.DEFAULT_EXACT_KEYS, 2000));

        assertEquals("b1probea", masked.get("username"));
        assertEquals(WebLogSanitizer.MASKED, masked.get("password"));
        assertEquals(WebLogSanitizer.MASKED, masked.get("authCode"));
        // 子串匹配兜住派生命名（userPassword / refreshToken），否则加一个新字段名就漏一次
        assertEquals(WebLogSanitizer.MASKED, masked.get("userPassword"));
        assertEquals(WebLogSanitizer.MASKED, masked.get("refreshToken"));
        // 业务 code 不能被误遮：遮了以后日志里再也分不清成功失败
        assertEquals(200, masked.get("code"));
    }

    @Test
    void masksNestedResponseTokenWithoutTouchingTheOriginal() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", "3f2a-uuid-token");
        data.put("tokenHead", "Bearer ");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("code", 200);
        result.put("data", data);

        Object masked = WebLogSanitizer.mask(result, WebLogSanitizer.DEFAULT_EXACT_KEYS, 2000);

        assertEquals(WebLogSanitizer.MASKED, asMap(asMap(masked).get("data")).get("token"));
        // 响应对象本身还要继续返回给调用方：就地改写会把 token 从响应里抹掉，变成业务故障
        assertEquals("3f2a-uuid-token", data.get("token"));
    }

    @Test
    void masksInsideCollectionsToo() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("secretKey", "minioadmin");
        List<Object> list = List.of(item, "plain");

        List<Object> masked = (List<Object>) WebLogSanitizer.mask(list, WebLogSanitizer.DEFAULT_EXACT_KEYS, 2000);

        assertEquals(WebLogSanitizer.MASKED, asMap(masked.get(0)).get("secretKey"));
        assertEquals("plain", masked.get(1));
    }

    @Test
    void truncatesLongValuesAndLeavesShortOnes() {
        String huge = "x".repeat(5000);
        String out = (String) WebLogSanitizer.mask(huge, Set.of(), 200);
        assertTrue(out.startsWith("xxx"));
        assertTrue(out.endsWith("(truncated,5000)"), out);
        assertEquals(200 + "...(truncated,5000)".length(), out.length());
        assertEquals("short", WebLogSanitizer.mask("short", Set.of(), 200));
    }

    @Test
    void pojoAndNullAreConvertedSafely() {
        assertNull(WebLogSanitizer.toJsonLike(null));
        assertEquals("plain", WebLogSanitizer.toJsonLike("plain"));
        assertInstanceOf(Map.class, WebLogSanitizer.toJsonLike(new SampleBean("alice", "s3cr3t")));
    }

    @Test
    void clientIpIgnoresForwardedForByDefault() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mall-portal/sso/login");
        request.setRemoteAddr("192.168.100.1");
        request.addHeader("X-Forwarded-For", "8.8.8.8, 9.9.9.9");

        // 默认不信任 X-Forwarded-For：客户端可以伪造该头，不能让它决定日志里记的来源 IP
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(request, false, ""));
        // 开关打开也不直接取 X-Forwarded-For 的第一跳：对端地址不在可信代理清单里时，照样退回对端地址，
        // 否则日志里的来源 IP 会被客户端自填的头（如 8.8.8.8）篡改
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(request, true, ""));
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(request, true, "127.0.0.9"));
        // 无容器级认证时 getRemoteUser 恒为 null：来源 IP 的解析若依赖它，日志的 ip 字段将一直为空
        assertNull(request.getRemoteUser());
        assertFalse(WebLogSanitizer.isSensitive("pageSize", WebLogSanitizer.DEFAULT_EXACT_KEYS));
        assertFalse(WebLogSanitizer.isSensitive("keyword", WebLogSanitizer.DEFAULT_EXACT_KEYS));
    }

    public static class SampleBean {
        private final String username;
        private final String password;

        public SampleBean(String username, String password) {
            this.username = username;
            this.password = password;
        }

        public String getUsername() {
            return username;
        }

        public String getPassword() {
            return password;
        }
    }

    // ─────────────── 字段级 @SensitiveField 注解 ───────────────
    // 三条测试合起来构成完整保护：① 标注字段即使名字不在任何内置表里也被遮 ② 同对象的未标注字段不受影响 ③ 内置名字表不因注解而失效。

    /** 测试载体：{@code smsCode} 这个名字不在 DEFAULT_EXACT_KEYS 里，也不命中 SUBSTR_KEYS 的任何子串 */
    public static class AnnotatedProbe {
        private final String username;
        @SensitiveField
        private final String smsCode;

        public AnnotatedProbe(String username, String smsCode) {
            this.username = username;
            this.smsCode = smsCode;
        }

        public String getUsername() {
            return username;
        }

        public String getSmsCode() {
            return smsCode;
        }
    }

    @Test
    void annotatedFieldIsMaskedEvenThoughNameIsInNoBuiltinTable() {
        // 前置：名字表确实不认识 smsCode（否则这条测试测的还是名字表，不是注解）
        assertFalse(WebLogSanitizer.isSensitive("smsCode", WebLogSanitizer.DEFAULT_EXACT_KEYS),
                "前置：smsCode 必须不在内置表里，否则这条判据恒真");

        // 故意套一层 CommonResult：真实响应都由它包装，而泛型 T 在运行期已被擦除，
        // 只有按运行时对象递归才拿得到里面那个 DTO 的注解（扫类结构会停在这一层）。
        // 再套一层 Object[]：切面传进来的是 joinPoint.getArgs()，本身就是数组，
        // 数组若被当普通类型跳过，整棵参数树就扫不到了。
        Object[] args = {CommonResult.success(new AnnotatedProbe("alice", "123456"))};
        CommonResult<?> wrapped = (CommonResult<?>) args[0];
        Set<String> annotated = WebLogSanitizer.annotatedSensitiveKeys(args);
        assertTrue(annotated.contains("smscode"), "注解字段名要能从 Object[]→CommonResult→DTO 的对象图里被收集到，实际=" + annotated);

        Set<String> keys = new java.util.HashSet<>(WebLogSanitizer.DEFAULT_EXACT_KEYS);
        keys.addAll(annotated);
        Map<String, Object> masked = asMap(WebLogSanitizer.mask(WebLogSanitizer.toJsonLike(wrapped), keys, 2000));
        assertEquals(WebLogSanitizer.MASKED, asMap(masked.get("data")).get("smsCode"),
                "标了 @SensitiveField 的字段必须被遮，与字段名无关");
    }

    @Test
    void unannotatedSiblingFieldStaysPlain() {
        // 对照：同一对象里没标注的字段不能被一起遮掉（否则「全部遮蔽」的实现也能让上一条测试通过）
        CommonResult<?> wrapped = CommonResult.success(new AnnotatedProbe("alice", "123456"));
        Set<String> keys = new java.util.HashSet<>(WebLogSanitizer.DEFAULT_EXACT_KEYS);
        keys.addAll(WebLogSanitizer.annotatedSensitiveKeys(wrapped));

        Map<String, Object> masked = asMap(WebLogSanitizer.mask(WebLogSanitizer.toJsonLike(wrapped), keys, 2000));
        assertEquals("alice", asMap(masked.get("data")).get("username"), "未标注的同级字段要原样保留");
    }

    @Test
    void annotatedKeysDoNotReplaceBuiltinTableForMapPayloads() {
        // 注解替代不了名字表：/sso/login 的入参是 @RequestParam、响应是 Map（token/tokenHead），
        // 两端都没有可标注的字段，从 Map 里收集到的注解键必然为空，这一路只能靠键名匹配。
        // 这条测试钉住的是：引入注解机制后，内置名字表不能被删除。
        Map<String, Object> loginArgs = new LinkedHashMap<>();
        loginArgs.put("username", "b1probea");
        loginArgs.put("password", "Probe123");
        assertTrue(WebLogSanitizer.annotatedSensitiveKeys(loginArgs).isEmpty(),
                "Map 形状没有字段可标注 ⇒ 收集结果必须为空（它只能靠名字表）");

        Map<String, Object> masked = asMap(WebLogSanitizer.mask(loginArgs, WebLogSanitizer.DEFAULT_EXACT_KEYS, 2000));
        assertEquals(WebLogSanitizer.MASKED, masked.get("password"), "Map 形状的登录口令仍必须被名字表遮住");
        assertEquals("b1probea", masked.get("username"));
    }
}
