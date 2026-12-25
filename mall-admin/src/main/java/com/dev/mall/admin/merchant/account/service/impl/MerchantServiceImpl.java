package com.dev.mall.admin.merchant.account.service.impl;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.hutool.crypto.digest.BCrypt;
import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.constant.MerchantConstant;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.merchant.account.dao.MerchantMenuDao;
import com.dev.mall.admin.merchant.account.dto.MerchantLoginResult;
import com.dev.mall.admin.merchant.account.dto.MerchantProfile;
import com.dev.mall.admin.merchant.account.dto.MerchantRegisterParam;
import com.dev.mall.mapper.UmsMerchantMapper;
import com.dev.mall.mapper.UmsMerchantUserMapper;
import com.dev.mall.model.UmsMenu;
import com.dev.mall.model.UmsMerchant;
import com.dev.mall.model.UmsMerchantUser;
import com.dev.mall.admin.merchant.account.service.MerchantService;
import com.dev.mall.admin.merchant.account.security.StpMerchantUtil;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;
import java.util.UUID;

/**
 * 商家登录与主数据服务实现。
 *
 * <p>关键约束：登录归属只从 {@code ums_merchant_user.merchant_id} 反查，忽略入参里的 merchantId；
 * 商家主数据状态必须为 1（正常）才允许登录；禁用商家时吊销其账号的全部商家令牌。
 * 商家令牌与平台令牌用不同 loginType，各自会话键空间由 Sa-Token 隔离。
 */
@Service
public class MerchantServiceImpl implements MerchantService {

    private final UmsMerchantMapper merchantMapper;

    private final UmsMerchantUserMapper merchantUserMapper;

    private final MerchantMenuDao merchantMenuDao;

    @Value("${sa-token.token-prefix}")
    private String tokenPrefix;

    public MerchantServiceImpl(UmsMerchantMapper merchantMapper,
                               UmsMerchantUserMapper merchantUserMapper,
                               MerchantMenuDao merchantMenuDao) {
        this.merchantMapper = merchantMapper;
        this.merchantUserMapper = merchantUserMapper;
        this.merchantMenuDao = merchantMenuDao;
    }

    @Override
    public MerchantLoginResult login(String username, String password) {
        UmsMerchantUser user = merchantUserMapper.selectByUsername(username);
        if (user == null || user.getPassword() == null || !BCrypt.checkpw(password, user.getPassword())) {
            return MerchantLoginResult.fail("MERCHANT_UNAUTHENTICATED", "用户名或密码错误");
        }
        if (!Integer.valueOf(MerchantConstant.USER_STATUS_ENABLED).equals(user.getStatus())) {
            return MerchantLoginResult.fail("MERCHANT_DISABLED", "商家账号已禁用");
        }
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(user.getMerchantId());
        if (merchant == null || !Integer.valueOf(MerchantConstant.MERCHANT_STATUS_APPROVED).equals(merchant.getStatus())) {
            return MerchantLoginResult.fail("MERCHANT_DISABLED", "商家未启用或已被禁用");
        }
        StpMerchantUtil.login(user.getId());
        MerchantContext.Identity identity = new MerchantContext.Identity(
                merchant.getId(), user.getId(), user.getUsername(), user.getRole(), user.getNickName());
        StpMerchantUtil.getSession().set(MerchantConstant.SESSION_MERCHANT_INFO, identity);
        merchantUserMapper.updateLoginTime(user.getId());
        SaTokenInfo tokenInfo = StpMerchantUtil.getTokenInfo();

        MerchantLoginResult result = new MerchantLoginResult();
        result.setSuccess(true);
        result.setToken(tokenInfo.getTokenValue());
        result.setTokenHead(tokenPrefix + " ");
        result.setMerchantId(merchant.getId());
        result.setUsername(user.getUsername());
        result.setRole(user.getRole());
        return result;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public MerchantLoginResult register(MerchantRegisterParam param) {
        String username = param.getUsername().trim();
        if (merchantUserMapper.selectByUsername(username) != null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_USERNAME_TAKEN);
        }
        Date now = new Date();
        UmsMerchant merchant = new UmsMerchant();
        merchant.setMerchantNo("M" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase());
        merchant.setName(param.getName().trim());
        merchant.setContactName(param.getContactName().trim());
        merchant.setContactPhone(param.getContactPhone().trim());
        // 注册即登录：注册后商家直接为正常状态，账号直接启用，平台仍可随后在商家管理里禁用。
        merchant.setStatus(MerchantConstant.MERCHANT_STATUS_APPROVED);
        merchant.setCreateTime(now);
        merchant.setUpdateTime(now);
        try {
            merchantMapper.insert(merchant);
            UmsMerchantUser user = new UmsMerchantUser();
            user.setMerchantId(merchant.getId());
            user.setUsername(username);
            user.setPassword(BCrypt.hashpw(param.getPassword()));
            user.setNickName(param.getContactName().trim());
            user.setRole("OWNER");
            user.setStatus(MerchantConstant.USER_STATUS_ENABLED);
            user.setCreateTime(now);
            merchantUserMapper.insert(user);
        } catch (DuplicateKeyException e) {
            throw new ApiException(MerchantErrorCode.MERCHANT_USERNAME_TAKEN);
        }
        MerchantLoginResult result = login(username, param.getPassword());
        if (!result.isSuccess()) {
            throw new ApiException("商家注册后自动登录失败：" + result.getFailureMessage());
        }
        return result;
    }

    @Override
    public MerchantProfile profile(MerchantContext.Identity identity) {
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(identity.getMerchantId());
        UmsMerchantUser user = merchantUserMapper.selectByPrimaryKey(identity.getMerchantUserId());
        if (merchant == null || user == null) {
            Asserts.fail("商家或账号不存在");
        }
        MerchantProfile profile = new MerchantProfile();
        profile.setMerchantId(merchant.getId());
        profile.setMerchantNo(merchant.getMerchantNo());
        profile.setName(merchant.getName());
        profile.setContactName(merchant.getContactName());
        profile.setContactPhone(merchant.getContactPhone());
        profile.setMerchantStatus(merchant.getStatus());
        profile.setMerchantUserId(user.getId());
        profile.setUsername(user.getUsername());
        profile.setNickName(user.getNickName());
        profile.setRole(user.getRole());
        return profile;
    }

    @Override
    public List<UmsMenu> listMerchantMenus() {
        return merchantMenuDao.selectMerchantMenus();
    }

    @Override
    public CommonPage<UmsMerchant> listMerchants(String keyword, Integer status, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return CommonPage.restPage(merchantMapper.selectList(keyword, status));
    }

    @Override
    public int approve(Long id) {
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(id);
        if (merchant == null) {
            Asserts.fail("商家不存在");
        }
        return merchantMapper.updateStatus(id, MerchantConstant.MERCHANT_STATUS_APPROVED);
    }

    @Override
    public int disable(Long id) {
        UmsMerchant merchant = merchantMapper.selectByPrimaryKey(id);
        if (merchant == null) {
            Asserts.fail("商家不存在");
        }
        int updated = merchantMapper.updateStatus(id, MerchantConstant.MERCHANT_STATUS_DISABLED);
        if (updated > 0) {
            for (UmsMerchantUser user : merchantUserMapper.selectByMerchantId(id)) {
                StpMerchantUtil.logout(user.getId());
            }
        }
        return updated;
    }
}
