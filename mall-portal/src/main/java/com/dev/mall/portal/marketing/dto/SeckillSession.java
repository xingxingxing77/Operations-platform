package com.dev.mall.portal.marketing.dto;

import lombok.Data;

import java.util.List;

/**
 * 场次快照，供前端按服务端时间对齐倒计时
 */
@Data
public class SeckillSession {
    private Long sessionId;
    private Long promotionId;
    private String name;
    private String startTime;
    private String endTime;
    /**
     * NOT_CONFIGURED 表示该场次没有配到秒杀商品
     */
    private String status;
    private Long serverTime;
    private List<SeckillGoods> goodsList;
}
