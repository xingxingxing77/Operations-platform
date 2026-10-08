package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.dto.FaqIndexRow;
import com.dev.mall.service.CmsHelpService;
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
 * FAQ 语料的**内部只读**口（A2.1 的 faq 面源）。
 *
 * <p>为什么要这个口：向量对齐作业（`mall-ai/jobs/embedding_job.py`）要拿"当前可见的 FAQ 全量"去和
 * `ai_faq_vector` 比差集，而 ① Python 侧车没有 DB 驱动、也不该拿库口令；② 后台那份
 * {@code GET /help/list} 在**管理员登录态**后面，作业是**服务间**调用。
 * ⇒ 挂 {@code /internal/} 前缀，由 {@code InternalAuthConfig} 统一要 {@code X-Mall-Internal-Token}（D41），
 * 与 {@code InternalProductIndexSyncController} 同一理由：不靠人记得逐个端点登记守卫。
 *
 * <p>🔴 只读、只回 {@code show_status=1} 的条目，⛔ 不带任何写口 —— 写侧仍在 {@code CmsHelpController}。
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
