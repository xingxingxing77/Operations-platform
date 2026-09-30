package com.dev.mall.service;

import com.dev.mall.dto.RiskEvent;

import java.util.List;

/**
 * 风控事件的**读取面**（批76：FA4「SQL 拒绝态 / 审计留痕」两面板的输入）。
 *
 * <p>写面在 {@link RiskEventRecorder}（闸门拒绝与秒杀风控各自调它），本接口只管读。
 */
public interface RiskEventService {

    /**
     * 分页取事件。
     *
     * @param eventType 事件类型；{@code null}/{@code ""} = 不限（两面板共用这一条口，各自传自己的类型）
     * @param handled   处理位；{@code null} = 不限（首页「未处理风控事件」那条计数用 {@code 0}）
     */
    List<RiskEvent> list(String eventType, Integer handled, Integer pageNum, Integer pageSize);
}
