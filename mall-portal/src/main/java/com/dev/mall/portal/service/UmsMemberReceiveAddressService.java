package com.dev.mall.portal.service;

import com.dev.mall.model.UmsMemberReceiveAddress;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 用户地址管理Service
 */
public interface UmsMemberReceiveAddressService {
    /**
     * 添加收货地址
     */
    @Transactional
    int add(UmsMemberReceiveAddress address);

    /**
     * 删除收货地址
     * @param id 地址表的id
     */
    int delete(Long id);

    /**
     * 修改收货地址
     * @param id 地址表的id
     * @param address 修改的收货地址信息
     */
    @Transactional
    int update(Long id, UmsMemberReceiveAddress address);

    /**
     * 返回当前用户的收货地址
     */
    List<UmsMemberReceiveAddress> list();

    /**
     * 获取地址详情
     * @param id 地址id
     */
    UmsMemberReceiveAddress getItem(Long id);

    /**
     * 批30 N-13：获取当前会员的默认收货地址。
     * 没有默认地址（含一条地址都没有）返回 {@code null}，不抛错——「没设默认」是正常业务态。
     * 存在多行 {@code defaultStatus=1} 时取 id 最小的一行（改 {@code add} 不清旧默认值留下的历史脏数据，
     * 唯一索引属 DDL、本批禁做，这里只保证读取是确定的）。
     */
    UmsMemberReceiveAddress getDefault();
}
