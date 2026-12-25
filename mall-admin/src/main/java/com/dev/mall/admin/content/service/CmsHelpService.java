package com.dev.mall.admin.content.service;

import com.dev.mall.admin.content.dto.FaqIndexRow;
import com.dev.mall.model.CmsHelp;
import com.dev.mall.model.CmsHelpCategory;

import java.util.List;

/**
 * 帮助中心（FAQ）的后台管理 Service，提供分类与帮助条目的增删改查。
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

    /**
     * 给向量索引对齐用的只读全量：只取 {@code show_status=1} 的行，按 id 升序，
     * 不分页、不裁剪字段，FAQ 检索索引的数据源就在这里。
     *
     * <p>不让对齐作业直接读库：作业是 Python 进程，没有数据库驱动，也不应持有数据库口令；
     * 不让它调 {@code /help/list}：那个接口在后台登录态之后，而作业是服务间调用，
     * 只能走 {@code /internal/**} 前缀的内部令牌。
     */
    List<FaqIndexRow> listVisibleForIndex();
}
