package com.dev.mall.admin.ops.repair;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.IErrorCode;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.ops.common.OpsPermissionChecker;
import com.dev.mall.admin.ops.repair.OpsRepairDryRunService;
import com.dev.mall.admin.auth.service.UmsAdminService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * MallOps 修复计划 dry-run（P6-1）：只读预览「这条计划会改什么」，给审批页的影响面。
 *
 * <p>F-P3-5 起本类只做三件事：取登录人、查 EXECUTE 资源位、把请求转交
 * {@link OpsRepairDryRunService}。预览逻辑与只读支持集在业务类；全部 SQL 在
 * {@code OpsRepairDryRunRepository}。类名、网址、方法签名、返回形状与拆分前一致。
 *
 * <p><b>只读是硬约束</b>：本口全程 SELECT，不发 INSERT/UPDATE/DELETE，也不落执行审计行
 * （dry-run 不是执行，进审计反而是假账）。读取失败仍返回原来的
 * {@code DRY_RUN_READ_FAILED：…} 响应；该文案的既有隐患见
 * `方案/代码精细化/02-重构隐患与待统一修复.md` F3-R10。
 */
@Controller
@Hidden
@Tag(name = "OpsRepairPlanDryRunController", description = "MallOps 修复计划 dry-run（只读影响预览）")
@RequestMapping("/ops/repair-plans")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsRepairDryRunController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsRepairDryRunController.class);

    private final UmsAdminService umsAdminService;
    private final OpsRepairDryRunService dryRunService;

    public OpsRepairDryRunController(UmsAdminService umsAdminService,
                                     OpsRepairDryRunService dryRunService) {
        this.umsAdminService = umsAdminService;
        this.dryRunService = dryRunService;
    }

    /** dry-run 预览：只读；无派生/未登记动作诚实回 supported=false，不冒充。 */
    @Operation(summary = "修复计划 dry-run（只读影响预览；⛔ 不写库不落审计）")
    @RequestMapping(value = "/{planId}/dry-run", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Map<String, Object>> dryRun(@PathVariable("planId") long planId) {
        // 🔴 ops 写口家族的资源位校验（静态闸钉住）：dry-run 虽只读，但 POST 形制按写口守卫对待
        UserDto opsUser = umsAdminService.getCurrentUserDto();
        if (opsUser == null) {
            return CommonResult.failed(error(401, "OPS_LOGIN_REQUIRED"));
        }
        if (!OpsPermissionChecker.granted(opsUser, OpsPermissionChecker.Kind.EXECUTE)) {
            return CommonResult.failed(error(403, OpsPermissionChecker.denyMessage()));
        }
        try {
            return dryRunService.dryRun(planId);
        } catch (DataAccessException e) {
            LOGGER.error("DRY_RUN_READ_FAILED（ops 修复试运行面，详见服务端日志）", e);
            return CommonResult.failed(error(500, "DRY_RUN_READ_FAILED"));
        }
    }

    private static IErrorCode error(long code, String message) {
        return new IErrorCode() {
            @Override
            public long getCode() {
                return code;
            }

            @Override
            public String getMessage() {
                return message;
            }
        };
    }
}
