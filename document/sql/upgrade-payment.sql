-- 阶段三：退款落地所需列。
-- 实测 oms_order_return_apply 共 25 列，既没有 amount 也没有任何 refund_* 列，
-- 所以新列一律放在 return_amount 之后；全部可空，老代码不感知，紧急回滚只 revert 代码不改表。
-- 回滚：ALTER TABLE oms_order_return_apply DROP INDEX uk_refund_trade_no,
--       DROP COLUMN refund_status, DROP COLUMN refund_amount, DROP COLUMN refund_trade_no;
ALTER TABLE oms_order_return_apply
    ADD COLUMN refund_trade_no VARCHAR(64)  NULL COMMENT '本地退款单号(支付宝 out_request_no，幂等键)' AFTER return_amount,
    ADD COLUMN refund_amount   DECIMAL(10, 2) NULL COMMENT '实际发起的退款金额' AFTER refund_trade_no,
    ADD COLUMN refund_status   TINYINT      NULL COMMENT '0-已发起,1-退款成功,2-退款失败' AFTER refund_amount,
    ADD UNIQUE KEY uk_refund_trade_no (refund_trade_no);
