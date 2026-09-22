package com.dev.mall.service;

import com.dev.mall.dto.OmsOrderReturnApplyResult;
import com.dev.mall.dto.OmsReturnApplyQueryParam;
import com.dev.mall.dto.OmsUpdateStatusParam;
import com.dev.mall.dto.PortalRefundResult;
import com.dev.mall.model.OmsOrderReturnApply;

import java.util.List;

/**
 * 退货申请管理Service
 */
public interface OmsOrderReturnApplyService {
    /**
     * 分页查询申请
     */
    List<OmsOrderReturnApply> list(OmsReturnApplyQueryParam queryParam, Integer pageSize, Integer pageNum);

    /**
     * 批量删除申请
     */
    int delete(List<Long> ids);

    /**
     * 修改申请状态
     */
    int updateStatus(Long id, OmsUpdateStatusParam statusParam);

    /**
     * 获取指定申请详情
     */
    OmsOrderReturnApplyResult getItem(Long id);

    /**
     * 发起退款。<strong>本服务不直接对接支付宝</strong>：通道凭据只配在 mall-portal，
     * 这里经 Feign 转调 portal 的内部接口 {@code /internal/returnApply/{id}/refund} 执行
     * （理由与机制见 docs/decisions.md D20、D41）。
     *
     * @param operator 后台管理员用户名，作为审计字段传给 portal；不参与归属判定
     */
    PortalRefundResult refund(Long id, String operator);
}
