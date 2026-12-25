package com.dev.mall.admin.merchant.order.service.impl;

import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.common.util.ParentOrderStatusProjector;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.admin.merchant.order.service.MerchantSubOrderService;
import com.github.pagehelper.PageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 商家子单服务实现（B-MT4）：归属过滤全部落在 SQL 的 merchant_id 条件里；
 * 发货 CAS 1→2 后在同一个事务内按子单投影重算父单状态。
 */
@Service
public class MerchantSubOrderServiceImpl implements MerchantSubOrderService {

    private final OmsSubOrderMapper subOrderMapper;
    private final OmsOrderMapper orderMapper;
    private final UmsMerchantMapper merchantMapper;

    public MerchantSubOrderServiceImpl(OmsSubOrderMapper subOrderMapper,
                                       OmsOrderMapper orderMapper,
                                       UmsMerchantMapper merchantMapper) {
        this.subOrderMapper = subOrderMapper;
        this.orderMapper = orderMapper;
        this.merchantMapper = merchantMapper;
    }

    @Override
    public List<OmsSubOrder> list(Long merchantId, Integer status, String keyword, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        List<OmsSubOrder> list = subOrderMapper.selectMerchantSubOrders(merchantId, status, keyword);
        fillMerchantName(list, merchantId);
        return list;
    }

    @Override
    public OmsSubOrder detail(Long merchantId, Long id) {
        OmsSubOrder sub = subOrderMapper.selectByMerchantAndId(id, merchantId);
        if (sub == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        fillMerchantName(List.of(sub), merchantId);
        List<OmsOrderItem> items = subOrderMapper.selectItemsBySubOrderId(id);
        sub.setItems(items == null ? new ArrayList<>() : items);
        return sub;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int ship(Long merchantId, Long id, String deliveryCompany, String deliverySn) {
        OmsSubOrder sub = subOrderMapper.selectByMerchantAndId(id, merchantId);
        if (sub == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        validateShipParam(deliveryCompany, deliverySn);
        return doShip(sub, merchantId, deliveryCompany, deliverySn);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int shipByPlatform(Long id, String deliveryCompany, String deliverySn) {
        OmsSubOrder sub = subOrderMapper.selectByPrimaryKey(id);
        if (sub == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        validateShipParam(deliveryCompany, deliverySn);
        return doShip(sub, null, deliveryCompany, deliverySn);
    }

    private int doShip(OmsSubOrder sub, Long merchantId, String deliveryCompany, String deliverySn) {
        if (Integer.valueOf(1).equals(sub.getLegacy())) {
            throw new ApiException(MerchantErrorCode.SUB_ORDER_STATUS_CONFLICT);
        }
        if (!Integer.valueOf(1).equals(sub.getStatus())) {
            throw new ApiException(MerchantErrorCode.SUB_ORDER_STATUS_CONFLICT);
        }
        subOrderMapper.lockParentOrder(sub.getParentOrderId());
        int count = subOrderMapper.updateShipCas(sub.getId(), merchantId, deliveryCompany.trim(), deliverySn.trim());
        if (count == 0) {
            throw new ApiException(MerchantErrorCode.SUB_ORDER_STATUS_CONFLICT);
        }
        recomputeParentStatus(sub.getParentOrderId());
        return count;
    }

    private void recomputeParentStatus(Long parentOrderId) {
        List<OmsSubOrder> subs = subOrderMapper.selectByParentOrderId(parentOrderId);
        if (subs == null || subs.isEmpty()) {
            return;
        }
        List<Integer> statuses = new ArrayList<>();
        for (OmsSubOrder sub : subs) {
            statuses.add(sub.getStatus());
        }
        int projected = ParentOrderStatusProjector.derive(statuses);
        OmsOrder parent = orderMapper.selectByPrimaryKey(parentOrderId);
        if (parent == null) {
            throw new IllegalStateException("父单不存在：" + parentOrderId);
        }
        OmsOrder update = new OmsOrder();
        update.setId(parentOrderId);
        update.setStatus(projected);
        if (projected == 3) {
            update.setConfirmStatus(1);
        }
        orderMapper.updateByPrimaryKeySelective(update);
    }

    private static void validateShipParam(String deliveryCompany, String deliverySn) {
        if (deliveryCompany == null || deliveryCompany.isBlank()) {
            Asserts.fail("物流公司不能为空");
        }
        if (deliverySn == null || deliverySn.isBlank()) {
            Asserts.fail("物流单号不能为空");
        }
    }

    private void fillMerchantName(List<OmsSubOrder> subs, Long merchantId) {
        if (subs == null || subs.isEmpty()) {
            return;
        }
        String name = null;
        if (merchantId != null && merchantId != 0L) {
            UmsMerchant merchant = merchantMapper.selectByPrimaryKey(merchantId);
            name = merchant != null && merchant.getName() != null && !merchant.getName().isBlank()
                    ? merchant.getName() : "未知商家";
        }
        for (OmsSubOrder sub : subs) {
            sub.setMerchantName(merchantId == null || merchantId == 0L ? "平台自营" : name);
        }
    }
}
