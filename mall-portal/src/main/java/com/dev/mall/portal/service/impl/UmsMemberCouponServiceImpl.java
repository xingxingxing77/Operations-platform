package com.dev.mall.portal.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.portal.dao.PortalCouponDao;
import com.dev.mall.portal.dao.SmsCouponDiscountDao;
import com.dev.mall.portal.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.domain.CartPromotionItem;
import com.dev.mall.portal.domain.SmsCouponDiscountRow;
import com.dev.mall.portal.domain.SmsCouponHistoryDetail;
import com.dev.mall.portal.service.UmsMemberCouponService;
import com.dev.mall.portal.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 会员优惠券管理Service实现类
 */
@Service
public class UmsMemberCouponServiceImpl implements UmsMemberCouponService {
    private static final SecureRandom COUPON_CODE_RANDOM = new SecureRandom();
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private SmsCouponMapper couponMapper;
    @Autowired
    private SmsCouponHistoryMapper couponHistoryMapper;
    @Autowired
    private SmsCouponHistoryDao couponHistoryDao;
    @Autowired
    private PortalCouponDao couponDao;
    @Autowired
    private SmsCouponProductRelationMapper couponProductRelationMapper;
    @Autowired
    private SmsCouponProductCategoryRelationMapper couponProductCategoryRelationMapper;
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private SmsCouponDiscountDao smsCouponDiscountDao;
    @Override
    @Transactional
    public void add(Long couponId) {
        UmsMember currentMember = memberService.getCurrentMember();
        //获取优惠券信息，判断数量
        SmsCoupon coupon = couponMapper.selectByPrimaryKey(couponId);
        if(coupon==null){
            Asserts.fail("优惠券不存在");
        }
        if(coupon.getCount()==null || coupon.getCount()<=0){
            Asserts.fail("优惠券已经领完了");
        }
        Date now = new Date();
        if(coupon.getEnableTime()!=null && now.before(coupon.getEnableTime())){
            Asserts.fail("优惠券还没到领取时间");
        }
        //限领张数不在这里查：countByExample 判的是同请求快照，并发下两人都能查到 0 张，
        //真正的闸门是下面那条 INSERT ... SELECT（见 insertHistoryIfQuotaLeft）
        //名额由数据库原子扣减：上面的 count 检查在并发下只是参考，0 行即被别人抢走
        if (couponDao.decreaseCount(couponId) == 0) {
            Asserts.fail("优惠券已经领完或不在领取时间范围内");
        }
        //限领张数与领取记录在同一条 INSERT ... SELECT 里完成，避免「两人并发各查到 count=0 而都领到」
        if (couponDao.insertHistoryIfQuotaLeft(couponId, currentMember.getId(),
                generateCouponCode(currentMember.getId()), currentMember.getNickname(), coupon.getPerLimit()) == 0) {
            Asserts.fail("您已经领取过该优惠券");
        }
    }

    /**
     * 16位优惠码生成：时间戳后8位+4位随机数+用户id后4位
     */
    private String generateCouponCode(Long memberId) {
        StringBuilder sb = new StringBuilder();
        Long currentTimeMillis = System.currentTimeMillis();
        String timeMillisStr = currentTimeMillis.toString();
        sb.append(timeMillisStr.substring(timeMillisStr.length() - 8));
        for (int i = 0; i < 4; i++) {
            sb.append(COUPON_CODE_RANDOM.nextInt(10));
        }
        String memberIdStr = memberId.toString();
        if (memberIdStr.length() <= 4) {
            sb.append(String.format("%04d", memberId));
        } else {
            sb.append(memberIdStr.substring(memberIdStr.length()-4));
        }
        return sb.toString();
    }

    @Override
    public List<SmsCouponHistory> listHistory(Integer useStatus) {
        UmsMember currentMember = memberService.getCurrentMember();
        SmsCouponHistoryExample couponHistoryExample=new SmsCouponHistoryExample();
        SmsCouponHistoryExample.Criteria criteria = couponHistoryExample.createCriteria();
        criteria.andMemberIdEqualTo(currentMember.getId());
        if(useStatus!=null){
            criteria.andUseStatusEqualTo(useStatus);
        }
        return couponHistoryMapper.selectByExample(couponHistoryExample);
    }

    /**
     * 批154 · 折扣券的**读侧**（守卫式）：把 {@code sms_coupon.discount} 填进每张券里，钱路才看得见折扣。
     * 🔴 批161：探测与填充那套只留 {@link #fillCouponsDiscount} 一份实现，本方法只负责从明细里把券取出来
     * （C 端一共**三条**券读口要看得见折扣，两份并存的探列口径迟早漂）。
     */
    private void fillDiscounts(List<SmsCouponHistoryDetail> details) {
        if (CollUtil.isEmpty(details)) {
            return;
        }
        List<SmsCoupon> coupons = new ArrayList<>();
        for (SmsCouponHistoryDetail detail : details) {
            if (detail.getCoupon() != null) {
                coupons.add(detail.getCoupon());
            }
        }
        fillCouponsDiscount(coupons);
    }

    /**
     * 批161 · 券对象列表的折扣**守卫式回显**（唯一落点；配方 = 批154 + 批158 admin 那侧同一形状）。
     *
     * <p>🔴 为什么不能在 SQL 层补：{@code discount} 既不在 {@code SmsCouponMapper.Base_Column_List}
     * 也没进 {@code BaseResultMap}（批152 刻意留的 —— 那两处**每次券查询都执行**，加进去 ⇒ 未迁移库上
     * 每一次券列表都 {@code Unknown column}）。⇒ 只能先探列（查 {@code information_schema}，不引用该列本身），
     * 列在才按 id 批取、再填回对象。
     *
     * <p>🔴 批161 补的是被漏掉的那两条读口：会员「我的券」{@code /member/coupon/list} 与商品详情「可领券」
     * {@code /member/coupon/listByProduct/{id}} —— 批154 只给了购物车那条，而钱路之外的**展示**同样要看得见折扣：
     * 折扣券在 {@code sms_coupon} 上 {@code amount} 恒为 NULL（批153 的不变量），⛔ 前端只读 {@code amount}
     * 就会把一张八五折券显示成"0 元券"。
     *
     * <p>⚠️ 未迁移库上老行为逐字不变：探列返回 0 就**一次都不引用**该列。空列表连探列都不发生。
     */
    private void fillCouponsDiscount(List<SmsCoupon> coupons) {
        List<SmsCoupon> withId = new ArrayList<>();
        for (SmsCoupon coupon : coupons) {
            if (coupon != null && coupon.getId() != null) {
                withId.add(coupon);
            }
        }
        // 🔴 这一格才是承重（M4 存活现证：前面再放一个 CollUtil.isEmpty 早退是死代码，摘掉它判据照样红 ⇒ 已删）：
        //     空表 / 全空 id ⇒ 连探列都不发生；未迁移库（探列=0）⇒ ⛔ 一次都不引用该列
        if (withId.isEmpty() || smsCouponDiscountDao.countDiscountColumn() == 0) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (SmsCoupon coupon : withId) {
            ids.add(coupon.getId());
        }
        Map<Long, BigDecimal> discountById = new HashMap<>();
        for (SmsCouponDiscountRow row : smsCouponDiscountDao.selectDiscounts(ids)) {
            discountById.put(row.getCouponId(), row.getDiscount());
        }
        for (SmsCoupon coupon : withId) {
            coupon.setDiscount(discountById.get(coupon.getId()));
        }
    }

    /**
     * 批338 · 券模板没填 {@code end_time} 就按「不过期」处理。
     *
     * <p>改前三档 {@code use_type} 分支都写 {@code now.before(endTime)}，而 {@code sms_coupon.end_time} 是
     * {@code datetime NULL DEFAULT NULL}（{@code document/sql/mall.sql:1789}），领取侧那句 SQL 也明确容得下
     * {@code end_time IS NULL}（{@code dao/PortalCouponDao.xml:14} 的有效期判定）⇒ 一张「没有截止日」的券
     * 能正常领到手，却在结算页把整个列表打成 500。
     *
     * <p>⚠️ 现库读数（2026-10-13 18:0x，本机 {@code cm-mysql}/mall）：{@code end_time IS NULL} 目前 **0 行** ⇒ 潜在形状。
     */
    static boolean notExpired(Date endTime, Date now) {
        return endTime == null || now.before(endTime);
    }

    @Override
    public List<SmsCouponHistoryDetail> listCart(List<CartPromotionItem> cartItemList, Integer type) {
        UmsMember currentMember = memberService.getCurrentMember();
        Date now = new Date();
        //获取该用户所有优惠券
        List<SmsCouponHistoryDetail> allList = couponHistoryDao.getDetailList(currentMember.getId());
        // 批154：折扣券的**读侧**（守卫式）—— 折扣值在 sms_coupon.discount 上，钱路要从这里看见它
        fillDiscounts(allList);
        //根据优惠券使用类型来判断优惠券是否可用
        List<SmsCouponHistoryDetail> enableList = new ArrayList<>();
        List<SmsCouponHistoryDetail> disableList = new ArrayList<>();
        for (SmsCouponHistoryDetail couponHistoryDetail : allList) {
            Integer useType = couponHistoryDetail.getCoupon().getUseType();
            BigDecimal minPoint = couponHistoryDetail.getCoupon().getMinPoint();
            Date endTime = couponHistoryDetail.getCoupon().getEndTime();
            if(Integer.valueOf(0).equals(useType)){
                //0->全场通用
                //判断是否满足优惠起点
                //计算购物车商品的总价
                BigDecimal totalAmount = calcTotalAmount(cartItemList);
                if(notExpired(endTime, now)&&reachesMinPoint(totalAmount,minPoint)){
                    enableList.add(couponHistoryDetail);
                }else{
                    disableList.add(couponHistoryDetail);
                }
            }else if(Integer.valueOf(1).equals(useType)){
                //1->指定分类
                //计算指定分类商品的总价
                List<Long> productCategoryIds = new ArrayList<>();
                for (SmsCouponProductCategoryRelation categoryRelation : couponHistoryDetail.getCategoryRelationList()) {
                    productCategoryIds.add(categoryRelation.getProductCategoryId());
                }
                BigDecimal totalAmount = calcTotalAmountByproductCategoryId(cartItemList,productCategoryIds);
                if(notExpired(endTime, now)&&totalAmount.compareTo(BigDecimal.ZERO)>0&&reachesMinPoint(totalAmount,minPoint)){
                    enableList.add(couponHistoryDetail);
                }else{
                    disableList.add(couponHistoryDetail);
                }
            }else if(Integer.valueOf(2).equals(useType)){
                //2->指定商品
                //计算指定商品的总价
                List<Long> productIds = new ArrayList<>();
                for (SmsCouponProductRelation productRelation : couponHistoryDetail.getProductRelationList()) {
                    productIds.add(productRelation.getProductId());
                }
                BigDecimal totalAmount = calcTotalAmountByProductId(cartItemList,productIds);
                if(notExpired(endTime, now)&&totalAmount.compareTo(BigDecimal.ZERO)>0&&reachesMinPoint(totalAmount,minPoint)){
                    enableList.add(couponHistoryDetail);
                }else{
                    disableList.add(couponHistoryDetail);
                }
            }else{
                // 批345（E 段复核）：use_type 是 0/1/2 之外的值（含 NULL —— 历史行/DBA 直改都可能造出）
                // 改前落到"两个列表都不收"的分支外 ⇒ 券在结算页两个 tab 都消失（不是"不可用"，是"不存在"）。
                // 统一归"不可用"档：看得见、点不动，由运营去修那张券 —— ⛔ 不猜成 0（全场通用会把券的范围悄悄放宽）。
                disableList.add(couponHistoryDetail);
            }
        }
        if(type.equals(1)){
            return enableList;
        }else{
            return disableList;
        }
    }

    /**
     * P-30：这一车的金额够不够券的使用门槛。
     *
     * <p>🔴 老写法是 {@code totalAmount.subtract(minPoint).intValue() >= 0}。{@code intValue()} 是**向零截断**，
     * 不是四舍五入也不是比较：{@code 0.50 − 1.00 = -0.50} 被截成 {@code 0} ⇒ 判成够格。
     * 所以误判面不是"门槛带小数的那几张券"，而是**任何券的门槛下方不足 1 元那一整段**（现网 6 张券门槛全是整数，一样中招）。
     * 现在用 {@link BigDecimal#compareTo} 逐值比。
     *
     * <p>⚪ {@code minPoint} 为 null 当作"没设门槛"放行：现网 6 张券全非 NULL，这一支是防御 ——
     * 但后台建券时漏填是真的会落 NULL（本仓踩过 {@code publishCount}/{@code enableTime} 静默落 NULL 那次），
     * 而老写法在 null 上是 {@code subtract(null)} 的 NPE ⇒ 整个结算页 500，那比"多放行一张"严重。
     */
    private boolean reachesMinPoint(BigDecimal totalAmount, BigDecimal minPoint) {
        if (minPoint == null) {
            return true;
        }
        return totalAmount.compareTo(minPoint) >= 0;
    }

    @Override
    public List<SmsCoupon> listByProduct(Long productId) {
        List<Long> allCouponIds = new ArrayList<>();
        //获取指定商品优惠券
        SmsCouponProductRelationExample cprExample = new SmsCouponProductRelationExample();
        cprExample.createCriteria().andProductIdEqualTo(productId);
        List<SmsCouponProductRelation> cprList = couponProductRelationMapper.selectByExample(cprExample);
        if(CollUtil.isNotEmpty(cprList)){
            List<Long> couponIds = cprList.stream().map(SmsCouponProductRelation::getCouponId).collect(Collectors.toList());
            allCouponIds.addAll(couponIds);
        }
        //获取指定分类优惠券
        PmsProduct product = productMapper.selectByPrimaryKey(productId);
        // 🔴 批115（审查修复）：商品不存在/已删时改前下一行 product.getProductCategoryId() 裸 NPE
        //（GET /member/coupon/listByProduct/{不存在id} ⇒ HTTP 500）⇒ 拿不到商品就只跳过「分类券」这一支，
        // 商品关联券（上面那支）与后续流程照常。
        if (product != null) {
            SmsCouponProductCategoryRelationExample cpcrExample = new SmsCouponProductCategoryRelationExample();
            cpcrExample.createCriteria().andProductCategoryIdEqualTo(product.getProductCategoryId());
            List<SmsCouponProductCategoryRelation> cpcrList = couponProductCategoryRelationMapper.selectByExample(cpcrExample);
            if(CollUtil.isNotEmpty(cpcrList)){
                List<Long> couponIds = cpcrList.stream().map(SmsCouponProductCategoryRelation::getCouponId).collect(Collectors.toList());
                allCouponIds.addAll(couponIds);
            }
        }
        if(CollUtil.isEmpty(allCouponIds)){
            return new ArrayList<>();
        }
        //所有优惠券
        SmsCouponExample couponExample = new SmsCouponExample();
        couponExample.createCriteria().andEndTimeGreaterThan(new Date())
                .andStartTimeLessThan(new Date())
                .andUseTypeEqualTo(0);
        couponExample.or(couponExample.createCriteria()
                .andEndTimeGreaterThan(new Date())
                .andStartTimeLessThan(new Date())
                .andUseTypeNotEqualTo(0)
                .andIdIn(allCouponIds));
        List<SmsCoupon> coupons = couponMapper.selectByExample(couponExample);
        // 🔴 批161：商品详情页「可领券」同理 —— selectByExample 走 Base_Column_List（不含 discount）⇒ 改前恒 NULL，
        //     而折扣券的 amount 本来就是 NULL（批153 的不变量）⇒ 顾客在这一页看到的是"0 元券"
        fillCouponsDiscount(coupons);
        return coupons;
    }

    @Override
    public List<SmsCoupon> list(Integer useStatus) {
        UmsMember member = memberService.getCurrentMember();
        // 🔴 批161 原判据「这条也要回显」被自家变异台**推翻**了：getCouponList 是 `SELECT c.*`，
        //     而 MyBatis 默认 autoMappingBehavior=PARTIAL ⇒ resultMap 里没显式映射的列会**自动映射**进
        //     SmsCoupon.discount ⇒ 迁移库里这一格本来就带得回来（IT 摘掉 fillCouponsDiscount 仍 2/2 绿 = 现证）。
        //     ⇒ 这里⛔ 不加守卫式回显：加了就是**每次查我的券多两条 SQL 而行为一字不变**（M1 存活那一发换来的结论）。
        //     真缺这一格的只有 listByProduct（走 Base_Column_List，SQL 里压根没这列）与 getDetailList（显式列清单）两条。
        return couponHistoryDao.getCouponList(member.getId(), useStatus);
    }

    private BigDecimal calcTotalAmount(List<CartPromotionItem> cartItemList) {
        BigDecimal total = new BigDecimal("0");
        for (CartPromotionItem item : cartItemList) {
            BigDecimal realPrice = item.getPrice().subtract(item.getReduceAmount());
            total=total.add(realPrice.multiply(new BigDecimal(item.getQuantity())));
        }
        return total;
    }

    private BigDecimal calcTotalAmountByproductCategoryId(List<CartPromotionItem> cartItemList,List<Long> productCategoryIds) {
        BigDecimal total = new BigDecimal("0");
        for (CartPromotionItem item : cartItemList) {
            if(productCategoryIds.contains(item.getProductCategoryId())){
                BigDecimal realPrice = item.getPrice().subtract(item.getReduceAmount());
                total=total.add(realPrice.multiply(new BigDecimal(item.getQuantity())));
            }
        }
        return total;
    }

    private BigDecimal calcTotalAmountByProductId(List<CartPromotionItem> cartItemList,List<Long> productIds) {
        BigDecimal total = new BigDecimal("0");
        for (CartPromotionItem item : cartItemList) {
            if(productIds.contains(item.getProductId())){
                BigDecimal realPrice = item.getPrice().subtract(item.getReduceAmount());
                total=total.add(realPrice.multiply(new BigDecimal(item.getQuantity())));
            }
        }
        return total;
    }

}
