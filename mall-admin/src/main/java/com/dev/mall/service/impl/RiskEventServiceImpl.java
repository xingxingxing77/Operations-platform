package com.dev.mall.service.impl;

import com.dev.mall.dao.RiskEventDao;
import com.dev.mall.dto.RiskEvent;
import com.dev.mall.service.RiskEventService;

import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 风控事件读取面（批76）。⚠️ 分页口径与其他 admin 列表口一致：{@code PageHelper.startPage} 必须在
 * DAO 调用**之前**、且只作用于紧跟的那一条查询 —— {@code CommonPage.restPage} 靠 PageHelper 回填的
 * {@code Page} 拿 {@code total}（🔴 换成先转 ArrayList 再 restPage 会让 total 变成当前页条数）。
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
