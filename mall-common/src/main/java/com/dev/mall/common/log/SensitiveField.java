package com.dev.mall.common.log;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 字段级脱敏标记（拍板 #10）。
 *
 * <p>被标注的字段在 {@code WebLogAspect} 记请求/响应日志时一律遮成 {@link WebLogSanitizer#MASKED}，
 * <b>与字段名无关</b> —— 所以新增一个叫 {@code smsCode}、{@code idCardNo} 之类的凭据字段时，
 * 只要在 DTO 上标一下就够了，不必再去改脱敏器里的名字表（改前正是靠名字表 + 子串表，
 * 新字段名必然漏网）。
 *
 * <p>🔴 它与名字表**并存，不是替代**：本仓 {@code /sso/login} 的入参是 {@code @RequestParam}、
 * 响应是 {@code Map<String,String>}（{@code token}/{@code tokenHead}），两端都是 Map 形状、
 * 根本没有可标注的字段 —— 那一档只能靠键名匹配。名字表见
 * {@link WebLogSanitizer#DEFAULT_EXACT_KEYS}，注解负责「我们自己的 DTO」这一档。
 *
 * <p>识别方式：{@code WebLogSanitizer#annotatedSensitiveKeys} 会从本次请求的实参与响应**对象图**里
 * 收集被标注的字段名并进敏感键集合（按运行时值递归，因为响应普遍是
 * {@code CommonResult<T>} 包一层，{@code T} 在运行期已被擦除）。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface SensitiveField {
}
