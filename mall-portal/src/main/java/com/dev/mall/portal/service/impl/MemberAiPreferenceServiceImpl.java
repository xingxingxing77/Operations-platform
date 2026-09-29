package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.dao.MemberAiPreferenceDao;
import com.dev.mall.portal.service.MemberAiPreferenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会员 AI 跨会话偏好实现。三条口径：
 *
 * <ol>
 *   <li><b>白名单</b>：只收 {@code budget}(正整数) / {@code scene}(短字符串) / {@code category}(短字符串)，
 *       其余键**丢弃并打一行日志** —— 这个 JSON 是模型抽出来的，不设白名单就是让模型往持久化存储写自由文本。</li>
 *   <li><b>空值即删除该键</b>：传 {@code {"scene": null}} 等于把 scene 去掉（而不是存一个 null），
 *       否则"用户改了口径"与"这一项没抽到"在读侧分不开。</li>
 *   <li><b>读侧不区分"没有行"与"已清除"</b>：两者都回空 Map —— 对调用方来说语义一样（= 没有可用偏好），
 *       ⛔ 别让上层去猜。</li>
 * </ol>
 */
@Service
public class MemberAiPreferenceServiceImpl implements MemberAiPreferenceService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MemberAiPreferenceServiceImpl.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 白名单：键 -> 文案里给人的说法（日志用）。 */
    private static final Map<String, String> WHITELIST = Map.of(
            "budget", "预算（元，正整数）",
            "scene", "使用场景（短文本）",
            "category", "品类（短文本）");
    private static final int TEXT_MAX = 32;

    @Autowired
    private MemberAiPreferenceDao preferenceDao;

    @Override
    public Map<String, Object> read(Long memberId) {
        requireMember(memberId);
        String json = preferenceDao.selectPreferences(memberId);
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<?, ?> parsed = MAPPER.readValue(json, Map.class);
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : parsed.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        } catch (Exception e) {
            // 库里那份不是合法 JSON：当作"没有偏好"（⛔ 不许让它把整条链路打断），但必须留痕
            LOGGER.warn("member_id={} 的偏好不是合法 JSON ⇒ 按无偏好处理", memberId);
            return new LinkedHashMap<>();
        }
    }

    @Override
    public Map<String, Object> write(Long memberId, Map<String, Object> raw) {
        requireMember(memberId);
        Map<String, Object> kept = filter(raw);
        if (kept.isEmpty()) {
            // 全被过滤掉（或本来就没抽出东西）：不写库 —— ⛔ 别拿空对象把已有偏好覆盖成"空"
            LOGGER.info("member_id={} 这次没有可落库的偏好字段 ⇒ 不写", memberId);
            return kept;
        }
        try {
            preferenceDao.upsertPreferences(memberId, MAPPER.writeValueAsString(kept));
        } catch (Exception e) {
            throw new ApiException("偏好序列化失败：" + e.getClass().getSimpleName());
        }
        LOGGER.info("member_id={} 偏好已落库 keys={}", memberId, kept.keySet());
        return kept;
    }

    @Override
    public int clear(Long memberId) {
        requireMember(memberId);
        int rows = preferenceDao.clearPreferences(memberId);
        LOGGER.info("member_id={} 会员自助清除偏好 rows={}", memberId, rows);
        return rows;
    }

    /** 白名单 + 归一化。返回的这份就是**实际会落库**的内容。 */
    private Map<String, Object> filter(Map<String, Object> raw) {
        Map<String, Object> kept = new LinkedHashMap<>();
        if (raw == null) {
            return kept;
        }
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (!WHITELIST.containsKey(key)) {
                LOGGER.warn("偏好键 {} 不在白名单（{}）⇒ 丢弃", key, WHITELIST.keySet());
                continue;
            }
            if (value == null) {
                continue;                       // 见类注释口径②：空值 = 去掉这个键
            }
            if ("budget".equals(key)) {
                Integer budget = asPositiveInt(value);
                if (budget == null) {
                    LOGGER.warn("偏好 budget={} 不是正整数 ⇒ 丢弃", value);
                    continue;
                }
                kept.put(key, budget);
            } else {
                String text = String.valueOf(value).trim();
                if (text.isEmpty() || text.length() > TEXT_MAX) {
                    LOGGER.warn("偏好 {} 文本非法（空或超 {} 字）⇒ 丢弃", key, TEXT_MAX);
                    continue;
                }
                kept.put(key, text);
            }
        }
        return kept;
    }

    private Integer asPositiveInt(Object value) {
        if (value instanceof Number n) {
            int v = n.intValue();
            return v > 0 ? v : null;
        }
        try {
            int v = Integer.parseInt(String.valueOf(value).trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void requireMember(Long memberId) {
        if (memberId == null) {
            throw new ApiException("memberId 不能为空");
        }
    }
}
