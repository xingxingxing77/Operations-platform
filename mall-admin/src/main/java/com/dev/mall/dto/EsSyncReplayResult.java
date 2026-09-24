package com.dev.mall.dto;

/**
 * 一次「ES 失败账重放」的读数（批24）。
 *
 * @param pendingProducts 本次从失败账里取到的欠账商品数（已按商品去重，最多 limit 个）
 * @param enqueued        成功入队的条数；小于上一个数 = 待处理队列满了，被丢的那些会另记一条 queue_full 账
 * @param stillPending    入队瞬间失败账里还挂着多少 PENDING（<strong>不含</strong>稍后异步刷成功后销掉的那些）
 */
public record EsSyncReplayResult(int pendingProducts, int enqueued, int stillPending) {
}
