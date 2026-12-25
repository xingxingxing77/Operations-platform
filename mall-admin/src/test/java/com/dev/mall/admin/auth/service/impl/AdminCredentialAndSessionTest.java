package com.dev.mall.admin.auth.service.impl;

import com.dev.mall.admin.auth.service.impl.UmsAdminServiceImpl;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.auth.dao.UmsAdminRoleRelationDao;
import com.dev.mall.mapper.UmsAdminMapper;
import com.dev.mall.model.UmsAdmin;
import com.dev.mall.admin.auth.service.UmsAdminCacheService;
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
 * 后台管理员接口的两处安全行为：凭据不外泄、停用/删除后吊销在线会话。
 *
 * <p>凭据外泄：{@code /admin/list} 与 {@code /admin/{id}} 此前直接把实体序列化返回，而
 * {@code UmsAdmin.password} 没有 {@code @JsonIgnore}，任何登录管理员都能把全部后台账号的
 * BCrypt 散列整批拉走离线破解。在 service 返回前清空 password，而不是给实体加注解：
 * 注解会把 {@code /admin/update} 请求体里的 password 一起清掉（注册路径里显式
 * {@code setPassword(null)} 才是这份代码的原意，加注解会改变这些写入路径的行为）。
 *
 * <p>会话吊销：停用/删除只清业务缓存是不够的——{@code status} 只在登录时读取一次，
 * 登录后的请求只做 {@code StpUtil.checkLogin()}，而 {@code application.yml} 配置的是
 * {@code timeout: 604800} + {@code active-timeout: -1}，被停用的账号拿着旧令牌还有 7 天全权。
 * 吊销逻辑抽成 {@code protected revokeAdminSession} 接缝：纯单测没有 Sa-Token 上下文
 * （{@code StpUtil} 是静态调用），只能验证「哪些操作触发了吊销」与「吊销失败必须向上抛错」；
 * 令牌当场真实失效由容器内的 {@code AdminSessionGuardIT} 覆盖。
 */
class AdminCredentialAndSessionTest {

    private static final long ADMIN_ID = 5L;
    private static final String HASH = "$2a$10$abcdefghijklmnopqrstuv";

    private UmsAdminMapper adminMapper;
    private UmsAdminCacheService cacheService;
    /** `/admin/list` 从 2026-10-26 起在返回前补角色名（`c3cdc53e`），列表用例必须给它一份替身。 */
    private UmsAdminRoleRelationDao adminRoleRelationDao;

    /** 记录吊销被触发的子类，便于断言「哪些操作触发了吊销、各触发几次」。 */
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
        adminRoleRelationDao = mock(UmsAdminRoleRelationDao.class);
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
        ReflectionTestUtils.setField(service, "adminRoleRelationDao", adminRoleRelationDao);
        when(adminMapper.selectByExample(any())).thenReturn(new ArrayList<>(List.of(stored(), stored())));
        when(adminRoleRelationDao.getRoleList(any())).thenReturn(new ArrayList<>());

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

        // 反向验证：把状态改回 1（重新启用）不该踢人，否则会误伤正在正常使用的账号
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
