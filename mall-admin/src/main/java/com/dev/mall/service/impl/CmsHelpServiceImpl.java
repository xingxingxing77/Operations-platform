package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.mapper.CmsHelpCategoryMapper;
import com.dev.mall.mapper.CmsHelpMapper;
import com.dev.mall.model.CmsHelp;
import com.dev.mall.model.CmsHelpCategory;
import com.dev.mall.model.CmsHelpCategoryExample;
import com.dev.mall.model.CmsHelpExample;
import com.dev.mall.service.CmsHelpService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Date;
import java.util.List;

/**
 * 帮助中心（FAQ）管理Service实现类
 */
@Service
public class CmsHelpServiceImpl implements CmsHelpService {

    @Autowired
    private CmsHelpMapper helpMapper;

    @Autowired
    private CmsHelpCategoryMapper helpCategoryMapper;

    @Override
    public List<CmsHelpCategory> listAllCategory() {
        CmsHelpCategoryExample example = new CmsHelpCategoryExample();
        example.setOrderByClause("sort asc");
        return helpCategoryMapper.selectByExample(example);
    }

    @Override
    public List<CmsHelp> list(Long categoryId, String keyword, Integer pageNum, Integer pageSize) {
        PageHelper.startPage(pageNum, pageSize);
        CmsHelpExample example = new CmsHelpExample();
        CmsHelpExample.Criteria criteria = example.createCriteria();
        if (categoryId != null) {
            criteria.andCategoryIdEqualTo(categoryId);
        }
        if (!StringUtils.isEmpty(keyword)) {
            criteria.andTitleLike("%" + keyword + "%");
        }
        example.setOrderByClause("id desc");
        // content 在 Blob_Column_List 里 ⇒ 走 WithBLOBs 变体一并取出（后台列表要能看到正文摘要）
        return helpMapper.selectByExampleWithBLOBs(example);
    }

    @Override
    public CmsHelp getItem(Long id) {
        return helpMapper.selectByPrimaryKey(id);
    }

    @Override
    public int create(CmsHelp help) {
        if (help.getCreateTime() == null) {
            help.setCreateTime(new Date());
        }
        if (help.getShowStatus() == null) {
            help.setShowStatus(1);
        }
        if (help.getReadCount() == null) {
            help.setReadCount(0);
        }
        return helpMapper.insertSelective(help);
    }

    @Override
    public int update(Long id, CmsHelp help) {
        help.setId(id);
        return helpMapper.updateByPrimaryKeySelective(help);
    }

    @Override
    public int delete(Long id) {
        return helpMapper.deleteByPrimaryKey(id);
    }
}
