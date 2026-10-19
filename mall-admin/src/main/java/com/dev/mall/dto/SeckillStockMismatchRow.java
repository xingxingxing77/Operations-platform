package com.dev.mall.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 秒杀库存**只读对账**的一行（MO-M2d · C-2 检测面）：Redis 余量与 DB 目标余量不一致的活动场次日。
 *
 * <p>判定口径与 {@code reconcile} 的读侧逐字一致：{@code dbRemaining = totalStock - occupied}
 * （occupied 排除已取消单）；不一致 = 活动场次进行中（{@code sessionLive}）且
 * {@code redisRemaining} 缺失（键丢失/未预热 ⇒ 抢购 CAS 会失败）或不等于 {@code dbRemaining}。
 * ⛔ 本行是读数不是裁决——重推归 {@code reconcile}（CAS + 审计行），对账口只让人看见。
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
