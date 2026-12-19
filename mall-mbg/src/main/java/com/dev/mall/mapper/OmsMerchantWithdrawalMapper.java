package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantWithdrawal;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_withdrawal 基础 Mapper；SQL 见 {@code OmsMerchantWithdrawalMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantWithdrawalMapper {

    int insert(OmsMerchantWithdrawal row);

    OmsMerchantWithdrawal selectByPrimaryKey(@Param("id") Long id);
}
