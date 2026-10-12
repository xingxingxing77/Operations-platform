package com.dev.mall.component;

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
 * 批326 · RL3 第二层「乙」：`/admin/login` 的 **Redis 多维权（IP / 账号 / IP+账号）**。设计与裁决见 **D101**。
 *
 * <p>治的是第一层剩下的洞：Sentinel 的来源轴只有"对端地址"一维 —— 经网关时全部流量同一桶（自伤面），
 * 换源攻击者 N 源 = N×20/s；且**账号维度**（同一账号从 N 个来源被锤）第一层根本看不见。
 * 本组件在登录控制器**入口**加一道前置闸：三个维度各按固定窗（缺省 60 s）计数，任一维到顶 ⇒ 调用方回
 * **真 HTTP 429 + code:42901**（D18 的具名句柄）。
 *
 * <p>🔴 三条设计线（D101 的爆炸半径表）：
 * <ul>
 *   <li><b>隔离</b>：计数落 **独立 logical DB 5**（sa-token 会话在 DB 0）⇒ `FLUSHDB 0` 不碰计数；键前缀
 *       `mall:admin:rl:login:`（⛔ 运维纪律禁 FLUSH，D101 已写）。连接在本组件内自建**不进容器**
 *       （做成第二枚 ConnectionFactory bean 会让 Boot 的自配退让，动到别的 Redis 使用者 —— 那才是真事故）。</li>
 *   <li><b>原子</b>：单条 Lua 里 `INCR` + 首次 `EXPIRE`（固定窗），三键一趟回来 ⇒ 并发下每键计数精确，
 *       "只放行规定数"不靠先读后写。被挡的那几发**同样计数**（继续锤 = 延长锁窗，是刻意语义）。</li>
 *   <li><b>fail-open</b>：Redis 不可达 ⇒ **放行** + WARN（退化成第一层 Sentinel 的每对端 20/s）。
 *       计数是**可重数状态**，宁松毋断 —— 登录口不许被观测/缓存面拖死（批79 同族）。</li>
 * </ul>
 *
 * <p>🔴 **批334 翻面**：键里的 IP 由调用方传入 —— 现在是 `AdminRequestOriginParser.clientIp(request)`
 * （**对端 ∈ `mall.security.trusted-proxies` 才取 XFF 末跳**，与 Sentinel 来源轴**同一枚值**），
 * ⛔ 不再传 `request.getRemoteAddr()`。翻面前经网关时它是**网关地址** ⇒ ip 维（40/min）退化成
 * **全体用户共享的全局上限**（一个人打满 = 全场登录被挡）；precondition（网关会洗 XFF）由批329 兑现、
 * 本组件与另两轴（来源轴 / 热搜去重）现在**三轴一口径**。
 *
 * <p>⚠️ 三个上限值仍是保守缺省（可运维调，见 D101）；本组件**不自己解析** XFF（解析只有一处，避免多份口径）。
 */
@Component
public class AdminLoginRateLimiter {

    private static final Logger LOGGER = LoggerFactory.getLogger(AdminLoginRateLimiter.class);

    /** D18 的具名句柄：真 HTTP 429 的 body code（⛔ 不新发明、⛔ 不包成 200）。 */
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

    /** 键前缀（D101）；⛔ 不许去掉前缀 —— 它把"这是限流器"写进每个键名。 */
    static final String PREFIX = "mall:admin:rl:login:";

    /** 独立 logical DB（sa-token 在 DB 0）—— D101 隔离设计。 */
    static final int DB = 5;

    /**
     * 🔴 批326 活体现证：Redis 停服后**不设命令超时**会让登录请求挂到 Lettuce 默认 60 s 才抛
     * （fail-open 名义存在、体感是"登录口挂了"）。⇒ 本组件连接显式钉短超时：命令 250 ms / 建连 250 ms
     * —— 超时即走 fail-open 分支（一个登录闸不值得让用户等超过一眨眼）。
     */
    static final int DEFAULT_TIMEOUT_MS = 250;

    /** 账号键归一后的长度上限：账号由攻击者可控 ⇒ 防键基数/键长失控。 */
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

    /** 🔴 批260 同族现证（批326 又栽一次）：本类有**两个**构造子后 Spring 无法自行抉择 ⇒ 退回找无参构造 ⇒
     *  `No default constructor found` 整个上下文起不来。⇒ 生产装配这枚必须显式 {@code @Autowired}。 */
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
    AdminLoginRateLimiter(StringRedisTemplate redis, int windowSeconds, int acctCap, int ipCap, int ipAcctCap) {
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
     * 登录前置闸：`null` = 放行；非空 = 命中封顶的**维度名**（调用方回 429 + {@link Verdict#TOO_MANY}，
     * ⛔ 维度名只进日志、不进响应体）。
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
            // cap <= 0 = **关该维**（只停判定，计数照走 —— 键仍在，观察/事后对账不缺数据）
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
        } catch (Exception e) {   // noqa: fail-open —— 计数是可重数状态，登录口不许被 Redis 拖死（D101）
            LOGGER.warn("登录限流 Redis 不可达 ⇒ fail-open（退化成第一层 Sentinel）：{}: {}",
                    e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
            return null;
        }
    }

    static String normalize(String username) {
        String u = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return u.length() > MAX_ACCT_LEN ? u.substring(0, MAX_ACCT_LEN) : u;
    }
}
