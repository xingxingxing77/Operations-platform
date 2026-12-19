package com.dev.mall.mapper;

import com.dev.mall.model.OmsMerchantInvoice;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_merchant_invoice 基础 Mapper；SQL 见 {@code OmsMerchantInvoiceMapper.xml}（B-MT9-1）。 */
public interface OmsMerchantInvoiceMapper {

    int insert(OmsMerchantInvoice row);

    OmsMerchantInvoice selectByPrimaryKey(@Param("id") Long id);
}
