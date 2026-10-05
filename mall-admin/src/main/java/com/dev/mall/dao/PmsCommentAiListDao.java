package com.dev.mall.dao;

import com.dev.mall.dto.PmsCommentWithAi;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 后台**评价列表**的读 DAO：在原有列之外多带 A5 的六列（T-54）。
 *
 * <p>为什么不用 MBG 的 {@code selectByExampleWithBLOBs}：MBG 的 {@code PmsComment} **没有那六列**
 * （表是 T-54 加的，模型没重新生成），拿它取数就只能取到"分析结果之外的字段"。
 * 本 DAO 与 portal 侧 {@code PortalCommentAiDao} 同因同形：手写 SQL、列名逐个起别名
 * （🔴 mall-admin **没开** {@code map-underscore-to-camel-case}，不别名就全是 null）。
 *
 * <p>过滤条件与 MBG 那条**逐字一致**（产品 id / 显示状态 / 按创建时间倒序）——
 * 本批只**多带列**，不加也不减过滤条件（照批35 那条 `publish_status/delete_status` 的做法）。
 */
public interface PmsCommentAiListDao {

    List<PmsCommentWithAi> selectListWithAi(@Param("productId") Long productId,
                                            @Param("showStatus") Integer showStatus,
                                            @Param("brandId") Long brandId);
}
