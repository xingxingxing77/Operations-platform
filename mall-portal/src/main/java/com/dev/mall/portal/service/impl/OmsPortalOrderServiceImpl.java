package com.dev.mall.portal.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.common.service.RedisService;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.portal.component.CancelOrderSender;
import com.dev.mall.portal.component.TradeEventRecorder;
import com.dev.mall.portal.dao.PortalCouponDao;
import com.dev.mall.portal.dao.PortalOrderDao;
import com.dev.mall.portal.dao.PortalOrderItemDao;
import com.dev.mall.portal.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.domain.*;
import com.dev.mall.portal.service.*;
import com.dev.mall.portal.util.OrderSourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
 * 前台订单管理Service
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
    /** 批337 · 退券走订单粒度这一句（与退款那支同一份 SQL：{@code PortalCouponDao#returnUsedCouponByOrder}）。 */
    @Autowired
    private PortalCouponDao portalCouponDao;
    @Autowired
    private RedisService redisService;
    @Value("${redis.key.orderId}")
    private String REDIS_KEY_ORDER_ID;
    @Value("${redis.database}")
    private String REDIS_DATABASE;
    @Autowired
    private PortalOrderDao portalOrderDao;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private static final Logger LOGGER = LoggerFactory.getLogger(OmsPortalOrderServiceImpl.class);
    @Autowired
    private PaymentIdempotentGuard paymentIdempotentGuard;
    /**
     * MO-D104-7b：支付域事件台账（兼事务性 Outbox）的唯一写口。
     * 🔴 开关 `mall.trade-event.enabled` 默认 false ⇒ 本字段为 null 与否都不影响主流程（首行短路），
     * 既有三条副作用的顺序与语义一行未动（细化稿 §7 第一条禁令）。
     */
    @Autowired
    private com.dev.mall.portal.component.TradeEventRecorder tradeEventRecorder;
    @Autowired
    private OrderSubmitIdempotentGuard submitIdempotentGuard;
    @Autowired
    private OmsOrderSettingMapper orderSettingMapper;
    @Autowired
    private OmsOrderItemMapper orderItemMapper;
    @Autowired
    private CancelOrderSender cancelOrderSender;

    @Override
    public ConfirmOrderResult generateConfirmOrder(List<Long> cartIds) {
        ConfirmOrderResult result = new ConfirmOrderResult();
        //获取购物车信息
        UmsMember currentMember = memberService.getCurrentMember();
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(),cartIds);
        result.setCartPromotionItemList(cartPromotionItemList);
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

    @Override
    @Transactional
    public Map<String, Object> generateOrder(OrderParam orderParam, String idempotencyKey) {
        //校验收货地址
        if(orderParam.getMemberReceiveAddressId()==null){
            Asserts.fail("请选择收货地址！");
        }
        //获取购物车及优惠信息
        UmsMember currentMember = memberService.getCurrentMember();
        // 🔴 批30 N-7：下单幂等门。刻意排在<b>任何写之前</b>（锁库存、券状态变更、扣积分都在后面），
        // 重复请求拿回首单 id 直接返回；没带请求头时 claim 返回 null ⇒ 行为与改前一致（H5 现在就不带）。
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
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(), orderParam.getCartIds());
        // 🔴 批30 N-6：摊派与金额全部走共用段（试算口 calcAmount 调的是同一个方法）
        ComputedOrder computed = calcAmountOf(cartPromotionItemList, orderParam, currentMember);
        List<OmsOrderItem> orderItemList = computed.orderItemList();
        OmsOrder order = computed.order();
        //进行库存锁定
        lockStock(cartPromotionItemList);
        //转化为订单信息并插入数据库
        order.setMemberId(currentMember.getId());
        order.setCreateTime(new Date());
        order.setMemberUsername(currentMember.getUsername());
        // 批30 N-5：买家留言落库（列早就在 oms_order.note，改前这段赋值不存在）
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
        //订单来源：0->PC订单；1->app订单 —— 🔴 批55 P-18：这一行以前写死 1 ⇒ PC 单与 H5 单在库里不可区分，
        //而后台那个「来源」下拉（OmsOrderQueryParam.sourceType + OmsOrderDao.xml 的过滤）自打有 portal 就一直筛不出 PC 单。
        order.setSourceType(OrderSourceType.normalize(orderParam.getSourceType()));
        //订单状态：0->待付款；1->待发货；2->已发货；3->已完成；4->已关闭；5->无效订单
        order.setStatus(0);
        //订单类型：0->正常订单；1->秒杀订单
        order.setOrderType(0);
        //收货人信息：姓名、电话、邮编、地址
        UmsMemberReceiveAddress address = memberReceiveAddressService.getItem(orderParam.getMemberReceiveAddressId());
        if (address == null) {
            // 🔴 批A（审查修复）：getItem 按「当前会员」过滤，传不存在/不属于本人的地址 id 时返回 null，
            //    改前下一行 address.getName() 直接 NPE ⇒ 裸 HTTP 500（无兜底）。归到可读的业务失败。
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
        // 🔴 批A（审查修复）：use_integration 必须在 insert **之前**落到订单对象上。改前只在 insert 之后 set（只改内存），
        //    oms_order.use_integration 恒 NULL ⇒ 取消（cancelOrder:500）与超时（cancelOneTimeOutOrder:444）两条退分分支
        //    读 DB 值恒为 null，会员下单用掉的积分取消后永不退还（扣分那半 :202 是真落库的）。
        if (orderParam.getUseIntegration() != null) {
            order.setUseIntegration(orderParam.getUseIntegration());
        }
        //插入order表和order_item表
        orderMapper.insert(order);
        // 🔴 幂等键与首单 id 绑定：后续同键请求据此"回首单"，而不是再生成一单
        submitIdempotentGuard.rememberOrderId(idempotencyKey, currentMember.getId(), order.getId());
        for (OmsOrderItem orderItem : orderItemList) {
            orderItem.setOrderId(order.getId());
            orderItem.setOrderSn(order.getOrderSn());
        }
        orderItemDao.insertList(orderItemList);
        //如使用优惠券更新优惠券使用状态（P-36：核销时把券挂到这一单上，会员侧「用在哪单」才有值）
        if (orderParam.getCouponId() != null) {
            bindCouponToOrder(orderParam.getCouponId(), currentMember.getId(), order.getId(), order.getOrderSn());
        }
        //如使用积分需要扣除积分（🔴 批A：setUseIntegration 已提到 insert 前，这里只扣分）
        if (orderParam.getUseIntegration() != null) {
            if(currentMember.getIntegration()==null){
                currentMember.setIntegration(0);
            }
            memberService.updateIntegration(currentMember.getId(), currentMember.getIntegration() - orderParam.getUseIntegration());
        }
        //删除购物车中的下单商品
        deleteCartItemList(cartPromotionItemList, currentMember);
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
        return result;
    }
    /**
     * 下单与试算<b>共用的同一段计算</b>（批30 N-6）：购物车 → orderItem → 券分摊 → 积分分摊 → 实付 → 金额装配。
     *
     * <p>🔴 为什么要抽出来：改前这段算术只存在于 {@code generateOrder} 里，而结算页读的
     * {@code generateConfirmOrder} 走的是另一套（{@code payAmount = total − promotion}，<b>不减券不减积分</b>）
     * ⇒ 「结算页显示的应付不是最终应付」是结构问题不是笔误，两处各写一遍一定漂（契约 G-11/P-19 同一条根因）。
     * 抽成一段之后，「试算的 payAmount 与下单后 oms_order.pay_amount 逐分相等」是<b>结构保证</b>。
     *
     * <p>⚪ 只读库（券详情、积分规则），不写库；库存守卫也共用 ⇒ 不会出现"试算通过、下单报库存不足"的两套口径。
     * 🔴 P-31 的「这一车能不能买」同样收在这一句里（{@link #assertAllSellable}）—— 守卫写在 {@code generateOrder} 里
     * 就会漏掉试算口，写在两处迟早漂成两套口径。
     */
    private ComputedOrder calcAmountOf(List<CartPromotionItem> cartPromotionItemList,
                                       OrderParam orderParam,
                                       UmsMember currentMember) {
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
            orderItem.setProductPrice(cartPromotionItem.getPrice());
            orderItem.setProductQuantity(cartPromotionItem.getQuantity());
            orderItem.setProductSkuId(cartPromotionItem.getProductSkuId());
            orderItem.setProductSkuCode(cartPromotionItem.getProductSkuCode());
            orderItem.setProductCategoryId(cartPromotionItem.getProductCategoryId());
            orderItem.setPromotionAmount(cartPromotionItem.getReduceAmount());
            orderItem.setPromotionName(cartPromotionItem.getPromotionMessage());
            orderItem.setGiftIntegration(cartPromotionItem.getIntegration());
            orderItem.setGiftGrowth(cartPromotionItem.getGrowth());
            orderItemList.add(orderItem);
        }
        //判断购物车中商品是否都有库存
        if (!hasStock(cartPromotionItemList)) {
            Asserts.fail("库存不足，无法下单");
        }
        //判断使用使用了优惠券
        if (orderParam.getCouponId() == null) {
            //不用优惠券
            for (OmsOrderItem orderItem : orderItemList) {
                orderItem.setCouponAmount(new BigDecimal(0));
            }
        } else {
            //使用优惠券
            SmsCouponHistoryDetail couponHistoryDetail = getUseCoupon(cartPromotionItemList, orderParam.getCouponId());
            if (couponHistoryDetail == null) {
                Asserts.fail("该优惠券不可用");
            }
            //对下单商品的优惠券进行处理
            handleCouponAmount(orderItemList, couponHistoryDetail);
        }
        //判断是否使用积分
        if (orderParam.getUseIntegration() == null||orderParam.getUseIntegration().equals(0)) {
            //不使用积分
            for (OmsOrderItem orderItem : orderItemList) {
                orderItem.setIntegrationAmount(new BigDecimal(0));
            }
        } else {
            //使用积分
            BigDecimal totalAmount = calcTotalAmount(orderItemList);
            BigDecimal integrationAmount = getUseIntegrationAmount(orderParam.getUseIntegration(), totalAmount, currentMember, orderParam.getCouponId() != null);
            if (integrationAmount.compareTo(new BigDecimal(0)) == 0) {
                Asserts.fail("积分不可用");
            } else {
                //可用情况下分摊到可用商品中
                for (OmsOrderItem orderItem : orderItemList) {
                    BigDecimal perAmount = orderItem.getProductPrice().divide(totalAmount, 3, RoundingMode.HALF_EVEN).multiply(integrationAmount);
                    orderItem.setIntegrationAmount(perAmount);
                }
            }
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
            order.setCouponAmount(calcCouponAmount(orderItemList));
        }
        if (orderParam.getUseIntegration() == null) {
            order.setIntegration(0);
            order.setIntegrationAmount(new BigDecimal(0));
        } else {
            order.setIntegration(orderParam.getUseIntegration());
            order.setIntegrationAmount(calcIntegrationAmount(orderItemList));
        }
        order.setPayAmount(calcPayAmount(order));
        return new ComputedOrder(orderItemList, order);
    }

    @Override
    public com.dev.mall.portal.domain.OrderAmountVo calcAmount(OrderParam orderParam) {
        // 批30 N-6：试算口。购物车 id 走 body 里的 cartIds（与 generateOrder 同源），身份只从会话取
        UmsMember currentMember = memberService.getCurrentMember();
        if (orderParam == null || orderParam.getCartIds() == null || orderParam.getCartIds().isEmpty()) {
            Asserts.fail("请选择要结算的商品");
        }
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(currentMember.getId(), orderParam.getCartIds());
        OmsOrder order = calcAmountOf(cartPromotionItemList, orderParam, currentMember).order();
        com.dev.mall.portal.domain.OrderAmountVo vo = new com.dev.mall.portal.domain.OrderAmountVo();
        vo.setTotalAmount(order.getTotalAmount());
        vo.setFreightAmount(order.getFreightAmount());
        vo.setPromotionAmount(order.getPromotionAmount());
        vo.setCouponAmount(order.getCouponAmount());
        vo.setIntegrationAmount(order.getIntegrationAmount());
        vo.setIntegration(order.getIntegration());
        vo.setPayAmount(order.getPayAmount());
        return vo;
    }

    /**
     * P-31：这一车里有不可买的行就整单拒掉，并点名是哪一行、为什么。
     *
     * <p>🔴 判据不在这儿重算 —— 直接用 {@code listPromotion} 已经打好的 {@code availability}（批35 的枚举列，
     * 由 {@code OmsPromotionServiceImpl.availabilityOf} 一处判定）。在这儿再判一遍就是两套口径，迟早漂。
     *
     * <p>🔴 为什么是"整单拒"而不是"跳过那一行"：批31 定过的老规矩 —— 静默丢行等于把「500」换成
     * 「购物车数量和结算数量对不上」，那是更难查的一种账不平；而下单是<b>写</b>，少一行就是少一件货、还照收别的钱。
     *
     * <p>⚪ 这一列可能整个是 {@code null}（促销口挂了走裸列表那条路不会到这里；这里是 {@code listPromotion} 之后，
     * 所以正常都有值）。判不出来就不下结论：只有明确的非 {@code AVAILABLE} 才拦。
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
        // MO-D104-7b：既有两参入口只做「补一个 unknown 来源」的转发 ⇒ 语义与改前逐字一致
        return paySuccess(orderId, payType, com.dev.mall.portal.component.TradeEventRecorder.SOURCE_UNKNOWN);
    }

    @Override
    @Transactional
    public Integer paySuccess(Long orderId, Integer payType, String source) {
        // 幂等闸门：只有把订单从「待付款」改成「已支付」的那次调用才允许继续扣库存，
        // 重复回调拿到 0 行，直接返回，避免二次 updateSkuStock 把库存扣两遍
        if (!paymentIdempotentGuard.markPaidById(orderId, payType)) {
            return 0;
        }
        //恢复所有下单商品的锁定库存，扣减真实库存
        OmsOrderDetail orderDetail = portalOrderDao.getDetail(orderId);
        if (orderDetail == null) {
            return 0;
        }
        // P-23（2026-09-30 批79）：支付成功是**入账时点** —— 把本单挣到的积分与成长值写回会员。
        // 🔴 幂等靠上面那道闸门（重复回调在 markPaidById 就返回 0 了，走不到这里）；⛔ 不在这里再查一遍。
        // 未支付单（下单后不付/取消/超时）永远不会经过这一行 ⇒ 没有可回收的账。
        memberService.addIntegrationAndGrowth(orderDetail.getMemberId(),
                orderDetail.getIntegration(), orderDetail.getGrowth());
        deductSkuStockForPayment(orderDetail.getOrderItemList(), orderId);
        // MO-D104-7b 事务性 Outbox：入账事件与上面三处副作用**同事务**（决策 D5）。
        // 🔴 刻意排在最后一行、且 ⛔ 不包 try/catch —— 台账写不进去就让整笔回滚，靠通道重发通知收敛；
        //    开关关闭时这行是 no-op（TradeEventRecorder 首行短路），故 T1 的对照组成立。
        tradeEventRecorder.recordPaid(orderId, orderDetail.getOrderSn(), source, payType,
                orderDetail.getOrderItemList().size());
        return orderDetail.getOrderItemList().size();
    }

    @Override
    @Transactional
    public Integer cancelTimeOutOrder() {
        // 不设上限 = 定时器与 dev 端点的原有语义（与改前逐字一致）
        return cancelTimeOutOrder(null);
    }

    @Override
    @Transactional
    public Integer cancelTimeOutOrder(Integer batchLimit) {
        Integer count=0;
        OmsOrderSetting orderSetting = orderSettingMapper.selectByPrimaryKey(1L);
        //查询超时、未支付的订单及订单详情
        // 🔴 卡 M11 第五件：batchLimit 非空 = 本轮有界扫描（受控触发口的 `batch_limit`）；空 = 全扫
        List<OmsOrderDetail> timeOutOrders = portalOrderDao.getTimeOutOrders(orderSetting.getNormalOrderOvertime(), batchLimit);
        if (CollectionUtils.isEmpty(timeOutOrders)) {
            return count;
        }
        //逐单条件取消：只有仍处于「待付款」的订单才允许被关闭。
        //批量无条件置 4 会覆盖并发支付的回调结果——付了钱的单被取消，而库存/券/积分又被释放一遍
        //🔴 丙档要求每单一个独立事务：一单账实不符只回滚它自己（下一轮扫描还会再来），
        //   整批共用一个事务的话，一单脏数据会把同批所有好单一起顶回去
        TransactionTemplate perOrderTx = new TransactionTemplate(transactionManager);
        perOrderTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        int cancelled = 0;
        for (OmsOrderDetail timeOutOrder : timeOutOrders) {
            try {
                if (Boolean.TRUE.equals(perOrderTx.execute(status -> cancelOneTimeOutOrder(timeOutOrder)))) {
                    cancelled++;
                }
            } catch (RuntimeException e) {
                // 这一单已经随 REQUIRES_NEW 回滚、留在待付款等下一轮扫描；🔴 不许让它中断同批其余订单
                LOGGER.error("超时取消单条失败已回滚 orderId:" + timeOutOrder.getId() + " 原因:" + e.getMessage(), e);
            }
        }
        return cancelled;
    }

    /**
     * 单个超时单的取消，跑在 {@code cancelTimeOutOrder} 外层事务之外的独立事务里。
     *
     * @return false 表示这一单没动它（状态 CAS 拿到 0 行 = 已被并发支付或已被取消）
     */
    private boolean cancelOneTimeOutOrder(OmsOrderDetail timeOutOrder) {
        if (portalOrderDao.updateOrderStatus(Collections.singletonList(timeOutOrder.getId()), 4, 0) == 0) {
            return false;
        }
        //解除订单商品库存锁定：账实不符 ⇒ 抛 ⇒ 该单回滚（扫描下一轮还会挑到它），不拖累同批
        releaseSkuStockLockOrRollBack(timeOutOrder.getOrderItemList(), timeOutOrder.getId());
        //修改优惠券使用状态（批337：按 order_id 归还，⛔ 不再按（会员,券模板）取 get(0)——那会翻掉同模板另一单的券）
        returnCouponByOrder(timeOutOrder.getId(), timeOutOrder.getCouponId());
        //返还使用积分
        if (timeOutOrder.getUseIntegration() != null) {
            UmsMember member = memberService.getById(timeOutOrder.getMemberId());
            //会员已不存在时无法退分，跳过而不是让整批超时取消挂在一条脏数据上
            if (member != null && member.getIntegration() != null) {
                memberService.updateIntegration(timeOutOrder.getMemberId(), member.getIntegration() + timeOutOrder.getUseIntegration());
            }
        }
        return true;
    }

    @Override
    @Transactional
    public void cancelOrder(Long orderId) {
        checkOrderOwner(orderId);
        cancelOrder(orderId, memberService.getCurrentMember().getId());
    }

    @Override
    @Transactional
    public void cancelOrder(Long orderId, Long memberId) {
        //查询未付款的取消订单；memberId 非空时按归属过滤，为 null 表示系统（MQ 超时取消）发起
        OmsOrderExample example = new OmsOrderExample();
        OmsOrderExample.Criteria criteria = example.createCriteria()
                .andIdEqualTo(orderId).andStatusEqualTo(0).andDeleteStatusEqualTo(0);
        if (memberId != null) {
            criteria.andMemberIdEqualTo(memberId);
        }
        List<OmsOrder> cancelOrderList = orderMapper.selectByExample(example);
        if (CollectionUtils.isEmpty(cancelOrderList)) {
            return;
        }
        OmsOrder cancelOrder = cancelOrderList.get(0);
        if (cancelOrder != null) {
            //修改订单状态为取消：做成 status 0→4 的条件更新，用它本身当释放闸门。
            //并发取消/取消与支付回调同时到达时只有一次能拿到 1 行，其余必须跳过下面的库存/券/积分释放，
            //这样就不需要额外的「释放记录表」
            OmsOrder cancelRecord = new OmsOrder();
            cancelRecord.setStatus(4);
            if (orderMapper.updateByExampleSelective(cancelRecord, example) == 0) {
                return;
            }
            OmsOrderItemExample orderItemExample = new OmsOrderItemExample();
            orderItemExample.createCriteria().andOrderIdEqualTo(orderId);
            List<OmsOrderItem> orderItemList = orderItemMapper.selectByExample(orderItemExample);
            //解除订单商品库存锁定。memberId 非空 = 会员在界面上点取消（可重试）⇒ 账实不符要整单回滚；
            //为 null = 只有系统发起（MQ 消费端 CancelOrderReceiver）⇒ 不回滚，见 releaseSkuStockLockOrLogOnly 的理由
            if (!CollectionUtils.isEmpty(orderItemList)) {
                if (memberId == null) {
                    releaseSkuStockLockOrLogOnly(orderItemList, orderId);
                } else {
                    releaseSkuStockLockOrRollBack(orderItemList, orderId);
                }
            }
            //修改优惠券使用状态（批337：按 order_id 归还；order_id/order_sn 清回 NULL 由那句 SQL 做，见 returnCouponByOrder）
            returnCouponByOrder(orderId, cancelOrder.getCouponId());
            //返还使用积分
            if (cancelOrder.getUseIntegration() != null) {
                UmsMember member = memberService.getById(cancelOrder.getMemberId());
                //会员已不存在时无法退分；此处抛 NPE 会让消费线程重试后把取消消息送进死信，等于订单没被取消
                if (member != null && member.getIntegration() != null) {
                    memberService.updateIntegration(cancelOrder.getMemberId(), member.getIntegration() + cancelOrder.getUseIntegration());
                }
            }
        }
    }

    /**
     * 支付实扣：逐行按 {@code (skuId, qty)} 带 {@code stock >= qty AND lock_stock >= qty} 守卫扣减。
     *
     * <p>任一行拿到 0 行就抛 ⇒ 本方法所在事务整体回滚，连幂等闸门那次 {@code status 0→1} 一起退回，
     * 于是「订单显示已付但库存没扣」这种账实分离不可能留下来，而回调方重试时还能成。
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
     * 取消释放：逐行按 {@code (skuId, qty)} 带 {@code lock_stock >= qty} 守卫回退锁定量。
     *
     * <p>守卫挡的不是「同一单释放两次」—— 那已经被三个入口各自的订单状态 CAS 挡住了；挡的是
     * <b>要释放的量根本不在这行上</b>（后台改过库存、手工修过数据、SKU 被删、老数据遗留）。
     * 没有守卫时老写法会把 {@code lock_stock} 写成负数，而可卖量 = {@code stock - lock_stock} ⇒ 负数等于凭空多出库存，方向是超卖。
     *
     * <p>0 行之后的处置按<b>入口</b>分两档，见 {@link #releaseSkuStockLockOrRollBack} 与
     * {@link #releaseSkuStockLockOrLogOnly}：能重试的入口（会员、超时扫描）抛回滚，重投会热循环的入口（MQ）只记错。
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
     * 会员主动取消与超时扫描用：账实不符 ⇒ 抛 ⇒ 整单回滚。
     * 这两个入口都有重试者（会员可以再点一次、扫描每轮还会挑到它），所以回滚是安全的，
     * 换来的是「{@code status=4} 一定意味着锁定量真的归还了」这条不变式不被破坏。
     */
    private void releaseSkuStockLockOrRollBack(List<OmsOrderItem> itemList, Long orderId) {
        releaseSkuStockLock(itemList, orderId, true);
    }

    /**
     * MQ 消费线程用：不回滚。🔴 本仓取消队列<b>没有 DLX</b>（{@code T-18} 已移交运维），
     * 在消费线程里抛异常会让这条<b>永久</b>不成立的消息被无限重投成热循环，那比一个可对账的账面偏差更糟；
     * 而这一路径的兜底本来就是超时扫描（它会按上一档处理）。
     */
    private void releaseSkuStockLockOrLogOnly(List<OmsOrderItem> itemList, Long orderId) {
        releaseSkuStockLock(itemList, orderId, false);
    }

    @Override
    public void sendDelayMessageCancelOrder(Long orderId) {
        //获取订单超时时间
        OmsOrderSetting orderSetting = orderSettingMapper.selectByPrimaryKey(1L);
        long delayTimes = orderSetting.getNormalOrderOvertime() * 60 * 1000;
        //发送延迟消息
        cancelOrderSender.sendMessage(orderId, delayTimes);
    }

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
        // 🔴 MO-M11 工单 11-3（收货改 CAS）：上面的「读 → 校验 → 写」之间**没有条件更新** ⇒ 两发并发
        //   都能过前置校验、都能写成功（`updateByPrimaryKey` 是按 id 的**全行覆盖**），`receive_time` 被后一发覆盖。
        //   改成 `WHERE id=? AND status=2 AND delete_status=0` 的条件更新：并发只有一发拿到 1 行。
        //   SQL 形态照现仓既有守卫（`PortalPaymentDao.xml:14-22`：条件更新 + 状态位）。
        OmsOrderExample receiveExample = new OmsOrderExample();
        receiveExample.createCriteria().andIdEqualTo(orderId)
                .andStatusEqualTo(2).andDeleteStatusEqualTo(0);
        OmsOrder receiveRecord = new OmsOrder();
        receiveRecord.setStatus(3);
        receiveRecord.setConfirmStatus(1);
        receiveRecord.setReceiveTime(new Date());
        if (orderMapper.updateByExampleSelective(receiveRecord, receiveExample) == 0) {
            // 与前置校验同口径的兜底：并发下这一发没抢到（另一发已把它推到 3）⇒ 按「已不是待收货」拒绝
            Asserts.fail("该订单还未发货！");
        }
    }

    @Override
    public java.util.Map<String, Integer> statusCount() {
        UmsMember member = memberService.getCurrentMember();
        // 键的顺序与前端 tab 一致；缺档补 0（这里的 0 是"真的没单"，与 N-2 无评价回 null 是两种语义）
        java.util.Map<String, Integer> buckets = new java.util.LinkedHashMap<>();
        buckets.put("unpaid", 0);
        buckets.put("unshipped", 0);
        buckets.put("received", 0);
        buckets.put("done", 0);
        buckets.put("closed", 0);
        java.util.Map<Integer, String> keyByStatus = java.util.Map.of(
                0, "unpaid", 1, "unshipped", 2, "received", 3, "done", 4, "closed");
        int all = 0;
        for (com.dev.mall.portal.domain.OrderStatusCountRow row : portalOrderDao.countByStatus(member.getId())) {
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
     * 批239 · P-42（G-18）：C 端订单列表多一个按订单号筛的入参。
     * 会员归属仍只从登录态来（{@code getCurrentMember()}），keyword 只是**收窄自己那一堆单**。
     */
    @Override
    public CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize, String keyword) {
        UmsMember member = memberService.getCurrentMember();
        return listForMember(member.getId(), status, pageNum, pageSize, keyword);
    }

    /**
     * 按**显式会员 id** 列订单（A3 智能客服的只读口用）。
     *
     * <p>与 C 端 {@code list} 的差别**只有一处**：会员从参数来而不是从登录态来 —— 内部凭据通道
     * （mall-ai → portal）没有会员登录态，所以只能这样。行为（过滤、分页、明细装配）逐字相同。
     *
     * <p>🔴 本方法**自己不做授权**：它的保护是 `/internal/**` 那道内部凭据（D41）。调用方（mall-ai）
     * 必须用**票里解出来的** memberId 调它 —— ⛔ 绝不许把用户请求里的 member_id 直传到这里。
     */
    @Override
    public CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize) {
        return listForMember(memberId, status, pageNum, pageSize, null);
    }

    /**
     * 批239 · P-42（G-18）：带订单号筛选的那一条。四参版本只是 {@code keyword=null} 的别名 ⇒
     * 不传就跟改前逐字同行为（A3 内部口、H5、admin 侧都不必改）。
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
        // 批239：订单号筛选。LIKE 的两个通配符与转义符本身先转掉 ⇒ 用户输 "O2024%" 搜的是字面量，
        // 不会因输入里带 % 变成"整张表都算命中"（MySQL 默认转义符就是反斜杠，Example 的 Like 不带 ESCAPE 子句也能生效）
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
        for (OmsOrder omsOrder : orderList) {
            OmsOrderDetail orderDetail = new OmsOrderDetail();
            BeanUtil.copyProperties(omsOrder,orderDetail);
            List<OmsOrderItem> relatedItemList = orderItemList.stream().filter(item -> item.getOrderId().equals(orderDetail.getId())).collect(Collectors.toList());
            orderDetail.setOrderItemList(relatedItemList);
            orderDetailList.add(orderDetail);
        }
        resultPage.setList(orderDetailList);
        return resultPage;
    }

    @Override
    public OmsOrderDetail detail(Long orderId) {
        //顺带解决「订单不存在时返回字段全 null 的空明细还报成功」：checkOrderOwner 会把不存在判成失败
        checkOrderOwner(orderId);
        OmsOrder omsOrder = orderMapper.selectByPrimaryKey(orderId);
        OmsOrderItemExample example = new OmsOrderItemExample();
        example.createCriteria().andOrderIdEqualTo(orderId);
        List<OmsOrderItem> orderItemList = orderItemMapper.selectByExample(example);
        OmsOrderDetail orderDetail = new OmsOrderDetail();
        BeanUtil.copyProperties(omsOrder,orderDetail);
        orderDetail.setOrderItemList(orderItemList);
        return orderDetail;
    }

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
        // MO-D104-7b：转发补来源，其余逐字不动。🔴 事务边界仍由**接口**上那枚 @Transactional 决定
        // （M9 步骤 0 已实测：生效的是接口 `OmsPortalOrderService.java` 的注解，实现类这侧本来就没有）。
        paySuccessByOrderSn(orderSn, payType, com.dev.mall.portal.component.TradeEventRecorder.SOURCE_UNKNOWN);
    }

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
     * 批55 P-18 / P-18b：来源位的归一已抽到 {@link OrderSourceType#normalize}（普通下单与**秒杀建单**共用一份，
     * ⛔ 不再各写一套）。口径：null 保持历史值 1、脏值拒 —— 细节与 orderSn 的耦合见那一处。
     */

    /**
     * 生成18位订单编号:8位日期+2位平台号码+2位支付方式+6位以上自增id
     */
    private String generateOrderSn(OmsOrder order) {
        StringBuilder sb = new StringBuilder();
        String date = new SimpleDateFormat("yyyyMMdd").format(new Date());
        String key = REDIS_DATABASE+":"+ REDIS_KEY_ORDER_ID + date;
        Long increment = redisService.incr(key, 1);
        sb.append(date);
        sb.append(String.format("%02d", order.getSourceType()));
        sb.append(String.format("%02d", order.getPayType()));
        String incrementStr = increment.toString();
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
     * 下单核销：把该会员这张券模板下**第一张未使用**的券置为已使用，并挂上本单（P-36：会员侧「用在哪单」才有值）。
     *
     * <p>🔴 批337 起这个口子**只服务核销**。退券那半以前也走这里（{@code useStatus=0} 那一支按
     * （会员, 券模板, 已使用）取 {@code get(0)}），而同一模板领了两张（{@code per_limit>1}）挂在两张在途订单上时，
     * 取消 A 单会翻掉 **B 单** 那张券、A 单自己的那张还挂着「已使用」⇒ B 单那笔折扣于是可以被再花一次。
     * 退券现在走 {@link #returnCouponByOrder}。核销这一支不受那个歧义影响：两张未使用里挑哪张都对、挑中即挂单，
     * 所以「取 get(0)」在这里是合法实现，⛔ 别顺手"优化"掉。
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
     * 取消 / 超时退券：按 **order_id** 精确归还（{@code dao/PortalCouponDao.xml} 的 returnUsedCouponByOrder，
     * 与退款那支同一份 SQL ⇒ {@code use_status} 一变重复调用即 0 行，天然幂等）。
     * 把 {@code order_id}/{@code order_sn} 清回 NULL 也在那句里做（P-36 同一口径：Java 侧的 Selective 写不进 NULL）。
     * 0 行不是异常：这张单本来就没用券，或已经退过。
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
     * 计算订单应付金额
     *
     * <p>P-25 的第二条（负数闸）。为什么必须在<b>这一处</b>：它是试算与下单共用的唯一收口
     * （{@link #calcAmountOf} 只在这里给 {@code payAmount} 赋值，{@code /order/calcAmount} 与
     * {@code generateOrder} 都从那里过），在它下游再判就等于把同一件事写两遍。
     *
     * <p>负数为什么真能出来（两条独立事实，09-26 现读）：
     * ① 券的<b>使用门槛是有的</b>，但它是 {@code sms_coupon.min_point}，比在
     * {@code UmsMemberCouponServiceImpl.listCart:118-151}（{@code totalAmount.subtract(minPoint) >= 0}），
     * 管的是"够不够资格用这张券"；<b>没有任何一处管"减完之后不许是负数"</b> ⇒
     * 一张 {@code min_point=0}（无门槛）而面额高于本单总额的券，式子直接走到负的那一侧。
     * ② 改前 {@code totalAmount} 还能被客户端压小（第一条，已在 {@code OmsCartItemServiceImpl} 修），
     * 于是 {@code 04} 里那条 {@code totalAmount=0.01 / payAmount=-199.99} 的读数一路畅通。
     * 第一条堵住②之后，负数只剩①这一种因 ⇒ 这里按异常报出去，而不是把一张负额订单写进库
     * （那会让后面每一步对账都对着一个不可能的数）。
     *
     * <p>🔴 本闸只保证"负金额的单子出不了这道门"。两件事没在这里顺手改：无门槛券该不该在试算阶段就判不可用
     * （以及文案）、{@code listCart} 那三处比较用的 {@code .intValue()} 会把小数截掉（20.6 与 20.5 比成相等），
     * 两条都已另登缺口。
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
     * 计算订单优惠券金额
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
     * 获取可用积分抵扣金额
     *
     * @param useIntegration 使用的积分数量
     * @param totalAmount    订单总金额
     * @param currentMember  使用的用户
     * @param hasCoupon      是否已经使用优惠券
     */
    /**
     * 批338 · 积分可用性的第一条判定（见 {@code getUseIntegrationAmount} 里的注释）。
     * 入参缺失或持有列为 NULL 都归「不够」⇒ 上层回"积分不可用"这句业务提示，⛔ 不许长成 NPE/500。
     */
    static boolean hasEnoughIntegration(Integer useIntegration, Integer heldIntegration) {
        if (useIntegration == null) {
            return false;
        }
        return useIntegration <= (heldIntegration == null ? 0 : heldIntegration);
    }

    private BigDecimal getUseIntegrationAmount(Integer useIntegration, BigDecimal totalAmount, UmsMember currentMember, boolean hasCoupon) {
        BigDecimal zeroAmount = new BigDecimal(0);
        //判断用户是否有这么多积分
        // 🔴 批338 · 持有积分按 0 计：`ums_member.integration` 是 `int NULL DEFAULT NULL`（document/sql/mall.sql:2728），
        //   而 register 只写 username/phone/password/createTime/status（UmsMemberServiceImpl:195-205）⇒ 改前这句
        //   useIntegration.compareTo(null) 直接 NPE，症状是**新注册会员一勾积分就 500**。同方法 :209 那处
        //   「null 就当 0」的保护发生在**算完钱之后**，救不了这里。
        //   🔴 现库读数（2026-10-13 18:0x，本机 cm-mysql 的 mall 库）：46 个会员里 **34 个 integration IS NULL**
        //   ⇒ 这一条不是潜在形状，是**活体故障**（占七成的会员走到就用不了）。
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
     * 对优惠券优惠进行处理
     *
     * @param orderItemList       order_item列表
     * @param couponHistoryDetail 可用优惠券详情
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
     * 对每个下单商品进行优惠券金额分摊的计算
     *
     * @param orderItemList 可用优惠券的下单商品商品
     */
    private void calcPerCouponAmount(List<OmsOrderItem> orderItemList, SmsCoupon coupon) {
        BigDecimal totalAmount = calcTotalAmount(orderItemList);
        // 批154：券优惠总额按「有没有折扣位」分岔（满减那条逐字不变）
        BigDecimal benefit = couponBenefit(totalAmount, coupon);
        for (OmsOrderItem orderItem : orderItemList) {
            //(商品价格/可用商品总价)*券优惠总额；总价为 0 时不分摊，否则除零会抛 ArithmeticException
            BigDecimal couponAmount = totalAmount.compareTo(BigDecimal.ZERO) == 0 ? new BigDecimal(0)
                    : orderItem.getProductPrice().divide(totalAmount, 3, RoundingMode.HALF_EVEN).multiply(benefit);
            orderItem.setCouponAmount(couponAmount);
        }
    }

    /**
     * 券能减多少（批154 分岔；口径唯一落点 = {@code docs/backend/ai-marketing-discount-change-order.md} §2 口径 1）。
     *
     * <ul>
     *   <li><b>满减券</b>（{@code discount == null}）⇒ {@code amount} —— 与改前**逐字相同**；
     *       两个都为 null（旧脏数据）⇒ 0，⛔ 不抛（改前这里会 NPE，是顺手收掉的边界）。</li>
     *   <li><b>折扣券</b>（{@code discount != null}）⇒ {@code 可用商品总价 × (1 − discount/10)}，
     *       {@code discount} 是「折」：{@code 8.50} = 八五折 ⇒ 减 15%。定标 2 位、**HALF_EVEN**
     *       （与上面比例那一步同一舍入口径）。界 {@code 1.00~9.90} 由落库侧（admin 的 builder）保证，
     *       这里只做算术 ⇒ 取值域内 {@code 0.01 ≤ 系数 ≤ 0.90}，优惠**永不超总价**。</li>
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
     * 获取与优惠券有关系的下单商品
     *
     * @param couponHistoryDetail 优惠券详情
     * @param orderItemList       下单商品
     * @param type                使用关系类型：0->相关分类；1->指定商品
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
     * 获取该用户可以使用的优惠券
     *
     * @param cartPromotionItemList 购物车优惠列表
     * @param couponId              使用优惠券id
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
     * 锁定下单商品的所有库存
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
            if (cartPromotionItem.getRealStock()==null //判断真实库存是否为空
                    ||cartPromotionItem.getRealStock() <= 0 //判断真实库存是否小于0
                    || cartPromotionItem.getRealStock() < cartPromotionItem.getQuantity()) //判断真实库存是否小于下单的数量
            {
                return false;
            }
        }
        return true;
    }

    /**
     * 计算购物车中商品的价格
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
