package com.dev.mall.admin.product.dto;

/**
 * 一次"ES 同步失败记录重放"的结果汇总。
 *
 * @param pendingProducts 本次从失败记录中取出的待补商品数（已按商品去重，最多 limit 个）
 * @param enqueued        成功入队的条数；小于上一个数说明待处理队列已满，被丢弃的会另记一条 queue_full 失败记录
 * @param stillPending    入队瞬间失败记录表中仍处于 PENDING 状态的条数（<strong>不含</strong>稍后异步同步成功后销掉的）
 */
public record EsSyncReplayResult(int pendingProducts, int enqueued, int stillPending) {
}
