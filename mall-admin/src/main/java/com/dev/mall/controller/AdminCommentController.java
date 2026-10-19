package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.dto.PmsCommentWithAi;
import com.dev.mall.service.CommentAiReanalysisService;
import com.dev.mall.service.PmsCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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

    /**
     * 批259 · 回复建议的转调客户端（服务端到服务端，{@code X-Mall-Internal-Token} 由
     * {@code PortalRefundFeignConfig} 注入 ⇒ 浏览器拿不到那把凭据，这条口只认后台登录态）。
     */
    @Autowired
    private com.dev.mall.feign.PortalCommentAiClient portalCommentAiClient;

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

    /**
     * 影响 0 行的拒绝码（04 §H-4 · MO-F4bv 对账批已批；码预登记于 {@code docs/api/error-codes.md} §C）。
     * 两种 0 行共用它：id 不存在 / 重复置同一状态（MySQL 对"值没变"的 UPDATE 记 0 行）。
     */
    private static final IErrorCode COMMENT_STATUS_NOT_CHANGED = new IErrorCode() {
        @Override
        public long getCode() {
            return 409;
        }

        @Override
        public String getMessage() {
            return "COMMENT_STATUS_NOT_CHANGED: 这条评价不存在或状态没有变化，请刷新后重试";
        }
    };

    /**
     * 修改评价显示状态：0-&gt;不显示；1-&gt;显示。
     *
     * <p>🔴 04 §H-4（2026-10-19 MO-F4bv 对账批已批，代码本批实施）：回 {@code int count}，
     * {@code count == 0} ⇒ **409 + {@code COMMENT_STATUS_NOT_CHANGED}**（error-codes §C 预登记）——
     * 改前是「影响行数不回、id 不存在也 200」，前端只能按「200 即改成功」处理。
     * 本口在 {@code /comment/**}（⛔ 不在 {@code OpsHttpStatusAdvice} 的 {@code /ops/} 映射范围）
     * ⇒ 真 409 由 {@link ResponseEntity} 直接给，⛔ 不靠 body code 反推。
     */
    @Operation(summary = "修改评价显示状态：0->不显示；1->显示")
    @RequestMapping(value = "/{id}/status", method = RequestMethod.POST)
    @ResponseBody
    public ResponseEntity<CommonResult<?>> updateStatus(@PathVariable Long id, @RequestParam Integer showStatus) {
        int count = commentService.updateShowStatus(id, showStatus);
        if (count == 0) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(CommonResult.failed(COMMENT_STATUS_NOT_CHANGED));
        }
        return ResponseEntity.ok(CommonResult.success(count));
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

    /**
     * 批259 · 给一条评价起草**商家回复建议**（FA4 面板的「生成回复建议」按钮打这条）。
     *
     * <p>三条边界：
     * <ul>
     *   <li>落在 {@code AdminAuthWebConfig} 的 {@code /**} 之下 ⇒ **要后台登录态**；⛔ 不是
     *       {@code /internal/**}，也不进网关白名单。</li>
     *   <li>🔴 <b>零写库</b>：这一条只把文本回给页面，复制谁手上由人决定。归档稿要的
     *       {@code suggested_reply} 那一列在 {@code pms_comment} 没有位 —— 加列 = DDL
     *       （AGENTS §2 我方无执行权），而这一格的需求本来就是"有句话可改"。</li>
     *   <li>同步等一个模型往返（mall-ai 侧单发上限 4000 tok / 45 s）⇒ Feign 读超时要盖得住；
     *       没起草成时回的是 {@code ok=false + reason}，⛔ 不回一句占位客气话。</li>
     * </ul>
     */
    @Operation(summary = "起草一条评价的商家回复建议（同步；只回文本、零写库）")
    @RequestMapping(value = "/{id}/ai-reply-suggestion", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> aiReplySuggestion(@PathVariable Long id) {
        CommonResult<Map<String, Object>> got = portalCommentAiClient.replySuggestion(id);
        if (got == null || got.getData() == null) {
            // 转调没拿到响应就是没拿到：⛔ 不许造一个 ok=true 的空壳让前端以为起草好了
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("commentId", id);
            empty.put("ok", false);
            empty.put("reason", "no-response");
            return CommonResult.success(empty);
        }
        Map<String, Object> data = new LinkedHashMap<>(got.getData());
        data.putIfAbsent("commentId", id);
        return CommonResult.success(data);
    }
}
