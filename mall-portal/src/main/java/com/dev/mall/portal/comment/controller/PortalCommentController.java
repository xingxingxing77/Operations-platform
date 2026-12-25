package com.dev.mall.portal.comment.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.dto.CommentCreateParam;
import com.dev.mall.portal.comment.service.OmsPortalCommentService;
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

    /** 评价 AI 摘要的透传服务。刻意独立成类而不扩展 {@code CommentAiService} 的构造：既有测试手工 new 该服务，改构造会连带破坏五处测试夹具。 */
    @Autowired
    private com.dev.mall.portal.comment.service.CommentAiSummaryService commentAiSummaryService;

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
     * 我的评价（分页，包含未通过审核的行）。未登录时 {@code getCurrentMember()} 抛 NotLoginException，
     * 由 PortalSaTokenExceptionHandler 统一转成 HTTP 200 + code:401（与全站未登录处理一致）；
     * 该路径不在网关匿名白名单中，必须携带登录态访问。
     */
    @Operation(summary = "我的评价（分页，含审核中的行）")
    @RequestMapping(value = "/my", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsComment>> my(@RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                   @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.listMine(pageSize, pageNum));
    }

    /**
     * 待评价的订单商品行（分页）。返回的每一行都满足评价提交接口的前置条件，
     * 与提交接口使用同一套校验规则（见服务层注释）。
     */
    @Operation(summary = "待评价的订单商品行（分页）")
    @RequestMapping(value = "/pending", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<com.dev.mall.portal.comment.dto.PendingCommentItem>> pending(
            @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
            @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.pendingList(pageSize, pageNum));
    }

    /**
     * 商品评价的 AI 摘要（商详页评价区的"大家怎么说"）。与 {@code /comment/list} 一样匿名可达
     * （走网关匿名白名单）；评论条数门槛（N=3）与 1 小时进程内缓存在 mall-ai 侧实现。
     * 始终返回 code:200：未配置、评论条数不足、下游不可达等各档降级都通过 {@code data.reason}
     * 字段说明原因，不打断商详页渲染。
     */
    @Operation(summary = "商品评价 AI 摘要（无摘要时 data.reason 说明原因）")
    @RequestMapping(value = "/ai/summary/{productId}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<java.util.Map<String, Object>> aiSummary(@PathVariable Long productId) {
        return CommonResult.success(commentAiSummaryService.productSummary(productId));
    }
}
