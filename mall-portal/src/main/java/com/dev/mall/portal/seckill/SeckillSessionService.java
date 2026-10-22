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
import java.time.ZoneId;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 秒杀场次与 Redis 余量的装载与校对。库存语义与普通下单一致：可售量 = stock - lock_stock，
 * 不做"stock 直接减 + lock_stock 加"的双重扣减。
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
    @Autowired
    private SeckillQuotaCas quotaCas;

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
            vo.setStatus(new SeckillWindow(session, vo.getStartTime(), vo.getEndTime()).statusAt(now));
            result.add(vo);
        }
        return result;
    }

    /** 查询当前进行中的秒杀活动（status=1 且今天在起止日期内），没有则返回 null。 */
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

    /** 按 id 查场次并构造时间窗；场次不存在返回 null。 */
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

    /** 会场状态：没有可售商品视为未配置，否则按当前时间是否在窗内判定。 */
    public String sessionStatus(SeckillWindow window, Date now, boolean emptyGoods) {
        if (emptyGoods) {
            return "NOT_CONFIGURED";
        }
        return window.statusAt(now);
    }

    /**
     * 只在键不存在时写入，键已存在时把值钳回 [0, 场次量]（钳位与扣减/回补共用同一把 CAS）。
     * 活动中绝不裸重置，否则会把已售出的量还原成超卖额度。
     */
    public int ensureStock(SeckillGoods goods, SeckillWindow window) {
        String stockKey = seckillKeys.stock(goods.getSessionId(), goods.getProductId());
        Integer remaining = quotaCas.clamp(redisTemplate, stockKey, goods.getFlashPromotionCount(),
                stockTtl(window).getSeconds());
        if (remaining != null) {
            return remaining;
        }
        // 走到这里要么键不存在，要么值不可解析。两种情况都按「场次量 - 已占用」校准，
        // 绝不裸写总量：否则键一过期（跨零点场次原本只有 60s）就把已售出的量还原成可抢额度
        long calibrated = correctRemaining(goods);
        String raw = redisTemplate.opsForValue().get(stockKey);
        if (raw == null) {
            redisTemplate.opsForValue().setIfAbsent(stockKey, String.valueOf(calibrated), stockTtl(window));
        } else {
            LOGGER.warn("秒杀余量键值不可解析，按 DB 差值校准 key:{} value:{}", stockKey, raw);
            redisTemplate.opsForValue().set(stockKey, String.valueOf(calibrated), stockTtl(window));
        }
        Integer afterWrite = readStock(stockKey);
        return afterWrite == null ? (int) calibrated : afterWrite;
    }

    /**
     * 可售余量 = 场次总量 - 未取消的已占用，与 {@link #reconcile} 的目标值算法一致
     */
    private long correctRemaining(SeckillGoods goods) {
        int occupied = seckillDao.countOccupied(goods.getSessionId(), goods.getProductId());
        return Math.max(goods.getFlashPromotionCount() - occupied, 0);
    }

    /** 读取余量键的整数值；键缺失或值不可解析返回 null，由调用方校准。 */
    public Integer readStock(String stockKey) {
        String value = redisTemplate.opsForValue().get(stockKey);
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            // 返回 null 让 ensureStock 去校准，而不是把脏值一路抛成会场页 500
            return null;
        }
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

    /** 余量键的过期时间：场次结束时刻加 30 分钟缓冲，最短 60 秒。 */
    public Duration stockTtl(SeckillWindow window) {
        long seconds = window.secondsToEnd(new Date()) + STOCK_TTL_BUFFER_SECONDS;
        return Duration.ofSeconds(Math.max(seconds, 60L));
    }

    /**
     * 校对：目标余量 = 场次总量 - 未取消的已购量，按差值调整而不是回写总量。
     * "已占用"必须排除已取消单，否则与消费端的回补叠成二次扣减。
     *
     * <p><b>场次进行期间只告警不回写</b>：目标余量取自 {@code countOccupied}（只统计已提交的购买行），
     * 而 Redis 的扣减发生在建单事务之前（{@code SeckillTradeService#grab} 的 Lua 脚本先于 {@code place()} 执行），
     * 抢单在途时数据库还看不到这笔占用——此刻把目标值回写进 key，等于把刚扣掉的量又加回去，
     * 实际卖出量就会超过 {@code flash_promotion_count}（数据库侧 {@code lockSeckillStock} 只挡物理库存，挡不住场次额度）。
     * 场次结束后不存在在途扣减，回写才安全；进行中的偏差只记一行 WARN，结束后下一轮校对自动修正。
     */
    public int reconcile(Long sessionId) {
        SmsFlashPromotion promotion = currentPromotion();
        SeckillWindow window = window(sessionId);
        if (promotion == null || window == null) {
            return 0;
        }
        boolean mayRewrite = mayRewriteStock(window, new Date());
        int adjusted = 0;
        int drift = 0;
        for (SeckillGoods goods : seckillDao.selectGoodsBySession(promotion.getId(), sessionId)) {
            if (!isSellable(goods)) {
                continue;
            }
            String stockKey = seckillKeys.stock(sessionId, goods.getProductId());
            Integer remaining = readStock(stockKey);
            if (remaining == null) {
                if (mayRewrite) {
                    ensureStock(goods, window);
                } else {
                    LOGGER.warn("秒杀余量键缺失但场次仍在窗内，不回种（在途扣减在 DB 里还看不见）sessionId:{} productId:{}",
                            sessionId, goods.getProductId());
                }
                continue;
            }
            int target = (int) correctRemaining(goods);
            if (target != remaining) {
                drift++;
                LOGGER.warn("秒杀库存校对 sessionId:{} productId:{} redis:{} -> target:{} 回写:{}",
                        sessionId, goods.getProductId(), remaining, target, mayRewrite);
                if (!mayRewrite) {
                    continue;
                }
                redisTemplate.opsForValue().set(stockKey, String.valueOf(target), stockTtl(window));
                adjusted++;
            }
        }
        if (!mayRewrite && drift > 0) {
            LOGGER.warn("秒杀库存校对 sessionId:{} 开窗期间只报不写，偏差 {} 条（收窗后那一轮自动回写）", sessionId, drift);
        }
        return adjusted;
    }

    /**
     * 校对是否具备回写余量键的资格：只有场次不在进行中（开场前或结束后）才允许，原因见 {@link #reconcile}。
     */
    static boolean mayRewriteStock(SeckillWindow window, Date now) {
        return window != null && !window.inWindow(now);
    }

    /** 商品是否可进入秒杀链路：秒杀价、场次量、限购三项都配齐才可售。 */
    public static boolean isSellable(SeckillGoods goods) {
        return goods != null
                && goods.getFlashPromotionPrice() != null
                && goods.getFlashPromotionCount() != null && goods.getFlashPromotionCount() > 0
                && goods.getFlashPromotionLimit() != null && goods.getFlashPromotionLimit() > 0;
    }

    /**
     * MyBatis Generator 把 TIME 列映射成 java.sql.Time，它的 toInstant 会抛 UnsupportedOperationException，
     * 所以统一按 HH:mm:ss 字符串处理（零填充，字典序即时间序）
     */
    public static String hhmmss(Date date) {
        return new SimpleDateFormat("HH:mm:ss").format(date);
    }
}
