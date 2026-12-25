package com.dev.mall.portal.marketing.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.portal.marketing.dao.PortalCouponDao;
import com.dev.mall.portal.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.portal.marketing.dao.SmsCouponHistoryDao;
import com.dev.mall.portal.order.dto.CartPromotionItem;
import com.dev.mall.portal.marketing.dto.SmsCouponDiscountRow;
import com.dev.mall.portal.marketing.dto.SmsCouponHistoryDetail;
import com.dev.mall.portal.marketing.service.UmsMemberCouponService;
import com.dev.mall.portal.member.service.UmsMemberService;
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
 * 会员优惠券的领取、历史查询与结算可用性判断。
 *
 * <p>领取名额靠数据库原子扣减保证并发正确；折扣券的折扣字段在读取时按需回填。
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
    /** 当前会员领取一张优惠券。 */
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

    /** 当前会员的券领取历史，可按使用状态过滤。 */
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
     * 折扣券读取时按需回填：把 {@code sms_coupon.discount} 列的值填进明细里的每张券。
     * 探测与回填只有 {@link #fillCouponsDiscount} 一份实现，本方法只负责从明细里把券取出来。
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
     * 把 {@code sms_coupon.discount} 列的折扣值回填进券对象列表（全项目唯一的回填实现）。
     *
     * <p>为什么不在 SQL 层补：{@code discount} 列既不在 {@code SmsCouponMapper.Base_Column_List}
     * 也没进 {@code BaseResultMap}——这两处每次券查询都会执行，直接加进通用列清单的话，
     * 在尚未加列的旧库上每一次券查询都会报 {@code Unknown column}。因此只能先探列
     * （查 {@code information_schema}，不引用该列本身），确认列存在才按 id 批量查询并回填。
     *
     * <p>必须回填的原因：折扣券在 {@code sms_coupon} 上 {@code amount} 恒为 NULL，
     * 前端只读 {@code amount} 就会把一张八五折券显示成"0 元券"。
     *
     * <p>未加列的旧库上行为与历史版本完全一致：探列返回 0 就一次都不引用该列；空列表连探列都不发生。
     */
    private void fillCouponsDiscount(List<SmsCoupon> coupons) {
        List<SmsCoupon> withId = new ArrayList<>();
        for (SmsCoupon coupon : coupons) {
            if (coupon != null && coupon.getId() != null) {
                withId.add(coupon);
            }
        }
        // 空列表 / 全部缺 id 时连探列都不发生；旧库探列结果为 0 时一次都不引用该列，保持历史行为不变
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
     * 判定券是否未过期；券模板没填 {@code end_time} 时按"不过期"处理。
     *
     * <p>{@code sms_coupon.end_time} 允许为 NULL，领取侧的有效期判定也容得下 {@code end_time IS NULL}：
     * 一张"没有截止日"的券能正常领到手。若直接写 {@code now.before(endTime)}，这些券会在结算页
     * 抛空指针、使整个列表请求失败，所以 null 必须在这里放行。
     */
    public static boolean notExpired(Date endTime, Date now) {
        return endTime == null || now.before(endTime);
    }

    /** 结算页：把购物车商品与会员每张券逐一比对，type=1 返回可用券、其余返回不可用券。 */
    @Override
    public List<SmsCouponHistoryDetail> listCart(List<CartPromotionItem> cartItemList, Integer type) {
        UmsMember currentMember = memberService.getCurrentMember();
        Date now = new Date();
        //获取该用户所有优惠券
        List<SmsCouponHistoryDetail> allList = couponHistoryDao.getDetailList(currentMember.getId());
        // 折扣值在 sms_coupon.discount 列上，购物车的券列表也要看得见它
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
                // use_type 为 0/1/2 之外的值（含 NULL，历史数据或人工改库都可能造出）：
                // 不处理的话券会在"可用/不可用"两个列表里都消失（不是"不可用"，是"不存在"）。
                // 统一归入"不可用"：看得见、点不动。不能默认当 0（全场通用）处理，那会把券的适用范围悄悄放宽。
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
     * 判断购物车金额够不够券的使用门槛。
     *
     * <p>必须用 {@link BigDecimal#compareTo} 比较：老写法 {@code totalAmount.subtract(minPoint).intValue() >= 0}
     * 里的 {@code intValue()} 是向零截断，{@code 0.50 − 1.00 = -0.50} 会被截成 {@code 0} 而判成够格；
     * 误判面是所有"差不足 1 元"的订单，与门槛是否带小数无关。
     *
     * <p>{@code minPoint} 为 null 视作"没设门槛"放行。这是一层防御：后台建券漏填真的会落 NULL，
     * 而对 null 做减法会抛空指针、让整个结算页失败，比"多放行一张券"严重得多。
     */
    private boolean reachesMinPoint(BigDecimal totalAmount, BigDecimal minPoint) {
        if (minPoint == null) {
            return true;
        }
        return totalAmount.compareTo(minPoint) >= 0;
    }

    /** 商品详情页可领券列表：指定商品券 + 商品分类券 + 全场通用券，均限当前有效期内。 */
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
        // 商品不存在/已删时直接取分类会抛空指针、让整个请求 500；
        // 拿不到商品就只跳过"分类券"这一支，商品关联券（上面那支）与后续流程照常。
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
        // selectByExample 走 Base_Column_List（不含 discount），不回填的话折扣券在这一页会显示成"0 元券"
        fillCouponsDiscount(coupons);
        return coupons;
    }

    /** 当前会员的券列表（"我的优惠券"），按使用状态过滤。 */
    @Override
    public List<SmsCoupon> list(Integer useStatus) {
        UmsMember member = memberService.getCurrentMember();
        // 这里刻意不做回填：getCouponList 是 `SELECT c.*`，MyBatis 默认 autoMappingBehavior=PARTIAL
        // 会把 resultMap 里未显式映射的列自动映射进 SmsCoupon.discount，加过列的库里这一格本来就带得回来；
        // 再调 fillCouponsDiscount 只是每次查询多两条 SQL，行为一字不变。
        // 真正缺这一格的只有 listByProduct（走 Base_Column_List，SQL 里压根没这列）与 getDetailList（显式列清单）两条。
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
