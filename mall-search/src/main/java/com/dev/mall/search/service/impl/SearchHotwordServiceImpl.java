package com.dev.mall.search.service.impl;

import com.dev.mall.search.domain.EsHotwordVO;
import com.dev.mall.search.service.SearchHotwordService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 搜索热词管理Service实现类。
 * 用 StringRedisTemplate 而非 mall-common 的 RedisTemplate：后者的 value 序列化器是 Jackson
 * （BaseRedisConfig 开了 NON_FINAL 类型信息），会把 ZSET member 写成带引号的 JSON 串。
 */
@Service
public class SearchHotwordServiceImpl implements SearchHotwordService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SearchHotwordServiceImpl.class);
    /**
     * 超过该长度的词不进热搜：避免任意长串把 ZSET 撑大，也让前端「猜你想搜」拿到的词可用
     */
    static final int MAX_KEYWORD_LENGTH = 32;
    /**
     * 形态上就该拒掉的词：标签/URL/路径/控制字符。这些不是「搜索词」，
     * 而且它们会被 hotwords 接口原样吐给所有访客的前端（rich-text 会解析标签）
     */
    static final Pattern JUNK_KEYWORD = Pattern.compile(
            "[<>\"'\\\\|\\u0000-\\u001F\\u007F]|https?://|www\\.|\\.com/|\\.cn/|javascript:",
            Pattern.CASE_INSENSITIVE);

    private final StringRedisTemplate redisTemplate;
    private final String hotwordsKey;
    private final String dedupKeyPrefix;
    private final int topN;
    private final Duration dedupWindow;
    private final int maxWordsPerWindow;
    private final List<String> blocklist;

    public SearchHotwordServiceImpl(StringRedisTemplate redisTemplate,
                                   @Value("${redis.database}") String namespace,
                                   @Value("${search.hotword.top-n}") int topN,
                                   @Value("${search.hotword.dedup-seconds}") long dedupSeconds,
                                   @Value("${search.hotword.max-words-per-window:20}") int maxWordsPerWindow,
                                   @Value("${search.hotword.blocklist:}") String blocklist) {
        this.redisTemplate = redisTemplate;
        this.hotwordsKey = namespace + ":search:hotwords";
        this.dedupKeyPrefix = namespace + ":search:hotword:dedup:";
        this.topN = topN;
        this.dedupWindow = Duration.ofSeconds(dedupSeconds);
        this.maxWordsPerWindow = maxWordsPerWindow;
        this.blocklist = Arrays.stream(blocklist.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @Override
    public void record(String keyword, String clientIp) {
        String word = normalize(keyword);
        if (word == null || isBlocked(word)) {
            return;
        }
        try {
            // 词内去重只挡「同一个词重复刷」，换 N 个不同词就能绕过，所以再叠一层每来源的词数配额
            String quotaKey = dedupKeyPrefix + "quota:" + clientIp;
            Long words = redisTemplate.opsForValue().increment(quotaKey);
            if (words != null) {
                // 🔴 批115（审查修复）：照 T-26（`UmsMemberCacheServiceImpl#incrAuthCodeCounter:120-125`）的补偿口径 ——
                // 「incr 成功但 expire 前失败/进程挂掉」会留下永久无 TTL 的键，把该来源的配额窗口永久占死；
                // 所以 ttl<0（无过期）时补一次 expire。count==1 的常规路径不变，TTL 正常时也不再重复设置
                //（避免把固定窗口写成「每来一次就续期」的滑动窗口）。
                Long ttl = redisTemplate.getExpire(quotaKey);
                if (words == 1L || (ttl != null && ttl < 0)) {
                    redisTemplate.expire(quotaKey, dedupWindow);
                }
            }
            if (words != null && words > maxWordsPerWindow) {
                LOGGER.debug("热搜词数配额已满，忽略本次记数：clientIp={}", clientIp);
                return;
            }
            String dedupKey = dedupKeyPrefix + clientIp + ":" + word;
            Boolean firstInWindow = redisTemplate.opsForValue().setIfAbsent(dedupKey, "1", dedupWindow);
            if (!Boolean.TRUE.equals(firstInWindow)) {
                return;
            }
            redisTemplate.opsForZSet().incrementScore(hotwordsKey, word, 1);
            redisTemplate.opsForZSet().removeRange(hotwordsKey, 0, -(long) topN - 1);
        } catch (DataAccessException e) {
            LOGGER.warn("热搜记数失败已忽略，不影响搜索主流程：word={}, cause={}", word, e.getMessage());
        }
    }

    @Override
    public List<EsHotwordVO> list(int size) {
        // size=0 时 reverseRangeWithScores 的 end 会算成 -1，Redis 负索引语义等于「取全集」，必须先夹取
        int limit = Math.min(Math.max(size, 0), topN);
        List<EsHotwordVO> result = new ArrayList<>();
        if (limit == 0) {
            return result;
        }
        try {
            Set<ZSetOperations.TypedTuple<String>> tuples =
                    redisTemplate.opsForZSet().reverseRangeWithScores(hotwordsKey, 0, limit - 1);
            if (tuples == null) {
                return result;
            }
            for (ZSetOperations.TypedTuple<String> tuple : tuples) {
                if (tuple.getValue() == null) {
                    continue;
                }
                EsHotwordVO vo = new EsHotwordVO();
                vo.setKeyword(tuple.getValue());
                vo.setScore(tuple.getScore() == null ? 0D : tuple.getScore());
                result.add(vo);
            }
        } catch (DataAccessException e) {
            LOGGER.warn("热搜读取失败已降级为空列表：cause={}", e.getMessage());
        }
        return result;
    }

    /**
     * 归一化关键词：去首尾空白、把词内连续空白折成单个空格；空串、超长、以及形态可疑的词返回 null
     */
    static String normalize(String keyword) {
        if (keyword == null) {
            return null;
        }
        String word = keyword.trim().replaceAll("\\s+", " ");
        if (word.isEmpty() || word.length() > MAX_KEYWORD_LENGTH) {
            return null;
        }
        if (JUNK_KEYWORD.matcher(word).find()) {
            return null;
        }
        return word;
    }

    /**
     * 词表黑名单（`search.hotword.blocklist`，逗号分隔）按「包含」匹配。
     * 归一化管的是形态，黑名单管的是语义，两层互不替代
     */
    boolean isBlocked(String word) {
        String lower = word.toLowerCase(Locale.ROOT);
        for (String blocked : blocklist) {
            if (lower.contains(blocked.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
