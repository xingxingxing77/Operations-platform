package com.dev.mall.admin.comment.dto;

import com.dev.mall.model.PmsComment;

import java.util.Date;

/**
 * 后台评价列表行 = {@link PmsComment} + 六列 AI 分析结果。
 *
 * <p>为什么用子类而不直接给 MBG 生成的 {@code PmsComment} 加六个字段：MBG 模型是生成物，
 * 手工加的字段下次重新生成就会丢失；portal 侧回写这六列也因此走手写 DAO（{@code PortalCommentAiDao.xml}）。
 * 用继承是为了让原有字段一个不少——加列是追加，前端既有字段的 JSON 名与含义都不动。
 *
 * <p>六个分析字段都可能为 {@code null}，且 null 分两种语义，前端靠它区分三态：
 * <ul>
 *   <li>{@code aiAnalyzeTime == null}：还没分析过（从未提交过分析）；</li>
 *   <li>{@code aiAnalyzeTime != null} 但 {@code aiSentiment == null}：分析过但没得出结论
 *       （回写只落了时间，结论为空——例如模型限流/超时/内容不合规）。</li>
 * </ul>
 * 不要把"没分析成"渲染成"分析结果是中性"——两者对用户是不同的信息。
 */
public class PmsCommentWithAi extends PmsComment {

    private String aiSentiment;
    private String aiAspects;
    private String aiKeywords;
    private Integer aiQuality;
    /**
     * 可疑判定结果，取值：normal / no-content / template-repeat / mismatch / ad / abuse。
     * null 与 "normal" 是两件事：null 表示这一项没有判定结论（历史数据，或模型未返回、返回值不在枚举内）；
     * "normal" 表示明确判定为无可疑。前端不得把 null 渲染成"正常"。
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
