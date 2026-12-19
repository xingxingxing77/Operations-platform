package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantSettlement;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_settlement 基础 Mapper；SQL 见 {@code OmsMerchantSettlementMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantSettlementMapper {

    int insert(OmsMerchantSettlement row);

    OmsMerchantSettlement selectByPrimaryKey(@Param("id") Long id);

    OmsMerchantSettlement selectBySubOrderId(@Param("bySubOrderId") Long bySubOrderId);
}
