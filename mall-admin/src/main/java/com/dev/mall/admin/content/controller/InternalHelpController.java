package com.dev.mall.admin.content.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.content.dto.FaqIndexRow;
import com.dev.mall.admin.content.service.CmsHelpService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * FAQ 语料的<strong>内部只读</strong>接口，作为向量对齐作业的 FAQ 数据源。
 *
 * <p>为什么需要这个接口：向量对齐作业（{@code mall-ai/jobs/embedding_job.py}）要拿"当前可见的 FAQ 全量"
 * 去和 {@code ai_faq_vector} 表比对差集，而 Python 作业侧没有数据库驱动、也不应持有数据库口令；
 * 后台的 {@code GET /help/list} 又在<strong>管理员登录态</strong>后面，而作业是<strong>服务间</strong>调用。
 * 所以挂 {@code /internal/} 前缀，由 {@code InternalAuthConfig} 统一要求 {@code X-Mall-Internal-Token}，
 * 与 {@code InternalProductIndexSyncController} 同一理由：不靠人工逐个端点登记校验规则。
 *
 * <p>只读、只返回 {@code show_status=1} 的条目，不提供任何写接口 —— 写侧仍在 {@code CmsHelpController}。
 */
@Controller
@Hidden
@Tag(name = "InternalHelpController", description = "FAQ 语料的内部只读口（向量对齐用）")
@RequestMapping("/internal/help")
public class InternalHelpController {

    @Autowired
    private CmsHelpService helpService;

    @Operation(summary = "读全部可见（show_status=1）的 FAQ 条目，含正文 —— 向量对齐作业的源")
    @RequestMapping(value = "/faq", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<FaqIndexRow>> faq() {
        return CommonResult.success(helpService.listVisibleForIndex());
    }
}
