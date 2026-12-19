package com.dev.mall.mapper;

import com.dev.mall.model.OmsSettlementConfig;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** oms_settlement_config 基础 Mapper；SQL 见 {@code OmsSettlementConfigMapper.xml}（B-MT9-1）。 */
public interface OmsSettlementConfigMapper {

    int insert(OmsSettlementConfig row);

    OmsSettlementConfig selectByPrimaryKey(@Param("id") Long id);

    int updateByPrimaryKey(OmsSettlementConfig row);
}
