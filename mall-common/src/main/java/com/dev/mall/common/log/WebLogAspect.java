package com.dev.mall.common.log;

import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.URLUtil;
import cn.hutool.json.JSONUtil;
import com.dev.mall.common.domain.WebLog;
import io.swagger.v3.oas.annotations.Operation;
import net.logstash.logback.marker.Markers;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.Signature;
import org.aspectj.lang.annotation.*;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.annotation.Order;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统一 Web 请求日志切面：拦截 controller 公共方法，把请求参数、响应体、耗时、客户端 IP 等组织成
 * 结构化日志输出（经 Logstash marker 供 Elasticsearch 采集），入参与响应先脱敏、再截断。
 *
 * <p>必须限定在 servlet 型 Web 应用里注册：本类的 {@link #resolveClientIp} 签名带了
 * {@code HttpServletRequest}，而 AspectJ 在装配 advisor 时会用 {@code Class.getDeclaredMethods()}
 * 急切解析全部方法签名的类型——反应式服务（mall-gateway，WebFlux，classpath 无 jakarta.servlet）
 * 一旦把它扫成 bean，启动即 {@code NoClassDefFoundError: jakarta/servlet/http/HttpServletRequest}。
 * 因此用条件注解把语义写明：「按 HTTP 请求记日志的切面只存在于 servlet 栈」，而不是去绕开反射。
 */
@Aspect
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(1)
public class WebLogAspect {
    private static final Logger LOGGER = LoggerFactory.getLogger(WebLogAspect.class);

    @Pointcut("execution(public * com.dev.mall.controller.*.*(..))"
            + "||execution(public * com.dev.mall.*.controller.*.*(..))"
            //秒杀的 Controller 在 com.dev.mall.portal.seckill 下（没有 .controller. 这一段），
            //原切点漏掉它；只收 *Controller 是为了不把同包的 MQ 消费端与 @Scheduled 任务卷进来
            + "||execution(public * com.dev.mall.portal.seckill.*Controller.*(..))")
    public void webLog() {
    }

    /**
     * 本开关只决定「允不允许采信 X-Forwarded-For」；实际是否采信还要过可信代理集校验
     * （见 {@link #resolveClientIp}）。缺省的可信集为空 ⇒ 行为与 false 完全相同 ⇒ 缺省配 true 也是安全的。
     */
    @Value("${mall.log.trust-forwarded-for:false}")
    private boolean trustForwardedFor;
    /** 可信代理集（逗号分隔、精确匹配；与请求来源解析、热搜统计共用同一配置键）。为空时恒取对端地址。 */
    @Value("${mall.security.trusted-proxies:}")
    private String trustedProxies;
    /** 单个字符串值入日志前的截断长度，防大响应（搜索结果页）把日志文件撑爆 */
    @Value("${mall.log.max-value-chars:2000}")
    private int maxValueChars;
    /** 追加的精确敏感键名（逗号分隔），默认表见 WebLogSanitizer */
    @Value("${mall.log.sensitive-keys:}")
    private String extraSensitiveKeys;
    /**
     * 是否把响应体写进日志。搜索/列表这类大响应应关掉：截断只省"写出去的大小"，
     * 省不掉 toJsonLike 把整棵对象树序列化出来的 CPU 与内存
     */
    @Value("${mall.log.log-result:true}")
    private boolean logResult;

    /**
     * 解析客户端 IP：只有对端在可信代理集内才采信 {@code X-Forwarded-For}，且取末跳；否则一律退回对端地址。
     * 与 {@code mall-admin} 的 {@code AdminRequestOriginParser}、{@code mall-search} 的
     * {@code SearchClientIpResolver} 行为一致（三处同一规则）。
     *
     * <p>旧实现是「开关一开就取第一跳」：在网关不清洗 XFF 的年代，那等于把日志里的来路交给客户端自填
     * （伪造 {@code 8.8.8.8, 9.9.9.9} 就会记成 8.8.8.8）。现在网关的 {@code ForwardedHeadersSanitizer}
     * 已把 XFF 改写成「本跳真实对端」，因此可以采信——但只对可信对端采信、且只取末跳。
     *
     * <p>必须枚举全部 XFF 头行：servlet 的 {@code getHeader()} 只返回第一行，多行头形态下用它
     * 等于取了伪造值。可信集缺省为空时恒取对端地址，与开关为 false 时行为完全相同。
     *
     * <p>另：{@code getRemoteUser()} 在没有容器级认证时恒为 null，不能当 IP 来源使用。
     */
    static String resolveClientIp(HttpServletRequest request, boolean trustForwardedFor, String trustedProxies) {
        String peer = request.getRemoteAddr();
        if (!trustForwardedFor || !trustedProxyContains(trustedProxies, peer)) {
            return peer;
        }
        String last = null;
        java.util.Enumeration<String> all = request.getHeaders("X-Forwarded-For");
        while (all.hasMoreElements()) {
            String v = all.nextElement();
            if (v == null || v.isBlank()) {
                continue;
            }
            for (String hop : v.split(",")) {
                String t = hop.trim();
                if (!t.isEmpty()) {
                    last = t;
                }
            }
        }
        return looksLikeIpLiteral(last) ? last : peer;
    }

    /** 可信集是逗号分隔的精确匹配表；空/空串一律视为「谁都不信」。 */
    private static boolean trustedProxyContains(String trustedProxies, String peer) {
        if (peer == null || trustedProxies == null || trustedProxies.isBlank()) {
            return false;
        }
        for (String t : trustedProxies.split(",")) {
            if (peer.equals(t.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 落字校验：只接受 IP 字面量字符集（IPv4/IPv6 文本形态），且不超长（IPv6 文本最长 45）。
     * 不做完整解析——目的是「别把任意字符串写进日志的 ip 字段」；真正的合法性由网关改写保证。
     */
    static boolean looksLikeIpLiteral(String s) {
        if (s == null || s.isEmpty() || s.length() > 45) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == '.' || c == ':' || c == '%';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * 这些 URI 的响应体里会带一次性凭据，而凭据的键名是通用的 {@code data}：不能把 {@code data} 整体
     * 加进敏感键（会把所有列表/详情接口的响应都遮掉），所以按 URI 精确配置规则——命中的 URI
     * 把 {@code data} 也当敏感键遮掉。
     *
     * <p>建这条规则时的命中者是 {@code /sso/getAuthCode}（{@code mall.member.auth-code-echo=true} 时
     * 验证码回显在 data 里，曾出现「手机号 + 当次有效验证码」明文同在一行日志里的问题）。后来
     * 验证码回显开关已整个下线、凭据不再进响应体，这条规则如今遮的是一个已经不会出现的形状，
     * 保留作纵深防御：将来若有新接口把凭据塞进 {@code data}，配置里加一个 URI 就能挡住，不必再改切面。
     * 密码找回链路不依赖这条——它的凭据字段叫 {@code resetToken}，由 {@code token} 子串规则自动遮。
     */
    @Value("${mall.log.mask-data-result-uris:/sso/getAuthCode}")
    private String maskDataResultUris;

    /** 纯函数，不依赖容器即可单测：URI 命中清单（逗号分隔、忽略大小写与前后空白）时返回 true */
    static boolean echoesCredentialInData(String uri, String configuredUris) {
        if (uri == null || configuredUris == null || configuredUris.isBlank()) {
            return false;
        }
        for (String configured : configuredUris.split(",")) {
            String c = configured.trim();
            if (!c.isEmpty() && uri.equalsIgnoreCase(c)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> sensitiveKeys(String uri) {
        Set<String> keys = null;
        if (StrUtil.isNotBlank(extraSensitiveKeys)) {
            keys = new java.util.HashSet<>(WebLogSanitizer.DEFAULT_EXACT_KEYS);
            for (String extra : extraSensitiveKeys.split(",")) {
                if (StrUtil.isNotBlank(extra)) {
                    keys.add(extra.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
        // 按 URI 追加「data 也要遮」这条规则，默认敏感键表本身不动
        if (echoesCredentialInData(uri, maskDataResultUris)) {
            keys = keys == null ? new java.util.HashSet<>(WebLogSanitizer.DEFAULT_EXACT_KEYS) : keys;
            keys.add("data");
        }
        return keys == null ? WebLogSanitizer.DEFAULT_EXACT_KEYS : keys;
    }

    @Around("webLog()")
    public Object doAround(ProceedingJoinPoint joinPoint) throws Throwable {
        long startTime = System.currentTimeMillis();
        //获取当前请求对象
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            //放宽切点后的纵深：非 HTTP 线程（定时任务、MQ 消费端）万一走进来，不能假定有请求上下文
            return joinPoint.proceed();
        }
        HttpServletRequest request = attributes.getRequest();
        //记录请求信息(通过Logstash传入Elasticsearch)
        WebLog webLog = new WebLog();
        Object result = joinPoint.proceed();
        Signature signature = joinPoint.getSignature();
        MethodSignature methodSignature = (MethodSignature) signature;
        Method method = methodSignature.getMethod();
        if (method.isAnnotationPresent(Operation.class)) {
            Operation log = method.getAnnotation(Operation.class);
            webLog.setDescription(log.summary());
        }
        long endTime = System.currentTimeMillis();
        String urlStr = request.getRequestURL().toString();
        // 脱敏键要按 URI 定，所以先把 URI 取出来（原来在下面才 setUri，遮不住 getAuthCode 的 data）
        String uri = request.getRequestURI();
        Set<String> sensitiveKeys = sensitiveKeys(uri);
        // 字段级 @SensitiveField：从本次请求的实参与响应对象图里收集被标注的字段名，并进敏感键集合。
        // 这样新增一个凭据字段只要在 DTO 上标一下，不必再改 WebLogSanitizer 的名字表。
        // 与名字表并存：/sso/login 的入参是 @RequestParam、响应是 Map（token/tokenHead），没有可标注的字段。
        Set<String> annotated = WebLogSanitizer.annotatedSensitiveKeys(joinPoint.getArgs());
        annotated.addAll(WebLogSanitizer.annotatedSensitiveKeys(result));
        if (!annotated.isEmpty()) {
            // sensitiveKeys(uri) 可能直接返回不可变的 DEFAULT_EXACT_KEYS，必须先拷贝
            sensitiveKeys = new java.util.HashSet<>(sensitiveKeys);
            sensitiveKeys.addAll(annotated);
        }
        webLog.setBasePath(StrUtil.removeSuffix(urlStr, URLUtil.url(urlStr).getPath()));
        webLog.setIp(resolveClientIp(request, trustForwardedFor, trustedProxies));
        webLog.setMethod(request.getMethod());
        //入参与响应体都可能带凭据（/sso/login 的 password、/sso/getAuthCode 的验证码、/sso/login 响应里的 token），
        //改前是全量原样写进日志 ⇒ 只能在这里过一遍脱敏 + 截断，且必须返回新树（不能就地改响应对象）
        webLog.setParameter(WebLogSanitizer.mask(WebLogSanitizer.toJsonLike(getParameter(method, joinPoint.getArgs())),
                sensitiveKeys, maxValueChars));
        if (logResult) {
            webLog.setResult(WebLogSanitizer.mask(WebLogSanitizer.toJsonLike(result), sensitiveKeys, maxValueChars));
        }
        webLog.setSpendTime((int) (endTime - startTime));
        webLog.setStartTime(startTime);
        webLog.setUri(uri);
        webLog.setUrl(urlStr);
        Map<String,Object> logMap = new HashMap<>();
        logMap.put("url",webLog.getUrl());
        logMap.put("method",webLog.getMethod());
        logMap.put("parameter",webLog.getParameter());
        logMap.put("spendTime",webLog.getSpendTime());
        logMap.put("description",webLog.getDescription());
//        LOGGER.info("{}", JSONUtil.parse(webLog));
        LOGGER.info(Markers.appendEntries(logMap), JSONUtil.parse(webLog).toString());
        return result;
    }

    /**
     * 根据方法和传入的参数获取请求参数
     */
    private Object getParameter(Method method, Object[] args) {
        List<Object> argList = new ArrayList<>();
        Parameter[] parameters = method.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            //将RequestBody注解修饰的参数作为请求参数
            RequestBody requestBody = parameters[i].getAnnotation(RequestBody.class);
            if (requestBody != null) {
                argList.add(args[i]);
            }
            //将RequestParam注解修饰的参数作为请求参数
            RequestParam requestParam = parameters[i].getAnnotation(RequestParam.class);
            if (requestParam != null) {
                Map<String, Object> map = new HashMap<>();
                String key = parameters[i].getName();
                if (!StringUtils.isEmpty(requestParam.value())) {
                    key = requestParam.value();
                }
                map.put(key, args[i]);
                argList.add(map);
            }
        }
        if (argList.size() == 0) {
            return null;
        } else if (argList.size() == 1) {
            return argList.get(0);
        } else {
            return argList;
        }
    }
}
