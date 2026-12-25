package com.dev.mall.portal.ops.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 风控事件落库口。表 {@code ums_risk_event}（建表脚本 {@code document/sql/upgrade-t56.sql}）。
 *
 * <p>放在 {@code com.dev.mall.portal.dao} 包下，即被 {@code com.dev.mall.portal.shared.config.MyBatisConfig} 的
 * {@code @MapperScan} 扫到，不需要额外登记。
 *
 * <p>方法参数用显式 {@code @Param} 而不是实体类：portal 侧没有这张表的 model（mall-mbg 未重新生成），
 * 为一次 INSERT 单造一个 DTO 不划算。
 */
public interface RiskEventDao {

    int insert(@Param("eventType") String eventType,
               @Param("memberId") Long memberId,
               @Param("orderId") Long orderId,
               @Param("productId") Long productId,
               @Param("source") String source,
               @Param("riskLevel") int riskLevel,
               @Param("action") String action,
               @Param("detail") String detail);

    /** 统计某类型事件的条数，用于对比操作前后的差值（校验每条风控命中都留了痕）。 */
    int countByType(@Param("eventType") String eventType);
}
