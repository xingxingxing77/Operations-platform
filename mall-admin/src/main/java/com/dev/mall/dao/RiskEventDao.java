package com.dev.mall.dao;

import com.dev.mall.dto.RiskEvent;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 风控事件落库与读取（A6.1）。表 {@code ums_risk_event} 由 {@code document/sql/upgrade-t56.sql} 建。
 *
 * <p>放 {@code com.dev.mall.dao} ⇒ 被 {@code com.dev.mall.config.MyBatisConfig} 的
 * {@code @MapperScan({"com.dev.mall.mapper","com.dev.mall.dao"})} 扫到，不需要额外登记。
 */
public interface RiskEventDao {

    /** 插一条事件，回填自增 id。 */
    int insert(RiskEvent event);

    /** 某类型的事件条数 —— 判据「拒绝必定留痕」用它取前后差。 */
    int countByType(String eventType);

    /**
     * 审计面分页取事件（批76：FA4「SQL 拒绝态 / 审计留痕」两面板的读口）。
     * 🔴 走 {@code PageHelper}（调用方先 {@code startPage}）；两个筛选项都传 null = 不限。
     * 🔴 每列都显式起别名 —— mall-admin 没开 {@code map-underscore-to-camel-case}，不别名一律静默成 null。
     *
     * @param eventType 事件类型；null/"" = 不限
     * @param handled   处理位；null = 不限（首页「未处理风控事件」那条计数用 {@code 0}）
     */
    List<RiskEvent> selectList(@Param("eventType") String eventType, @Param("handled") Integer handled);
}
