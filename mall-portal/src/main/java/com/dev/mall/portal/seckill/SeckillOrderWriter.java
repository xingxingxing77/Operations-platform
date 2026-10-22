package com.dev.mall.portal.seckill;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderSettingMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsOrderSetting;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.common.service.RedisService;
import com.dev.mall.portal.dao.PortalOrderItemDao;
import com.dev.mall.portal.seckill.dto.SeckillGoods;
import com.dev.mall.portal.seckill.dto.SeckillPurchase;
import com.dev.mall.portal.util.OrderSourceType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;

/**
 * 秒杀建单的数据库事务边界：购买记录、库存占用、订单与明细要么全成，要么全回滚。
 * Redis 不在这个事务内，回滚后由调用方按补偿矩阵回退。
 */
@Service
public class SeckillOrderWriter {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(SeckillOrderWriter.class);
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    @Autowired
    private SeckillDao seckillDao;
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private PortalOrderItemDao orderItemDao;
    @Autowired
    private OmsOrderSettingMapper orderSettingMapper;
    @Autowired
    private RedisService redisService;
    @Value("${redis.database}")
    private String redisDatabase;
    @Value("${redis.key.orderId}")
    private String redisKeyOrderId;

    public static class StockUnavailableException extends RuntimeException {
        public StockUnavailableException() {
            super("秒杀库存不足");
        }
    }

    /**
     * 超时取消的 DB 侧全部效果放在一个事务里：幂等标记、关单、归还占用要么全成要么全无。
     * 否则进程在标记之后崩溃，重投会被幂等闸门挡掉，订单永远卡在待付款且 lock_stock 不归还。
     *
     * @return 被取消的购买记录；null 表示无需处理（已取消/非本人/已支付/重复投递）
     */
    @Transactional
    public SeckillPurchase applyTimeoutCancel(SeckillCancelMessage message) {
        OmsOrder order = orderMapper.selectByPrimaryKey(message.getOrderId());
        if (order == null || !message.getMemberId().equals(order.getMemberId())) {
            LOGGER.warn("秒杀取消消息归属异常，忽略 orderId:{} memberId:{}", message.getOrderId(), message.getMemberId());
            return null;
        }
        if (order.getStatus() == null || order.getStatus() != 0) {
            return null;
        }
        if (seckillDao.markCancelled(message.getMemberId(), message.getIdempotencyKey()) == 0) {
            LOGGER.info("秒杀取消已处理过，直接确认 idempotencyKey:{}", message.getIdempotencyKey());
            return null;
        }
        if (seckillDao.cancelSeckillOrder(order.getId()) == 0) {
            // 抛异常回滚 cancelled 标记，让重投仍有机会关单
            throw new IllegalStateException("订单状态并发变更，回滚取消标记 orderId=" + order.getId());
        }
        SeckillPurchase purchase = seckillDao.selectPurchaseByOrder(order.getId());
        if (purchase != null && seckillDao.releaseSeckillStock(purchase.getProductSkuId(), purchase.getQuantity()) == 0) {
            // 库存归还的守卫条件是 lock_stock >= qty，0 行说明要归还的量根本不在这行上。与上面订单状态
            // 并发变更那一档不同（抛异常回滚后消息重投还有机会成功），这里只记错误日志不抛：
            // 本方法跑在 MQ 消费线程上且取消队列没有死信队列，抛出去会让这条消息被无限重投成热循环；
            // 账面偏差交给 lock_stock 对账处理。
            LOGGER.error("秒杀库存回退被守卫挡住，不重试 orderId:{} skuId:{} qty:{}", order.getId(),
                    purchase.getProductSkuId(), purchase.getQuantity());
        }
        return purchase;
    }

    /**
     * 秒杀下单落库：购买记录、库存占用、订单与明细写入同一个事务。
     * 库存不足时抛 {@link StockUnavailableException}，由调用方负责回退 Redis 侧状态。
     */
    @Transactional
    public SeckillPurchase place(UmsMember member, UmsMemberReceiveAddress address, SeckillGoods goods,
                                 int quantity, Integer payType, String idempotencyKey, Integer sourceType) {
        SeckillPurchase purchase = new SeckillPurchase();
        purchase.setMemberId(member.getId());
        purchase.setSessionId(goods.getSessionId());
        purchase.setProductId(goods.getProductId());
        purchase.setProductSkuId(goods.getProductSkuId());
        purchase.setQuantity(quantity);
        purchase.setIdempotencyKey(idempotencyKey);
        seckillDao.insertPurchase(purchase);

        if (seckillDao.lockSeckillStock(goods.getProductSkuId(), quantity) == 0) {
            throw new StockUnavailableException();
        }

        OmsOrder order = buildOrder(member, address, goods, quantity, payType, sourceType);
        orderMapper.insert(order);
        orderItemDao.insertList(List.of(buildItem(order, goods, quantity)));
        seckillDao.bindPurchaseOrder(purchase.getId(), order.getId(), order.getOrderSn());
        purchase.setOrderId(order.getId());
        purchase.setOrderSn(order.getOrderSn());
        return purchase;
    }

    private OmsOrder buildOrder(UmsMember member, UmsMemberReceiveAddress address, SeckillGoods goods,
                                int quantity, Integer payType, Integer sourceType) {
        BigDecimal total = goods.getFlashPromotionPrice().multiply(BigDecimal.valueOf(quantity));
        OmsOrder order = new OmsOrder();
        order.setMemberId(member.getId());
        order.setMemberUsername(member.getUsername());
        order.setCreateTime(new Date());
        order.setPayType(payType == null ? 0 : payType);
        //订单来源：0->PC订单；1->app订单。以前这里写死 1，PC/H5 抢到的单在库里一律被标成 app，
        // 后台按「来源」筛选永远查不出秒杀 PC 单。现在与普通下单共用同一份规则：
        // 来源走 body 可选入参，不传保持历史默认 1，取值由 OrderSourceType.normalize 统一校验。
        order.setSourceType(OrderSourceType.normalize(sourceType));
        order.setStatus(0);
        order.setOrderType(1);
        order.setTotalAmount(total);
        order.setPayAmount(total);
        order.setFreightAmount(ZERO);
        order.setDiscountAmount(ZERO);
        order.setCouponAmount(ZERO);
        order.setPromotionAmount(goods.getPrice().subtract(goods.getFlashPromotionPrice()).multiply(BigDecimal.valueOf(quantity)));
        order.setPromotionInfo("秒杀");
        order.setIntegration(0);
        order.setIntegrationAmount(ZERO);
        order.setConfirmStatus(0);
        order.setDeleteStatus(0);
        order.setReceiverName(address.getName());
        order.setReceiverPhone(address.getPhoneNumber());
        order.setReceiverPostCode(address.getPostCode());
        order.setReceiverProvince(address.getProvince());
        order.setReceiverCity(address.getCity());
        order.setReceiverRegion(address.getRegion());
        order.setReceiverDetailAddress(address.getDetailAddress());
        OmsOrderSetting setting = orderSettingMapper.selectByPrimaryKey(1L);
        if (setting != null) {
            order.setAutoConfirmDay(setting.getConfirmOvertime());
        }
        order.setOrderSn(generateOrderSn(order));
        return order;
    }

    private OmsOrderItem buildItem(OmsOrder order, SeckillGoods goods, int quantity) {
        OmsOrderItem item = new OmsOrderItem();
        item.setOrderId(order.getId());
        item.setOrderSn(order.getOrderSn());
        item.setProductId(goods.getProductId());
        item.setProductSkuId(goods.getProductSkuId());
        item.setProductSkuCode(goods.getProductSkuCode());
        item.setProductCategoryId(goods.getProductCategoryId());
        item.setProductName(goods.getProductName());
        item.setProductPic(goods.getPic());
        item.setProductPrice(goods.getFlashPromotionPrice());
        item.setProductQuantity(quantity);
        item.setPromotionName("秒杀");
        item.setPromotionAmount(order.getPromotionAmount());
        item.setCouponAmount(ZERO);
        item.setIntegrationAmount(ZERO);
        item.setRealAmount(order.getTotalAmount());
        return item;
    }

    /** 生成订单号：日期 + 两位来源类型 + 两位支付类型 + Redis 自增序号（不足 6 位左补零）。 */
    private String generateOrderSn(OmsOrder order) {
        String date = new SimpleDateFormat("yyyyMMdd").format(new Date());
        Long increment = redisService.incr(redisDatabase + ":" + redisKeyOrderId + date, 1);
        String sequence = increment == null ? "1" : increment.toString();
        StringBuilder sb = new StringBuilder(date);
        sb.append(String.format("%02d", order.getSourceType()));
        sb.append(String.format("%02d", order.getPayType()));
        sb.append(sequence.length() <= 6 ? String.format("%06d", Long.parseLong(sequence)) : sequence);
        return sb.toString();
    }
}
