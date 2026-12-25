package com.dev.mall.portal.marketing.dto;

import lombok.Data;

/**
 * 抢购资格发放结果（前端计划 §3.1）。
 * 服务端只按 (场次, 商品, 会员) 记一个一次性键，不外发也不校验任何「通行证值」——
 * 见 docs/api/seckill.md §5：抢到为止的语义由 EXISTS + GETDEL 保证，值对客户端没有意义
 */
@Data
public class SeckillPassResult {
    private Integer expireSeconds;
    private String message;
}
