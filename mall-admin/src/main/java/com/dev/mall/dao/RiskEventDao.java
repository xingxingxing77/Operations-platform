package com.dev.mall.dao;

import com.dev.mall.dto.RiskEvent;

/**
 * 风控事件落库（A6.1）。表 {@code ums_risk_event} 由 {@code document/sql/upgrade-t56.sql} 建。
 *
 * <p>放 {@code com.dev.mall.dao} ⇒ 被 {@code com.dev.mall.config.MyBatisConfig} 的
 * {@code @MapperScan({"com.dev.mall.mapper","com.dev.mall.dao"})} 扫到，不需要额外登记。
 */
public interface RiskEventDao {

    /** 插一条事件，回填自增 id。 */
    int insert(RiskEvent event);

    /** 某类型的事件条数 —— 判据「拒绝必定留痕」用它取前后差。 */
    int countByType(String eventType);
}
