package com.dev.mall.admin.ai.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.admin.ai.dto.AiQueryParam;
import com.dev.mall.admin.ai.service.AiQueryGate;
import com.dev.mall.admin.ai.service.ReadOnlyQueryExecutor;
import com.dev.mall.admin.risk.service.RiskEventRecorder;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI Text-to-SQL 的<b>执行口</b>：收一个结构化查询对象，过四道闸门，在 {@code v_ai_*} 视图上执行。
 *
 * <p>挂在 {@code /internal/} 前缀下，由 mall-common 的 {@code InternalAuthConfig} 统一要求
 * {@code X-Mall-Internal-Token}，不靠逐个端点手工登记。<b>不许进网关白名单</b>：这条口只给
 * {@code mall-ai} 服务间调用，浏览器侧永远拿不到它。
 *
 * <p><b>被拒时回的<b>不是</b>异常，是一个结构化体</b>（{@code data.rejectedGate} + {@code data.reason}）：
 * 调用方要能区分「LLM 产的对象不合规」和「服务坏了」，前者重试无用、后者才有意义。
 * 每一次拒绝都写一条 {@code ums_risk_event}（{@code event_type='ai_text2sql'}）。
 */
@Controller
@Hidden
@Tag(name = "InternalAiQueryController", description = "AI 结构化查询四道闸门（内部接口）")
@RequestMapping("/internal/ai")
public class InternalAiQueryController {

    private static final Logger log = LoggerFactory.getLogger(InternalAiQueryController.class);

    @Autowired
    private ReadOnlyQueryExecutor readOnlyQueryExecutor;

    @Autowired
    private RiskEventRecorder riskEventRecorder;

    @Operation(summary = "过四道闸门后执行结构化查询；被拒回 rejectedGate/reason 并留痕")
    @RequestMapping(value = "/query", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> query(@RequestBody AiQueryParam param) {
        AiQueryGate.Decision decision = AiQueryGate.check(param);
        if (!decision.passed()) {
            return rejected(decision.getGate(), decision.getReason(), viewOf(param));
        }

        // 闸门 2：只读账号。缺配置就拒，不回落到主账号（那等于这道闸门不存在）
        if (!readOnlyQueryExecutor.configured()) {
            return rejected(2, "只读账号未配置（mall.ai.query.readonly-url 为空）", param.getView());
        }

        try {
            List<Map<String, Object>> rows = readOnlyQueryExecutor.execute(param);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("rows", rows);
            data.put("rowCount", rows.size());
            return CommonResult.success(data);
        } catch (SQLTimeoutException e) {
            // 闸门 3 的时间半边：语句执行超时
            return rejected(3, "语句超时 " + AiQueryGate.QUERY_TIMEOUT_SECONDS + "s", param.getView());
        } catch (SQLException e) {
            log.error("AI 结构化查询执行失败 view={}", param.getView(), e);
            return CommonResult.failed(ResultCode.FAILED, "AI 查询执行失败");
        }
    }

    private CommonResult<Map<String, Object>> rejected(int gate, String reason, String view) {
        riskEventRecorder.recordAiQueryRejected(gate, reason, view);
        CommonResult<Map<String, Object>> result = CommonResult.failed(ResultCode.FAILED, "AI 查询被闸门拒绝");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rejectedGate", gate);
        data.put("reason", reason);
        result.setData(data);
        return result;
    }

    private static String viewOf(AiQueryParam param) {
        return param == null ? null : param.getView();
    }
}
