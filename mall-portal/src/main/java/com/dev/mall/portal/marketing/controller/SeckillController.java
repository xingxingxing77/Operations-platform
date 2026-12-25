package com.dev.mall.portal.marketing.controller;

import com.dev.mall.portal.marketing.service.SeckillSessionService;
import com.dev.mall.portal.marketing.service.SeckillTradeService;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.marketing.dto.SeckillGrabParam;
import com.dev.mall.portal.marketing.dto.SeckillGrabResult;
import com.dev.mall.portal.marketing.dto.SeckillMine;
import com.dev.mall.portal.marketing.dto.SeckillPassResult;
import com.dev.mall.portal.marketing.dto.SeckillSession;
import com.dev.mall.portal.member.service.UmsMemberService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * C 端秒杀会场与抢购。登录态由网关强制（/mall-portal/** 不在白名单），
 * 只有 session/{id}/goods 被单独放行以便匿名浏览。
 */
@Controller
@Tag(name = "SeckillController", description = "C端秒杀会场与抢购")
@RequestMapping("/seckill")
public class SeckillController {

    @Autowired
    private SeckillSessionService sessionService;
    @Autowired
    private SeckillTradeService tradeService;
    @Autowired
    private UmsMemberService memberService;

    @Operation(summary = "场次列表（免登录）")
    @RequestMapping(value = "/sessions", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<SeckillSession>> sessions() {
        return CommonResult.success(sessionService.listSessions());
    }

    @Operation(summary = "场次商品列表（免登录）")
    @RequestMapping(value = "/session/{sessionId}/goods", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<SeckillSession> goods(@PathVariable Long sessionId) {
        return CommonResult.success(sessionService.describe(sessionId));
    }

    @Operation(summary = "领取抢购通行证")
    @RequestMapping(value = "/pass", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SeckillPassResult> pass(@RequestBody SeckillGrabParam param) {
        return CommonResult.success(tradeService.issuePass(currentMemberId(), param.getSeckillGoodsId()));
    }

    @Operation(summary = "抢秒杀下单")
    @RequestMapping(value = "/grab", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<SeckillGrabResult> grab(@RequestBody SeckillGrabParam param) {
        return CommonResult.success(tradeService.grab(currentMemberId(), param.getSeckillGoodsId(),
                param.getQuantity(), param.getMemberReceiveAddressId(), param.getPayType(),
                param.getIdempotencyKey(), param.getSourceType()));
    }

    @Operation(summary = "查询我的秒杀结果")
    @RequestMapping(value = "/mine", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<SeckillMine> mine(@RequestParam Long seckillGoodsId) {
        return CommonResult.success(tradeService.mine(currentMemberId(), seckillGoodsId));
    }

    private Long currentMemberId() {
        UmsMember member = memberService.getCurrentMember();
        return member == null ? null : member.getId();
    }
}
