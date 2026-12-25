package com.dev.mall.admin.comment.dao;

import com.dev.mall.admin.comment.dto.PmsCommentWithAi;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 后台评价列表的读 DAO：在原有列之外，附带评价 AI 分析的结果列（ai_sentiment、ai_aspects 等）。
 *
 * <p>为什么不用 MBG 的 {@code selectByExampleWithBLOBs}：MBG 生成的 {@code PmsComment} 模型没有这些 AI 列
 * （列是后来加到表上的，模型未重新生成），用它取数拿不到分析结果。
 * 与 portal 侧 {@code PortalCommentAiDao} 同样是手写 SQL，且每列显式起别名——
 * mall-admin 未开启 {@code map-underscore-to-camel-case}，不起别名时驼峰属性查出来全是 null。
 *
 * <p>过滤与排序和原 MBG 查询保持一致（product_id / show_status 按需过滤，create_time 倒序；
 * brandId 非空时经 {@code pms_product} 用 EXISTS 按品牌筛），这里只多带列，不额外增删过滤。
 */
public interface PmsCommentAiListDao {

    List<PmsCommentWithAi> selectListWithAi(@Param("productId") Long productId,
                                            @Param("showStatus") Integer showStatus,
                                            @Param("brandId") Long brandId);
}
