package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.portal.dao.CommentAiFailLogDao;
import com.dev.mall.portal.dto.CommentAiFailRow;
import com.dev.mall.portal.service.CommentAiService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评价 AI 分析失败账的**运维口**（批165 变更单 §4 · 批201 落码）：只读对账 + 重放。
 *
 * <p>挂 {@code /internal/} 前缀 ⇒ 由 mall-common 的 {@code InternalAuthConfig} 统一要
 * {@code X-Mall-Internal-Token}（与 {@code PortalFallbackController} 那批内部口同一理由：运维/巡检面，⛔ 不对浏览器开）。
 *
 * <p>🔴 <b>与本单原纸面的一处偏差（就地改判并记明）</b>：纸面把这两个口写在 **mall-admin**，
 * 但**账本 DAO 在 mall-portal**（写它的是 portal 的 {@code CommentAiService}）⇒ 放 admin 就得
 * 复制一份 DAO 或绕一圈 Feign。改放 portal：重放**直接调本模块的** {@code CommentAiService.reanalyze}
 * （⛔ 不新建分析逻辑，与纸面口径一致），销账由成功路径自己完成（⛔ 这里不再写一次）。
 * 形状照 {@code mall-admin} 的 {@code InternalProductIndexSyncController}（同一套 {@code /internal} 门与 limit 封顶）。
 */
@Controller
@Hidden
@Tag(name = "InternalCommentAiController", description = "评价 AI 分析失败账与重放（内部接口）")
@RequestMapping("/internal/comment-ai")
public class InternalCommentAiController {

    /** 单次最多读/重放多少条：账可能被反复重放撑大，端点不返回无界结果。 */
    private static final int MAX_LIMIT = 200;

    @Autowired
    private CommentAiFailLogDao commentAiFailLogDao;
    @Autowired
    private CommentAiService commentAiService;

    @Operation(summary = "读评价 AI 分析失败账；status 省略=全部，PENDING=还欠谁一次分析（附两态计数）")
    @RequestMapping(value = "/fail-log", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> failLog(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit) {
        List<CommentAiFailRow> rows = commentAiFailLogDao.selectRecent(normalizeStatus(status), capped(limit));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("pending", commentAiFailLogDao.countByStatus("PENDING"));
        out.put("resolved", commentAiFailLogDao.countByStatus("RESOLVED"));
        return CommonResult.success(out);
    }

    /**
     * 批259 · 给一条评价起草**商家回复建议**（A5 第三片）。🔴 只回文本、零写库；
     * 路径挂在 {@code /internal/comment-ai/**} 下由内部凭据统一守（D41），⛔ 不进网关白名单 ——
     * 这一跳每次真花模型的钱，浏览器要它必须走 mall-admin 那枚带登录态的代理口。
     */
    @Operation(summary = "起草一条评价的商家回复建议（同步；只回文本、零写库）")
    @RequestMapping(value = "/reply-suggestion/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> replySuggestion(@PathVariable Long id) {
        CommentAiService.SuggestionOutcome got = commentAiService.suggestReply(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commentId", id);
        out.put("ok", got.ok());
        out.put("suggestedReply", got.text());
        out.put("reason", got.reason());
        return CommonResult.success(out);
    }

    @Operation(summary = "把 PENDING 的评价重新分析一次（同步逐条；成功即由成功路径销账）")
    @RequestMapping(value = "/replay", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> replay(@RequestParam(defaultValue = "50") int limit) {
        List<Long> pending = commentAiFailLogDao.selectPendingCommentIds(capped(limit));
        List<Long> ok = new ArrayList<>();
        List<Long> failed = new ArrayList<>();
        for (Long id : pending) {
            CommentAiService.AnalyzeOutcome outcome = commentAiService.reanalyze(id);
            if (outcome != null && outcome.analyzed()) {
                ok.add(id);
            } else {
                failed.add(id);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", pending.size());
        out.put("resolved", ok);
        out.put("stillPending", failed);
        return CommonResult.success(out);
    }

    /** 只认这两个取值；写别的（含空串）一律当"不限状态"，避免把拼错的 status 静默当成一个查不到任何行的条件。 */
    private static String normalizeStatus(String status) {
        if (status == null) {
            return null;
        }
        String trimmed = status.trim();
        if ("PENDING".equalsIgnoreCase(trimmed)) {
            return "PENDING";
        }
        if ("RESOLVED".equalsIgnoreCase(trimmed)) {
            return "RESOLVED";
        }
        return null;
    }

    private static int capped(int limit) {
        return limit <= 0 ? 50 : Math.min(limit, MAX_LIMIT);
    }
}
