package com.dev.mall.admin.marketing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 秒杀库存只读对账结果的一行：Redis 余量与数据库目标余量不一致的活动场次。
 *
 * <p>判定规则与库存核对（{@code reconcile}）的读取侧保持一致：
 * {@code dbRemaining = totalStock - occupied}（occupied 不含已取消订单）；
 * 记为不一致的条件是场次进行中（{@code sessionLive}）且 {@code redisRemaining} 缺失
 * （键丢失或未预热，此时抢购的 CAS 扣减会失败），或 {@code redisRemaining} 不等于 {@code dbRemaining}。
 *
 * <p>本对象只用于把不一致暴露给人看，不承担修复：重新推送库存由 {@code reconcile} 完成
 * （CAS 更新加审计记录），对账接口本身不改任何数据。
 */
@Getter
@Setter
@Schema(title = "SeckillStockMismatchRow", description = "秒杀库存只读对账不一致行")
public class SeckillStockMismatchRow {
    @Schema(title = "秒杀商品关联ID")
    private Long seckillGoodsId;
    @Schema(title = "场次ID")
    private Long sessionId;
    @Schema(title = "商品ID")
    private Long productId;
    @Schema(title = "场次总可售量")
    private Integer totalStock;
    @Schema(title = "已占用件数（不含已取消单）")
    private Integer occupied;
    @Schema(title = "DB 目标余量 = totalStock - occupied")
    private Integer dbRemaining;
    @Schema(title = "Redis 当前余量，null 表示键丢失/未预热")
    private Integer redisRemaining;
    @Schema(title = "不一致原因：KEY_MISSING / REDIS_DRIFT")
    private String reason;
}
