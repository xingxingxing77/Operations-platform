package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantStatement;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_statement 基础 Mapper；SQL 见 {@code OmsMerchantStatementMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantStatementMapper {

    int insert(OmsMerchantStatement row);

    OmsMerchantStatement selectByPrimaryKey(@Param("id") Long id);
}
