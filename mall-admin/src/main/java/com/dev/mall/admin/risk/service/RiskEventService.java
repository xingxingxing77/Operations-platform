package com.dev.mall.admin.risk.service;

import com.dev.mall.admin.risk.dto.RiskEvent;

import java.util.List;

/**
 * 风控事件的读取接口：为后台「SQL 拒绝记录」与「审计留痕」两个面板提供数据。
 *
 * <p>写入方在 {@link RiskEventRecorder}（AI 查询被拒等拒绝动作与秒杀风控各自调用它），本接口只负责读取。
 */
public interface RiskEventService {

    /**
     * 分页查询风控事件。
     *
     * @param eventType 事件类型；{@code null} 或空串表示不限（两个面板共用本方法，各自传入自己的类型）
     * @param handled   处理状态；{@code null} 表示不限（首页「未处理风控事件」的计数固定传 {@code 0}）
     */
    List<RiskEvent> list(String eventType, Integer handled, Integer pageNum, Integer pageSize);
}
