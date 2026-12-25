package com.dev.mall.portal.aftersale.service;

import com.dev.mall.portal.aftersale.dto.OmsOrderReturnApplyParam;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnExpressParam;

/**
 * 订单退货管理Service
 */
public interface OmsPortalOrderReturnApplyService {
    /**
     * 提交申请
     */
    int create(OmsOrderReturnApplyParam returnApply);

    /**
     * 会员填写退货寄回的快递公司与物流单号。
     * 只有「1 退货中」状态的申请可填；填了它，后台才允许对这条申请发起退款。
     */
    int updateExpress(Long applyId, OmsOrderReturnExpressParam param);

    /**
     * 「我的售后」分页列表。归属按<b>会话里的会员名</b>过滤：
     * {@code oms_order_return_apply} 表没有 member_id 列，只能按 member_username 匹配。
     * 返回的是投影 VO，<b>不含 returnPhone</b>；列表必须带 orderId/orderSn/productName/returnAmount/reason，
     * 后台的 admin 列表投影不含这几列，C 端不能照抄后台的返回。
     */
    com.dev.mall.common.api.CommonPage<com.dev.mall.portal.aftersale.dto.PortalReturnApplyItem> list(Integer pageSize, Integer pageNum);

    /**
     * 单条退货申请详情：比列表多 description / proofPics（对象 key 逗号串）/ 公司收货地址 / 物流单号。
     * 查看他人的申请时返回统一的失败响应，不回任何内容。
     */
    com.dev.mall.portal.aftersale.dto.PortalReturnApplyItem detail(Long id);

    /** 会员对已拒绝的售后发起申诉（可配置时限内，幂等）。 */
    int appeal(Long id);
}
