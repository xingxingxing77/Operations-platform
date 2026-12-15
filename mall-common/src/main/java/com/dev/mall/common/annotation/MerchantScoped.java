package com.dev.mall.common.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记商家面接口/控制器必须走商家作用域（归属过滤）。
 *
 * <p>B-MT1 先建立注解作为清单与扫描的锚点；B-MT6 的 {@code MerchantScopeScanTest} 按接口清单
 * 逐行核对商家面控制器是否带注解/显式作用域校验，漏标或作用域条件缺失即失败。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface MerchantScoped {
}
