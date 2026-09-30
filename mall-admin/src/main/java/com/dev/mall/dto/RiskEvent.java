package com.dev.mall.dto;

import java.time.LocalDateTime;

/**
 * {@code ums_risk_event} 的一行（A6.1 闸门与后台风控面板的落库面）。
 *
 * <p>表由 {@code document/sql/upgrade-t56.sql}（T-56）建，形态是<b>代定待认可</b>。
 * 放在 admin 侧而不是 {@code com.dev.mall.model}（mall-mbg）：这张表不跑 MBG 重生成
 * （照 {@code pms_es_sync_fail_log} 那件的惯例）。
 *
 * <p>🔴 {@code detail} 是<b>白名单字段</b>：只许放命中规则与视图名，⛔ 禁入原始输入文本与手机号。
 */
public class RiskEvent {

    private Long id;
    /** seckill|order|login|ai_text2sql|ai_query */
    private String eventType;
    /** 命中会员；匿名事件为 null */
    private Long memberId;
    private Long orderId;
    private Long productId;
    /** portal|admin|gateway|mall-ai */
    private String source;
    /** 0 观察 / 1 中 / 2 高 */
    private Integer riskLevel;
    /** observe|block|degrade|manual */
    private String action;
    /** json，白名单字段 */
    private String detail;
    private LocalDateTime createTime;
    /** 0 未处理 / 1 已处理 */
    private Integer handled;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public Long getMemberId() {
        return memberId;
    }

    public void setMemberId(Long memberId) {
        this.memberId = memberId;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public Long getProductId() {
        return productId;
    }

    public void setProductId(Long productId) {
        this.productId = productId;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public Integer getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(Integer riskLevel) {
        this.riskLevel = riskLevel;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getDetail() {
        return detail;
    }

    public void setDetail(String detail) {
        this.detail = detail;
    }

    public LocalDateTime getCreateTime() {
        return createTime;
    }

    public void setCreateTime(LocalDateTime createTime) {
        this.createTime = createTime;
    }

    public Integer getHandled() {
        return handled;
    }

    public void setHandled(Integer handled) {
        this.handled = handled;
    }
}
