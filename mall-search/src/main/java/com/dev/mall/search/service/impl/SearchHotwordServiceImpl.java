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
import java.util.List;
import java.util.Set;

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

    private final StringRedisTemplate redisTemplate;
    private final String hotwordsKey;
    private final String dedupKeyPrefix;
    private final int topN;
    private final Duration dedupWindow;

    public SearchHotwordServiceImpl(StringRedisTemplate redisTemplate,
                                   @Value("${redis.database}") String namespace,
                                   @Value("${search.hotword.top-n}") int topN,
                                   @Value("${search.hotword.dedup-seconds}") long dedupSeconds) {
        this.redisTemplate = redisTemplate;
        this.hotwordsKey = namespace + ":search:hotwords";
        this.dedupKeyPrefix = namespace + ":search:hotword:dedup:";
        this.topN = topN;
        this.dedupWindow = Duration.ofSeconds(dedupSeconds);
    }

    @Override
    public void record(String keyword, String clientIp) {
        String word = normalize(keyword);
        if (word == null) {
            return;
        }
        try {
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
     * 归一化关键词：去首尾空白、把词内连续空白折成单个空格；空串或超长返回 null
     */
    static String normalize(String keyword) {
        if (keyword == null) {
            return null;
        }
        String word = keyword.trim().replaceAll("\\s+", " ");
        if (word.isEmpty() || word.length() > MAX_KEYWORD_LENGTH) {
            return null;
        }
        return word;
    }
}
