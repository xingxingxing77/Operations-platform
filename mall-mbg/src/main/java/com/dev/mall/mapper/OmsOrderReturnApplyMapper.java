package com.dev.mall.mapper;

import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import java.util.List;
import org.apache.ibatis.annotations.Param;

public interface OmsOrderReturnApplyMapper {
    long countByExample(OmsOrderReturnApplyExample example);

    int deleteByExample(OmsOrderReturnApplyExample example);

    int deleteByPrimaryKey(Long id);

    int insert(OmsOrderReturnApply row);

    int insertSelective(OmsOrderReturnApply row);

    List<OmsOrderReturnApply> selectByExample(OmsOrderReturnApplyExample example);

    OmsOrderReturnApply selectByPrimaryKey(Long id);

    int updateByExampleSelective(@Param("row") OmsOrderReturnApply row, @Param("example") OmsOrderReturnApplyExample example);

    int updateByExample(@Param("row") OmsOrderReturnApply row, @Param("example") OmsOrderReturnApplyExample example);

    int updateByPrimaryKeySelective(OmsOrderReturnApply row);

    int updateByPrimaryKey(OmsOrderReturnApply row);

    /** 按退款请求号查已有售后申请（B-MT5 P5-01 幂等）。 */
    OmsOrderReturnApply selectByRefundRequestNo(@Param("refundRequestNo") String refundRequestNo);

    /** 整子单全退时给最后一笔成功退款补记运费（条件更新：仅未补过时生效，B-MT9-2a）。 */
    int addFreightRefund(@Param("id") Long id, @Param("freightAmount") java.math.BigDecimal freightAmount);

    /** 某子单全部售后申请（B-MT9-2a 全退运费复核用）。 */
    List<OmsOrderReturnApply> selectBySubOrderId(@Param("subOrderId") Long subOrderId);
}