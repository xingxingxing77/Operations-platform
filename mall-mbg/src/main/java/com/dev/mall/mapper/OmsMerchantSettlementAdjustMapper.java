package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantSettlementAdjust;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_settlement_adjust 基础 Mapper；SQL 见 {@code OmsMerchantSettlementAdjustMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantSettlementAdjustMapper {

    int insert(OmsMerchantSettlementAdjust row);

    OmsMerchantSettlementAdjust selectByPrimaryKey(@Param("id") Long id);

    OmsMerchantSettlementAdjust selectByReturnApplyId(@Param("byReturnApplyId") Long byReturnApplyId);
}
