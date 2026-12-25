package com.dev.mall.portal.order.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.OmsCartItem;
import com.dev.mall.portal.order.dto.CartGroupResult;
import com.dev.mall.portal.order.dto.CartProduct;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.order.service.OmsCartItemService;
import com.dev.mall.portal.member.service.UmsMemberService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 购物车管理 Controller。列表、改数量、删除、清空等操作均以当前登录会员为操作主体。
 */
@Controller
@Tag(name = "OmsCartItemController", description = "购物车管理")
@RequestMapping("/cart")
public class OmsCartItemController {
    @Autowired
    private OmsCartItemService cartItemService;
    @Autowired
    private UmsMemberService memberService;

    @Operation(summary = "添加商品到购物车")
    @RequestMapping(value = "/add", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult add(@RequestBody OmsCartItem cartItem) {
        // 旧版本这里只返回影响行数一个数字，前端加购后拿不到 cartId，只能按 productId+productSkuId 反查购物车。
        // data 由数字改为对象是响应形状变更，两侧前端都不消费旧数字：H5 商品页只读 res.message，PC 商品页直接丢弃返回值。
        // 旧键 count 保留（值语义不变，仍表示影响行数），新增 cartId/quantity/productSkuId 三个可读字段。
        OmsCartItem saved = cartItemService.addAndReturn(cartItem);
        if (saved == null || saved.getId() == null) {
            return CommonResult.failed();
        }
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("count", 1);
        data.put("cartId", saved.getId());
        data.put("quantity", saved.getQuantity());
        data.put("productSkuId", saved.getProductSkuId());
        return CommonResult.success(data);
    }

    @Operation(summary = "获取某个会员的购物车列表")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<OmsCartItem>> list() {
        List<OmsCartItem> cartItemList = cartItemService.list(memberService.getCurrentMember().getId());
        return CommonResult.success(cartItemList);
    }

    @Operation(summary = "获取某个会员的购物车列表（按商家分组）")
    @RequestMapping(value = "/grouped", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CartGroupResult> grouped() {
        // 归属只取当前登录会员，query 里自报的 merchantId 不参与分组
        CartGroupResult result = cartItemService.listGrouped(memberService.getCurrentMember().getId());
        return CommonResult.success(result);
    }

    @Operation(summary = "获取某个会员的购物车列表,包括促销信息")
    @RequestMapping(value = "/list/promotion", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<CartPromotionItem>> listPromotion(@RequestParam(required = false) List<Long> cartIds) {
        List<CartPromotionItem> cartPromotionItemList = cartItemService.listPromotion(memberService.getCurrentMember().getId(), cartIds);
        return CommonResult.success(cartPromotionItemList);
    }

    @Operation(summary = "修改购物车中某个商品的数量")
    @RequestMapping(value = "/update/quantity", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult updateQuantity(@RequestParam Long id,
                                       @RequestParam Integer quantity) {
        int count = cartItemService.updateQuantity(id, memberService.getCurrentMember().getId(), quantity);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "获取购物车中某个商品的规格,用于重选规格")
    @RequestMapping(value = "/getProduct/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CartProduct> getCartProduct(@PathVariable Long productId) {
        CartProduct cartProduct = cartItemService.getCartProduct(productId);
        return CommonResult.success(cartProduct);
    }

    @Operation(summary = "修改购物车中商品的规格")
    @RequestMapping(value = "/update/attr", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateAttr(@RequestBody OmsCartItem cartItem) {
        int count = cartItemService.updateAttr(cartItem);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "删除购物车中的某个商品")
    @RequestMapping(value = "/delete", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult delete(@RequestParam("ids") List<Long> ids) {
        int count = cartItemService.delete(memberService.getCurrentMember().getId(), ids);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "清空购物车")
    @RequestMapping(value = "/clear", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult clear() {
        int count = cartItemService.clear(memberService.getCurrentMember().getId());
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }
}
