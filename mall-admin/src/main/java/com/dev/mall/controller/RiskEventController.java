package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.RiskEvent;
import com.dev.mall.service.RiskEventService;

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
 * 风控事件的**后台读取口**（批76）—— FA4「SQL 拒绝态 / 审计留痕」两面板的输入。
 *
 * <p>🔴 **落在后台登录态下（{@code /risk/**}，不在 {@code /internal/**} 里）**：这两格是要给运营看的页面，
 * 而内部凭据（{@code X-Mall-Internal-Token}）**进不了浏览器产物**（admin 仓有一条结构判据
 * `no-internal-token.test.mjs` 正卡着这条）。写面才是内部的（闸门自己写），读面是后台的。
 *
 * <p>两面板共用这一条口：各自传自己的 {@code eventType} —— 「SQL 拒绝态」传 {@code ai_text2sql}，
 * 「审计留痕」传 {@code seckill}；不传 = 全部（运维排查时用）。
 */
@Controller
@Hidden
@Tag(name = "RiskEventController", description = "风控事件（审计面）")
@RequestMapping("/risk")
public class RiskEventController {

    @Autowired
    private RiskEventService riskEventService;

    @Operation(summary = "分页取风控事件；eventType / handled 不传 = 不限")
    @RequestMapping(value = "/event/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<RiskEvent>> list(
            @RequestParam(value = "eventType", required = false) String eventType,
            @RequestParam(value = "handled", required = false) Integer handled,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") Integer pageSize) {
        List<RiskEvent> list = riskEventService.list(eventType, handled, pageNum, pageSize);
        return CommonResult.success(CommonPage.restPage(list));
    }
}
