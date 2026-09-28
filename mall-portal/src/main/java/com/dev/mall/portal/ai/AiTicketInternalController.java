package com.dev.mall.portal.ai;

import com.dev.mall.common.api.CommonResult;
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
}
