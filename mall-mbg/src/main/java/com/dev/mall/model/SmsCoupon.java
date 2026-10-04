package com.dev.mall.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

public class SmsCoupon implements Serializable {
    private Long id;

    @Schema(title = "优惠券类型；0->全场赠券；1->会员赠券；2->购物赠券；3->注册赠券")
    private Integer type;

    private String name;

    @Schema(title = "使用平台：0->全部；1->移动；2->PC")
    private Integer platform;

    @Schema(title = "数量")
    private Integer count;

    @Schema(title = "金额")
    private BigDecimal amount;

    /**
     * 🔴 手写补列（批152，{@code sms_coupon.discount}，「AI 营销建议」的折扣券要用它）。
     * <p>语义：{@code 8.50} = 八五折（单位取「折」不取「率」，与 mall-ai 的 {@code percent} 同口径）；
     * {@code NULL} = 非折扣券（按 {@link #amount} 满减）。⛔ 不复用 {@code type}（那是「券的种类」）。
     * <p>⚠️ 这是 MBG 生成件上的**手写改动** ⇒ 重跑 mybatis-generator 会冲掉它，要按
     * {@code docs/backend/ai-marketing-discount-change-order.md} §4 第 1 项补回（字段 + Example + XML 三处）。
     * <p>⚠️ 本列**不是所有库都有**（变更单 §2 的 DDL 只在云机 dev 库执行过）⇒ 引用它必须是**条件式**的：
     * {@code Base_Column_List} 与固定列清单的 {@code insert}/{@code updateByPrimaryKey} 里⛔ 不许出现它，
     * 只有 {@code insertSelective}/{@code updateByPrimaryKeySelective} 的 {@code <if ... != null>} 分支里可以。
     */
    @Schema(title = "折扣（1.00~9.90，8.50 表示八五折）；NULL = 非折扣券（按 amount 满减）")
    private BigDecimal discount;

    @Schema(title = "每人限领张数")
    private Integer perLimit;

    @Schema(title = "使用门槛；0表示无门槛")
    private BigDecimal minPoint;

    private Date startTime;

    private Date endTime;

    @Schema(title = "使用类型：0->全场通用；1->指定分类；2->指定商品")
    private Integer useType;

    @Schema(title = "备注")
    private String note;

    @Schema(title = "发行数量")
    private Integer publishCount;

    @Schema(title = "已使用数量")
    private Integer useCount;

    @Schema(title = "领取数量")
    private Integer receiveCount;

    @Schema(title = "可以领取的日期")
    private Date enableTime;

    @Schema(title = "优惠码")
    private String code;

    @Schema(title = "可领取的会员类型：0->无限时")
    private Integer memberLevel;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Integer getType() {
        return type;
    }

    public void setType(Integer type) {
        this.type = type;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Integer getPlatform() {
        return platform;
    }

    public void setPlatform(Integer platform) {
        this.platform = platform;
    }

    public Integer getCount() {
        return count;
    }

    public void setCount(Integer count) {
        this.count = count;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public BigDecimal getDiscount() {
        return discount;
    }

    public void setDiscount(BigDecimal discount) {
        this.discount = discount;
    }

    public Integer getPerLimit() {
        return perLimit;
    }

    public void setPerLimit(Integer perLimit) {
        this.perLimit = perLimit;
    }

    public BigDecimal getMinPoint() {
        return minPoint;
    }

    public void setMinPoint(BigDecimal minPoint) {
        this.minPoint = minPoint;
    }

    public Date getStartTime() {
        return startTime;
    }

    public void setStartTime(Date startTime) {
        this.startTime = startTime;
    }

    public Date getEndTime() {
        return endTime;
    }

    public void setEndTime(Date endTime) {
        this.endTime = endTime;
    }

    public Integer getUseType() {
        return useType;
    }

    public void setUseType(Integer useType) {
        this.useType = useType;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public Integer getPublishCount() {
        return publishCount;
    }

    public void setPublishCount(Integer publishCount) {
        this.publishCount = publishCount;
    }

    public Integer getUseCount() {
        return useCount;
    }

    public void setUseCount(Integer useCount) {
        this.useCount = useCount;
    }

    public Integer getReceiveCount() {
        return receiveCount;
    }

    public void setReceiveCount(Integer receiveCount) {
        this.receiveCount = receiveCount;
    }

    public Date getEnableTime() {
        return enableTime;
    }

    public void setEnableTime(Date enableTime) {
        this.enableTime = enableTime;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public Integer getMemberLevel() {
        return memberLevel;
    }

    public void setMemberLevel(Integer memberLevel) {
        this.memberLevel = memberLevel;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(getClass().getSimpleName());
        sb.append(" [");
        sb.append("Hash = ").append(hashCode());
        sb.append(", id=").append(id);
        sb.append(", type=").append(type);
        sb.append(", name=").append(name);
        sb.append(", platform=").append(platform);
        sb.append(", count=").append(count);
        sb.append(", amount=").append(amount);
        sb.append(", discount=").append(discount);
        sb.append(", perLimit=").append(perLimit);
        sb.append(", minPoint=").append(minPoint);
        sb.append(", startTime=").append(startTime);
        sb.append(", endTime=").append(endTime);
        sb.append(", useType=").append(useType);
        sb.append(", note=").append(note);
        sb.append(", publishCount=").append(publishCount);
        sb.append(", useCount=").append(useCount);
        sb.append(", receiveCount=").append(receiveCount);
        sb.append(", enableTime=").append(enableTime);
        sb.append(", code=").append(code);
        sb.append(", memberLevel=").append(memberLevel);
        sb.append(", serialVersionUID=").append(serialVersionUID);
        sb.append("]");
        return sb.toString();
    }
}