package com.dev.mall.mapper;

import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** 商家子单 Mapper（B-MT4）；SQL 见 {@code OmsSubOrderMapper.xml}。 */
public interface OmsSubOrderMapper {

    int insert(OmsSubOrder row);

    OmsSubOrder selectByPrimaryKey(@Param("id") Long id);

    List<OmsSubOrder> selectByParentOrderId(@Param("parentOrderId") Long parentOrderId);

    List<OmsSubOrder> selectByParentOrderIds(@Param("parentOrderIds") List<Long> parentOrderIds);

    OmsSubOrder selectByMerchantAndId(@Param("id") Long id, @Param("merchantId") Long merchantId);

    /** 商家子单列表：merchant_id 写死在 SQL 条件里；keyword 匹配子单号或父单号。 */
    List<OmsSubOrder> selectMerchantSubOrders(@Param("merchantId") Long merchantId,
                                              @Param("status") Integer status,
                                              @Param("keyword") String keyword);

    /** 发货/确认收货前锁住父单行，保证并发子单状态变化下父单重算串行。 */
    Long lockParentOrder(@Param("parentOrderId") Long parentOrderId);

    /** 发货 CAS：status 1→2；商家面传 merchantId，平台代发货传 null。 */
    int updateShipCas(@Param("id") Long id, @Param("merchantId") Long merchantId,
                      @Param("deliveryCompany") String deliveryCompany, @Param("deliverySn") String deliverySn);

    /** 会员手动确认收货 CAS：status 2→3。 */
    int updateConfirmReceiveCas(@Param("id") Long id);

    /** 支付成功批量入账：父单下全部未支付新子单 0→1。 */
    int updatePaidByParent(@Param("parentOrderId") Long parentOrderId);

    /** 支付前整父单取消：父单下全部未支付新子单 0→4。 */
    int updateCloseUnpaidByParent(@Param("parentOrderId") Long parentOrderId);

    /** 自动确认收货候选（新子单）：status=2、到期且该子单无处理中售后。 */
    List<Long> selectAutoConfirmSubOrderCandidates(@Param("limit") int limit);

    /** 自动确认收货单行 CAS：谓词与候选同源（售后排除再判一次）。 */
    int casAutoConfirmSubOrderReceive(@Param("subOrderId") Long subOrderId);

    /** 某子单的明细列表（详情装配用）。 */
    List<OmsOrderItem> selectItemsBySubOrderId(@Param("subOrderId") Long subOrderId);

    /** 按售后申请与成功退款累计重算子单 refund_status（仅 legacy=0）。 */
    int refreshRefundStatus(@Param("subOrderId") Long subOrderId);

    /** 创建售后前锁子单行，串行化同一子单的累计额度校验与插入。 */
    Long lockSubOrder(@Param("subOrderId") Long subOrderId);

    /** 创建售后前锁订单明细行，串行化同一明细的累计额度校验与插入。 */
    Long lockOrderItem(@Param("orderItemId") Long orderItemId);
}
