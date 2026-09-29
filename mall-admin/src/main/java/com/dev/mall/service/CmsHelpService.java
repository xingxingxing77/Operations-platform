package com.dev.mall.service;

import com.dev.mall.dto.FaqIndexRow;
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

    /**
     * 🔴 **给向量索引对齐用的只读全量**（`show_status=1`，按 id 升序，不分页、不脱字段）：
     * faq 面的源就在这。为什么不让对齐作业直接读库：Python 侧车没有 DB 驱动、也不该拿库口令；
     * 为什么不让它调 `/help/list`：那口在后台登录态后面，而作业是服务间调用（走 `/internal/**` 的内部凭据，D41）。
     */
    List<FaqIndexRow> listVisibleForIndex();
}
