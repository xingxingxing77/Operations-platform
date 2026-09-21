package com.dev.mall.common.log;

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
 * WebLog 脱敏与 IP 取值单测（T-37、T-38）：纯 JVM，不需要任何中间件。
 * 这组判据的意义在于「凭据不再落盘」这件事可被断言，而不是靠 Review 时看一眼。
 */
class WebLogSanitizerTest {

    // ── T-44：/sso/getAuthCode 的响应 data 里是「当次有效验证码」，明文落盘等价于把改密凭据写进日志 ──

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

        // 默认不信任：伪造的 XFF 不能决定日志里记的来路（D27 实测过网关原样透传）
        assertEquals("192.168.100.1", WebLogAspect.resolveClientIp(request, false));
        // 显式开了才取第一跳
        assertEquals("8.8.8.8", WebLogAspect.resolveClientIp(request, true));
        // 改前的写法：容器级认证不存在时恒为 null，日志的 ip 字段一直是空的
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
}
