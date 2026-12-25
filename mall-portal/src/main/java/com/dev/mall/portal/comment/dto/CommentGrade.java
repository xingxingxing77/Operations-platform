package com.dev.mall.portal.comment.dto;

/**
 * 评价等级由 star 派生，不落库。
 * pms_comment 持久层仍是 Integer star，全仓 MBG mapper 没有任何 typeHandler，
 * 硬加会成为孤例并与重新生成冲突（见实施计划 §2.5）。
 */
public enum CommentGrade {
    GOOD,
    NORMAL,
    BAD;

    public static CommentGrade from(Integer star) {
        if (star == null) {
            return NORMAL;
        }
        if (star >= 4) {
            return GOOD;
        }
        return star == 3 ? NORMAL : BAD;
    }
}
