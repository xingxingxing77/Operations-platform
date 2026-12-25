package com.dev.mall.admin.product.service.impl;

import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.product.dao.PmsSkuStockDao;
import com.dev.mall.admin.inventory.dto.StockAnomalyRow;
import com.dev.mall.mapper.PmsProductMapper;
import com.dev.mall.mapper.PmsSkuStockMapper;
import com.dev.mall.model.PmsProduct;
import com.dev.mall.model.PmsSkuStock;
import com.dev.mall.model.PmsSkuStockExample;
import com.dev.mall.admin.product.service.PmsSkuStockService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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
    @Transactional(rollbackFor = Exception.class)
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
        int written = skuStockDao.updateList(skuStockList);
        // 上面"库存不得小于已锁定数量"的守卫是先 SELECT 再判，两句之间并发下单可能把货锁上：
        // 判的时候还合法、写的时候就已经坏了。所以真正的下限写在 SQL 的 ON DUPLICATE 里
        // （PmsSkuStockDao#updateList：stock = IF(VALUES(stock) >= IFNULL(lock_stock,0), ...)，
        // 失败方向是保持原值，账面结构性不可能再出现负可售——与同文件 deleteByIdIfIdle 一条路子）。
        // 这里回读只干一件事：把"你改的那一行被并发锁货挡住了、没生效"说成一句人话，并让整笔事务回滚——
        // 价格进库而库存没进去，比整笔失败更难查。
        for (PmsSkuStock submitted : skuStockList) {
            PmsSkuStock stored = skuStockMapper.selectByPrimaryKey(submitted.getId());
            if (stored == null || !submitted.getStock().equals(stored.getStock())) {
                Asserts.fail("SKU " + submitted.getSkuCode()
                        + " 的库存刚被在途订单锁定，本次改量已作废，请刷新后重试");
            }
        }
        return written;
    }

    /**
     * 只读对账：列出可售数量与锁定数量不一致的行。刻意不提供"顺手把 lock_stock 改对"的写方法——
     * 锁定库存只由下单/支付/取消链路持有（那三处已有各自的守卫），后台拿到改写能力会绕过这些守卫。
     * limit 有上界：这个接口是给巡检用的，不是给全表导出的。
     */
    @Override
    public List<StockAnomalyRow> anomalies(int limit) {
        int capped = limit <= 0 ? MAX_ANOMALY_ROWS : Math.min(limit, MAX_ANOMALY_ROWS);
        return skuStockDao.selectStockAnomalies(capped);
    }

    /**
     * 显式删除单条 SKU。守卫分两处，各管各的失效：
     * <ul>
     *   <li>商品存在性在删之前查（{@code deleteStatus} 的判断与 {@link #update} 保持一致，不另造一套）；</li>
     *   <li>"属于该商品"与"锁定库存为 0 才许删"写在 DELETE 的 WHERE 里（见 Dao 注释），
     *       判定与删除是同一条语句——先 SELECT 再 DELETE 的话，两句之间并发下单可能把货锁上，
     *       删掉的就是在途订单占用的货。</li>
     * </ul>
     * 删到 0 行才回读一次归类原因：调用方拿到的是"为什么没删"，而不是一句"删除失败"。
     */
    @Override
    public int deleteSku(Long pid, Long skuId) {
        PmsProduct product = productMapper.selectByPrimaryKey(pid);
        if (product == null || Integer.valueOf(1).equals(product.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        if (skuId == null) {
            Asserts.fail("SKU id 不能为空");
        }
        int deleted = skuStockDao.deleteByIdIfIdle(skuId, pid);
        if (deleted > 0) {
            return deleted;
        }
        PmsSkuStock exist = skuStockMapper.selectByPrimaryKey(skuId);
        String reason;
        if (exist == null) {
            reason = "SKU 不存在或已被并发删除：" + skuId;
        } else if (!pid.equals(exist.getProductId())) {
            reason = "PMS_SKU_NOT_IN_PRODUCT: SKU " + skuId + " 不属于商品 " + pid;
        } else {
            Integer lockStock = exist.getLockStock();
            reason = lockStock != null && lockStock > 0
                    ? "PMS_SKU_DELETE_LOCKED: 该 SKU 仍有锁定库存 " + lockStock + "（在途订单占用），不能删除：" + exist.getSkuCode()
                    : "PMS_SKU_DELETE_LEDGER_ANOMALY: 该 SKU 账面异常（lock_stock=" + lockStock + "），这类行由只读对账点名，本入口不删：" + exist.getSkuCode();
        }
        Asserts.fail(reason);
        return deleted;
    }
}
