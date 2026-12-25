package com.dev.mall.admin.ops.repair;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.admin.ops.repair.ActionRegistry;
import com.dev.mall.admin.ops.repair.RegistryDisplay;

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
 * MallOps 动作目录的<b>只读</b>两个接口：目录全量回显与单动作参数契约。
 *
 * <p>数据源是 {@link ActionRegistry}（读取 {@code document/ops/actions.yaml}，动作清单只此一份）：
 * 目录接口回显全部动作（未启用的动作也返回，带状态档位与原因）。本类没有任何写接口，
 * 也不在代码里维护第二份动作清单。
 *
 * <p>整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}：开关关闭时路由不注册（表现为 404）。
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
     * <p>响应里下发 {@code registry_fingerprint}（每行一份 + 同名响应头）：registry_version
     * 不随内容变化，前端判断动作清单有没有被改动只能靠这份内容指纹（同一份文件指纹恒等、改一行必变）。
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
            // 展示串做净化：去掉内部凭据名、内部接口路径等记号（注册表源数据不动）
            row.put("status_reason", safeOf(item.get("status_reason")));
            row.put("verifier", safeOf(item.get("verifier")));
            row.put("impl_ref", safeOf(item.get("impl_ref")));
            rows.add(row);
        }
        return ResponseEntity.ok()
                .header("X-Ops-Registry-Fingerprint", fp)
                .body(CommonResult.success(rows));
    }

    /** 返回动作参数 Schema + schema_version + 前置条件清单 + 恢复策略；未注册的动作返回 404。 */
    @Operation(summary = "动作参数 Schema（含前置条件与恢复策略）")
    @RequestMapping(value = "/{name}/schema", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> schema(@PathVariable("name") String name) {
        Map<String, Object> schema = actionRegistry.schema(name);
        if (schema == null) {
            return CommonResult.failed(ACTION_NOT_FOUND);
        }
        // schema 的展示串同样过净化（fields 是机器契约，原样不动）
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
