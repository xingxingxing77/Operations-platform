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
import java.util.List;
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
     *
     * <p>🔴 为什么是"守卫式"而不是把 {@code c.discount} 加进 {@code getDetailList} 的列清单：那条 SQL
     * **无条件**执行，而这一列**不是所有库都有**（变更单 §2 的 DDL 只在云机 dev 库执行过）⇒ 加进去等于
     * 未迁移库上每一次 {@code listCart} 都 {@code Unknown column}。这里先探列，列不在就**一次都不引用**它
     * （未迁移库上老行为逐字不变）。
     *
     * <p>成本：命中时多一条 {@code information_schema} 计数 + 一条按 id 的批查（券数量级 = 会员手上的券）。
     */
    private void fillDiscounts(List<SmsCouponHistoryDetail> details) {
        if (CollUtil.isEmpty(details)) {
            return;
        }
        if (smsCouponDiscountDao.countDiscountColumn() == 0) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (SmsCouponHistoryDetail detail : details) {
            if (detail.getCoupon() != null && detail.getCoupon().getId() != null) {
                ids.add(detail.getCoupon().getId());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        java.util.Map<Long, BigDecimal> discountById = new java.util.HashMap<>();
        for (SmsCouponDiscountRow row : smsCouponDiscountDao.selectDiscounts(ids)) {
            discountById.put(row.getCouponId(), row.getDiscount());
        }
        for (SmsCouponHistoryDetail detail : details) {
            if (detail.getCoupon() != null) {
                detail.getCoupon().setDiscount(discountById.get(detail.getCoupon().getId()));
            }
        }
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
                if(now.before(endTime)&&reachesMinPoint(totalAmount,minPoint)){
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
                if(now.before(endTime)&&totalAmount.compareTo(BigDecimal.ZERO)>0&&reachesMinPoint(totalAmount,minPoint)){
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
                if(now.before(endTime)&&totalAmount.compareTo(BigDecimal.ZERO)>0&&reachesMinPoint(totalAmount,minPoint)){
                    enableList.add(couponHistoryDetail);
                }else{
                    disableList.add(couponHistoryDetail);
                }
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
        return couponMapper.selectByExample(couponExample);
    }

    @Override
    public List<SmsCoupon> list(Integer useStatus) {
        UmsMember member = memberService.getCurrentMember();
        return couponHistoryDao.getCouponList(member.getId(),useStatus);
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
