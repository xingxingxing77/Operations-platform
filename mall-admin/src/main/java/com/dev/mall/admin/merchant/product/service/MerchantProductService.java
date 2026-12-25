package com.dev.mall.admin.merchant.product.service;

import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;

import java.util.List;

/**
 * 商家面商品与库存服务（B-MT2）：所有入口都把当前商家 id 作为第一参数，由实现按
 * {@code pms_product.merchant_id} 做归属校验；不采信请求体/查询参数里的 merchantId。
 */
public interface MerchantProductService {

    /** 分页查询当前商家未删除的商品（publish/verify/keyword/productSn/brand/category 过滤与平台列表同义）。 */
    List<PmsProduct> listProducts(Long merchantId, PmsProductQueryParam queryParam, Integer pageSize, Integer pageNum);

    /** 当前商家自己的商品编辑信息；商品不存在或不属于当前商家返回 404 语义。 */
    PmsProductResult getUpdateInfo(Long merchantId, Long id);

    /** 创建商品：merchantId 强制取令牌上下文，请求体里伪造的 merchantId 被忽略。 */
    int create(Long merchantId, PmsProductParam productParam);

    /** 更新商品：先校验归属；不得修改归属商家；只覆盖本次提交的字段。 */
    int update(Long merchantId, Long id, PmsProductParam productParam);

    /** 批量上下架：任一 id 不属于当前商家则整批拒绝（不部分生效）。 */
    int updatePublishStatus(Long merchantId, List<Long> ids, Integer publishStatus);

    /** 批量软删除/恢复：任一 id 不属于当前商家则整批拒绝。 */
    int updateDeleteStatus(Long merchantId, List<Long> ids, Integer deleteStatus);

    /** 名字/货号模糊查询当前商家未删除商品（最多 50 条）。 */
    List<PmsProduct> listSimple(Long merchantId, String keyword);

    /** 查某商品 SKU：先核商品归属。 */
    List<PmsSkuStock> listSku(Long merchantId, Long pid, String keyword);

    /** 改某商品 SKU：先核商品归属，再走既有 SKU 更新守卫。 */
    int updateSku(Long merchantId, Long pid, List<PmsSkuStock> skuStockList);

    /** 删单条 SKU：先核商品归属，再走既有 SKU 删除守卫。 */
    int deleteSku(Long merchantId, Long pid, Long skuId);
}
