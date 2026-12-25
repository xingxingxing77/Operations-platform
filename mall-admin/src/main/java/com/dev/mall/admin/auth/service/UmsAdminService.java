package com.dev.mall.admin.auth.service;

import cn.dev33.satoken.stp.SaTokenInfo;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.admin.auth.dto.UmsAdminParam;
import com.dev.mall.admin.auth.dto.UpdateAdminPasswordParam;
import com.dev.mall.model.*;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 后台管理员Service：注册、登录、登出、信息与密码维护、角色/资源关系查询。
 */
public interface UmsAdminService {
    /**
     * 根据用户名获取后台管理员
     */
    UmsAdmin getAdminByUsername(String username);

    /**
     * 注册功能
     */
    UmsAdmin register(UmsAdminParam umsAdminParam);

    /**
     * 登录功能
     * @param username 用户名
     * @param password 密码
     */
    SaTokenInfo login(String username, String password);

    /**
     * 取当前后台登录用户（含权限串）。权限串是<b>登录时</b>写进 Sa-Token 会话的那一份快照，
     * 角色/资源改绑后必须重新登录才生效。
     * 无会话时返回 {@code null}（调用方一律<b>失败关闭</b>，不得把 null 当作"放行"）。
     */
    UserDto getCurrentUserDto();

    /**
     * 根据用户id获取用户
     */
    UmsAdmin getItem(Long id);

    /**
     * 根据用户名或昵称分页查询用户
     */
    List<UmsAdmin> list(String keyword, Integer pageSize, Integer pageNum);

    /**
     * 修改指定用户信息
     */
    int update(Long id, UmsAdmin admin);

    /**
     * 删除指定用户
     */
    int delete(Long id);

    /**
     * 修改用户角色关系
     */
    @Transactional
    int updateRole(Long adminId, List<Long> roleIds);

    /**
     * 获取用户对于角色
     */
    List<UmsRole> getRoleList(Long adminId);

    /**
     * 获取指定用户的可访问资源
     */
    List<UmsResource> getResourceList(Long adminId);

    /**
     * 修改密码
     */
    int updatePassword(UpdateAdminPasswordParam updatePasswordParam);

    /**
     * 获取当前登录后台用户
     */
    UmsAdmin getCurrentAdmin();

    /**
     * 登出操作
     */
    void logout();
}
