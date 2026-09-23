package com.dev.mall.service.impl;

import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.PmsSkuStockDao;
import com.dev.mall.dto.StockAnomalyRow;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.PmsSkuStockExample;
import com.dev.mall.service.PmsSkuStockService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.List;

/**
 * 商品sku库存管理Service实现类
 */
@Service
public class PmsSkuStockServiceImpl implements PmsSkuStockService {
    private static final int MAX_SKU_PER_UPDATE = 100;
    /** 只读对账接口的单次行数上界（巡检用，不是导出用） */
    private static final int MAX_ANOMALY_ROWS = 200;

    @Autowired
    private PmsSkuStockMapper skuStockMapper;
    @Autowired
    private PmsSkuStockDao skuStockDao;
    @Autowired
    private PmsProductMapper productMapper;

    @Override
    public List<PmsSkuStock> getList(Long pid, String keyword) {
        PmsSkuStockExample example = new PmsSkuStockExample();
        PmsSkuStockExample.Criteria criteria = example.createCriteria().andProductIdEqualTo(pid);
        if (!StringUtils.isEmpty(keyword)) {
            criteria.andSkuCodeLike("%" + keyword + "%");
        }
        return skuStockMapper.selectByExample(example);
    }

    @Override
    public int update(Long pid, List<PmsSkuStock> skuStockList) {
        // /sku/update/{pid} 的 pid 原本完全不参与校验，提交任何 id 都会被改写，
        // 且 REPLACE 语义下连别的产品、别的 SKU 都能覆盖掉，所以先做归属与取值校验再落库
        if (CollectionUtils.isEmpty(skuStockList)) {
            Asserts.fail("没有需要更新的 SKU");
        }
        if (skuStockList.size() > MAX_SKU_PER_UPDATE) {
            Asserts.fail("单次更新的 SKU 数量过多，上限 " + MAX_SKU_PER_UPDATE + " 条");
        }
        PmsProduct product = productMapper.selectByPrimaryKey(pid);
        if (product == null || Integer.valueOf(1).equals(product.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        for (PmsSkuStock skuStock : skuStockList) {
            if (skuStock == null || skuStock.getId() == null) {
                Asserts.fail("SKU id 不能为空");
            }
            PmsSkuStock exist = skuStockMapper.selectByPrimaryKey(skuStock.getId());
            if (exist == null) {
                Asserts.fail("SKU 不存在：" + skuStock.getId());
            }
            if (!pid.equals(exist.getProductId())) {
                Asserts.fail("SKU " + skuStock.getId() + " 不属于商品 " + pid);
            }
            if (skuStock.getSkuCode() == null || skuStock.getSkuCode().trim().isEmpty()) {
                Asserts.fail("SKU 编码不能为空");
            }
            if (skuStock.getPrice() == null || skuStock.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
                Asserts.fail("售价必须大于 0：" + skuStock.getSkuCode());
            }
            if (skuStock.getStock() == null || skuStock.getStock() < 0) {
                Asserts.fail("库存不能为负：" + skuStock.getSkuCode());
            }
            Integer lockStock = exist.getLockStock();
            if (lockStock != null && skuStock.getStock() < lockStock) {
                Asserts.fail("库存不能小于已锁定数量 " + lockStock + "：" + skuStock.getSkuCode());
            }
            // productId 由服务端决定，不接受调用方提交值
            skuStock.setProductId(pid);
        }
        return skuStockDao.updateList(skuStockList);
    }

    /**
     * 只读对账。🔴 这里没有、也不该有"顺手把 lock_stock 改对"的写方法 ——
     * 锁定库存只由下单/支付/取消链路持有（那三处已有守卫），后台拿到改写能力等于把 T-24/T-31 重新请回来。
     * limit 有上界：这个接口是给巡检用的，不是给全表导出的。
     */
    @Override
    public List<StockAnomalyRow> anomalies(int limit) {
        int capped = limit <= 0 ? MAX_ANOMALY_ROWS : Math.min(limit, MAX_ANOMALY_ROWS);
        return skuStockDao.selectStockAnomalies(capped);
    }
}
