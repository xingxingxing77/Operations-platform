package com.dev.mall.portal.service;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.portal.domain.CartProduct;
import com.dev.mall.portal.domain.CartPromotionItem;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 购物车管理Service
 */
public interface OmsCartItemService {
    /**
     * 查询购物车中是否包含该商品，有增加数量，无添加到购物车
     */
    @Transactional
    int add(OmsCartItem cartItem);

    /**
     * 批239 · P-42（G-12）：加购并把**那一行本身**回给调用方（含 id）。
     *
     * <p>为什么要多这一条：{@code /cart/add} 改前只回"影响行数"，前端加完购拿不到 cartId ⇒
     * PC 侧「立即购买」只能按 productId+productSkuId 再反查一次购物车（它 04 表的 G-12 就是这条）。
     *
     * <p>🔴 实现刻意**不改** {@link #add} 的任何行为（含它的事务形态）：本方法是"加完再读一次那一行"，
     * 不重写那段守卫；两件事都靠同一个 {@code getCartItem} 条件定位 ⇒ 与加购时判定"是不是已存在那一行"同源。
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
