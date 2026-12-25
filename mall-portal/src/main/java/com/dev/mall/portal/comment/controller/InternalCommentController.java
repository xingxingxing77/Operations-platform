package com.dev.mall.portal.comment.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.comment.service.CommentAiService;
import com.dev.mall.portal.comment.service.OmsPortalCommentService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评价语料的内部只读接口，外加单条评价的 AI 重分析入口。
 *
 * <p>为什么单独开这个接口：向量对齐作业（mall-ai/jobs/embedding_job.py）需要"当前全部可见评价"去和
 * {@code ai_comment_vector} 表比对差集，而 C 端的 {@code GET /comment/list/{productId}} 按商品分页、
 * 面向匿名用户，拿它当全量数据源既慢又语义不符。因此挂在 {@code /internal/} 前缀下，
 * 由 InternalAuthConfig 统一校验内部令牌 {@code X-Mall-Internal-Token}。
 *
 * <p>只读、只返回 {@code show_status=1} 的评价；评价的写入口仍是 {@code PortalCommentController} 的
 * {@code POST /comment/create}。
 */
@Controller
@Hidden
@Tag(name = "InternalCommentController", description = "评价语料的内部只读口（向量对齐用）+ A5 重分析口")
@RequestMapping("/internal/comment")
public class InternalCommentController {

    @Autowired
    private OmsPortalCommentService commentService;

    @Autowired
    private CommentAiService commentAiService;

    /**
     * 返回全部可见（show_status=1）的评价（含正文），作为向量对齐作业的数据源。
     */
    @Operation(summary = "读全部可见（show_status=1）的评价，含正文 —— 向量对齐作业的源")
    @RequestMapping(value = "/for-index", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsComment>> forIndex() {
        return CommonResult.success(commentService.listForIndex());
    }

    /**
     * 重跑一条评价的 AI 分析（同步执行；重复分析会覆盖已有结果，不会产生重复数据）。
     * 一次调用要等待一个完整的模型往返（当前读超时 50 秒），耗时较长，不能用在用户请求路径上。
     */
    @Operation(summary = "重跑一条评价的 AI 分析（内部接口：需 X-Mall-Internal-Token，运维/巡检用）")
    @RequestMapping(value = "/{id}/reanalyze", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> reanalyze(@PathVariable Long id) {
        CommentAiService.AnalyzeOutcome outcome = commentAiService.reanalyze(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("commentId", id);
        data.put("analyzed", outcome.analyzed());
        data.put("reason", outcome.reason());
        data.put("productId", outcome.productId());
        return CommonResult.success(data);
    }
}
