package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * C 端「我的售后」列表/详情投影（批30 N-3）。
 *
 * <p>🔴 两条刻意的形状：
 * <ol>
 *   <li><b>字段不许照后台那条 list 抄</b>：后台 {@code GET /mall-admin/returnApply/list} 的投影不回
 *       {@code orderId/orderSn/productName/returnAmount/reason}（09-25 22:0x 一手：23/23 行这几列全 null），
 *       而 C 端列表要显示"哪一单、退多少钱、什么原因"⇒ 本类显式带上这几列。</li>
 *   <li><b>不含 {@code returnPhone}</b>（契约点名要裁的字段）：寄回联系电话对"我自己看我的售后"没有用处，
 *       而实体里有它 ⇒ 必须显式映射到 VO，不能图省事直接 return 实体（那等于整份回显，含 {@code memberUsername} 之类）。</li>
 * </ol>
 *
 * <p>⚪ {@code proofPics} 存的是<b>对象 key 的逗号串</b>（批29 乙组 P-4 口径），展示端自己拼 base；
 * 本口不拼 URL，避免把 host 写进任何回显里。
 */
@Data
@Schema(title = "PortalReturnApplyItem", description = "C 端退货申请（列表与详情共用，不含 returnPhone）")
public class PortalReturnApplyItem {

    @Schema(title = "申请 id")
    private Long id;

    @Schema(title = "订单 id")
    private Long orderId;

    @Schema(title = "订单编号")
    private String orderSn;

    @Schema(title = "商品 id")
    private Long productId;

    @Schema(title = "商品名")
    private String productName;

    @Schema(title = "商品规格")
    private String productAttr;

    @Schema(title = "商品图")
    private String productPic;

    @Schema(title = "退货数量")
    private Integer productCount;

    @Schema(title = "退款金额")
    private BigDecimal returnAmount;

    @Schema(title = "退货原因")
    private String reason;

    @Schema(title = "问题描述（详情才有，列表为 null）")
    private String description;

    @Schema(title = "凭证对象 key 逗号串（详情才有，列表为 null）")
    private String proofPics;

    @Schema(title = "状态：0->待处理；1->退货中；2->已完成；3->已拒绝")
    private Integer status;

    @Schema(title = "公司收货地址 id（详情才有）。⚪ v1 只回 id 不回地址文本：那要 join oms_company_address，"
            + "而地址文案属联调时再定的事（契约 N-3 列出的字段里没有它），前端先按「以客服告知为准」显示")
    private Long companyAddressId;

    @Schema(title = "会员寄回用的物流公司（updateExpress 写进去的那两列之一）")
    private String company;

    @Schema(title = "寄回物流单号")
    private String companyNo;

    @Schema(title = "退货人姓名")
    private String returnName;

    @Schema(title = "申请时间")
    private Date createTime;

    @Schema(title = "处理时间")
    private Date handleTime;
}
