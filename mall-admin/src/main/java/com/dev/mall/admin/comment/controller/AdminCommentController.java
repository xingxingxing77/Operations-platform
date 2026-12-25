package com.dev.mall.admin.comment.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.admin.comment.dto.PmsCommentWithAi;
import com.dev.mall.admin.comment.service.CommentAiReanalysisService;
import com.dev.mall.admin.comment.service.PmsCommentService;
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
     * 商家回复建议的转调客户端（服务端到服务端）。
     * {@code X-Mall-Internal-Token} 由 {@code PortalRefundFeignConfig} 注入，
     * 浏览器拿不到该内部凭据，因此本控制器只认后台登录态。
     */
    @Autowired
    private com.dev.mall.admin.shared.client.PortalCommentAiClient portalCommentAiClient;

    @Operation(summary = "分页查询评价（含 A5 的六列分析结果）")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsCommentWithAi>> list(@RequestParam(required = false) Long productId,
                                                           @RequestParam(required = false) Integer showStatus,
                                                           @RequestParam(required = false) Long brandId,
                                                           @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                           @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        // brandId 不传时不追加过滤条件，结果与不带品牌筛选完全一致（DAO 里对应的 <if> 整段不进 SQL）
        return CommonResult.success(commentService.list(productId, showStatus, brandId, pageSize, pageNum));
    }

    /**
     * 更新评价影响 0 行时的拒绝码。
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
     * <p>返回受影响行数；{@code count == 0} 时返回 HTTP 409 + {@code COMMENT_STATUS_NOT_CHANGED}，
     * 覆盖两种情况：评价不存在、或重复置成同一状态（MySQL 对值未变的 UPDATE 记 0 行）。
     * 此前的实现不返回影响行数、id 不存在也回 200，前端只能按「200 即成功」处理。
     * 本接口不在 {@code OpsHttpStatusAdvice} 的 {@code /ops/} 映射范围内，
     * 409 由 {@link ResponseEntity} 的 HTTP 状态直接表达，不靠响应体 code 推断。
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
     * 商品维度的评价分析聚合读口（pros/cons 计数），供管理端评价分析页面使用。
     * 数据由 mall-portal 侧按商品重算后写入，本口只读，后台没有任何写它的路径。
     */
    @Operation(summary = "商品维度的评价分析聚合（pros/cons 计数）")
    @RequestMapping(value = "/ai-aspect", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> aiAspect(@RequestParam Long productId) {
        return CommonResult.success(commentService.aiAspects(productId));
    }

    /**
     * 触发一次评价 AI 重分析（异步代理，管理端"重分析"按钮走这条）。
     *
     * <p>三条边界：
     * <ul>
     *   <li>路径 {@code /comment/{id}/ai-reanalyze} 落在 {@code AdminAuthWebConfig} 的 {@code /**}
     *       之下（三条白名单都不含它），需要后台登录态；它不是 {@code /internal/**}
     *       （那条挂的是服务间内部凭据），也不进网关白名单。</li>
     *   <li>浏览器永远拿不到 {@code X-Mall-Internal-Token}：那一跳由服务端 Feign 完成
     *       （{@code PortalCommentAiClient} 复用 {@code PortalRefundFeignConfig} 注入内部令牌）。</li>
     *   <li>返回值是「已受理」不是分析结果 —— 分析要跑 28~50 s，结果写在列表的 {@code ai_*} 六列上，
     *       前端靠轮询列表观察变化，不能把这条接口的 200 当作"分析成功"。</li>
     * </ul>
     */
    @Operation(summary = "提交一条评价的 AI 重分析（异步；回的是已受理，不是分析结果）")
    @RequestMapping(value = "/{id}/ai-reanalyze", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> aiReanalyze(@PathVariable Long id) {
        boolean accepted = commentAiReanalysisService.submit(id);
        if (!accepted) {
            // 未受理就如实返回失败，不能回"成功"让前端以为已排队（队列满 = 未受理、也未执行任何分析）
            return CommonResult.failed(ResultCode.FAILED, "重分析队列已满，请稍后重试");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("commentId", id);
        data.put("accepted", true);
        data.put("status", "submitted");
        return CommonResult.success(data);
    }

    /**
     * 给一条评价起草商家回复建议（同步调用，管理端"生成回复建议"按钮走这条）。
     *
     * <p>三条边界：
     * <ul>
     *   <li>落在 {@code AdminAuthWebConfig} 的 {@code /**} 之下，需要后台登录态；
     *       不是 {@code /internal/**}，也不进网关白名单。</li>
     *   <li><b>零写库</b>：这条接口只把建议文本回给页面，是否采用由人决定。
     *       {@code pms_comment} 表没有 {@code suggested_reply} 列（加列需要 DDL，本流程无执行权），
     *       而需求本就是"有一句可改的话"。</li>
     *   <li>同步等待一次模型调用（mall-ai 侧单发上限 4000 token / 45 秒），Feign 读超时要盖得住它；
     *       没起草成功时返回 {@code ok=false + reason}，不返回一句占位客气话。</li>
     * </ul>
     */
    @Operation(summary = "起草一条评价的商家回复建议（同步；只回文本、零写库）")
    @RequestMapping(value = "/{id}/ai-reply-suggestion", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> aiReplySuggestion(@PathVariable Long id) {
        CommonResult<Map<String, Object>> got = portalCommentAiClient.replySuggestion(id);
        if (got == null || got.getData() == null) {
            // 转调没有响应就如实返回 ok=false，不构造 ok=true 的空壳让前端误以为起草成功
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
