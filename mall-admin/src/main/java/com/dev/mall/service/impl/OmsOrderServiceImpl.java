package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.dao.OmsOrderDao;
import com.dev.mall.dao.OmsOrderOperateHistoryDao;
import com.dev.mall.dto.*;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.mapper.OmsOrderOperateHistoryMapper;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.model.OmsOrderExample;
import com.dev.mall.model.OmsOrderOperateHistory;
import com.dev.mall.service.OmsOrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 订单管理Service实现类
 */
@Service
public class OmsOrderServiceImpl implements OmsOrderService {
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
    public int delivery(List<OmsOrderDeliveryParam> deliveryParamList) {
        //批量发货
        int count = orderDao.delivery(deliveryParamList);
        //添加操作记录
        List<OmsOrderOperateHistory> operateHistoryList = deliveryParamList.stream()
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
    public int close(List<Long> ids, String note) {
        OmsOrder record = new OmsOrder();
        record.setStatus(4);
        OmsOrderExample example = new OmsOrderExample();
        example.createCriteria().andDeleteStatusEqualTo(0).andIdIn(ids);
        //批181 · 口径对齐（前端登记件 HANDOFF §6-3）：UPDATE 带 delete_status=0 守卫，历史行却对**全部提交 ids** 插——
        //已删订单（delete_status=1）UPDATE 匹配 0 行，历史表却多一行幽灵操作记录。先圈出**对得上**的订单，
        //UPDATE 与历史行都只对这批 ids，两边严格同集。
        List<OmsOrder> closable = orderMapper.selectByExample(example);
        if (closable.isEmpty()) {
            return 0;
        }
        List<Long> closableIds = closable.stream().map(OmsOrder::getId).collect(Collectors.toList());
        OmsOrderExample updateExample = new OmsOrderExample();
        updateExample.createCriteria().andIdIn(closableIds);
        int count = orderMapper.updateByExampleSelective(record, updateExample);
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
        example.createCriteria().andDeleteStatusEqualTo(0).andIdIn(ids);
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
