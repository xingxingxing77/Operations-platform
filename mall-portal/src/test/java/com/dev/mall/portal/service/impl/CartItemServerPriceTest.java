package com.dev.mall.portal.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.OmsCartItemMapper;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.service.UmsMemberService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P-25 写侧：{@code POST /cart/add} 的 body 是整个 {@code OmsCartItem}，改前除归属三列外<b>原样入库</b> ——
 * 价格、商品名、<b>分类 id（分类券判定键）</b>、规格码全是客户端说了算。
 *
 * <p>一手改前读数（09-26 22:3x，{@code .qoder-tmp/b33-p25-probe.py before}，真 HTTP + 真库）：
 * 规格 99（现价 2999.00）提交 {@code price=0.01} ⇒ 库里那一行 {@code price=0.01}、
 * {@code product_name='客户端瞎写的商品名'}、{@code product_category_id=1}（真值 19）、
 * {@code product_sku_code='CLIENT-SKU-CODE'}，试算 {@code totalAmount=0.01}。
 *
 * <p>所以这里的判据一律断<b>「等于库里那份」</b>，不是「不等于客户端那份」——
 * 后者在"实现者把值换成任何东西"时都会绿（纪律 #30 同族）。零容器：三条 mapper 全 mock，不碰库。
 *
 * <p>⚠️ 每条用例都必须走 {@link #wired}（它给 mock 重新打桩）：直接复用上一个用例的 service 会读到
 * 上一条留下的桩，与 {@code AuthCodeRateLimitTest} 那条「seq 必须 static」同族。
 */
class CartItemServerPriceTest {

    private static final long PRODUCT_ID = 27L;
    private static final long SKU_ID = 99L;
    private static final String CLIENT_PRICE = "0.01";
    private static final String DB_SKU_PRICE = "2999.00";
    private static final String DB_PRODUCT_PRICE = "2699.00";
    private static final String PRODUCT_PIC = "http://localhost:9000/mall/product.jpg";
    private static final String SKU_PIC = "http://localhost:9000/mall/sku.jpg";

    /** 每个用例一套全新 mock，避免桩跨用例残留 */
    private OmsCartItemServiceImpl wired(String skuPrice, String skuPic, String productPrice) {
        OmsCartItemMapper cartItemMapper = mock(OmsCartItemMapper.class);
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        PmsSkuStockMapper skuStockMapper = mock(PmsSkuStockMapper.class);
        UmsMemberService memberService = mock(UmsMemberService.class);
        OmsCartItemServiceImpl service = new OmsCartItemServiceImpl();
        ReflectionTestUtils.setField(service, "cartItemMapper", cartItemMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "skuStockMapper", skuStockMapper);
        ReflectionTestUtils.setField(service, "memberService", memberService);

        UmsMember member = new UmsMember();
        member.setId(12L);
        member.setNickname("探针会员");
        when(memberService.getCurrentMember()).thenReturn(member);

        PmsProduct product = new PmsProduct();
        product.setId(PRODUCT_ID);
        product.setName("小米8 全面屏游戏智能手机");
        product.setSubTitle("库里副标题");
        product.setPic(PRODUCT_PIC);
        product.setProductCategoryId(19L);
        product.setBrandName("小米");
        product.setProductSn("MI8-001");
        product.setPrice(productPrice == null ? null : new BigDecimal(productPrice));
        when(productMapper.selectByPrimaryKey(PRODUCT_ID)).thenReturn(product);

        PmsSkuStock sku = new PmsSkuStock();
        sku.setId(SKU_ID);
        sku.setProductId(PRODUCT_ID);
        sku.setSkuCode("MI8-64G-BLUE");
        sku.setPic(skuPic);
        sku.setPrice(skuPrice == null ? null : new BigDecimal(skuPrice));
        when(skuStockMapper.selectByPrimaryKey(SKU_ID)).thenReturn(sku);
        when(cartItemMapper.insert(any(OmsCartItem.class))).thenReturn(1);
        return service;
    }

    /** 客户端那一份：价格与身份列全部是瞎写的（这正是改前能得手的东西） */
    private OmsCartItem poisonedRequest() {
        OmsCartItem cartItem = new OmsCartItem();
        cartItem.setProductId(PRODUCT_ID);
        cartItem.setProductSkuId(SKU_ID);
        cartItem.setQuantity(1);
        cartItem.setPrice(new BigDecimal(CLIENT_PRICE));
        cartItem.setProductName("客户端瞎写的商品名");
        cartItem.setProductSubTitle("客户端瞎写的副标题");
        cartItem.setProductPic("member/999999/20260101/deadbeef.png");
        cartItem.setProductCategoryId(1L);
        cartItem.setProductBrand("客户端瞎写的品牌");
        cartItem.setProductSn("CLIENT-SN");
        cartItem.setProductSkuCode("CLIENT-SKU-CODE");
        cartItem.setProductAttr("颜色:白色;内存:64G");
        return cartItem;
    }

    /** wired() 里那个 mapper 拿不到句柄，所以按"哪个 service 用了哪个 mock"重新一一对好 */
    private OmsCartItem insertRowOf(OmsCartItemServiceImpl service) {
        ArgumentCaptor<OmsCartItem> captor = ArgumentCaptor.forClass(OmsCartItem.class);
        OmsCartItemMapper mapper = (OmsCartItemMapper) ReflectionTestUtils.getField(service, "cartItemMapper");
        verify(mapper).insert(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("P-25 判据：入库价必须是规格现价（客户端那个 0.01 一个字节都不许留）")
    void storedPriceIsTheSkuPriceNotTheClientOne() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, null, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        BigDecimal stored = insertRowOf(service).getPrice();
        assertThat(stored).as("🔴 这一列直接决定 totalAmount 与 payAmount").isEqualByComparingTo(DB_SKU_PRICE);
        assertThat(stored).isNotEqualByComparingTo(CLIENT_PRICE);
    }

    @Test
    @DisplayName("P-25 判据：身份列一律换成库里那份；分类 id 是分类券判定键，尤其不许客户端给")
    void identityColumnsComeFromDatabase() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, null, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        OmsCartItem stored = insertRowOf(service);
        assertThat(stored.getProductCategoryId()).as("分类券按这一列判定适用性").isEqualTo(19L);
        assertThat(stored.getProductName()).isEqualTo("小米8 全面屏游戏智能手机");
        assertThat(stored.getProductSubTitle()).isEqualTo("库里副标题");
        assertThat(stored.getProductBrand()).isEqualTo("小米");
        assertThat(stored.getProductSn()).isEqualTo("MI8-001");
        assertThat(stored.getProductSkuCode()).isEqualTo("MI8-64G-BLUE");
    }

    @Test
    @DisplayName("P-25 边界：规格图为空 ⇒ 用商品图（现读 54/96 规格没图，这是常态分支不是边角）")
    void blankSkuPicFallsBackToProductPic() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, null, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        assertThat(insertRowOf(service).getProductPic()).isEqualTo(PRODUCT_PIC);
    }

    @Test
    @DisplayName("P-25 边界：规格带图 ⇒ 用规格图（前一发的对照面，防「空则取商品图」写成「永远取商品图」）")
    void presentSkuPicWinsOverProductPic() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, SKU_PIC, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        assertThat(insertRowOf(service).getProductPic()).isEqualTo(SKU_PIC);
    }

    @Test
    @DisplayName("P-25 保留项：productAttr 不覆盖（买家勾选的规格串，服务端无可派生等价物，且不参与金额与券判定）")
    void productAttrStaysAsClientSentIt() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, null, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        assertThat(insertRowOf(service).getProductAttr()).isEqualTo("颜色:白色;内存:64G");
    }

    @Test
    @DisplayName("P-25 兜底支：两张表都没价 ⇒ 拒掉这次加购，而不是把客户端那个数字当价格存进去")
    void productWithoutAnyPriceIsRejectedAndNothingInserted() {
        OmsCartItemServiceImpl service = wired(null, null, null);

        assertThatThrownBy(() -> service.add(poisonedRequest()))
                .isInstanceOf(ApiException.class)
                .hasMessage("商品价格未设置，暂时无法加入购物车");
        OmsCartItemMapper mapper = (OmsCartItemMapper) ReflectionTestUtils.getField(service, "cartItemMapper");
        verify(mapper, never()).insert(any(OmsCartItem.class));
    }

    @Test
    @DisplayName("P-25 阳性对照：规格没价但商品有价 ⇒ 落商品价（「缺价就拒」不许误伤 SPU 定价那一支）")
    void skuWithoutPriceFallsBackToProductPrice() {
        OmsCartItemServiceImpl service = wired(null, null, DB_PRODUCT_PRICE);

        service.add(poisonedRequest());

        assertThat(insertRowOf(service).getPrice()).isEqualByComparingTo(DB_PRODUCT_PRICE);
    }

    @Test
    @DisplayName("P-25 合并分支：车里已有同一规格时走 updateByPrimaryKey，那次提交的瞎写价也不许进库")
    void mergeBranchKeepsTheExistingRowAndIgnoresThisSubmission() {
        OmsCartItemMapper cartItemMapper = mock(OmsCartItemMapper.class);
        PmsProductMapper productMapper = mock(PmsProductMapper.class);
        PmsSkuStockMapper skuStockMapper = mock(PmsSkuStockMapper.class);
        UmsMemberService memberService = mock(UmsMemberService.class);
        OmsCartItemServiceImpl service = new OmsCartItemServiceImpl();
        ReflectionTestUtils.setField(service, "cartItemMapper", cartItemMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "skuStockMapper", skuStockMapper);
        ReflectionTestUtils.setField(service, "memberService", memberService);
        UmsMember member = new UmsMember();
        member.setId(12L);
        member.setNickname("探针会员");
        when(memberService.getCurrentMember()).thenReturn(member);
        PmsProduct product = new PmsProduct();
        product.setId(PRODUCT_ID);
        product.setName("小米8 全面屏游戏智能手机");
        product.setProductCategoryId(19L);
        product.setPrice(new BigDecimal(DB_PRODUCT_PRICE));
        when(productMapper.selectByPrimaryKey(PRODUCT_ID)).thenReturn(product);
        PmsSkuStock sku = new PmsSkuStock();
        sku.setId(SKU_ID);
        sku.setProductId(PRODUCT_ID);
        sku.setPrice(new BigDecimal(DB_SKU_PRICE));
        when(skuStockMapper.selectByPrimaryKey(SKU_ID)).thenReturn(sku);
        // 已有的那一行：改后写口回填过的正常价
        OmsCartItem existing = new OmsCartItem();
        existing.setId(160L);
        existing.setMemberId(12L);
        existing.setProductId(PRODUCT_ID);
        existing.setProductSkuId(SKU_ID);
        existing.setQuantity(2);
        existing.setPrice(new BigDecimal(DB_SKU_PRICE));
        existing.setProductName("小米8 全面屏游戏智能手机");
        when(cartItemMapper.selectByExample(any())).thenReturn(java.util.List.of(existing));
        when(cartItemMapper.updateByPrimaryKey(any(OmsCartItem.class))).thenReturn(1);

        assertThat(service.add(poisonedRequest())).isEqualTo(1);

        ArgumentCaptor<OmsCartItem> captor = ArgumentCaptor.forClass(OmsCartItem.class);
        verify(cartItemMapper).updateByPrimaryKey(captor.capture());
        verify(cartItemMapper, never()).insert(any(OmsCartItem.class));
        OmsCartItem written = captor.getValue();
        assertThat(written.getQuantity()).as("合并语义：数量相加").isEqualTo(3);
        assertThat(written.getPrice()).as("🔴 这一支写回的是旧行，本次提交的 0.01 无处可进").isEqualByComparingTo(DB_SKU_PRICE);
        assertThat(written.getProductName()).isEqualTo("小米8 全面屏游戏智能手机");
    }

    @Test
    @DisplayName("批115：数量为 null/0/负 ⇒ 拒掉这次加购且一行不落（改前 null 在合并分支拆箱 NPE、0/负 写脏行）")
    void nonPositiveQuantityIsRejectedBeforeAnyWrite() {
        OmsCartItemServiceImpl service = wired(DB_SKU_PRICE, null, DB_PRODUCT_PRICE);

        OmsCartItem nullQty = poisonedRequest();
        nullQty.setQuantity(null);
        assertThatThrownBy(() -> service.add(nullQty))
                .as("null 数量：改前首次插入会落 NULL 脏行、合并分支则拆箱 NPE").isInstanceOf(ApiException.class)
                .hasMessage("购买数量必须大于 0");

        OmsCartItem zeroQty = poisonedRequest();
        zeroQty.setQuantity(0);
        assertThatThrownBy(() -> service.add(zeroQty)).isInstanceOf(ApiException.class).hasMessage("购买数量必须大于 0");

        OmsCartItem negativeQty = poisonedRequest();
        negativeQty.setQuantity(-3);
        assertThatThrownBy(() -> service.add(negativeQty)).isInstanceOf(ApiException.class).hasMessage("购买数量必须大于 0");

        OmsCartItemMapper mapper = (OmsCartItemMapper) ReflectionTestUtils.getField(service, "cartItemMapper");
        verify(mapper, never()).insert(any(OmsCartItem.class));
        verify(mapper, never()).updateByPrimaryKey(any(OmsCartItem.class));
    }
}
