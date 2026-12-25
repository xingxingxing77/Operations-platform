package com.dev.mall.admin.order.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.order.dao.OmsOrderDao;
import com.dev.mall.admin.order.dao.OmsOrderOperateHistoryDao;
import com.dev.mall.admin.order.dto.*;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderOperateHistoryMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import com.dev.mall.model.OmsOrderItem;
import com.dev.mall.model.OmsSubOrder;
import com.dev.mall.admin.order.service.OmsOrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 订单管理 Service 实现类：后台的发货、关闭、软删与恢复可见、修改收货人/费用/备注、每日趋势查询。
 *
 * <p>关键约束：批量发货/关闭的 UPDATE 与操作历史必须严格限定在同一批订单上，状态条件要写进
 * UPDATE 的 WHERE（只靠先 SELECT 校验挡不住并发支付回调）；提交期间被并发改状态的订单会让
 * 整笔操作作废回滚，避免"库未改动、操作日志却记成功"的幽灵记录。
 */
@Service
public class OmsOrderServiceImpl implements OmsOrderService {
    private static final Logger LOGGER = LoggerFactory.getLogger(OmsOrderServiceImpl.class);
    @Autowired
    private OmsOrderMapper orderMapper;
    @Autowired
    private OmsOrderDao orderDao;
    @Autowired
    private OmsOrderOperateHistoryDao orderOperateHistoryDao;
    @Autowired
    private OmsOrderOperateHistoryMapper orderOperateHistoryMapper;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    /** L1b 发货事实：后台是发货阶段唯一写入点。开关 mall.trade-fact.enabled 默认关闭。 */
    @Autowired
    private com.dev.mall.admin.shared.observability.TradeFactRecorder tradeFactRecorder;

    @Override
    public List<OmsOrder> list(OmsOrderQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return orderDao.getList(queryParam);
    }

    /**
     * 批量发货。只对仍是待发货（status=1）的订单生效，操作历史与实际更新的订单严格同集。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int delivery(List<OmsOrderDeliveryParam> deliveryParamList) {
        //UPDATE 只会命中 status=1 的订单（见 OmsOrderDao.xml 的 delivery 语句），
        //   操作历史若按提交的全部 ids 记录，未付款/已关闭/已发货的单会被记成"完成发货"的幽灵操作记录
        //   （库存没动、操作日志却有，对账时看得见、追不回）。
        //   所以先查出真会被改到的那批 id，UPDATE 与历史行严格同集。
        if (CollectionUtils.isEmpty(deliveryParamList)) {
            Asserts.fail("没有需要发货的订单");
        }
        List<Long> submitted = deliveryParamList.stream()
                .map(OmsOrderDeliveryParam::getOrderId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (submitted.isEmpty()) {
            Asserts.fail("提交的订单号全部为空");
        }
        OmsOrderExample shippableExample = new OmsOrderExample();
        shippableExample.createCriteria().andIdIn(submitted).andStatusEqualTo(1);
        List<OmsOrder> shippableOrders = orderMapper.selectByExample(shippableExample);
        Set<Long> shippable = shippableOrders.stream()
                .map(OmsOrder::getId).collect(Collectors.toSet());
        Map<Long, String> orderSnById = new java.util.HashMap<>();
        for (OmsOrder order : shippableOrders) {
            orderSnById.put(order.getId(), order.getOrderSn());
        }
        if (shippable.isEmpty()) {
            Asserts.fail("所提交的订单都不是「待发货」状态（发货只允许 status=1 的订单）");
        }
        if (shippable.size() < submitted.size()) {
            LOGGER.warn("批量发货跳过非待发货单 submitted:{} 可发货:{}", submitted, shippable);
        }
        List<OmsOrderDeliveryParam> deliverable = deliveryParamList.stream()
                .filter(p -> p.getOrderId() != null && shippable.contains(p.getOrderId()))
                .collect(Collectors.toList());
        //批量发货
        int count = orderDao.delivery(deliverable);
        //添加操作记录（与上面同集）
        List<OmsOrderOperateHistory> operateHistoryList = deliverable.stream()
                .map(omsOrderDeliveryParam -> {
                    OmsOrderOperateHistory history = new OmsOrderOperateHistory();
                    history.setOrderId(omsOrderDeliveryParam.getOrderId());
                    history.setCreateTime(new Date());
                    history.setOperateMan("后台管理员");
                    history.setOrderStatus(2);
                    history.setNote("完成发货");
                    return history;
                }).collect(Collectors.toList());
        orderOperateHistoryDao.insertList(operateHistoryList);
        // L1b：发货事实与业务更新同事务；物流单号只落脱敏摘要（单号本身是外部边界证据，保留尾号即可）
        if (tradeFactRecorder.isEnabled()) {
            Date shippedAt = new Date();
            for (OmsOrderDeliveryParam param : deliverable) {
                tradeFactRecorder.recordOrderStage("ship", param.getOrderId(),
                        orderSnById.get(param.getOrderId()),
                        "ship:" + param.getOrderId(),
                        com.dev.mall.admin.shared.observability.TradeFactRecorder.STATE_SUCCEEDED,
                        shippedAt,
                        com.dev.mall.admin.shared.observability.TradeFactRecorder.SOURCE_ADMIN_SHIP,
                        com.dev.mall.admin.shared.observability.TradeFactRecorder.payload(
                                "delivery_company", param.getDeliveryCompany(),
                                "delivery_sn_tail", tail(param.getDeliverySn(), 4)));
            }
        }
        return count;
    }

    /** 只留尾部若干位；空值与过短值原样返回（不补位、不造值）。 */
    private static String tail(String value, int keep) {
        if (value == null || value.length() <= keep) {
            return value;
        }
        return value.substring(value.length() - keep);
    }

    /**
     * 批量关闭订单（status 0→4）。仅限待付款单；关闭结果与操作历史同集，
     * 有订单在提交期间被支付则整笔作废回滚。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int close(List<Long> ids, String note) {
        if (CollectionUtils.isEmpty(ids)) {
            //空集合直接返回：MyBatis Generator 生成的 andIdIn 遇到空列表会抛异常，表现为 HTTP 500
            LOGGER.warn("批量关闭收到空 ids 集合，直接返回 0");
            return 0;
        }
        OmsOrder record = new OmsOrder();
        record.setStatus(4);
        OmsOrderExample example = new OmsOrderExample();
        //只允许关闭 status=0（待付款）的订单：否则已付款/已发货/已退款的单也会被静默关掉，
        //   而这条路径不放库存、不退券、不退积分、不退款（钱已经收了）。
        example.createCriteria().andDeleteStatusEqualTo(0).andStatusEqualTo(0).andIdIn(ids);
        //UPDATE 带 delete_status=0 条件，历史行也必须只对查得出的这批 ids：
        //已删订单（delete_status=1）UPDATE 匹配 0 行，若按提交 ids 全量插历史，会多出幽灵操作记录。
        List<OmsOrder> closable = orderMapper.selectByExample(example);
        if (closable.isEmpty()) {
            return 0;
        }
        List<Long> closableIds = closable.stream().map(OmsOrder::getId).collect(Collectors.toList());
        OmsOrderExample updateExample = new OmsOrderExample();
        //状态条件必须落在 UPDATE 的 WHERE 里：若只靠上面的 SELECT 筛 status=0，两句之间支付回调
        //   把订单改成已付款，这里仍会把它关掉——守卫写在读的地方等于没写。
        updateExample.createCriteria().andIdIn(closableIds).andStatusEqualTo(0);
        int count = orderMapper.updateByExampleSelective(record, updateExample);
        if (count < closableIds.size()) {
            //有订单在 SELECT 与 UPDATE 之间被支付：整笔作废（历史行随事务回滚），让运营刷新状态后重试，
            //而不是关掉一条已付款的单。
            //回读用的是本事务自己可见的视图：被上面那条 UPDATE 改到的行此刻已是 4，
            //所以仍不是 4 的才是提交期间被别人改过状态的行（UPDATE 没碰它们）。
            OmsOrderExample flipped = new OmsOrderExample();
            flipped.createCriteria().andIdIn(closableIds).andStatusNotEqualTo(4);
            List<Long> paidIn = orderMapper.selectByExample(flipped).stream()
                    .map(OmsOrder::getId).collect(Collectors.toList());
            Asserts.fail("订单 " + paidIn + " 在本次提交期间已被支付，关闭整笔作废，请刷新后重试");
        }
        List<OmsOrderOperateHistory> historyList = closableIds.stream().map(orderId -> {
            OmsOrderOperateHistory history = new OmsOrderOperateHistory();
            history.setOrderId(orderId);
            history.setCreateTime(new Date());
            history.setOperateMan("后台管理员");
            history.setOrderStatus(4);
            history.setNote("订单关闭:"+note);
            return history;
        }).collect(Collectors.toList());
        orderOperateHistoryDao.insertList(historyList);
        return count;
    }

    /**
     * 软删订单（delete_status 0→1）。仅限已完成/已关闭状态，条件见方法内。
     */
    @Override
    public int delete(List<Long> ids) {
        OmsOrder record = new OmsOrder();
        record.setDeleteStatus(1);
        OmsOrderExample example = new OmsOrderExample();
        //只允许软删已完成(3)/已关闭(4)的订单，与会员侧 OmsPortalOrderServiceImpl#deleteOrder 一致：
        //   履约中、已收款的单被软删后会从后台列表消失，而钱还没走完流程。
        example.createCriteria().andDeleteStatusEqualTo(0)
                .andStatusIn(java.util.Arrays.asList(3, 4))
                .andIdIn(ids);
        return orderMapper.updateByExampleSelective(record, example);
    }

    /**
     * 恢复被软删订单的可见性：只把 {@code delete_status} 改回 0。
     *
     * <p>恢复范围与 {@link #delete} 相反：只允许恢复进行中的订单（1 待发货 / 2 已发货）——
     * 已完成(3)/已关闭(4) 被软删是正常业务状态，不该被本操作还原。
     * <p>不碰 {@code status}、金额与 {@code payment_time}：那些由各自的更新操作负责，
     * 混在一起改会让出问题时无法定位是哪一步改坏的。
     */
    @Override
    public int restoreVisibility(Long id) {
        OmsOrder record = new OmsOrder();
        record.setDeleteStatus(0);
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andDeleteStatusEqualTo(1)
                .andStatusIn(java.util.Arrays.asList(1, 2))
                .andIdEqualTo(id);
        return orderMapper.updateByExampleSelective(record, example);
    }

    @Override
    public OmsOrderDetail detail(Long id) {
        OmsOrderDetail detail = orderDao.getDetail(id);
        if (detail == null) {
            return null;
        }
        List<OmsSubOrder> subOrders = subOrderMapper.selectByParentOrderId(id);
        if (subOrders == null) {
            subOrders = new ArrayList<>();
        }
        List<OmsOrderItem> items = detail.getOrderItemList();
        for (OmsSubOrder sub : subOrders) {
            List<OmsOrderItem> subItems = new ArrayList<>();
            if (items != null) {
                for (OmsOrderItem item : items) {
                    if (sub.getId() != null && sub.getId().equals(item.getSubOrderId())) {
                        subItems.add(item);
                    }
                }
            }
            sub.setItems(subItems);
        }
        detail.setSubOrders(subOrders);
        return detail;
    }

    /** 修改收货人信息并记录操作历史。 */
    @Override
    public int updateReceiverInfo(OmsReceiverInfoParam receiverInfoParam) {
        OmsOrder order = new OmsOrder();
        order.setId(receiverInfoParam.getOrderId());
        order.setReceiverName(receiverInfoParam.getReceiverName());
        order.setReceiverPhone(receiverInfoParam.getReceiverPhone());
        order.setReceiverPostCode(receiverInfoParam.getReceiverPostCode());
        order.setReceiverDetailAddress(receiverInfoParam.getReceiverDetailAddress());
        order.setReceiverProvince(receiverInfoParam.getReceiverProvince());
        order.setReceiverCity(receiverInfoParam.getReceiverCity());
        order.setReceiverRegion(receiverInfoParam.getReceiverRegion());
        order.setModifyTime(new Date());
        int count = orderMapper.updateByPrimaryKeySelective(order);
        //插入操作记录
        OmsOrderOperateHistory history = new OmsOrderOperateHistory();
        history.setOrderId(receiverInfoParam.getOrderId());
        history.setCreateTime(new Date());
        history.setOperateMan("后台管理员");
        history.setOrderStatus(receiverInfoParam.getStatus());
        history.setNote("修改收货人信息");
        orderOperateHistoryMapper.insert(history);
        return count;
    }

    /** 修改运费与优惠金额并记录操作历史。 */
    @Override
    public int updateMoneyInfo(OmsMoneyInfoParam moneyInfoParam) {
        OmsOrder order = new OmsOrder();
        order.setId(moneyInfoParam.getOrderId());
        order.setFreightAmount(moneyInfoParam.getFreightAmount());
        order.setDiscountAmount(moneyInfoParam.getDiscountAmount());
        order.setModifyTime(new Date());
        int count = orderMapper.updateByPrimaryKeySelective(order);
        //插入操作记录
        OmsOrderOperateHistory history = new OmsOrderOperateHistory();
        history.setOrderId(moneyInfoParam.getOrderId());
        history.setCreateTime(new Date());
        history.setOperateMan("后台管理员");
        history.setOrderStatus(moneyInfoParam.getStatus());
        history.setNote("修改费用信息");
        orderOperateHistoryMapper.insert(history);
        return count;
    }

    /** 修改订单备注并记录操作历史。 */
    @Override
    public int updateNote(Long id, String note, Integer status) {
        OmsOrder order = new OmsOrder();
        order.setId(id);
        order.setNote(note);
        order.setModifyTime(new Date());
        int count = orderMapper.updateByPrimaryKeySelective(order);
        OmsOrderOperateHistory history = new OmsOrderOperateHistory();
        history.setOrderId(id);
        history.setCreateTime(new Date());
        history.setOperateMan("后台管理员");
        history.setOrderStatus(status);
        history.setNote("修改备注信息："+note);
        orderOperateHistoryMapper.insert(history);
        return count;
    }

    /**
     * 近 n 天每日订单量与金额趋势。窗口天数由服务端强制限制在 1~365（调用方传什么都不至于把窗口拉爆），缺省 7。
     */
    @Override
    public List<OmsOrderDailyTrend> dailyTrend(Integer days) {
        int n = days == null ? 7 : days;
        if (n < 1) {
            n = 1;
        }
        if (n > 365) {
            n = 365;
        }
        LocalDate fromDay = LocalDate.now().minusDays(n - 1L);
        LocalDate toDayExclusive = LocalDate.now().plusDays(1);
        // 窗口 [from, to) 左闭右开：上界取次日零点，避免给 datetime 列拼"当天 23:59:59"
        Date from = java.sql.Timestamp.valueOf(fromDay.atStartOfDay());
        Date to = java.sql.Timestamp.valueOf(toDayExclusive.atStartOfDay());
        List<OmsOrderDailyTrend> rows = orderDao.dailyTrend(from, to);
        // 没有订单的日子必须补 0：SQL 只返回有单的日期，直接下发会让前端折线图的横轴断档
        Map<String, OmsOrderDailyTrend> byDate = new LinkedHashMap<>();
        for (OmsOrderDailyTrend r : rows) {
            byDate.put(r.getDate(), r);
        }
        List<OmsOrderDailyTrend> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String d = fromDay.plusDays(i).toString();
            OmsOrderDailyTrend r = byDate.get(d);
            if (r == null) {
                r = new OmsOrderDailyTrend();
                r.setDate(d);
                r.setOrderCount(0L);
                r.setOrderAmount(BigDecimal.ZERO);
            }
            out.add(r);
        }
        return out;
    }
}
