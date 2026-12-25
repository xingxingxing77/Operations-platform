package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import com.dev.mall.admin.product.dto.PmsProductParam;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@code PmsProductServiceImpl.create()} 带有可回滚的事务。
 *
 * <p>改前只有 {@code update()} 标注 {@code @Transactional}，{@code create()} 没有 —— 它一次写入商品主表，
 * 外加会员价、阶梯价、满减价、属性值、SKU、关联关系共六类数据，中途任一类失败会在库里留下
 * 「半成品商品」（前台可见但规格不全）。本测试只能校验声明结构（注解是否存在），
 * 实际回滚行为由 Spring 的事务基础设施保证。
 * 另一条测试用同样的方式检查 {@code update()} 的注解仍在，作为正向对照，防止这里的反射检查本身失效。
 */
class PmsProductCreateTransactionalTest {

    private static Transactional transactionalOf(String method, Class<?>... params) throws Exception {
        Method target = PmsProductServiceImpl.class.getMethod(method, params);
        return target.getAnnotation(Transactional.class);
    }

    @Test
    @DisplayName("E段-批345：create 带 @Transactional(rollbackFor = Exception.class)")
    void createCarriesRollbackTransaction() throws Exception {
        Transactional tx = transactionalOf("create", PmsProductParam.class);

        assertThat(tx).as("create 六族写不许再裸奔（中途失败会留半成品商品）").isNotNull();
        assertThat(Arrays.asList(tx.rollbackFor()))
                .as("rollbackFor 必须含 Exception —— 默认只回滚 RuntimeException，业务里 checked 异常也要回")
                .contains(Exception.class);
    }

    @Test
    @DisplayName("阳性对照：update 那枚老注解还在（同一把尺子量两条方法，防本断言恒真）")
    void updateStillCarriesRollbackTransaction() throws Exception {
        Transactional tx = transactionalOf("update", Long.class, PmsProductParam.class);

        assertThat(tx).isNotNull();
        assertThat(Arrays.asList(tx.rollbackFor())).contains(Exception.class);
    }
}
