package com.dev.mall.portal.marketing.service.impl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProductFullReduction;
import com.dev.mall.model.PmsProductLadder;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.product.dao.PortalProductDao;
import com.dev.mall.portal.order.dto.CartItemAvailability;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.PromotionProduct;
import com.dev.mall.portal.marketing.service.OmsPromotionService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * 购物车促销计算：按 SPU 分组购物车行，按商品的促销类型（单品促销/打折/满减/无优惠）计算优惠金额，
 * 并给每一行标记可购状态（availability）。
 *
 * <p>关键约束：算不出促销的行（商品或规格已失效）不能丢弃，也不允许抛异常打断整页购物车——
 * 它们按加入购物车时的快照原样返回、优惠记 0，靠 availability 标签区分，让前端能分区展示。
 */
@Service
public class OmsPromotionServiceImpl implements OmsPromotionService {
    @Autowired
    private PortalProductDao portalProductDao;

    @Override
    public List<CartPromotionItem> calcCartPromotion(List<OmsCartItem> cartItemList) {
        //1.先根据productId对CartItem进行分组，以spu为单位进行计算优惠
        Map<Long, List<OmsCartItem>> productCartMap = groupCartItemBySpu(cartItemList);
        //2.查询所有商品的优惠相关信息
        List<PromotionProduct> promotionProductList = getPromotionProductList(cartItemList);
        //3.根据商品促销类型计算商品促销优惠价格
        List<CartPromotionItem> cartPromotionItemList = new ArrayList<>();
        for (Map.Entry<Long, List<OmsCartItem>> entry : productCartMap.entrySet()) {
            Long productId = entry.getKey();
            PromotionProduct promotionProduct = getPromotionProductById(productId, promotionProductList);
            int from = cartPromotionItemList.size();
            List<OmsCartItem> itemList = splitOffUnusable(entry.getValue(), promotionProduct, cartPromotionItemList);
            if (itemList.isEmpty()) {
                // 整组都被摘出去时也必须打标，否则降级行的 availability 会一直是 null 传给前端
                stampAvailability(cartPromotionItemList, from, promotionProduct);
                continue;
            }
            Integer promotionType = promotionProduct.getPromotionType();
            if (promotionIs(promotionType, 1)) {
                //单品促销
                for (OmsCartItem item : itemList) {
                    CartPromotionItem cartPromotionItem = new CartPromotionItem();
                    BeanUtils.copyProperties(item,cartPromotionItem);
                    cartPromotionItem.setPromotionMessage("单品促销");
                    //商品原价-促销价
                    PmsSkuStock skuStock = getOriginalPrice(promotionProduct, item.getProductSkuId());
                    BigDecimal originalPrice = skuStock.getPrice();
                    //单品促销使用原价
                    cartPromotionItem.setPrice(originalPrice);
                    cartPromotionItem.setReduceAmount(originalPrice.subtract(skuStock.getPromotionPrice()));
                    cartPromotionItem.setRealStock(skuStock.getStock()-skuStock.getLockStock());
                    cartPromotionItem.setIntegration(promotionProduct.getGiftPoint());
                    cartPromotionItem.setGrowth(promotionProduct.getGiftGrowth());
                    cartPromotionItemList.add(cartPromotionItem);
                }
            } else if (promotionIs(promotionType, 3)) {
                //打折优惠
                int count = getCartItemCount(itemList);
                PmsProductLadder ladder = getProductLadder(count, promotionProduct.getProductLadderList());
                if(ladder!=null){
                    for (OmsCartItem item : itemList) {
                        CartPromotionItem cartPromotionItem = new CartPromotionItem();
                        BeanUtils.copyProperties(item,cartPromotionItem);
                        String message = getLadderPromotionMessage(ladder);
                        cartPromotionItem.setPromotionMessage(message);
                        //商品原价-折扣*商品原价
                        PmsSkuStock skuStock = getOriginalPrice(promotionProduct,item.getProductSkuId());
                        BigDecimal originalPrice = skuStock.getPrice();
                        BigDecimal reduceAmount = originalPrice.subtract(ladder.getDiscount().multiply(originalPrice));
                        cartPromotionItem.setReduceAmount(reduceAmount);
                        cartPromotionItem.setRealStock(skuStock.getStock()-skuStock.getLockStock());
                        cartPromotionItem.setIntegration(promotionProduct.getGiftPoint());
                        cartPromotionItem.setGrowth(promotionProduct.getGiftGrowth());
                        cartPromotionItemList.add(cartPromotionItem);
                    }
                }else{
                    handleNoReduce(cartPromotionItemList,itemList,promotionProduct);
                }
            } else if (promotionIs(promotionType, 4)) {
                //满减
                BigDecimal totalAmount= getCartItemAmount(itemList,promotionProductList);
                PmsProductFullReduction fullReduction = getProductFullReduction(totalAmount,promotionProduct.getProductFullReductionList());
                //总价为 0 时不能进除法；scale 必须显式给出，否则商只保留被除数的小数位，分摊合计会小于满减额
                if(fullReduction!=null && totalAmount.compareTo(BigDecimal.ZERO)!=0){
                    for (OmsCartItem item : itemList) {
                        CartPromotionItem cartPromotionItem = new CartPromotionItem();
                        BeanUtils.copyProperties(item,cartPromotionItem);
                        String message = getFullReductionPromotionMessage(fullReduction);
                        cartPromotionItem.setPromotionMessage(message);
                        //(商品原价/总价)*满减金额
                        PmsSkuStock skuStock= getOriginalPrice(promotionProduct, item.getProductSkuId());
                        BigDecimal originalPrice = skuStock.getPrice();
                        BigDecimal reduceAmount = originalPrice.divide(totalAmount,6, RoundingMode.HALF_EVEN).multiply(fullReduction.getReducePrice());
                        cartPromotionItem.setReduceAmount(reduceAmount);
                        cartPromotionItem.setRealStock(skuStock.getStock()-skuStock.getLockStock());
                        cartPromotionItem.setIntegration(promotionProduct.getGiftPoint());
                        cartPromotionItem.setGrowth(promotionProduct.getGiftGrowth());
                        cartPromotionItemList.add(cartPromotionItem);
                    }
                }else{
                    handleNoReduce(cartPromotionItemList,itemList,promotionProduct);
                }
            } else {
                //无优惠
                handleNoReduce(cartPromotionItemList, itemList,promotionProduct);
            }
            //本组产出的行统一标记能不能买；只贴标签，不改上面算好的任何金额
            stampAvailability(cartPromotionItemList, from, promotionProduct);
        }
        return cartPromotionItemList;
    }

    /**
     * 把「这一行算不出促销」的行从主流程里摘出去，其余照常计算。
     *
     * <p>不摘会导致 NPE 并让整个购物车接口返回 500：商品行查不到（被物理删除，或购物车里存着
     * {@code product_id} 对不上任何商品的悬空行），以及商品还在但这行的 SKU 已被删、或 {@code product_sku_id} 为 null。
     *
     * <p>摘出的行必须仍然出现在结果里（见 {@link #addAsUnavailable}）：静默丢掉会让前端展示的
     * 购物车数量和实际结算数量对不上，比直接报错更难排查。
     */
    private List<OmsCartItem> splitOffUnusable(List<OmsCartItem> itemList, PromotionProduct promotionProduct,
                                               List<CartPromotionItem> cartPromotionItemList) {
        if (promotionProduct == null) {
            addAsUnavailable(itemList, cartPromotionItemList, "商品已失效");
            return new ArrayList<>();
        }
        // 只有按 SKU 定价的三类促销（单品促销/打折/满减）才需要取 SKU 价格；promotionType 为 0 走「无优惠」分支，
        // 本来就允许没有规格的行（handleNoReduce 对 skuStock 做了判空），不能误标成失效。
        if (!pricedBySku(promotionProduct)) {
            return itemList;
        }
        List<OmsCartItem> usable = new ArrayList<>();
        List<OmsCartItem> unusable = new ArrayList<>();
        for (OmsCartItem item : itemList) {
            if (getOriginalPrice(promotionProduct, item.getProductSkuId()) == null) {
                unusable.add(item);
            } else {
                usable.add(item);
            }
        }
        addAsUnavailable(unusable, cartPromotionItemList, "规格已失效");
        return usable;
    }

    /**
     * 降级行沿用加入购物车那一刻存下的快照（{@code oms_cart_item} 上的 price/productName/productPic/quantity），
     * 优惠记 0；库存不填——{@code realStock} 由「库存−锁定」算出，商品都查不到了就不报数（留 null）。
     */
    private void addAsUnavailable(List<OmsCartItem> itemList, List<CartPromotionItem> cartPromotionItemList, String message) {
        for (OmsCartItem item : itemList) {
            CartPromotionItem cartPromotionItem = new CartPromotionItem();
            BeanUtils.copyProperties(item, cartPromotionItem);
            cartPromotionItem.setPromotionMessage(message);
            cartPromotionItem.setReduceAmount(new BigDecimal(0));
            cartPromotionItemList.add(cartPromotionItem);
        }
    }

    /**
     * 给本组这一轮新产出的行补状态。两个出口都必须经过（包括整组被摘出去时的那条 {@code continue}），
     * 漏掉任何一处都会让降级行带着 null 状态回到前端，前端只能把它当正常行展示，比不分区还糟。
     */
    private void stampAvailability(List<CartPromotionItem> cartPromotionItemList, int from, PromotionProduct promotionProduct) {
        for (int i = from; i < cartPromotionItemList.size(); i++) {
            CartPromotionItem row = cartPromotionItemList.get(i);
            row.setAvailability(availabilityOf(row, promotionProduct));
        }
    }

    /**
     * 判断这一行到底能不能买。只贴标签，不改金额算法——降级行仍按快照计价。
     *
     * <p>判不出来的一律返回 {@link CartItemAvailability#AVAILABLE}：{@code publish_status}/{@code delete_status}/{@code realStock}
     * 读不到只说明没有证据，不代表商品坏了；凭 null 就判失效会把大量正常行误标成失效。
     */
    private CartItemAvailability availabilityOf(CartPromotionItem row, PromotionProduct promotionProduct) {
        if (promotionProduct == null) {
            return CartItemAvailability.PRODUCT_GONE;
        }
        if (Integer.valueOf(1).equals(promotionProduct.getDeleteStatus())) {
            return CartItemAvailability.PRODUCT_GONE;
        }
        if (Integer.valueOf(0).equals(promotionProduct.getPublishStatus())) {
            return CartItemAvailability.PRODUCT_OFF_SHELF;
        }
        if (pricedBySku(promotionProduct) && getOriginalPrice(promotionProduct, row.getProductSkuId()) == null) {
            return CartItemAvailability.SKU_GONE;
        }
        Integer realStock = row.getRealStock();
        Integer quantity = row.getQuantity();
        if (realStock != null && quantity != null && realStock < quantity) {
            return CartItemAvailability.STOCK_SHORT;
        }
        return CartItemAvailability.AVAILABLE;
    }

    /**
     * 「按 SKU 定价算优惠」= 单品促销(1)/打折(3)/满减(4)。
     * 降级计价与行状态判定必须共用这一个判断，否则会出现「金额按可用算、标签却说规格已失效」的自相矛盾。
     */
    private boolean pricedBySku(PromotionProduct promotionProduct) {
        Integer promotionType = promotionProduct.getPromotionType();
        return promotionType != null && (promotionType == 1 || promotionType == 3 || promotionType == 4);
    }

    /**
     * 促销类型判定的唯一入口：{@code promotionType} 是 {@code Integer}，直接 {@code ==} 比较会在自动拆箱时 NPE。
     * {@code pms_product.promotion_type} 列允许为 NULL，且后台建商品不保证写入该值，
     * 一旦为 NULL 整页购物车 / 结算都会 500（用户连能正常结算的那部分也看不到）。
     * {@code PmsPortalProductServiceImpl#detail} 里 {@code ==3}/{@code ==4} 的比较也应走这里。
     *
     * <p>当前数据里还没有 NULL 行，但「列可空 + 写侧不保证写入」意味着风险是潜在的，判空必须常驻。
     */
    public static boolean promotionIs(Integer promotionType, int kind) {
        return promotionType != null && promotionType == kind;
    }

    /**
     * 查询所有商品的优惠相关信息
     */
    private List<PromotionProduct> getPromotionProductList(List<OmsCartItem> cartItemList) {
        List<Long> productIdList = new ArrayList<>();
        for(OmsCartItem cartItem:cartItemList){
            productIdList.add(cartItem.getProductId());
        }
        return portalProductDao.getPromotionProductList(productIdList);
    }

    /**
     * 以spu为单位对购物车中商品进行分组
     */
    private Map<Long, List<OmsCartItem>> groupCartItemBySpu(List<OmsCartItem> cartItemList) {
        Map<Long, List<OmsCartItem>> productCartMap = new TreeMap<>();
        for (OmsCartItem cartItem : cartItemList) {
            List<OmsCartItem> productCartItemList = productCartMap.get(cartItem.getProductId());
            if (productCartItemList == null) {
                productCartItemList = new ArrayList<>();
                productCartItemList.add(cartItem);
                productCartMap.put(cartItem.getProductId(), productCartItemList);
            } else {
                productCartItemList.add(cartItem);
            }
        }
        return productCartMap;
    }

    /**
     * 金额进用户可见句子前剥掉无意义尾零（500.00 显示为 500、7.50 显示为 7.5）。
     * null 维持原语义（StringBuilder 会把 null 写成字面 "null"），不给这条链引入新的失败分支。
     */
    private static String plainAmount(BigDecimal amount) {
        return amount == null ? null : amount.stripTrailingZeros().toPlainString();
    }

    /**
     * 获取满减促销消息
     */
    private String getFullReductionPromotionMessage(PmsProductFullReduction fullReduction) {
        StringBuilder sb = new StringBuilder();
        sb.append("满减优惠：");
        sb.append("满");
        sb.append(plainAmount(fullReduction.getFullPrice()));
        sb.append("元，");
        sb.append("减");
        sb.append(plainAmount(fullReduction.getReducePrice()));
        sb.append("元");
        return sb.toString();
    }

    /**
     * 对没满足优惠条件的商品进行处理
     */
    private void handleNoReduce(List<CartPromotionItem> cartPromotionItemList, List<OmsCartItem> itemList,PromotionProduct promotionProduct) {
        for (OmsCartItem item : itemList) {
            CartPromotionItem cartPromotionItem = new CartPromotionItem();
            BeanUtils.copyProperties(item,cartPromotionItem);
            cartPromotionItem.setPromotionMessage("无优惠");
            cartPromotionItem.setReduceAmount(new BigDecimal(0));
            PmsSkuStock skuStock = getOriginalPrice(promotionProduct,item.getProductSkuId());
            if(skuStock!=null){
                cartPromotionItem.setRealStock(skuStock.getStock()-skuStock.getLockStock());
            }
            cartPromotionItem.setIntegration(promotionProduct.getGiftPoint());
            cartPromotionItem.setGrowth(promotionProduct.getGiftGrowth());
            cartPromotionItemList.add(cartPromotionItem);
        }
    }

    private PmsProductFullReduction getProductFullReduction(BigDecimal totalAmount,List<PmsProductFullReduction> fullReductionList) {
        //按条件从高到低排序
        fullReductionList.sort(new Comparator<PmsProductFullReduction>() {
            @Override
            public int compare(PmsProductFullReduction o1, PmsProductFullReduction o2) {
                //必须用 compareTo 逐值比较：subtract().intValue() 这类向零截断的写法在两档相差不足 1 元时会判成相等，
                // 排序不动，下游"取第一个满足的档"就会按插入顺序取到低档，用户少减钱。
                return o2.getFullPrice().compareTo(o1.getFullPrice());
            }
        });
        for(PmsProductFullReduction fullReduction:fullReductionList){
            //同上：subtract().intValue() >= 0 是向零截断，差不到 1 元也会被算成满足该档
            if(totalAmount.compareTo(fullReduction.getFullPrice())>=0){
                return fullReduction;
            }
        }
        return null;
    }

    /**
     * 获取打折优惠的促销信息
     */
    private String getLadderPromotionMessage(PmsProductLadder ladder) {
        StringBuilder sb = new StringBuilder();
        sb.append("打折优惠：");
        sb.append("满");
        sb.append(ladder.getCount());
        sb.append("件，");
        sb.append("打");
        sb.append(plainAmount(ladder.getDiscount().multiply(new BigDecimal(10))));
        sb.append("折");
        return sb.toString();
    }

    /**
     * 根据购买商品数量获取满足条件的打折优惠策略
     */
    private PmsProductLadder getProductLadder(int count, List<PmsProductLadder> productLadderList) {
        return pickLadder(count, productLadderList);
    }

    /**
     * 先滤掉坏行再命中。后台保存侧有守卫（mall-admin 的 {@code PmsProductServiceImpl#assertLadderRowsUsable}），
     * 这里是算价侧的第二道防线：库里已存在的占位行、被直接 SQL 改坏的行、{@code discount} 为 NULL 的行都不许参与命中。
     *
     * <p>读侧也必须挡的原因：命中条件是「购买数量 >= 行的 count」，而 {@code count=0} 的行对任何数量都成立，
     * 列表里只有它一行时必然命中，优惠额 = 原价 − discount×原价，于是 {@code discount=0} 等于整件免单，
     * {@code discount=NULL} 会在这里 NPE 让结算 500。这类行是后台商品页新增/清空阶梯行时真实会产生的
     * （填的就是 {@code {count:0,discount:0,price:0}}），并非假想。
     */
    static PmsProductLadder pickLadder(int count, List<PmsProductLadder> ladderList) {
        if (ladderList == null || ladderList.isEmpty()) {
            return null;
        }
        List<PmsProductLadder> usable = new ArrayList<>();
        for (PmsProductLadder ladder : ladderList) {
            if (isUsableLadder(ladder)) {
                usable.add(ladder);
            }
        }
        //按数量从大到小排序
        usable.sort((o1, o2) -> o2.getCount() - o1.getCount());
        for (PmsProductLadder productLadder : usable) {
            if (count >= productLadder.getCount()) {
                return productLadder;
            }
        }
        return null;
    }

    /** 一行阶梯价有没有资格拿来算钱：数量从 1 起，折扣取开区间 (0,1)。 */
    static boolean isUsableLadder(PmsProductLadder ladder) {
        if (ladder == null || ladder.getCount() == null || ladder.getCount() < 1) {
            return false;
        }
        BigDecimal discount = ladder.getDiscount();
        return discount != null && discount.signum() > 0 && discount.compareTo(BigDecimal.ONE) < 0;
    }

    /**
     * 获取购物车中指定商品的数量
     */
    private int getCartItemCount(List<OmsCartItem> itemList) {
        int count = 0;
        for (OmsCartItem item : itemList) {
            count += item.getQuantity();
        }
        return count;
    }

    /**
     * 获取购物车中指定商品的总价
     */
    private BigDecimal getCartItemAmount(List<OmsCartItem> itemList, List<PromotionProduct> promotionProductList) {
        BigDecimal amount = new BigDecimal(0);
        for (OmsCartItem item : itemList) {
            //计算出商品原价
            PromotionProduct promotionProduct = getPromotionProductById(item.getProductId(), promotionProductList);
            PmsSkuStock skuStock = getOriginalPrice(promotionProduct,item.getProductSkuId());
            amount = amount.add(skuStock.getPrice().multiply(new BigDecimal(item.getQuantity())));
        }
        return amount;
    }

    /**
     * 获取商品的原价
     */
    private PmsSkuStock getOriginalPrice(PromotionProduct promotionProduct, Long productSkuId) {
        // 没带规格的购物车行（SPU 级）无从按 SKU 定价，按「查不到」处理，避免下面 equals 对 null 调用先抛 NPE
        if (productSkuId == null) {
            return null;
        }
        for (PmsSkuStock skuStock : promotionProduct.getSkuStockList()) {
            if (productSkuId.equals(skuStock.getId())) {
                return skuStock;
            }
        }
        return null;
    }

    /**
     * 根据商品id获取商品的促销信息
     */
    private PromotionProduct getPromotionProductById(Long productId, List<PromotionProduct> promotionProductList) {
        for (PromotionProduct promotionProduct : promotionProductList) {
            if (productId.equals(promotionProduct.getId())) {
                return promotionProduct;
            }
        }
        return null;
    }
}
