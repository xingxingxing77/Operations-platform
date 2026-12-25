package com.dev.mall.admin.merchant.account.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.admin.merchant.account.dto.MerchantLoginResult;
import com.dev.mall.admin.merchant.account.dto.MerchantProfile;
import com.dev.mall.admin.merchant.account.dto.MerchantRegisterParam;
import com.dev.mall.model.UmsMenu;
import com.dev.mall.model.UmsMerchant;

import java.util.List;

/** 商家主数据、商家登录态与平台侧商家审核/禁用服务（B-MT1）。 */
public interface MerchantService {

    /** 商家账号登录：口令校验 + 商家/账号启停状态校验，成功后签发商家独立令牌。 */
    MerchantLoginResult login(String username, String password);

    /** 商家注册（注册即登录）：创建正常状态商家与 OWNER 账号并签发商家令牌；用户名重复抛 409。 */
    MerchantLoginResult register(MerchantRegisterParam param);

    /** 当前令牌对应商家的资料；merchantId 只取 MerchantContext。 */
    MerchantProfile profile(MerchantContext.Identity identity);

    /** 商家侧菜单树（realm=merchant）；返回列表按 sort/id 排好，前端按 parentId 组装。 */
    List<UmsMenu> listMerchantMenus();

    /** 平台商家列表（分页）；keyword 匹配店名/商家编号，status 为空不限。 */
    CommonPage<UmsMerchant> listMerchants(String keyword, Integer status, Integer pageSize, Integer pageNum);

    /** 平台审核通过（0 待审核 / 2 禁用 → 1 正常）。 */
    int approve(Long id);

    /** 平台禁用商家并吊销其账号的全部商家会话（2 禁用）。 */
    int disable(Long id);
}
