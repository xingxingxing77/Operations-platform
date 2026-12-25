package com.dev.mall.admin.aftersale.service;

import com.dev.mall.admin.aftersale.dto.OmsOrderReturnApplyResult;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyArbitrateParam;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyQueryParam;
import com.dev.mall.admin.order.dto.OmsUpdateStatusParam;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsRefundSideEffectFailLog;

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
     * 这里经 Feign 转调 portal 的内部接口 {@code /internal/returnApply/{id}/refund} 执行。
     *
     * @param operator 后台管理员用户名，作为审计字段传给 portal；不参与归属判定
     */
    PortalRefundResult refund(Long id, String operator);

    /** 商家面列表：只返回当前商家的申请。 */
    List<OmsOrderReturnApply> listByMerchant(Long merchantId, OmsReturnApplyQueryParam queryParam,
                                             Integer pageSize, Integer pageNum);

    /** 商家面详情：非当前商家统一抛 404（MERCHANT_RESOURCE_NOT_FOUND）。 */
    OmsOrderReturnApply getMerchantItem(Long merchantId, Long id);

    /** 商家面状态更新：仅允许合法来源状态，条件更新带 merchant_id；非本商家 404。 */
    int updateMerchantStatus(Long merchantId, Long id, OmsUpdateStatusParam statusParam);

    /** 商家面退款发起：归属校验成功后才转调 portal，非本商家 404 且不调通道。 */
    PortalRefundResult refundByMerchant(Long merchantId, Long id, String operator);

    /** 平台仲裁（A5-02）：仅商家已拒绝、会员已申诉且未超时；通过后触发退款。 */
    PortalRefundResult arbitrate(Long id, OmsReturnApplyArbitrateParam param);

    /** 退款副作用失败账列表（经 portal 内部接口读取）。 */
    List<OmsRefundSideEffectFailLog> listSideEffectFailLogs(Integer status, int limit);

    /** 重试一条退款副作用失败记录（经 portal 内部接口执行）。 */
    int retrySideEffectFailLog(Long id);
}
