package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.OmsOrderDao;
import com.dev.mall.dao.OmsOrderOperateHistoryDao;
import com.dev.mall.dto.*;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderOperateHistoryMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import com.dev.mall.service.OmsOrderService;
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
 * 订单管理Service实现类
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

    @Override
    public List<OmsOrder> list(OmsOrderQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return orderDao.getList(queryParam);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int delivery(List<OmsOrderDeliveryParam> deliveryParamList) {
        //批337 · 与 close()（批181）同一条口径：UPDATE 只碰 status=1（`dao/OmsOrderDao.xml:64`），
        //   而改前的历史行对**全部提交 ids** 照插 ⇒ 未付款/已关闭/已发货的单被记成「完成发货」的幽灵操作记录
        //   （库里 0 行改动，操作日志里却写着发货完成，对账时看得见、追不回）。
        //   现在先圈出真会被改到的那批 id，UPDATE 与历史行严格同集。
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
        Set<Long> shippable = orderMapper.selectByExample(shippableExample).stream()
                .map(OmsOrder::getId).collect(Collectors.toSet());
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
        return count;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int close(List<Long> ids, String note) {
        if (CollectionUtils.isEmpty(ids)) {
            //批337 · 空集合不再往下走：MBG 的 andIdIn(空列表) 会抛 ⇒ 裸 HTTP 500（后台页有过提交空 ids 的形状）
            LOGGER.warn("批量关闭收到空 ids 集合，直接返回 0");
            return 0;
        }
        OmsOrder record = new OmsOrder();
        record.setStatus(4);
        OmsOrderExample example = new OmsOrderExample();
        //批337 · 第二道 status=0：改前只要 delete_status=0 就能被改成「已关闭」⇒ 已付款/已发货/已退款的单
        //   也会被静默关掉，而这条路径不放库存、不退券、不退积分、不退款（钱已经收了）。
        example.createCriteria().andDeleteStatusEqualTo(0).andStatusEqualTo(0).andIdIn(ids);
        //批181 · 口径对齐（前端登记件 HANDOFF §6-3）：UPDATE 带 delete_status=0 守卫，历史行却对**全部提交 ids** 插——
        //已删订单（delete_status=1）UPDATE 匹配 0 行，历史表却多一行幽灵操作记录。先圈出**对得上**的订单，
        //UPDATE 与历史行都只对这批 ids，两边严格同集。
        List<OmsOrder> closable = orderMapper.selectByExample(example);
        if (closable.isEmpty()) {
            return 0;
        }
        List<Long> closableIds = closable.stream().map(OmsOrder::getId).collect(Collectors.toList());
        OmsOrderExample updateExample = new OmsOrderExample();
        //🔴 CAS 必须落在 UPDATE 的 WHERE 里：只有上面的 SELECT 筛过 status=0 的话，两句之间支付回调把单改成 1，
        //   这里照样会把它关成 4 —— 守卫写在读的地方等于没写。
        updateExample.createCriteria().andIdIn(closableIds).andStatusEqualTo(0);
        int count = orderMapper.updateByExampleSelective(record, updateExample);
        if (count < closableIds.size()) {
            //同批里有单在两句之间被支付了 ⇒ 整笔作废（历史行也一起回滚），让运营重新看状态，而不是关掉一条已付款的单。
            //🔴 回读用的是「本事务自己写得见的视图」：被 CAS 改到的行此刻已是 4，所以**不是 4** 的那些
            //   才是"在提交期间被别人改过状态"的行（CAS 没碰它们）。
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

    @Override
    public int delete(List<Long> ids) {
        OmsOrder record = new OmsOrder();
        record.setDeleteStatus(1);
        OmsOrderExample example = new OmsOrderExample();
        // 🔴 MO-M11 工单 11-4（后台软删补状态门）：原只带 `delete_status = 0` ⇒ **任意状态（含"已付款待发货"）
        //   都能被后台软删**（订单还在履约、钱已收，软删会让它从后台列表里消失）。补上与会员侧
        //   `OmsPortalOrderServiceImpl#deleteOrder` 同口径的状态门：只能删「已完成(3) / 已关闭(4)」。
        example.createCriteria().andDeleteStatusEqualTo(0)
                .andStatusIn(java.util.Arrays.asList(3, 4))
                .andIdIn(ids);
        return orderMapper.updateByExampleSelective(record, example);
    }

    /**
     * 🔴 MallOps 动作 {@code restore_order_visibility}（MO-WRAP-R1 补口）：只回滚 {@code delete_status}。
     *
     * <p>反向门（与 {@link #delete} 刻意相反）：只允许「进行中（1 待发货 / 2 已发货）」被恢复 ——
     * 已完成(3)/已关闭(4) 被软删是正常业务态，⛔ 不该被这个动作碰。
     * <p>⛔ 不碰 {@code status} / 金额 / {@code payment_time}：那三样属别的动作（A-1/A-2），
     * 混进这里就成了"一个动作顺手改三件事"，出事无法定界。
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
        return orderDao.getDetail(id);
    }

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

    @Override
    public List<OmsOrderDailyTrend> dailyTrend(Integer days) {
        // 🔴 夹逼在服务端做（前端传什么都不至于把窗口拉爆）：1~365，缺省 7
        int n = days == null ? 7 : days;
        if (n < 1) {
            n = 1;
        }
        if (n > 365) {
            n = 365;
        }
        LocalDate fromDay = LocalDate.now().minusDays(n - 1L);
        LocalDate toDayExclusive = LocalDate.now().plusDays(1);
        // 窗口 [from, to)：左闭右开 ⇒ 不用给 datetime 列做「当天 23:59:59」那种拼接
        Date from = java.sql.Timestamp.valueOf(fromDay.atStartOfDay());
        Date to = java.sql.Timestamp.valueOf(toDayExclusive.atStartOfDay());
        List<OmsOrderDailyTrend> rows = orderDao.dailyTrend(from, to);
        // 🔴 零单的日子必须补 0：SQL 只回有单的那几天，直接下发会让前端横轴断档（折线跳过没单的日子）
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
