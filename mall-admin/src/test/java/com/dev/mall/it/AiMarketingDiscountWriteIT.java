package com.dev.mall.it;

import com.dev.mall.component.AiMarketingCouponWriter;
import com.dev.mall.component.MarketingCouponBuilder;
import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.model.SmsCoupon;
import com.dev.mall.service.SmsCouponService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批153 · 「AI 营销折扣券」的**守卫式写口**活体判据（真 MySQL，走真 builder + 真 writer；纸面
 * {@code docs/backend/ai-marketing-discount-change-order.md} §8.2 甲案）。
 *
 * <p>两半都在一个类里，靠 {@code @Order} 定序（第一半的前提是「列不在」，第二半自己把列加上、收尾删掉）：
 * <ol>
 *   <li><b>未迁移库</b>（本仓 {@code document/sql/mall.sql} 的 {@code sms_coupon} 就是这一形态）：
 *       折扣券必须被**明确拒**，而且拒在 {@code create} **之前** ⇒ 券表**一行都不许多**。
 *       ⛔ 反面形态（先建券、再补写折扣失败）会留下一张 {@code amount=NULL, discount=NULL} 的空壳券。</li>
 *   <li><b>迁移后</b>：折扣**真落进 discount 列**、且 {@code amount} 是 **NULL**；
 *       同库同链路上**满减券照旧**（{@code amount} 落值、{@code discount} 保持 NULL）= 阳性对照。</li>
 * </ol>
 * 🔴 批158 在同两半里各加了三格（⛔ 没新增 {@code @Test} 方法 ⇒ IT 基线条数不动）：未迁移库上后台读口
 * 必须「回 NULL 而不是 {@code Unknown column}」；迁移后 {@code getItem}/{@code list} 要**回显折扣**、
 * 「给折扣券填抵扣金额」要在写之前被拒且库里一格都不许多、而"只改名字"这种编辑照旧放行且不清折扣。
 * <p>夹具一律用 {@code IT-} 前缀的券名、建完即删，不碰种子券 27~31。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-b153-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AiMarketingDiscountWriteIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-b153-" + UUID.randomUUID();
    private static final String IT_NAME_PREFIX = "IT-B153-";
    private static final String DISCOUNT_NAME = IT_NAME_PREFIX + "折扣券";
    private static final String AMOUNT_NAME = IT_NAME_PREFIX + "满减券";

    @Autowired
    private AiMarketingCouponWriter couponWriter;
    /** 批156：后台表单那条链用的就是它（{@code SmsCouponController} → 同一个方法）。 */
    @Autowired
    private SmsCouponService couponService;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void dropFixtures() {
        deleteItCoupons();
    }

    @AfterEach
    void cleanUp() {
        deleteItCoupons();
    }

    // ===== 夹具与裸 JDBC 工装 =====

    private static AiMarketingConfirmRequest discountRequest(String percent) {
        return new AiMarketingConfirmRequest(DISCOUNT_NAME, 1, null, new BigDecimal(percent),
                new BigDecimal("0"), 3, null, 100);
    }

    private static AiMarketingConfirmRequest amountRequest(String amount) {
        return new AiMarketingConfirmRequest(AMOUNT_NAME, 0, new BigDecimal(amount), null,
                new BigDecimal("0"), 3, null, 100);
    }

    /**
     * 批156：**后台手工建券**那条链的参数（⛔ 不经 {@code MarketingCouponBuilder} —— 它只服务 AI 那条腿）。
     * 形状照 {@code SmsCouponController.create} 收到的 {@code SmsCouponParam} 最小集：`useType=0` 全场通用。
     */
    private static SmsCouponParam manualDiscountParam(String discount) {
        SmsCouponParam p = new SmsCouponParam();
        p.setName(IT_NAME_PREFIX + "后台折扣券");
        p.setType(0);
        p.setPlatform(0);
        p.setDiscount(new BigDecimal(discount));
        p.setAmount(null);
        p.setUseType(0);
        p.setPerLimit(1);
        p.setMinPoint(BigDecimal.ZERO);
        p.setPublishCount(10);
        long now = System.currentTimeMillis();
        p.setStartTime(new Date(now));
        p.setEndTime(new Date(now + 3L * 24 * 60 * 60 * 1000));
        p.setEnableTime(new Date(now));
        return p;
    }

    private static void execute(String... sqls) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }

    private static String queryScalar(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** 🔴 问「列在不在」用 information_schema（不引用该列本身 ⇒ 未迁移库里也能问）。 */
    private static int discountColumnCount() throws Exception {
        return Integer.parseInt(queryScalar(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = 'sms_coupon' AND COLUMN_NAME = 'discount'"));
    }

    private static int itCouponCount() throws Exception {
        return Integer.parseInt(queryScalar(
                "SELECT COUNT(*) FROM sms_coupon WHERE name LIKE '" + IT_NAME_PREFIX + "%'"));
    }

    private static void deleteItCoupons() {
        try {
            execute("DELETE FROM sms_coupon WHERE name LIKE '" + IT_NAME_PREFIX + "%'");
        } catch (Exception e) {
            throw new IllegalStateException("清夹具失败：" + e.getMessage(), e);
        }
    }

    // ===== 第一半：未迁移库 =====

    @Test
    @Order(1)
    @DisplayName("批153/156 未迁移库：折扣券被明确拒（文案点到 DDL），且⛔ create 之前就拒 ⇒ 券表零新增——AI 链与后台表单链都算")
    void unmigratedLibraryRejectsDiscountCouponBeforeCreatingAnything() throws Exception {
        // 前置断言：这一半的前提就是「列不在」（本仓 mall.sql 的 sms_coupon 没有这一列）
        assertEquals(0, discountColumnCount(), "前置：这一半跑的时候 discount 列必须还不在库里");

        SmsCouponParam param = MarketingCouponBuilder.build(discountRequest("8.50"), new Date());

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> couponWriter.write(param));

        assertTrue(e.getMessage().contains("discount 列"),
                "拒的话要说清缺哪一列（给运营看），实得：" + e.getMessage());
        assertTrue(e.getMessage().contains("ai-marketing-discount-change-order"),
                "还要指到该执行哪一份件，实得：" + e.getMessage());
        // 🔴 关键：不是"写失败"，是**根本没写** —— 空壳券（amount=NULL 且 discount=NULL）一行都不许有
        assertEquals(0, itCouponCount(), "🔴 列不在时不许建出任何券行（先建后补失败会留空壳券）");

        // 🔴 批156：**后台表单那条链**（SmsCouponController ⇒ couponService.create）走的是同一个方法 ⇒ 同样在 insert 之前拒
        SmsCouponParam manual = manualDiscountParam("8.50");
        IllegalStateException e2 = assertThrows(IllegalStateException.class, () -> couponService.create(manual));
        assertTrue(e2.getMessage().contains("discount 列"),
                "后台手工建折扣券也必须拒在同一句话上，实得：" + e2.getMessage());
        assertEquals(0, itCouponCount(), "🔴 后台链被拒之后同样零新增");

        // 🔴 批158：未迁移形态安全 —— 后台**读口**（list/getItem）现在要回显 discount，但那条 SQL 只在
        //   「探明列存在」之后才走；把这一列塞进 Base_Column_List / resultMap 的写法会让下面两次查询
        //   直接 Unknown column ⇒ 这一格钉的是「回显没有把未迁移库打崩」+「回不来时是 NULL 而不是报错」
        SmsCouponParam plain = MarketingCouponBuilder.build(amountRequest("50"), new Date());
        couponWriter.write(plain);
        SmsCouponParam echoed = couponService.getItem(plain.getId());
        assertNull(echoed.getDiscount(), "未迁移库上 getItem 必须回 NULL（⛔ 不许 Unknown column）");
        assertEquals("50.00", echoed.getAmount().toPlainString(), "满减券本身照旧读得回来（阳性对照）");
        List<SmsCoupon> listed = couponService.list(IT_NAME_PREFIX, null, 10, 1);
        assertEquals(1, listed.size(), "前置：列表里就该有这一张夹具券");
        assertNull(listed.get(0).getDiscount(), "未迁移库上 list 同样必须回 NULL");
    }

    // ===== 第二半：迁移后 =====

    @Test
    @Order(2)
    @DisplayName("批153 迁移后：折扣落进 discount 列且 amount 为 NULL；同链路满减券照旧（阳性对照）")
    void migratedLibraryPersistsDiscountAndKeepsAmountCouponsUnchanged() throws Exception {
        boolean added = false;
        try {
            if (discountColumnCount() == 0) {
                // 只在**测试容器自己的库**上补列（形制照批142 的 it-fixture 思路；⛔ 不碰任何共享库）
                execute("ALTER TABLE sms_coupon ADD COLUMN discount decimal(4,2) NULL DEFAULT NULL"
                        + " COMMENT 'it fixture: 折扣（1.00~9.90，8.50 = 八五折）' AFTER amount");
                added = true;
            }
            assertEquals(1, discountColumnCount(), "前置：这一半跑的时候列必须在");

            // ① 折扣券：8.50 ⇒ discount=8.50、amount 必须 NULL
            SmsCouponParam discountParam = MarketingCouponBuilder.build(discountRequest("8.50"), new Date());
            couponWriter.write(discountParam);

            long discountId = discountParam.getId();
            assertTrue(discountId > 0, "写口成功后 id 必须有值（insert 的 selectKey 回填）");
            String storedDiscount = queryScalar("SELECT CAST(discount AS CHAR) FROM sms_coupon WHERE id = " + discountId);
            assertEquals("8.50", storedDiscount, "🔴 折扣必须真落进 discount 列");
            assertEquals("1", queryScalar("SELECT amount IS NULL FROM sms_coupon WHERE id = " + discountId),
                    "🔴 折扣券的 amount 必须是 NULL（两类券各占一列）");
            assertEquals("0", queryScalar("SELECT CAST(use_type AS CHAR) FROM sms_coupon WHERE id = " + discountId));
            assertEquals("0", queryScalar("SELECT CAST(type AS CHAR) FROM sms_coupon WHERE id = " + discountId),
                    "⛔ 折扣不许变成 type=1（会员赠券）");

            // ② 阳性对照：同一条链路上满减券照旧（amount 落值、discount 保持 NULL）
            SmsCouponParam amountParam = MarketingCouponBuilder.build(amountRequest("50"), new Date());
            couponWriter.write(amountParam);

            long amountId = amountParam.getId();
            assertEquals("50.00", queryScalar("SELECT CAST(amount AS CHAR) FROM sms_coupon WHERE id = " + amountId));
            assertEquals("1", queryScalar("SELECT discount IS NULL FROM sms_coupon WHERE id = " + amountId),
                    "满减券的 discount 必须保持 NULL（⛔ 不许两列都写）");

            // ③ 🔴 批156：**后台表单那条链**（couponService.create 直调 = SmsCouponController 走的方法）
            //    列在时也要能落折扣 —— 改前它走固定列清单 insert，折扣会**静默丢掉**
            SmsCouponParam manual = manualDiscountParam("9.00");
            assertEquals(1, couponService.create(manual), "后台手工建券应当成功（影响行数 1）");
            long manualId = manual.getId();
            assertTrue(manualId > 0, "insert 的 selectKey 必须回填 id");
            assertEquals("9.00", queryScalar("SELECT CAST(discount AS CHAR) FROM sms_coupon WHERE id = " + manualId),
                    "🔴 后台手工建的折扣券也必须真落进 discount 列（改前这里恒 NULL = 静默丢折扣）");
            assertEquals("1", queryScalar("SELECT amount IS NULL FROM sms_coupon WHERE id = " + manualId),
                    "手工折扣券的 amount 必须留 NULL");

            // ④ 🔴 批158：后台读口的**守卫式回显** —— 改前这一列既不在 Base_Column_List、也没进 getItem 的
            //    resultMap ⇒ 后台根本看不见"这张券是折扣券"（读回来是 amount=NULL、discount=NULL 的怪券），
            //    而那正是 ⑤ 那个静默算错钱的前提之一
            SmsCouponParam detail = couponService.getItem(manualId);
            assertEquals("9.00", detail.getDiscount().toPlainString(),
                    "🔴 迁移后 getItem 必须把折扣带回来（改前恒 NULL = 后台看不见折扣券）");
            assertNull(detail.getAmount(), "回显不许顺手把 amount 也填上（两类券各占一列）");
            SmsCoupon listed = null;
            for (SmsCoupon c : couponService.list(IT_NAME_PREFIX, null, 10, 1)) {
                if (manualId == c.getId()) {
                    listed = c;
                }
            }
            assertNotNull(listed, "前置：后台列表里必须看得见那张夹具券");
            assertEquals("9.00", listed.getDiscount().toPlainString(), "🔴 列表也要回显折扣（后台列表才是运营看的地方）");

            // ⑤ 🔴 批158 的缺陷本体（活体）：今天的后台表单**不携带** discount ⇒ 提交回来就是
            //    「amount=50, discount=null」，而库里现值是折扣券 ⇒ 改前 updateByPrimaryKey 无条件把 amount 写进去、
            //    discount 原样留着 = 两条腿并存；钱路 couponBenefit 优先认 discount ⇒ 界面显示"减 50"、实际按九折算，
            //    不报任何错。现在必须在 update **之前**拒，且库里一格都不许多。
            SmsCouponParam conversion = couponService.getItem(manualId);
            conversion.setDiscount(null); // ← 照今日表单的形状：这一格它压根不送
            conversion.setAmount(new BigDecimal("50"));
            IllegalStateException e3 = assertThrows(IllegalStateException.class,
                    () -> couponService.update(manualId, conversion));
            assertTrue(e3.getMessage().contains("已经在按折扣算钱"),
                    "拒要说清抵扣金额为什么不会生效，实得：" + e3.getMessage());
            assertEquals("9.00", queryScalar("SELECT CAST(discount AS CHAR) FROM sms_coupon WHERE id = " + manualId),
                    "被拒之后折扣不许被动");
            assertEquals("1", queryScalar("SELECT amount IS NULL FROM sms_coupon WHERE id = " + manualId),
                    "🔴 被拒之后 amount 必须仍是 NULL（拒在 update 之前，⛔ 不许留下改了一半的券）");

            // ⑥ 阳性对照：**同一张折扣券**只是改名字（表单没填抵扣金额）⇒ 必须放行，而且放行时折扣一格都不许被清
            //    （静默清 = 运营改一次名字就把一张八五折券变成了满减券，那是另一个方向的同款错钱）
            SmsCouponParam rename = couponService.getItem(manualId);
            rename.setAmount(null);
            rename.setDiscount(null);
            rename.setName(IT_NAME_PREFIX + "改名");
            assertEquals(1, couponService.update(manualId, rename), "改名字这种编辑不许被拦");
            assertEquals("9.00", queryScalar("SELECT CAST(discount AS CHAR) FROM sms_coupon WHERE id = " + manualId),
                    "🔴 放行也不许把折扣清掉（批156 那句「本批不做清空折扣」的口径守住）");
            assertEquals(IT_NAME_PREFIX + "改名", queryScalar("SELECT name FROM sms_coupon WHERE id = " + manualId),
                    "改名本身要真生效（否则这条阳性对照是恒真的）");

            assertEquals(3, itCouponCount(), "三发都应落库：AI 折扣 1 + 满减 1 + 后台手工折扣 1（改名不新增）");
        } finally {
            deleteItCoupons();
            if (added && discountColumnCount() == 1) {
                // 收尾把列撤掉 ⇒ 本类回到「未迁移」形态，不给别的 IT 类留一个半迁移的库
                execute("ALTER TABLE sms_coupon DROP COLUMN discount");
            }
        }
    }
}
