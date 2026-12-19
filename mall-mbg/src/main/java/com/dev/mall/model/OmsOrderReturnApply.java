package com.dev.mall.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;

public class OmsOrderReturnApply implements Serializable {
    private Long id;

    @Schema(title = "订单id")
    private Long orderId;

    @Schema(title = "收货地址表id")
    private Long companyAddressId;

    @Schema(title = "退货商品id")
    private Long productId;

    @Schema(title = "订单编号")
    private String orderSn;

    @Schema(title = "申请时间")
    private Date createTime;

    @Schema(title = "会员用户名")
    private String memberUsername;

    @Schema(title = "退款金额")
    private BigDecimal returnAmount;

    @Schema(title = "本次退款中包含的运费（退款执行时复核为最后一笔凑齐全退的那一笔；创建售后时为 0）")
    private BigDecimal freightRefundAmount;

    @Schema(title = "退货人姓名")
    private String returnName;

    @Schema(title = "退货人电话")
    private String returnPhone;

    @Schema(title = "申请状态：0->待处理；1->退货中；2->已完成；3->已拒绝")
    private Integer status;

    @Schema(title = "处理时间")
    private Date handleTime;

    @Schema(title = "商品图片")
    private String productPic;

    @Schema(title = "商品名称")
    private String productName;

    @Schema(title = "商品品牌")
    private String productBrand;

    @Schema(title = "商品销售属性：颜色：红色；尺码：xl;")
    private String productAttr;

    @Schema(title = "退货数量")
    private Integer productCount;

    @Schema(title = "商品单价")
    private BigDecimal productPrice;

    @Schema(title = "商品实际支付单价")
    private BigDecimal productRealPrice;

    @Schema(title = "原因")
    private String reason;

    @Schema(title = "描述")
    private String description;

    @Schema(title = "凭证图片，以逗号隔开")
    private String proofPics;

    @Schema(title = "处理备注")
    private String handleNote;

    @Schema(title = "处理人员")
    private String handleMan;

    @Schema(title = "收货人")
    private String receiveMan;

    @Schema(title = "收货时间")
    private Date receiveTime;

    @Schema(title = "收货备注")
    private String receiveNote;

    @Schema(title = "退货快递公司（会员寄回时填）")
    private String company;

    @Schema(title = "退货物流单号（会员寄回时填；退款前必须非空）")
    private String companyNo;

    @Schema(title = "oms_sub_order.id")
    private Long subOrderId;

    @Schema(title = "商家归属快照，0=平台自营")
    private Long merchantId;

    @Schema(title = "oms_order_item.id")
    private Long orderItemId;

    @Schema(title = "本次退货数量")
    private Integer returnQuantity;

    @Schema(title = "业务退款请求幂等号")
    private String refundRequestNo;

    @Schema(title = "会员申诉时间")
    private Date appealTime;

    @Schema(title = "平台仲裁结果 APPROVE/REJECT")
    private String arbitrateResult;

    @Schema(title = "本地退款单号（支付宝 out_request_no）")
    private String refundTradeNo;

    @Schema(title = "实际发起的退款金额")
    private BigDecimal refundAmount;

    @Schema(title = "退款状态 0处理中/1成功/2失败")
    private Integer refundStatus;

    private static final long serialVersionUID = 1L;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public Long getCompanyAddressId() {
        return companyAddressId;
    }

    public void setCompanyAddressId(Long companyAddressId) {
        this.companyAddressId = companyAddressId;
    }

    public Long getProductId() {
        return productId;
    }

    public void setProductId(Long productId) {
        this.productId = productId;
    }

    public String getOrderSn() {
        return orderSn;
    }

    public void setOrderSn(String orderSn) {
        this.orderSn = orderSn;
    }

    public Date getCreateTime() {
        return createTime;
    }

    public void setCreateTime(Date createTime) {
        this.createTime = createTime;
    }

    public String getMemberUsername() {
        return memberUsername;
    }

    public void setMemberUsername(String memberUsername) {
        this.memberUsername = memberUsername;
    }

    public BigDecimal getReturnAmount() {
        return returnAmount;
    }

    public void setReturnAmount(BigDecimal returnAmount) {
        this.returnAmount = returnAmount;
    }

    public BigDecimal getFreightRefundAmount() {
        return freightRefundAmount;
    }

    public void setFreightRefundAmount(BigDecimal freightRefundAmount) {
        this.freightRefundAmount = freightRefundAmount;
    }

    public String getReturnName() {
        return returnName;
    }

    public void setReturnName(String returnName) {
        this.returnName = returnName;
    }

    public String getReturnPhone() {
        return returnPhone;
    }

    public void setReturnPhone(String returnPhone) {
        this.returnPhone = returnPhone;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public Date getHandleTime() {
        return handleTime;
    }

    public void setHandleTime(Date handleTime) {
        this.handleTime = handleTime;
    }

    public String getProductPic() {
        return productPic;
    }

    public void setProductPic(String productPic) {
        this.productPic = productPic;
    }

    public String getProductName() {
        return productName;
    }

    public void setProductName(String productName) {
        this.productName = productName;
    }

    public String getProductBrand() {
        return productBrand;
    }

    public void setProductBrand(String productBrand) {
        this.productBrand = productBrand;
    }

    public String getProductAttr() {
        return productAttr;
    }

    public void setProductAttr(String productAttr) {
        this.productAttr = productAttr;
    }

    public Integer getProductCount() {
        return productCount;
    }

    public void setProductCount(Integer productCount) {
        this.productCount = productCount;
    }

    public BigDecimal getProductPrice() {
        return productPrice;
    }

    public void setProductPrice(BigDecimal productPrice) {
        this.productPrice = productPrice;
    }

    public BigDecimal getProductRealPrice() {
        return productRealPrice;
    }

    public void setProductRealPrice(BigDecimal productRealPrice) {
        this.productRealPrice = productRealPrice;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getProofPics() {
        return proofPics;
    }

    public void setProofPics(String proofPics) {
        this.proofPics = proofPics;
    }

    public String getHandleNote() {
        return handleNote;
    }

    public void setHandleNote(String handleNote) {
        this.handleNote = handleNote;
    }

    public String getHandleMan() {
        return handleMan;
    }

    public void setHandleMan(String handleMan) {
        this.handleMan = handleMan;
    }

    public String getReceiveMan() {
        return receiveMan;
    }

    public void setReceiveMan(String receiveMan) {
        this.receiveMan = receiveMan;
    }

    public Date getReceiveTime() {
        return receiveTime;
    }

    public void setReceiveTime(Date receiveTime) {
        this.receiveTime = receiveTime;
    }

    public String getReceiveNote() {
        return receiveNote;
    }

    public void setReceiveNote(String receiveNote) {
        this.receiveNote = receiveNote;
    }

    public String getCompany() {
        return company;
    }

    public void setCompany(String company) {
        this.company = company;
    }

    public String getCompanyNo() {
        return companyNo;
    }

    public void setCompanyNo(String companyNo) {
        this.companyNo = companyNo;
    }

    public Long getSubOrderId() {
        return subOrderId;
    }

    public void setSubOrderId(Long subOrderId) {
        this.subOrderId = subOrderId;
    }

    public Long getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(Long merchantId) {
        this.merchantId = merchantId;
    }

    public Long getOrderItemId() {
        return orderItemId;
    }

    public void setOrderItemId(Long orderItemId) {
        this.orderItemId = orderItemId;
    }

    public Integer getReturnQuantity() {
        return returnQuantity;
    }

    public void setReturnQuantity(Integer returnQuantity) {
        this.returnQuantity = returnQuantity;
    }

    public String getRefundRequestNo() {
        return refundRequestNo;
    }

    public void setRefundRequestNo(String refundRequestNo) {
        this.refundRequestNo = refundRequestNo;
    }

    public Date getAppealTime() {
        return appealTime;
    }

    public void setAppealTime(Date appealTime) {
        this.appealTime = appealTime;
    }

    public String getArbitrateResult() {
        return arbitrateResult;
    }

    public void setArbitrateResult(String arbitrateResult) {
        this.arbitrateResult = arbitrateResult;
    }

    public String getRefundTradeNo() {
        return refundTradeNo;
    }

    public void setRefundTradeNo(String refundTradeNo) {
        this.refundTradeNo = refundTradeNo;
    }

    public BigDecimal getRefundAmount() {
        return refundAmount;
    }

    public void setRefundAmount(BigDecimal refundAmount) {
        this.refundAmount = refundAmount;
    }

    public Integer getRefundStatus() {
        return refundStatus;
    }

    public void setRefundStatus(Integer refundStatus) {
        this.refundStatus = refundStatus;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(getClass().getSimpleName());
        sb.append(" [");
        sb.append("Hash = ").append(hashCode());
        sb.append(", id=").append(id);
        sb.append(", orderId=").append(orderId);
        sb.append(", companyAddressId=").append(companyAddressId);
        sb.append(", productId=").append(productId);
        sb.append(", orderSn=").append(orderSn);
        sb.append(", createTime=").append(createTime);
        sb.append(", memberUsername=").append(memberUsername);
        sb.append(", returnAmount=").append(returnAmount);
        sb.append(", freightRefundAmount=").append(freightRefundAmount);
        sb.append(", returnName=").append(returnName);
        sb.append(", returnPhone=").append(returnPhone);
        sb.append(", status=").append(status);
        sb.append(", handleTime=").append(handleTime);
        sb.append(", productPic=").append(productPic);
        sb.append(", productName=").append(productName);
        sb.append(", productBrand=").append(productBrand);
        sb.append(", productAttr=").append(productAttr);
        sb.append(", productCount=").append(productCount);
        sb.append(", productPrice=").append(productPrice);
        sb.append(", productRealPrice=").append(productRealPrice);
        sb.append(", reason=").append(reason);
        sb.append(", description=").append(description);
        sb.append(", proofPics=").append(proofPics);
        sb.append(", handleNote=").append(handleNote);
        sb.append(", handleMan=").append(handleMan);
        sb.append(", receiveMan=").append(receiveMan);
        sb.append(", receiveTime=").append(receiveTime);
        sb.append(", receiveNote=").append(receiveNote);
        sb.append(", company=").append(company);
        sb.append(", companyNo=").append(companyNo);
        sb.append(", subOrderId=").append(subOrderId);
        sb.append(", merchantId=").append(merchantId);
        sb.append(", orderItemId=").append(orderItemId);
        sb.append(", returnQuantity=").append(returnQuantity);
        sb.append(", refundRequestNo=").append(refundRequestNo);
        sb.append(", appealTime=").append(appealTime);
        sb.append(", arbitrateResult=").append(arbitrateResult);
        sb.append(", refundTradeNo=").append(refundTradeNo);
        sb.append(", refundAmount=").append(refundAmount);
        sb.append(", refundStatus=").append(refundStatus);
        sb.append(", serialVersionUID=").append(serialVersionUID);
        sb.append("]");
        return sb.toString();
    }
}