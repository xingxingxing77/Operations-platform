package com.dev.mall.portal.dto;

import java.time.LocalDateTime;

/**
 * {@code pms_comment_ai_fail_log} 的一行：某条评价的 AI 分析<b>欠着</b>（批165 变更单 · 批200 落码）。
 *
 * <p>放在 portal 侧而不是 {@code com.dev.mall.model}（mall-mbg）：这张表只有 mall-portal 写，
 * 且按 {@code docs/database/schema-changes.md} 的约定<b>不跑 MBG 重生成</b>（与 {@code EsSyncFailRow} 同一分寸）。
 */
public class CommentAiFailRow {

    private Long id;
    private Long commentId;
    /** pms_comment.product_id；重放按商品聚合时要用它 */
    private Long productId;
    /** http_status / transport / queue_full / task_error / shutdown */
    private String failReason;
    /** analyze / reanalyze；执行之前就被丢的取 null */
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

    public Long getCommentId() {
        return commentId;
    }

    public void setCommentId(Long commentId) {
        this.commentId = commentId;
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
