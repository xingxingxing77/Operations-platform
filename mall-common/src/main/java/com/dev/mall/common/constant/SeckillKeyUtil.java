package com.dev.mall.common.constant;

/**
 * 秒杀 Redis 键格式的唯一实现。
 * portal（业务链路）与 admin（预热/余量查看）必须写读同一批键，
 * 各自拼一遍早晚会在前缀或坐标上漂移，所以放这里。
 */
public class SeckillKeyUtil {
    private static final String SEPARATOR = ":";

    private SeckillKeyUtil() {
    }

    public static String stock(String namespace, Long sessionId, Long productId) {
        return prefix(namespace) + "stock" + SEPARATOR + sessionId + SEPARATOR + productId;
    }

    public static String pass(String namespace, Long sessionId, Long productId, Long memberId) {
        return prefix(namespace) + "pass" + SEPARATOR + sessionId + SEPARATOR + productId + SEPARATOR + memberId;
    }

    public static String bought(String namespace, Long sessionId, Long productId) {
        return prefix(namespace) + "bought" + SEPARATOR + sessionId + SEPARATOR + productId;
    }

    public static String order(String namespace, Long sessionId, Long productId, Long memberId) {
        return prefix(namespace) + "order" + SEPARATOR + sessionId + SEPARATOR + productId + SEPARATOR + memberId;
    }

    private static String prefix(String namespace) {
        return namespace + SEPARATOR + "seckill" + SEPARATOR;
    }
}
