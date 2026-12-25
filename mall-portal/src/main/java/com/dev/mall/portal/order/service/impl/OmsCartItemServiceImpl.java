package com.dev.mall.portal.order.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.OmsCartItemExample;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.order.dto.CartGroupResult;
import com.dev.mall.portal.order.dto.CartMerchantGroup;
import com.dev.mall.portal.order.dto.CartProduct;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.order.service.OmsCartItemService;
import com.dev.mall.portal.marketing.service.OmsPromotionService;
import com.dev.mall.portal.member.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 购物车管理 Service 实现类。
 *
 * <p>关键约束：加购/换规格写口的价格、商品名、分类等列一律以服务端从库里读到的快照回填，
 * 客户端提交的对应字段不落库（否则可伪造价格与分类，进而蹭到不该有的分类优惠券）；
 * 商品与规格的存在性在写侧校验，避免悬空购物车行把读侧页面打死。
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
    @Autowired
    private UmsMerchantMapper umsMerchantMapper;

    /** 加购：数量校验与服务端快照回填之后，同商品同规格的已有行做数量合并。 */
    @Override
    public int add(OmsCartItem cartItem) {
        int count;
        // 数量先校验：不校验的话首次插入可能落 quantity=NULL 的脏行，
        // 合并分支（下方 existCartItem.getQuantity() + cartItem.getQuantity()）对 null 直接拆箱 NPE；
        // 0/负数则会写出"0 件/负件"的购物车行，读侧（优惠券分摊 new BigDecimal(quantity)）跟着出错。
        Integer quantity = cartItem.getQuantity();
        if (quantity == null || quantity <= 0) {
            Asserts.fail("购买数量必须大于 0");
        }
        UmsMember currentMember =memberService.getCurrentMember();
        CartSnapshot snapshot = loadVerifiedSnapshot(cartItem);
        // 价格/商品身份等列先替换为服务端从库里读出的快照，再落库（见 applyServerSnapshot）
        applyServerSnapshot(cartItem, snapshot);
        cartItem.setMemberId(currentMember.getId());
        cartItem.setMemberNickname(currentMember.getNickname());
        cartItem.setDeleteStatus(0);
        OmsCartItem existCartItem = getCartItem(cartItem);
        if (existCartItem == null) {
            cartItem.setCreateDate(new Date());
            count = cartItemMapper.insert(cartItem);
        } else {
            // 合并分支写回的是旧行对象（只累加数量），本次提交的快照不落库；
            // 该行在首次 insert 时已经过 applyServerSnapshot，不存在"客户端价格趁虚入库"的第二条路。
            cartItem.setModifyDate(new Date());
            existCartItem.setQuantity(existCartItem.getQuantity() + cartItem.getQuantity());
            count = cartItemMapper.updateByPrimaryKey(existCartItem);
        }
        return count;
    }

    /**
     * 加购并返回落库后的那一行（带 id）。不重写任何守卫逻辑——身份覆写、商品存在性校验、
     * 合并分支全部复用 {@link #add}，这里只是加完后按同一个 {@code getCartItem} 条件把那一行读回来
     * （与加购时判定"是否已存在那一行"用的是同一份条件）。
     *
     * <p>注意自调用 {@code add(...)} 不经过 Spring 代理：{@code @Transactional} 写在接口上，
     * 而本项目使用 CGLIB 类代理，接口上的注解对它不生效——保持现状不改，避免连带改变事务边界。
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
     * 在写侧核验入参指向的商品/规格确实存在，并把查到的两行带出来给 {@link #applyServerSnapshot} 使用
     * （商品与规格的值必须来自同一次读取，否则并发改价时会拿到错位的两份）。
     *
     * <p>没有这道校验时 {@link #add} 拿 {@code productId} 直接插行，任何数字都能插进去——
     * 后果不在写入本身，而在读侧：悬空行会让 {@code /cart/list/promotion} 查不到商品而整页 500
     * （{@code OmsPromotionServiceImpl} 里的空指针），等于一个错误入参能把该会员的购物车页长期打死。
     * 在写侧挡一道比在读侧替它兜底更便宜。
     *
     * <p>只核两件事：商品行存在；带规格时该规格属于这个商品（不核会串到别的商品）。
     * 故意不核 {@code delete_status}/{@code publish_status}——那属于"能不能下单"的判断，归下单链路管，
     * 这里要堵的只是"一个错误入参把购物车页打死"。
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
     * 加购与换规格（{@link #updateAttr} 内部走的就是 {@link #add}）这两条写口的价格与身份列一律由服务端回填，
     * 客户端提交的那份只代表"我要加这一件"的意图。
     *
     * <p>若把 {@code POST /cart/add} 的请求体原样入库，客户端可以提交 {@code price=0.01}、
     * 伪造 {@code product_name}/{@code product_sku_code}，用一分钱的价格通过 {@code /order/calcAmount}
     * 算出等额的低应付金额。危害不止低价买贵物：{@code productCategoryId} 是<b>分类优惠券判定</b>用的键
     * （{@code SmsCouponProductCategoryRelation}），能改成任意分类就等于让这一行去蹭它不该蹭的券，
     * 甚至把 {@code payAmount} 做成负数。
     *
     * <p>覆盖是<b>无条件</b>的：不做"库里是 NULL 就保留客户端那份"的兜底——那等于把洞留在最坏的一支上。
     * {@code pms_product} 的名称/图片/副标题/品牌/货号/分类/价格与 {@code pms_sku_stock} 的价格/编码
     * 在正常数据里都不为 NULL，唯一例外是 {@code sku.pic} 可能为空，所以只有图片单独走
     * "规格图空则用商品图"；这是数据形态决定的，不是给客户端开的后门。
     * 真出现两处都取不到价格的商品，宁可拒绝本次加购，也不让客户端提交的数字进库。
     *
     * <p>{@code productAttr} 故意不覆盖：那是买家勾选的规格描述串（如 {@code "颜色:白色;内存:64G"}），
     * 服务端没有可派生的等价物，且它不参与金额与优惠券判定。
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
        // 归属快照只取商品当前归属，客户端在 body 里自报的 merchantId 被无条件覆盖
        cartItem.setMerchantId(normalizeMerchantId(product.getMerchantId()));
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

    /**
     * 按商家分组返回购物车：先取当前会员带促销的行，再按行上的归属快照分组。
     * 组按 merchantId 升序、组内按购物车行 id 升序，保证同一份购物车每次返回顺序稳定。
     */
    @Override
    public CartGroupResult listGrouped(Long memberId) {
        List<CartPromotionItem> cartItemList = listPromotion(memberId, null);
        Map<Long, List<CartPromotionItem>> byMerchant = new TreeMap<>();
        for (CartPromotionItem item : cartItemList) {
            byMerchant.computeIfAbsent(normalizeMerchantId(item.getMerchantId()), key -> new ArrayList<>()).add(item);
        }
        Map<Long, String> merchantNameCache = new HashMap<>();
        List<CartMerchantGroup> groups = new ArrayList<>();
        BigDecimal totalSubtotal = BigDecimal.ZERO;
        for (Map.Entry<Long, List<CartPromotionItem>> entry : byMerchant.entrySet()) {
            List<CartPromotionItem> groupItems = entry.getValue();
            groupItems.sort(Comparator.comparing(item -> item.getId() == null ? 0L : item.getId()));
            BigDecimal subtotal = BigDecimal.ZERO;
            for (CartPromotionItem item : groupItems) {
                subtotal = subtotal.add(cartItemSubtotal(item));
            }
            CartMerchantGroup group = new CartMerchantGroup();
            group.setMerchantId(entry.getKey());
            group.setMerchantName(merchantName(entry.getKey(), merchantNameCache));
            group.setItems(groupItems);
            group.setSubtotal(subtotal);
            groups.add(group);
            totalSubtotal = totalSubtotal.add(subtotal);
        }
        CartGroupResult result = new CartGroupResult();
        result.setGroups(groups);
        result.setTotalSubtotal(totalSubtotal);
        return result;
    }

    /** 一条购物车行的券前小计：（单价 − 单件活动优惠）× 数量。 */
    private BigDecimal cartItemSubtotal(CartPromotionItem item) {
        BigDecimal price = item.getPrice() == null ? BigDecimal.ZERO : item.getPrice();
        BigDecimal reduce = item.getReduceAmount() == null ? BigDecimal.ZERO : item.getReduceAmount();
        int quantity = item.getQuantity() == null ? 0 : item.getQuantity();
        return price.subtract(reduce).multiply(BigDecimal.valueOf(quantity));
    }

    private long normalizeMerchantId(Long merchantId) {
        return merchantId == null ? MerchantConstant.PLATFORM_MERCHANT_ID : merchantId;
    }

    /** 与门户/搜索一致：0 展示「平台自营」，其余查 ums_merchant.name，查不到展示「未知商家」。 */
    private String merchantName(long merchantId, Map<Long, String> cache) {
        return cache.computeIfAbsent(merchantId, id -> {
            if (id == MerchantConstant.PLATFORM_MERCHANT_ID) {
                return MerchantConstant.PLATFORM_MERCHANT_NAME;
            }
            UmsMerchant merchant = umsMerchantMapper.selectByPrimaryKey(id);
            return merchant != null && merchant.getName() != null && !merchant.getName().isBlank()
                    ? merchant.getName() : "未知商家";
        });
    }

    @Override
    public List<OmsCartItem> list(Long memberId) {
        OmsCartItemExample example = new OmsCartItemExample();
        example.createCriteria().andDeleteStatusEqualTo(0).andMemberIdEqualTo(memberId);
        return cartItemMapper.selectByExample(example);
    }

    /** 查询购物车并计算促销信息；cartIds 非空时只对选中的购物车项计算。 */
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

    /** 修改购物车项数量：只允许本人未删除的行，数量必须为正。 */
    @Override
    public int updateQuantity(Long id, Long memberId, Integer quantity) {
        // 与 add() 开头同形守卫：不判空/不判正负的话，quantity=-5 能把购物车行直接写成负件
        // （下单侧会拒，不构成直接资损，但读侧优惠券分摊 new BigDecimal(quantity) 与列表展示跟着出错）。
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

    /** 换规格：软删原购物车项后按新规格重新加购；原行不属于当前会员时不做任何修改。 */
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
