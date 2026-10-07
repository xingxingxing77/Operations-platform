package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.domain.CommentCreateParam;
import com.dev.mall.portal.service.OmsPortalCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * 商品评价管理Controller
 */
@Controller
@Tag(name = "PortalCommentController", description = "商品评价管理")
@RequestMapping("/comment")
public class PortalCommentController {

    @Autowired
    private OmsPortalCommentService commentService;

    /** 批177 · A5 摘要透传（独立服务，⛔ 不扩 CommentAiService 的构造——五处手搓夹具的禁区）。 */
    @Autowired
    private com.dev.mall.portal.service.CommentAiSummaryService commentAiSummaryService;

    @Operation(summary = "提交订单商品评价")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<PmsComment> create(@Validated @RequestBody CommentCreateParam param) {
        return CommonResult.success(commentService.create(param));
    }

    @Operation(summary = "分页查看商品评价")
    @RequestMapping(value = "/list/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsComment>> list(@PathVariable Long productId,
                                                     @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                     @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.list(productId, pageSize, pageNum));
    }

    /**
     * 批239 · P-42（G-2）：我的评价（含未过审行）。🔴 未登录时 {@code getCurrentMember()} 抛 NotLoginException
     * ⇒ 由 PortalSaTokenExceptionHandler 转 HTTP 200 + code:401（与全站"未登录"口径一致），⛔ 不走网关匿名白名单。
     */
    @Operation(summary = "我的评价（分页，含审核中的行）")
    @RequestMapping(value = "/my", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsComment>> my(@RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                   @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.listMine(pageSize, pageNum));
    }

    /**
     * 批239 · P-42（G-2）：待评价的订单商品行。每一行都保证提交口会放行（判据同源，见服务注释）。
     */
    @Operation(summary = "待评价的订单商品行（分页）")
    @RequestMapping(value = "/pending", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<com.dev.mall.portal.domain.PendingCommentItem>> pending(
            @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.pendingList(pageSize, pageNum));
    }

    /**
     * 批177 · A5 评价摘要（商详页评价区的「大家怎么说」）。匿名可达走网关白名单
     * （与 {@code /comment/list} 同消费场景）；N=3 门槛、TTL 1h 进程内缓存都在 mall-ai 侧。
     * ⛔ 始终 code:200 —— 各档降级（未配/条数不足/对端不可达）都以 {@code data.reason} 表达，不打断商详页。
     */
    @Operation(summary = "商品评价 AI 摘要（无摘要时 data.reason 说明原因）")
    @RequestMapping(value = "/ai/summary/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.Map<String, Object>> aiSummary(@PathVariable Long productId) {
        return CommonResult.success(commentAiSummaryService.productSummary(productId));
    }
}
