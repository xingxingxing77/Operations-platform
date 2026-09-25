package com.dev.mall.portal.service.impl;

import com.dev.mall.common.api.CommonPage;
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
import com.dev.mall.portal.domain.OmsOrderReturnExpressParam;
import com.dev.mall.portal.domain.PortalReturnApplyItem;
import com.dev.mall.portal.service.OmsPortalOrderReturnApplyService;
import com.dev.mall.portal.service.UmsMemberService;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import com.dev.mall.portal.util.MemberMediaKeys;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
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
    /** 建表口径（{@code document/sql/mall.sql:760}）：0->待处理；1->退货中；2->已完成；3->已拒绝 */
    private static final int APPLY_IN_PROGRESS = 1;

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
        // 🔴 批29 乙组 Q1-c：凭证图必须是本账号从 /member/file/upload 传出来的 key（改前这串原样入库 ⇒ 传什么都收）
        MemberMediaKeys.assertOwnedCsv(returnApply.getProofPics(), member.getId());
        realApply.setProofPics(returnApply.getProofPics());
        realApply.setStatus(0);
        realApply.setCreateTime(new Date());
        return returnApplyMapper.insert(realApply);
    }

    @Override
    public CommonPage<PortalReturnApplyItem> list(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        // 🔴 按会话里的会员名过滤：这张表没有 member_id（零 DDL 前提下只有这一条路），
        // 而 username 来自会话不是客户端自报 ⇒ 和 create/updateExpress 同一条归属纪律
        example.createCriteria().andMemberUsernameEqualTo(member.getUsername());
        example.setOrderByClause("create_time desc");
        List<OmsOrderReturnApply> rows = returnApplyMapper.selectByExample(example);
        CommonPage<OmsOrderReturnApply> rawPage = CommonPage.restPage(rows);
        CommonPage<PortalReturnApplyItem> page = new CommonPage<>();
        page.setPageNum(rawPage.getPageNum());
        page.setPageSize(rawPage.getPageSize());
        page.setTotal(rawPage.getTotal());
        page.setTotalPage(rawPage.getTotalPage());
        List<PortalReturnApplyItem> items = new ArrayList<>();
        for (OmsOrderReturnApply row : rows) {
            items.add(toItem(row, false));
        }
        page.setList(items);
        return page;
    }

    @Override
    public PortalReturnApplyItem detail(Long id) {
        UmsMember member = memberService.getCurrentMember();
        OmsOrderReturnApply row = returnApplyMapper.selectByPrimaryKey(id);
        if (row == null || !member.getUsername().equals(row.getMemberUsername())) {
            // 与订单详情那条口同款失败体：不存在的 id 与别人的 id 都拒，不回一份"字段全 null 的空壳"
            Asserts.fail("退货申请不存在或不属于当前会员");
        }
        return toItem(row, true);
    }

    /**
     * 实体 → 投影 VO。🔴 这里<b>故意逐字段列出来</b>而不是 BeanUtils.copy：实体里有
     * {@code returnPhone}（寄回联系电话，契约点名要裁）与 {@code memberUsername} 这类不该整体回显的列。
     *
     * @param withDetail true=详情（多 description / proofPics / 公司收货地址 / 物流单号）
     */
    private static PortalReturnApplyItem toItem(OmsOrderReturnApply row, boolean withDetail) {
        PortalReturnApplyItem item = new PortalReturnApplyItem();
        item.setId(row.getId());
        item.setOrderId(row.getOrderId());
        item.setOrderSn(row.getOrderSn());
        item.setProductId(row.getProductId());
        item.setProductName(row.getProductName());
        item.setProductAttr(row.getProductAttr());
        item.setProductPic(row.getProductPic());
        item.setProductCount(row.getProductCount());
        item.setReturnAmount(row.getReturnAmount());
        item.setReason(row.getReason());
        item.setStatus(row.getStatus());
        item.setReturnName(row.getReturnName());
        item.setCompany(row.getCompany());
        item.setCompanyNo(row.getCompanyNo());
        item.setCreateTime(row.getCreateTime());
        item.setHandleTime(row.getHandleTime());
        if (withDetail) {
            item.setDescription(row.getDescription());
            item.setProofPics(row.getProofPics());
            item.setCompanyAddressId(row.getCompanyAddressId());
        }
        return item;
    }

    /**
     * T-48①：会员寄回后填快递公司与单号。三条校验照 {@link #create} 同款 ——
     * 归属取登录态比对（不接受前端传会员名）、状态必须是 1 退货中（0 还没批、2 已完成、3 已拒绝都不该再填）、
     * 单号必须非空白（空白串等于没填，退款门那边读出来也是「没有」）。
     */
    @Override
    @Transactional
    public int updateExpress(Long applyId, OmsOrderReturnExpressParam param) {
        if (applyId == null) {
            Asserts.fail("退货申请不存在");
        }
        if (param == null || param.getCompanyNo() == null || param.getCompanyNo().isBlank()) {
            Asserts.fail("退货物流单号不能为空");
        }
        UmsMember member = memberService.getCurrentMember();
        OmsOrderReturnApply apply = returnApplyMapper.selectByPrimaryKey(applyId);
        if (apply == null || !member.getUsername().equals(apply.getMemberUsername())) {
            Asserts.fail("退货申请不存在或不属于当前会员");
        }
        if (apply.getStatus() == null || apply.getStatus() != APPLY_IN_PROGRESS) {
            Asserts.fail("只有退货中的申请可以填写寄回单号");
        }
        OmsOrderReturnApply update = new OmsOrderReturnApply();
        update.setId(applyId);
        update.setCompany(param.getCompany());
        update.setCompanyNo(param.getCompanyNo().trim());
        return returnApplyMapper.updateByPrimaryKeySelective(update);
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
