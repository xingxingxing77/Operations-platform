package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.OpsRepairPlanController;

import com.dev.mall.admin.shared.client.MallAiOpsClient;
import com.dev.mall.admin.ops.repair.OpsRepairGateway;
import com.dev.mall.admin.ops.repair.ActionRegistry;
import com.dev.mall.admin.ops.repair.OpsRepairPlanRepository;
import com.dev.mall.admin.ops.repair.OpsRepairPlanService;
import com.dev.mall.admin.auth.service.UmsAdminService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.data.redis.core.StringRedisTemplate;

import javax.sql.DataSource;

import static org.mockito.Mockito.mock;

/**
 * F-P3-6 拆三层后，直接 new 接口类对象的测试共用的构造小帮手。
 *
 * <p>数据库类用真对象，网关、注册表、AI 客户端、Redis 用替身，四个配置取默认值
 * 1 / 30 / 30 / 300（与生产缺省一致）。权限测试与状态码测试只看接口类的守卫分支，
 * 业务类只在守卫放行后才被触达。
 */
final class OpsRepairPlanTestFixture {

    private OpsRepairPlanTestFixture() {
    }

    static OpsRepairPlanService service(DataSource dataSource, OpsRepairGateway gateway) {
        return new OpsRepairPlanService(dataSource, new OpsRepairPlanRepository(), gateway,
                mock(ActionRegistry.class), mock(MallAiOpsClient.class), new ObjectMapper(),
                mock(StringRedisTemplate.class), 1, 30, 30, 300);
    }

    static OpsRepairPlanController controller(UmsAdminService umsAdminService, OpsRepairPlanService service) {
        return new OpsRepairPlanController(umsAdminService, service);
    }
}
