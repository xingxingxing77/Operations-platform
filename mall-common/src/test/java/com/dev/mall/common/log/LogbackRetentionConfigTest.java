package com.dev.mall.common.log;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import org.aspectj.lang.annotation.Pointcut;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批17（拍板 #8/#9）的**配置级**判据：日志保留策略 + 请求日志的切点边界。
 *
 * 为什么要有：保留天数（`LOG_FILE_MAX_HISTORY` 改前默认 30）与切点表达式都是
 * 「看一眼觉得没问题」就能漏掉的东西 —— 没有断言时，「改了」与「改到别处去了」读出来一样。
 *
 * 这里不重写一份等价配置来测，而是**让 Spring Boot 自己的 LogbackLoggingSystem 加载真实
 * `logback-spring.xml`**（含 `<springProperty>` / `<if>` 两条 Boot 扩展，纯 logback 的 Joran 解析不了），
 * 再从 appender 上读回 rollingPolicy 的实际生效值 ⇒ 断言的是产物，不是源码字符串。
 *
 * ⚠️ 本类**只做「默认环境」一次性加载**，不重复换 env 重配 —— 批17 实测过：在同一个 JVM 里带不同
 * `logstash.enableInnerLog` 反复 initialize，同一断言两次跑出 `true`/`false` 两解（工装不可信）⇒
 * 「开关拨到 true 会不会建 logstash appender」这条**没有**变成断言，现状只能由配置事实背书
 * （见 `docs/backend/observability.md` §6「落盘点」段）。
 */
class LogbackRetentionConfigTest {

    private static final String CONFIG = "classpath:logback-spring.xml";
    private static final String ROOT = ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME;

    private static LoggerContext loadDefault() {
        LoggingSystem loggingSystem = LoggingSystem.get(LogbackRetentionConfigTest.class.getClassLoader());
        loggingSystem.initialize(new LoggingInitializationContext(new MockEnvironment()), CONFIG, null);
        return (LoggerContext) LoggerFactory.getILoggerFactory();
    }

    /** logback 1.5 起 `Context` 上没有 `getAppender` ⇒ 只能从「appender 挂在哪条 logger 上」取 */
    private static Appender<ILoggingEvent> appenderOf(LoggerContext context, String loggerName, String appenderName) {
        return context.getLogger(loggerName).getAppender(appenderName);
    }

    /** 拍板 #9：按大小滚动 + 留 7 天。debug 与 error 两条路各有一份策略，漏一处就只改了一半 */
    @Test
    void fileAppendersRollBySizeAndKeepSevenDays() {
        LoggerContext context = loadDefault();

        Appender<ILoggingEvent> debug = appenderOf(context, ROOT, "FILE_DEBUG");
        Appender<ILoggingEvent> error = appenderOf(context, ROOT, "FILE_ERROR");
        assertNotNull(debug, "FILE_DEBUG 必须挂在 root 上");
        assertNotNull(error, "FILE_ERROR 必须挂在 root 上");
        assertInstanceOf(RollingFileAppender.class, debug);
        assertInstanceOf(RollingFileAppender.class, error);

        Object debugPolicy = ((RollingFileAppender<?>) debug).getRollingPolicy();
        Object errorPolicy = ((RollingFileAppender<?>) error).getRollingPolicy();
        // 阳性对照：先确认拿到的是「按大小+时间」那条策略，否则下面的数字可能来自别的策略类型
        assertInstanceOf(SizeAndTimeBasedRollingPolicy.class, debugPolicy, "debug 不是按大小滚动");
        assertInstanceOf(SizeAndTimeBasedRollingPolicy.class, errorPolicy, "error 不是按大小滚动");

        assertEquals(7, ((SizeAndTimeBasedRollingPolicy<?>) debugPolicy).getMaxHistory(), "debug 日志保留天数");
        assertEquals(7, ((SizeAndTimeBasedRollingPolicy<?>) errorPolicy).getMaxHistory(), "error 日志保留天数");

        // 保留策略调了，别把「谁在记」一起调掉：root 收 INFO、MyBatis SQL 那条子 logger 仍是 DEBUG
        assertEquals(Level.INFO, context.getLogger(ROOT).getEffectiveLevel(), "root 应为 INFO");
        assertEquals(Level.DEBUG, context.getLogger("com.dev.mall").getEffectiveLevel(),
                "MyBatis SQL 走 mapper 包 logger，这条掉了排障就没语句了");
    }

    /**
     * 拍板 #8「只 controller 层」：切点表达式就是 AspectJ 真正生效的那一份。
     * 合法形状只有两种 = 按包收（`com.dev.mall.controller.*` / `com.dev.mall.*.controller.*`）
     * 或按类名后缀收（`...seckill.*Controller`，秒杀那段没有 `.controller.` 包）。
     * 判据 = **每一条**分支都落在其中一种里 ⇒ 同包的 MQ 消费端与 @Scheduled（不带 Controller 后缀）收不进来。
     */
    @Test
    void aspectPointcutOnlyMatchesControllerClasses() throws Exception {
        String pointcut = WebLogAspect.class.getMethod("webLog").getAnnotation(Pointcut.class).value();
        String[] branches = pointcut.split("\\|\\|");
        assertEquals(3, branches.length, "分支数变了，先确认新增的那条也只收 Controller：" + pointcut);
        for (String branch : branches) {
            String b = branch.trim();
            assertTrue(b.contains(".controller.*.*(..)") || b.contains("*Controller.*(..)"),
                    "存在不只收 Controller 的分支：" + b);
        }
    }
}