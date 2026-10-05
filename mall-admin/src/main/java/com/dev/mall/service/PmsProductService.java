package com.dev.mall.service;

import com.dev.mall.dto.PmsProductParam;
import com.dev.mall.dto.PmsProductQueryParam;
import com.dev.mall.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 商品管理Service
 */
public interface PmsProductService {
    /**
     * 创建商品
     */
    @Transactional(isolation = Isolation.DEFAULT,propagation = Propagation.REQUIRED)
    int create(PmsProductParam productParam);

    /**
     * 根据商品编号获取更新信息
     */
    PmsProductResult getUpdateInfo(Long id);

    /**
     * 更新商品
     */
    @Transactional
    int update(Long id, PmsProductParam productParam);

    /**
     * 分页查询商品
     */
    List<PmsProduct> list(PmsProductQueryParam productQueryParam, Integer pageSize, Integer pageNum);

    /**
     * 批量修改审核状态
     * @param ids 产品id
     * @param verifyStatus 审核状态
     * @param detail 审核详情
     */
    @Transactional
    int updateVerifyStatus(List<Long> ids, Integer verifyStatus, String detail);

    /**
     * 批量修改商品上架状态
     */
    int updatePublishStatus(List<Long> ids, Integer publishStatus);

    /**
     * 批量修改商品推荐状态
     */
    int updateRecommendStatus(List<Long> ids, Integer recommendStatus);

    /**
     * 批量修改新品状态
     */
    int updateNewStatus(List<Long> ids, Integer newStatus);

    /**
     * 批量删除商品
     */
    int updateDeleteStatus(List<Long> ids, Integer deleteStatus);

    /**
     * 根据商品名称或者货号模糊查询
     */
    List<PmsProduct> list(String keyword);

    /**
     * 批173 · 某商品的**核验记录**（后台商品详情页「核验详情」的数据源）。
     *
     * <p>口径：按 {@code create_time} 倒序（最近一次核验在最前）；商品不存在或已删除 ⇒ **返回空表**，
     * ⛔ 不许 NPE、也不许把整库记录吐出来（批115 那族 {@code listByProduct} 的教训：先判存在再查子表）。
     * 零新 SQL —— 走 MBG 的 {@code selectByExample}，⛔ 不为此再加一份手写 DAO XML。
     */
    java.util.List<com.dev.mall.model.PmsProductVertifyRecord> listVertifyRecords(Long productId);
}
