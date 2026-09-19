package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderItemExample;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.domain.OmsOrderReturnApplyParam;
import com.dev.mall.portal.service.OmsPortalOrderReturnApplyService;
import com.dev.mall.portal.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

/**
 * 订单退货管理Service实现类。
 * 三条安全约束（退款上线的前置条件）：订单一律校验归属；退货金额与商品信息一律取订单项，
 * 不接受前端传入（否则接上真实退款后就是「可指定金额的资损口」）；会员名一律取登录态。
 */
@Service
public class OmsPortalOrderReturnApplyServiceImpl implements OmsPortalOrderReturnApplyService {
    /** 退货申请状态：0->退货中；1->已完成；2->退货中关闭 */
    private static final int APPLY_CLOSED = 2;

    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private UmsMemberService memberService;

    @Override
    @Transactional
    public int create(OmsOrderReturnApplyParam returnApply) {
        UmsMember member = memberService.getCurrentMember();
        OmsOrder order = orderMapper.selectByPrimaryKey(returnApply.getOrderId());
        if (order == null || !member.getId().equals(order.getMemberId())
                || Integer.valueOf(1).equals(order.getDeleteStatus())) {
            Asserts.fail("订单不存在或不属于当前会员");
        }
        Integer orderStatus = order.getStatus();
        if (orderStatus == null || orderStatus < 1 || orderStatus > 3) {
            Asserts.fail("只有已支付且未关闭的订单可以申请退货");
        }
        OmsOrderItem orderItem = matchOrderItem(order.getId(), returnApply);
        OmsOrderReturnApplyExample existsExample = new OmsOrderReturnApplyExample();
        existsExample.createCriteria()
                .andOrderIdEqualTo(order.getId())
                .andProductIdEqualTo(orderItem.getProductId())
                .andStatusNotEqualTo(APPLY_CLOSED);
        if (returnApplyMapper.countByExample(existsExample) > 0) {
            Asserts.fail("该商品已提交过退货申请");
        }

        OmsOrderReturnApply realApply = new OmsOrderReturnApply();
        realApply.setOrderId(order.getId());
        realApply.setOrderSn(order.getOrderSn());
        realApply.setMemberUsername(member.getUsername());
        realApply.setProductId(orderItem.getProductId());
        realApply.setProductName(orderItem.getProductName());
        realApply.setProductPic(orderItem.getProductPic());
        realApply.setProductBrand(orderItem.getProductBrand());
        realApply.setProductAttr(orderItem.getProductAttr());
        realApply.setProductCount(orderItem.getProductQuantity());
        realApply.setProductPrice(orderItem.getProductPrice());
        realApply.setProductRealPrice(orderItem.getRealAmount());
        realApply.setReturnAmount(refundAmountOf(orderItem, order));
        realApply.setReturnName(returnApply.getReturnName());
        realApply.setReturnPhone(returnApply.getReturnPhone());
        realApply.setReason(returnApply.getReason());
        realApply.setDescription(returnApply.getDescription());
        realApply.setProofPics(returnApply.getProofPics());
        realApply.setStatus(0);
        realApply.setCreateTime(new Date());
        return returnApplyMapper.insert(realApply);
    }

    /**
     * 指定了商品属性时精确匹配，避免多规格订单退错商品
     */
    private OmsOrderItem matchOrderItem(Long orderId, OmsOrderReturnApplyParam param) {
        OmsOrderItemExample example = new OmsOrderItemExample();
        OmsOrderItemExample.Criteria criteria = example.createCriteria()
                .andOrderIdEqualTo(orderId)
                .andProductIdEqualTo(param.getProductId());
        if (param.getProductAttr() != null && !param.getProductAttr().isBlank()) {
            criteria.andProductAttrEqualTo(param.getProductAttr());
        }
        List<OmsOrderItem> items = orderItemMapper.selectByExample(example);
        if (CollectionUtils.isEmpty(items)) {
            Asserts.fail("该订单不包含所退商品或规格不匹配");
        }
        return items.get(0);
    }

    private BigDecimal refundAmountOf(OmsOrderItem item, OmsOrder order) {
        BigDecimal amount = item.getRealAmount();
        if (amount == null) {
            amount = item.getProductPrice().multiply(BigDecimal.valueOf(item.getProductQuantity()));
        }
        // 退货金额以订单项实付为准，且不得超过订单实付金额
        if (order.getPayAmount() != null && amount.compareTo(order.getPayAmount()) > 0) {
            return order.getPayAmount();
        }
        return amount;
    }
}
