package com.dev.mall.portal.seckill;

import com.dev.mall.mapper.SmsFlashPromotionMapper;
import com.dev.mall.mapper.SmsFlashPromotionSessionMapper;
import com.dev.mall.model.SmsFlashPromotion;
import com.dev.mall.model.SmsFlashPromotionExample;
import com.dev.mall.model.SmsFlashPromotionSession;
import com.dev.mall.model.SmsFlashPromotionSessionExample;
import com.dev.mall.portal.seckill.dto.SeckillGoods;
import com.dev.mall.portal.seckill.dto.SeckillMine;
import com.dev.mall.portal.seckill.dto.SeckillSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 秒杀场次与 Redis 余量的装载/校对。库存语义沿用普通下单口径：可售量 = stock - lock_stock，
 * 不做「stock 直接减 + lock_stock 加」的双重扣减。
 */
@Service
public class SeckillSessionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillSessionService.class);
    private static final long STOCK_TTL_BUFFER_SECONDS = 1800L;
    private static final Duration ORDER_CACHE_TTL = Duration.ofHours(1);

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SmsFlashPromotionMapper promotionMapper;
    @Autowired
    private SmsFlashPromotionSessionMapper sessionMapper;
    @Autowired
    private SeckillDao seckillDao;
    @Autowired
    private SeckillKeys seckillKeys;
    @Autowired
    private StringRedisTemplate redisTemplate;

    /**
     * 会场场次切换用：列出全部场次及其相对当前时间的状态
     */
    public List<SeckillSession> listSessions() {
        SmsFlashPromotion promotion = currentPromotion();
        List<SeckillSession> result = new ArrayList<>();
        Date now = new Date();
        for (SmsFlashPromotionSession session : sessionMapper.selectByExample(new SmsFlashPromotionSessionExample())) {
            SeckillSession vo = new SeckillSession();
            vo.setSessionId(session.getId());
            vo.setPromotionId(promotion == null ? null : promotion.getId());
            vo.setName(session.getName());
            vo.setStartTime(hhmmss(session.getStartTime()));
            vo.setEndTime(hhmmss(session.getEndTime()));
            vo.setServerTime(now.getTime());
            String current = hhmmss(now);
            vo.setStatus(current.compareTo(vo.getStartTime()) < 0 ? "NOT_STARTED"
                    : current.compareTo(vo.getEndTime()) <= 0 ? "IN_PROGRESS" : "ENDED");
            result.add(vo);
        }
        return result;
    }

    public SmsFlashPromotion currentPromotion() {
        Date today = Date.from(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant());
        SmsFlashPromotionExample example = new SmsFlashPromotionExample();
        example.createCriteria()
                .andStatusEqualTo(1)
                .andStartDateLessThanOrEqualTo(today)
                .andEndDateGreaterThanOrEqualTo(today);
        List<SmsFlashPromotion> list = promotionMapper.selectByExample(example);
        return list.isEmpty() ? null : list.get(0);
    }

    public SeckillWindow window(Long sessionId) {
        if (sessionId == null) {
            return null;
        }
        SmsFlashPromotionSession session = sessionMapper.selectByPrimaryKey(sessionId);
        return session == null ? null
                : new SeckillWindow(session, hhmmss(session.getStartTime()), hhmmss(session.getEndTime()));
    }

    public SeckillGoods goods(Long seckillGoodsId) {
        return seckillGoodsId == null ? null : seckillDao.selectGoods(seckillGoodsId);
    }

    /**
     * 会场数据。秒杀价/场次量/限购任一没配齐的商品不进链路，前端也就不会给出一个抢不到的按钮
     */
    public SeckillSession describe(Long sessionId) {
        SeckillSession vo = new SeckillSession();
        vo.setSessionId(sessionId);
        vo.setServerTime(System.currentTimeMillis());
        vo.setGoodsList(new ArrayList<>());
        SeckillWindow window = window(sessionId);
        SmsFlashPromotion promotion = currentPromotion();
        if (window == null || promotion == null) {
            vo.setStatus("NOT_CONFIGURED");
            return vo;
        }
        vo.setPromotionId(promotion.getId());
        vo.setName(window.getSession().getName());
        vo.setStartTime(window.getStartHms());
        vo.setEndTime(window.getEndHms());
        List<SeckillGoods> goodsList = seckillDao.selectGoodsBySession(promotion.getId(), sessionId);
        goodsList.removeIf(g -> !isSellable(g));
        for (SeckillGoods goods : goodsList) {
            goods.setRemainingStock(ensureStock(goods, window));
        }
        vo.setGoodsList(goodsList);
        vo.setStatus(sessionStatus(window, new Date(), goodsList.isEmpty()));
        return vo;
    }

    public String sessionStatus(SeckillWindow window, Date now, boolean emptyGoods) {
        if (emptyGoods) {
            return "NOT_CONFIGURED";
        }
        String current = hhmmss(now);
        if (current.compareTo(window.getStartHms()) < 0) {
            return "NOT_STARTED";
        }
        return current.compareTo(window.getEndHms()) <= 0 ? "IN_PROGRESS" : "ENDED";
    }

    /**
     * 只在键不存在时写入。活动中绝不裸重置，否则会把已售出的量还原成超卖额度
     */
    public int ensureStock(SeckillGoods goods, SeckillWindow window) {
        String stockKey = seckillKeys.stock(goods.getSessionId(), goods.getProductId());
        Integer remaining = readStock(stockKey);
        if (remaining != null) {
            return remaining;
        }
        redisTemplate.opsForValue().setIfAbsent(stockKey, String.valueOf(goods.getFlashPromotionCount()),
                stockTtl(window));
        Integer afterWrite = readStock(stockKey);
        return afterWrite == null ? goods.getFlashPromotionCount() : afterWrite;
    }

    public Integer readStock(String stockKey) {
        String value = redisTemplate.opsForValue().get(stockKey);
        return value == null ? null : Integer.parseInt(value);
    }

    /**
     * 订单缓存与 bought Hash 同坐标（不能用 idempotencyKey，否则查询方永远命中不到）。
     * 超时取消消费端必须删除它，否则一小时内 payDeadline / orderStatus 是脏的。
     */
    public void writeOrderCache(SeckillGoods goods, Long memberId, SeckillMine mine) {
        try {
            redisTemplate.opsForValue().set(seckillKeys.order(goods.getSessionId(), goods.getProductId(), memberId),
                    objectMapper.writeValueAsString(mine), ORDER_CACHE_TTL);
        } catch (Exception e) {
            LOGGER.warn("秒杀订单缓存写入失败，/seckill/mine 会回落查库", e);
        }
    }

    public Duration stockTtl(SeckillWindow window) {
        LocalDateTime end = LocalDate.now().atTime(LocalTime.parse(window.getEndHms()));
        long seconds = Duration.between(LocalDateTime.now(), end).getSeconds() + STOCK_TTL_BUFFER_SECONDS;
        return Duration.ofSeconds(Math.max(seconds, 60L));
    }

    /**
     * 校对：目标余量 = 场次总量 - 未取消的已购量，按差值调整而不是回写总量。
     * 「已占用」必须排除已取消单，否则与消费端的回补叠成二次扣减。
     */
    public int reconcile(Long sessionId) {
        SmsFlashPromotion promotion = currentPromotion();
        SeckillWindow window = window(sessionId);
        if (promotion == null || window == null) {
            return 0;
        }
        int adjusted = 0;
        for (SeckillGoods goods : seckillDao.selectGoodsBySession(promotion.getId(), sessionId)) {
            if (!isSellable(goods)) {
                continue;
            }
            String stockKey = seckillKeys.stock(sessionId, goods.getProductId());
            Integer remaining = readStock(stockKey);
            if (remaining == null) {
                ensureStock(goods, window);
                continue;
            }
            int occupied = seckillDao.countOccupied(sessionId, goods.getProductId());
            int target = goods.getFlashPromotionCount() - occupied;
            if (target != remaining) {
                LOGGER.warn("秒杀库存校对 sessionId:{} productId:{} redis:{} -> target:{}",
                        sessionId, goods.getProductId(), remaining, target);
                redisTemplate.opsForValue().set(stockKey, String.valueOf(target), stockTtl(window));
                adjusted++;
            }
        }
        return adjusted;
    }

    public static boolean isSellable(SeckillGoods goods) {
        return goods != null
                && goods.getFlashPromotionPrice() != null
                && goods.getFlashPromotionCount() != null && goods.getFlashPromotionCount() > 0
                && goods.getFlashPromotionLimit() != null && goods.getFlashPromotionLimit() > 0;
    }

    /**
     * MBG 把 TIME 列映射成 java.sql.Time，它的 toInstant 会抛 UnsupportedOperationException，
     * 所以统一按 HH:mm:ss 字符串处理（零填充，字典序即时间序）
     */
    public static String hhmmss(Date date) {
        return new SimpleDateFormat("HH:mm:ss").format(date);
    }
}
