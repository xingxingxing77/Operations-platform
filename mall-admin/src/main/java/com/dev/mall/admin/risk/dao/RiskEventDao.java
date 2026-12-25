package com.dev.mall.admin.risk.dao;

import com.dev.mall.admin.risk.dto.RiskEvent;

import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 风控事件的写入与查询。表 {@code ums_risk_event} 由 {@code document/sql/upgrade-t56.sql} 建。
 *
 * <p>放在 {@code com.dev.mall.dao} 包下，即可被 {@code com.dev.mall.admin.shared.config.MyBatisConfig} 的
 * {@code @MapperScan({"com.dev.mall.mapper","com.dev.mall.dao"})} 扫描到，无需额外登记。
 */
public interface RiskEventDao {

    /** 插一条事件，回填自增 id。 */
    int insert(RiskEvent event);

    /** 某类型的事件条数；用操作前后两次计数之差，可验证一次拒绝确实留下了事件记录。 */
    int countByType(String eventType);

    /**
     * 后台审计分页查询风控事件。
     * 走 {@code PageHelper} 分页，调用方需先调用 {@code startPage}；两个筛选项都传 null 表示不限。
     * SQL 里每列都显式起了别名：mall-admin 未开启 {@code map-underscore-to-camel-case}，
     * 不起别名时下划线列名会静默映射成 null。
     *
     * @param eventType 事件类型；null/"" = 不限
     * @param handled   处理位；null = 不限（首页「未处理风控事件」的计数传 {@code 0}）
     */
    List<RiskEvent> selectList(@Param("eventType") String eventType, @Param("handled") Integer handled);
}
