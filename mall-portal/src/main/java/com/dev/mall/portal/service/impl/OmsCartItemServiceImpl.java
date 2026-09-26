package com.dev.mall.portal.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.OmsCartItemExample;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.CartProduct;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.service.OmsCartItemService;
import com.dev.mall.portal.service.OmsPromotionService;
import com.dev.mall.portal.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 购物车管理Service实现类
 */
@Service
public class OmsCartItemServiceImpl implements OmsCartItemService {
    @Autowired
    private OmsCartItemMapper cartItemMapper;
    @Autowired
    private PortalProductDao productDao;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsSkuStockMapper skuStockMapper;
    @Autowired
    private OmsPromotionService promotionService;
    @Autowired
    private UmsMemberService memberService;

    @Override
    public int add(OmsCartItem cartItem) {
        int count;
        UmsMember currentMember =memberService.getCurrentMember();
        requireProductExists(cartItem);
        cartItem.setMemberId(currentMember.getId());
        cartItem.setMemberNickname(currentMember.getNickname());
        cartItem.setDeleteStatus(0);
        OmsCartItem existCartItem = getCartItem(cartItem);
        if (existCartItem == null) {
            cartItem.setCreateDate(new Date());
            count = cartItemMapper.insert(cartItem);
        } else {
            cartItem.setModifyDate(new Date());
            existCartItem.setQuantity(existCartItem.getQuantity() + cartItem.getQuantity());
            count = cartItemMapper.updateByPrimaryKey(existCartItem);
        }
        return count;
    }

    /**
     * P-29：写侧核一遍入参指向的商品/规格真的在。
     *
     * <p>改前 {@link #add} 拿 {@code productId} 直接插行，任何数字都能插进去 —— 后果不在这一发 200，
     * 而在读侧：那条悬空行会让 {@code /cart/list/promotion} 查不到商品而整页 500（{@code OmsPromotionServiceImpl}
     * 里 P-22-a 那两处 NPE），等于「一个错入参能把这个会员的购物车页长期打死」。写侧挡一道比读侧替它兜便宜。
     *
     * <p>只核两件事：商品行在不在；带规格时该规格是不是属于这个商品（不核就会串商品）。
     * 故意不核 {@code delete_status}/{@code publish_status} —— 那是「能不能下单」的口径，归下单链路，
     * 本卡要堵的只是「一个错入参把购物车页打死」。
     */
    private void requireProductExists(OmsCartItem cartItem) {
        Long productId = cartItem.getProductId();
        if (productId == null) {
            Asserts.fail("请选择商品");
        }
        if (productMapper.selectByPrimaryKey(productId) == null) {
            Asserts.fail("商品不存在");
        }
        Long productSkuId = cartItem.getProductSkuId();
        if (productSkuId != null) {
            PmsSkuStock skuStock = skuStockMapper.selectByPrimaryKey(productSkuId);
            if (skuStock == null || !productId.equals(skuStock.getProductId())) {
                Asserts.fail("商品规格不存在");
            }
        }
    }

    /**
     * 根据会员id,商品id和规格获取购物车中商品
     */
    private OmsCartItem getCartItem(OmsCartItem cartItem) {
        OmsCartItemExample example = new OmsCartItemExample();
        OmsCartItemExample.Criteria criteria = example.createCriteria().andMemberIdEqualTo(cartItem.getMemberId())
                .andProductIdEqualTo(cartItem.getProductId()).andDeleteStatusEqualTo(0);
        if (cartItem.getProductSkuId()!=null) {
            criteria.andProductSkuIdEqualTo(cartItem.getProductSkuId());
        }
        List<OmsCartItem> cartItemList = cartItemMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(cartItemList)) {
            return cartItemList.get(0);
        }
        return null;
    }

    @Override
    public List<OmsCartItem> list(Long memberId) {
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andDeleteStatusEqualTo(0).andMemberIdEqualTo(memberId);
        return cartItemMapper.selectByExample(example);
    }

    @Override
    public List<CartPromotionItem> listPromotion(Long memberId, List<Long> cartIds) {
        List<OmsCartItem> cartItemList = list(memberId);
        if(CollUtil.isNotEmpty(cartIds)){
            cartItemList = cartItemList.stream().filter(item->cartIds.contains(item.getId())).collect(Collectors.toList());
        }
        List<CartPromotionItem> cartPromotionItemList = new ArrayList<>();
        if(!CollectionUtils.isEmpty(cartItemList)){
            cartPromotionItemList = promotionService.calcCartPromotion(cartItemList);
        }
        return cartPromotionItemList;
    }

    @Override
    public int updateQuantity(Long id, Long memberId, Integer quantity) {
        OmsCartItem cartItem = new OmsCartItem();
        cartItem.setQuantity(quantity);
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andDeleteStatusEqualTo(0)
                .andIdEqualTo(id).andMemberIdEqualTo(memberId);
        return cartItemMapper.updateByExampleSelective(cartItem, example);
    }

    @Override
    public int delete(Long memberId, List<Long> ids) {
        OmsCartItem record = new OmsCartItem();
        record.setDeleteStatus(1);
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andIdIn(ids).andMemberIdEqualTo(memberId);
        return cartItemMapper.updateByExampleSelective(record, example);
    }

    @Override
    public CartProduct getCartProduct(Long productId) {
        return productDao.getCartProduct(productId);
    }

    @Override
    public int updateAttr(OmsCartItem cartItem) {
        //删除原购物车信息：必须带上归属条件，否则任何会员都能把别人的购物车项置为已删除
        UmsMember currentMember = memberService.getCurrentMember();
        OmsCartItem updateCart = new OmsCartItem();
        updateCart.setModifyDate(new Date());
        updateCart.setDeleteStatus(1);
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andIdEqualTo(cartItem.getId())
                .andMemberIdEqualTo(currentMember.getId()).andDeleteStatusEqualTo(0);
        int count = cartItemMapper.updateByExampleSelective(updateCart, example);
        if (count == 0) {
            //不是本人的购物车项：既不新增，也不返回成功（控制器按 count>0 判定）
            return 0;
        }
        cartItem.setId(null);
        add(cartItem);
        return count;
    }

    @Override
    public int clear(Long memberId) {
        OmsCartItem record = new OmsCartItem();
        record.setDeleteStatus(1);
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andMemberIdEqualTo(memberId);
        return cartItemMapper.updateByExampleSelective(record,example);
    }
}
