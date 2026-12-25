package com.dev.mall.admin.product.dto;

/**
 * 品牌行的两个计数，用于后台品牌列表的「查看商品 / 查看评价」入口展示数字。
 *
 * <p>两个字段的统计规则如下，修改时需同步对外 API 文档：
 * <ul>
 *   <li>{@code productCount} = 该品牌下<strong>未删除</strong>（{@code delete_status = 0}）的商品数，
 *       与后台商品列表（{@code /product/list}）使用同一过滤条件，不是“品牌下所有行”；</li>
 *   <li>{@code commentCount} = 该品牌商品下的评价数，且只统计 {@code show_status = 1}（展示中）的评价，
 *       与后台评价列表 {@code /comment/list} 的默认可见范围一致；未展示（0）的不计入，
 *       避免出现列表里看到 8 条、入口数字却写 12 条的不一致。</li>
 * </ul>
 *
 * <p>两个计数由 {@code PmsBrandCountDao.countByBrandIds} 按品牌 id 一次批量查出，
 * 不对每行单独发 count 查询——分页 5~20 行时那会是 N 条额外 SQL（N+1 问题）。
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
