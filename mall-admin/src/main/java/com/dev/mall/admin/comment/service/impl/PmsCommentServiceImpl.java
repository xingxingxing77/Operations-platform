package com.dev.mall.admin.comment.service.impl;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.admin.comment.dao.PmsCommentAiAspectDao;
import com.dev.mall.admin.comment.dao.PmsCommentAiListDao;
import com.dev.mall.admin.comment.dao.PmsCommentStatusDao;
import com.dev.mall.admin.comment.dto.PmsCommentWithAi;
import com.dev.mall.admin.comment.service.PmsCommentService;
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
        // 过滤与排序与原 MBG 查询（selectByExampleWithBLOBs + create_time desc）保持一致，
        // 只是换成手写 DAO，以便在结果中多带六列 AI 分析字段（MBG 生成的 PmsComment 模型没有这几列）。
        List<PmsCommentWithAi> list = commentAiListDao.selectListWithAi(productId, showStatus, brandId);
        return CommonPage.restPage(list);
    }

    @Override
    public int updateShowStatus(Long id, Integer showStatus) {
        // 改用带守卫的 DAO：MBG 生成的 updateByPrimaryKeySelective 在 Connector/J 的 found-rows 语义下，
        // 对"重复设置为同一状态"也返回 1 而不是 0，上层"count==0 时返回 409（状态未变化）"的契约就永远判不出来。
        // 守卫写在 WHERE 条件里，见 PmsCommentStatusDao 的注释。
        return commentStatusDao.updateShowStatusIfChanged(id, showStatus);
    }

    /** 查询某商品评价的 AI 分析维度统计（各维度的正/负面数与样本数）；productId 为空时返回空列表。 */
    @Override
    public List<Map<String, Object>> aiAspects(Long productId) {
        if (productId == null) {
            return Collections.emptyList();
        }
        return commentAiAspectDao.selectByProduct(productId);
    }
}
