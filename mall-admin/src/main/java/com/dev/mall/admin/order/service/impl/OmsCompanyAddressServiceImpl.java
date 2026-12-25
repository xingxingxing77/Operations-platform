package com.dev.mall.admin.order.service.impl;

import com.dev.mall.mapper.OmsCompanyAddressMapper;
import com.dev.mall.model.OmsCompanyAddress;
import com.dev.mall.model.OmsCompanyAddressExample;
import com.dev.mall.admin.order.service.OmsCompanyAddressService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 收货地址管理Service实现类
 */
@Service
public class OmsCompanyAddressServiceImpl implements OmsCompanyAddressService {
    @Autowired
    private OmsCompanyAddressMapper companyAddressMapper;
    @Override
    public List<OmsCompanyAddress> list() {
        return companyAddressMapper.selectByExample(new OmsCompanyAddressExample());
    }
}
