package com.dev.mall.portal.aftersale.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.common.util.RefundQuotaGuard;
import com.dev.mall.mapper.OmsOrderItemMapper;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderItemExample;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnApplyParam;
import com.dev.mall.portal.aftersale.dto.OmsOrderReturnExpressParam;
import com.dev.mall.portal.aftersale.dto.PortalReturnApplyItem;
import com.dev.mall.portal.aftersale.service.OmsPortalOrderReturnApplyService;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.shared.util.MemberMediaKeys;
import com.github.pagehelper.PageHelper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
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
    /** 重复校验的排除值：状态为此值的历史申请不再拦截新的退货申请 */
    private static final int APPLY_CLOSED = 2;
    /** 建表注释里的取值（{@code document/sql/mall.sql:760}）：0->待处理；1->退货中；2->已完成；3->已拒绝 */
    private static final int APPLY_IN_PROGRESS = 1;
    /** 售后被商家拒绝：允许申诉与平台仲裁的来源态。 */
    private static final int APPLY_REJECTED = 3;

    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private UmsMemberService memberService;
    /** L1b 业务阶段事实：售后受理与退款申请是两条不同的阶段，⛔ 受理不等于退款完成。 */
    @Autowired
    private com.dev.mall.portal.ops.component.TradeFactRecorder tradeFactRecorder;

    /** 会员申诉时限（小时，默认 48）；平台仲裁时限同用此值。 */
    @Value("${mall.merchant.return-appeal-hours:48}")
    private long appealHours = 48;

    /** 会员对订单中的商品发起退货申请；归属、订单状态与重复申请都在写库前校验。 */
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
        // B-MT8：存量订单回填后 legacy=1 子单的明细也有 sub_order_id；旧订单继续走旧父单退款路径（D122）。
        OmsSubOrder subOrder = orderItem.getSubOrderId() == null
                ? null
                : subOrderMapper.selectByPrimaryKey(orderItem.getSubOrderId());
        if (orderItem.getSubOrderId() != null && subOrder == null) {
            Asserts.fail("子单不存在");
        }
        boolean newPath = subOrder != null && !Integer.valueOf(1).equals(subOrder.getLegacy());
        int quantity = newPath
                ? resolveReturnQuantity(orderItem, returnApply)
                : (orderItem.getProductQuantity() == null ? 1 : orderItem.getProductQuantity());
        BigDecimal unitReal = newPath ? unitRealAmount(orderItem) : null;
        BigDecimal amount = newPath
                ? unitReal.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP)
                : refundAmountOf(orderItem, order);
        String requestNo = trimToNull(returnApply.getRefundRequestNo());
        if (requestNo != null && requestNo.length() > 64) {
            Asserts.fail("退款请求号过长");
        }
        if (requestNo != null) {
            OmsOrderReturnApply existing = returnApplyMapper.selectByRefundRequestNo(requestNo);
            if (existing != null) {
                if (member.getUsername().equals(existing.getMemberUsername())
                        && order.getId().equals(existing.getOrderId())
                        && orderItem.getId().equals(existing.getOrderItemId())
                        && Integer.valueOf(quantity).equals(existing.getReturnQuantity())) {
                    return 1;
                }
                throw new ApiException(MerchantErrorCode.RETURN_APPLY_DUPLICATE_REQUEST);
            }
        }

        if (newPath) {
            assertNewPathQuota(order, orderItem, subOrder, quantity, amount);
        } else {
            OmsOrderReturnApplyExample existsExample = new OmsOrderReturnApplyExample();
            existsExample.createCriteria()
                    .andOrderIdEqualTo(order.getId())
                    .andProductIdEqualTo(orderItem.getProductId())
                    .andStatusNotEqualTo(APPLY_CLOSED);
            if (returnApplyMapper.countByExample(existsExample) > 0) {
                Asserts.fail("该商品已提交过退货申请");
            }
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
        realApply.setProductCount(quantity);
        realApply.setProductPrice(orderItem.getProductPrice());
        realApply.setProductRealPrice(newPath ? unitReal : orderItem.getRealAmount());
        realApply.setReturnAmount(amount);
        // B-MT9-2a：创建售后时不确定运费，补记只发生在退款执行复核整子单全退时
        realApply.setFreightRefundAmount(BigDecimal.ZERO);
        realApply.setReturnName(returnApply.getReturnName());
        realApply.setReturnPhone(returnApply.getReturnPhone());
        realApply.setReason(returnApply.getReason());
        realApply.setDescription(returnApply.getDescription());
        // 凭证图必须是本账号从 /member/file/upload 上传得到的 key（没有这道校验，这串会原样入库，传什么都收）
        MemberMediaKeys.assertOwnedCsv(returnApply.getProofPics(), member.getId());
        realApply.setProofPics(returnApply.getProofPics());
        realApply.setStatus(0);
        realApply.setCreateTime(new Date());
        realApply.setSubOrderId(newPath ? subOrder.getId() : null);
        realApply.setMerchantId(newPath ? subOrder.getMerchantId() : 0L);
        realApply.setOrderItemId(orderItem.getId());
        realApply.setReturnQuantity(quantity);
        realApply.setRefundRequestNo(requestNo);
        int inserted;
        try {
            inserted = returnApplyMapper.insert(realApply);
        } catch (DuplicateKeyException e) {
            if (requestNo != null) {
                OmsOrderReturnApply existing = returnApplyMapper.selectByRefundRequestNo(requestNo);
                if (existing != null
                        && member.getUsername().equals(existing.getMemberUsername())
                        && order.getId().equals(existing.getOrderId())
                        && orderItem.getId().equals(existing.getOrderItemId())
                        && Integer.valueOf(quantity).equals(existing.getReturnQuantity())) {
                    return 1;
                }
                throw new ApiException(MerchantErrorCode.RETURN_APPLY_DUPLICATE_REQUEST);
            }
            throw e;
        }
        if (newPath && inserted > 0) {
            subOrderMapper.refreshRefundStatus(subOrder.getId());
        }
        if (tradeFactRecorder.isEnabled()) {
            // 两条事实：受理（after_sale）与退款申请（refund_request）。退款是否到账由 payment 域另记，
            // 这里 state 只表示"申请已受理"，⛔ 不写成退款成功。
            Long applyId = realApply.getId();
            String sourceEventId = "return-apply:" + applyId;
            tradeFactRecorder.record("after_sale", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                    "return_apply", applyId, order.getId(), order.getOrderSn(), sourceEventId,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                    realApply.getCreateTime(),
                    com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_AFTER_SALE, sourceEventId,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                            "product_id", realApply.getProductId(),
                            "product_count", realApply.getProductCount(),
                            "sub_order_id", realApply.getSubOrderId(),
                            "order_item_id", realApply.getOrderItemId(),
                            "return_quantity", realApply.getReturnQuantity(),
                            "merchant_id", realApply.getMerchantId(),
                            "apply_status", 0));
            tradeFactRecorder.record("refund_request", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                    "return_apply", applyId, order.getId(), order.getOrderSn(), sourceEventId,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                    realApply.getCreateTime(),
                    com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_AFTER_SALE, sourceEventId,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                            "return_amount", realApply.getReturnAmount(),
                            "refund_request_no", requestNo,
                            "refund_status", "requested"));
        }
        return inserted;
    }

    /** 分页查询当前会员的退货申请列表（不含详情字段）。 */
    @Override
    public CommonPage<PortalReturnApplyItem> list(Integer pageSize, Integer pageNum) {
        UmsMember member = memberService.getCurrentMember();
        PageHelper.startPage(pageNum, pageSize);
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        // 按会话里的会员名过滤：这张表没有 member_id 列（不改表结构的前提下只有这一条路），
        // 而 username 来自登录会话不是客户端自报，与 create/updateExpress 同一条归属校验原则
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

    /** 查询当前会员的退货申请详情；不存在的或别人的申请一律拒绝。 */
    @Override
    public PortalReturnApplyItem detail(Long id) {
        UmsMember member = memberService.getCurrentMember();
        OmsOrderReturnApply row = returnApplyMapper.selectByPrimaryKey(id);
        if (row == null || !member.getUsername().equals(row.getMemberUsername())) {
            // 与订单详情接口同样的失败语义：不存在的 id 与别人的 id 都拒，不返回一份"字段全 null 的空壳"
            Asserts.fail("退货申请不存在或不属于当前会员");
        }
        return toItem(row, true);
    }

    /**
     * 实体 → 投影 VO。这里故意逐字段列出来而不是 BeanUtils.copy：实体里有
     * {@code returnPhone}（寄回联系电话，接口约定不回显）与 {@code memberUsername} 这类不该整体回显的列。
     *
     * @param withDetail true=详情（多返回 description / proofPics / 公司收货地址）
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
        item.setSubOrderId(row.getSubOrderId());
        item.setMerchantId(row.getMerchantId());
        item.setOrderItemId(row.getOrderItemId());
        item.setReturnQuantity(row.getReturnQuantity());
        item.setRefundRequestNo(row.getRefundRequestNo());
        item.setRefundStatus(row.getRefundStatus());
        item.setAppealTime(row.getAppealTime());
        if (withDetail) {
            item.setDescription(row.getDescription());
            item.setProofPics(row.getProofPics());
            item.setCompanyAddressId(row.getCompanyAddressId());
        }
        return item;
    }

    /**
     * 会员寄回后填快递公司与单号。三条校验与 {@link #create} 同一原则——
     * 归属取登录态比对（不接受前端传会员名）、状态必须是 1 退货中（0 待处理、2 已完成、3 已拒绝都不该再填）、
     * 单号必须非空白（空白串等于没填，退款侧读出来也视为「没有」）。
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

    /** 会员申诉：仅本人、已被商家拒绝、在可配置时限内；重复申诉幂等返回 1。 */
    @Override
    @Transactional
    public int appeal(Long id) {
        UmsMember member = memberService.getCurrentMember();
        OmsOrderReturnApply apply = returnApplyMapper.selectByPrimaryKey(id);
        if (apply == null || !member.getUsername().equals(apply.getMemberUsername())) {
            Asserts.fail("退货申请不存在或不属于当前会员");
        }
        if (apply.getStatus() == null || apply.getStatus() != APPLY_REJECTED) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_STATUS_CONFLICT);
        }
        Date base = apply.getHandleTime() != null ? apply.getHandleTime() : apply.getCreateTime();
        if (base == null || expired(base)) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_ARBITRATION_EXPIRED);
        }
        if (apply.getAppealTime() != null) {
            return 1;
        }
        OmsOrderReturnApply update = new OmsOrderReturnApply();
        update.setAppealTime(new Date());
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria()
                .andIdEqualTo(id)
                .andMemberUsernameEqualTo(member.getUsername())
                .andStatusEqualTo(APPLY_REJECTED);
        int rows = returnApplyMapper.updateByExampleSelective(update, example);
        if (rows > 0) {
            return rows;
        }
        OmsOrderReturnApply latest = returnApplyMapper.selectByPrimaryKey(id);
        if (latest != null && latest.getAppealTime() != null) {
            return 1;
        }
        throw new ApiException(MerchantErrorCode.RETURN_APPLY_ARBITRATION_EXPIRED);
    }

    /** 指定了商品属性时精确匹配，避免多规格订单退错商品；带 orderItemId 时优先按明细定位。 */
    private OmsOrderItem matchOrderItem(Long orderId, OmsOrderReturnApplyParam param) {
        if (param.getOrderItemId() != null) {
            OmsOrderItem item = orderItemMapper.selectByPrimaryKey(param.getOrderItemId());
            if (item == null || !orderId.equals(item.getOrderId())
                    || (param.getProductId() != null && !param.getProductId().equals(item.getProductId()))) {
                Asserts.fail("该订单不包含所退商品或规格不匹配");
            }
            return item;
        }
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

    private int resolveReturnQuantity(OmsOrderItem item, OmsOrderReturnApplyParam param) {
        Integer qty = param.getReturnQuantity() != null ? param.getReturnQuantity() : param.getProductCount();
        if (qty == null) {
            qty = item.getProductQuantity();
        }
        return qty == null ? 0 : qty;
    }

    private BigDecimal unitRealAmount(OmsOrderItem item) {
        BigDecimal unit = item.getRealAmount();
        if (unit == null) {
            unit = item.getProductPrice() == null ? BigDecimal.ZERO : item.getProductPrice();
        }
        return unit.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 新子单路径的累计额度校验：同明细与同子单分别统计「已成功 + 处理中」（排除已拒绝），
     * 对本次金额与数量做上界判定。
     */
    private void assertNewPathQuota(OmsOrder order, OmsOrderItem orderItem, OmsSubOrder subOrder,
                                    int quantity, BigDecimal amount) {
        // 同子单/同明细的创建串行化：先锁行再统计累计额度，防止并发不同请求号绕过额度。
        subOrderMapper.lockSubOrder(subOrder.getId());
        subOrderMapper.lockOrderItem(orderItem.getId());
        List<OmsOrderReturnApply> all = listByOrder(order.getId());
        BigDecimal usedItemAmount = BigDecimal.ZERO;
        BigDecimal usedSubAmount = BigDecimal.ZERO;
        int usedQty = 0;
        for (OmsOrderReturnApply apply : all) {
            if (Integer.valueOf(APPLY_REJECTED).equals(apply.getStatus())) {
                continue;
            }
            boolean sameItem = orderItem.getId().equals(apply.getOrderItemId())
                    || (apply.getOrderItemId() == null && sameProduct(apply, orderItem));
            boolean sameSub = subOrder.getId().equals(apply.getSubOrderId())
                    || (apply.getSubOrderId() == null && sameItem);
            BigDecimal amt = apply.getReturnAmount() == null ? BigDecimal.ZERO : apply.getReturnAmount();
            if (sameItem) {
                usedItemAmount = usedItemAmount.add(amt);
                usedQty += apply.getReturnQuantity() == null ? 0 : apply.getReturnQuantity();
            }
            if (sameSub) {
                usedSubAmount = usedSubAmount.add(amt);
            }
        }
        BigDecimal unitReal = unitRealAmount(orderItem);
        BigDecimal itemCap = unitReal.multiply(BigDecimal.valueOf(
                orderItem.getProductQuantity() == null ? 0 : orderItem.getProductQuantity()));
        BigDecimal subCap = nvl(subOrder.getTotalAmount())
                .subtract(nvl(subOrder.getPromotionAmount()))
                .subtract(nvl(subOrder.getCouponAmount()))
                .subtract(nvl(subOrder.getIntegrationAmount()));
        if (subCap.signum() < 0) {
            subCap = BigDecimal.ZERO;
        }
        RefundQuotaGuard.assertQuantityWithin(
                orderItem.getProductQuantity() == null ? 0 : orderItem.getProductQuantity(),
                usedQty, quantity);
        RefundQuotaGuard.assertWithin(itemCap, usedItemAmount, subCap, usedSubAmount, amount);
    }

    private List<OmsOrderReturnApply> listByOrder(Long orderId) {
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andOrderIdEqualTo(orderId);
        List<OmsOrderReturnApply> rows = returnApplyMapper.selectByExample(example);
        return rows == null ? new ArrayList<>() : rows;
    }

    private static boolean sameProduct(OmsOrderReturnApply apply, OmsOrderItem item) {
        if (apply.getProductId() == null || !apply.getProductId().equals(item.getProductId())) {
            return false;
        }
        if (item.getProductAttr() != null && !item.getProductAttr().isBlank()) {
            return item.getProductAttr().equals(apply.getProductAttr());
        }
        return true;
    }

    private boolean expired(Date base) {
        long limitMillis = Math.max(0, appealHours) * 3600_000L;
        return System.currentTimeMillis() - base.getTime() > limitMillis;
    }

    private static BigDecimal nvl(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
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
