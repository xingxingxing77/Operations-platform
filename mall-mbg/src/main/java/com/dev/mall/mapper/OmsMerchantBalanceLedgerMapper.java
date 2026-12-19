package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantBalanceLedger;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_balance_ledger 基础 Mapper；SQL 见 {@code OmsMerchantBalanceLedgerMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantBalanceLedgerMapper {

    int insert(OmsMerchantBalanceLedger row);

    OmsMerchantBalanceLedger selectByPrimaryKey(@Param("id") Long id);
}
