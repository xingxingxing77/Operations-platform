package com.dev.mall.common.cache;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 统一缓存值的外层格式（信封）：版本号、状态、写入时刻、新鲜截止、最晚时间、业务数据。
 *
 * <p>字段顺序固定为 {@code v} 在最前 —— {@link CacheScripts#versionedWrite()} 的脚本按这个前缀
 * 直接取版本号比较，顺序一变脚本就取不到。严格模式下 {@code f}/{@code h} 都等于写入时刻；
 * 逻辑过期（R-P6）才让 {@code f} 早于 {@code h}。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonPropertyOrder({"v", "s", "w", "f", "h", "d"})
public record CacheEnvelope(int v, String s, long w, long f, long h, JsonNode d) {

    /** 有数据。 */
    public static final String STATE_PRESENT = "PRESENT";
    /** 数据库确认没有（空值标记），业务数据为空。 */
    public static final String STATE_EMPTY = "EMPTY";

    /** 计算属性：状态已由 {@code s} 表达，不得再写进 JSON（否则每格缓存多两个无用字段）。 */
    @JsonIgnore
    public boolean isPresent() {
        return STATE_PRESENT.equals(s);
    }

    @JsonIgnore
    public boolean isEmptyMark() {
        return STATE_EMPTY.equals(s);
    }

    public static CacheEnvelope present(int version, long nowMillis, JsonNode data) {
        return new CacheEnvelope(version, STATE_PRESENT, nowMillis, nowMillis, nowMillis, data);
    }

    /** 逻辑过期（R-P6）：写入时刻、新鲜截止、最晚允许返回旧数据的时间分别记录。 */
    public static CacheEnvelope display(int version, long nowMillis, long freshUntil, long latestUntil,
                                        JsonNode data) {
        return new CacheEnvelope(version, STATE_PRESENT, nowMillis, freshUntil, latestUntil, data);
    }

    public static CacheEnvelope empty(int version, long nowMillis) {
        return new CacheEnvelope(version, STATE_EMPTY, nowMillis, nowMillis, nowMillis, null);
    }
}
