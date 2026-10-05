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

    /**
     * 批175 · 商品转移：把 {@code sourceCategoryId} 分类下的商品**整体**移到 {@code targetCategoryId}
     * （后台分类页「转移商品」按钮的数据落点）。
     *
     * <p>守卫三条（违反即抛 {@link IllegalArgumentException}，原话递到调用方）：
     * ① 两枚 id 都必填；② 源分类 ≠ 目标分类；③ <b>目标分类必须真实存在</b> ——
     * 不许在守卫失守时走到写路径把 {@code product_category_id} 静默清空或写成悬空值
     * （update 族「先删后插静默清兄弟行」的教训）。
     *
     * <p>形状三条：① 单条**定点 UPDATE**，只动 {@code product_category_id} 与冗余列
     * {@code product_category_name}（后者由 {@code PmsProductCategoryServiceImpl.update} 维护一致性，
     * 转移不同步它就会滞留旧分类名），⛔ 不走整行 update / 先删后插；② 两列一并改
     * （ES 文档两格都带，见 mall-search 的 {@code EsProduct.productCategoryId/productCategoryName}
     * ⇒ 移动的商品要 {@code refreshAfterCommit}）；③ <b>幂等</b>：回放同一对参数时源分类下已无商品
     * ⇒ 返回 0 行且算成功（HTTP 层 0 行也回 {@code success}，⛔ 不照抄 {@code updateDeleteStatus}
     * 那族「count&gt;0 否则 failed」——那会把合法回放变成错误）。
     *
     * @return 实际移动的商品行数（0 = 源分类下已没有商品，含回放场景）
     */
    @Transactional(rollbackFor = Exception.class)
    int transferProductCategory(Long sourceCategoryId, Long targetCategoryId);

    /**
     * 批180 · 商品转移的**按 ids** 形态（商品列表「批量操作→转移到分类」的落点，与批175 的
     * 「整类→整类」{@code /update/productCategory} 并存，服务同一功能的两种勾选面）。
     *
     * <p>守卫与批175 同族：ids 非空、目标分类必须真实存在，违反即抛 {@link IllegalArgumentException}
     * 原话递调用方、写路径一次都不许碰。两列同改（id + 冗余名）+ ES 刷同批175。
     * **幂等**：已在目标分类的商品不进 UPDATE 条件（{@code category <> target OR category IS NULL}——
     * 后者接住分类为 NULL 的商品，⛔ SQL 的 {@code <>} 会漏 NULL 行），回放 0 行也算成功。
     *
     * @return 实际移动的商品行数（0 = 勾选的商品已在目标分类，含回放）
     */
    @Transactional(rollbackFor = Exception.class)
    int transferProductCategoryByIds(java.util.List<Long> ids, Long targetCategoryId);

    /**
     * 批178 · 某商品的**价检操作日志**（表 {@code pms_product_operate_log}，宏原设计四维：
     * 市场价 price_old/new ← {@code originalPrice}、销售价 sale_price_old/new ← {@code price}、
     * 赠积分、积分使用限额）。写侧在 {@code update()} 内：四维任一真变化 ⇒ 记一行 old→new。
     * 读侧口径与核验记录同族：先判商品在（不存在 ⇒ 空表且一次都不查子表），按 {@code create_time} 倒序。
     */
    java.util.List<com.dev.mall.model.PmsProductOperateLog> listOperateLogs(Long productId);
}
