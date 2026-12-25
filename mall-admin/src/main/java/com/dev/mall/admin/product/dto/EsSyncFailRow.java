package com.dev.mall.admin.product.dto;

import java.time.LocalDateTime;

/**
 * {@code pms_es_sync_fail_log} 的一行：某个商品的 ES 刷新<b>欠着</b>。
 *
 * <p>放在 admin 侧而不是 {@code com.dev.mall.model}（mall-mbg）：这张表只有 mall-admin 写，
 * 且按 {@code docs/database/schema-changes.md} 的约定<b>不跑 MBG 重生成</b>。
 */
public class EsSyncFailRow {

    private Long id;
    private Long productId;
    /** give_up / queue_full / task_error / shutdown */
    private String failReason;
    /** index / remove，执行前就被丢的取 null */
    private String attemptedAction;
    private Integer attempts;
    private String lastError;
    /** PENDING / RESOLVED */
    private String status;
    private LocalDateTime replayTime;
    private LocalDateTime createTime;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getProductId() {
        return productId;
    }

    public void setProductId(Long productId) {
        this.productId = productId;
    }

    public String getFailReason() {
        return failReason;
    }

    public void setFailReason(String failReason) {
        this.failReason = failReason;
    }

    public String getAttemptedAction() {
        return attemptedAction;
    }

    public void setAttemptedAction(String attemptedAction) {
        this.attemptedAction = attemptedAction;
    }

    public Integer getAttempts() {
        return attempts;
    }

    public void setAttempts(Integer attempts) {
        this.attempts = attempts;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getReplayTime() {
        return replayTime;
    }

    public void setReplayTime(LocalDateTime replayTime) {
        this.replayTime = replayTime;
    }

    public LocalDateTime getCreateTime() {
        return createTime;
    }

    public void setCreateTime(LocalDateTime createTime) {
        this.createTime = createTime;
    }
}
