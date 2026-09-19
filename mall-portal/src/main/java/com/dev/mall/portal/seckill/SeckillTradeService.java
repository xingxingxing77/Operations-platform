package com.dev.mall.portal.seckill;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.portal.service.UmsMemberReceiveAddressService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.seckill.dto.SeckillGoods;
import com.dev.mall.portal.seckill.dto.SeckillGrabResult;
import com.dev.mall.portal.seckill.dto.SeckillMine;
import com.dev.mall.portal.seckill.dto.SeckillPassResult;
import com.dev.mall.portal.seckill.dto.SeckillPurchase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Date;
import java.util.UUID;

/**
 * 秒杀下单编排：通行证、原子抢注、建单、超时取消。
 * 认证交给网关，业务侧只从会员登录态取 memberId，不自建鉴权。
 */
@Service
public class SeckillTradeService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillTradeService.class);

    @Autowired
    private SeckillProperties properties;
    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private SeckillDao seckillDao;
    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillGrabScript grabScript;
    @Autowired
    private SeckillOrderWriter orderWriter;
    @Autowired
    private SeckillCancelSender cancelSender;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private UmsMemberReceiveAddressService memberReceiveAddressService;
    @Autowired
    private OmsOrderMapper orderMapper;

    public SeckillPassResult issuePass(Long memberId, Long seckillGoodsId) {
        SeckillPassResult result = new SeckillPassResult();
        SeckillGoods goods = seckillDao.selectGoods(seckillGoodsId);
        if (!SeckillSessionService.isSellable(goods)) {
            result.setMessage("秒杀商品不存在或未配置完成");
            return result;
        }
        SeckillWindow window = sessionService.window(goods.getSessionId());
        if (window == null) {
            result.setMessage("秒杀场次不存在");
            return result;
        }
        Date now = new Date();
        String current = window.hms(now);
        if (current.compareTo(window.getEndHms()) > 0) {
            result.setMessage("本场秒杀已结束");
            return result;
        }
        boolean aheadOfStart = current.compareTo(window.getStartHms()) < 0;
        if (aheadOfStart && !window.inLeadWindow(now, properties.getPassLeadMinutes())) {
            result.setMessage("仅在开场前 " + properties.getPassLeadMinutes() + " 分钟内可领取通行证");
            return result;
        }
        String passKey = seckillKeys.pass(goods.getSessionId(), goods.getProductId(), memberId);
        String pass = UUID.randomUUID().toString().replace("-", "");
        redisTemplate.opsForValue().set(passKey, pass, Duration.ofSeconds(properties.getPassTtlSeconds()));
        sessionService.ensureStock(goods, window);
        result.setExpireSeconds(properties.getPassTtlSeconds());
        result.setPass(pass);
        result.setMessage("通行证已发放");
        return result;
    }

    public SeckillGrabResult grab(Long memberId, Long seckillGoodsId, Integer quantity,
                                  Long addressId, Integer payType, String idempotencyKey) {
        if (!properties.isEnabled()) {
            return failed("秒杀未开启");
        }
        SeckillGoods goods = seckillDao.selectGoods(seckillGoodsId);
        if (!SeckillSessionService.isSellable(goods)) {
            return failed("秒杀商品不存在或未配置完成");
        }
        SeckillWindow window = sessionService.window(goods.getSessionId());
        if (window == null) {
            return failed("秒杀场次不存在");
        }
        Date now = new Date();
        String current = window.hms(now);
        if (current.compareTo(window.getStartHms()) < 0) {
            return result("NOT_STARTED", -4, "本场尚未开始");
        }
        if (current.compareTo(window.getEndHms()) > 0) {
            return result("ENDED", -4, "本场秒杀已结束");
        }
        if (quantity == null || quantity < 1 || quantity > properties.getMaxQuantityPerOrder()
                || quantity > goods.getFlashPromotionLimit()) {
            return failed("购买数量非法，本场每人限购 " + goods.getFlashPromotionLimit() + " 件");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            return failed("缺少幂等键");
        }
        UmsMember member = memberService.getById(memberId);
        if (member == null) {
            return failed("会员不存在");
        }
        // B8：幂等键命中别人已用过的记录时不能返回他人订单，直接按新请求继续走唯一索引判定
        SeckillPurchase existing = seckillDao.selectPurchase(memberId, goods.getSessionId(), goods.getProductId());
        if (existing != null && memberId.equals(existing.getMemberId())) {
            return limited(existing);
        }
        UmsMemberReceiveAddress address = memberReceiveAddressService.getItem(addressId);
        if (address == null) {
            return failed("收货地址不存在或不属于当前会员");
        }

        String stockKey = seckillKeys.stock(goods.getSessionId(), goods.getProductId());
        String passKey = seckillKeys.pass(goods.getSessionId(), goods.getProductId(), memberId);
        String boughtKey = seckillKeys.bought(goods.getSessionId(), goods.getProductId());
        int stockBefore = sessionService.ensureStock(goods, window);
        long lua = grabScript.grab(redisTemplate, stockKey, passKey, boughtKey,
                quantity, String.valueOf(memberId), goods.getFlashPromotionLimit());
        if (lua != SeckillGrabScript.OK) {
            return fromLua(lua, stockBefore);
        }

        SeckillPurchase purchase;
        try {
            purchase = orderWriter.place(member, address, goods, quantity, payType, idempotencyKey);
        } catch (DuplicateKeyException e) {
            grabScript.rollback(redisTemplate, stockKey, boughtKey, String.valueOf(memberId), quantity);
            return result("LIMITED", -3, "本场已参与过");
        } catch (SeckillOrderWriter.StockUnavailableException e) {
            grabScript.rollback(redisTemplate, stockKey, boughtKey, String.valueOf(memberId), quantity);
            return result("SOLD_OUT", -1, "本场已抢完");
        } catch (RuntimeException e) {
            grabScript.rollback(redisTemplate, stockKey, boughtKey, String.valueOf(memberId), quantity);
            LOGGER.error("秒杀建单失败，已回退 Redis 侧扣减 memberId:{} goodsId:{}", memberId, seckillGoodsId, e);
            return failed("下单失败，请重试");
        }

        cacheOrder(goods, memberId, purchase);
        sendCancelMessage(memberId, goods, quantity, purchase);
        SeckillGrabResult result = result("SUCCESS", 1, "抢购成功");
        result.setOrderId(purchase.getOrderId());
        result.setOrderSn(purchase.getOrderSn());
        result.setRemainStock(sessionService.readStock(stockKey));
        return result;
    }

    /**
     * B3/B3n：先 O(1) 查 bought Hash 判「参与过」，命中后仍必须读 DB 才能给 orderStatus。
     * Hash 真但订单还没落库是同步建单的反向窗口，此时返回 IN_FLIGHT 让前端退避重读。
     */
    public SeckillMine mine(Long memberId, Long seckillGoodsId) {
        SeckillMine mine = new SeckillMine();
        SeckillGoods goods = seckillDao.selectGoods(seckillGoodsId);
        if (goods == null) {
            mine.setStatus("NONE");
            return mine;
        }
        boolean joined = Boolean.TRUE.equals(redisTemplate.opsForHash()
                .hasKey(seckillKeys.bought(goods.getSessionId(), goods.getProductId()), String.valueOf(memberId)));
        if (!joined) {
            mine.setStatus("NONE");
            return mine;
        }
        SeckillPurchase purchase = seckillDao.selectPurchase(memberId, goods.getSessionId(), goods.getProductId());
        if (purchase == null || purchase.getOrderId() == null) {
            mine.setStatus("IN_FLIGHT");
            return mine;
        }
        OmsOrder order = orderMapper.selectByPrimaryKey(purchase.getOrderId());
        if (order == null) {
            mine.setStatus("IN_FLIGHT");
            return mine;
        }
        mine.setOrderId(order.getId());
        mine.setOrderSn(order.getOrderSn());
        int orderStatus = order.getStatus() == null ? -1 : order.getStatus();
        if (orderStatus == 4) {
            mine.setStatus("CANCELLED");
            mine.setOrderStatus("CANCELLED");
            return mine;
        }
        mine.setStatus("ORDERED");
        if (orderStatus == 0) {
            mine.setOrderStatus("UNPAID");
            if (order.getCreateTime() != null) {
                mine.setPayDeadline(order.getCreateTime().getTime() + properties.getOrderOvertimeMs());
            }
        } else {
            mine.setOrderStatus("PAID");
        }
        return mine;
    }

    /**
     * 超时取消消费端。坐标全部取自消息体，绝不回读请求上下文（B9 四条语义写死在这里）
     */
    public boolean handleTimeoutCancel(SeckillCancelMessage message) {
        if (message == null || message.getOrderId() == null || message.getMemberId() == null) {
            return false;
        }
        OmsOrder order = orderMapper.selectByPrimaryKey(message.getOrderId());
        if (order == null || !message.getMemberId().equals(order.getMemberId())) {
            LOGGER.warn("秒杀取消消息归属异常，忽略 orderId:{} memberId:{}", message.getOrderId(), message.getMemberId());
            return false;
        }
        if (order.getStatus() == null || order.getStatus() != 0) {
            return false;
        }
        if (seckillDao.markCancelled(message.getIdempotencyKey()) == 0) {
            LOGGER.info("秒杀取消已处理过，直接确认 idempotencyKey:{}", message.getIdempotencyKey());
            return false;
        }
        if (seckillDao.cancelSeckillOrder(order.getId()) == 0) {
            LOGGER.info("订单状态已变更，无需取消 orderId:{}", order.getId());
            return false;
        }
        SeckillPurchase purchase = seckillDao.selectPurchaseByOrder(order.getId());
        if (purchase != null) {
            // ④ 归还 DB 侧占用
            seckillDao.releaseSeckillStock(purchase.getProductSkuId(), purchase.getQuantity());
        }
        // ① Redis 可售量回补；② bought Hash 保留（限购额度不返还）；③ 删订单缓存
        redisTemplate.opsForValue().increment(
                seckillKeys.stock(message.getSessionId(), message.getProductId()), message.getQuantity());
        redisTemplate.delete(seckillKeys.order(message.getSessionId(), message.getProductId(), message.getMemberId()));
        LOGGER.info("秒杀订单超时已取消 orderId:{} orderSn:{}", order.getId(), order.getOrderSn());
        return true;
    }

    private void cacheOrder(SeckillGoods goods, Long memberId, SeckillPurchase purchase) {
        SeckillMine cache = new SeckillMine();
        cache.setStatus("ORDERED");
        cache.setOrderStatus("UNPAID");
        cache.setOrderId(purchase.getOrderId());
        cache.setOrderSn(purchase.getOrderSn());
        cache.setPayDeadline(System.currentTimeMillis() + properties.getOrderOvertimeMs());
        sessionService.writeOrderCache(goods, memberId, cache);
    }

    private void sendCancelMessage(Long memberId, SeckillGoods goods, int quantity, SeckillPurchase purchase) {
        SeckillCancelMessage message = new SeckillCancelMessage();
        message.setOrderId(purchase.getOrderId());
        message.setOrderSn(purchase.getOrderSn());
        message.setMemberId(memberId);
        message.setSessionId(goods.getSessionId());
        message.setProductId(goods.getProductId());
        message.setQuantity(quantity);
        message.setIdempotencyKey(purchase.getIdempotencyKey());
        message.setCreatedAt(System.currentTimeMillis());
        try {
            cancelSender.sendDelayCancel(message, properties.getOrderOvertimeMs());
        } catch (Exception e) {
            LOGGER.error("秒杀延迟取消消息发送失败，订单保持待付款由校对兜底 orderId:{}", purchase.getOrderId(), e);
        }
    }

    private SeckillGrabResult fromLua(long lua, int stockBefore) {
        if (lua == SeckillGrabScript.NO_PASS) {
            return result("NO_PASS", (int) lua, "抢购资格缺失或已使用，请重新领取");
        }
        if (lua == SeckillGrabScript.OVER_LIMIT) {
            return result("LIMITED", (int) lua, "已达本场限购数量");
        }
        return result(stockBefore <= 0 ? "SOLD_OUT" : "FAILED", (int) lua,
                stockBefore <= 0 ? "本场已抢完" : "库存不足，请稍后再试");
    }

    private SeckillGrabResult limited(SeckillPurchase existing) {
        SeckillGrabResult result = result("LIMITED", -3, "本场已参与过");
        result.setOrderId(existing.getOrderId());
        result.setOrderSn(existing.getOrderSn());
        return result;
    }

    private SeckillGrabResult result(String status, Integer errorCode, String message) {
        SeckillGrabResult result = new SeckillGrabResult();
        result.setStatus(status);
        result.setErrorCode(errorCode);
        result.setMessage(message);
        return result;
    }

    private SeckillGrabResult failed(String message) {
        return result("FAILED", -5, message);
    }
}
