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
}
