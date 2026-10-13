package com.dev.mall.service.impl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.mapper.UmsAdminMapper;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.service.UmsAdminCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批339 判据 · 后台凭据外泄与「停用不吊销会话」两格。
 *
 * <p>① {@code /admin/list} 与 {@code /admin/{id}} 改前直接把 model 序列化出去，而 {@code UmsAdmin.password}
 * 全仓没有 {@code @JsonIgnore} ⇒ 任何登录管理员（或一枚脚本）能把**全体后台账号的 BCrypt 散列**整批拉走离线破解。
 * 清在这里而不是给 model 加注解：注解会连 {@code /admin/update} 的请求体一起吃掉（{@code register} 里显式
 * {@code setPassword(null)} 才是这份代码的原意）。
 *
 * <p>② 停用/删除只清了业务缓存：{@code status} 只在 {@code login():100} 读一次，拦截器只做
 * {@code StpUtil.checkLogin()}（{@code AdminAuthWebConfig:91}），而 {@code application.yml:125-127} 是
 * {@code timeout: 604800} + {@code active-timeout: -1} ⇒ **被停用的账号拿着旧票还有 7 天全权**。
 * 吊销抽成 {@code protected revokeAdminSession} 这枚接缝：单测档没有 Sa-Token 上下文（{@code StpUtil} 是静态门），
 * 只能钉「谁被触发」与「失败必须响亮」；**真票当场失效那一格由 {@code AdminSessionGuardIT} 在容器里证**。
 */
class AdminCredentialAndSessionTest {

    private static final long ADMIN_ID = 5L;
    private static final String HASH = "$2a$10$abcdefghijklmnopqrstuv";

    private UmsAdminMapper adminMapper;
    private UmsAdminCacheService cacheService;

    /** 记录吊销触发的子类（接缝存在的理由之一） */
    private static class Recording extends UmsAdminServiceImpl {
        final List<String> revoked = new ArrayList<>();

        @Override
        protected void revokeAdminSession(Long adminId, String reason) {
            revoked.add(adminId + "/" + reason);
        }
    }

    @BeforeEach
    void setUp() {
        adminMapper = mock(UmsAdminMapper.class);
        cacheService = mock(UmsAdminCacheService.class);
    }

    private static UmsAdmin stored() {
        UmsAdmin admin = new UmsAdmin();
        admin.setId(ADMIN_ID);
        admin.setUsername("it_admin");
        admin.setPassword(HASH);
        admin.setStatus(1);
        return admin;
    }

    @Test
    @DisplayName("判据①a：/admin/{id} 那条读口不再把散列带出去（而库里确实有这一列 = 阳性对照）")
    void getItemHidesTheHash() {
        UmsAdminServiceImpl service = new UmsAdminServiceImpl();
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        when(adminMapper.selectByPrimaryKey(ADMIN_ID)).thenReturn(stored());

        UmsAdmin read = service.getItem(ADMIN_ID);
        assertEquals("it_admin", read.getUsername(), "其余字段照常给（不能把整行清空当修法）");
        assertNull(read.getPassword(), "🔴 散列不能出现在响应里");
    }

    @Test
    @DisplayName("判据①b：/admin/list 每一条都不带散列；空行（null 元素）不许把列表打成 NPE")
    void listHidesTheHashForEveryRow() {
        UmsAdminServiceImpl service = new UmsAdminServiceImpl();
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        when(adminMapper.selectByExample(any())).thenReturn(new ArrayList<>(List.of(stored(), stored())));

        List<UmsAdmin> rows = service.list("it", 5, 1);
        assertEquals(2, rows.size());
        for (UmsAdmin row : rows) {
            assertNull(row.getPassword());
            assertEquals("it_admin", row.getUsername());
        }
    }

    @Test
    @DisplayName("判据②a：改状态为 0（含 /admin/updateStatus 那条委托）⇒ 触发吊销；改回 1 ⇒ 不触发")
    void disablingTriggersRevocation() {
        Recording service = new Recording();
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        ReflectionTestUtils.setField(service, "adminCacheService", cacheService);
        when(adminMapper.selectByPrimaryKey(ADMIN_ID)).thenReturn(stored());
        when(adminMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        UmsAdmin disable = new UmsAdmin();
        disable.setStatus(0);
        service.update(ADMIN_ID, disable);
        assertEquals(List.of(ADMIN_ID + "/停用"), service.revoked);

        // 正向的反面：把状态改回 1 不该踢人（否则会误伤正在干活的账号）
        UmsAdmin enable = new UmsAdmin();
        enable.setStatus(1);
        service.update(ADMIN_ID, enable);
        assertEquals(1, service.revoked.size(), "启用不该再触发一次");
    }

    @Test
    @DisplayName("判据②b：删除触发吊销；没删到行（不存在）⇒ 不触发")
    void deleteTriggersRevocation() {
        Recording service = new Recording();
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        ReflectionTestUtils.setField(service, "adminCacheService", cacheService);
        when(adminMapper.deleteByPrimaryKey(ADMIN_ID)).thenReturn(1);

        service.delete(ADMIN_ID);
        assertEquals(List.of(ADMIN_ID + "/删除"), service.revoked);

        when(adminMapper.deleteByPrimaryKey(404L)).thenReturn(0);
        service.delete(404L);
        assertEquals(1, service.revoked.size(), "删了个不存在的 id 不该报吊销过");
    }

    @Test
    @DisplayName("判据②c：吊销那层抛错时**必须响亮**（⛔ 不许静默：库改了、人还在线是最难发现的洞）")
    void revocationFailureIsSurfacedNotSwallowed() {
        UmsAdminServiceImpl service = new UmsAdminServiceImpl() {
            @Override
            protected void logoutByLoginId(Long adminId) {
                throw new IllegalStateException("模拟 Redis 不可用");
            }
        };
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        ReflectionTestUtils.setField(service, "adminCacheService", cacheService);
        when(adminMapper.selectByPrimaryKey(ADMIN_ID)).thenReturn(stored());
        when(adminMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        UmsAdmin disable = new UmsAdmin();
        disable.setStatus(0);
        ApiException e = assertThrows(ApiException.class, () -> service.update(ADMIN_ID, disable));
        assertTrue(String.valueOf(e.getMessage()).contains("吊销"), "要说清「改是改了、票还没废」，实得：" + e.getMessage());
        assertTrue(String.valueOf(e.getMessage()).contains("重试"), "还得给下一步动作，实得：" + e.getMessage());
    }

    @Test
    @DisplayName("判据②d（阳性对照）：静态门正常返回时不打扰业务流程 —— update 照旧回行数、不报错")
    void successfulRevocationStaysQuiet() {
        List<Long> logoutCalls = new ArrayList<>();
        UmsAdminServiceImpl service = new UmsAdminServiceImpl() {
            @Override
            protected void logoutByLoginId(Long adminId) {
                logoutCalls.add(adminId);
            }
        };
        ReflectionTestUtils.setField(service, "adminMapper", adminMapper);
        ReflectionTestUtils.setField(service, "adminCacheService", cacheService);
        when(adminMapper.selectByPrimaryKey(ADMIN_ID)).thenReturn(stored());
        when(adminMapper.updateByPrimaryKeySelective(any())).thenReturn(1);

        UmsAdmin disable = new UmsAdmin();
        disable.setStatus(0);
        assertEquals(1, service.update(ADMIN_ID, disable));
        assertEquals(List.of(ADMIN_ID), logoutCalls, "🔴 真被调用的是 Sa-Token 那一层，且用的是 loginId");
    }
}
