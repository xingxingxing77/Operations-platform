package com.dev.mall.portal.comment.dto;

import com.dev.mall.portal.comment.dto.CommentGrade;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 评价等级派生规则单测（不落库，见实施计划 §2.5）。
 * 不需要任何中间件，随 mvn test 默认可跑。
 */
class CommentGradeTest {

    @Test
    void gradesFollowStarThresholds() {
        assertEquals(CommentGrade.GOOD, CommentGrade.from(5));
        assertEquals(CommentGrade.GOOD, CommentGrade.from(4));
        assertEquals(CommentGrade.NORMAL, CommentGrade.from(3));
        assertEquals(CommentGrade.BAD, CommentGrade.from(2));
        assertEquals(CommentGrade.BAD, CommentGrade.from(1));
    }

    @Test
    void missingStarDegradesToNormal() {
        assertEquals(CommentGrade.NORMAL, CommentGrade.from(null));
    }
}
