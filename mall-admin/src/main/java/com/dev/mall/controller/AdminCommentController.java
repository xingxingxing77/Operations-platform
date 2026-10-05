package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.dto.PmsCommentWithAi;
import com.dev.mall.service.CommentAiReanalysisService;
import com.dev.mall.service.PmsCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Controller
 */
@Controller
@Tag(name = "AdminCommentController", description = "商品评价审核管理")
@RequestMapping("/comment")
public class AdminCommentController {

    @Autowired
    private PmsCommentService commentService;

    @Autowired
    private CommentAiReanalysisService commentAiReanalysisService;

    @Operation(summary = "分页查询评价（含 A5 的六列分析结果）")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsCommentWithAi>> list(@RequestParam(required = false) Long productId,
                                                           @RequestParam(required = false) Integer showStatus,
                                                           @RequestParam(required = false) Long brandId,
                                                           @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                           @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        // 批172 · brandId 为空时与改前逐字同结果（DAO 那个 <if> 整段不进 SQL）
        return CommonResult.success(commentService.list(productId, showStatus, brandId, pageSize, pageNum));
    }

    @Operation(summary = "修改评价显示状态：0->不显示；1->显示")
    @RequestMapping(value = "/{id}/status", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateStatus(@PathVariable Long id, @RequestParam Integer showStatus) {
        commentService.updateShowStatus(id, showStatus);
        return CommonResult.success(null);
    }

    /**
     * A5 的商品维度聚合读口（pros/cons 计数），FA4 面板用。
     * 数据由 mall-portal 侧按商品**重算**后写入，本口只读 —— 后台没有任何写它的路径。
     */
    @Operation(summary = "商品维度的评价分析聚合（pros/cons 计数）")
    @RequestMapping(value = "/ai-aspect", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> aiAspect(@RequestParam Long productId) {
        return CommonResult.success(commentService.aiAspects(productId));
    }

    /**
     * 触发一次评价 AI 重分析（**异步代理**，FA4 面板的"重分析"按钮打这条）。
     *
     * <p>三条边界钉在这里：
     * <ul>
     *   <li>路径 {@code /comment/{id}/ai-reanalyze} —— 落在 {@code AdminAuthWebConfig} 的 {@code /**}
     *       之下（三条白名单不含它）⇒ **要后台登录态**；⛔ 它不是 {@code /internal/**}（那条挂的是
     *       内部凭据、服务间用），也⛔ 不进网关白名单。</li>
     *   <li>浏览器**永远拿不到** {@code X-Mall-Internal-Token}：那一跳是服务端 Feign 干的
     *       （{@code PortalCommentAiClient} 复用 {@code PortalRefundFeignConfig} 注入）。</li>
     *   <li>返回值是「**已受理**」不是分析结果 —— 分析要跑 28~50 s，结果落在列表的 {@code ai_*} 六列上，
     *       前端靠轮询列表看它翻没翻（⛔ 别拿这条接口的 200 当"分析成功"）。</li>
     * </ul>
     */
    @Operation(summary = "提交一条评价的 AI 重分析（异步；回的是已受理，不是分析结果）")
    @RequestMapping(value = "/{id}/ai-reanalyze", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> aiReanalyze(@PathVariable Long id) {
        boolean accepted = commentAiReanalysisService.submit(id);
        if (!accepted) {
            // 未受理就是未受理：⛔ 不许回一个"成功"让前端以为排上了（队列满 = 没花任何钱、也没跑）
            return CommonResult.failed(ResultCode.FAILED, "重分析队列已满，请稍后重试");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("commentId", id);
        data.put("accepted", true);
        data.put("status", "submitted");
        return CommonResult.success(data);
    }
}
