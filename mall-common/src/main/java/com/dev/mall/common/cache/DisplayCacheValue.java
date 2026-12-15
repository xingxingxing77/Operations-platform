package com.dev.mall.common.cache;

/**
 * 展示类缓存数据的标记接口：只有实现它的数据类才能走逻辑过期读取（{@link StrictCacheClient#readDisplay}）。
 *
 * <p>展示类数据只放可以给人看的字段（编号、标题、图片、描述等），⛔ 不得包含价格、库存、上下架状态
 * 这类会被拿来做写操作判断的字段。⛔ 不得给身份、权限、库存、订单、支付类数据实现本接口。
 */
public interface DisplayCacheValue {
}
