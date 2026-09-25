package com.dev.mall.portal.domain;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 商品评价聚合（批30 N-2）。
 *
 * <p>🔴 <b>没有评价的商品回 null，不回 0</b>：{@code avgStar=0} 会被前端渲染成「0 分/差评」，
 * 那是把「没有数据」当成「一条差评」（契约判据⑦）。所以 {@code count == 0} 时服务端直接回 {@code data=null}。
 *
 * <p>⚠️ 口径写死在这里，别让读的人猜：
 * 只统计 {@code show_status = 1}；{@code avgStar = AVG(star)} 四舍五入到 0.1；
 * {@code goodRate = (star >= 4 的条数 / 总条数) × 100} 保留 1 位小数（百分数，不是 0~1 的小数）；
 * {@code picCount} 数的是 {@code pics} 非 NULL 且非空串的条数。
 */
@Data
@Schema(title = "CommentSummary", description = "商品评价聚合（只算 show_status=1）")
public class CommentSummary {

    @Schema(title = "展示中的评价条数（>0 才会返回本对象）")
    private Integer commentCount;

    @Schema(title = "平均星级，1 位小数")
    private BigDecimal avgStar;

    @Schema(title = "好评率百分数 0~100（star>=4 占比），1 位小数")
    private BigDecimal goodRate;

    @Schema(title = "带图评价条数")
    private Integer picCount;

    @Schema(title = "最新一条评价时间")
    private Date latestCreateTime;
}
