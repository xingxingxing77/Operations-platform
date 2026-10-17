package com.dev.mall.portal.ai;

import com.dev.mall.common.api.CommonResult;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * mall-ai 侧回调校验票的内部接口（批66-2 的另一半）。
 *
 * <p>守卫不在这里写：{@code /internal/**} 由 {@code mall-common} 的
 * {@link com.dev.mall.common.security.InternalAuthInterceptor} 统一拦（D41），
 * 缺 {@code X-Mall-Internal-Token} 直接 401，凭据不替代登录态那条老规矩在这里同样成立 ——
 * 这里只回答「这张票我发过吗、还没过期吧」，不回答「调用方是谁」。
 */
@Controller
@Hidden
@Tag(name = "AiTicketInternalController", description = "AI 短期票校验（服务间）")
@RequestMapping("/internal/ai/ticket")
public class AiTicketInternalController {

    @Autowired
    private AiTicketService aiTicketService;

    @Operation(summary = "校验 AI 短期票（内部接口：需 X-Mall-Internal-Token）")
    @RequestMapping(value = "/verify", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<AiTicketVerification> verify(@RequestBody AiTicketVerifyParam param) {
        return CommonResult.success(aiTicketService.verify(param == null ? null : param.ticket()));
    }

    /**
     * 换发**运营票**（批77-2）。调用方是 mall-admin 的换票口 —— 它先验后台登录态与 `ai:operations` 权限，
     * 验过了才带 `X-Mall-Internal-Token` 打这里（形状照 {@code PortalCommentAiClient} 那条：内部凭据
     * 只能待在服务端，⛔ 不进浏览器）。
     *
     * <p>⚠️ 这一口的信任级别与同目录其它 `/internal/**` 一样：**持内部凭据者可代任意 adminId 换票**。
     * 之所以能接受，是因为内部凭据本身就是服务间凭据（D41），且**签票端仍然只有这一处** ——
     * 换票的授权判定（登录态 + 权限）在 mall-admin 侧做，本口只负责按运营那档 scope 签。
     */
    @Operation(summary = "换发运营 AI 短期票（内部接口：需 X-Mall-Internal-Token）")
    @RequestMapping(value = "/operator", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<AiTicket> operator(@RequestBody AiTicketOperatorParam param) {
        if (param == null || param.adminId() == null) {
            return CommonResult.failed("adminId 必填");
        }
        try {
            return CommonResult.success(aiTicketService.issueForOperator(param.adminId(), param.ttlSeconds()));
        } catch (IllegalArgumentException e) {
            // 负 adminId / TTL 越界：结构化拒绝，⛔ 500 冒给调用方（MO-D104-WO-2.5 随 TTL 入参一并收口）
            return CommonResult.failed(e.getMessage());
        }
    }
}
