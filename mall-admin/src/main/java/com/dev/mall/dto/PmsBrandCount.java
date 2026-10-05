package com.dev.mall.dto;

/**
 * 批172 · 品牌行的两个计数（后台品牌列表的「查看商品 / 查看评价」要点出数字）。
 *
 * <p>🔴 口径写在这里，改这里要同步 `docs/api/README.md`：
 * <ul>
 *   <li>{@code productCount} = 该品牌下 **未删除**（{@code delete_status = 0}）的商品数 ——
 *       与后台商品列表（{@code /product/list}）同一道闸，⛔ 不是"品牌下所有行"；</li>
 *   <li>{@code commentCount} = 该品牌商品下的评价数，且只算 {@code show_status = 1}（展示中）——
 *       与后台评价列表 {@code /comment/list} 的默认可见性同口径；未展示（0）不计，
 *       否则运营点进去看到 8 条、数字写着 12 条（那就是"数字与页面不一致"那族老问题）。</li>
 * </ul>
 *
 * <p>⚠️ 两个计数是**一次查询按 ids 批量拿**的（{@code PmsBrandCountDao.countByBrandIds}），
 * 不是每行发一条 count —— 分页 5~20 行时 N+1 就是 N 条额外 SQL。
 */
public class PmsBrandCount {

    private Long brandId;
    private long productCount;
    private long commentCount;

    public Long getBrandId() {
        return brandId;
    }

    public void setBrandId(Long brandId) {
        this.brandId = brandId;
    }

    public long getProductCount() {
        return productCount;
    }

    public void setProductCount(long productCount) {
        this.productCount = productCount;
    }

    public long getCommentCount() {
        return commentCount;
    }

    public void setCommentCount(long commentCount) {
        this.commentCount = commentCount;
    }
}
