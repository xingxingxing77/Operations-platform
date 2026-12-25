package com.dev.mall.admin.risk.service.impl;

import com.dev.mall.admin.risk.dao.RiskEventDao;
import com.dev.mall.admin.risk.dto.RiskEvent;
import com.dev.mall.admin.risk.service.RiskEventService;

import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 风控事件读取。
 *
 * <p>分页写法与其他 admin 列表接口一致：{@code PageHelper.startPage} 必须写在 DAO 调用之前，
 * 且只作用于紧跟的那一条查询 —— {@code CommonPage.restPage} 靠 PageHelper 回填的 {@code Page}
 * 对象取 {@code total}；若先把结果转成 ArrayList 再 restPage，total 会退化成当前页条数。
 */
@Service
public class RiskEventServiceImpl implements RiskEventService {

    @Autowired
    private RiskEventDao riskEventDao;

    @Override
    public List<RiskEvent> list(String eventType, Integer handled, Integer pageNum, Integer pageSize) {
        PageHelper.startPage(pageNum, pageSize);
        return riskEventDao.selectList(eventType, handled);
    }
}
