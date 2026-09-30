package com.dev.mall.portal.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 风控事件落库（A6.1 半 B）。表 {@code ums_risk_event} 由 {@code document/sql/upgrade-t56.sql} 建。
 *
 * <p>放 {@code com.dev.mall.portal.dao} ⇒ 被 {@code com.dev.mall.portal.config.MyBatisConfig} 的
 * {@code @MapperScan} 扫到，不需要额外登记。
 *
 * <p>⚠️ 这里用显式 {@code @Param} 而不是实体类：portal 侧没有这张表的 model（不跑 MBG 重生成），
 * 为一次 INSERT 造一个 DTO 不划算。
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

    /** 某类型事件条数 —— 判据「命中必定留痕」用它取前后差。 */
    int countByType(@Param("eventType") String eventType);
}
