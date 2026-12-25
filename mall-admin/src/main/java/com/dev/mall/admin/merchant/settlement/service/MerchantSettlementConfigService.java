package com.dev.mall.admin.merchant.settlement.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateParam;
import com.dev.mall.admin.merchant.settlement.dto.MerchantRateView;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigParam;
import com.dev.mall.admin.merchant.settlement.dto.SettlementConfigView;
import com.dev.mall.model.OmsMerchantRateLog;

/** 结算全局配置与商家费率覆盖（B-MT9-1，P9-01~P9-05）。 */
public interface MerchantSettlementConfigService {

    SettlementConfigView getConfig();

    SettlementConfigView updateConfig(SettlementConfigParam param);

    MerchantRateView getRate(Long merchantId);

    MerchantRateView updateRate(Long merchantId, MerchantRateParam param);

    CommonPage<OmsMerchantRateLog> listRateHistory(Long merchantId, Integer pageSize, Integer pageNum);
}
