package com.dev.mall.service.impl;

import com.dev.mall.component.SmsCouponDiscountWriter;
import com.github.pagehelper.PageHelper;
import com.dev.mall.dao.SmsCouponDao;
import com.dev.mall.dao.SmsCouponDiscountDao;
import com.dev.mall.dao.SmsCouponProductCategoryRelationDao;
import com.dev.mall.dao.SmsCouponProductRelationDao;
import com.dev.mall.dto.SmsCouponParam;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.*;
import com.dev.mall.service.SmsCouponService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 优惠券管理Service实现类
 */
@Service
public class SmsCouponServiceImpl implements SmsCouponService {
    @Autowired
    private SmsCouponMapper couponMapper;
    @Autowired
    private SmsCouponProductRelationMapper productRelationMapper;
    @Autowired
    private SmsCouponProductCategoryRelationMapper productCategoryRelationMapper;
    @Autowired
    private SmsCouponProductRelationDao productRelationDao;
    @Autowired
    private SmsCouponProductCategoryRelationDao productCategoryRelationDao;
    @Autowired
    private SmsCouponDao couponDao;
    /**
     * 批156：折扣券的**共享守卫**（先探列 → 建/改券 → 补写 discount）。
     * 🔴 放在这一层而不是各调用方：后台表单（{@code SmsCouponController.create/update}）与 AI 营销落库
     * （{@code AiMarketingCouponWriter}）**走的是同一个方法** ⇒ 一处修两条链。
     */
    @Autowired
    private SmsCouponDiscountWriter discountWriter;
    /**
     * 批158：读侧回显用的守卫式 DAO（写侧那一半在 {@link SmsCouponDiscountWriter} 里，⛔ 两处都不许直接引用
     * {@code discount} 列 —— 未迁移库上会 {@code Unknown column}，只有 {@code countDiscountColumn()} 探明之后才读）。
     */
    @Autowired
    private SmsCouponDiscountDao discountDao;
    /**
     * 批234 · P-41 写侧候选②：删券连带把名下「从未使用」的领取流水置失效（{@code use_status=2}，
     * schema 注释里的既有失效值；全仓没有第二处按行值写它 ⇒ 不撞语义）。
     */
    @Autowired
    private SmsCouponHistoryMapper historyMapper;

    @Override
    public int create(SmsCouponParam couponParam) {
        couponParam.setCount(couponParam.getPublishCount());
        couponParam.setUseCount(0);
        couponParam.setReceiveCount(0);
        // 🔴 批158：两条腿守卫排在最前（纯判断 ⇒ 未迁移库上一次 SQL 都不多发；建券的新行折扣恒 NULL，不问现值）
        discountWriter.assertSingleKind(null, couponParam.getAmount(), couponParam.getDiscount());
        // 🔴 批156：折扣券的前置守卫 —— 列不在就在 **insert 之前** 拒（零新增；@Transactional 在接口上）
        discountWriter.assertColumnReady(couponParam.getDiscount());
        //插入优惠券表
        int count = couponMapper.insert(couponParam);
        //插入优惠券和商品关系表
        if(couponParam.getUseType().equals(2)){
            for(SmsCouponProductRelation productRelation:couponParam.getProductRelationList()){
                productRelation.setCouponId(couponParam.getId());
            }
            productRelationDao.insertList(couponParam.getProductRelationList());
        }
        //插入优惠券和商品分类关系表
        if(couponParam.getUseType().equals(1)){
            for (SmsCouponProductCategoryRelation couponProductCategoryRelation : couponParam.getProductCategoryRelationList()) {
                couponProductCategoryRelation.setCouponId(couponParam.getId());
            }
            productCategoryRelationDao.insertList(couponParam.getProductCategoryRelationList());
        }
        // 🔴 批156：折扣**只能另写**（固定列清单的 insert 不含这一列）⇒ 写完之后补；失败即抛、由事务回滚
        discountWriter.applyAfterWrite(couponParam.getId(), couponParam.getDiscount());
        return count;
    }

    @Override
    public int delete(Long id) {
        //删除优惠券
        int count = couponMapper.deleteByPrimaryKey(id);
        //删除商品关联
        deleteProductRelation(id);
        //删除商品分类关联
        deleteProductCategoryRelation(id);
        // 批234 · P-41 候选②：券本体已删，它名下「从未使用」的领取流水就地置失效。
        // 🔴 只动 use_status=0 的行：use_status=1 连着 order_id/order_sn，是真实使用审计，删券不改写历史。
        // 🔴 放在三连删之后：若置失效失败，最坏退回「悬空行」形态，结算侧已由
        //    SmsCouponHistoryDao.getDetailList 的 c.id IS NOT NULL 挡住（批227），不会复活结算页 500。
        invalidateUnusedHistory(id);
        return count;
    }

    private void invalidateUnusedHistory(Long id) {
        SmsCouponHistory record = new SmsCouponHistory();
        record.setUseStatus(2);
        SmsCouponHistoryExample example = new SmsCouponHistoryExample();
        example.createCriteria().andCouponIdEqualTo(id).andUseStatusEqualTo(0);
        historyMapper.updateByExampleSelective(record, example);
    }

    private void deleteProductCategoryRelation(Long id) {
        SmsCouponProductCategoryRelationExample productCategoryRelationExample = new SmsCouponProductCategoryRelationExample();
        productCategoryRelationExample.createCriteria().andCouponIdEqualTo(id);
        productCategoryRelationMapper.deleteByExample(productCategoryRelationExample);
    }

    private void deleteProductRelation(Long id) {
        SmsCouponProductRelationExample productRelationExample = new SmsCouponProductRelationExample();
        productRelationExample.createCriteria().andCouponIdEqualTo(id);
        productRelationMapper.deleteByExample(productRelationExample);
    }

    @Override
    public int update(Long id, SmsCouponParam couponParam) {
        couponParam.setId(id);
        // 🔴 批158：库里这张券现值是折扣券、这次却填了抵扣金额 ⇒ 在 update 之前拒（⛔ 不许留下"两条腿"的券：
        //     updateByPrimaryKey 无条件写 amount，而批156 的补写只在传了折扣时才动 discount 列 ⇒ 改前会静默算错钱）
        discountWriter.assertSingleKind(id, couponParam.getAmount(), couponParam.getDiscount());
        // 🔴 批156：与 create 同一道守卫（后台把满减券改成折扣券时，列不在要**在建/改之前**拒）
        discountWriter.assertColumnReady(couponParam.getDiscount());
        int count =couponMapper.updateByPrimaryKey(couponParam);
        //删除后插入优惠券和商品关系表
        if(couponParam.getUseType().equals(2)){
            for(SmsCouponProductRelation productRelation:couponParam.getProductRelationList()){
                productRelation.setCouponId(couponParam.getId());
            }
            deleteProductRelation(id);
            productRelationDao.insertList(couponParam.getProductRelationList());
        }
        //删除后插入优惠券和商品分类关系表
        if(couponParam.getUseType().equals(1)){
            for (SmsCouponProductCategoryRelation couponProductCategoryRelation : couponParam.getProductCategoryRelationList()) {
                couponProductCategoryRelation.setCouponId(couponParam.getId());
            }
            deleteProductCategoryRelation(id);
            productCategoryRelationDao.insertList(couponParam.getProductCategoryRelationList());
        }
        // 🔴 批156：折扣补写（只在传了折扣时；⛔ 本批不做"清空折扣"那一支 —— 那要表单先有显式的"改为满减"语义）
        discountWriter.applyAfterWrite(id, couponParam.getDiscount());
        return count;
    }

    @Override
    public List<SmsCoupon> list(String name, Integer type, Integer pageSize, Integer pageNum) {
        SmsCouponExample example = new SmsCouponExample();
        SmsCouponExample.Criteria criteria = example.createCriteria();
        if(!StringUtils.isEmpty(name)){
            criteria.andNameLike("%"+name+"%");
        }
        if(type!=null){
            criteria.andTypeEqualTo(type);
        }
        PageHelper.startPage(pageNum,pageSize);
        List<SmsCoupon> coupons = couponMapper.selectByExample(example);
        // 🔴 批158：把 discount 守卫式填回 —— 这一列不在 Base_Column_List 里（未迁移形态安全，见变更单 §8.2），
        //     所以后台改前**根本看不见**这张券是不是折扣券
        fillDiscounts(coupons);
        return coupons;
    }

    @Override
    public SmsCouponParam getItem(Long id) {
        SmsCouponParam param = couponDao.getItem(id);
        // 🔴 批158：getItem 虽然 SELECT c.*，但 resultMap 是 extends BaseResultMap（没有 discount 那格映射）
        //     ⇒ 改前回不来这一列；编辑表单拿不到现值，就既显示不出折扣、也没法显式改回满减
        fillDiscounts(param == null ? null : Collections.singletonList(param));
        return param;
    }

    /**
     * 批158 · 后台券列表/详情的折扣**守卫式回显**（配方 = 批154 mall-portal 的 {@code fillDiscounts}）。
     *
     * <p>🔴 为什么不能把这一列加进 {@code Base_Column_List} 或 {@code getItem} 的 resultMap：那两处是
     * **每一次券查询都会执行**的，而未迁移库（变更单 §2 的 DDL 还没执行的库，⚠️ 含本仓 {@code document/sql/mall.sql}
     * 与 IT 用的那份种子）上压根没有这一列 ⇒ 每次查询都 {@code Unknown column 'discount'}。
     * ⇒ 先问 {@code information_schema}（探列本身不引用该列 ⇒ 它自己未迁移形态安全），列在才按 id 批取。
     *
     * <p>⚠️ 未迁移库上这里只多发一条 {@code countDiscountColumn}，一次都不引用该列 —— 改前行为逐字不变。
     */
    private void fillDiscounts(List<SmsCoupon> coupons) {
        if (coupons == null || coupons.isEmpty() || discountDao.countDiscountColumn() == 0) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (SmsCoupon coupon : coupons) {
            if (coupon != null && coupon.getId() != null) {
                ids.add(coupon.getId());
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, BigDecimal> discountById = new HashMap<>();
        for (SmsCoupon row : discountDao.selectDiscounts(ids)) {
            discountById.put(row.getId(), row.getDiscount());
        }
        for (SmsCoupon coupon : coupons) {
            if (coupon != null) {
                coupon.setDiscount(discountById.get(coupon.getId()));
            }
        }
    }
}
