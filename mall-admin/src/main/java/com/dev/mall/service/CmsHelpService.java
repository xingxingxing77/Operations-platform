package com.dev.mall.service;

import com.dev.mall.model.CmsHelp;
import com.dev.mall.model.CmsHelpCategory;

import java.util.List;

/**
 * 帮助中心（FAQ）管理Service —— A2.0 落库工装的 admin 侧 CRUD。
 */
public interface CmsHelpService {

    /**
     * 查询所有帮助分类（按 sort 升序）
     */
    List<CmsHelpCategory> listAllCategory();

    /**
     * 分页查询帮助条目（可按分类与标题关键字过滤）
     */
    List<CmsHelp> list(Long categoryId, String keyword, Integer pageNum, Integer pageSize);

    /**
     * 查询帮助条目详情（含正文）
     */
    CmsHelp getItem(Long id);

    /**
     * 新增帮助条目
     */
    int create(CmsHelp help);

    /**
     * 更新帮助条目
     */
    int update(Long id, CmsHelp help);

    /**
     * 删除帮助条目
     */
    int delete(Long id);
}
