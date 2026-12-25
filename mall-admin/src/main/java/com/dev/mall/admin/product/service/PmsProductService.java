package com.dev.mall.admin.product.service;

import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 商品管理服务：商品的创建、更新、查询、批量状态修改与分类转移。
 *
 * <p>写路径带事务；涉及分类冗余列与搜索索引一致性的方法，在各自的注释里写明约束。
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
     * 查询某商品的核验记录，供后台商品详情页「核验详情」展示。
     *
     * <p>按 {@code create_time} 倒序返回，最近一次核验在最前。商品不存在或已删除时返回空列表：
     * 不抛 NPE，也不退化成全表查询；必须先确认商品存在再查子表。
     * 实现复用 MBG 生成的 {@code selectByExample}，不为它新增手写 DAO XML。
     */
    java.util.List<com.dev.mall.model.PmsProductVertifyRecord> listVertifyRecords(Long productId);

    /**
     * 把 {@code sourceCategoryId} 分类下的商品整体转移到 {@code targetCategoryId}，
     * 供后台分类页「转移商品」使用。
     *
     * <p>入参守卫（违反即抛 {@link IllegalArgumentException}，把原话透传给调用方）：
     * 两个 id 都必填；源分类与目标分类不能相同；目标分类必须真实存在。
     * 守卫不通过时一次都不进入写路径，避免把 {@code product_category_id}
     * 静默清空或写成悬空值（既有 update 路径曾因先删后插静默清空兄弟行）。
     *
     * <p>写法约束：单条定点 UPDATE，只改 {@code product_category_id} 与冗余列
     * {@code product_category_name}（后者由 {@code PmsProductCategoryServiceImpl.update} 维护一致性，
     * 转移时不同步它就会滞留旧分类名）；两列必须一并改，因为 ES 文档同时携带两列
     * （见 mall-search 的 {@code EsProduct.productCategoryId/productCategoryName}），
     * 被转移的商品需要随后刷新搜索索引。
     *
     * <p>幂等：回放同一对参数时源分类下已无商品，返回 0 行并视为成功
     * （HTTP 层对 0 行也返回 success；不能照搬「count&gt;0 否则 failed」的写法，
     * 那会把合法回放当成错误）。
     *
     * @return 实际移动的商品行数（0 = 源分类下已没有商品，含回放场景）
     */
    @Transactional(rollbackFor = Exception.class)
    int transferProductCategory(Long sourceCategoryId, Long targetCategoryId);

    /**
     * 商品分类转移的按 ids 形态：把勾选的商品批量转移到目标分类，供商品列表
     * 「批量操作→转移到分类」使用；与 {@link #transferProductCategory}（整类转移）并存，
     * 服务同一功能的两种勾选面。
     *
     * <p>守卫与整类转移相同：ids 非空、目标分类必须真实存在，违反即抛
     * {@link IllegalArgumentException} 且一次都不进入写路径。两列同改、ES 索引刷新同整类转移。
     *
     * <p>幂等：已在目标分类的商品不进 UPDATE 条件（条件为
     * {@code category <> target OR category IS NULL}——后者是为了接住分类为 NULL 的商品，
     * SQL 的 {@code <>} 不会匹配 NULL 行），回放时返回 0 行也算成功。
     *
     * @return 实际移动的商品行数（0 = 勾选的商品已在目标分类，含回放）
     */
    @Transactional(rollbackFor = Exception.class)
    int transferProductCategoryByIds(java.util.List<Long> ids, Long targetCategoryId);

    /**
     * 查询某商品的价检操作日志（表 {@code pms_product_operate_log}），覆盖四个维度：
     * 市场价 {@code price_old/new}（对应 {@code originalPrice}）、销售价 {@code sale_price_old/new}
     * （对应 {@code price}）、赠积分、积分使用限额。
     *
     * <p>写侧在 {@code update()} 内：四个维度任一发生真实变化就记一行 old→new。
     * 读侧行为与核验记录一致：先确认商品存在（不存在返回空表且不查子表），
     * 按 {@code create_time} 倒序。
     */
    java.util.List<com.dev.mall.model.PmsProductOperateLog> listOperateLogs(Long productId);
}
