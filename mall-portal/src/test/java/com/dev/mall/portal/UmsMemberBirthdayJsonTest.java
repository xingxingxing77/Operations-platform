package com.dev.mall.portal;

import com.dev.mall.model.UmsMember;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.text.SimpleDateFormat;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P-33：`UmsMember.birthday`（DATE 列）必须被序列化成**纯日期** `yyyy-MM-dd`。
 *
 * <p>改前是带时区的 datetime 串（`1990-05-05T15:00:00.000+00:00` —— 中国 1986~1991 夏令时偏移 +09，
 * 连"减 8 小时"都对不上），前端 `input[type=date]` 判非法 ⇒ 那一格看着被清空。
 *
 * <p>本类**不依赖 Docker**（不同于 `MemberBirthdayShapeIT` 那条端到端）—— 它直接量注解对序列化的效果，
 * 也就是这次修复的本体。用 IANA 时区构造那个瞬间，验的是"日期不漂"。
 */
class UmsMemberBirthdayJsonTest {

    private static UmsMember memberBorn(String isoDate) throws Exception {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd");
        // 🔴 构造端也走 Asia/Shanghai（IANA 认 1986~1991 的 +09）—— 与实体注解上的时区同一套规则
        sdf.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        UmsMember m = new UmsMember();
        m.setId(1L);
        m.setBirthday(sdf.parse(isoDate));
        return m;
    }

    @Test
    @DisplayName("🔴 DST 年份：1990-05-06 序列化成 \"1990-05-06\"，不是 05-05 的 datetime 串")
    void birthdayInDstYearStaysOnTheSameDay() throws Exception {
        String json = new ObjectMapper().writeValueAsString(memberBorn("1990-05-06"));
        assertThat(json).as("生日必须逐字等于库里那一天（固定 GMT+8 会算成 1990-05-05）")
                .contains("\"birthday\":\"1990-05-06\"");
        assertThat(json).as("不许再出现 datetime 串").doesNotContain("T00:00:00").doesNotContain("+00:00");
    }

    @Test
    @DisplayName("阳性对照：非 DST 年份同样只出日期（改造是通用的，不是只对 1990 打了个补丁）")
    void birthdayInPlainYearAlsoPlainDate() throws Exception {
        String json = new ObjectMapper().writeValueAsString(memberBorn("2000-01-02"));
        assertThat(json).contains("\"birthday\":\"2000-01-02\"");
    }
}
