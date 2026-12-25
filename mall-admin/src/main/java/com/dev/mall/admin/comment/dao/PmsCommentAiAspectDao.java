package com.dev.mall.admin.comment.dao;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 商品维度评价分析聚合的只读接口，读取 {@code pms_comment_ai_aspect} 表，
 * 供后台面板展示商品评价的优点/缺点（pros/cons）汇总。
 *
 * <p>为什么手写而不用 MBG：这张表是后来新增的，mall-mbg 生成模型时它还不存在，
 * 因此没有对应实体、Example 与 Mapper。
 *
 * <p>写入只有一条路径：mall-portal 的 {@code CommentAiService.recomputeAspects} 按商品重算后 upsert；本接口只读。
 */
public interface PmsCommentAiAspectDao {

    /**
     * 查询某商品下的全部 aspect 计数。SQL 中必须为列显式起别名：结果以 {@code resultType=java.util.Map}
     * 返回，Map 的键直接取列标签；若依赖「下划线转驼峰」的全局映射，两个服务的 MyBatis 配置行为不一致，
     * 会导致返回的键名不统一。
     */
    List<Map<String, Object>> selectByProduct(@Param("productId") Long productId);
}
