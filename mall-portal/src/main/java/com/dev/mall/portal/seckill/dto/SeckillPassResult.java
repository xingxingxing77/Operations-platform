package com.dev.mall.portal.seckill.dto;

import lombok.Data;

/**
 * 通行证发放结果（前端计划 §3.1）。通行证是一次性消耗品，前端只放页面内存状态
 */
@Data
public class SeckillPassResult {
    private String pass;
    private Integer expireSeconds;
    private String message;
}
