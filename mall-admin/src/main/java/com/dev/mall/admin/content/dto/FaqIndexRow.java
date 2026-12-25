package com.dev.mall.admin.content.dto;

/**
 * faq 面向量对齐的**源行**（`GET /internal/help/faq` 的返回元素）。
 *
 * <p>为什么不直接回 {@code CmsHelp}：`cms_help` 只有 `categoryId`，而 faq 面的检索字段里有一个
 * `category`（类目名）—— 名字解析放在**服务端一次做完**，别让作业再拿 id 去问一遍。
 *
 * <p>不带 `showStatus`/`createTime` 之类作业用不上的列：这个口是给机器读的，字段越少越好对。
 */
public class FaqIndexRow {

    private Long id;
    /** 类目名（解析自 `cms_help_category.title`；类目缺失时为空串，**不是 null** —— 作业侧按字符串比） */
    private String category;
    private String title;
    private String content;

    public FaqIndexRow() {
    }

    public FaqIndexRow(Long id, String category, String title, String content) {
        this.id = id;
        this.category = category;
        this.title = title;
        this.content = content;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }
}
