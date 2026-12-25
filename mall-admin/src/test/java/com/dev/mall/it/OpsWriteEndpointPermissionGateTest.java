package com.dev.mall.it;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ops 写口的资源位守卫闸（不启动容器，属默认测试 {@code mvn -o test}）。
 *
 * <p>缺陷账（2026-10-26，前端仓深度检查轮 → 本仓 K 批闭合）：`/ops/**` 的写口此前分成两半——
 * 审批家族（precheck / approval-challenge / approve / reject / execute）带
 * {@link com.dev.mall.admin.shared.security.AiOperationsPermission} 资源位校验，而
 * 触发诊断 / 取消运行 / 签发票据 / 人工报障 / 加备注 / 关闭事件 / 建工作流 / tick
 * 这 8 个**只要求登录**。⇒ 任何拿到后台会话的账号都能触发模型运行与推进工作流。
 * 本闸钉的是「下一处新增写口别再漏」，⛔ 只算旧账。
 *
 * <p>口径：
 * <ol>
 *   <li>只扫 {@code mall-admin/…/controller/*.java} 中类级 {@code @RequestMapping} 以 {@code /ops} 开头的控制器；</li>
 *   <li>「写口」= 方法级 mapping 带 {@code POST|PUT|DELETE|PATCH}；GET 不判（读口按投影清单管）；</li>
 *   <li>方法体内必须出现 {@code AiOperationsPermission.granted(} ⇒ 判定为已守卫；</li>
 *   <li>选择器自证：现场格断「扫到的写口数 ≥ 12」（本仓现数 12 = 审批家族 4 + 本轮补的 8），
 *       低于下限说明解析器瞎了，那条绿不算证据；</li>
 *   <li>反证走内存夹具：同一个解析器喂一段「无守卫的 POST /ops 写口」必须报出 1 处违规，
 *       否则「零违规」只是扫描器没牙（与前端仓 {@code stale-write} 闸同一套纪律）。</li>
 * </ol>
 */
class OpsWriteEndpointPermissionGateTest {

    /** 类级 mapping：取文件里第一个 {@code @RequestMapping("<path>")}（控制器都是类头一处）。 */
    private static final Pattern CLASS_MAPPING = Pattern.compile("@RequestMapping\\(\\s*\"(/ops[^\"]*)\"");

    /** 方法级 mapping：`@RequestMapping(value = "...", method = RequestMethod.POST)`（value 可省成第一个实参）。 */
    private static final Pattern METHOD_MAPPING =
            Pattern.compile("@RequestMapping\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern WRITE_METHOD =
            Pattern.compile("RequestMethod\\.(POST|PUT|DELETE|PATCH)");

    private static final Pattern GUARD = Pattern.compile("OpsPermissionChecker\\s*\\.\\s*granted\\s*\\(");

    /**
     * 只读 POST 白名单（唯一批准项）：X-P2 `/ops/assistant/chat` 是无任何写调用的只读问答口，
     * 按契约只要求后台登录态；新增项必须同步安全审查并改此表，过期项会让本闸自红。
     */
    private static final java.util.Set<String> READ_ONLY_POST_ALLOWLIST = java.util.Set.of(
            "OpsAssistantController.java#chat (/ops/assistant/chat)");

    /** 违规条目：控制器 + 方法名 + mapping 路径 */
    private record Write(String controller, String javaMethod, String path, boolean guarded) {
        String label() {
            return controller + "#" + javaMethod + " (" + path + ")";
        }
    }

    @Test
    void everyOpsWriteEndpointCarriesResourcePermissionGuard() throws IOException {
        Path dir = OpsApiProjectionGenerator.findRoot()
                .resolve("mall-admin/src/main/java/com/dev/mall/admin");
        assertThat(dir).as("控制器根目录没找到 ⇒ 路径解析不对，这条绿不算证据").isDirectory();

        List<Write> writes = new ArrayList<>();
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.filter(f -> f.getFileName().toString().endsWith("Controller.java")).sorted().toList()) {
                writes.addAll(scan(p.getFileName().toString(), Files.readString(p, StandardCharsets.UTF_8)));
            }
        }
        long guarded = writes.stream().filter(Write::guarded).count();
        List<String> unguarded = writes.stream().filter(w -> !w.guarded())
                .map(Write::label)
                .toList();
        List<String> bad = unguarded.stream()
                .filter(label -> !READ_ONLY_POST_ALLOWLIST.contains(label))
                .toList();
        assertThat(unguarded).as("只读 POST 白名单必须命中真实未加资源位守卫的接口（过期条目应删除）")
                .containsExactlyInAnyOrderElementsOf(READ_ONLY_POST_ALLOWLIST);
        System.out.println("ops 写口守卫扫描面：写口 " + writes.size() + " 个，带资源位校验 " + guarded + " 个，违规 " + bad.size() + " 处");

        // 选择器自证：现数 12（审批家族 4 + diagnose/cancel/ticket/report/note/close/create/tick 补的 8）
        assertThat(writes.size()).as("写口数低于下限 ⇒ 解析器没吃进方法级 mapping，别信零违规").isGreaterThanOrEqualTo(12);
        assertThat(bad).as("以下 ops 写口只要求登录，缺 AiOperationsPermission.granted() 资源位校验").isEmpty();
    }

    /** 反证：同一把刀必须抓到"POST 写口没有守卫"，且不许误报带守卫的和 GET 读口。 */
    @Test
    void scannerHasTeethOnSyntheticFixture() {
        String fixture = """
                @RequestMapping("/ops/probe")
                public class ProbeController {
                    @RequestMapping(value = "/run", method = RequestMethod.POST)
                    @ResponseBody
                    public CommonResult<String> bare(@PathVariable String id) {
                        return CommonResult.success("ok");
                    }

                    @RequestMapping(value = "/safe", method = RequestMethod.POST)
                    @ResponseBody
                    public CommonResult<String> guarded() {
                        UserDto u = umsAdminService.getCurrentUserDto();
                        if (!OpsPermissionChecker.granted(u, OpsPermissionChecker.Kind.EXECUTE)) {
                            return CommonResult.failed(ResultCode.FORBIDDEN, OpsPermissionChecker.denyMessage());
                        }
                        return CommonResult.success("ok");
                    }

                    @RequestMapping(value = "/read", method = RequestMethod.GET)
                    @ResponseBody
                    public CommonResult<String> read() {
                        return CommonResult.success("ok");
                    }
                }
                """;
        List<Write> writes = scan("ProbeController.java", fixture);
        assertThat(writes).as("GET 不许进写口集合；两个 POST 都要进").hasSize(2);
        assertThat(writes.stream().filter(w -> !w.guarded()).map(Write::javaMethod))
                .containsExactly("bare");
        assertThat(writes.stream().filter(Write::guarded).map(Write::javaMethod))
                .containsExactly("guarded");
    }

    /** 解析一个控制器源文件：类级 /ops 前缀成立时，收集每个写方法及其是否带守卫。 */
    private static List<Write> scan(String controllerFile, String src) {
        List<Write> out = new ArrayList<>();
        Matcher cm = CLASS_MAPPING.matcher(src);
        if (!cm.find()) {
            return out; // 非 ops 控制器
        }
        Matcher mm = METHOD_MAPPING.matcher(src);
        while (mm.find()) {
            String args = mm.group(1);
            if (!WRITE_METHOD.matcher(args).find()) {
                continue;
            }
            // mapping 的路径（value = "..." 或第一个字符串实参）
            Matcher vm = Pattern.compile("(?:value\\s*=\\s*)?\"([^\"]*)\"").matcher(args);
            String path = vm.find() ? cm.group(1) + vm.group(1) : cm.group(1);
            // 注解之后第一个 `{` 起做花括号配对，取出方法体
            int brace = src.indexOf('{', mm.end());
            if (brace < 0) {
                continue;
            }
            int depth = 0;
            int end = -1;
            for (int i = brace; i < src.length(); i++) {
                char c = src.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        end = i;
                        break;
                    }
                }
            }
            if (end < 0) {
                continue;
            }
            String head = src.substring(mm.end(), brace);
            String javaMethod = head.replaceAll("\\s+", " ").trim();
            int p = javaMethod.indexOf('(');
            javaMethod = (p > 0 ? javaMethod.substring(0, p) : javaMethod).trim();
            int sp = javaMethod.lastIndexOf(' ');
            javaMethod = (sp > 0 ? javaMethod.substring(sp + 1) : javaMethod);
            String body = src.substring(brace, end + 1);
            out.add(new Write(controllerFile, javaMethod, path, GUARD.matcher(body).find()));
        }
        return out;
    }
}
