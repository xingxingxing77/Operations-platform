package com.dev.mall.admin.risk.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.risk.dto.RiskEvent;
import com.dev.mall.admin.risk.service.RiskEventService;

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
 * 风控事件的后台读取接口——「SQL 拒绝态 / 审计留痕」两个运营面板的输入。
 *
 * <p>落在后台登录态下（{@code /risk/**}，不在 {@code /internal/**} 里）：数据要展示给运营页面，
 * 而内部凭据（{@code X-Mall-Internal-Token}）不能进浏览器端代码（admin 前端有结构测试
 * {@code no-internal-token.test.mjs} 卡着这条）。写事件走内部通道，读取走后台登录态。
 *
 * <p>两个面板共用这一接口：各自传自己的 {@code eventType}——「SQL 拒绝态」传 {@code ai_text2sql}，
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
