package com.dev.mall.admin.marketing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/**
 * 秒杀商品余量视图（B4：预热前后要看 Redis 余量，不能盲改）
 */
@Getter
@Setter
@Schema(title = "SeckillStockView", description = "秒杀商品库存余量")
public class SeckillStockView {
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
    @Schema(title = "Redis 当前余量，null 表示未预热")
    private Integer redisRemaining;
    @Schema(title = "本场是否正在进行（决定能否无条件预热）")
    private Boolean sessionLive;
    @Schema(title = "Redis 键 TTL 秒数（场次结束 + 30 分钟）")
    private Long ttlSeconds;
}
