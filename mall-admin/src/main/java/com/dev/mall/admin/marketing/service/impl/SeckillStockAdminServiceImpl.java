package com.dev.mall.admin.marketing.service.impl;

import com.dev.mall.common.constant.SeckillKeyUtil;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.marketing.dao.SeckillStockAdminDao;
import com.dev.mall.admin.marketing.dto.SeckillStockView;
import com.dev.mall.admin.marketing.service.SeckillStockAdminService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * 秒杀库存预热与校准管理实现。
 *
 * <p>硬性约束：活动进行中绝不把 Redis 余量直接重置回场次总量——那等于把已售出的份额还原成可售量，
 * 一个后台操作就能造成超卖。因此对已存在的键只有两条路：携带 expectedRemaining 做 CAS 比对替换，
 * 或走 reconcile 按「总量 - 未取消的已购量」重算。
 */
@Service
public class SeckillStockAdminServiceImpl implements SeckillStockAdminService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillStockAdminServiceImpl.class);
    private static final String MODE_PREHEAT = "PREHEAT";
    private static final String MODE_RECONCILE = "RECONCILE";

    @Autowired
    private SeckillStockAdminDao stockDao;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Value("${redis.database}")
    private String namespace;

    private final RedisScript<Long> casScript;

    public SeckillStockAdminServiceImpl() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/seckill-stock-cas.lua"));
        script.setResultType(Long.class);
        try {
            script.afterPropertiesSet();
        } catch (Exception e) {
            throw new IllegalStateException("秒杀余量 CAS 脚本加载失败", e);
        }
        this.casScript = script;
    }

    @Override
    public SeckillStockView stock(Long seckillGoodsId) {
        SeckillStockView view = load(seckillGoodsId);
        view.setRedisRemaining(readRemaining(view));
        return view;
    }

    @Override
    public SeckillStockView preheat(Long seckillGoodsId, Integer expectedRemaining, String operator) {
        SeckillStockView view = load(seckillGoodsId);
        Integer current = readRemaining(view);
        if (current == null) {
            writeIfAbsent(view, view.getTotalStock());
            stockDao.insertAudit(seckillGoodsId, view.getSessionId(), view.getProductId(), operator,
                    MODE_PREHEAT, null, view.getTotalStock());
            LOGGER.info("秒杀库存预热 seckillGoodsId:{} total:{} operator:{}", seckillGoodsId, view.getTotalStock(), operator);
            return stock(seckillGoodsId);
        }
        if (expectedRemaining == null) {
            Asserts.fail("Redis 余量已存在(" + current + ")。活动中裸预热会把已售量还原成可售量造成超卖，"
                    + "请带 expectedRemaining 做 CAS，或改用 reconcile 按已购量重算");
        }
        if (!expectedRemaining.equals(current)) {
            Asserts.fail("余量已变化，当前为 " + current + "，请重新查看后再带 expectedRemaining=" + current);
        }
        Long result = compareAndSet(view, String.valueOf(expectedRemaining), view.getTotalStock());
        if (result == null || result < 0) {
            Asserts.fail("CAS 失败：预热期间余量已被改动，请重新查看");
        }
        stockDao.insertAudit(seckillGoodsId, view.getSessionId(), view.getProductId(), operator,
                MODE_PREHEAT, current, view.getTotalStock());
        LOGGER.warn("秒杀库存被强制预热回总量 seckillGoodsId:{} {}->{} operator:{}",
                seckillGoodsId, current, view.getTotalStock(), operator);
        return stock(seckillGoodsId);
    }

    @Override
    public SeckillStockView reconcile(Long seckillGoodsId, String operator) {
        SeckillStockView view = load(seckillGoodsId);
        int target = view.getTotalStock() - (view.getOccupied() == null ? 0 : view.getOccupied());
        Integer current = readRemaining(view);
        if (current != null && current == target) {
            return view;
        }
        if (current == null) {
            writeIfAbsent(view, target);
        } else {
            Long result = compareAndSet(view, String.valueOf(current), target);
            if (result == null || result < 0) {
                Asserts.fail("校对失败：余量正在变动，请稍后重试");
            }
        }
        stockDao.insertAudit(seckillGoodsId, view.getSessionId(), view.getProductId(), operator,
                MODE_RECONCILE, current, target);
        LOGGER.warn("秒杀库存校对 seckillGoodsId:{} {}->{} (总量{} 已占用{}) operator:{}",
                seckillGoodsId, current, target, view.getTotalStock(), view.getOccupied(), operator);
        return stock(seckillGoodsId);
    }

    /**
     * 活动商品的只读对账：逐条比对 Redis 余量与 DB 目标余量，返回不一致行。
     *
     * <p>判定条件：场次在当日时间窗内（{@code sessionLive}），且 Redis 缺键（KEY_MISSING，
     * 此时抢购 CAS 必然失败）或余量不等于 {@code totalStock - occupied}（REDIS_DRIFT）。
     * 本方法只读，不写任何键也不记审计；修复差异统一走 {@link #reconcile}（CAS + 审计行）。
     */
    @Override
    public List<com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow> mismatches(int limit) {
        List<com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow> out = new java.util.ArrayList<>();
        for (SeckillStockView view : stockDao.selectActiveStockViews(limit)) {
            if (!Boolean.TRUE.equals(view.getSessionLive()) || view.getTotalStock() == null) {
                // 场次不在今日窗内：键按 TTL 设计会过期，跨窗比对只会产出过期场次的误报；
                // 未配置可售量的半成品数据 load() 本就会拒绝，同样不进对账。
                continue;
            }
            int dbRemaining = view.getTotalStock() - (view.getOccupied() == null ? 0 : view.getOccupied());
            Integer redis = readRemaining(view);
            if (redis == null) {
                out.add(row(view, dbRemaining, null, "KEY_MISSING"));
            } else if (redis.intValue() != dbRemaining) {
                out.add(row(view, dbRemaining, redis, "REDIS_DRIFT"));
            }
        }
        return out;
    }

    private com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow row(SeckillStockView view, int dbRemaining,
                                                         Integer redisRemaining, String reason) {
        com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow r = new com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow();
        r.setSeckillGoodsId(view.getSeckillGoodsId());
        r.setSessionId(view.getSessionId());
        r.setProductId(view.getProductId());
        r.setTotalStock(view.getTotalStock());
        r.setOccupied(view.getOccupied());
        r.setDbRemaining(dbRemaining);
        r.setRedisRemaining(redisRemaining);
        r.setReason(reason);
        return r;
    }

    private SeckillStockView load(Long seckillGoodsId) {
        SeckillStockView view = stockDao.selectStockView(seckillGoodsId);
        if (view == null) {
            Asserts.fail("秒杀商品关联不存在");
        }
        if (view.getTotalStock() == null || view.getTotalStock() <= 0) {
            Asserts.fail("该秒杀商品未配置场次可售量，不能预热");
        }
        return view;
    }

    private String stockKey(SeckillStockView view) {
        return SeckillKeyUtil.stock(namespace, view.getSessionId(), view.getProductId());
    }

    private Integer readRemaining(SeckillStockView view) {
        String value = redisTemplate.opsForValue().get(stockKey(view));
        if (value == null) {
            return null;
        }
        // 键被外部写成非数字（脏值或历史遗留）时 parseInt 会直接抛 NumberFormatException，导致看板整页 500。
        // 这里按"读不到"处理（返回 null，与键不存在走同一分支），由预热/校准链路按 DB 差值重建。
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            LOGGER.warn("秒杀余量非数字 value={} key={}", value, stockKey(view));
            return null;
        }
    }

    private void writeIfAbsent(SeckillStockView view, int value) {
        redisTemplate.opsForValue().setIfAbsent(stockKey(view), String.valueOf(value),
                Duration.ofSeconds(view.getTtlSeconds()));
    }

    private Long compareAndSet(SeckillStockView view, String expected, int value) {
        return redisTemplate.execute(casScript, List.of(stockKey(view)),
                expected, String.valueOf(value), String.valueOf(view.getTtlSeconds()));
    }
}
