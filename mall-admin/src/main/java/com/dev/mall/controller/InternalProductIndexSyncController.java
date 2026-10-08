package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.EsSyncFailRow;
import com.dev.mall.dto.EsSyncReplayResult;
import com.dev.mall.service.ProductIndexSyncService;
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
 * ES 单条同步的<strong>失败账</strong>读与重放（批24；表 {@code pms_es_sync_fail_log}）。
 *
 * <p>为什么要有这一对：批21 乙档把「刷不动」处理成「只告警」，代价是<strong>没人能问出 ES 现在欠谁一次刷新</strong>
 * —— 丢了哪几个商品只留在日志文本里。这张表把那句日志落成行，本端点把那张表露出来。
 * 取舍与代价记 {@code docs/decisions.md}（D54），机制仍见 D53。
 *
 * <p>挂 {@code /internal/} 前缀 = 由 mall-common 的 {@code InternalAuthConfig} 统一要
 * {@code X-Mall-Internal-Token}（与 {@code InternalProductSkuController}、{@code StockReconcileController} 同一理由：
 * 不靠人记得逐端点登记）。🔴 因此<strong>页面调不到、也不该调</strong>：重放是给运维/巡检用的，不是给前台用户的。
 */
@Controller
@Hidden
@Tag(name = "InternalProductIndexSyncController", description = "ES 单条同步失败账与重放（内部接口）")
@RequestMapping("/internal/product/index-sync")
public class InternalProductIndexSyncController {

    /** 单次最多读多少行：失败账可能被反复重放撑大，端点不返回无界结果。 */
    private static final int MAX_LIMIT = 200;

    @Autowired
    private ProductIndexSyncService indexSyncService;

    @Operation(summary = "读 ES 同步失败账；status 省略=全部，PENDING=ES 还欠谁一次刷新")
    @RequestMapping(value = "/failures", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<EsSyncFailRow>> failures(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        return CommonResult.success(indexSyncService.listFailures(normalizeStatus(status), capped(limit)));
    }

    @Operation(summary = "把 PENDING 的商品重新入队刷一次（异步；刷成功自动销账）")
    @RequestMapping(value = "/replay", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<EsSyncReplayResult> replay(@RequestParam(defaultValue = "50") int limit) {
        return CommonResult.success(indexSyncService.replayPending(capped(limit)));
    }

    /** 只认这两个取值；写别的（含空串）一律当"不限状态"，避免把拼错的 status 静默当成一个查不到任何行的条件。 */
    private static String normalizeStatus(String status) {
        if (status == null) {
            return null;
        }
        String trimmed = status.trim();
        if ("PENDING".equalsIgnoreCase(trimmed)) {
            return "PENDING";
        }
        if ("RESOLVED".equalsIgnoreCase(trimmed)) {
            return "RESOLVED";
        }
        return null;
    }

    private static int capped(int limit) {
        return limit <= 0 ? 50 : Math.min(limit, MAX_LIMIT);
    }
}
