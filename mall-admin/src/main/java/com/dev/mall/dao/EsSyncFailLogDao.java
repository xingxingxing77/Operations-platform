package com.dev.mall.dao;

import com.dev.mall.dto.EsSyncFailRow;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * ES 单条同步的失败账（批24）。表 {@code pms_es_sync_fail_log} 由 {@code document/sql/upgrade-es-sync-fail.sql} 建。
 *
 * <p>口径：<b>一个商品最多一条 PENDING</b> —— 同一商品反复失败走 {@link #bumpPending} 累加次数，
 * 不再插入新行 ⇒ 运维面长期指向同一个问题，也不会因为反复重放把表撑大。
 * 靠「先 UPDATE，影响 0 行才 INSERT」实现，没有唯一键（原因见那份 SQL 的口径③）。
 */
public interface EsSyncFailLogDao {

    /** 已有 PENDING 行则累加尝试次数并覆盖失败读数；返回影响行数，0 = 还没有这一行。 */
    int bumpPending(@Param("productId") Long productId,
                    @Param("failReason") String failReason,
                    @Param("attemptedAction") String attemptedAction,
                    @Param("lastError") String lastError,
                    @Param("attempts") int attempts);

    /** 第一次失败：新开一条 PENDING。 */
    int insertFailure(@Param("productId") Long productId,
                      @Param("failReason") String failReason,
                      @Param("attemptedAction") String attemptedAction,
                      @Param("lastError") String lastError,
                      @Param("attempts") int attempts);

    /** 某商品刷成功了 ⇒ 它名下所有 PENDING 一并销账（标 RESOLVED，行保留做审计）。 */
    int resolveByProduct(@Param("productId") Long productId);

    /** 还欠着刷新的商品 id（按最近一次失败倒序去重），给重放端点用。 */
    List<Long> selectPendingProductIds(@Param("limit") int limit);

    /** 失败账本身；status 传 null = 不限状态取最近 limit 条。 */
    List<EsSyncFailRow> selectRecent(@Param("status") String status, @Param("limit") int limit);

    int countByStatus(@Param("status") String status);
}
