package com.dev.mall.dto;

import com.dev.mall.model.PmsComment;

import java.util.Date;

/**
 * 后台评价列表行 = {@link PmsComment} + A5 的**六列分析结果**（T-54）。
 *
 * <p>为什么要一个子类而不是直接给 MBG 的 {@code PmsComment} 加六个字段：MBG 的模型是**生成物**，
 * 手工加字段下次重生成就没了；portal 侧回写那六列也是手写 DAO（同因，见 {@code PortalCommentAiDao.xml}）。
 * 继承的目的是让**原有字段一个不少** —— 加列是追加，前端既有字段的 JSON 名与含义都不动。
 *
 * <p>🔴 六列都可能为 {@code null}，而且 null 分两种语义，前端靠这个分三态：
 * <ul>
 *   <li>{@code aiAnalyzeTime == null} ⇒ **还没分析过**（从未提交过分析）；</li>
 *   <li>{@code aiAnalyzeTime != null} 但 {@code aiSentiment == null} ⇒ **分析过但没分析成**
 *       （回写只落了时间，结论为空 —— 例如模型 429/超时/内容不合规）。</li>
 * </ul>
 * ⛔ 不许把"没分析成"渲染成"分析结果是中性"（那正是 A5 那批判据挡的那件事）。
 */
public class PmsCommentWithAi extends PmsComment {

    private String aiSentiment;
    private String aiAspects;
    private String aiKeywords;
    private Integer aiQuality;
    /**
     * 批257 · 可疑面（normal / no-content / template-repeat / mismatch / ad / abuse）。
     * 🔴 `null` 与 `"normal"` 是两件事：null = 这一项**没判定**（老行，或模型没带 / 带的值不在面内），
     * `"normal"` = 明确判定看不出可疑 —— 前端⛔ 不许把 null 渲染成「正常」。
     */
    private String aiSuspicion;
    private String aiModel;
    private Date aiAnalyzeTime;

    public String getAiSuspicion() {
        return aiSuspicion;
    }

    public void setAiSuspicion(String aiSuspicion) {
        this.aiSuspicion = aiSuspicion;
    }

    public String getAiSentiment() {
        return aiSentiment;
    }

    public void setAiSentiment(String aiSentiment) {
        this.aiSentiment = aiSentiment;
    }

    public String getAiAspects() {
        return aiAspects;
    }

    public void setAiAspects(String aiAspects) {
        this.aiAspects = aiAspects;
    }

    public String getAiKeywords() {
        return aiKeywords;
    }

    public void setAiKeywords(String aiKeywords) {
        this.aiKeywords = aiKeywords;
    }

    public Integer getAiQuality() {
        return aiQuality;
    }

    public void setAiQuality(Integer aiQuality) {
        this.aiQuality = aiQuality;
    }

    public String getAiModel() {
        return aiModel;
    }

    public void setAiModel(String aiModel) {
        this.aiModel = aiModel;
    }

    public Date getAiAnalyzeTime() {
        return aiAnalyzeTime;
    }

    public void setAiAnalyzeTime(Date aiAnalyzeTime) {
        this.aiAnalyzeTime = aiAnalyzeTime;
    }
}
