package com.dev.mall.portal.order.service;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.portal.order.dto.CartGroupResult;
import com.dev.mall.portal.order.dto.CartProduct;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 购物车管理Service
 */
public interface OmsCartItemService {
    /**
     * 按商家分组的购物车视图（含促销与可购性），只返回当前会员自己的行。
     * 分组依据是加购时写入 oms_cart_item.merchant_id 的归属快照。
     */
    CartGroupResult listGrouped(Long memberId);

    /**
     * 查询购物车中是否包含该商品，有增加数量，无添加到购物车
     */
    @Transactional
    int add(OmsCartItem cartItem);

    /**
     * 加购，并把刚写入的那一行（含购物车 id）返回给调用方。
     *
     * <p>为什么要单独一条：{@code /cart/add} 原本只返回影响行数，前端加购后拿不到 cartId，
     * 「立即购买」只能按 productId+productSkuId 再反查一次购物车。
     *
     * <p>实现上刻意不改 {@link #add} 的任何行为（包括它的事务形态）：本方法是"加购后再读一次那一行"，
     * 不重写 add 的守卫逻辑；两者都用同一个 {@code getCartItem} 条件定位，与 add 判定"是否已存在那一行"同源。
     */
    OmsCartItem addAndReturn(OmsCartItem cartItem);

    /**
     * 根据会员编号获取购物车列表
     */
    List<OmsCartItem> list(Long memberId);

    /**
     * 获取包含促销活动信息的购物车列表
     */
    List<CartPromotionItem> listPromotion(Long memberId, List<Long> cartIds);

    /**
     * 修改某个购物车商品的数量
     */
    int updateQuantity(Long id, Long memberId, Integer quantity);

    /**
     * 批量删除购物车中的商品
     */
    int delete(Long memberId,List<Long> ids);

    /**
     *获取购物车中用于选择商品规格的商品信息
     */
    CartProduct getCartProduct(Long productId);

    /**
     * 修改购物车中商品的规格
     */
    @Transactional
    int updateAttr(OmsCartItem cartItem);

    /**
     * 清空购物车
     */
    int clear(Long memberId);
}
