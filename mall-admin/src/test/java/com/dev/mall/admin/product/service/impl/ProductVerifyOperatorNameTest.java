package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.product.service.impl.PmsProductServiceImpl;

import cn.dev33.satoken.exception.NotLoginException;
import com.dev.mall.admin.product.dao.PmsProductVertifyRecordDao;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.model.PmsProductVertifyRecord;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.admin.auth.service.UmsAdminService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证商品审核留痕的"核验人"字段取自当前登录的后台管理员。
 *
 * <p>此前 {@code updateVerifyStatus} 硬编码 {@code setVertifyMan("test")}，审核记录全是假名，
 * 从留痕里读不出是谁审的。现在取当前登录管理员的 username；取不到时退回 {@code "system"}：
 * 无登录上下文（单元测试直调、未来的定时链）或账号已被删除（{@code getCurrentAdmin} 返回 null）
 * 都算取不到。退回时不抛异常——留痕缺名不应把审核动作整体打回。
 */
class ProductVerifyOperatorNameTest {

    private final PmsProductMapper productMapper = mock(PmsProductMapper.class);
    private final PmsProductVertifyRecordDao productVertifyRecordDao = mock(PmsProductVertifyRecordDao.class);
    private final UmsAdminService umsAdminService = mock(UmsAdminService.class);
    private final PmsProductServiceImpl service = new PmsProductServiceImpl();

    private static final List<Long> IDS = List.of(101L, 102L);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "productVertifyRecordDao", productVertifyRecordDao);
        ReflectionTestUtils.setField(service, "umsAdminService", umsAdminService);
    }

    private List<PmsProductVertifyRecord> capturedRecords() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PmsProductVertifyRecord>> captor = ArgumentCaptor.forClass(List.class);
        verify(productVertifyRecordDao).insertList(captor.capture());
        return captor.getValue();
    }

    private static UmsAdmin admin(String username) {
        UmsAdmin admin = new UmsAdmin();
        admin.setUsername(username);
        return admin;
    }

    @Test
    @DisplayName("E段-批345：登录态在位 ⇒ 核验人 = 当前账号 username（改前一律写着 test）")
    void operatorComesFromTheLoggedInAdmin() {
        when(umsAdminService.getCurrentAdmin()).thenReturn(admin("ops_alice"));

        service.updateVerifyStatus(IDS, 1, "审核意见");

        assertThat(capturedRecords()).hasSize(2)
                .allSatisfy(record -> assertThat(record.getVertifyMan()).isEqualTo("ops_alice"));
    }

    @Test
    @DisplayName("E段-批345：无登录上下文（NotLoginException）⇒ 退回 system，审核动作照常完成")
    void noLoginContextFallsBackToSystem() {
        when(umsAdminService.getCurrentAdmin())
                .thenThrow(new NotLoginException("会话缺少后台用户信息", "login", NotLoginException.INVALID_TOKEN));

        service.updateVerifyStatus(IDS, 1, "审核意见");

        assertThat(capturedRecords()).hasSize(2)
                .allSatisfy(record -> assertThat(record.getVertifyMan()).isEqualTo("system"));
    }

    @Test
    @DisplayName("E段-批345：账号行已被删（getCurrentAdmin 回 null）⇒ 同样退回 system")
    void deletedAdminFallsBackToSystem() {
        when(umsAdminService.getCurrentAdmin()).thenReturn(null);

        service.updateVerifyStatus(IDS, 0, "驳回");

        assertThat(capturedRecords()).hasSize(2)
                .allSatisfy(record -> assertThat(record.getVertifyMan()).isEqualTo("system"));
    }
}
