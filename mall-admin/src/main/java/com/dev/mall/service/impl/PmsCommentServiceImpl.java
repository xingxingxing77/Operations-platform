package com.dev.mall.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.mapper.PmsCommentMapper;
import com.dev.mall.model.PmsComment;
import com.dev.mall.model.PmsCommentExample;
import com.dev.mall.service.PmsCommentService;
import com.github.pagehelper.PageHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 商品评价审核管理Service实现
 */
@Service
public class PmsCommentServiceImpl implements PmsCommentService {

    @Autowired
    private PmsCommentMapper commentMapper;

    @Override
    public CommonPage<PmsComment> list(Long productId, Integer showStatus, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        PmsCommentExample example = new PmsCommentExample();
        PmsCommentExample.Criteria criteria = example.createCriteria();
        if (productId != null) {
            criteria.andProductIdEqualTo(productId);
        }
        if (showStatus != null) {
            criteria.andShowStatusEqualTo(showStatus);
        }
        example.setOrderByClause("create_time desc");
        List<PmsComment> list = commentMapper.selectByExampleWithBLOBs(example);
        return CommonPage.restPage(list);
    }

    @Override
    public int updateShowStatus(Long id, Integer showStatus) {
        PmsComment comment = new PmsComment();
        comment.setId(id);
        comment.setShowStatus(showStatus);
        return commentMapper.updateByPrimaryKeySelective(comment);
    }
}
