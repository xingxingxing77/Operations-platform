package com.dev.mall.search.service;

import com.dev.mall.search.domain.EsHotwordVO;

import java.util.List;

/**
 * 搜索热词管理Service
 */
public interface SearchHotwordService {

    /**
     * 记一次搜索。同一客户端 IP 对同一词在去重窗口内只加一次分；Redis 故障时放行，不影响搜索主流程
     *
     * @param keyword  搜索关键词
     * @param clientIp 网关侧解析出的客户端 IP，用于去重键
     */
    void record(String keyword, String clientIp);

    /**
     * 按热度降序取热搜词
     *
     * @param size 期望条数，超出配置的上限会被夹取
     */
    List<EsHotwordVO> list(int size);
}
