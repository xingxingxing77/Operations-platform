package com.dev.mall.portal.service;

import com.dev.mall.portal.domain.OmsOrderReturnApplyParam;
import com.dev.mall.portal.domain.OmsOrderReturnExpressParam;

/**
 * 订单退货管理Service
 */
public interface OmsPortalOrderReturnApplyService {
    /**
     * 提交申请
     */
    int create(OmsOrderReturnApplyParam returnApply);

    /**
     * 会员填写退货寄回的快递公司与物流单号（T-48①）。
     * 只有「1 退货中」的申请可填；填了它，后台才允许对这条申请发起退款。
     */
    int updateExpress(Long applyId, OmsOrderReturnExpressParam param);

    /**
     * 「我的售后」列表（批30 N-3）。归属按<b>会话里的会员名</b>过滤——
     * 🔴 {@code oms_order_return_apply} 没有 member_id 列（零 DDL 前提下只能按 member_username 查）。
     * 返回的是投影 VO，<b>不含 returnPhone</b>；列表必须带 orderId/orderSn/productName/returnAmount/reason
     * （⚪ 后台那条 admin list 的投影不回这几列，C 端不许照抄，见契约 PC-01 的 N-3 现证）。
     */
    com.dev.mall.common.api.CommonPage<com.dev.mall.portal.domain.PortalReturnApplyItem> list(Integer pageSize, Integer pageNum);

    /**
     * 单条退货申请详情（批30 N-3）：比列表多 description / proofPics（对象 key 逗号串）/ 公司收货地址 / 物流单号。
     * 不是本人的申请 ⇒ 本仓统一失败体，不回任何内容。
     */
    com.dev.mall.portal.domain.PortalReturnApplyItem detail(Long id);
}
