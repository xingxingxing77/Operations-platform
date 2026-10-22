package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.component.AiMarketingCouponWriter;
import com.dev.mall.component.AiOperationsPermission;
import com.dev.mall.component.MarketingCouponBuilder;
import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.service.UmsAdminService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AI 营销建议的确认落库入口：AI 不直接改表或发券，运营人员在后台确认之后才真正写库。
 *
 * <p>落库前必须通过三道校验，缺一不可：
 * <ol>
 *   <li><b>后台登录态</b>（{@code /ai/**} 由 {@code AdminAuthWebConfig} 统一拦截，
 *       本接口不放在 {@code /internal/**} 下）；身份（{@code adminId}）只从会话取，
 *       请求体里没有这个字段，无法伪造。</li>
 *   <li><b>营销权限</b>（{@link AiOperationsPermission}，与 AI 换票接口同一处判定）。</li>
 *   <li><b>服务端重建券参数</b>（{@link MarketingCouponBuilder}）：对请求体逐字段重新校验，
 *       不信任浏览器提交的数据；"限定商品"这一类建议本版本明确拒绝，不做错误映射。</li>
 * </ol>
 *
 * <p>写库复用既有链路，不另开写口：经 {@link AiMarketingCouponWriter} 内部调用现有的
 * {@code SmsCouponService#create}，与后台 {@code POST /coupon/create} 同一条链。
 * {@code discountKind=1}（折扣券）已支持，折扣字段由该 writer 的守卫式写口写入
 * （数据库列缺失时在建券之前就拒绝）。
 * {@code rationale}（建议理由）不写入任何落库字段（券备注由 builder 固定生成）。
 */
@Controller
@Tag(name = "AiMarketingController", description = "AI 营销建议落库（运营确认）")
@RequestMapping("/ai/marketing")
public class AiMarketingController {

    @Autowired
    private UmsAdminService umsAdminService;
    @Autowired
    private AiMarketingCouponWriter couponWriter;

    @Operation(summary = "确认落库一条 AI 营销建议（需后台登录态 + 营销权限；服务端重建券参数）")
    @RequestMapping(value = "/confirm", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> confirm(@RequestBody AiMarketingConfirmRequest request) {
        UserDto user = umsAdminService.getCurrentUserDto();
        if (user == null || user.getId() == null) {
            return CommonResult.failed("OPS_LOGIN_REQUIRED: 未取到后台登录态");
        }
        if (!AiOperationsPermission.granted(user)) {
            return CommonResult.failed(AiOperationsPermission.denyMessage());
        }
        SmsCouponParam param;
        try {
            param = MarketingCouponBuilder.build(request, new Date());
        } catch (IllegalArgumentException e) {
            // 参数重校验失败：把原因原样返回（消息是写给运营看的），不写入任何数据
            return CommonResult.failed(e.getMessage());
        }
        try {
            couponWriter.write(param);
        } catch (IllegalStateException e) {
            // 守卫式写口的拒绝（数据库列缺失 / 影响行数为 0）也原样返回：消息里写清了缺什么、该去找谁
            return CommonResult.failed(e.getMessage());
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("couponId", param.getId());
        data.put("name", param.getName());
        data.put("days", request.days());
        data.put("endTime", param.getEndTime());
        return CommonResult.success(data);
    }
}
