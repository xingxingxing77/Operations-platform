package com.dev.mall.portal.member.service;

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
     * 获取当前会员的默认收货地址。
     * 没有默认地址（包括一条地址都没有）时返回 {@code null} 而不抛错——“没设默认”是正常业务态。
     * 历史上 {@code add} 未清除旧默认值，库里可能存在多行 {@code defaultStatus=1}；
     * 此时取 id 最小的一行，保证读取结果确定（加唯一索引属于数据库结构变更，不在服务层处理）。
     */
    UmsMemberReceiveAddress getDefault();
}
