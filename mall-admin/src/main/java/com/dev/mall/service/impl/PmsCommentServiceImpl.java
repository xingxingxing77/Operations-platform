package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.dao.PmsCommentAiAspectDao;
import com.dev.mall.dao.PmsCommentAiListDao;
import com.dev.mall.dto.PmsCommentWithAi;
import com.dev.mall.mapper.PmsCommentMapper;
import com.dev.mall.model.PmsComment;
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
    private PmsCommentMapper commentMapper;

    @Autowired
    private PmsCommentAiAspectDao commentAiAspectDao;

    @Autowired
    private PmsCommentAiListDao commentAiListDao;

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
        PmsComment comment = new PmsComment();
        comment.setId(id);
        comment.setShowStatus(showStatus);
        return commentMapper.updateByPrimaryKeySelective(comment);
    }

    @Override
    public List<Map<String, Object>> aiAspects(Long productId) {
        if (productId == null) {
            return Collections.emptyList();
        }
        return commentAiAspectDao.selectByProduct(productId);
    }
}
