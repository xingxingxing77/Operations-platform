package com.dev.mall.it;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.annotation.PlatformOnly;
import com.dev.mall.admin.merchant.account.security.MerchantAuthInterceptor;
import com.dev.mall.admin.merchant.account.security.MerchantScopeContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-MT6 商家作用域静态闸（不启动容器，属默认测试 {@code mvn -o test}）：
 * 按 {@code docs/backend/merchant-endpoint-inventory.md} §2 的商家面清单逐行核对
 * {@code mall-admin} 的 {@code /merchant/**} 控制器。
 *
 * <p>口径：
 * <ol>
 *   <li>清单 §2 的商家面接口（M1/M2/M4/M5/M9 共 35 行）与源码 {@code /merchant/**} 映射双向一致——
 *       清单有代码无 ⇒ 违规；代码有清单无（含“偷偷新增导出/批量接口”）⇒ 违规；</li>
 *   <li>除公开登录口 {@code POST /merchant/login} 与公开注册口 {@code POST /merchant/register} 外，
 *       每个商家面 handler 必须带 {@code @MerchantScoped}
 *       （类或方法）且方法体内显式取 {@code MerchantContext.require()}（两个委托白名单见下）；</li>
 *   <li>平台 {@code /admin/merchant/**} 的 handler 必须带 {@code @PlatformOnly}；</li>
 *   <li>选择器自证：现场至少扫到 35 个商家面 handler；</li>
 *   <li>阳性对照走内存/临时夹具：同一把刀喂「缺注解」「带注解但不取上下文」「清单外新增接口」必须逐条报出；
 *       另验证 {@link MerchantScopeContract} 对缺注解控制器抛错、对已标注控制器放行。</li>
 * </ol>
 */
class MerchantScopeScanTest {

    private static final Pattern CLASS_MAPPING =
            Pattern.compile("@RequestMapping\\(\\s*(?:value\\s*=\\s*)?\"([^\"]*)\"");
    private static final Pattern CLASS_NAME = Pattern.compile("\\bclass\\s+(\\w+)");
    private static final Pattern METHOD_MAPPING =
            Pattern.compile("@RequestMapping\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern REQUEST_METHOD = Pattern.compile("RequestMethod\\.(GET|POST|PUT|DELETE|PATCH)");
    private static final Pattern MAPPING_VALUE = Pattern.compile("(?:value\\s*=\\s*)?\"([^\"]*)\"");
    private static final Pattern MERCHANT_SCOPED_ANNO = Pattern.compile("@MerchantScoped\\b");
    private static final Pattern PLATFORM_ONLY_ANNO = Pattern.compile("@PlatformOnly\\b");
    private static final Pattern CONTEXT_REQUIRE =
            Pattern.compile("MerchantContext\\s*\\.\\s*require\\s*\\(");
    private static final Pattern METHOD_NAME = Pattern.compile("(?<!@)\\b([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern INVENTORY_INNER_PATH =
            Pattern.compile("(GET|POST|PUT|DELETE|PATCH)\\s+(/[A-Za-z0-9_./{}-]+)");

    /**
     * 委托白名单：登出只注销当前令牌；上传入口委托 uploadForMerchant（其内部再取 MerchantContext.require()）；
     * 菜单只返回 realm='merchant' 的菜单定义行（无商家数据，不按商家过滤，SQL 固定过滤见 MerchantMenuDao）。
     */
    private static final Set<String> SCOPE_DELEGATES = Set.of(
            "MerchantAuthController#logout",
            "MerchantAuthController#menus",
            "MerchantMinioController#upload");

    private static final String INVENTORY_FILE =
            "docs/backend/merchant-endpoint-inventory.md";

    private record InventoryRow(String id, String method, String path, String negativeCases) {
    }

    private record Handler(String controller, String javaMethod, String httpMethod, String path,
                           boolean scoped, boolean platformOnly, boolean usesContext) {
        String key() {
            return httpMethod + " " + path;
        }

        String who() {
            return controller + "#" + javaMethod;
        }
    }

    private record ParsedController(String controller, String className, String classPath,
                                    boolean classScoped, boolean classPlatformOnly, List<Handler> handlers) {
    }

    @Test
    @DisplayName("清单 §2 与源码 /merchant/** 双向一致；每个商家接口有作用域注解与 MerchantContext.require()")
    void everyMerchantEndpointIsScopedAndRegisteredInInventory() throws IOException {
        Path root = OpsApiProjectionGenerator.findRoot();
        List<InventoryRow> inventory = parseInventory(root.resolve(INVENTORY_FILE));
        List<ParsedController> controllers = parseControllers(root.resolve("mall-admin/src/main/java/com/dev/mall/admin"));

        List<Handler> handlers = new ArrayList<>();
        List<Handler> platformHandlers = new ArrayList<>();
        for (ParsedController c : controllers) {
            for (Handler h : c.handlers()) {
                if (h.path().equals("/merchant") || h.path().startsWith("/merchant/")) {
                    handlers.add(h);
                }
                if (h.path().equals("/admin/merchant") || h.path().startsWith("/admin/merchant/")) {
                    platformHandlers.add(h);
                }
            }
        }

        // 选择器自证：现数 35 个商家面 handler（M1 5 + M2 11 + M4 3 + M5 4 + M9 12）。少了说明解析器瞎了。
        assertThat(inventory).as("清单 §2 商家面表格解析没吃进足够的行").hasSize(35);
        assertThat(handlers).as("源码里扫到的 /merchant/** handler 少于 35 个，别信零违规")
                .hasSizeGreaterThanOrEqualTo(35);
        assertThat(platformHandlers).as("源码里至少要有 /admin/merchant/** 的平台管理 handler").isNotEmpty();

        List<String> violations = checkMerchantHandlers(handlers, inventory);
        assertThat(violations).as("商家作用域静态扫描违规").isEmpty();

        List<String> platformViolations = checkPlatformHandlers(platformHandlers);
        assertThat(platformViolations).as("平台商家管理接口缺 @PlatformOnly").isEmpty();

        // 清单每行都必须写负向用例编号（Nxx），否则“每个接口至少一条负向用例”在清单层就落空
        List<String> missingNegative = inventory.stream()
                .filter(r -> r.negativeCases() == null || !r.negativeCases().matches(".*\\bN\\d{2}\\b.*"))
                .map(InventoryRow::id)
                .toList();
        assertThat(missingNegative).as("清单行未登记 Nxx 负向用例编号").isEmpty();
    }

    @Test
    @DisplayName("扫描器有牙（阳性对照）：缺注解、不取上下文、清单外新增接口都必须报出，合规接口不误报")
    void scannerHasTeethOnSyntheticFixture() {
        String fixture = """
                package com.dev.mall.controller;
                @RequestMapping("/merchant/fake")
                public class FakeMerchantController {
                    @RequestMapping(value = "/leak", method = RequestMethod.POST)
                    @ResponseBody
                    public CommonResult leak(@PathVariable Long id) {
                        return CommonResult.success(id);
                    }

                    @MerchantScoped
                    @RequestMapping(value = "/no-context", method = RequestMethod.POST)
                    @ResponseBody
                    public CommonResult noContext(@PathVariable Long id) {
                        return CommonResult.success(id);
                    }

                    @MerchantScoped
                    @RequestMapping(value = "/ok", method = RequestMethod.POST)
                    @ResponseBody
                    public CommonResult ok(@PathVariable Long id) {
                        Long merchantId = MerchantContext.require().getMerchantId();
                        return CommonResult.success(merchantId);
                    }
                }
                """;
        ParsedController parsed = parse("FakeMerchantController.java", fixture);
        List<InventoryRow> inventory = List.of(
                new InventoryRow("M9-01", "POST", "/merchant/fake/no-context", "N91"),
                new InventoryRow("M9-02", "POST", "/merchant/fake/ok", "N92"));

        List<String> violations = checkMerchantHandlers(parsed.handlers(), inventory);
        assertThat(violations).anyMatch(v -> v.contains("POST /merchant/fake/leak") && v.contains("@MerchantScoped"));
        assertThat(violations).anyMatch(v -> v.contains("POST /merchant/fake/leak") && v.contains("清单"));
        assertThat(violations).anyMatch(v -> v.contains("POST /merchant/fake/no-context") && v.contains("MerchantContext.require()"));
        assertThat(violations).noneMatch(v -> v.contains("POST /merchant/fake/ok"));
    }

    @Test
    @DisplayName("启动契约阳性对照：缺 @MerchantScoped 的 /merchant/** handler 抛错；已标注与公开登录口/平台口放行")
    void startupContractRejectsMissingMerchantScopeDeclaration() throws Exception {
        HandlerMethod missing = new HandlerMethod(new FakeLeakController(), FakeLeakController.class.getMethod("leak"));
        RequestMappingInfo missingInfo = RequestMappingInfo.paths("/merchant/leak")
                .methods(RequestMethod.POST).build();
        assertThatThrownBy(() -> MerchantScopeContract.validate(Map.of(missingInfo, missing)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/merchant/leak");

        HandlerMethod scoped = new HandlerMethod(new FakeScopedController(), FakeScopedController.class.getMethod("scoped"));
        RequestMappingInfo scopedInfo = RequestMappingInfo.paths("/merchant/ok")
                .methods(RequestMethod.GET).build();
        HandlerMethod login = new HandlerMethod(new FakeLoginController(), FakeLoginController.class.getMethod("login"));
        RequestMappingInfo loginInfo = RequestMappingInfo.paths("/merchant/login")
                .methods(RequestMethod.POST).build();
        RequestMappingInfo registerInfo = RequestMappingInfo.paths("/merchant/register")
                .methods(RequestMethod.POST).build();
        HandlerMethod platform = new HandlerMethod(new FakePlatformController(), FakePlatformController.class.getMethod("audit"));
        RequestMappingInfo platformInfo = RequestMappingInfo.paths("/admin/merchant/audit")
                .methods(RequestMethod.GET).build();
        MerchantScopeContract.validate(Map.of(scopedInfo, scoped, loginInfo, login, registerInfo, login, platformInfo, platform));

        HandlerMethod barePlatform = new HandlerMethod(new FakeLeakController(), FakeLeakController.class.getMethod("leak"));
        RequestMappingInfo barePlatformInfo = RequestMappingInfo.paths("/admin/merchant/leak")
                .methods(RequestMethod.GET).build();
        assertThatThrownBy(() -> MerchantScopeContract.validate(Map.of(barePlatformInfo, barePlatform)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/admin/merchant/leak");
    }

    @Test
    @DisplayName("商家拦截器层校验注解：缺 @MerchantScoped 兜底 500，误标 @PlatformOnly 按跨面 403")
    void interceptorRejectsUnannotatedAndPlatformOnlyMerchantHandlers() throws Exception {
        MerchantAuthInterceptor interceptor = new MerchantAuthInterceptor(null, null);

        HandlerMethod missing = new HandlerMethod(new FakeLeakController(), FakeLeakController.class.getMethod("leak"));
        MockHttpServletResponse missingRes = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(new MockHttpServletRequest("POST", "/merchant/leak"), missingRes, missing))
                .isFalse();
        assertThat(missingRes.getStatus()).isEqualTo(500);
        assertThat(missingRes.getContentAsString()).contains("MERCHANT_SCOPE_MISSING");

        HandlerMethod platform = new HandlerMethod(
                new FakePlatformController(), FakePlatformController.class.getMethod("audit"));
        MockHttpServletResponse platformRes = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(new MockHttpServletRequest("GET", "/merchant/leak"), platformRes, platform))
                .isFalse();
        assertThat(platformRes.getStatus()).isEqualTo(403);
        assertThat(platformRes.getContentAsString()).contains("MERCHANT_REALM_FORBIDDEN");
    }

    // ---------------- 校验规则 ----------------

    private static List<String> checkMerchantHandlers(List<Handler> handlers, List<InventoryRow> inventory) {
        List<String> violations = new ArrayList<>();
        Map<String, Handler> byKey = new LinkedHashMap<>();
        for (Handler h : handlers) {
            byKey.put(h.key(), h);
        }
        Set<String> inventoryKeys = new LinkedHashSet<>();
        for (InventoryRow row : inventory) {
            String key = row.method() + " " + row.path();
            inventoryKeys.add(key);
            if (!byKey.containsKey(key)) {
                violations.add("清单有但代码无：" + row.id() + " " + key);
            }
        }
        for (Handler h : handlers) {
            boolean publicLogin = "POST".equals(h.httpMethod())
                    && ("/merchant/login".equals(h.path()) || "/merchant/register".equals(h.path()));
            if (h.httpMethod() == null || h.httpMethod().isEmpty()) {
                violations.add("缺少 method 声明：" + h.who() + " (" + h.path() + ")");
            }
            if (!inventoryKeys.contains(h.key())) {
                violations.add("代码有但清单未登记：" + h.who() + " (" + h.key() + ")");
            }
            if (h.platformOnly()) {
                violations.add("商家面接口误标 @PlatformOnly：" + h.who() + " (" + h.key() + ")");
            }
            if (publicLogin) {
                continue;
            }
            if (!h.scoped()) {
                violations.add("商家面接口缺 @MerchantScoped：" + h.who() + " (" + h.key() + ")");
            }
            boolean delegated = SCOPE_DELEGATES.contains(h.who());
            if (!h.usesContext() && !delegated) {
                violations.add("商家面接口未调用 MerchantContext.require()：" + h.who() + " (" + h.key() + ")");
            }
        }
        return violations;
    }

    private static List<String> checkPlatformHandlers(List<Handler> platformHandlers) {
        List<String> violations = new ArrayList<>();
        for (Handler h : platformHandlers) {
            if (!h.platformOnly()) {
                violations.add("平台商家管理接口缺 @PlatformOnly：" + h.who() + " (" + h.key() + ")");
            }
            if (h.scoped()) {
                violations.add("平台商家管理接口误标 @MerchantScoped：" + h.who() + " (" + h.key() + ")");
            }
        }
        return violations;
    }

    // ---------------- 清单解析 ----------------

    private static List<InventoryRow> parseInventory(Path file) throws IOException {
        List<InventoryRow> rows = new ArrayList<>();
        boolean inSection = false;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.startsWith("## 2.")) {
                inSection = true;
                continue;
            }
            if (inSection && line.startsWith("## 3.")) {
                break;
            }
            if (!inSection || !line.startsWith("|")) {
                continue;
            }
            String[] cells = line.split("\\|", -1);
            if (cells.length < 7) {
                continue;
            }
            String id = cells[1].trim();
            if (!id.matches("M\\d+-\\d+")) {
                continue;
            }
            String innerPath = cells[3].trim();
            String negative = cells[5].trim();
            Matcher m = INVENTORY_INNER_PATH.matcher(innerPath);
            while (m.find()) {
                rows.add(new InventoryRow(id, m.group(1), m.group(2), negative));
            }
        }
        return rows;
    }

    // ---------------- 控制器源码解析 ----------------

    private static List<ParsedController> parseControllers(Path dir) throws IOException {
        assertThat(dir).as("控制器目录没找到 ⇒ 路径解析不对，这条绿不算证据").isDirectory();
        List<ParsedController> out = new ArrayList<>();
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.filter(f -> f.getFileName().toString().endsWith("Controller.java")
                    && f.toString().replace('\\', '/').contains("/controller/")).sorted().toList()) {
                out.add(parse(p.getFileName().toString(), Files.readString(p, StandardCharsets.UTF_8)));
            }
        }
        return out;
    }

    static ParsedController parse(String fileName, String rawSrc) {
        String controller = fileName.replace(".java", "");
        String src = stripComments(rawSrc);
        int classBrace = findClassBodyStart(src);
        if (classBrace < 0) {
            return new ParsedController(controller, controller, "", false, false, List.of());
        }
        String header = src.substring(0, classBrace);
        Matcher cm = CLASS_MAPPING.matcher(header);
        String classPath = cm.find() ? normalize(cm.group(1)) : "";
        Matcher cn = CLASS_NAME.matcher(header);
        String className = cn.find() ? cn.group(1) : controller;
        boolean classScoped = MERCHANT_SCOPED_ANNO.matcher(header).find();
        boolean classPlatformOnly = PLATFORM_ONLY_ANNO.matcher(header).find();

        String body = src.substring(classBrace + 1);
        List<Handler> handlers = new ArrayList<>();
        Matcher mm = METHOD_MAPPING.matcher(body);
        int cursor = 0;
        while (mm.find(cursor)) {
            String args = mm.group(1);
            Matcher wm = REQUEST_METHOD.matcher(args);
            String http = wm.find() ? wm.group(1) : "";
            Matcher vm = MAPPING_VALUE.matcher(args);
            String sub = vm.find() ? vm.group(1) : "";
            String path = joinPath(classPath, sub);

            int brace = body.indexOf('{', mm.end());
            if (brace < 0) {
                break;
            }
            int end = matchingBrace(body, brace);
            if (end < 0) {
                break;
            }
            String head = body.substring(mm.end(), brace);
            // 注解可以写在 @RequestMapping 之前或之后（本仓 MerchantAuthController 把 @MerchantScoped 写在后面）
            String annotSegment = body.substring(cursor, mm.start()) + "\n" + head;
            boolean methodScoped = MERCHANT_SCOPED_ANNO.matcher(annotSegment).find();
            boolean methodPlatformOnly = PLATFORM_ONLY_ANNO.matcher(annotSegment).find();
            String javaMethod = extractMethodName(head);
            String methodBody = body.substring(brace, end + 1);
            handlers.add(new Handler(controller, javaMethod, http, path,
                    classScoped || methodScoped,
                    classPlatformOnly || methodPlatformOnly,
                    CONTEXT_REQUIRE.matcher(methodBody).find()));
            cursor = end + 1;
        }
        return new ParsedController(controller, className, classPath, classScoped, classPlatformOnly, handlers);
    }

    private static String extractMethodName(String head) {
        Matcher m = METHOD_NAME.matcher(head);
        String name = "";
        while (m.find()) {
            name = m.group(1);
        }
        return name;
    }

    private static String joinPath(String classPath, String sub) {
        String a = normalize(classPath);
        String b = normalize(sub);
        if (a.isEmpty()) {
            return b.isEmpty() ? "/" : b;
        }
        if (b.isEmpty() || "/".equals(b)) {
            return a;
        }
        return ("/" + a + b).replaceAll("/+", "/");
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String p = path.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p.replaceAll("/+", "/");
    }

    private static int findClassBodyStart(String src) {
        int paren = 0;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (c == '(') {
                paren++;
            } else if (c == ')') {
                paren = Math.max(0, paren - 1);
            } else if (c == '{' && paren == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int matchingBrace(String src, int open) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = open; i < src.length(); i++) {
            char c = src.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 去掉 // 与 /*...*\/ 注释，保留字符串字面量（避免把注释里的 @RequestMapping 当真）。 */
    private static String stripComments(String src) {
        StringBuilder out = new StringBuilder(src.length());
        boolean inString = false;
        boolean inChar = false;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (inString || inChar) {
                out.append(c);
                if (c == '\\' && i + 1 < src.length()) {
                    out.append(src.charAt(++i));
                } else if (inString && c == '"') {
                    inString = false;
                } else if (inChar && c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
            } else if (c == '\'') {
                inChar = true;
                out.append(c);
            } else if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '/') {
                while (i < src.length() && src.charAt(i) != '\n') {
                    i++;
                }
                if (i < src.length()) {
                    out.append('\n');
                }
            } else if (c == '/' && i + 1 < src.length() && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < src.length() && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                i++;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    // ---------------- 启动契约阳性用的内存夹具 ----------------

    static class FakeLeakController {
        public void leak() {
        }
    }

    @MerchantScoped
    static class FakeScopedController {
        public void scoped() {
        }
    }

    static class FakeLoginController {
        public void login() {
        }
    }

    @PlatformOnly
    static class FakePlatformController {
        public void audit() {
        }
    }
}
