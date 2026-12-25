package com.dev.mall.admin.merchant.order.service;

import com.dev.mall.model.OmsSubOrder;

import java.util.List;

/**
 * 商家面子单服务（B-MT4 / 接口清单 M4-01~M4-03）：
 * 列表/详情/发货都以令牌上下文里的 merchantId 作为归属条件，SQL 带 merchant_id；
 * 资源不属于当前商家统一 404，状态不对 409；平台管理员可代发货（不按商家过滤）。
 */
public interface MerchantSubOrderService {

    /** 当前商家子单分页列表（status/子单号或父单号 keyword 过滤；请求里的 merchantId 不参与）。 */
    List<OmsSubOrder> list(Long merchantId, Integer status, String keyword, Integer pageSize, Integer pageNum);

    /** 子单详情（含明细 items）；不存在或非当前商家 404。 */
    OmsSubOrder detail(Long merchantId, Long id);

    /** 商家给自己的子单发货：先核归属再 CAS status 1→2，成功后同事务重算父单状态。 */
    int ship(Long merchantId, Long id, String deliveryCompany, String deliverySn);

    /** 平台管理员代发货：不按商家过滤，子单不存在 404、状态不对 409，同样重算父单状态。 */
    int shipByPlatform(Long id, String deliveryCompany, String deliverySn);
}
