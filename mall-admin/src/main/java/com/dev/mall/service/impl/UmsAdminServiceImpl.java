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
 * UmsAdminService实现类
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
        // 批339 · 读侧不吐散列：`UmsAdmin.password` 全仓没有 @JsonIgnore（加它会把**写侧入参**一起吃掉，
        // 而 register 里显式 `setPassword(null)` 才是这份代码的原意），所以在这里清。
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
        // 批339 · 改前这条口把**全体后台账号的 BCrypt 散列**序列化出去（任何登录管理员，或一枚脚本，
        // 都能整批拉走离线破解）。⛔ 清在这里、不给 model 加注解：注解会连 /admin/update 的请求体一起吞掉。
        for (UmsAdmin admin : admins) {
            if (admin != null) {
                admin.setPassword(null);
            }
        }
        return admins;
    }

    @Override
    public int update(Long id, UmsAdmin admin) {
        admin.setId(id);
        UmsAdmin rawAdmin = adminMapper.selectByPrimaryKey(id);
        if (rawAdmin == null) {
            // 🔴 批A（审查修复）：id 不存在时改前下一行 rawAdmin.getPassword() 抛 NPE ⇒ 裸 HTTP 500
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
        // 🔴 批339 · 停用即吊销：`status` 只在 `login():100` 读一次，而拦截器只做 `StpUtil.checkLogin()`
        //   （AdminAuthWebConfig:91），`application.yml:125-127` 是 `timeout: 604800` + `active-timeout: -1`
        //   ⇒ 改前**被停用的账号拿着旧票还有整整 7 天全权**（业务口全通）。
        if (count > 0 && Integer.valueOf(0).equals(admin.getStatus())) {
            revokeAdminSession(id, "停用");
        }
        return count;
    }

    @Override
    public int delete(Long id) {
        int count = adminMapper.deleteByPrimaryKey(id);
        adminCacheService.delAdmin(id);
        // 批339 · 删号同样要吊销（人在库里没了、票还能用 = 更坏的一种）
        if (count > 0) {
            revokeAdminSession(id, "删除");
        }
        return count;
    }

    /**
     * 批339 · 吊销某个后台账号手里的全部 Sa-Token。抽成 protected 接缝有两个理由：
     * 单测档没有 Sa-Token 上下文（`StpUtil` 是静态门），只有这一层可注入；
     * 且吊销失败**必须响亮**——库已经改了、人还在线，是最难事后发现的一种洞，
     * 所以失败时回一句「改是改了、票还没废」让操作者重试（本方法幂等，重试安全）。
     *
     * <p>⚠️ 边界：Sa-Token 按 loginId 吊销，与本仓的 JWT-Simple 无状态票据同轴（票据里带 loginId）；
     * 若哪天换成纯无状态验签（不查服务端会话），这条路会失效，那时必须改成会话黑名单。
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
     * Sa-Token 那扇静态门单独抽一层：抽出来才能在单测里同时钉住「成功时不打扰」与「失败必须响亮」两格
     * （{@code StpUtil} 是静态方法，不抽就只能在真容器里证 —— 那一格归 {@code AdminSessionGuardIT}）。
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
            // 🔴 批A（审查修复，T-22 同族 admin 半边）：票仍有效但会话里没有 adminInfo（会话被清/换过库）时，
            //    改前下一行 userDto.getId() 抛 NPE ⇒ 裸 HTTP 500。归到「未登录」口径，
            //    由 AdminSaTokenExceptionHandler 转 HTTP 200 + code:401（与批105 会员侧同一修法）。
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
            // 🔴 批A（审查修复）：同 getCurrentAdmin 的口径 —— 缺 adminInfo 时改前 userDto.getId() NPE 裸 500
            throw new NotLoginException("会话缺少后台用户信息", StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        adminCacheService.delAdmin(userDto.getId());
        //再调用sa-token的登出方法
        StpUtil.logout();
    }
}
