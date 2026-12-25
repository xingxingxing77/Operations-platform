package com.dev.mall.admin.product.dao;

import com.dev.mall.admin.product.dto.EsSyncFailRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * ES 单条同步失败记录的持久层。表 {@code pms_es_sync_fail_log} 由 {@code document/sql/upgrade-es-sync-fail.sql} 建。
 *
 * <p>一个商品最多一条 PENDING 记录：同一商品反复失败时走 {@link #bumpPending} 累加次数，
 * 不再插入新行，让运维页面始终指向同一个问题，也不会因反复重放把表撑大。
 * 实现方式是「先 UPDATE，影响 0 行才 INSERT」，因此表上没有唯一键。
 */
public interface EsSyncFailLogDao {

    /** 已有 PENDING 行时累加尝试次数并覆盖失败信息；返回影响行数，0 表示该商品还没有这一行。 */
    int bumpPending(@Param("productId") Long productId,
                    @Param("failReason") String failReason,
                    @Param("attemptedAction") String attemptedAction,
                    @Param("lastError") String lastError,
                    @Param("attempts") int attempts);

    /** 第一次失败时新开一条 PENDING 记录。 */
    int insertFailure(@Param("productId") Long productId,
                      @Param("failReason") String failReason,
                      @Param("attemptedAction") String attemptedAction,
                      @Param("lastError") String lastError,
                      @Param("attempts") int attempts);

    /** 商品同步成功后，把它名下所有 PENDING 记录标记为 RESOLVED；行保留用于审计。 */
    int resolveByProduct(@Param("productId") Long productId);

    /** 仍有待重试失败记录的商品 id（按最近一次失败时间倒序去重），供重放端点使用。 */
    List<Long> selectPendingProductIds(@Param("limit") int limit);

    /** 查询最近的失败记录；status 传 null 表示不限状态，取最近 limit 条。 */
    List<EsSyncFailRow> selectRecent(@Param("status") String status, @Param("limit") int limit);

    int countByStatus(@Param("status") String status);
}
