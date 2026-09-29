package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsComment;
import com.dev.mall.portal.service.OmsPortalCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * 评价语料的**内部只读**口（A2.1 的 comment 面源）。
 *
 * <p>为什么单独开一个口：向量对齐作业（`mall-ai/jobs/embedding_job.py`）要拿"当前可见的评价全量"去和
 * `ai_comment_vector` 比差集，而 C 端那份 `GET /comment/list/{productId}` 是按商品分的、且面向匿名用户，
 * 当全量源既慢又语义不对。⇒ 挂 {@code /internal/} 前缀，由 `InternalAuthConfig` 统一要
 * {@code X-Mall-Internal-Token}（D41）。
 *
 * <p>🔴 只读、只回 {@code show_status=1}；写侧仍在 {@code PortalCommentController} 的 `POST /comment/create`。
 */
@Controller
@Tag(name = "InternalCommentController", description = "评价语料的内部只读口（向量对齐用）")
@RequestMapping("/internal/comment")
public class InternalCommentController {

    @Autowired
    private OmsPortalCommentService commentService;

    @Operation(summary = "读全部可见（show_status=1）的评价，含正文 —— 向量对齐作业的源")
    @RequestMapping(value = "/for-index", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<PmsComment>> forIndex() {
        return CommonResult.success(commentService.listForIndex());
    }
}
