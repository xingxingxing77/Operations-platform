package com.dev.mall.portal.seckill;

import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.portal.service.UmsMemberReceiveAddressService;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.risk.RiskEventRecorder;
import com.dev.mall.portal.risk.RiskRuleEngine;
import com.dev.mall.portal.seckill.dto.SeckillGoods;
import com.dev.mall.portal.seckill.dto.SeckillGrabResult;
import com.dev.mall.portal.seckill.dto.SeckillMine;
import com.dev.mall.portal.seckill.dto.SeckillPassResult;
import com.dev.mall.portal.seckill.dto.SeckillPurchase;
import com.dev.mall.portal.util.OrderSourceType;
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
    /** 场次行已被删掉时的回补 TTL：够校对跑一轮，又不会留下长期键 */
    private static final long REPLENISH_FALLBACK_TTL_SECONDS = 600L;

    @Autowired
    private SeckillProperties properties;
    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private SeckillDao seckillDao;
    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillQuotaCas quotaCas;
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
    /** L1b 秒杀链事实：与普通下单共用同一张 ops_trade_fact，flow_kind=seckill 区分。 */
    @Autowired
    private com.dev.mall.portal.component.TradeFactRecorder tradeFactRecorder;
    @Autowired
    private RiskEventRecorder riskEventRecorder;

    public SeckillPassResult issuePass(Long memberId, Long seckillGoodsId) {
        SeckillPassResult result = new SeckillPassResult();
        if (memberId == null) {
            // 绕过网关直连本服务时拿不到会员态；不给它拼出 memberId=null 的共享键
            result.setMessage("请先登录后再领取抢购资格");
            return result;
        }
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
        String status = window.statusAt(now);
        if ("ENDED".equals(status)) {
            result.setMessage("本场秒杀已结束");
            return result;
        }
        if ("NOT_STARTED".equals(status) && !window.inLeadWindow(now, properties.getPassLeadMinutes())) {
            result.setMessage("仅在开场前 " + properties.getPassLeadMinutes() + " 分钟内可领取通行证");
            return result;
        }
        String passKey = seckillKeys.pass(goods.getSessionId(), goods.getProductId(), memberId);
        // 值本身从不参与校验（Lua 只做 EXISTS + GETDEL），所以不外发；外发会让人误以为它是可出示的凭证
        redisTemplate.opsForValue().set(passKey, UUID.randomUUID().toString().replace("-", ""),
                Duration.ofSeconds(properties.getPassTtlSeconds()));
        sessionService.ensureStock(goods, window);
        result.setExpireSeconds(properties.getPassTtlSeconds());
        result.setMessage("抢购资格已登记");
        return result;
    }

    public SeckillGrabResult grab(Long memberId, Long seckillGoodsId, Integer quantity,
                                  Long addressId, Integer payType, String idempotencyKey, Integer sourceType) {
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
        String status = window.statusAt(now);
        if ("NOT_STARTED".equals(status)) {
            return result("NOT_STARTED", -4, "本场尚未开始");
        }
        if ("ENDED".equals(status)) {
            return result("ENDED", -4, "本场秒杀已结束");
        }
        if (quantity == null || quantity < 1 || quantity > properties.getMaxQuantityPerOrder()
                || quantity > goods.getFlashPromotionLimit()) {
            return failed("购买数量非法，本场每人限购 " + goods.getFlashPromotionLimit() + " 件");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 64) {
            return failed("缺少幂等键");
        }
        // 来源位必须在这里归一化（脏值当场抛），且守卫要排在任何写之前：
        // 拖到 buildOrder 就已经在 Redis 配额 CAS 与 purchase 落库之后了。
        // 归一化实现与普通下单共用同一份 OrderSourceType；写侧那一处保留自校验，两处都只调它。
        OrderSourceType.normalize(sourceType);
        if (memberId == null) {
            return failed("请先登录后再参与本场秒杀");
        }
        UmsMember member = memberService.getById(memberId);
        if (member == null) {
            return failed("会员不存在");
        }
        // 本地风控规则引擎，位置在入参校验与会员态校验之后、任何业务查询（幂等/地址）与 Redis 配额 CAS 之前：
        // ① 不该下单的人越早拦越省——拦在这里，连"有没有下过单""地址存不存在"都不用查；
        // ② 绝不能拖到建单：那时 Lua 的 GETDEL 已经把通行证消费掉了，再拦就说不清了。
        // 引擎是纯函数（不查库/不联网/不调模型）；命中才写一条 ums_risk_event 记录。
        RiskRuleEngine.Verdict verdict = RiskRuleEngine.evaluate(
                new RiskRuleEngine.Context(member, idempotencyKey));
        if (verdict.hit()) {
            riskEventRecorder.recordSeckill(memberId, goods.getProductId(), verdict);
        }
        if (verdict.blocked()) {
            return failed("操作被风控拦截，请稍后再试");
        }
        // 幂等键命中别人已用过的记录时不能返回他人订单，直接按新请求继续走唯一索引判定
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
        int cap = goods.getFlashPromotionCount();
        long ttlSeconds = sessionService.stockTtl(window).getSeconds();
        int stockBefore = sessionService.ensureStock(goods, window);
        long lua = quotaCas.grab(redisTemplate, stockKey, passKey, boughtKey,
                quantity, String.valueOf(memberId), goods.getFlashPromotionLimit(), cap, ttlSeconds);
        if (lua != SeckillQuotaCas.OK) {
            return fromLua(lua, stockBefore);
        }

        SeckillPurchase purchase;
        try {
            purchase = orderWriter.place(member, address, goods, quantity, payType, idempotencyKey, sourceType);
        } catch (DuplicateKeyException e) {
            compensate(stockKey, passKey, boughtKey, memberId, quantity, cap, ttlSeconds);
            return result("LIMITED", -3, "本场已参与过");
        } catch (SeckillOrderWriter.StockUnavailableException e) {
            compensate(stockKey, passKey, boughtKey, memberId, quantity, cap, ttlSeconds);
            return result("SOLD_OUT", -1, "本场已抢完");
        } catch (RuntimeException e) {
            compensate(stockKey, passKey, boughtKey, memberId, quantity, cap, ttlSeconds);
            LOGGER.error("秒杀建单失败，已回退 Redis 侧扣减 memberId:{} goodsId:{}", memberId, seckillGoodsId, e);
            return failed("下单失败，请重试");
        }

        cacheOrder(goods, memberId, purchase);
        sendCancelMessage(memberId, goods, quantity, purchase);
        if (tradeFactRecorder.isEnabled()) {
            String correlation = idempotencyKey;
            java.util.Date occurredAt = new java.util.Date();
            tradeFactRecorder.recordOrderStage("submit",
                    com.dev.mall.portal.component.TradeFactRecorder.FLOW_SECKILL,
                    purchase.getOrderId(), purchase.getOrderSn(), correlation,
                    com.dev.mall.portal.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                    com.dev.mall.portal.component.TradeFactRecorder.SOURCE_SECKILL_GRAB,
                    com.dev.mall.portal.component.TradeFactRecorder.payload(
                            "seckill_goods_id", seckillGoodsId,
                            "session_id", goods.getSessionId(),
                            "product_id", goods.getProductId(),
                            "quantity", quantity));
            tradeFactRecorder.record("stock_reserve",
                    com.dev.mall.portal.component.TradeFactRecorder.FLOW_SECKILL,
                    "order", purchase.getOrderId(), purchase.getOrderId(), purchase.getOrderSn(),
                    "seckill-stock:" + goods.getSessionId() + ":" + goods.getProductId(),
                    com.dev.mall.portal.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                    com.dev.mall.portal.component.TradeFactRecorder.SOURCE_SECKILL_GRAB,
                    "seckill-stock:" + goods.getSessionId() + ":" + goods.getProductId(),
                    com.dev.mall.portal.component.TradeFactRecorder.payload(
                            "quantity", quantity,
                            "redis_remaining", sessionService.readStock(stockKey)));
            tradeFactRecorder.recordOrderStage("coupon_hold",
                    com.dev.mall.portal.component.TradeFactRecorder.FLOW_SECKILL,
                    purchase.getOrderId(), purchase.getOrderSn(), correlation,
                    com.dev.mall.portal.component.TradeFactRecorder.STATE_NOT_APPLICABLE, occurredAt,
                    com.dev.mall.portal.component.TradeFactRecorder.SOURCE_SECKILL_GRAB,
                    com.dev.mall.portal.component.TradeFactRecorder.payload("reason", "seckill-no-coupon"));
        }
        SeckillGrabResult result = result("SUCCESS", 1, "抢购成功");
        result.setOrderId(purchase.getOrderId());
        result.setOrderSn(purchase.getOrderSn());
        result.setRemainStock(sessionService.readStock(stockKey));
        return result;
    }

    /**
     * 先 O(1) 查 bought Hash 判断是否参与过，命中后仍必须读 DB 才能给 orderStatus。
     * Hash 命中但订单还没落库是同步建单的中间窗口，此时返回 IN_FLIGHT 让前端退避重读。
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
     * 超时取消消费端。DB 三步（幂等标记、关单、归还占用）在一个事务里，
     * Redis 回补与删缓存放在事务提交之后；这段崩溃残留由 reconcile 按差值校正。
     */
    public boolean handleTimeoutCancel(SeckillCancelMessage message) {
        if (message == null || message.getOrderId() == null || message.getMemberId() == null) {
            return false;
        }
        SeckillPurchase purchase = orderWriter.applyTimeoutCancel(message);
        if (purchase == null) {
            return false;
        }
        // ① 可售量回补（与扣减同一把 CAS）；② bought Hash 退还限购件数（超时取消后可重买，
        //    可用 seckill.return-quota-on-timeout-cancel=false 关闭该行为）；③ 删订单缓存
        replenishAfterCancel(message);
        redisTemplate.delete(seckillKeys.order(message.getSessionId(), message.getProductId(), message.getMemberId()));
        if (tradeFactRecorder.isEnabled()) {
            String correlation = "seckill-cancel:" + purchase.getOrderId();
            java.util.Date occurredAt = new java.util.Date();
            tradeFactRecorder.recordOrderStage("cancel",
                    com.dev.mall.portal.component.TradeFactRecorder.FLOW_SECKILL,
                    purchase.getOrderId(), purchase.getOrderSn(), correlation,
                    com.dev.mall.portal.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                    com.dev.mall.portal.component.TradeFactRecorder.SOURCE_SECKILL_CANCEL_MQ,
                    com.dev.mall.portal.component.TradeFactRecorder.payload(
                            "initiator", "system", "reason", "timeout"));
            tradeFactRecorder.recordOrderStage("release",
                    com.dev.mall.portal.component.TradeFactRecorder.FLOW_SECKILL,
                    purchase.getOrderId(), purchase.getOrderSn(), correlation,
                    com.dev.mall.portal.component.TradeFactRecorder.STATE_SUCCEEDED, occurredAt,
                    com.dev.mall.portal.component.TradeFactRecorder.SOURCE_SECKILL_CANCEL_MQ,
                    com.dev.mall.portal.component.TradeFactRecorder.payload(
                            "redis_stock_replenished", true,
                            "quota_returned", properties.isReturnQuotaOnTimeoutCancel(),
                            "order_cache_deleted", true));
        }
        LOGGER.info("秒杀订单超时已取消 orderId:{} orderSn:{}", purchase.getOrderId(), purchase.getOrderSn());
        return true;
    }

    /**
     * 超时取消之后的余量回补。上限取场次量（{@code flash_promotion_count}），
     * 所以「反复投递 + 兜底扫描」也不会把余量抬过场次量；键已过期时脚本返回 -4，
     * 这里只告警、不直接建键——直接 {@code INCR} 会造出一个没有 TTL 的永久键，重建交给 ensureStock/reconcile。
     */
    private void replenishAfterCancel(SeckillCancelMessage message) {
        if (message.getQuantity() == null || message.getQuantity() <= 0) {
            LOGGER.warn("秒杀余量回补跳过：消息件数非法 sessionId:{} productId:{} quantity:{}",
                    message.getSessionId(), message.getProductId(), message.getQuantity());
            return;
        }
        Integer cap = seckillDao.selectQuotaCeiling(message.getSessionId(), message.getProductId());
        if (cap == null) {
            LOGGER.warn("秒杀余量回补落空：查不到该商品的本场场次量，交给校对重建 sessionId:{} productId:{} orderId:{}",
                    message.getSessionId(), message.getProductId(), message.getOrderId());
            return;
        }
        SeckillWindow window = sessionService.window(message.getSessionId());
        long ttlSeconds = window == null ? REPLENISH_FALLBACK_TTL_SECONDS
                : sessionService.stockTtl(window).getSeconds();
        // 退还限购件数与回补余量在同一把 Lua 里完成，否则会出现「余量回来了但资格没回来」的中间态。
        // 幂等由调用方保证——applyTimeoutCancel 的 markCancelled 已消费掉重复投递，到这里每单只走一次。
        int boughtUndo = properties.isReturnQuotaOnTimeoutCancel() ? message.getQuantity() : 0;
        long after = quotaCas.replenishStock(redisTemplate,
                seckillKeys.stock(message.getSessionId(), message.getProductId()),
                seckillKeys.pass(message.getSessionId(), message.getProductId(), message.getMemberId()),
                seckillKeys.bought(message.getSessionId(), message.getProductId()),
                String.valueOf(message.getMemberId()), message.getQuantity(), cap, ttlSeconds, boughtUndo);
        if (after < 0) {
            LOGGER.warn("秒杀余量回补未落：键不存在或值不可解析，交给校对重建 sessionId:{} productId:{} code:{}",
                    message.getSessionId(), message.getProductId(), after);
        }
    }

    /**
     * DB 事务回滚后回退 Redis 侧已扣的量与限购件数；通行证不恢复，由用户重新领取。
     */
    private void compensate(String stockKey, String passKey, String boughtKey, Long memberId,
                            int quantity, int cap, long ttlSeconds) {
        long after = quotaCas.compensate(redisTemplate, stockKey, passKey, boughtKey,
                String.valueOf(memberId), quantity, cap, ttlSeconds);
        if (after < 0) {
            LOGGER.warn("秒杀建单补偿未落：键不存在或值不可解析 memberId:{} stockKey:{} code:{}", memberId, stockKey, after);
        }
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
        if (lua == SeckillQuotaCas.NO_PASS) {
            return result("NO_PASS", (int) lua, "抢购资格缺失或已使用，请重新领取");
        }
        if (lua == SeckillQuotaCas.OVER_LIMIT) {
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
