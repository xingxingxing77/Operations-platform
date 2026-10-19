package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.dao.PmsCommentAiAspectDao;
import com.dev.mall.dao.PmsCommentAiListDao;
import com.dev.mall.dao.PmsCommentStatusDao;
import com.dev.mall.dto.PmsCommentWithAi;
import com.dev.mall.service.PmsCommentService;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Service实现
 */
@Service
public class PmsCommentServiceImpl implements PmsCommentService {

    @Autowired
    private PmsCommentAiAspectDao commentAiAspectDao;

    @Autowired
    private PmsCommentAiListDao commentAiListDao;

    @Autowired
    private PmsCommentStatusDao commentStatusDao;

    @Override
    public CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum) {
        return list(productId, showStatus, null, pageSize, pageNum);
    }

    @Override
    public CommonPage<PmsCommentWithAi> list(Long productId, Integer showStatus, Long brandId,
                                            Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        // 🔴 过滤与排序与原来那条 MBG 查询（selectByExampleWithBLOBs + create_time desc）逐字一致，
        //    只是换成手写 DAO 以便多带 A5 的六列（MBG 的 PmsComment 没有 T-54 那六列）。
        //    ⛔ 本批只多带列：不加过滤、不改排序、不动分页口径。
        List<PmsCommentWithAi> list = commentAiListDao.selectListWithAi(productId, showStatus, brandId);
        return CommonPage.restPage(list);
    }

    @Override
    public int updateShowStatus(Long id, Integer showStatus) {
        // 🔴 04 §H-4（MO-M2c）：改走带守卫的 DAO —— MBG 那条 updateByPrimaryKeySelective 在
        //    Connector/J 的 found-rows 语义下对「重复置同一状态」回 1（不是 0），契约的
        //    「count==0 ⇒ 409」第二发会永远不成立。守卫在 WHERE 里（见 PmsCommentStatusDao 注释）。
        return commentStatusDao.updateShowStatusIfChanged(id, showStatus);
    }

    @Override
    public List<Map<String, Object>> aiAspects(Long productId) {
        if (productId == null) {
            return Collections.emptyList();
        }
        return commentAiAspectDao.selectByProduct(productId);
    }
}
