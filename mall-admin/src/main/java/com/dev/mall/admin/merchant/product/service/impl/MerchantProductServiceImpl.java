package com.dev.mall.admin.merchant.product.service.impl;

import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.admin.product.dao.PmsProductDao;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.admin.merchant.product.service.MerchantProductService;
import com.dev.mall.admin.product.service.PmsProductService;
import com.dev.mall.admin.product.service.PmsSkuStockService;
import com.github.pagehelper.PageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * 商家面商品与库存服务实现：归属校验统一走 {@code PmsProductDao} 的 merchant_id 条件。
 *
 * <p>关键约束：每条单条/批量操作都先用 {@link #requireOwned} 核对全部 id；
 * 任一 id 不存在或不属于当前商家 ⇒ 整批 404，不出现“改一半”。商品更新路径禁止修改归属商家；
 * 平台侧修改归属由 {@code PmsProductServiceImpl.update} 里的购物车/在途单守护把关。
 */
@Service
public class MerchantProductServiceImpl implements MerchantProductService {

    private final PmsProductDao productDao;
    private final PmsProductService productService;
    private final PmsSkuStockService skuStockService;

    public MerchantProductServiceImpl(PmsProductDao productDao,
                                      PmsProductService productService,
                                      PmsSkuStockService skuStockService) {
        this.productDao = productDao;
        this.productService = productService;
        this.skuStockService = skuStockService;
    }

    @Override
    public List<PmsProduct> listProducts(Long merchantId, PmsProductQueryParam queryParam,
                                         Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return productDao.listMerchantProducts(merchantId,
                queryParam == null ? null : queryParam.getPublishStatus(),
                queryParam == null ? null : queryParam.getVerifyStatus(),
                queryParam == null ? null : queryParam.getKeyword(),
                queryParam == null ? null : queryParam.getProductSn(),
                queryParam == null ? null : queryParam.getBrandId(),
                queryParam == null ? null : queryParam.getProductCategoryId());
    }

    @Override
    public PmsProductResult getUpdateInfo(Long merchantId, Long id) {
        requireOwned(merchantId, id);
        PmsProductResult result = productService.getUpdateInfo(id);
        if (result == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return result;
    }

    @Override
    public int create(Long merchantId, PmsProductParam productParam) {
        // 只认令牌上下文：请求体里的 merchantId 任何值都被覆盖。
        productParam.setMerchantId(merchantId);
        return productService.create(productParam);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int update(Long merchantId, Long id, PmsProductParam productParam) {
        lockOwned(merchantId, id);
        if (productParam.getMerchantId() != null && !productParam.getMerchantId().equals(merchantId)) {
            throw new ApiException(MerchantErrorCode.MERCHANT_FORBIDDEN);
        }
        // 归属字段不由商家面更新：置空后 selective 更新不碰 merchant_id（提交同值也无需重写）。
        productParam.setMerchantId(null);
        return productService.update(id, productParam);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int updatePublishStatus(Long merchantId, List<Long> ids, Integer publishStatus) {
        lockOwned(merchantId, ids);
        return productService.updatePublishStatus(ids, publishStatus);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int updateDeleteStatus(Long merchantId, List<Long> ids, Integer deleteStatus) {
        lockOwned(merchantId, ids);
        return productService.updateDeleteStatus(ids, deleteStatus);
    }

    @Override
    public List<PmsProduct> listSimple(Long merchantId, String keyword) {
        return productDao.listMerchantSimple(merchantId, keyword);
    }

    @Override
    public List<PmsSkuStock> listSku(Long merchantId, Long pid, String keyword) {
        requireOwned(merchantId, pid);
        return skuStockService.getList(pid, keyword);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int updateSku(Long merchantId, Long pid, List<PmsSkuStock> skuStockList) {
        lockOwned(merchantId, pid);
        return skuStockService.update(pid, skuStockList);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int deleteSku(Long merchantId, Long pid, Long skuId) {
        lockOwned(merchantId, pid);
        return skuStockService.deleteSku(pid, skuId);
    }

    /** 单条读归属校验：复用批量 SQL，保持只有一处 merchant_id 条件。 */
    private void requireOwned(Long merchantId, Long id) {
        if (id == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        requireOwned(merchantId, List.of(id));
    }

    /** 读路径批量归属校验：请求里的每个 id 都必须在 listOwnedProductIds 里出现；缺一个即整批 404。 */
    private void requireOwned(Long merchantId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        List<Long> distinct = List.copyOf(new LinkedHashSet<>(ids));
        List<Long> owned = productDao.listOwnedProductIds(distinct, merchantId);
        if (owned == null || owned.size() != distinct.size()) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
    }

    /** 单条写归属锁：复用批量 FOR UPDATE。 */
    private void lockOwned(Long merchantId, Long id) {
        if (id == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        lockOwned(merchantId, List.of(id));
    }

    /**
     * 写路径批量归属锁：必须在 @Transactional 内调用。按 id + merchant_id 锁住商品行后再进入写操作；
     * 平台换商家的更新会等这把行锁，消除“先查后写”窗口。
     */
    private void lockOwned(Long merchantId, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        List<Long> distinct = List.copyOf(new LinkedHashSet<>(ids));
        List<Long> owned = productDao.lockOwnedProductIds(distinct, merchantId);
        if (owned == null || owned.size() != distinct.size()) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
    }
}
