package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.SeckillStockMismatchRow;
import com.dev.mall.service.SeckillStockAdminService;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * 秒杀库存的**只读**对账入口（MO-M2d · 08 C-2 检测面）。
 *
 * <p>与 {@code StockReconcileController}（C-1）同形：挂在 {@code /internal/} 前缀下
 * （mall-common 的 {@code InternalAuthConfig} 统一要 {@code X-Mall-Internal-Token}），
 * 只 GET、零写 —— Redis 余量的重推归 {@code reconcile}（CAS + 审计行），对账口只让人/检测器看见。
 *
 * <p>为什么不给 SQL 规则：不一致的两侧一头在 Redis 一头在 DB，SQL 表达不了 ⇒ 照 C-1 的
 * 「http 取数器」形制（mall-ai 检测器经本口取行，⛔ 不重写比对逻辑）。
 */
@Controller
@Hidden
@Tag(name = "InternalSeckillStockController", description = "秒杀库存只读对账（内部接口）")
@RequestMapping("/internal/seckill/stock")
public class InternalSeckillStockController {

    @Autowired
    private SeckillStockAdminService seckillStockAdminService;

    @Operation(summary = "列出活动场次中 Redis 余量与 DB 目标不一致的关联（只读对账）")
    @RequestMapping(value = "/mismatches", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<SeckillStockMismatchRow>> mismatches(
            @RequestParam(value = "limit", required = false, defaultValue = "200") Integer limit) {
        return CommonResult.success(seckillStockAdminService.mismatches(limit));
    }
}
