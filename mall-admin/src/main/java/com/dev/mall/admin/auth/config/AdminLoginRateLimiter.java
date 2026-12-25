package com.dev.mall.admin.auth.config;

import com.dev.mall.common.api.IErrorCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * 后台登录接口的第二层限流：按 IP、账号、IP+账号三个维度在 Redis 中做固定窗口计数。
 *
 * <p>第一层限流（Sentinel）只按"对端地址"一个维度限制：流量经过网关后全部落在同一个桶里，
 * 攻击者换 N 个来源就能拿到 N 倍配额；同一账号被多个来源同时撞库它也看不见。
 * 本组件在登录控制器入口加一道前置闸：三个维度各按固定窗口（默认 60 秒）计数，
 * 任一维度超限即返回真实 HTTP 429，响应体 code 为 42901。
 *
 * <p>三条设计要点：
 * <ul>
 *   <li><b>隔离</b>：计数写入独立的 logical DB 5（Sa-Token 会话在 DB 0），清理会话数据不会误伤计数；
 *       键前缀 {@code mall:admin:rl:login:}。Redis 连接在本组件内部自建、不注册为 Spring bean——
 *       若注册为第二个 ConnectionFactory bean，Spring Boot 的自动配置会退让，影响其他 Redis 使用方。</li>
 *   <li><b>原子</b>：计数与首次过期用单条 Lua 脚本完成（INCR + 首次 EXPIRE），三个键一趟返回，
 *       并发下每个键的计数精确，"只放行规定数量"不依赖先读后写。被拒绝的请求同样计数——
 *       持续撞击会不断延长封禁窗口，这是刻意语义。</li>
 *   <li><b>fail-open</b>：Redis 不可达时放行并记 WARN，退化为第一层 Sentinel 的单地址限流。
 *       计数是可以重建的状态，宁松毋断——登录入口不能被限流组件自身的故障拖死。</li>
 * </ul>
 *
 * <p>键中的 IP 由调用方经 {@code AdminRequestOriginParser.clientIp(request)} 传入：
 * 只有对端在 {@code mall.security.trusted-proxies} 白名单内才取 XFF 末跳，与第一层 Sentinel 的
 * 来源判定使用同一个值。不要改回 {@code request.getRemoteAddr()}——经过网关时那取到的是网关地址，
 * IP 维度会退化成全体用户共享的全局上限，一个人打满配额等于全场登录被挡。
 *
 * <p>三个上限值是保守缺省，可通过 {@code mall.security.login-rate-limit.*} 配置项调整；
 * 本组件不自行解析 XFF 头（解析逻辑只保留 AdminRequestOriginParser 一处，避免多份实现不一致）。
 */
@Component
public class AdminLoginRateLimiter {

    private static final Logger LOGGER = LoggerFactory.getLogger(AdminLoginRateLimiter.class);

    /** 限流命中时返回的错误码：真实 HTTP 429，body 的 code 固定为 42901，不包成 200 成功响应。 */
    public enum Verdict implements IErrorCode {
        TOO_MANY(42901, "登录尝试过于频繁，请稍后再试");

        private final long code;
        private final String message;

        Verdict(long code, String message) {
            this.code = code;
            this.message = message;
        }

        @Override
        public long getCode() {
            return code;
        }

        @Override
        public String getMessage() {
            return message;
        }
    }

    /** 计数键前缀。保留它让每个键自述用途，运维排查时不会与其他业务的键混淆。 */
    public static final String PREFIX = "mall:admin:rl:login:";

    /** 计数使用的独立 logical DB（Sa-Token 会话在 DB 0），两块数据互不影响。 */
    public static final int DB = 5;

    /**
     * Redis 命令/建连的默认超时（毫秒）。不设短超时的话，Redis 停服会让登录请求挂到 Lettuce
     * 默认的 60 秒才报错，fail-open 形同虚设（用户体感是"登录口挂了"）。
     * 超时即走 fail-open 放行分支——一个登录闸不值得让用户等更久。
     */
    public static final int DEFAULT_TIMEOUT_MS = 250;

    /** 账号键归一后的长度上限：账号内容由请求方任意提供，截断以防 Redis 键过长、键基数失控。 */
    static final int MAX_ACCT_LEN = 64;

    private static final String LUA = """
            local win = tonumber(ARGV[1])
            local out = {}
            for i = 1, #KEYS do
              out[i] = redis.call('INCR', KEYS[i])
              if out[i] == 1 then
                redis.call('EXPIRE', KEYS[i], win)
              end
            end
            return out
            """;

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<java.util.List> SCRIPT =
            new DefaultRedisScript<>(LUA, java.util.List.class);

    private final StringRedisTemplate redis;
    private final int windowSeconds;
    private final int acctCap;
    private final int ipCap;
    private final int ipAcctCap;

    /** 本类有两个构造器，Spring 无法自动抉择时会退回找无参构造，导致整个上下文启动失败；
     *  生产装配这个构造器必须显式标注 {@code @Autowired}。 */
    @org.springframework.beans.factory.annotation.Autowired
    public AdminLoginRateLimiter(@Value("${spring.data.redis.host:localhost}") String host,
                                 @Value("${spring.data.redis.port:6379}") int port,
                                 @Value("${spring.data.redis.password:}") String password,
                                 @Value("${mall.security.login-rate-limit.timeout-ms:" + DEFAULT_TIMEOUT_MS + "}") int timeoutMs,
                                 @Value("${mall.security.login-rate-limit.window-seconds:60}") int windowSeconds,
                                 @Value("${mall.security.login-rate-limit.acct-per-window:10}") int acctCap,
                                 @Value("${mall.security.login-rate-limit.ip-per-window:40}") int ipCap,
                                 @Value("${mall.security.login-rate-limit.ip-acct-per-window:5}") int ipAcctCap) {
        this(buildTemplate(host, port, password, timeoutMs), windowSeconds, acctCap, ipCap, ipAcctCap);
    }

    /** 单测夹具入口：直接注入替身模板，不碰真连接。 */
    public AdminLoginRateLimiter(StringRedisTemplate redis, int windowSeconds, int acctCap, int ipCap, int ipAcctCap) {
        this.redis = redis;
        this.windowSeconds = windowSeconds;
        this.acctCap = acctCap;
        this.ipCap = ipCap;
        this.ipAcctCap = ipAcctCap;
    }

    private static StringRedisTemplate buildTemplate(String host, int port, String password, int timeoutMs) {
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration(host, port);
        cfg.setDatabase(DB);
        if (password != null && !password.isEmpty()) {
            cfg.setPassword(password);
        }
        org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration clientCfg =
                org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                        .commandTimeout(java.time.Duration.ofMillis(Math.max(50, timeoutMs)))
                        .shutdownTimeout(java.time.Duration.ofMillis(100))
                        .build();
        LettuceConnectionFactory factory = new LettuceConnectionFactory(cfg, clientCfg);
        factory.afterPropertiesSet();
        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    /**
     * 登录前置闸：返回 {@code null} 表示放行；非空表示命中上限的维度名（acct / ip / ip+acct），
     * 调用方应回 429 + {@link Verdict#TOO_MANY}。维度名只进日志，不进响应体。
     */
    public String blockedReason(String username, String ip) {
        String acct = normalize(username);
        String peer = (ip == null || ip.isBlank()) ? "unknown" : ip;
        try {
            java.util.List<String> keys = java.util.List.of(
                    PREFIX + "acct:" + acct,
                    PREFIX + "ip:" + peer,
                    PREFIX + "ipacct:" + peer + ":" + acct);
            java.util.List<?> counts = redis.execute(SCRIPT, keys, String.valueOf(windowSeconds));
            if (counts == null || counts.size() != 3) {
                LOGGER.warn("登录限流脚本返回形状不对（{}）⇒ 本轮 fail-open", counts);
                return null;
            }
            int acctN = ((Number) counts.get(0)).intValue();
            int ipN = ((Number) counts.get(1)).intValue();
            int ipAcctN = ((Number) counts.get(2)).intValue();
            // 上限 <= 0 表示关闭该维度的拦截：只停判定，计数照常累加，键仍在，观察与事后对账不缺数据
            if (acctCap > 0 && acctN > acctCap) {
                return "acct";
            }
            if (ipCap > 0 && ipN > ipCap) {
                return "ip";
            }
            if (ipAcctCap > 0 && ipAcctN > ipAcctCap) {
                return "ip+acct";
            }
            return null;
        } catch (Exception e) {   // fail-open：计数是可以重建的状态，登录入口不能被 Redis 故障拖死
            LOGGER.warn("登录限流 Redis 不可达 ⇒ fail-open（退化成第一层 Sentinel）：{}: {}",
                    e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
            return null;
        }
    }

    public static String normalize(String username) {
        String u = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return u.length() > MAX_ACCT_LEN ? u.substring(0, MAX_ACCT_LEN) : u;
    }
}
