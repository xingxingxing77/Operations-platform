package com.dev.mall.admin.ops.repair;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 修复计划 dry-run 的数据库访问层（F-P3-5 从 {@code OpsRepairDryRunController} 原样搬出）。
 *
 * <p><b>只读</b>：本类只有 SELECT，没有 INSERT/UPDATE/DELETE，也不落审计行。所有 SQL 文本
 * 逐字照搬；读取失败抛出的 {@code DataAccessException} 不在本类吞掉，由接口类还原原来的
 * 「DRY_RUN_READ_FAILED：…」响应。
 */
@Repository
public class OpsRepairDryRunRepository {

    private final JdbcTemplate jdbcTemplate;

    public OpsRepairDryRunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 计划行读取：取动作和参数里的 order_id / apply_id / sku_id / expect_status。 */
    Map<String, Object> readPlanRow(long planId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT p.id, p.action, p.status, p.params,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.order_id')) AS order_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.apply_id')) AS apply_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.sku_id')) AS sku_id_raw,"
                        + " JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.expect_status')) AS expect_status_raw"
                        + " FROM ops_repair_plan p WHERE p.id = ?", planId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Map<String, Object>> closePaidOrderBefore(long orderId, int expectStatus) {
        return jdbcTemplate.queryForList(
                "SELECT id, order_sn, status, pay_amount, delete_status FROM oms_order"
                        + " WHERE id = ? AND status = ? AND delete_status = 0", orderId, expectStatus);
    }

    List<Map<String, Object>> receiveStatusBefore(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT id, order_sn, status, confirm_status, delete_status FROM oms_order"
                        + " WHERE id = ? AND status = 2 AND delete_status = 0", orderId);
    }

    List<Map<String, Object>> orderPaymentBefore(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT id, order_sn, status, pay_amount, payment_time, delete_status FROM oms_order"
                        + " WHERE id = ? AND status = 0 AND delete_status = 0", orderId);
    }

    List<Map<String, Object>> approvedRefundBefore(long applyId) {
        return jdbcTemplate.queryForList(
                "SELECT id, order_id, status, refund_status, refund_trade_no, company_no"
                        + " FROM oms_order_return_apply"
                        + " WHERE id = ? AND status = 2 AND refund_trade_no IS NULL", applyId);
    }

    List<Map<String, Object>> returnApplyBefore(long applyId) {
        return jdbcTemplate.queryForList(
                "SELECT id, order_id, status, handle_man, return_amount FROM oms_order_return_apply"
                        + " WHERE id = ? AND status = 0", applyId);
    }

    List<Map<String, Object>> stockLockBefore(long skuId) {
        return jdbcTemplate.queryForList(
                "SELECT id, stock, IFNULL(lock_stock, 0) AS lock_stock FROM pms_sku_stock"
                        + " WHERE id = ? AND id NOT IN (98,102)", skuId);
    }

    Integer sumInTransitQuantity(long skuId) {
        return jdbcTemplate.queryForObject(
                "SELECT IFNULL(SUM(i.product_quantity), 0) FROM oms_order_item i"
                        + " JOIN oms_order o ON o.id = i.order_id"
                        + " WHERE o.status = 0 AND IFNULL(o.delete_status, 0) = 0"
                        + " AND i.product_sku_id = ?", Integer.class, skuId);
    }

    List<Map<String, Object>> orderStockDeltaBefore(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT o.id AS order_id, o.status AS order_status,"
                        + " IFNULL(o.delete_status, 0) AS order_delete_status,"
                        + " i.product_sku_id AS sku_id, i.product_quantity AS quantity, s.lock_stock"
                        + " FROM oms_order o"
                        + " LEFT JOIN oms_order_item i ON i.order_id = o.id"
                        + " LEFT JOIN pms_sku_stock s ON s.id = i.product_sku_id"
                        + " WHERE o.id = ? ORDER BY i.product_sku_id", orderId);
    }
}
