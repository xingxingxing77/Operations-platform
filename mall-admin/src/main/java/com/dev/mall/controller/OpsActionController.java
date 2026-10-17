package com.dev.mall.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.ops.ActionRegistry;
import com.dev.mall.ops.RegistryDisplay;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MallOps 动作目录的**只读**两口（04 §A6；B3 契约段）。
 *
 * <p>数据源 = {@link ActionRegistry}（`document/ops/actions.yaml` 唯一真源）：目录全量回显（未启用动作
 * 带档位与原因）、单动作参数契约；⛔ 本类无任何写口，⛔ 不在代码里养第二份动作清单。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：门控关闭 ⇒ 路由不注册（404 语义）。
 */
@Controller
@Hidden
@Tag(name = "OpsActionController", description = "MallOps 动作目录与参数 Schema")
@RequestMapping("/ops/actions")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsActionController {

    private static final IErrorCode ACTION_NOT_FOUND = new IErrorCode() {
        @Override
        public long getCode() {
            return 404;
        }

        @Override
        public String getMessage() {
            return "ACTION_NOT_FOUND";
        }
    };

    @Autowired
    private ActionRegistry actionRegistry;

    /**
     * 动作目录：注册表全量（含未启用动作与原因）。
     *
     * <p>MO-D104-WO-7：响应里下发 {@code registry_fingerprint}（每行一枚 + 同名响应头）—— `registry_version`
     * 不随内容涨，前端「夹具没漂」只能靠这枚内容指纹（同一份文件恒等、改一行必变）。
     */
    @Operation(summary = "动作目录（注册表全量，含未启用动作与原因 + registry_fingerprint）")
    @RequestMapping(value = "", method = RequestMethod.GET)
    @ResponseBody
    public ResponseEntity<CommonResult<List<Map<String, Object>>>> list() {
        String fp = actionRegistry.fingerprint();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> item : actionRegistry.list()) {
            Map<String, Object> row = new LinkedHashMap<>(item);
            row.put("registry_fingerprint", fp);
            // WO-8：展示串去内部凭据名/内部口路径/记号族（注册表真源不动）
            row.put("status_reason", safeOf(item.get("status_reason")));
            row.put("verifier", safeOf(item.get("verifier")));
            row.put("impl_ref", safeOf(item.get("impl_ref")));
            rows.add(row);
        }
        return ResponseEntity.ok()
                .header("X-Ops-Registry-Fingerprint", fp)
                .body(CommonResult.success(rows));
    }

    /** 参数 Schema + schema_version + 前置条件清单 + 恢复策略（未注册动作 ⇒ 404） */
    @Operation(summary = "动作参数 Schema（含前置条件与恢复策略）")
    @RequestMapping(value = "/{name}/schema", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> schema(@PathVariable("name") String name) {
        Map<String, Object> schema = actionRegistry.schema(name);
        if (schema == null) {
            return CommonResult.failed(ACTION_NOT_FOUND);
        }
        // WO-8：schema 的展示串同样过净化（fields 是机器契约，原样不动）
        Map<String, Object> view = new LinkedHashMap<>(schema);
        view.put("recovery_policy", safeOf(view.get("recovery_policy")));
        view.put("lock_rule", safeOf(view.get("lock_rule")));
        Object preconditions = view.get("preconditions");
        if (preconditions instanceof List) {
            List<Object> cleaned = new ArrayList<>();
            for (Object entry : (List<?>) preconditions) {
                cleaned.add(entry instanceof String ? RegistryDisplay.safe((String) entry) : entry);
            }
            view.put("preconditions", cleaned);
        }
        return CommonResult.success(view);
    }

    private static String safeOf(Object value) {
        return value == null ? null : RegistryDisplay.safe(String.valueOf(value));
    }
}
