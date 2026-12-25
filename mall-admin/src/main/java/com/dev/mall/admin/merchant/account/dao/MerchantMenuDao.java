package com.dev.mall.admin.merchant.account.dao;

import com.dev.mall.model.UmsMenu;

import java.util.List;

/** 商家后台菜单查询（按 {@code ums_menu.realm='merchant'} 过滤，D123/前端裁定 1）。 */
public interface MerchantMenuDao {

    List<UmsMenu> selectMerchantMenus();
}
