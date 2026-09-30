package com.dev.mall.component;

import com.dev.mall.dto.AiMarketingConfirmRequest;
import com.dev.mall.dto.SmsCouponParam;

import java.math.BigDecimal;
import java.util.Date;
import java.util.regex.Pattern;

/**
 * A6.2 营销建议 → 优惠券的**服务端重建**（批77-4）。
 *
 * <p>🔴 存在的理由：AI 只出**建议**，落库必须由服务端说了算 —— 请求体来自浏览器，
 * 每一项都重校验（界与 mall-ai 的 {@code parse_proposal} 同一套，Java 侧是**权威**），
 * 然后由本类**自己拼** {@code SmsCouponParam}，⛔ 不把请求体当券直接插。
 *
 * <p>🔴 **本类只支持"满减 + 全场通用"**，另两种形状**明确拒**而不是错映射：
 * <ul>
 *   <li>{@code discountKind=1}（折扣）：{@code sms_coupon} **没有折扣语义** ——
 *       {@code OmsPortalOrderServiceImpl.calcPerCouponAmount} 拿 {@code amount} 按比例分摊，
 *       那是满减；而 {@code sms_coupon.type} 是**券的种类**（0 全场赠券/1 会员赠券/2 购物赠券/3 注册赠券），
 *       ⛔ 把"折扣"写成 {@code type=1} 会静默建出一张**会员赠券**（`app/chains/marketing.py` 里那条
 *       "与 sms_coupon.type 同义"的注释是误读，批77-4 已就地更正）。</li>
 *   <li>{@code scopeProductId}（限定商品）：要写 {@code sms_coupon_product_relation}，
 *       本版不做 ⇒ 拒，让运营去后台直接建。</li>
 * </ul>
 *
 * <p>🔴 **不许漏填 {@code publishCount} / {@code enableTime}**：那两个字段漏了会**静默落 NULL**
 * （本仓踩过那次，见 {@code UmsMemberCouponServiceImpl:174} 的记载），所以本类**显式**写死。
 * {@code enable_time} 的语义是"这个时间之后才能领"（{@code PortalCouponDao.xml:12}），
 * 这里取 {@code now} = 与 {@code start_time} 同刻，建完即可领。
 */
public final class MarketingCouponBuilder {

    /** 建议形态：满减（用 {@code amount}）/ 折扣（用 {@code percent}）。⚠️ 与 {@code sms_coupon.type} **无关**。 */
    public static final int KIND_AMOUNT = 0;
    public static final int KIND_PERCENT = 1;

    /** 券的种类：0 -> 全场赠券（{@code sms_coupon.type} 的取值域，AI 营销券都落这一档）。 */
    private static final int COUPON_TYPE_ALL_GIFT = 0;
    /** 使用类型：0 -> 全场通用。 */
    private static final int USE_TYPE_ALL = 0;
    /** 使用平台：0 -> 全部。 */
    private static final int PLATFORM_ALL = 0;
    /** 每人限领：建议里没有这一项 ⇒ 服务端定 1（⛔ 不留给 NULL 变成"不限领"）。 */
    private static final int PER_LIMIT = 1;

    private static final int NAME_MAX = 32;
    private static final BigDecimal AMOUNT_MIN = new BigDecimal("1");
    private static final BigDecimal AMOUNT_MAX = new BigDecimal("10000");
    private static final BigDecimal MIN_POINT_MIN = BigDecimal.ZERO;
    private static final BigDecimal MIN_POINT_MAX = new BigDecimal("1000000");
    private static final int DAYS_MIN = 1;
    private static final int DAYS_MAX = 365;
    private static final int PUBLISH_MIN = 1;
    private static final int PUBLISH_MAX = 1_000_000;
    private static final long MILLIS_PER_DAY = 24L * 60 * 60 * 1000;

    /** 券名白名单字符集（与 mall-ai 的 `NAME_SAFE` 同一套；展示串，⛔ 不给它塞 free-form 文本）。 */
    private static final Pattern NAME_UNSAFE = Pattern.compile("[^0-9A-Za-z\\u4e00-\\u9fa5_\\-（）() ]");

    /** 落库备注**由服务端写死**：⛔ `rationale`（模型给的理由）不许进任何落库字段。 */
    private static final String NOTE = "AI 营销建议（运营确认后落库）";

    private MarketingCouponBuilder() {
    }

    /**
     * 重校验并重建券参数。不合规一律抛 {@link IllegalArgumentException}（中文原因直接对运营可见）。
     *
     * @param now 服务端"现在" —— 时间窗**由服务端算**（{@code [now, now + days]}），
     *            ⛔ 不用建议里的任何日期（模型只给天数，就是为了不让它编日期）
     */
    public static SmsCouponParam build(AiMarketingConfirmRequest request, Date now) {
        if (request == null) {
            throw new IllegalArgumentException("请求体为空");
        }
        if (now == null) {
            throw new IllegalArgumentException("服务端时间缺失");
        }
        String name = safeName(request.name());

        Integer kind = request.discountKind();
        if (kind == null) {
            throw new IllegalArgumentException("discountKind 必填");
        }
        if (kind == KIND_PERCENT) {
            throw new IllegalArgumentException(
                    "本版只支持满减券（discountKind=0）：券表没有折扣语义，折扣券请在后台直接建");
        }
        if (kind != KIND_AMOUNT) {
            throw new IllegalArgumentException("discountKind 只能是 0（满减）或 1（折扣）");
        }
        requireRange(request.amount(), AMOUNT_MIN, AMOUNT_MAX, "amount（满减金额）");
        BigDecimal minPoint = request.minPoint() == null ? BigDecimal.ZERO : request.minPoint();
        requireRange(minPoint, MIN_POINT_MIN, MIN_POINT_MAX, "minPoint（使用门槛）");
        requireRange(request.days(), DAYS_MIN, DAYS_MAX, "days（有效天数）");
        requireRange(request.publishCount(), PUBLISH_MIN, PUBLISH_MAX, "publishCount（发行数量）");
        if (request.scopeProductId() != null) {
            throw new IllegalArgumentException("本版只支持全场通用券（scopeProductId 需留空），限定商品的券请在后台直接建");
        }

        SmsCouponParam param = new SmsCouponParam();
        param.setName(name);
        param.setType(COUPON_TYPE_ALL_GIFT);
        param.setPlatform(PLATFORM_ALL);
        param.setAmount(request.amount());
        param.setMinPoint(minPoint);
        param.setUseType(USE_TYPE_ALL);
        param.setPerLimit(PER_LIMIT);
        param.setPublishCount(request.publishCount());
        param.setCount(request.publishCount());
        param.setUseCount(0);
        param.setReceiveCount(0);
        param.setStartTime(now);
        param.setEndTime(new Date(now.getTime() + request.days() * MILLIS_PER_DAY));
        param.setEnableTime(now);
        param.setNote(NOTE);
        return param;
    }

    /** 券名：先削掉非白名单字符、再截到 32；削完为空 ⇒ 拒（⛔ 不给它落一个空名字）。 */
    private static String safeName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("name（券名）必填");
        }
        String cleaned = NAME_UNSAFE.matcher(raw).replaceAll("").trim();
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException("name（券名）不能为空或只含非法字符");
        }
        return cleaned.length() > NAME_MAX ? cleaned.substring(0, NAME_MAX) : cleaned;
    }

    private static void requireRange(BigDecimal value, BigDecimal min, BigDecimal max, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " 必填");
        }
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException(field + " 必须在 " + min.toPlainString() + " ~ " + max.toPlainString() + " 之间");
        }
    }

    private static void requireRange(Integer value, int min, int max, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + " 必填");
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " 必须在 " + min + " ~ " + max + " 之间");
        }
    }
}
