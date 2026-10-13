package com.dev.mall.portal.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.OmsCartItemExample;
import com.dev.mall.model.PmsProduct;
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

import java.math.BigDecimal;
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
        // 🔴 批115（审查修复）：数量先自证。改前不校验 ⇒ 首次插入可落 quantity=NULL 的脏行，
        // 合并分支（下方 existCartItem.getQuantity() + cartItem.getQuantity()）对 null 直接拆箱 NPE；
        // 0/负数则写出一条「0 件/负件」的购物车行，读侧（券分摊 new BigDecimal(quantity)）跟着烂。
        Integer quantity = cartItem.getQuantity();
        if (quantity == null || quantity <= 0) {
            Asserts.fail("购买数量必须大于 0");
        }
        UmsMember currentMember =memberService.getCurrentMember();
        CartSnapshot snapshot = loadVerifiedSnapshot(cartItem);
        // P-25：body 里那些价格/身份列先换成服务端从库里读出来的那一份，再谈落库
        applyServerSnapshot(cartItem, snapshot);
        cartItem.setMemberId(currentMember.getId());
        cartItem.setMemberNickname(currentMember.getNickname());
        cartItem.setDeleteStatus(0);
        OmsCartItem existCartItem = getCartItem(cartItem);
        if (existCartItem == null) {
            cartItem.setCreateDate(new Date());
            count = cartItemMapper.insert(cartItem);
        } else {
            // 合并分支写回的是**旧行对象**（只把数量加上来），这次提交的快照进不了库；
            // 那一行在它自己那次 insert 时已经过 applyServerSnapshot ⇒ 没有"客户端价格趁虚入库"的第二条路。
            cartItem.setModifyDate(new Date());
            existCartItem.setQuantity(existCartItem.getQuantity() + cartItem.getQuantity());
            count = cartItemMapper.updateByPrimaryKey(existCartItem);
        }
        return count;
    }

    /**
     * 批239 · P-42（G-12）：加购 + 回那一行（带 id）。🔴 一行守卫逻辑都不重写 —— 身份覆写、P-29 的"商品真在不在"、
     * 合并分支全走 {@link #add}，这里只是"加完再按同一个条件把那一行读回来"（同一个 {@code getCartItem}，
     * 与加购时判定"是不是已存在那一行"用的是同一份条件）。
     *
     * <p>自调用 {@code add(...)} 不经 Spring 代理 ⇒ 事务形态与改前逐字一致（那条 {@code @Transactional} 本来就写在
     * 接口上，本项目是 CGLIB 类代理，本仓已知它在接口上不生效 —— 本次刻意不动它的形状，免得连带改事务边界）。
     */
    @Override
    public OmsCartItem addAndReturn(OmsCartItem cartItem) {
        add(cartItem);
        OmsCartItem saved = getCartItem(cartItem);
        if (saved == null) {
            Asserts.fail("加购成功但读不到那一行，请到购物车页刷新后重试");
        }
        return saved;
    }

    /**
     * P-29：写侧核一遍入参指向的商品/规格真的在；顺带把取到的两行带出来给 {@link #applyServerSnapshot} 用
     * （分两步写就要查两遍同一张表，而这两列值必须来自**同一次**读取，否则并发改价时会拿到错位的两份）。
     *
     * <p>改前 {@link #add} 拿 {@code productId} 直接插行，任何数字都能插进去 —— 后果不在这一发 200，
     * 而在读侧：那条悬空行会让 {@code /cart/list/promotion} 查不到商品而整页 500（{@code OmsPromotionServiceImpl}
     * 里 P-22-a 那两处 NPE），等于「一个错入参能把这个会员的购物车页长期打死」。写侧挡一道比读侧替它兜便宜。
     *
     * <p>只核两件事：商品行在不在；带规格时该规格是不是属于这个商品（不核就会串商品）。
     * 故意不核 {@code delete_status}/{@code publish_status} —— 那是「能不能下单」的口径，归下单链路，
     * 本卡要堵的只是「一个错入参把购物车页打死」。
     */
    private CartSnapshot loadVerifiedSnapshot(OmsCartItem cartItem) {
        Long productId = cartItem.getProductId();
        if (productId == null) {
            Asserts.fail("请选择商品");
        }
        PmsProduct product = productMapper.selectByPrimaryKey(productId);
        if (product == null) {
            Asserts.fail("商品不存在");
        }
        PmsSkuStock sku = null;
        Long productSkuId = cartItem.getProductSkuId();
        if (productSkuId != null) {
            sku = skuStockMapper.selectByPrimaryKey(productSkuId);
            if (sku == null || !productId.equals(sku.getProductId())) {
                Asserts.fail("商品规格不存在");
            }
        }
        return new CartSnapshot(product, sku);
    }

    /**
     * P-25：加购与换规格（{@link #updateAttr} 内部走的就是 {@link #add}）这两条写口的价格与身份列一律由服务端回填，
     * 客户端那份只代表"我要加这一件"这个意图。
     *
     * <p>改前 {@code POST /cart/add} 收的是 {@code @RequestBody OmsCartItem}，除 memberId 等三列外原样入库
     * ⇒ 09-26 22:3x 现证（{@code .qoder-tmp/b33-p25-probe.py before}）：规格 99（现价 2999.00）提交
     * {@code price=0.01} 之后库里那一行是 {@code price=0.01}、{@code product_name='客户端瞎写的商品名'}、
     * {@code product_category_id=1}（真值 19）、{@code product_sku_code='CLIENT-SKU-CODE'}，
     * 拿它去 {@code /order/calcAmount} 得 {@code totalAmount=0.01 payAmount=0.01}。
     * 🔴 危害不止"一分钱买手机"：{@code productCategoryId} 是<b>分类券判定</b>用的键
     * （{@code SmsCouponProductCategoryRelation}），能改成任何分类就等于让这一行去蹭它不该蹭的券 ——
     * 那才是把 {@code payAmount} 做成负数的来路（{@code 04} 里那条 -199.99 的读数走的正是这一步）。
     *
     * <p>覆盖是<b>无条件</b>的：不做"库里是 NULL 就留着客户端那份"那种兜底，那等于把洞留在最坏的一支上。
     * 现网依据（09-26 只读盘点，{@code .qoder-tmp/b33-null-census.py}）：{@code pms_product} 38 行的
     * name/pic/sub_title/brand_name/product_sn/product_category_id/price <b>全部零 NULL</b>；
     * {@code pms_sku_stock} 96 行的 price/sku_code 零 NULL，唯 {@code sku.pic} 有 54/96 为 NULL
     * ⇒ 只有图这一列单独走「规格图空则用商品图」，这是数据形态决定的，不是给它开的后门。
     * 真出现两张表都没价的商品（现网 0 行）就宁可拒掉这次加购，也不让客户端那个数字进库。
     *
     * <p>{@code productAttr} 故意不覆盖：那是买家勾选的规格描述串（{@code "颜色:白色;内存:64G"}），
     * 服务端没有可派生的等价物，且它不参与金额与券判定。
     */
    private void applyServerSnapshot(OmsCartItem cartItem, CartSnapshot snapshot) {
        PmsProduct product = snapshot.product();
        PmsSkuStock sku = snapshot.sku();
        BigDecimal serverPrice = sku != null && sku.getPrice() != null ? sku.getPrice() : product.getPrice();
        if (serverPrice == null) {
            Asserts.fail("商品价格未设置，暂时无法加入购物车");
        }
        cartItem.setPrice(serverPrice);
        cartItem.setProductName(product.getName());
        cartItem.setProductSubTitle(product.getSubTitle());
        cartItem.setProductCategoryId(product.getProductCategoryId());
        cartItem.setProductBrand(product.getBrandName());
        cartItem.setProductSn(product.getProductSn());
        cartItem.setProductPic(sku == null || sku.getPic() == null || sku.getPic().isBlank()
                ? product.getPic() : sku.getPic());
        if (sku != null) {
            cartItem.setProductSkuCode(sku.getSkuCode());
        }
    }

    /** 这次加购能用到的服务端事实：商品行必在，规格行只在入参带了 {@code productSkuId} 时才有 */
    private record CartSnapshot(PmsProduct product, PmsSkuStock sku) {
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
        // 批341 · A19（台账 plan/09 §6）：与 add():53-56 同形守卫。改前不判空/不判正负 ⇒
        // ?quantity=-5 能把购物车行直接写成负件（下单侧会拒 ⇒ 脏数据档、不是直接资损，
        // 但读侧券分摊 new BigDecimal(quantity) 与列表展示跟着烂；现库活体脏行 0 条）。
        if (quantity == null || quantity <= 0) {
            Asserts.fail("购买数量必须大于 0");
        }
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
