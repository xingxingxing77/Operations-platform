package com.dev.mall.admin.marketing.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.marketing.dto.SeckillStockMismatchRow;
import com.dev.mall.admin.marketing.service.SeckillStockAdminService;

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
 * 秒杀库存的<strong>只读</strong>对账接口。
 *
 * <p>与 {@code StockReconcileController} 同一形态：挂在 {@code /internal/} 前缀下，
 * 由 mall-common 的 {@code InternalAuthConfig} 统一要求 {@code X-Mall-Internal-Token}。
 * 本接口只 GET、零写 —— 修正 Redis 余量属于 {@code reconcile} 的职责（CAS 更新并留审计记录），
 * 对账接口只负责把不一致暴露给人工或检测程序查看。
 *
 * <p>为什么不做成 SQL 查询：不一致的两侧一头在 Redis、一头在数据库，单条 SQL 表达不了，
 * 所以沿用 http 取数的方式 —— mall-ai 的检测作业经本接口取行，比对逻辑集中在
 * {@code SeckillStockAdminService#mismatches}，检测侧不需要自己重复实现。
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
