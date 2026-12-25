package com.dev.mall.admin.marketing.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.marketing.dto.SeckillStockView;
import com.dev.mall.admin.marketing.dto.SmsFlashPromotionProduct;
import com.dev.mall.model.SmsFlashPromotionProductRelation;
import com.dev.mall.admin.marketing.service.SeckillStockAdminService;
import com.dev.mall.admin.marketing.service.SmsFlashPromotionProductRelationService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 限时购和商品关系管理Controller
 */
@Controller
@Tag(name = "SmsFlashPromotionProductRelationController", description = "限时购和商品关系管理")
@RequestMapping("/flashProductRelation")
public class SmsFlashPromotionProductRelationController {
    @Autowired
    private SmsFlashPromotionProductRelationService relationService;
    @Autowired
    private SeckillStockAdminService stockAdminService;

    @Operation(summary = "批量选择商品添加关联")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult create(@RequestBody List<SmsFlashPromotionProductRelation> relationList) {
        int count = relationService.create(relationList);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "修改关联相关信息")
    @RequestMapping(value = "/update/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable Long id, @RequestBody SmsFlashPromotionProductRelation relation) {
        int count = relationService.update(id, relation);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "删除关联")
    @RequestMapping(value = "/delete/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult delete(@PathVariable Long id) {
        int count = relationService.delete(id);
        if (count > 0) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "获取管理商品促销信息")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<SmsFlashPromotionProductRelation> getItem(@PathVariable Long id) {
        SmsFlashPromotionProductRelation relation = relationService.getItem(id);
        return CommonResult.success(relation);
    }

    @Operation(summary = "分页查询不同场次关联及商品信息")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<SmsFlashPromotionProduct>> list(@RequestParam(value = "flashPromotionId") Long flashPromotionId,
                                                                   @RequestParam(value = "flashPromotionSessionId") Long flashPromotionSessionId,
                                                                   @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                                   @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        List<SmsFlashPromotionProduct> flashPromotionProductList = relationService.list(flashPromotionId, flashPromotionSessionId, pageSize, pageNum);
        return CommonResult.success(CommonPage.restPage(flashPromotionProductList));
    }

    @Operation(summary = "查看秒杀商品库存余量")
    @RequestMapping(value = "/stock/{seckillGoodsId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<SeckillStockView> stock(@PathVariable Long seckillGoodsId) {
        return CommonResult.success(stockAdminService.stock(seckillGoodsId));
    }

    @Operation(summary = "预热秒杀库存。Redis 键已存在时必须带 expectedRemaining 做 CAS")
    @RequestMapping(value = "/preheat", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SeckillStockView> preheat(@RequestParam Long seckillGoodsId,
                                                  @RequestParam(required = false) Integer expectedRemaining) {
        return CommonResult.success(stockAdminService.preheat(seckillGoodsId, expectedRemaining, currentOperator()));
    }

    @Operation(summary = "校对秒杀库存：按 场次总量 - 未取消已购量 重算余量")
    @RequestMapping(value = "/reconcile", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SeckillStockView> reconcile(@RequestParam Long seckillGoodsId) {
        return CommonResult.success(stockAdminService.reconcile(seckillGoodsId, currentOperator()));
    }

    private String currentOperator() {
        return "admin:" + StpUtil.getLoginIdAsString();
    }
}
