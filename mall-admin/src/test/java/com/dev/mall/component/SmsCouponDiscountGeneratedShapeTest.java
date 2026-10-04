package com.dev.mall.component;

import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.model.SmsCouponExample;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批152 · {@code sms_coupon.discount} 的**生成件同步 + 未迁移形态安全**结构判据（A 档零服务，不连库）。
 *
 * <p>为什么单开这一类：这一列是**手写补到 MBG 生成件上的**（变更单
 * {@code docs/backend/ai-marketing-discount-change-order.md} §4 第 1 项），重跑生成器会冲掉它；
 * 而"冲掉了"这件事**不会报错**——`insert` 少一列 ⇒ 折扣静默存不进去。所以要用一条判据把它钉住。
 *
 * <p>🔴 另一半更要紧：**这一列不是所有库都有**（变更单 §2 的 DDL 只在云机 dev 库执行过）。
 * {@code Base_Column_List} 与固定列清单的 {@code insert}/{@code updateByPrimaryKey} 是**无条件**引用的
 * （admin 建券走的正是 {@code SmsCouponServiceImpl:42} 的 {@code insert}）⇒ 那三处一旦出现 {@code discount}，
 * 未迁移库上**每一次券查询/建券**都会以 {@code Unknown column 'discount'} 失败。
 * 允许的唯一形态 = 只在 {@code insertSelective} / {@code updateByPrimaryKeySelective} 的
 * {@code <if test="discount != null">} 分支里出现（值为 null 时那段 SQL 根本不引用这一列）。
 */
class SmsCouponDiscountGeneratedShapeTest {

    private static final String MAPPER = "/com/dev/mall/mapper/SmsCouponMapper.xml";

    private static String mapperXml() throws Exception {
        try (InputStream in = SmsCouponDiscountGeneratedShapeTest.class.getResourceAsStream(MAPPER)) {
            assertNotNull(in, "classpath 上找不到 " + MAPPER + "（mall-mbg 的 mapper 必须随依赖进来）");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 取一段语句原文（含首尾标签）；找不到就当场红，⛔ 不静默返回空串（空串会让断言恒真）。 */
    private static String block(String xml, String openTag, String closeTag) {
        int from = xml.indexOf(openTag);
        assertTrue(from >= 0, "mapper XML 里找不到：" + openTag);
        int to = xml.indexOf(closeTag, from);
        assertTrue(to > from, "找不到 " + openTag + " 的闭合标签 " + closeTag);
        return xml.substring(from, to + closeTag.length());
    }

    @Test
    @DisplayName("批152 生成件①：SmsCouponParam（extends SmsCoupon）带上 discount 字段，且 toString 里也有")
    void generatedModelCarriesTheDiscountField() {
        SmsCouponParam param = new SmsCouponParam();
        param.setDiscount(new BigDecimal("8.50"));

        assertNotNull(param.getDiscount(), "生成件必须带 discount 字段（否则折扣券参数根本装不下这个值）");
        assertEquals(0, new BigDecimal("8.50").compareTo(param.getDiscount()), "值必须原样往返（单位是「折」：8.50 = 八五折）");
        assertTrue(param.toString().contains("discount=8.50"),
                "toString 漏了新字段 ⇒ 出问题时打日志看不到它。实得：" + param);
    }

    @Test
    @DisplayName("批152 生成件②：SmsCouponExample 的条件打到 discount 列上（= 与 is null 两种）")
    void generatedExampleCriteriaTargetTheDiscountColumn() {
        SmsCouponExample example = new SmsCouponExample();
        example.createCriteria().andDiscountEqualTo(new BigDecimal("8.50")).andDiscountIsNull();

        List<SmsCouponExample.Criterion> criteria = example.getOredCriteria().get(0).getCriteria();
        StringBuilder joined = new StringBuilder();
        for (SmsCouponExample.Criterion c : criteria) {
            joined.append(" | ").append(c.getCondition());
        }
        assertTrue(joined.toString().contains("discount ="), "条件里必须出现 discount =，实得：" + joined);
        assertTrue(joined.toString().contains("discount is null"),
                "条件里必须出现 discount is null（判「满减券」那一半靠它），实得：" + joined);
    }

    @Test
    @DisplayName("🔴 批152 未迁移形态安全：Base_Column_List 与固定列清单的 insert/updateByPrimaryKey 里⛔ 不许出现 discount")
    void baseColumnListAndFixedStatementsNeverReferenceTheColumn() throws Exception {
        String xml = mapperXml();

        assertFalse(block(xml, "<sql id=\"Base_Column_List\">", "</sql>").contains("discount"),
                "🔴 Base_Column_List 被 selectByExample/selectByPrimaryKey 共用 ⇒ 一旦引用 discount，"
                        + "未迁移库（没有该列）上每一次券查询都会 Unknown column");

        String fixedInsert = block(xml, "<insert id=\"insert\"", "</insert>");
        assertFalse(fixedInsert.contains("discount"),
                "🔴 固定列清单的 insert 是无条件引用的，而 admin 建券走的正是它（SmsCouponServiceImpl:42）"
                        + " ⇒ 未迁移库上建任何券都会失败");

        String fixedUpdate = block(xml, "<update id=\"updateByPrimaryKey\"", "</update>");
        assertFalse(fixedUpdate.contains("discount"),
                "🔴 固定列清单的 updateByPrimaryKey 同理（无条件引用）");
    }

    @Test
    @DisplayName("批152 条件式落点：两个 selective 语句要能写 discount，且剥掉 <if> 条件块后不许再有残留")
    void selectiveStatementsReferenceTheColumnOnlyInsideConditionalBranches() throws Exception {
        String xml = mapperXml();
        String condition = "<if test=\"discount != null\">[\\s\\S]*?</if>";

        String insertSelective = block(xml, "<insert id=\"insertSelective\"", "</insert>");
        // 🔴 两半必须**成对**：只有列没有值（或反过来）= 运行期必炸的 SQL。
        //    本判据的变异 M4（只删列清单那一半）**第一版存活过** —— 漏的就是这条配对断言。
        assertTrue(insertSelective.contains("discount,"),
                "insertSelective 的**列清单**里必须有 discount（缺了它 = 值多于列，运行期 SQL 报错）");
        assertTrue(insertSelective.contains("#{discount,jdbcType=DECIMAL},"),
                "insertSelective 的 **values** 里必须有 discount 的取值（缺了它 = 列多于值，同理报错）");
        assertEquals(2, countOf(insertSelective, "<if test=\"discount != null\">"),
                "insertSelective 里 discount 的条件块应当恰好 2 个（列清单 + values）");
        assertFalse(insertSelective.replaceAll(condition, "").replaceAll("(?s)<!--[\\s\\S]*?-->", "").contains("discount"),
                "🔴 insertSelective 里的 discount 必须**全部**落在 <if test=\"discount != null\"> 条件块内");

        String updateSelective = block(xml, "<update id=\"updateByPrimaryKeySelective\"", "</update>");
        assertTrue(updateSelective.contains("discount = #{discount,jdbcType=DECIMAL},"),
                "updateByPrimaryKeySelective 的 set 里必须有 discount 的赋值（缺了它 = 折扣改不动）");
        assertEquals(1, countOf(updateSelective, "<if test=\"discount != null\">"),
                "updateByPrimaryKeySelective 里 discount 的条件块应当恰好 1 个");
        assertFalse(updateSelective.replaceAll(condition, "").replaceAll("(?s)<!--[\\s\\S]*?-->", "").contains("discount"),
                "🔴 updateByPrimaryKeySelective 同理（条件块外的引用 = 未迁移库上无条件炸）");
    }

    private static int countOf(String haystack, String needle) {
        int count = 0;
        int at = haystack.indexOf(needle);
        while (at >= 0) {
            count++;
            at = haystack.indexOf(needle, at + needle.length());
        }
        return count;
    }
}