package com.dev.mall.common.log;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 字段级脱敏标记。
 *
 * <p>被标注的字段在 {@code WebLogAspect} 记录请求/响应日志时一律遮成 {@link WebLogSanitizer#MASKED}，
 * <b>与字段名无关</b>——新增 {@code smsCode}、{@code idCardNo} 之类的敏感字段时，
 * 在 DTO 字段上标注即可，不必再改脱敏器里的键名表（此前靠键名表 + 子串表匹配，
 * 新字段名必然漏网）。
 *
 * <p>本注解与键名表并存而非替代：{@code /sso/login} 的入参是 {@code @RequestParam}、
 * 响应是 {@code Map<String,String>}（{@code token}/{@code tokenHead}），两端都是 Map 形状、
 * 没有可标注的字段，这类只能靠键名匹配。键名表见
 * {@link WebLogSanitizer#DEFAULT_EXACT_KEYS}，注解负责自定义 DTO 里的字段这一档。
 *
 * <p>识别方式：{@code WebLogSanitizer#annotatedSensitiveKeys} 会从本次请求的实参与响应对象图里
 * 收集被标注的字段名加入敏感键集合（对运行时值递归收集，因为响应普遍被
 * {@code CommonResult<T>} 包一层，{@code T} 在运行期已擦除）。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface SensitiveField {
}
