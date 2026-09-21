package com.dev.mall.component;

import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * @description 自定义权限验证接口扩展
 * @date 2024/1/25
 */
@Component
public class StpInterfaceImpl implements StpInterface {

    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        // 返回此loginId拥有的权限码列表
        if(StpUtil.getLoginType().equals(loginType)){
            //后台用户需返回
            UserDto userdto = (UserDto) StpUtil.getSession().get(AuthConstant.STP_ADMIN_INFO);
            //取不到用户信息时按「无任何权限」处理，让它走正常的 403 而不是抛 NPE 变成 500
            if (userdto == null || userdto.getPermissionList() == null) {
                return Collections.emptyList();
            }
            return userdto.getPermissionList();
        }else{
            //前台用户无需返回
            return null;
        }
    }

    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        // 返回此 loginId 拥有的角色码列表
        return null;
    }

}

