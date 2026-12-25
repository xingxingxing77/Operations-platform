package com.dev.mall.portal.order.service.impl;

import com.dev.mall.portal.order.service.OmsCartItemService;
import com.dev.mall.portal.order.service.OmsPortalOrderService;
import com.dev.mall.portal.order.service.OrderSplitService;
import com.dev.mall.portal.order.service.OrderSubmitIdempotentGuard;
import com.dev.mall.portal.payment.service.PaymentIdempotentGuard;
import com.dev.mall.portal.marketing.dto.SmsCouponHistoryDetail;
import com.dev.mall.portal.marketing.service.UmsMemberCouponService;
import com.dev.mall.portal.member.service.UmsMemberReceiveAddressService;
import com.dev.mall.portal.member.service.UmsMemberService;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.portal.shared.constant.IntegrationChangeSource;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.common.log.OpsLogMdc;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.portal.ops.component.CancelOrderSender;
import com.dev.mall.portal.ops.component.TradeEventRecorder;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.order.dao.PortalOrderDao;
import com.dev.mall.portal.order.dao.PortalOrderItemDao;
import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.order.dto.*;

import com.dev.mall.portal.shared.util.OrderSnSequence;
import com.dev.mall.portal.shared.util.OrderSourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 前台订单服务：结算预览、下单、支付成功入账、取消与超时关单、订单查询与收货确认。
 *
 * <p>下单在同一个事务内完成库存锁定、订单与明细落库、优惠券核销、积分扣减和购物车清理；
 * 超时取消消息只在事务提交后投递，避免回滚后仍发出指向不存在订单的取消消息。
 *
 * <p>重复提交由幂等键登记后返回首单；重复支付回调由订单状态 0→1 的条件更新拦住，
 * 只有把订单从「待付款」改为「已支付」成功的那次才继续扣库存。
 */
@Service
public class OmsPortalOrderServiceImpl implements OmsPortalOrderService {
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private OmsCartItemService cartItemService;
    @Autowired
    private UmsMemberReceiveAddressService memberReceiveAddressService;
    @Autowired
    private UmsMemberCouponService memberCouponService;
    @Autowired
    private UmsIntegrationConsumeSettingMapper integrationConsumeSettingMapper;
    @Autowired
    private SmsCouponHistoryDao couponHistoryDao;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private PortalOrderItemDao orderItemDao;
    @Autowired
    private SmsCouponHistoryMapper couponHistoryMapper;
    /** 退券按订单归还，与退款复用同一条 SQL（{@code PortalCouponDao#returnUsedCouponByOrder}）。 */
    @Autowired
    private PortalCouponDao portalCouponDao;
    @Autowired
    private OrderSnSequence orderSnSequence;
    @Autowired
    private PortalOrderDao portalOrderDao;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private static final Logger LOGGER = LoggerFactory.getLogger(OmsPortalOrderServiceImpl.class);
    @Autowired
    private PaymentIdempotentGuard paymentIdempotentGuard;
    /**
     * 支付事件记录（兼作事务性发件箱 Outbox）的唯一写入口。
     *
     * <p>开关 mall.trade-event.enabled 默认关闭，关闭时 recordPaid 在首行直接返回，不影响主流程；
     * 开启后事件与支付入账在同一事务内提交。
     */
    @Autowired
    private com.dev.mall.portal.ops.component.TradeEventRecorder tradeEventRecorder;
    @Autowired
    private OrderSubmitIdempotentGuard submitIdempotentGuard;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private UmsMerchantMapper umsMerchantMapper;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    @Autowired
    private OrderSplitService orderSplitService;
    /** 拆单功能开关（B-MT4 回退用）：false 只建父单不建子单；默认 true。 */
    @Value("${mall.merchant.enabled:true}")
    private boolean merchantSplitEnabled;
    @Autowired
    private OmsOrderSettingMapper orderSettingMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private CancelOrderSender cancelOrderSender;
    /**
     * 业务阶段事实（L1b）。开关 mall.trade-fact.enabled 默认关闭；
     * 开启后事实与业务写同事务（写失败 ⇒ 业务回滚），关闭时首行短路。
     */
    @Autowired
    private com.dev.mall.portal.ops.component.TradeFactRecorder tradeFactRecorder;

    /**
     * 生成结算确认页数据：购物车商品与活动信息、可用优惠券、收货地址、会员积分与金额预览。
     * 金额预览只算商品总额与活动优惠，券和积分的抵扣在试算接口中计算。
     */
    @Override
    public ConfirmOrderResult generateConfirmOrder(List<Long> cartIds) {
        ConfirmOrderResult result = new ConfirmOrderResult();
        //获取购物车信息
        UmsMember currentMember = memberService.getCurrentMember();
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(),cartIds);
        assertMerchantUnchanged(cartPromotionItemList);
        result.setCartPromotionItemList(cartPromotionItemList);
        // 结算确认页按商家分组（B-MT3）：组小计与 /cart/grouped 同口径（券前 = 商品额 − 活动优惠）
        result.setMerchantGroups(buildSettlementGroups(cartPromotionItemList, null, null));
        //获取用户收货地址列表
        List<UmsMemberReceiveAddress> memberReceiveAddressList = memberReceiveAddressService.list();
        result.setMemberReceiveAddressList(memberReceiveAddressList);
        //获取用户可用优惠券列表
        List<SmsCouponHistoryDetail> couponHistoryDetailList = memberCouponService.listCart(cartPromotionItemList, 1);
        result.setCouponHistoryDetailList(couponHistoryDetailList);
        //获取用户积分
        result.setMemberIntegration(currentMember.getIntegration());
        //获取积分使用规则
        UmsIntegrationConsumeSetting integrationConsumeSetting = integrationConsumeSettingMapper.selectByPrimaryKey(1L);
        result.setIntegrationConsumeSetting(integrationConsumeSetting);
        //计算总金额、活动优惠、应付金额
        ConfirmOrderResult.CalcAmount calcAmount = calcCartAmount(cartPromotionItemList);
        result.setCalcAmount(calcAmount);
        return result;
    }

    /**
     * 提交订单：校验地址与可售状态、锁定库存、写入订单与明细、核销优惠券、扣减积分并清理购物车。
     *
     * <p>整体在一个事务内完成；带幂等键时，重复请求会返回首单 id。
     * 超时取消消息注册在事务提交后发送，回滚时不会产生指向不存在订单的消息。
     */
    @Override
    @Transactional
    public Map<String, Object> generateOrder(OrderParam orderParam, String idempotencyKey) {
        //校验收货地址
        if(orderParam.getMemberReceiveAddressId()==null){
            Asserts.fail("请选择收货地址！");
        }
        //获取购物车及优惠信息
        UmsMember currentMember = memberService.getCurrentMember();
        // 下单幂等校验：必须排在任何写操作之前（锁库存、核销券、扣积分都在后面）。
        // 重复请求直接返回首单 id；请求未带幂等键时不启用幂等，行为与未接入幂等时一致。
        OrderSubmitIdempotentGuard.Claim claim = submitIdempotentGuard.tryClaim(idempotencyKey, currentMember.getId());
        if (claim != null) {
            if (claim.inFlight()) {
                Asserts.fail("订单正在处理中，请勿重复提交");
            }
            if (claim.duplicate()) {
                Map<String, Object> duplicated = new HashMap<>();
                duplicated.put("orderId", claim.existingOrderId());
                duplicated.put("duplicated", Boolean.TRUE);
                return duplicated;
            }
        }
        try {
        String submitRequestNo = (idempotencyKey == null || idempotencyKey.isBlank())
                ? null : idempotencyKey.trim();
        if (submitRequestNo != null) {
            // Redis 幂等闸门只保 120 秒且可能丢失；同请求号已有订单直接回首单 id，不重复建单也不碰库存
            Long existingId = portalOrderDao.selectOrderIdBySubmitRequestNo(currentMember.getId(), submitRequestNo);
            if (existingId != null) {
                submitIdempotentGuard.rememberOrderId(submitRequestNo, currentMember.getId(), existingId);
                Map<String, Object> duplicated = new HashMap<>();
                duplicated.put("orderId", existingId);
                duplicated.put("duplicated", Boolean.TRUE);
                return duplicated;
            }
        }
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(), orderParam.getCartIds());
        // 金额与各项分摊统一走共用方法，结算试算调用的也是它，保证两处算法一致
        ComputedOrder computed = calcAmountOf(cartPromotionItemList, orderParam, currentMember);
        List<OmsOrderItem> orderItemList = computed.orderItemList();
        OmsOrder order = computed.order();
        //进行库存锁定
        lockStock(cartPromotionItemList);
        //转化为订单信息并插入数据库
        order.setMemberId(currentMember.getId());
        order.setCreateTime(new Date());
        order.setMemberUsername(currentMember.getUsername());
        // 买家留言存入 oms_order.note：去空白后超过 500 字拒绝，空串按无留言处理
        String note = orderParam.getNote();
        if (note != null) {
            String trimmed = note.trim();
            if (trimmed.length() > 500) {
                Asserts.fail("给商家留言不能超过 500 字");
            }
            order.setNote(trimmed.isEmpty() ? null : trimmed);
        }
        //支付方式：0->未支付；1->支付宝；2->微信
        order.setPayType(orderParam.getPayType());
        //订单来源：0->PC订单；1->app订单。取值由 OrderSourceType.normalize 统一归一：null 保留历史值 1，非法值直接拒绝。
        //以前这里写死 1，导致 PC 单与 H5 单在库里无法区分，后台按来源筛选也筛不出 PC 单。
        order.setSourceType(OrderSourceType.normalize(orderParam.getSourceType()));
        //订单状态：0->待付款；1->待发货；2->已发货；3->已完成；4->已关闭；5->无效订单
        order.setStatus(0);
        //订单类型：0->正常订单；1->秒杀订单
        order.setOrderType(0);
        //收货人信息：姓名、电话、邮编、地址
        UmsMemberReceiveAddress address = memberReceiveAddressService.getItem(orderParam.getMemberReceiveAddressId());
        if (address == null) {
            // getItem 只按当前会员过滤，传入不存在或不属于本人的地址 id 会返回 null；
            // 这里转成可读的业务失败，避免下一行取字段时抛空指针变成 500。
            Asserts.fail("收货地址不存在，请重新选择");
        }
        order.setReceiverName(address.getName());
        order.setReceiverPhone(address.getPhoneNumber());
        order.setReceiverPostCode(address.getPostCode());
        order.setReceiverProvince(address.getProvince());
        order.setReceiverCity(address.getCity());
        order.setReceiverRegion(address.getRegion());
        order.setReceiverDetailAddress(address.getDetailAddress());
        //0->未确认；1->已确认
        order.setConfirmStatus(0);
        order.setDeleteStatus(0);
        //计算赠送积分
        order.setIntegration(calcGifIntegration(orderItemList));
        //计算赠送成长值
        order.setGrowth(calcGiftGrowth(orderItemList));
        //生成订单号
        order.setOrderSn(generateOrderSn(order));
        //设置自动收货天数
        List<OmsOrderSetting> orderSettings = orderSettingMapper.selectByExample(new OmsOrderSettingExample());
        if(CollUtil.isNotEmpty(orderSettings)){
            order.setAutoConfirmDay(orderSettings.get(0).getConfirmOvertime());
        }
        // TODO: 2018/9/3 bill_*,delivery_*
        // use_integration 必须在 insert 之前写到订单对象上：只在 insert 之后赋值只会改内存，
        // oms_order.use_integration 仍为 NULL，取消和超时退分时读到 null，会员用掉的积分就永远退不回来
        // （扣积分那一步是真实写库的）。
        if (orderParam.getUseIntegration() != null) {
            order.setUseIntegration(orderParam.getUseIntegration());
        }
        // 下单请求号落列：只覆盖带 X-Mall-Order-Idem 的客户端（已过 KEY_SHAPE 校验），H5 不带为 NULL
        order.setSubmitRequestNo(submitRequestNo);
        //插入order表和order_item表（撞 order_sn 唯一键时按库里最大序号补计数并重试一次）
        try {
            orderSnSequence.insertReseedingOnDuplicate(order, orderMapper,
                    () -> order.setOrderSn(generateOrderSn(order)));
        } catch (DuplicateKeyException e) {
            if (submitRequestNo != null && isSubmitRequestNoDuplicate(e)) {
                // 并发下同请求号都越过了 Redis 闸门：抛业务失败让事务回滚（已锁的库存一并回滚），
                // 重试或后续请求会命中上面的回头查回首单 id。
                Asserts.fail("订单重复提交，请勿重复提交");
            }
            throw e;
        }
        // B-MT4：父单落库后按商家落子单并回填明细 sub_order_id（与父单/明细/库存同一事务，失败整笔回滚）
        List<OmsSubOrder> subOrderList = Collections.emptyList();
        if (computed.splitPlan() != null) {
            subOrderList = orderSplitService.createSubOrders(
                    order, computed.splitPlan(), orderItemList, cartPromotionItemList, new Date());
        }
        // 幂等键与首单 id 绑定：之后同键请求据此返回首单，而不是再生成一单
        submitIdempotentGuard.rememberOrderId(idempotencyKey, currentMember.getId(), order.getId());
        for (OmsOrderItem orderItem : orderItemList) {
            orderItem.setOrderId(order.getId());
            orderItem.setOrderSn(order.getOrderSn());
        }
        orderItemDao.insertList(orderItemList);
        // L1e：订单落库拿到 id 后绑 order_id —— 券/积分/事实记录/超时取消注册的当条日志可按订单检索集中日志；
        // 落库前的校验与试算日志不绑（那时订单身份还不存在，不预造）
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(java.util.Map.of(
                "order_id", String.valueOf(order.getId()),
                "event_name", "order.submit"))) {
            //如使用优惠券，更新券的使用状态并挂到本单上，会员侧才能查到「用在哪单」
            if (orderParam.getCouponId() != null) {
                bindCouponToOrder(orderParam.getCouponId(), currentMember.getId(), order.getId(), order.getOrderSn());
            }
            //如使用积分需要扣除积分（use_integration 已在 insert 前写入订单，这里只扣会员积分）
            if (orderParam.getUseIntegration() != null) {
                if(currentMember.getIntegration()==null){
                    currentMember.setIntegration(0);
                }
                memberService.updateIntegration(currentMember.getId(), currentMember.getIntegration() - orderParam.getUseIntegration());
            }
            //删除购物车中的下单商品
            deleteCartItemList(cartPromotionItemList, currentMember);
            // L1b：订单、库存预占、优惠券锁定三条事实与上面的业务写同事务。
            recordSubmitFacts(order, orderItemList, orderParam, idempotencyKey);
            //超时取消消息必须在事务提交后投递：本方法在事务内，若在提交前发送，回滚后会留下一条指向不存在订单的取消消息
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendDelayMessageCancelOrder(order.getId());
                }
            });
            Map<String, Object> result = new HashMap<>();
            result.put("order", order);
            result.put("orderItemList", orderItemList);
            result.put("subOrderList", subOrderList);
            return result;
        }
        } catch (RuntimeException e) {
            // 校验拒绝或事务内异常：释放本请求的 pending 占位，同键重试不被幂等闸门误拦
            if (claim != null && claim.acquired()) {
                submitIdempotentGuard.releaseClaim(idempotencyKey, currentMember.getId());
            }
            throw e;
        }
    }
    private static BigDecimal scale2(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_EVEN);
    }

    /**
     * 下单与结算试算接口共用的金额计算：购物车 → 订单明细 → 优惠券分摊 → 积分分摊 → 实付金额。
     *
     * <p>两处必须共用同一段算术，否则试算展示的应付金额会与下单后写入 oms_order.pay_amount 的金额不一致。
     * 共用之后两者逐分相等；库存与可售校验也在这里统一执行，不会出现「试算通过、下单报库存不足」。
     *
     * <p>只读取优惠券详情与积分规则，不写库；可售校验委托 {@link #assertAllSellable}。
     */
    private ComputedOrder calcAmountOf(List<CartPromotionItem> cartPromotionItemList,
                                       OrderParam orderParam,
                                       UmsMember currentMember) {
        // 结算重校验（B-MT3）：读取商品当前归属与购物车快照比对，不一致整单拒绝，不生成旧商家订单
        assertMerchantUnchanged(cartPromotionItemList);
        assertAllSellable(cartPromotionItemList);
        List<OmsOrderItem> orderItemList = new ArrayList<>();
        for (CartPromotionItem cartPromotionItem : cartPromotionItemList) {
            //生成下单商品信息
            OmsOrderItem orderItem = new OmsOrderItem();
            orderItem.setProductId(cartPromotionItem.getProductId());
            orderItem.setProductName(cartPromotionItem.getProductName());
            orderItem.setProductPic(cartPromotionItem.getProductPic());
            orderItem.setProductAttr(cartPromotionItem.getProductAttr());
            orderItem.setProductBrand(cartPromotionItem.getProductBrand());
            orderItem.setProductSn(cartPromotionItem.getProductSn());
            // 拆单新路径金额统一按分位对齐（规格 §3），保证 decimal(10,2) 落库后父子六项仍逐分守恒
            orderItem.setProductPrice(merchantSplitEnabled
                    ? scale2(cartPromotionItem.getPrice()) : cartPromotionItem.getPrice());
            orderItem.setProductQuantity(cartPromotionItem.getQuantity());
            orderItem.setProductSkuId(cartPromotionItem.getProductSkuId());
            orderItem.setProductSkuCode(cartPromotionItem.getProductSkuCode());
            orderItem.setProductCategoryId(cartPromotionItem.getProductCategoryId());
            orderItem.setPromotionAmount(merchantSplitEnabled
                    ? scale2(cartPromotionItem.getReduceAmount()) : cartPromotionItem.getReduceAmount());
            orderItem.setPromotionName(cartPromotionItem.getPromotionMessage());
            orderItem.setGiftIntegration(cartPromotionItem.getIntegration());
            orderItem.setGiftGrowth(cartPromotionItem.getGrowth());
            orderItemList.add(orderItem);
        }
        //判断购物车中商品是否都有库存
        if (!hasStock(cartPromotionItemList)) {
            Asserts.fail("库存不足，无法下单");
        }
        // 先算积分单件抵扣额（只依赖商品总额与是否用券；券分摊的券前权重按规格 §2.3 要扣掉积分）
        if (orderParam.getUseIntegration() == null || orderParam.getUseIntegration().equals(0)) {
            for (OmsOrderItem orderItem : orderItemList) {
                orderItem.setIntegrationAmount(new BigDecimal(0));
            }
        } else {
            BigDecimal totalAmount = calcTotalAmount(orderItemList);
            BigDecimal integrationAmount = getUseIntegrationAmount(orderParam.getUseIntegration(), totalAmount, currentMember, orderParam.getCouponId() != null);
            if (integrationAmount.compareTo(new BigDecimal(0)) == 0) {
                Asserts.fail("积分不可用");
            } else {
                for (OmsOrderItem orderItem : orderItemList) {
                    BigDecimal perAmount = orderItem.getProductPrice().divide(totalAmount, 3, RoundingMode.HALF_EVEN).multiply(integrationAmount);
                    if (merchantSplitEnabled) {
                        perAmount = perAmount.setScale(2, RoundingMode.HALF_EVEN);
                    }
                    orderItem.setIntegrationAmount(perAmount);
                }
            }
        }
        // 券适用范围与授权总额（父单券额 = 可用商品总价算出的总优惠）
        SmsCouponHistoryDetail couponHistoryDetail = null;
        List<Integer> eligibleIndices = new ArrayList<>();
        BigDecimal couponTarget = BigDecimal.ZERO;
        if (orderParam.getCouponId() != null) {
            couponHistoryDetail = getUseCoupon(cartPromotionItemList, orderParam.getCouponId());
            if (couponHistoryDetail == null) {
                Asserts.fail("该优惠券不可用");
            }
            eligibleIndices = resolveCouponEligibleIndices(orderItemList, couponHistoryDetail);
            List<OmsOrderItem> eligibleItems = new ArrayList<>();
            for (Integer idx : eligibleIndices) {
                eligibleItems.add(orderItemList.get(idx));
            }
            couponTarget = couponBenefit(calcTotalAmount(eligibleItems), couponHistoryDetail.getCoupon());
        }
        OrderSplitService.SplitPlan splitPlan = null;
        if (merchantSplitEnabled) {
            splitPlan = OrderSplitService.planSplit(cartPromotionItemList, orderItemList,
                    eligibleIndices, couponTarget, BigDecimal.ZERO);
            for (int i = 0; i < orderItemList.size(); i++) {
                BigDecimal unitCoupon = splitPlan.itemUnitCoupons().get(i);
                orderItemList.get(i).setCouponAmount(unitCoupon == null ? BigDecimal.ZERO : unitCoupon);
            }
        } else if (couponHistoryDetail == null) {
            for (OmsOrderItem orderItem : orderItemList) {
                orderItem.setCouponAmount(new BigDecimal(0));
            }
        } else {
            handleCouponAmount(orderItemList, couponHistoryDetail);
        }
        //计算order_item的实付金额
        handleRealAmount(orderItemList);
        //根据商品合计、运费、活动优惠、优惠券、积分计算应付金额
        OmsOrder order = new OmsOrder();
        order.setDiscountAmount(new BigDecimal(0));
        order.setTotalAmount(calcTotalAmount(orderItemList));
        order.setFreightAmount(new BigDecimal(0));
        order.setPromotionAmount(calcPromotionAmount(orderItemList));
        order.setPromotionInfo(getOrderPromotionInfo(orderItemList));
        if (orderParam.getCouponId() == null) {
            order.setCouponAmount(new BigDecimal(0));
        } else {
            order.setCouponId(orderParam.getCouponId());
            order.setCouponAmount(splitPlan != null ? couponTarget : calcCouponAmount(orderItemList));
        }
        if (orderParam.getUseIntegration() == null) {
            order.setIntegration(0);
            order.setIntegrationAmount(new BigDecimal(0));
        } else {
            order.setIntegration(orderParam.getUseIntegration());
            order.setIntegrationAmount(calcIntegrationAmount(orderItemList));
        }
        order.setPayAmount(calcPayAmount(order));
        if (splitPlan != null) {
            OrderSplitService.assertConservation(splitPlan.subOrders(),
                    order.getTotalAmount(), order.getFreightAmount(), order.getPromotionAmount(),
                    order.getCouponAmount(), order.getIntegrationAmount());
        }
        return new ComputedOrder(orderItemList, order,
                buildSettlementGroups(cartPromotionItemList, orderItemList, splitPlan), splitPlan);
    }

    /**
     * 算出可参与本次券分摊的明细下标（useType：0 全场 / 1 指定分类 / 2 指定商品）。
     */
    private List<Integer> resolveCouponEligibleIndices(List<OmsOrderItem> orderItemList,
                                                       SmsCouponHistoryDetail couponHistoryDetail) {
        List<Integer> result = new ArrayList<>();
        SmsCoupon coupon = couponHistoryDetail.getCoupon();
        Integer useType = coupon == null ? null : coupon.getUseType();
        if (useType == null || useType == 0) {
            for (int i = 0; i < orderItemList.size(); i++) {
                result.add(i);
            }
            return result;
        }
        if (useType == 1) {
            List<Long> categoryIds = new ArrayList<>();
            if (couponHistoryDetail.getCategoryRelationList() != null) {
                for (SmsCouponProductCategoryRelation relation : couponHistoryDetail.getCategoryRelationList()) {
                    categoryIds.add(relation.getProductCategoryId());
                }
            }
            for (int i = 0; i < orderItemList.size(); i++) {
                if (categoryIds.contains(orderItemList.get(i).getProductCategoryId())) {
                    result.add(i);
                }
            }
            return result;
        }
        if (useType == 2) {
            List<Long> productIds = new ArrayList<>();
            if (couponHistoryDetail.getProductRelationList() != null) {
                for (SmsCouponProductRelation relation : couponHistoryDetail.getProductRelationList()) {
                    productIds.add(relation.getProductId());
                }
            }
            for (int i = 0; i < orderItemList.size(); i++) {
                if (productIds.contains(orderItemList.get(i).getProductId())) {
                    result.add(i);
                }
            }
            return result;
        }
        return result;
    }

    /**
     * 结算试算：按购物车、优惠券与积分计算应付金额，不写库。
     */
    @Override
    public com.dev.mall.portal.order.dto.OrderAmountVo calcAmount(OrderParam orderParam) {
        // 结算试算入口：购物车 id 取自请求体 cartIds（与下单一致），会员身份只从登录态取
        UmsMember currentMember = memberService.getCurrentMember();
        if (orderParam == null || orderParam.getCartIds() == null || orderParam.getCartIds().isEmpty()) {
            Asserts.fail("请选择要结算的商品");
        }
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(), orderParam.getCartIds());
        ComputedOrder computed = calcAmountOf(cartPromotionItemList, orderParam, currentMember);
        OmsOrder order = computed.order();
        com.dev.mall.portal.order.dto.OrderAmountVo vo = new com.dev.mall.portal.order.dto.OrderAmountVo();
        vo.setTotalAmount(order.getTotalAmount());
        vo.setFreightAmount(order.getFreightAmount());
        vo.setPromotionAmount(order.getPromotionAmount());
        vo.setCouponAmount(order.getCouponAmount());
        vo.setIntegrationAmount(order.getIntegrationAmount());
        vo.setIntegration(order.getIntegration());
        vo.setPayAmount(order.getPayAmount());
        vo.setMerchantGroups(computed.merchantGroups());
        return vo;
    }

    /**
     * 购物车中存在不可购买的商品时整单拒绝，并列出具体商品与原因。
     *
     * <p>可售状态直接取 listPromotion 写入的 availability，不在这里重新判断，避免同一规则出现两份实现。
     *
     * <p>选择整单拒绝而不是跳过该行：静默丢行会让购物车数量与结算数量对不上，而下单是写操作，
     * 少一行就少发一件货却照收其余商品的钱。
     *
     * <p>availability 可能为 null（正常经 listPromotion 后都有值）；判断不出来时不拦截，
     * 只有明确不是 AVAILABLE 才拦。
     */
    private void assertAllSellable(List<CartPromotionItem> cartPromotionItemList) {
        List<String> blocked = new ArrayList<>();
        for (CartPromotionItem item : cartPromotionItemList) {
            CartItemAvailability availability = item.getAvailability();
            if (availability != null && availability != CartItemAvailability.AVAILABLE) {
                blocked.add(item.getProductName() + "（" + availability.getReason() + "）");
            }
        }
        if (!blocked.isEmpty()) {
            Asserts.fail("有 " + blocked.size() + " 件商品暂时不能下单：" + String.join("、", blocked) + "。请先在购物车里删除或换规格");
        }
    }


    /**
     * 校验订单存在、未删除且属于当前会员；任一条件不满足抛业务异常。
     */
    @Override
    public void checkOrderOwner(Long orderId) {
        OmsOrder order = orderMapper.selectByPrimaryKey(orderId);
        if (order == null || Integer.valueOf(1).equals(order.getDeleteStatus())) {
            Asserts.fail("订单不存在");
        }
        UmsMember currentMember = memberService.getCurrentMember();
        if (currentMember == null || !currentMember.getId().equals(order.getMemberId())) {
            Asserts.fail("订单不属于当前会员");
        }
    }

    @Override
    @Transactional
    public Integer paySuccess(Long orderId, Integer payType) {
        // 两参重载只补一个「未知」来源后转发，业务语义不变
        return paySuccess(orderId, payType, com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_UNKNOWN);
    }

    /**
     * 支付成功后的入账处理：把订单标记为已支付，扣减库存，累加会员积分与成长值，并记录支付事件。
     *
     * @return 本单商品行数；订单不处于待付款状态或已不存在时返回 0（重复回调也走这条路径）
     */
    @Override
    @Transactional
    public Integer paySuccess(Long orderId, Integer payType, String source) {
        // L1e：支付入账期间绑 order_id —— 幂等/扣库存/事实记录的当条日志可按订单检索集中日志
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(java.util.Map.of(
                "order_id", String.valueOf(orderId),
                "event_name", "order.pay.success"))) {
            // 幂等保护：只有把订单从「待付款」改成「已支付」的那次调用才继续扣库存；
            // 重复回调拿到 0 行，直接返回，避免二次扣减库存
            if (!paymentIdempotentGuard.markPaidById(orderId, payType)) {
                return 0;
            }
            OmsOrderDetail orderDetail = portalOrderDao.getDetail(orderId);
            if (orderDetail == null) {
                return 0;
            }
            // 支付成功是积分与成长值的入账时点：把本单应赠的积分和成长值写回会员。
            // 幂等由上方的状态更新保证，重复回调在 markPaidById 就返回 0，不会走到这里；
            // 未支付就取消或超时的订单不会经过这一段，因此没有需要回收的账。
            memberService.addIntegrationAndGrowth(orderDetail.getMemberId(),
                    orderDetail.getIntegration(), orderDetail.getGrowth(),
                    IntegrationChangeSource.SHOPPING,
                    "订单 " + orderDetail.getOrderSn() + " 支付入账");
            //扣减真实库存，同时释放下单时锁定的数量（同一条 SQL 同时减 stock 与 lock_stock）
            deductSkuStockForPayment(orderDetail.getOrderItemList(), orderId);
            // B-MT4：支付成功一次把全部新子单 0→1（legacy 订单无子单时为空操作）
            orderSplitService.paySubOrders(orderId);
            // 事务性发件箱（Outbox）：支付事件与上面三处副作用在同一事务内提交。
            // 刻意放在最后且不捕获异常——事件写不进去就整笔回滚，由回调方重发收敛；
            // 开关关闭时这行是空操作（TradeEventRecorder 首行短路）。
            tradeEventRecorder.recordPaid(orderId, orderDetail.getOrderSn(), source, payType,
                    orderDetail.getOrderItemList().size());
            // L1b：支付入账事实（仅这次 0→1 的调用会走到这里）
            recordPaymentPosted(orderDetail, payType, source);
            return orderDetail.getOrderItemList().size();
        }
    }

    @Override
    @Transactional
    public Integer cancelTimeOutOrder() {
        // 不设上限：供定时任务和开发运维入口使用
        return cancelTimeOutOrder(null);
    }

    /**
     * 关闭已超时的待付款订单，返回成功关闭的订单数；batchLimit 非空时本轮最多处理这么多单。
     */
    @Override
    @Transactional
    public Integer cancelTimeOutOrder(Integer batchLimit) {
        Integer count=0;
        OmsOrderSetting orderSetting = orderSettingMapper.selectByPrimaryKey(1L);
        //查询超时、未支付的订单及订单详情
        // batchLimit 非空表示本轮最多扫描这么多单（由内部运维接口传入），为空则全量扫描
        List<OmsOrderDetail> timeOutOrders = portalOrderDao.getTimeOutOrders(orderSetting.getNormalOrderOvertime(), batchLimit);
        if (CollectionUtils.isEmpty(timeOutOrders)) {
            return count;
        }
        //逐单条件取消：只有仍处于「待付款」的订单才允许被关闭。
        //批量无条件置 4 会覆盖并发支付的结果——已付款的订单被取消，库存、券、积分还会被再释放一次。
        //每单使用独立事务：一单账实不符只回滚它自己，下一轮扫描还会再处理；
        //整批共用一个事务时，一条脏数据会把同批其他正常订单一起回滚。
        TransactionTemplate perOrderTx = new TransactionTemplate(transactionManager);
        perOrderTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        int cancelled = 0;
        for (OmsOrderDetail timeOutOrder : timeOutOrders) {
            try {
                if (Boolean.TRUE.equals(perOrderTx.execute(status -> cancelOneTimeOutOrder(timeOutOrder)))) {
                    cancelled++;
                }
            } catch (RuntimeException e) {
                // 这一单已随独立事务回滚，留在待付款等下一轮扫描；不能让它中断同批其余订单
                LOGGER.error("超时取消单条失败已回滚 orderId:" + timeOutOrder.getId() + " 原因:" + e.getMessage(), e);
            }
        }
        return cancelled;
    }

    /**
     * 取消单个超时订单，在 cancelTimeOutOrder 的外层事务之外以独立事务执行。
     *
     * @return false 表示未做任何处理（状态条件更新影响 0 行，说明已被并发支付或已被取消）
     */
    private boolean cancelOneTimeOutOrder(OmsOrderDetail timeOutOrder) {
        if (portalOrderDao.updateOrderStatus(Collections.singletonList(timeOutOrder.getId()), 4, 0) == 0) {
            recordCancelFacts(timeOutOrder, null,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_ORDER_TIMEOUT, false);
            return false;
        }
        // B-MT4：整父单超时取消同时关闭全部未支付新子单（legacy 订单为空操作）
        orderSplitService.closeUnpaidSubOrders(timeOutOrder.getId());
        //解除库存锁定：账实不符时抛异常，只回滚这一单（下一轮扫描还会再挑到它），不影响同批其他订单
        releaseSkuStockLockOrRollBack(timeOutOrder.getOrderItemList(), timeOutOrder.getId());
        //修改优惠券使用状态：按订单 id 归还；按（会员, 券模板）取第一张会误退同模板下其他订单的券
        returnCouponByOrder(timeOutOrder.getId(), timeOutOrder.getCouponId());
        //返还使用积分
        if (timeOutOrder.getUseIntegration() != null) {
            UmsMember member = memberService.getById(timeOutOrder.getMemberId());
            //会员已不存在时无法退分，跳过而不是让整批超时取消挂在一条脏数据上
            if (member != null && member.getIntegration() != null) {
                memberService.updateIntegration(timeOutOrder.getMemberId(), member.getIntegration() + timeOutOrder.getUseIntegration());
            }
        }
        recordCancelFacts(timeOutOrder, null,
                com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_ORDER_TIMEOUT, true);
        return true;
    }

    @Override
    @Transactional
    public void cancelOrder(Long orderId) {
        checkOrderOwner(orderId);
        cancelOrder(orderId, memberService.getCurrentMember().getId());
    }

    /**
     * 取消待付款订单并释放库存、优惠券与积分；memberId 非空时只允许取消该会员的订单，
     * 为 null 表示系统（MQ 超时消息）发起。订单已不是待付款时直接返回。
     */
    @Override
    @Transactional
    public void cancelOrder(Long orderId, Long memberId) {
        // L1e：取消期间绑 order_id —— 状态更新/库存券积分释放/事实记录的当条日志可按订单检索集中日志
        try (OpsLogMdc.Scope ignored = OpsLogMdc.bind(java.util.Map.of(
                "order_id", String.valueOf(orderId),
                "event_name", "order.cancel"))) {
            doCancelOrder(orderId, memberId);
        }
    }

    private void doCancelOrder(Long orderId, Long memberId) {
        //查询未付款的取消订单；memberId 非空时按归属过滤，为 null 表示系统（MQ 超时取消）发起
        OmsOrderExample example = new OmsOrderExample();
        OmsOrderExample.Criteria criteria = example.createCriteria()
                .andIdEqualTo(orderId).andStatusEqualTo(0).andDeleteStatusEqualTo(0);
        if (memberId != null) {
            criteria.andMemberIdEqualTo(memberId);
        }
        List<OmsOrder> cancelOrderList = orderMapper.selectByExample(example);
        if (CollectionUtils.isEmpty(cancelOrderList)) {
            // 订单已不在待付款：不伪造取消事实，也不猜它是不是被支付了
            return;
        }
        OmsOrder cancelOrder = cancelOrderList.get(0);
        String cancelSource = memberId == null
                ? com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_CANCEL_MQ
                : com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_MEMBER_CANCEL;
        if (cancelOrder != null) {
            //修改订单状态为取消：把 status 0→4 做成条件更新，用它本身决定是否继续释放库存、券和积分。
            //并发取消或取消与支付回调同时到达时只有一次能更新到 1 行，其余必须跳过下面的库存、券、积分释放，
            //这样就不需要额外的释放记录表
            OmsOrder cancelRecord = new OmsOrder();
            cancelRecord.setStatus(4);
            if (orderMapper.updateByExampleSelective(cancelRecord, example) == 0) {
                // L1b：这次取消没抢到状态更新（并发支付/重复取消）——留一条 rejected 事实
                recordCancelFacts(cancelOrder, memberId, cancelSource, false);
                return;
            }
            // B-MT4：整父单取消同时关闭全部未支付新子单（legacy 订单为空操作）
            orderSplitService.closeUnpaidSubOrders(orderId);
            OmsOrderItemExample orderItemExample = new OmsOrderItemExample();
            orderItemExample.createCriteria().andOrderIdEqualTo(orderId);
            List<OmsOrderItem> orderItemList = orderItemMapper.selectByExample(orderItemExample);
            //解除订单商品库存锁定。memberId 非空表示会员在界面上点取消（可重试），账实不符要整单回滚；
            //为 null 表示系统发起（MQ 消费端 CancelOrderReceiver），只记录错误不回滚，原因见 releaseSkuStockLockOrLogOnly
            if (!CollectionUtils.isEmpty(orderItemList)) {
                if (memberId == null) {
                    releaseSkuStockLockOrLogOnly(orderItemList, orderId);
                } else {
                    releaseSkuStockLockOrRollBack(orderItemList, orderId);
                }
            }
            //修改优惠券使用状态：按订单 id 归还，order_id/order_sn 的清空也由同一条 SQL 完成（见 returnCouponByOrder）
            returnCouponByOrder(orderId, cancelOrder.getCouponId());
            //返还使用积分
            if (cancelOrder.getUseIntegration() != null) {
                UmsMember member = memberService.getById(cancelOrder.getMemberId());
                //会员已不存在时无法退分；这里抛空指针会让消费线程重试后把消息送进死信，等于订单没有被取消
                if (member != null && member.getIntegration() != null) {
                    memberService.updateIntegration(cancelOrder.getMemberId(), member.getIntegration() + cancelOrder.getUseIntegration());
                }
            }
            recordCancelFacts(cancelOrder, memberId, cancelSource, true);
        }
    }

    /**
     * 下单阶段的三条事实：订单提交、库存预占、优惠券锁定。
     *
     * <p>三条分开记而不是合成一条：时间线要能解释"订单建了但券没锁上"这类分叉；
     * 没有用券时 `coupon_hold` 记 not_applicable（⛔ 留空 —— 留空等于"不知道"，与"确实没用券"不能混）。
     */
    private void recordSubmitFacts(OmsOrder order, List<OmsOrderItem> orderItemList,
                                   OrderParam orderParam, String idempotencyKey) {
        if (!tradeFactRecorder.isEnabled()) {
            return;
        }
        String correlation = idempotencyKey == null || idempotencyKey.isBlank()
                ? order.getOrderSn() : idempotencyKey;
        Date occurredAt = order.getCreateTime() == null ? new Date() : order.getCreateTime();
        List<Map<String, Object>> items = new ArrayList<>();
        for (OmsOrderItem item : orderItemList) {
            items.add(com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                    "sku_id", item.getProductSkuId(),
                    "quantity", item.getProductQuantity()));
        }
        tradeFactRecorder.recordOrderStage("submit", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                order.getId(), order.getOrderSn(), correlation,
                com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_ORDER_SUBMIT,
                com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                        "total_amount", order.getTotalAmount(),
                        "pay_amount", order.getPayAmount(),
                        "pay_type", order.getPayType(),
                        "item_count", orderItemList.size(),
                        "coupon_id", order.getCouponId(),
                        "use_integration", order.getUseIntegration(),
                        "source_type", order.getSourceType()));
        tradeFactRecorder.recordOrderStage("stock_reserve", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                order.getId(), order.getOrderSn(), correlation,
                com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_ORDER_SUBMIT,
                com.dev.mall.portal.ops.component.TradeFactRecorder.payload("items", items));
        tradeFactRecorder.recordOrderStage("coupon_hold", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                order.getId(), order.getOrderSn(), correlation,
                orderParam.getCouponId() == null
                        ? com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_NOT_APPLICABLE
                        : com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                occurredAt, com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_ORDER_SUBMIT,
                orderParam.getCouponId() == null
                        ? com.dev.mall.portal.ops.component.TradeFactRecorder.payload("reason", "no-coupon")
                        : com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                                "coupon_id", orderParam.getCouponId()));
    }

    /**
     * 支付入账事实：`payment_posted` 只在那次真正把订单 0→1 的调用里写
     * （重复回调在 {@link #paySuccess(Long, Integer, String)} 的幂等守卫就返回了，走不到这里）。
     */
    private void recordPaymentPosted(OmsOrderDetail orderDetail, Integer payType, String source) {
        if (!tradeFactRecorder.isEnabled()) {
            return;
        }
        tradeFactRecorder.recordOrderStage("payment_posted",
                com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                orderDetail.getId(), orderDetail.getOrderSn(), orderDetail.getOrderSn(),
                com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED, new Date(),
                source == null ? "unknown" : source,
                com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                        "pay_type", payType,
                        "pay_amount", orderDetail.getPayAmount(),
                        "item_count", orderDetail.getOrderItemList() == null
                                ? 0 : orderDetail.getOrderItemList().size()));
    }

    /**
     * 取消与释放事实。只有把订单 0→4 的那次调用写 succeeded；
     * 并发下没抢到状态更新的那一发写 rejected（"这次取消被拒"本身是可解释的事实，⛔ 不静默丢掉）。
     */
    private void recordCancelFacts(OmsOrder order, Long memberId, String source, boolean applied) {
        if (!tradeFactRecorder.isEnabled()) {
            return;
        }
        String correlation = "cancel:" + order.getId();
        String state = applied
                ? com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED
                : com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_REJECTED;
        Map<String, Object> detail = com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                "initiator", memberId == null ? "system" : "member",
                "coupon_id", order.getCouponId(),
                "use_integration", order.getUseIntegration());
        if (!applied) {
            detail.put("reason", "order-not-pending");
        }
        tradeFactRecorder.recordOrderStage("cancel", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                order.getId(), order.getOrderSn(), correlation, state, new Date(), source, detail);
        if (applied) {
            // 资源释放逐类单列（券/积分/库存锁定）；重复取消不会再走到这里。
            tradeFactRecorder.recordOrderStage("release", com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                    order.getId(), order.getOrderSn(), correlation,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED, new Date(), source,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                            "stock_lock_released", true,
                            "coupon_returned", order.getCouponId() != null,
                            "integration_returned", order.getUseIntegration() != null));
        }
    }


    /**
     * 支付实扣：逐行按 (skuId, qty) 扣减，SQL 带 stock >= qty 且 lock_stock >= qty 的守卫。
     *
     * <p>任一行影响 0 行就抛异常，整个事务回滚，连幂等那一步的状态 0→1 一起退回，
     * 不会留下「订单显示已支付但库存没扣」的不一致；回调方重试时仍能成功。
     */
    private void deductSkuStockForPayment(List<OmsOrderItem> itemList, Long orderId) {
        if (CollectionUtils.isEmpty(itemList)) {
            return;
        }
        for (OmsOrderItem item : itemList) {
            if (portalOrderDao.updateSkuStock(item.getProductSkuId(), item.getProductQuantity()) == 0) {
                throw new IllegalStateException("支付扣减被库存守卫挡住，账面量不足 orderId:" + orderId
                        + " skuId:" + item.getProductSkuId() + " qty:" + item.getProductQuantity());
            }
        }
    }

    /**
     * 取消释放：逐行按 (skuId, qty) 回退锁定量，SQL 带 lock_stock >= qty 的守卫。
     *
     * <p>守卫防的不是同一单重复释放（三个入口各自的订单状态条件更新已经挡住），
     * 而是要释放的数量根本不在这一行上（后台改过库存、手工修过数据、SKU 被删、历史数据）。
     * 没有守卫时会把 lock_stock 写成负数，而可售量 = stock - lock_stock，负数等于凭空多出库存，导致超卖。
     *
     * <p>影响 0 行后的处理按入口分两种：可重试的入口（会员取消、超时扫描）抛异常回滚；
     * 重投会造成热循环的入口（MQ）只记录错误。
     */
    private void releaseSkuStockLock(List<OmsOrderItem> itemList, Long orderId, boolean rollbackOnShortfall) {
        if (CollectionUtils.isEmpty(itemList)) {
            return;
        }
        for (OmsOrderItem item : itemList) {
            if (portalOrderDao.releaseSkuStockLock(item.getProductSkuId(), item.getProductQuantity()) == 0) {
                String detail = "释放库存锁定被守卫挡住 orderId:" + orderId
                        + " skuId:" + item.getProductSkuId() + " qty:" + item.getProductQuantity();
                if (!rollbackOnShortfall) {
                    LOGGER.error(detail + "（MQ 路径不回滚，账面偏差留给对账）");
                    continue;
                }
                throw new IllegalStateException(detail + "（整单回滚，订单仍是待付款，下一轮还能重来）");
            }
        }
    }

    /**
     * 会员主动取消与超时扫描使用：账实不符时抛异常，整单回滚。
     * 这两个入口都有重试者（会员可以再点一次，扫描每轮还会挑到它），回滚是安全的，
     * 从而保证「status=4 一定意味着锁定量真的归还了」。
     */
    private void releaseSkuStockLockOrRollBack(List<OmsOrderItem> itemList, Long orderId) {
        releaseSkuStockLock(itemList, orderId, true);
    }

    /**
     * MQ 消费线程使用：不回滚。取消队列没有死信队列，在消费线程抛异常会让这条永远无法成功的消息
     * 被无限重投，形成热循环，比一个可对账的账面偏差更糟；这一路径的兜底是超时扫描（按可回滚的那档处理）。
     */
    private void releaseSkuStockLockOrLogOnly(List<OmsOrderItem> itemList, Long orderId) {
        releaseSkuStockLock(itemList, orderId, false);
    }

    /**
     * 按订单设置中的超时分钟数发送延迟消息，到期后由消费者取消订单。
     */
    @Override
    public void sendDelayMessageCancelOrder(Long orderId) {
        //获取订单超时时间
        OmsOrderSetting orderSetting = orderSettingMapper.selectByPrimaryKey(1L);
        long delayTimes = orderSetting.getNormalOrderOvertime() * 60 * 1000;
        //发送延迟消息
        cancelOrderSender.sendMessage(orderId, delayTimes);
    }

    /**
     * 会员确认收货：订单需属于当前会员且处于已发货状态，状态更新用条件更新防止并发重复确认。
     */
    @Override
    public void confirmReceiveOrder(Long orderId) {
        UmsMember member = memberService.getCurrentMember();
        if (member == null) {
            Asserts.fail("请先登录");
        }
        OmsOrder order = orderMapper.selectByPrimaryKey(orderId);
        if (order == null || Integer.valueOf(1).equals(order.getDeleteStatus())) {
            Asserts.fail("订单不存在");
        }
        if(!member.getId().equals(order.getMemberId())){
            Asserts.fail("不能确认他人订单！");
        }
        if(!Integer.valueOf(2).equals(order.getStatus())){
            Asserts.fail("该订单还未发货！");
        }
        List<OmsSubOrder> existingSubs = subOrderMapper.selectByParentOrderId(orderId);
        if (existingSubs != null && existingSubs.stream()
                .anyMatch(sub -> sub.getLegacy() == null || Integer.valueOf(0).equals(sub.getLegacy()))) {
            Asserts.fail("新订单请按子单确认收货");
        }
        // 收货用条件更新：直接按 id 全行覆盖时，两发并发都能通过上面的前置校验并写成功，
        // receive_time 会被后一发覆盖；加上 status=2 且 delete_status=0 的条件后，并发只有一发能更新到 1 行。
        OmsOrderExample receiveExample = new OmsOrderExample();
        receiveExample.createCriteria().andIdEqualTo(orderId)
                .andStatusEqualTo(2).andDeleteStatusEqualTo(0);
        OmsOrder receiveRecord = new OmsOrder();
        receiveRecord.setStatus(3);
        receiveRecord.setConfirmStatus(1);
        receiveRecord.setReceiveTime(new Date());
        if (orderMapper.updateByExampleSelective(receiveRecord, receiveExample) == 0) {
            // 兜底与前置校验一致：并发下这一发没抢到（另一发已把状态推到 3），按「已不是待收货」拒绝
            Asserts.fail("该订单还未发货！");
        }
        // L1b：收货确认（CAS 成功的那一发）——收货时刻取服务端时间，源时钟标 jvm
        tradeFactRecorder.recordOrderStage("receive",
                com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                orderId, order.getOrderSn(), order.getOrderSn(),
                com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                receiveRecord.getReceiveTime(),
                com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_MEMBER_RECEIVE,
                com.dev.mall.portal.ops.component.TradeFactRecorder.payload("status_after", 3));
    }

    /**
     * 按子单确认收货（B-MT4）：会员必须拥有父单、子单 status=2 才允许 CAS 2→3；
     * 同一事务内重算父单状态（全部子单完成才把父单推到 3，父单 confirm_status 此时才置 1）。
     */
    @Override
    @Transactional
    public void confirmReceiveSubOrder(Long subOrderId) {
        UmsMember member = memberService.getCurrentMember();
        if (member == null) {
            Asserts.fail("请先登录");
        }
        if (subOrderId == null) {
            Asserts.fail("子单不存在");
        }
        OmsSubOrder sub = subOrderMapper.selectByPrimaryKey(subOrderId);
        if (sub == null) {
            Asserts.fail("子单不存在");
        }
        if (Integer.valueOf(1).equals(sub.getLegacy())) {
            Asserts.fail("存量订单请按原订单确认收货");
        }
        OmsOrder order = orderMapper.selectByPrimaryKey(sub.getParentOrderId());
        if (order == null || Integer.valueOf(1).equals(order.getDeleteStatus())) {
            Asserts.fail("订单不存在");
        }
        if (!member.getId().equals(order.getMemberId())) {
            Asserts.fail("不能确认他人订单！");
        }
        if (!Integer.valueOf(2).equals(sub.getStatus())) {
            Asserts.fail("该子单还未发货！");
        }
        subOrderMapper.lockParentOrder(sub.getParentOrderId());
        if (subOrderMapper.updateConfirmReceiveCas(subOrderId) == 0) {
            Asserts.fail("该子单还未发货！");
        }
        orderSplitService.recomputeParentStatus(sub.getParentOrderId());
        tradeFactRecorder.recordOrderStage("receive",
                com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                order.getId(), order.getOrderSn(), order.getOrderSn(),
                com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                new Date(),
                com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_MEMBER_RECEIVE,
                com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                        "sub_order_id", subOrderId, "status_after", 3));
    }

    /**
     * 自动确认收货（R3）：候选由 PortalOrderDao.xml 只读选出（含售后排除），逐单 CAS 再判一次售后，
     * 成功后按手动收货同形写一条 receive 事实（来源 auto-confirm）。
     */
    @Override
    public int autoConfirmReceive(int limit) {
        int done = 0;
        // B-MT4：新订单按子单逐张自动确认；带处理中售后的子单跳过且不影响同父单其他子单
        List<Long> subCandidates = subOrderMapper.selectAutoConfirmSubOrderCandidates(limit);
        if (subCandidates != null && !subCandidates.isEmpty()) {
            TransactionTemplate perSubTx = new TransactionTemplate(transactionManager);
            perSubTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            for (Long subOrderId : subCandidates) {
                if (subOrderId == null) {
                    continue;
                }
                OmsSubOrder sub = subOrderMapper.selectByPrimaryKey(subOrderId);
                if (sub == null) {
                    continue;
                }
                OmsOrder order = orderMapper.selectByPrimaryKey(sub.getParentOrderId());
                if (order == null) {
                    continue;
                }
                try {
                    Boolean applied = perSubTx.execute(status -> {
                        subOrderMapper.lockParentOrder(sub.getParentOrderId());
                        if (subOrderMapper.casAutoConfirmSubOrderReceive(subOrderId) == 0) {
                            return false;
                        }
                        orderSplitService.recomputeParentStatus(sub.getParentOrderId());
                        return true;
                    });
                    if (!Boolean.TRUE.equals(applied)) {
                        continue;
                    }
                    done++;
                    tradeFactRecorder.recordOrderStage("receive",
                            com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                            order.getId(), order.getOrderSn(), order.getOrderSn(),
                            com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                            new Date(),
                            com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_AUTO_CONFIRM,
                            com.dev.mall.portal.ops.component.TradeFactRecorder.payload(
                                    "sub_order_id", subOrderId, "status_after", 3));
                } catch (RuntimeException e) {
                    LOGGER.error("子单自动确认失败已回滚 subOrderId:" + subOrderId + " 原因:" + e.getMessage(), e);
                }
            }
        }
        // legacy 订单（无新子单/无子单）继续走父单自动确认旧路径
        java.util.List<Long> candidates = portalOrderDao.selectAutoConfirmCandidates(limit);
        for (Long orderId : candidates) {
            OmsOrder order = orderMapper.selectByPrimaryKey(orderId);
            if (order == null) {
                continue;
            }
            if (portalOrderDao.casAutoConfirmReceive(orderId) == 0) {
                continue;   // 并发已抢 / 状态不符 / 候选后被建售后：跳过，不当失败
            }
            done++;
            tradeFactRecorder.recordOrderStage("receive",
                    com.dev.mall.portal.ops.component.TradeFactRecorder.FLOW_NORMAL,
                    orderId, order.getOrderSn(), order.getOrderSn(),
                    com.dev.mall.portal.ops.component.TradeFactRecorder.STATE_SUCCEEDED,
                    new Date(),
                    com.dev.mall.portal.ops.component.TradeFactRecorder.SOURCE_AUTO_CONFIRM,
                    com.dev.mall.portal.ops.component.TradeFactRecorder.payload("status_after", 3));
        }
        return done;
    }

    /**
     * 当前会员各状态订单数量：返回 all 与 unpaid/unshipped/received/done/closed 各档，没有订单的档为 0。
     */
    @Override
    public java.util.Map<String, Integer> statusCount() {
        UmsMember member = memberService.getCurrentMember();
        // 键的顺序与前端 tab 一致；没有订单的档补 0
        java.util.Map<String, Integer> buckets = new java.util.LinkedHashMap<>();
        buckets.put("unpaid", 0);
        buckets.put("unshipped", 0);
        buckets.put("received", 0);
        buckets.put("done", 0);
        buckets.put("closed", 0);
        java.util.Map<Integer, String> keyByStatus = java.util.Map.of(
                0, "unpaid", 1, "unshipped", 2, "received", 3, "done", 4, "closed");
        int all = 0;
        for (com.dev.mall.portal.order.dto.OrderStatusCountRow row : portalOrderDao.countByStatus(member.getId())) {
            String key = row.getStatus() == null ? null : keyByStatus.get(row.getStatus());
            if (key == null) {
                continue; // SQL 已按 status IN (0..4) 过滤，这里只是第二道：脏值不进任何一档、也不进 all
            }
            int cnt = row.getCnt() == null ? 0 : row.getCnt();
            buckets.put(key, cnt);
            all += cnt;
        }
        java.util.Map<String, Integer> result = new java.util.LinkedHashMap<>();
        result.put("all", all);
        result.putAll(buckets);
        return result;
    }

    @Override
    public CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize) {
        return list(status, pageNum, pageSize, null);
    }

    /**
     * 前台订单列表，支持按订单号模糊筛选。
     * 会员归属只从登录态获取，keyword 只在本人的订单范围内收窄。
     */
    @Override
    public CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize, String keyword) {
        UmsMember member = memberService.getCurrentMember();
        return listForMember(member.getId(), status, pageNum, pageSize, keyword);
    }

    /**
     * 按显式会员 id 查询订单，供智能客服的只读接口使用。
     *
     * <p>与前台 list 的唯一差别是会员 id 来自参数而不是登录态：内部凭据通道（mall-ai → portal）
     * 没有会员登录态。过滤、分页、明细装配的行为完全相同。
     *
     * <p>本方法自身不做授权，依赖 /internal/** 路径的内部凭据保护。调用方必须使用票中解析出的 memberId，
     * 不能把用户请求里的 member_id 直接传进来。
     */
    @Override
    public CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize) {
        return listForMember(memberId, status, pageNum, pageSize, null);
    }

    /**
     * 带订单号筛选的版本；四参重载等价于 keyword=null，行为与不加筛选时一致。
     */
    @Override
    public CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize, String keyword) {
        if (memberId == null) {
            Asserts.fail("memberId 不能为空");
        }
        if(Integer.valueOf(-1).equals(status)){
            status = null;
        }
        PageHelper.startPage(pageNum,pageSize);
        OmsOrderExample orderExample = new OmsOrderExample();
        OmsOrderExample.Criteria criteria = orderExample.createCriteria();
        criteria.andDeleteStatusEqualTo(0)
                .andMemberIdEqualTo(memberId);
        if(status!=null){
            criteria.andStatusEqualTo(status);
        }
        // 订单号筛选：先转义 LIKE 的通配符和转义符本身，用户输入 "O2024%" 时按字面量搜索，
        // 不会因为输入里带 % 而匹配整张表（MySQL 默认转义符是反斜杠，Example 的 Like 不带 ESCAPE 子句也能生效）
        String sn = keyword == null ? "" : keyword.trim();
        if (!sn.isEmpty()) {
            criteria.andOrderSnLike("%" + sn.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        orderExample.setOrderByClause("create_time desc");
        List<OmsOrder> orderList = orderMapper.selectByExample(orderExample);
        CommonPage<OmsOrder> orderPage = CommonPage.restPage(orderList);
        //设置分页信息
        CommonPage<OmsOrderDetail> resultPage = new CommonPage<>();
        resultPage.setPageNum(orderPage.getPageNum());
        resultPage.setPageSize(orderPage.getPageSize());
        resultPage.setTotal(orderPage.getTotal());
        resultPage.setTotalPage(orderPage.getTotalPage());
        if(CollUtil.isEmpty(orderList)){
            return resultPage;
        }
        //设置数据信息
        List<Long> orderIds = orderList.stream().map(OmsOrder::getId).collect(Collectors.toList());
        OmsOrderItemExample orderItemExample = new OmsOrderItemExample();
        orderItemExample.createCriteria().andOrderIdIn(orderIds);
        List<OmsOrderItem> orderItemList = orderItemMapper.selectByExample(orderItemExample);
        List<OmsOrderDetail> orderDetailList = new ArrayList<>();
        List<OmsSubOrder> allSubOrders = subOrderMapper.selectByParentOrderIds(orderIds);
        Map<Long, List<OmsSubOrder>> subsByParent = new HashMap<>();
        if (allSubOrders != null) {
            for (OmsSubOrder sub : allSubOrders) {
                subsByParent.computeIfAbsent(sub.getParentOrderId(), key -> new ArrayList<>()).add(sub);
            }
        }
        fillMerchantNames(allSubOrders);
        for (OmsOrder omsOrder : orderList) {
            OmsOrderDetail orderDetail = new OmsOrderDetail();
            BeanUtil.copyProperties(omsOrder,orderDetail);
            List<OmsOrderItem> relatedItemList = orderItemList.stream().filter(item -> item.getOrderId().equals(orderDetail.getId())).collect(Collectors.toList());
            orderDetail.setOrderItemList(relatedItemList);
            List<OmsSubOrder> relatedSubs = subsByParent.getOrDefault(omsOrder.getId(), new ArrayList<>());
            attachSubOrderItems(relatedSubs, relatedItemList);
            orderDetail.setSubOrders(relatedSubs);
            orderDetailList.add(orderDetail);
        }
        resultPage.setList(orderDetailList);
        return resultPage;
    }

    /**
     * 查询当前会员的订单及明细；订单不存在或不属于本人时抛业务异常。
     */
    @Override
    public OmsOrderDetail detail(Long orderId) {
        // 顺带让「订单不存在」返回失败，而不是返回字段全为 null 的明细还报成功
        checkOrderOwner(orderId);
        OmsOrder omsOrder = orderMapper.selectByPrimaryKey(orderId);
        OmsOrderItemExample example = new OmsOrderItemExample();
        example.createCriteria().andOrderIdEqualTo(orderId);
        List<OmsOrderItem> orderItemList = orderItemMapper.selectByExample(example);
        OmsOrderDetail orderDetail = new OmsOrderDetail();
        BeanUtil.copyProperties(omsOrder,orderDetail);
        orderDetail.setOrderItemList(orderItemList);
        List<OmsSubOrder> subOrders = subOrderMapper.selectByParentOrderId(orderId);
        if (subOrders == null) {
            subOrders = new ArrayList<>();
        }
        fillMerchantNames(subOrders);
        attachSubOrderItems(subOrders, orderItemList);
        orderDetail.setSubOrders(subOrders);
        return orderDetail;
    }

    /**
     * 软删除订单：仅允许删除已完成或已关闭的订单，置 delete_status=1。
     */
    @Override
    public void deleteOrder(Long orderId) {
        UmsMember member = memberService.getCurrentMember();
        if (member == null) {
            Asserts.fail("请先登录");
        }
        OmsOrder order = orderMapper.selectByPrimaryKey(orderId);
        if (order == null) {
            Asserts.fail("订单不存在");
        }
        if(!member.getId().equals(order.getMemberId())){
            Asserts.fail("不能删除他人订单！");
        }
        Integer status = order.getStatus();
        if(Integer.valueOf(3).equals(status)||Integer.valueOf(4).equals(status)){
            order.setDeleteStatus(1);
            orderMapper.updateByPrimaryKey(order);
        }else{
            Asserts.fail("只能删除已完成或已关闭的订单！");
        }
    }

    @Override
    public void paySuccessByOrderSn(String orderSn, Integer payType) {
        // 事务边界由接口方法上的 @Transactional 提供（实现类的这个方法没有重复标注）
        paySuccessByOrderSn(orderSn, payType, com.dev.mall.portal.ops.component.TradeEventRecorder.SOURCE_UNKNOWN);
    }

    /**
     * 按订单号找到待付款订单并走支付成功入账；找不到则不做任何事。
     */
    @Override
    public void paySuccessByOrderSn(String orderSn, Integer payType, String source) {
        OmsOrderExample example =  new OmsOrderExample();
        example.createCriteria()
                .andOrderSnEqualTo(orderSn)
                .andStatusEqualTo(0)
                .andDeleteStatusEqualTo(0);
        List<OmsOrder> orderList = orderMapper.selectByExample(example);
        if(CollUtil.isNotEmpty(orderList)){
            OmsOrder order = orderList.get(0);
            paySuccess(order.getId(),payType, source);
        }
    }

    /**
     * 订单来源归一由 {@link OrderSourceType#normalize} 统一处理（普通下单与秒杀建单共用）：
     * null 保留历史默认值 1，非法值直接拒绝。
     */

    /** 判断是不是撞了请求号唯一索引（只在这个唯一键上把并发冲突转成业务失败）。 */
    private static boolean isSubmitRequestNoDuplicate(DuplicateKeyException e) {
        Throwable cause = e.getMostSpecificCause() != null ? e.getMostSpecificCause() : e;
        String message = cause.getMessage();
        return message != null && message.contains("uk_member_submit_request_no");
    }

    /**
     * 生成 18 位订单编号：8 位日期 + 2 位平台来源 + 2 位支付方式 + 6 位以上当日自增序号。
     * 自增序号来自 Redis 按日期分键的计数器。
     */
    private String generateOrderSn(OmsOrder order) {
        String date = new SimpleDateFormat("yyyyMMdd").format(new Date());
        long increment = orderSnSequence.next(date);
        return formatOrderSn(date, order.getSourceType(), order.getPayType(), increment);
    }

    /**
     * 订单号拼装。sourceType/payType 在契约里可空（不传即不写库），
     * 空值按 00 段生成；⛔ 让 {@code String.format("%02d", null)} 把字面量 "null" 写进订单号。
     */
    static String formatOrderSn(String date, Integer sourceType, Integer payType, long increment) {
        StringBuilder sb = new StringBuilder();
        sb.append(date);
        sb.append(String.format("%02d", sourceType == null ? 0 : sourceType));
        sb.append(String.format("%02d", payType == null ? 0 : payType));
        String incrementStr = Long.toString(increment);
        if (incrementStr.length() <= 6) {
            sb.append(String.format("%06d", increment));
        } else {
            sb.append(incrementStr);
        }
        return sb.toString();
    }

    /**
     * 删除下单商品的购物车信息
     */
    private void deleteCartItemList(List<CartPromotionItem> cartPromotionItemList, UmsMember currentMember) {
        List<Long> ids = new ArrayList<>();
        for (CartPromotionItem cartPromotionItem : cartPromotionItemList) {
            ids.add(cartPromotionItem.getId());
        }
        cartItemService.delete(currentMember.getId(), ids);
    }

    /**
     * 计算该订单赠送的成长值
     */
    private Integer calcGiftGrowth(List<OmsOrderItem> orderItemList) {
        Integer sum = 0;
        for (OmsOrderItem orderItem : orderItemList) {
            sum = sum + orderItem.getGiftGrowth() * orderItem.getProductQuantity();
        }
        return sum;
    }

    /**
     * 计算该订单赠送的积分
     */
    private Integer calcGifIntegration(List<OmsOrderItem> orderItemList) {
        int sum = 0;
        for (OmsOrderItem orderItem : orderItemList) {
            sum += orderItem.getGiftIntegration() * orderItem.getProductQuantity();
        }
        return sum;
    }

    /**
     * 下单核销：把该会员在该券模板下第一张未使用的券置为已使用，并挂上本单，
     * 会员侧才能查到券用在哪一单。
     *
     * <p>此方法只用于核销：退券不能走这里。按会员、券模板、未使用取第一条时，
     * 同一模板领了两张且挂在两张未完成订单上，取消 A 单会误退 B 单的券，而 A 单自己的券仍是已使用，
     * 导致 B 单的折扣可以被重复使用。退券走 {@link #returnCouponByOrder}。
     * 核销场景不受该歧义影响：两张未使用的券挑哪张都可以，挑中即挂单，所以这里取第一条是合理的。
     */
    private void bindCouponToOrder(Long couponId, Long memberId, Long orderId, String orderSn) {
        if (couponId == null) return;
        //查询第一张未使用的优惠券
        SmsCouponHistoryExample example = new SmsCouponHistoryExample();
        example.createCriteria().andMemberIdEqualTo(memberId)
                .andCouponIdEqualTo(couponId).andUseStatusEqualTo(0);
        List<SmsCouponHistory> couponHistoryList = couponHistoryMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(couponHistoryList)) {
            SmsCouponHistory couponHistory = couponHistoryList.get(0);
            couponHistory.setUseTime(new Date());
            couponHistory.setUseStatus(1);
            couponHistory.setOrderId(orderId);
            couponHistory.setOrderSn(orderSn);
            couponHistoryMapper.updateByPrimaryKey(couponHistory);
        }
    }

    /**
     * 取消或超时退券：按 order_id 精确归还（{@code PortalCouponDao#returnUsedCouponByOrder}，
     * 与退款共用同一条 SQL，use_status 变化后重复调用影响 0 行，天然幂等）。
     * order_id/order_sn 也在同一条 SQL 里清回 NULL（Java 侧的选择性更新写不进 NULL）。
     * 影响 0 行不是异常：该订单本来就没用券，或已经退过。
     */
    private void returnCouponByOrder(Long orderId, Long couponId) {
        if (couponId == null) {
            return;
        }
        portalCouponDao.returnUsedCouponByOrder(orderId);
    }

    private void handleRealAmount(List<OmsOrderItem> orderItemList) {
        for (OmsOrderItem orderItem : orderItemList) {
            //原价-促销优惠-优惠券抵扣-积分抵扣
            BigDecimal realAmount = orderItem.getProductPrice()
                    .subtract(orderItem.getPromotionAmount())
                    .subtract(orderItem.getCouponAmount())
                    .subtract(orderItem.getIntegrationAmount());
            orderItem.setRealAmount(realAmount);
        }
    }

    /**
     * 获取订单促销信息
     */
    private String getOrderPromotionInfo(List<OmsOrderItem> orderItemList) {
        StringBuilder sb = new StringBuilder();
        for (OmsOrderItem orderItem : orderItemList) {
            sb.append(orderItem.getPromotionName());
            sb.append(";");
        }
        String result = sb.toString();
        if (result.endsWith(";")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    /**
     * 计算订单应付金额：商品总额 + 运费 − 活动优惠 − 优惠券优惠 − 积分抵扣，结果不得为负。
     *
     * <p>负数校验放在这里，因为它是试算与下单共用的唯一出口（calcAmountOf 只在这里给 payAmount 赋值），
     * 在下游再判等于把同一件事写两遍。
     *
     * <p>负数确实可能出现：优惠券的使用门槛只校验「是否达到门槛」（sms_coupon.min_point），
     * 没有任何一处约束「减免后不得为负」，因此一张无门槛且面额高于订单总额的券会让算式落到负数。
     * 这里直接报业务失败，而不是把负金额订单写进库，避免后续对账面对一个不可能的数。
     *
     * <p>本校验只保证负金额订单出不了这道门；无门槛券是否应在结算阶段就判为不可用，不在本方法处理。
     */
    private BigDecimal calcPayAmount(OmsOrder order) {
        //总金额+运费-促销优惠-优惠券优惠-积分抵扣
        BigDecimal payAmount = order.getTotalAmount()
                .add(order.getFreightAmount())
                .subtract(order.getPromotionAmount())
                .subtract(order.getCouponAmount())
                .subtract(order.getIntegrationAmount());
        if (payAmount.compareTo(BigDecimal.ZERO) < 0) {
            Asserts.fail("本单优惠后金额为负数，优惠与订单金额不匹配，请重新结算");
        }
        return payAmount;
    }

    /**
     * 计算订单的积分抵扣总额：明细单行抵扣额 × 数量后求和。
     */
    private BigDecimal calcIntegrationAmount(List<OmsOrderItem> orderItemList) {
        BigDecimal integrationAmount = new BigDecimal(0);
        for (OmsOrderItem orderItem : orderItemList) {
            if (orderItem.getIntegrationAmount() != null) {
                integrationAmount = integrationAmount.add(orderItem.getIntegrationAmount().multiply(new BigDecimal(orderItem.getProductQuantity())));
            }
        }
        return integrationAmount;
    }

    /**
     * 计算订单优惠券金额
     */
    private BigDecimal calcCouponAmount(List<OmsOrderItem> orderItemList) {
        BigDecimal couponAmount = new BigDecimal(0);
        for (OmsOrderItem orderItem : orderItemList) {
            if (orderItem.getCouponAmount() != null) {
                couponAmount = couponAmount.add(orderItem.getCouponAmount().multiply(new BigDecimal(orderItem.getProductQuantity())));
            }
        }
        return couponAmount;
    }

    /**
     * 计算订单活动优惠
     */
    private BigDecimal calcPromotionAmount(List<OmsOrderItem> orderItemList) {
        BigDecimal promotionAmount = new BigDecimal(0);
        for (OmsOrderItem orderItem : orderItemList) {
            if (orderItem.getPromotionAmount() != null) {
                promotionAmount = promotionAmount.add(orderItem.getPromotionAmount().multiply(new BigDecimal(orderItem.getProductQuantity())));
            }
        }
        return promotionAmount;
    }

    /**
     * 判断会员持有积分是否够本次使用：入参为空或持有积分为 NULL 都按「不够」处理，
     * 交由上层返回「积分不可用」的业务提示，而不是抛出空指针变成 500。
     */
    public static boolean hasEnoughIntegration(Integer useIntegration, Integer heldIntegration) {
        if (useIntegration == null) {
            return false;
        }
        return useIntegration <= (heldIntegration == null ? 0 : heldIntegration);
    }

    /**
     * 计算本次积分可抵扣的金额；不可用时返回 0，由调用方转成「积分不可用」。
     *
     * <p>依次校验：持有积分是否足够、与优惠券是否可叠加、是否达到最小使用单位、是否超过单笔最高抵扣比例。
     * 抵扣金额 = 使用积分 / 使用单位，保留 2 位、HALF_EVEN；超过最高抵扣比例时同样返回 0，不截断到上限。
     *
     * @param useIntegration 使用的积分数量
     * @param totalAmount    订单总金额
     * @param currentMember  下单会员
     * @param hasCoupon      本单是否使用优惠券
     */
    private BigDecimal getUseIntegrationAmount(Integer useIntegration, BigDecimal totalAmount, UmsMember currentMember, boolean hasCoupon) {
        BigDecimal zeroAmount = new BigDecimal(0);
        //判断用户是否有这么多积分
        // 持有积分按 0 兜底：ums_member.integration 允许为 NULL，且注册流程不写这一列，
        // 直接比较会抛空指针，表现为新注册会员一勾选积分就 500。
        // 下单流程中「null 当 0」的保护发生在算完金额之后，救不了这里的比较。
        if (!hasEnoughIntegration(useIntegration, currentMember.getIntegration())) {
            return zeroAmount;
        }
        //根据积分使用规则判断是否可用
        //是否可与优惠券共用
        UmsIntegrationConsumeSetting integrationConsumeSetting = integrationConsumeSettingMapper.selectByPrimaryKey(1L);
        if (hasCoupon && integrationConsumeSetting.getCouponStatus().equals(0)) {
            //不可与优惠券共用
            return zeroAmount;
        }
        //是否达到最低使用积分门槛
        if (useIntegration.compareTo(integrationConsumeSetting.getUseUnit()) < 0) {
            return zeroAmount;
        }
        //是否超过订单抵用最高百分比
        BigDecimal integrationAmount = new BigDecimal(useIntegration).divide(new BigDecimal(integrationConsumeSetting.getUseUnit()), 2, RoundingMode.HALF_EVEN);
        BigDecimal maxPercent = new BigDecimal(integrationConsumeSetting.getMaxPercentPerOrder()).divide(new BigDecimal(100), 2, RoundingMode.HALF_EVEN);
        if (integrationAmount.compareTo(totalAmount.multiply(maxPercent)) > 0) {
            return zeroAmount;
        }
        return integrationAmount;
    }

    /**
     * 按优惠券的适用范围计算各订单明细的券抵扣额。
     *
     * <p>useType：0 全场通用；1 指定分类；2 指定商品。不参与分摊的明细券抵扣额置 0。
     */
    private void handleCouponAmount(List<OmsOrderItem> orderItemList, SmsCouponHistoryDetail couponHistoryDetail) {
        SmsCoupon coupon = couponHistoryDetail.getCoupon();
        if (coupon.getUseType().equals(0)) {
            //全场通用
            calcPerCouponAmount(orderItemList, coupon);
        } else if (coupon.getUseType().equals(1)) {
            //指定分类
            List<OmsOrderItem> couponOrderItemList = getCouponOrderItemByRelation(couponHistoryDetail, orderItemList, 0);
            calcPerCouponAmount(couponOrderItemList, coupon);
        } else if (coupon.getUseType().equals(2)) {
            //指定商品
            List<OmsOrderItem> couponOrderItemList = getCouponOrderItemByRelation(couponHistoryDetail, orderItemList, 1);
            calcPerCouponAmount(couponOrderItemList, coupon);
        }
    }

    /**
     * 把券的优惠总额按各明细的商品价格占比分摊；总价为 0 时不分摊。
     */
    private void calcPerCouponAmount(List<OmsOrderItem> orderItemList, SmsCoupon coupon) {
        BigDecimal totalAmount = calcTotalAmount(orderItemList);
        // 券优惠总额按是否为折扣券分岔
        BigDecimal benefit = couponBenefit(totalAmount, coupon);
        for (OmsOrderItem orderItem : orderItemList) {
            //(商品价格/可用商品总价)*券优惠总额；总价为 0 时不分摊，否则除零会抛 ArithmeticException
            BigDecimal couponAmount = totalAmount.compareTo(BigDecimal.ZERO) == 0 ? new BigDecimal(0)
                    : orderItem.getProductPrice().divide(totalAmount, 3, RoundingMode.HALF_EVEN).multiply(benefit);
            orderItem.setCouponAmount(couponAmount);
        }
    }

    /**
     * 计算一张券对本单可减免的金额。
     *
     * <ul>
     *   <li><b>满减券</b>（discount 为 null）：取 amount；两者都为 null（历史脏数据）时返回 0 而不抛异常。</li>
     *   <li><b>折扣券</b>（discount 非 null）：可用商品总价 × (1 − discount/10)，discount 的单位是「折」，
     *       例如 8.50 表示八五折，减 15%。结果保留 2 位、HALF_EVEN，与分摊比例使用同一舍入方式。
     *       取值 1.00~9.90 由后台保存时保证，这里只做算术，因此系数落在 0.01~0.90，优惠不会超过总价。</li>
     * </ul>
     */
    private static BigDecimal couponBenefit(BigDecimal totalAmount, SmsCoupon coupon) {
        BigDecimal discount = coupon.getDiscount();
        if (discount == null) {
            return coupon.getAmount() == null ? BigDecimal.ZERO : coupon.getAmount();
        }
        BigDecimal factor = BigDecimal.ONE.subtract(discount.movePointLeft(1));
        return totalAmount.multiply(factor).setScale(2, RoundingMode.HALF_EVEN);
    }

    /**
     * 取出与优惠券适用范围匹配的订单明细，不匹配的明细券抵扣额置 0。
     *
     * @param type 适用范围类型：0 指定分类；1 指定商品
     */
    private List<OmsOrderItem> getCouponOrderItemByRelation(SmsCouponHistoryDetail couponHistoryDetail, List<OmsOrderItem> orderItemList, int type) {
        List<OmsOrderItem> result = new ArrayList<>();
        if (type == 0) {
            List<Long> categoryIdList = new ArrayList<>();
            for (SmsCouponProductCategoryRelation productCategoryRelation : couponHistoryDetail.getCategoryRelationList()) {
                categoryIdList.add(productCategoryRelation.getProductCategoryId());
            }
            for (OmsOrderItem orderItem : orderItemList) {
                if (categoryIdList.contains(orderItem.getProductCategoryId())) {
                    result.add(orderItem);
                } else {
                    orderItem.setCouponAmount(new BigDecimal(0));
                }
            }
        } else if (type == 1) {
            List<Long> productIdList = new ArrayList<>();
            for (SmsCouponProductRelation productRelation : couponHistoryDetail.getProductRelationList()) {
                productIdList.add(productRelation.getProductId());
            }
            for (OmsOrderItem orderItem : orderItemList) {
                if (productIdList.contains(orderItem.getProductId())) {
                    result.add(orderItem);
                } else {
                    orderItem.setCouponAmount(new BigDecimal(0));
                }
            }
        }
        return result;
    }

    /**
     * 从当前购物车可用的券中找出指定券；找不到返回 null，由调用方报「该优惠券不可用」。
     */
    private SmsCouponHistoryDetail getUseCoupon(List<CartPromotionItem> cartPromotionItemList, Long couponId) {
        List<SmsCouponHistoryDetail> couponHistoryDetailList = memberCouponService.listCart(cartPromotionItemList, 1);
        for (SmsCouponHistoryDetail couponHistoryDetail : couponHistoryDetailList) {
            if (couponHistoryDetail.getCoupon().getId().equals(couponId)) {
                return couponHistoryDetail;
            }
        }
        return null;
    }

    /**
     * 计算总金额
     */
    private BigDecimal calcTotalAmount(List<OmsOrderItem> orderItemList) {
        BigDecimal totalAmount = new BigDecimal("0");
        for (OmsOrderItem item : orderItemList) {
            totalAmount = totalAmount.add(item.getProductPrice().multiply(new BigDecimal(item.getProductQuantity())));
        }
        return totalAmount;
    }

    /**
     * 逐行按购买数量锁定 SKU 库存；数量非法或库存不足时抛业务失败。
     */
    private void lockStock(List<CartPromotionItem> cartPromotionItemList) {
        for (CartPromotionItem cartPromotionItem : cartPromotionItemList) {
            Integer quantity = cartPromotionItem.getQuantity();
            if (quantity == null || quantity <= 0) {
                Asserts.fail("下单数量不合法");
            }
            // 相对更新 + 剩余库存守卫：上面的 hasStock 前置检查在并发下只是参考，
            // 真正的判定由这条 UPDATE 的行数决定，0 行即库存被别人抢走
            int affected = portalOrderDao.lockSkuStock(cartPromotionItem.getProductSkuId(), quantity);
            if (affected == 0) {
                Asserts.fail("库存不足，无法下单：" + cartPromotionItem.getProductName());
            }
        }
    }

    /**
     * 判断下单商品是否都有库存
     */
    private boolean hasStock(List<CartPromotionItem> cartPromotionItemList) {
        for (CartPromotionItem cartPromotionItem : cartPromotionItemList) {
            if (cartPromotionItem.getRealStock()==null //真实库存为空
                    ||cartPromotionItem.getRealStock() <= 0 //库存已耗尽
                    || cartPromotionItem.getRealStock() < cartPromotionItem.getQuantity()) //库存少于下单数量
            {
                return false;
            }
        }
        return true;
    }

    /**
     * 结算重校验：读取 pms_product.merchant_id 当前值，与购物车快照 oms_cart_item.merchant_id 比对。
     *
     * <p>不一致说明加购后商品换了商家（或库里有脏数据/并发改了归属）；整单拒绝并提示刷新购物车，
     * 不得沿用旧快照生成旧商家订单。商品行已不存在时留给可售状态检查给出「商品已失效」。
     */
    private void assertMerchantUnchanged(List<CartPromotionItem> cartPromotionItemList) {
        for (CartPromotionItem item : cartPromotionItemList) {
            if (item.getProductId() == null) {
                continue;
            }
            PmsProduct product = productMapper.selectByPrimaryKey(item.getProductId());
            if (product == null) {
                continue;
            }
            long currentMerchantId = product.getMerchantId() == null
                    ? MerchantConstant.PLATFORM_MERCHANT_ID : product.getMerchantId();
            long snapshotMerchantId = item.getMerchantId() == null
                    ? MerchantConstant.PLATFORM_MERCHANT_ID : item.getMerchantId();
            if (currentMerchantId != snapshotMerchantId) {
                throw new ApiException(MerchantErrorCode.ORDER_MERCHANT_CHANGED);
            }
        }
    }

    /**
     * 结算预览按商家分组：购物车行与订单明细一一对应（同一循环顺序），明细的金额列一律是行合计。
     *
     * @param orderItems null = 确认页预览（未选券/积分，按购物车促销算）；非 null = 试算（用 calcAmountOf 算好的明细）
     */
    private List<SettlementMerchantGroup> buildSettlementGroups(List<CartPromotionItem> cartItems,
                                                                 List<OmsOrderItem> orderItems,
                                                                 OrderSplitService.SplitPlan splitPlan) {
        Map<Long, SettlementMerchantGroup> groupsByMerchant = new TreeMap<>();
        Map<Long, String> merchantNameCache = new HashMap<>();
        for (int i = 0; i < cartItems.size(); i++) {
            CartPromotionItem cartItem = cartItems.get(i);
            OmsOrderItem orderItem = orderItems == null ? null : orderItems.get(i);
            long merchantId = cartItem.getMerchantId() == null
                    ? MerchantConstant.PLATFORM_MERCHANT_ID : cartItem.getMerchantId();
            SettlementItem item = buildSettlementItem(cartItem, orderItem);
            SettlementMerchantGroup group = groupsByMerchant.computeIfAbsent(merchantId, id -> {
                SettlementMerchantGroup created = new SettlementMerchantGroup();
                created.setMerchantId(id);
                created.setMerchantName(settlementMerchantName(id, merchantNameCache));
                created.setTotalAmount(BigDecimal.ZERO);
                created.setPromotionAmount(BigDecimal.ZERO);
                created.setCouponAmount(BigDecimal.ZERO);
                created.setIntegrationAmount(BigDecimal.ZERO);
                created.setFreightAmount(BigDecimal.ZERO);
                created.setSubtotal(BigDecimal.ZERO);
                created.setPayAmount(BigDecimal.ZERO);
                created.setItems(new ArrayList<>());
                return created;
            });
            group.getItems().add(item);
            int quantity = item.getQuantity() == null ? 0 : item.getQuantity();
            group.setTotalAmount(group.getTotalAmount().add(amount(item.getPrice()).multiply(BigDecimal.valueOf(quantity))));
            group.setPromotionAmount(group.getPromotionAmount().add(amount(item.getPromotionAmount())));
            group.setCouponAmount(group.getCouponAmount().add(amount(item.getCouponAmount())));
            group.setIntegrationAmount(group.getIntegrationAmount().add(amount(item.getIntegrationAmount())));
            group.setPayAmount(group.getPayAmount().add(amount(item.getPayAmount())));
            group.setSubtotal(group.getTotalAmount().subtract(group.getPromotionAmount()));
        }
        if (splitPlan != null) {
            Map<Long, OrderSplitService.SubOrderDraft> draftByMerchant = new HashMap<>();
            for (OrderSplitService.SubOrderDraft draft : splitPlan.subOrders()) {
                draftByMerchant.put(draft.merchantId(), draft);
            }
            for (SettlementMerchantGroup group : groupsByMerchant.values()) {
                OrderSplitService.SubOrderDraft draft = draftByMerchant.get(group.getMerchantId());
                if (draft == null) {
                    continue;
                }
                group.setTotalAmount(draft.totalAmount());
                group.setPromotionAmount(draft.promotionAmount());
                group.setCouponAmount(draft.couponAmount());
                group.setIntegrationAmount(draft.integrationAmount());
                group.setFreightAmount(draft.freightAmount());
                group.setSubtotal(draft.totalAmount().subtract(draft.promotionAmount()));
                group.setPayAmount(draft.payAmount());
            }
        }
        return new ArrayList<>(groupsByMerchant.values());
    }

    /** 给子单补上展示用店铺名（与 B-MT3 同口径：0=平台自营，查不到=未知商家）。 */
    private void fillMerchantNames(List<OmsSubOrder> subOrders) {
        if (subOrders == null) {
            return;
        }
        Map<Long, String> cache = new HashMap<>();
        for (OmsSubOrder sub : subOrders) {
            long merchantId = sub.getMerchantId() == null ? MerchantConstant.PLATFORM_MERCHANT_ID : sub.getMerchantId();
            sub.setMerchantName(cache.computeIfAbsent(merchantId, id -> {
                if (id == MerchantConstant.PLATFORM_MERCHANT_ID) {
                    return MerchantConstant.PLATFORM_MERCHANT_NAME;
                }
                UmsMerchant merchant = umsMerchantMapper.selectByPrimaryKey(id);
                return merchant != null && merchant.getName() != null && !merchant.getName().isBlank()
                        ? merchant.getName() : "未知商家";
            }));
        }
    }

    /** 详情装配：把父单明细里 subOrderId 命中的行挂到对应子单的 items 上。 */
    private void attachSubOrderItems(List<OmsSubOrder> subOrders, List<OmsOrderItem> orderItems) {
        if (subOrders == null || subOrders.isEmpty()) {
            return;
        }
        for (OmsSubOrder sub : subOrders) {
            List<OmsOrderItem> items = new ArrayList<>();
            if (orderItems != null) {
                for (OmsOrderItem item : orderItems) {
                    if (sub.getId() != null && sub.getId().equals(item.getSubOrderId())) {
                        items.add(item);
                    }
                }
            }
            sub.setItems(items);
        }
    }

    private SettlementItem buildSettlementItem(CartPromotionItem cartItem, OmsOrderItem orderItem) {
        SettlementItem item = new SettlementItem();
        item.setCartId(cartItem.getId());
        item.setProductId(orderItem != null ? orderItem.getProductId() : cartItem.getProductId());
        item.setProductSkuId(orderItem != null ? orderItem.getProductSkuId() : cartItem.getProductSkuId());
        item.setProductName(orderItem != null ? orderItem.getProductName() : cartItem.getProductName());
        if (orderItem == null) {
            int quantity = cartItem.getQuantity() == null ? 0 : cartItem.getQuantity();
            BigDecimal price = amount(cartItem.getPrice());
            BigDecimal promotion = amount(cartItem.getReduceAmount()).multiply(BigDecimal.valueOf(quantity));
            item.setQuantity(quantity);
            item.setPrice(price);
            item.setPromotionAmount(promotion);
            item.setCouponAmount(BigDecimal.ZERO);
            item.setIntegrationAmount(BigDecimal.ZERO);
            item.setPayAmount(price.multiply(BigDecimal.valueOf(quantity)).subtract(promotion));
        } else {
            int quantity = orderItem.getProductQuantity() == null ? 0 : orderItem.getProductQuantity();
            BigDecimal quantityValue = BigDecimal.valueOf(quantity);
            item.setQuantity(quantity);
            item.setPrice(amount(orderItem.getProductPrice()));
            item.setPromotionAmount(amount(orderItem.getPromotionAmount()).multiply(quantityValue));
            item.setCouponAmount(amount(orderItem.getCouponAmount()).multiply(quantityValue));
            item.setIntegrationAmount(amount(orderItem.getIntegrationAmount()).multiply(quantityValue));
            item.setPayAmount(amount(orderItem.getRealAmount()).multiply(quantityValue));
        }
        return item;
    }

    private static BigDecimal amount(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String settlementMerchantName(long merchantId, Map<Long, String> cache) {
        return cache.computeIfAbsent(merchantId, id -> {
            if (id == MerchantConstant.PLATFORM_MERCHANT_ID) {
                return MerchantConstant.PLATFORM_MERCHANT_NAME;
            }
            UmsMerchant merchant = umsMerchantMapper.selectByPrimaryKey(id);
            return merchant != null && merchant.getName() != null && !merchant.getName().isBlank()
                    ? merchant.getName() : "未知商家";
        });
    }

    /**
     * 结算确认页的金额预览：只算商品总额与活动优惠，不含优惠券和积分抵扣。
     */
    private ConfirmOrderResult.CalcAmount calcCartAmount(List<CartPromotionItem> cartPromotionItemList) {


        ConfirmOrderResult.CalcAmount calcAmount = new ConfirmOrderResult.CalcAmount();
        calcAmount.setFreightAmount(new BigDecimal(0));
        BigDecimal totalAmount = new BigDecimal("0");
        BigDecimal promotionAmount = new BigDecimal("0");
        for (CartPromotionItem cartPromotionItem : cartPromotionItemList) {
            totalAmount = totalAmount.add(cartPromotionItem.getPrice().multiply(new BigDecimal(cartPromotionItem.getQuantity())));
            promotionAmount = promotionAmount.add(cartPromotionItem.getReduceAmount().multiply(new BigDecimal(cartPromotionItem.getQuantity())));
        }
        calcAmount.setTotalAmount(totalAmount);
        calcAmount.setPromotionAmount(promotionAmount);
        calcAmount.setPayAmount(totalAmount.subtract(promotionAmount));
        return calcAmount;
    }

}
