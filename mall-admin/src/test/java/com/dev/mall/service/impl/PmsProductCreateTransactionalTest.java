package com.dev.mall.service.impl;

import com.dev.mall.dto.PmsProductParam;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批345 · E 段复核（后端 E10）：{@code create()} 必须带回滚事务。
 *
 * <p>改前只有 {@code update()} 带 {@code @Transactional}，{@code create()} 裸奔 —— 它一次写商品主行
 * 加会员价/阶梯价/满减价/属性值/SKU/关联六族，中途任一族失败会在库里留一个"半成品商品"
 * （前台可见、规格不全）。这格只能钉结构（注解），行为面（回滚）由事务基础设施保证。
 * 阳性对照用同一把尺子量 {@code update()} —— 防"断言本身恒假"。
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
