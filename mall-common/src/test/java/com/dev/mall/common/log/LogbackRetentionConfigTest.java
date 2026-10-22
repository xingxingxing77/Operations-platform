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
 * 配置级测试：日志文件保留策略与请求日志切点的匹配范围。
 *
 * <p>保留天数（环境变量 {@code LOG_FILE_MAX_HISTORY}，调整前默认 30）与切点表达式都属于
 * 「看一眼觉得没问题、实际可能没生效」的配置——没有断言时分不清「改了」与「改到别处去了」。
 *
 * <p>做法不是重写一份等价配置来测，而是让 Spring Boot 自己的 {@link LogbackLoggingSystem}
 * 加载真实的 {@code logback-spring.xml}（其中 {@code <springProperty>}、{@code <if>} 是 Boot 扩展，
 * 纯 logback 的 Joran 解析不了），再从 appender 上读回 rollingPolicy 实际生效的值——
 * 断言的是加载产物，不是源码字符串。
 *
 * <p>本类只做默认环境的一次性加载，不在同一 JVM 里换环境变量反复重配：实测带着不同
 * {@code logstash.enableInnerLog} 值反复 initialize 后，同一断言两次会跑出 {@code true}/
 * {@code false} 两个结果。因此「开关打开是否会创建 logstash appender」不写成断言，
 * 其现状以配置文件事实为准。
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

    /** 日志文件按大小滚动并保留 7 天。debug 与 error 两条路各有一份策略，漏一处就只改了一半 */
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
        // 前置检查：先确认拿到的是「按大小+时间」那条策略，否则下面的数字可能来自别的策略类型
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
     * 请求日志只收 controller 层：这里读的是 AspectJ 真正生效的那份切点表达式。
     * 合法形状只有两种 = 按包收（{@code com.dev.mall.controller.*} / {@code com.dev.mall.*.controller.*}）
     * 或按类名后缀收（{@code com.dev.mall.portal.seckill.*Controller}，秒杀那段没有 {@code .controller.} 包）。
     * 因此断言每一条分支都落在其中一种里：同包的 MQ 消费端与定时任务（类名不带 Controller 后缀）收不进来。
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