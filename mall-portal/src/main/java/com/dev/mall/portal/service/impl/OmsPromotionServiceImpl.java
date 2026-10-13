package com.dev.mall.portal.service.impl;

import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProductFullReduction;
import com.dev.mall.model.PmsProductLadder;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.portal.dao.PortalProductDao;
import com.dev.mall.portal.domain.CartItemAvailability;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.domain.PromotionProduct;
import com.dev.mall.portal.service.OmsPromotionService;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * 促销管理Service实现类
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
                // 整组都被摘出去时也要打标：这条 continue 曾经把降级行的 availability 全留在 null（P-22-b 单测抓到的）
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
            //P-22-b：这一组产出的行统一打「能不能买」，只贴标签，不改上面任何金额
            stampAvailability(cartPromotionItemList, from, promotionProduct);
        }
        return cartPromotionItemList;
    }

    /**
     * P-22-a：把「这一行算不出促销」的行从主流程里摘出去，其余照常计算。
     *
     * <p>改前两处会一路 NPE 成 HTTP 500：商品行查不到（被硬删，或购物车里存着 {@code product_id} 对不上任何商品的悬空行），
     * 以及商品在、但这行的 SKU 已被删／或 {@code product_sku_id} 为 null。症状是整页购物车打不开 ——
     * 用户连能正常结算的另一半都看不到。
     *
     * <p>🔴 摘出的行必须仍然出现在结果里（见 {@link #addAsUnavailable}）：静默丢掉等于把「500」换成「购物车数量和结算数量对不上」，
     * 那是更难查的一种账不平。
     */
    private List<OmsCartItem> splitOffUnusable(List<OmsCartItem> itemList, PromotionProduct promotionProduct,
                                               List<CartPromotionItem> cartPromotionItemList) {
        if (promotionProduct == null) {
            addAsUnavailable(itemList, cartPromotionItemList, "商品已失效");
            return new ArrayList<>();
        }
        // 只有按 SKU 定价算优惠的那三类（单品促销/打折/满减）会去取 SKU 价格；promotionType 为 0 走「无优惠」那条，
        // 它本来就容得下没有规格的行（handleNoReduce 判了 skuStock 为空），不必给人家扣一顶「失效」的帽子。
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
     * 优惠记 0；🔴 库存不填 —— {@code realStock} 是「库存−锁定」算出来的，商品都查不到了就没资格报数（留 null）。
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
     * 给本组这一轮新产出的行打状态。🔴 两处出口都要过（整组被摘出去时那条 {@code continue} 也要），
     * 漏一处就是「降级行带着 null 状态回到前端」——前端只能当它正常行，比不分区还糟。
     */
    private void stampAvailability(List<CartPromotionItem> cartPromotionItemList, int from, PromotionProduct promotionProduct) {
        for (int i = from; i < cartPromotionItemList.size(); i++) {
            CartPromotionItem row = cartPromotionItemList.get(i);
            row.setAvailability(availabilityOf(row, promotionProduct));
        }
    }

    /**
     * P-22-b：这一行到底能不能买。只贴标签，上面那套金额算法一行都不改（改了就会撞回批31 钉的「降级行仍按快照计价」）。
     *
     * <p>🔴 判不出来的一律回 {@link CartItemAvailability#AVAILABLE}：{@code publish_status}/{@code delete_status}/{@code realStock}
     * 读不到是「没有这个证据」，不是「它坏了」—— 凭 null 判失效会把一整車好行赶进失效区。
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
     * 🔴 批31 的降级判定与 P-22-b 的状态判定必须共用这一个口径，否则会出现「金额按可用算、标签说规格已失效」这种自己打自己的车。
     */
    private boolean pricedBySku(PromotionProduct promotionProduct) {
        Integer promotionType = promotionProduct.getPromotionType();
        return promotionType != null && (promotionType == 1 || promotionType == 3 || promotionType == 4);
    }

    /**
     * 批338 · 促销类型判定的唯一落点：改前三处都写 {@code promotionType == 1} 这种**拆箱**比较，
     * 而 {@code pms_product.promotion_type} 是 {@code int(1) NULL DEFAULT NULL}（{@code document/sql/mall.sql:1125}）
     * 且后台建商品时不保证写它 ⇒ 一旦为 NULL 就 NPE，症状是**整页购物车 / 结算 500**（用户连能正常结算的另一半都看不到）。
     * 同族坑：{@code PmsPortalProductServiceImpl#detail} 里那两处 {@code ==3}/{@code ==4} 也一并走这里。
     *
     * <p>⚠️ 现库读数（2026-10-13 18:0x，本机 {@code cm-mysql} 的 mall 库）：`promotion_type IS NULL` 目前 **0 行**
     * ⇒ 这一条是**潜在**（列可空 + 写侧不保证 = 形状缺陷），不是今天的活体故障；如实登记。
     */
    static boolean promotionIs(Integer promotionType, int kind) {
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
     * P-38：金额进用户可见句子前剥掉无意义尾零（`500.00` ⇒ `500`、`7.50` ⇒ `7.5`）。
     * ⚠️ null 维持改前语义（`StringBuilder` 对 null 仍写出 "null" 字面），⛔ 不给这条链引入新的失败面。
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
                //P-30 同族：改前是 `.subtract(...).intValue()`，两档相差不足 1 元时被截成"相等"⇒ 排序不动，
                // 下游那个"取第一个满足的档"就会按插入顺序取到**低档**（用户少减钱）。compareTo 才是逐值比。
                return o2.getFullPrice().compareTo(o1.getFullPrice());
            }
        });
        for(PmsProductFullReduction fullReduction:fullReductionList){
            //🔴 同上：`totalAmount.subtract(fullPrice).intValue() >= 0` 是向零截断 ⇒ 差不到 1 元也算满足该档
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
     * 批336 · 先滤掉坏行再命中（写侧守卫 = mall-admin 的 {@code PmsProductServiceImpl#assertLadderRowsUsable}，
     * 这一份是算价这侧的下网：库里已经存在的占位行、被直接 SQL 改坏的行、{@code discount} 为 NULL 的行都不许参与命中）。
     *
     * <p>为什么读侧也必须挡：命中条件是「购买数量 >= 行的 count」，而 {@code count=0} 的行对任何数量都成立；
     * 列表里只有它一行时必然命中 ⇒ 优惠额 = 原价 − discount×原价 ⇒
     * {@code discount=0} 就是<b>整件免单</b>，{@code discount=NULL} 就是这里 NPE 成结算 500。
     * 两种行都是后台商品页的既有产物（新增/删空阶梯行时填的就是 {@code {count:0,discount:0,price:0}}），不是假想。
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
        // 没带规格的购物车行（SPU 级）无从按 SKU 定价 ⇒ 按「查不到」处理，别让 equals 先炸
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
