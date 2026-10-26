package com.dev.mall.service.impl;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.BCrypt;
import cn.hutool.extra.spring.SpringUtil;
import cn.hutool.json.JSONUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.constant.AuthConstant;
import com.dev.mall.common.dto.UserDto;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.UmsAdminRoleRelationDao;
import com.dev.mall.dto.UmsAdminParam;
import com.dev.mall.dto.UpdateAdminPasswordParam;
import com.dev.mall.mapper.UmsAdminLoginLogMapper;
import com.dev.mall.mapper.UmsAdminMapper;
import com.dev.mall.mapper.UmsAdminRoleRelationMapper;
import com.dev.mall.model.*;
import com.dev.mall.service.UmsAdminCacheService;
import com.dev.mall.service.UmsAdminService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 后台管理员账号服务实现：注册、登录（基于 Sa-Token 签发会话）、查询、增删改、
 * 角色/资源分配与改密。
 *
 * <p>关键约束：密码一律 BCrypt 加密存储；查询类接口返回前必须清掉 password 字段，
 * 不把散列吐给前端；停用或删除账号时要同时吊销其在线会话，否则旧 token 仍然可用。
 */
@Service
public class UmsAdminServiceImpl implements UmsAdminService {
    private static final Logger LOGGER = LoggerFactory.getLogger(UmsAdminServiceImpl.class);
    @Autowired
    private UmsAdminMapper adminMapper;
    @Autowired
    private UmsAdminRoleRelationMapper adminRoleRelationMapper;
    @Autowired
    private UmsAdminRoleRelationDao adminRoleRelationDao;
    @Autowired
    private UmsAdminLoginLogMapper loginLogMapper;
    @Autowired
    private UmsAdminCacheService adminCacheService;

    @Override
    public UmsAdmin getAdminByUsername(String username) {
        UmsAdminExample example = new UmsAdminExample();
        example.createCriteria().andUsernameEqualTo(username);
        List<UmsAdmin> adminList = adminMapper.selectByExample(example);
        if (adminList != null && adminList.size() > 0) {
            return adminList.get(0);
        }
        return null;
    }

    /** 注册新管理员：用户名重复时返回 null，密码以 BCrypt 加密入库，初始状态为启用。 */
    @Override
    public UmsAdmin register(UmsAdminParam umsAdminParam) {
        UmsAdmin umsAdmin = new UmsAdmin();
        BeanUtils.copyProperties(umsAdminParam, umsAdmin);
        umsAdmin.setCreateTime(new Date());
        umsAdmin.setStatus(1);
        //查询是否有相同用户名的用户
        UmsAdminExample example = new UmsAdminExample();
        example.createCriteria().andUsernameEqualTo(umsAdmin.getUsername());
        List<UmsAdmin> umsAdminList = adminMapper.selectByExample(example);
        if (umsAdminList.size() > 0) {
            return null;
        }
        //将密码进行加密操作
        String encodePassword = BCrypt.hashpw(umsAdmin.getPassword());
        umsAdmin.setPassword(encodePassword);
        adminMapper.insert(umsAdmin);
        return umsAdmin;
    }

    /** 校验用户名、密码与启用状态，成功后经 Sa-Token 签发 token，并把用户信息与权限列表写入会话。 */
    @Override
    public SaTokenInfo login(String username, String password) {
        if(StrUtil.isEmpty(username)||StrUtil.isEmpty(password)){
            Asserts.fail("用户名或密码不能为空！");
        }
        UmsAdmin admin = getAdminByUsername(username);
        if(admin==null){
            Asserts.fail("找不到该用户！");
        }
        if (!BCrypt.checkpw(password, admin.getPassword())) {
            Asserts.fail("密码不正确！");
        }
        if(admin.getStatus()!=1){
            Asserts.fail("该账号已被禁用！");
        }
        // 登录校验成功后，一行代码实现登录
        StpUtil.login(admin.getId());
        UserDto userDto = new UserDto();
        userDto.setId(admin.getId());
        userDto.setUsername(admin.getUsername());
        userDto.setClientId(AuthConstant.ADMIN_CLIENT_ID);
        List<UmsResource> resourceList = getResourceList(admin.getId());
        List<String> permissionList = resourceList.stream().map(item -> item.getId() + ":" + item.getName()).toList();
        userDto.setPermissionList(permissionList);
        // 将用户信息存储到Session中
        StpUtil.getSession().set(AuthConstant.STP_ADMIN_INFO,userDto);
        // 获取当前登录用户Token信息
        SaTokenInfo saTokenInfo = StpUtil.getTokenInfo();
//        updateLoginTimeByUsername(username);
        insertLoginLog(admin);
        return saTokenInfo;
    }

    /**
     * 添加登录记录
     */
    private void insertLoginLog(UmsAdmin admin) {
        if(admin==null) return;
        UmsAdminLoginLog loginLog = new UmsAdminLoginLog();
        loginLog.setAdminId(admin.getId());
        loginLog.setCreateTime(new Date());
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        HttpServletRequest request = attributes.getRequest();
        loginLog.setIp(request.getRemoteAddr());
        loginLogMapper.insert(loginLog);
    }

    /**
     * 根据用户名修改登录时间
     */
    private void updateLoginTimeByUsername(String username) {
        UmsAdmin record = new UmsAdmin();
        record.setLoginTime(new Date());
        UmsAdminExample example = new UmsAdminExample();
        example.createCriteria().andUsernameEqualTo(username);
        adminMapper.updateByExampleSelective(record, example);
    }

    @Override
    public UmsAdmin getItem(Long id) {
        UmsAdmin admin = adminMapper.selectByPrimaryKey(id);
        // 读接口不外泄密码散列：实体上没有加 @JsonIgnore（加注解会把写侧的注册/更新入参一起吞掉，
        // register 里显式 setPassword(null) 才是原意），所以在查询接口里手动清空。
        if (admin != null) {
            admin.setPassword(null);
        }
        return admin;
    }

    @Override
    public List<UmsAdmin> list(String keyword, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        UmsAdminExample example = new UmsAdminExample();
        UmsAdminExample.Criteria criteria = example.createCriteria();
        if (!StringUtils.isEmpty(keyword)) {
            criteria.andUsernameLike("%" + keyword + "%");
            example.or(example.createCriteria().andNickNameLike("%" + keyword + "%"));
        }
        List<UmsAdmin> admins = adminMapper.selectByExample(example);
        // 改前这个接口会把全部管理员的 BCrypt 密码散列序列化出去（任何已登录管理员或脚本都能整批拉走
        // 去离线破解）。清在这里、不给实体加注解：注解会连 /admin/update 的请求体反序列化一起吞掉。
        for (UmsAdmin admin : admins) {
            if (admin != null) {
                admin.setPassword(null);
                // 列表补角色名（只读聚合）：前端此前拿不到角色，只能显示「—」
                List<UmsRole> roles = adminRoleRelationDao.getRoleList(admin.getId());
                admin.setRoles(roles == null || roles.isEmpty() ? null
                        : roles.stream().map(UmsRole::getName).collect(Collectors.joining(", ")));
            }
        }
        return admins;
    }

    @Override
    public int update(Long id, UmsAdmin admin) {
        admin.setId(id);
        UmsAdmin rawAdmin = adminMapper.selectByPrimaryKey(id);
        if (rawAdmin == null) {
            // id 不存在时下一行 rawAdmin.getPassword() 会抛 NPE，变成裸 HTTP 500，这里先拦住
            Asserts.fail("用户不存在");
        }
        if(rawAdmin.getPassword().equals(admin.getPassword())){
            //与原加密密码相同的不需要修改
            admin.setPassword(null);
        }else{
            //与原加密密码不同的需要加密修改
            if(StrUtil.isEmpty(admin.getPassword())){
                admin.setPassword(null);
            }else{
                admin.setPassword(BCrypt.hashpw(admin.getPassword()));
            }
        }
        int count = adminMapper.updateByPrimaryKeySelective(admin);
        adminCacheService.delAdmin(id);
        // 停用即吊销会话：status 只在 login() 里校验一次，鉴权拦截器只做 StpUtil.checkLogin()，
        // 而 Sa-Token 的 token 有效期是 7 天（timeout: 604800）且未开活跃超时（active-timeout: -1）
        // ⇒ 改前被停用的账号拿着旧 token 还有整整 7 天全权访问。
        if (count > 0 && Integer.valueOf(0).equals(admin.getStatus())) {
            revokeAdminSession(id, "停用");
        }
        return count;
    }

    @Override
    public int delete(Long id) {
        int count = adminMapper.deleteByPrimaryKey(id);
        adminCacheService.delAdmin(id);
        // 删号同样要吊销会话（账号已从库里删除、旧 token 还能用是更糟的情形）
        if (count > 0) {
            revokeAdminSession(id, "删除");
        }
        return count;
    }

    /**
     * 吊销某个管理员账号的全部在线会话（Sa-Token 按 loginId 注销）。protected 是为了在单元测试中覆写：
     * StpUtil 是静态调用，测试环境没有 Sa-Token 上下文，只有这一层可替换。
     *
     * <p>吊销失败必须显式报错：库里的账号状态已经改了、人还在线，是最难事后发现的问题之一，
     * 所以失败时返回提示让操作者重试（本方法幂等，重试安全）。
     *
     * <p>边界：当前按 loginId 吊销依赖票据里带 loginId、服务端持有对应会话；若将来换成完全不查
     * 服务端会话的纯无状态验签，这条路会失效，那时必须改成会话黑名单。
     */
    protected void revokeAdminSession(Long adminId, String reason) {
        try {
            logoutByLoginId(adminId);
            LOGGER.info("后台账号会话已吊销 adminId:{} 原因:{}", adminId, reason);
        } catch (Exception e) {
            LOGGER.error("吊销后台会话失败，adminId:{} 原因:{} 但账面已改", adminId, reason, e);
            Asserts.fail("账号已" + reason + "，但吊销其在线会话失败（多半是 Redis 不可用）："
                    + "该账号仍可能在使用旧票，请重试「" + reason + "」或立即人工踢下线");
        }
    }

    /**
     * 把 Sa-Token 的静态调用单独包一层：StpUtil 是静态方法，抽出来才能在单元测试中
     * 同时验证「成功时不额外动作」与「失败必须报错」两种行为。
     */
    protected void logoutByLoginId(Long adminId) {
        StpUtil.logout(adminId);
    }

    @Override
    public int updateRole(Long adminId, List<Long> roleIds) {
        int count = roleIds == null ? 0 : roleIds.size();
        //先删除原来的关系
        UmsAdminRoleRelationExample adminRoleRelationExample = new UmsAdminRoleRelationExample();
        adminRoleRelationExample.createCriteria().andAdminIdEqualTo(adminId);
        adminRoleRelationMapper.deleteByExample(adminRoleRelationExample);
        //建立新关系
        if (!CollectionUtils.isEmpty(roleIds)) {
            List<UmsAdminRoleRelation> list = new ArrayList<>();
            for (Long roleId : roleIds) {
                UmsAdminRoleRelation roleRelation = new UmsAdminRoleRelation();
                roleRelation.setAdminId(adminId);
                roleRelation.setRoleId(roleId);
                list.add(roleRelation);
            }
            adminRoleRelationDao.insertList(list);
        }
        return count;
    }

    @Override
    public List<UmsRole> getRoleList(Long adminId) {
        return adminRoleRelationDao.getRoleList(adminId);
    }

    @Override
    public List<UmsResource> getResourceList(Long adminId) {
        return adminRoleRelationDao.getResourceList(adminId);
    }

    /** 修改密码：返回 1 成功；-1 入参缺失；-2 用户不存在；-3 旧密码不正确。成功后清掉该账号缓存。 */
    @Override
    public int updatePassword(UpdateAdminPasswordParam param) {
        if(StrUtil.isEmpty(param.getUsername())
                ||StrUtil.isEmpty(param.getOldPassword())
                ||StrUtil.isEmpty(param.getNewPassword())){
            return -1;
        }
        UmsAdminExample example = new UmsAdminExample();
        example.createCriteria().andUsernameEqualTo(param.getUsername());
        List<UmsAdmin> adminList = adminMapper.selectByExample(example);
        if(CollUtil.isEmpty(adminList)){
            return -2;
        }
        UmsAdmin umsAdmin = adminList.get(0);
        if(!BCrypt.checkpw(param.getOldPassword(),umsAdmin.getPassword())){
            return -3;
        }
        umsAdmin.setPassword(BCrypt.hashpw(param.getNewPassword()));
        adminMapper.updateByPrimaryKey(umsAdmin);
        adminCacheService.delAdmin(umsAdmin.getId());
        return 1;
    }

    @Override
    public UserDto getCurrentUserDto() {
        return (UserDto) StpUtil.getSession().get(AuthConstant.STP_ADMIN_INFO);
    }

    @Override
    public UmsAdmin getCurrentAdmin() {
        UserDto userDto = (UserDto) StpUtil.getSession().get(AuthConstant.STP_ADMIN_INFO);
        if (userDto == null) {
            // token 仍有效但会话里没有 adminInfo（会话被清空或数据被迁移过）时，
            // 下一行 userDto.getId() 会抛 NPE 变成裸 HTTP 500。这里按「未登录」处理，
            // 由 AdminSaTokenExceptionHandler 统一转成 HTTP 200 + code:401（与会员侧同类修法）。
            throw new NotLoginException("会话缺少后台用户信息", StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        UmsAdmin admin = adminCacheService.getAdmin(userDto.getId());
        if (admin == null) {
            admin = adminMapper.selectByPrimaryKey(userDto.getId());
            adminCacheService.setAdmin(admin);
        }
        return admin;
    }
    @Override
    public void logout() {
        //先清空缓存
        UserDto userDto = (UserDto) StpUtil.getSession().get(AuthConstant.STP_ADMIN_INFO);
        if (userDto == null) {
            // 与 getCurrentAdmin 相同：缺 adminInfo 时下一行 userDto.getId() 会抛 NPE 变成裸 HTTP 500
            throw new NotLoginException("会话缺少后台用户信息", StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        adminCacheService.delAdmin(userDto.getId());
        //再调用sa-token的登出方法
        StpUtil.logout();
    }
}
