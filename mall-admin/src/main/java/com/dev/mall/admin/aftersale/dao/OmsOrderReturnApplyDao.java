package com.dev.mall.admin.aftersale.dao;

import com.dev.mall.admin.aftersale.dto.OmsOrderReturnApplyResult;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyQueryParam;
import com.dev.mall.model.OmsOrderReturnApply;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 订单退货申请自定义Dao
 */
public interface OmsOrderReturnApplyDao {
    /**
     * 查询申请列表
     */
    List<OmsOrderReturnApply> getList(@Param("queryParam") OmsReturnApplyQueryParam queryParam);

    /**
     * 获取申请详情
     */
    OmsOrderReturnApplyResult getDetail(@Param("id")Long id);

    /** 商家面列表：merchant_id 由服务层从 MerchantContext 取，SQL 写死过滤条件。 */
    List<OmsOrderReturnApply> getMerchantList(@Param("queryParam") OmsReturnApplyQueryParam queryParam,
                                               @Param("merchantId") Long merchantId);

    /** 商家面详情/归属校验：id + merchant_id；查不到即 404。 */
    OmsOrderReturnApply selectByMerchantAndId(@Param("id") Long id, @Param("merchantId") Long merchantId);

    /** 商家面状态更新 CAS：WHERE id + merchant_id + status IN (合法来源状态)。 */
    int updateStatusOwned(@Param("row") OmsOrderReturnApply row,
                          @Param("merchantId") Long merchantId,
                          @Param("statuses") List<Integer> statuses);

    /** 平台仲裁 CAS：id + status=3 + appeal_time 非空 + arbitrate_result 为空。 */
    int arbitrateCas(@Param("row") OmsOrderReturnApply row, @Param("id") Long id);
}
