package com.dev.mall.admin.marketing.service.impl;

import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.marketing.service.SmsCouponDiscountWriter;
import com.github.pagehelper.PageHelper;
import com.dev.mall.admin.marketing.dao.SmsCouponDao;
import com.dev.mall.admin.marketing.dao.SmsCouponDiscountDao;
import com.dev.mall.admin.marketing.dao.SmsCouponProductCategoryRelationDao;
import com.dev.mall.admin.marketing.dao.SmsCouponProductRelationDao;
import com.dev.mall.admin.marketing.dto.SmsCouponParam;
import com.dev.mall.mapper.SmsCouponHistoryMapper;
import com.dev.mall.mapper.SmsCouponMapper;
import com.dev.mall.mapper.SmsCouponProductCategoryRelationMapper;
import com.dev.mall.mapper.SmsCouponProductRelationMapper;
import com.dev.mall.model.*;
import com.dev.mall.admin.marketing.service.SmsCouponService;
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
 * 优惠券管理Service实现类。
 *
 * <p>关键约束：满减（amount）与折扣（discount）两种券型互斥，创建与修改前都先做券型校验；
 * discount 列在尚未执行升级 DDL 的库上不存在，对它的读写都必须先探测列是否存在
 * （写侧见 {@link SmsCouponDiscountWriter}，读侧见 {@link #fillDiscounts}）；
 * 删除优惠券时连带把名下未使用的领取记录置为失效。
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
     * 折扣列（discount）的写侧守卫：先探测列是否存在，再建/改券，最后补写 discount。
     * 放在这一层而不是各调用方：后台表单（{@code SmsCouponController.create/update}）与 AI 营销写库
     * （{@code AiMarketingCouponWriter}）最终都走本类的同一个方法，在这里拦截即可同时覆盖两条链路。
     */
    @Autowired
    private SmsCouponDiscountWriter discountWriter;
    /**
     * 读侧回显用的守卫式 DAO（写侧那一半在 {@link SmsCouponDiscountWriter}）。两处都不许直接引用
     * {@code discount} 列——尚未执行升级 DDL 的库上会报 {@code Unknown column}，
     * 必须先用 {@code countDiscountColumn()} 探明列存在之后才读。
     */
    @Autowired
    private SmsCouponDiscountDao discountDao;
    /**
     * 删券时连带把名下从未使用的领取记录置为失效（{@code use_status=2}，建表注释里的既有失效值；
     * 代码中没有其他地方按行值写它，不会与既有语义冲突）。
     */
    @Autowired
    private SmsCouponHistoryMapper historyMapper;

    /** 新建优惠券：先做券型互斥校验，再插入券本体与商品/分类关系，最后补写折扣。 */
    @Override
    public int create(SmsCouponParam couponParam) {
        couponParam.setCount(couponParam.getPublishCount());
        couponParam.setUseCount(0);
        couponParam.setReceiveCount(0);
        // 券型互斥校验排在最前：纯内存判断，未升级库上一次 SQL 都不多发；新建券还没有库内现值可比
        discountWriter.assertSingleKind(null, couponParam.getAmount(), couponParam.getDiscount());
        // 折扣券的前置守卫：discount 列不存在时必须在 insert 之前拒绝（事务由接口上的 @Transactional 保证回滚）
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
        // 折扣只能写入之后单独补写：insert 语句是固定列清单、不含 discount 这一列；补写失败即抛异常，由事务回滚
        discountWriter.applyAfterWrite(couponParam.getId(), couponParam.getDiscount());
        return count;
    }

    /** 删除优惠券及其商品/分类关联，并把名下未使用的领取记录置为失效。 */
    @Override
    public int delete(Long id) {
        //删除优惠券
        int count = couponMapper.deleteByPrimaryKey(id);
        //删除商品关联
        deleteProductRelation(id);
        //删除商品分类关联
        deleteProductCategoryRelation(id);
        // 券本体已删，名下从未使用的领取记录就地置为失效。
        // 只动 use_status=0 的行：use_status=1 连着 order_id/order_sn，是真实使用记录，删券不改写历史。
        // 放在三连删之后：若置失效失败，最坏留下引用已删券的悬空行，结算侧的查询
        // （SmsCouponHistoryDao.getDetailList 按 c.id IS NOT NULL 过滤）已把悬空行挡在门外，不会让结算页报错。
        invalidateUnusedHistory(id);
        return count;
    }

    /** 把该券名下从未使用（use_status=0）的领取记录批量置为失效（use_status=2）。 */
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

    /** 修改优惠券：selective 更新 + 关系表先删后插；券不存在、券型混用或缺列都会在改动生效前被拒绝。 */
    @Override
    public int update(Long id, SmsCouponParam couponParam) {
        couponParam.setId(id);
        // 先确认这张券存在：不查就改的话，更新不到行只是返回 count=0，而关系表照删照插，
        // 给一张不存在的券清空了商品/分类关系也不会有任何报错。
        SmsCoupon stored = couponMapper.selectByPrimaryKey(id);
        if (stored == null) {
            Asserts.fail("优惠券不存在：" + id);
        }
        // 库里这张券现值是折扣券、这次却填了满减金额时，必须在更新之前拒绝，不允许一张券同时带两种券型：
        // 更新会无条件写 amount，而折扣补写只在传了折扣时才动 discount 列，否则改完会静默算错钱
        discountWriter.assertSingleKind(id, couponParam.getAmount(), couponParam.getDiscount());
        // 与 create 同一道守卫（后台把满减券改成折扣券时，discount 列不存在必须在改动之前拒绝）
        discountWriter.assertColumnReady(couponParam.getDiscount());
        // 必须用 selective 更新而不是全行写：只改名字的提交若走全行更新，会把
        // count / platform / type / publish_count / use_type / start_time / end_time 全清成 NULL 还返回成功。
        // 原则是「请求里带了的字段才更新、没带的不碰」（与 PmsProductServiceImpl#replaceOnlyWhenSubmitted 一致）。
        int count = couponMapper.updateByPrimaryKeySelective(couponParam);
        // use_type 以本次提交的值优先、没提交就按库里的现值判定（直接用入参的话，部分提交的请求会在这里 NPE，
        // 且「没带列表」会被当成「清空关系」）
        Integer useType = couponParam.getUseType() != null ? couponParam.getUseType() : stored.getUseType();
        //删除后插入优惠券和商品关系表（null = 本次没动这一类；空列表 = 显式清空，只删不插）
        if (Integer.valueOf(2).equals(useType) && couponParam.getProductRelationList() != null) {
            for (SmsCouponProductRelation productRelation : couponParam.getProductRelationList()) {
                productRelation.setCouponId(couponParam.getId());
            }
            deleteProductRelation(id);
            if (!couponParam.getProductRelationList().isEmpty()) {
                productRelationDao.insertList(couponParam.getProductRelationList());
            }
        }
        //删除后插入优惠券和商品分类关系表（同上：null 不碰，空列表才清）
        if (Integer.valueOf(1).equals(useType) && couponParam.getProductCategoryRelationList() != null) {
            for (SmsCouponProductCategoryRelation couponProductCategoryRelation : couponParam.getProductCategoryRelationList()) {
                couponProductCategoryRelation.setCouponId(couponParam.getId());
            }
            deleteProductCategoryRelation(id);
            if (!couponParam.getProductCategoryRelationList().isEmpty()) {
                productCategoryRelationDao.insertList(couponParam.getProductCategoryRelationList());
            }
        }
        // 折扣补写只在传了折扣时执行；不支持「清空折扣」——那需要表单先提供明确的「改回满减券」语义
        discountWriter.applyAfterWrite(id, couponParam.getDiscount());
        return count;
    }

    /** 分页查询优惠券，按名称与类型过滤，并守卫式回填 discount。 */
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
        // 守卫式回填 discount：这一列不在 Base_Column_List 里（未升级库上查询不会因缺列而失败），
        // 不回填的话，后台修改前根本看不见这张券是不是折扣券
        fillDiscounts(coupons);
        return coupons;
    }

    /** 查询单张优惠券详情，守卫式回填 discount 供编辑表单回显。 */
    @Override
    public SmsCouponParam getItem(Long id) {
        SmsCouponParam param = couponDao.getItem(id);
        // getItem 虽然 SELECT c.*，但 resultMap 继承自 BaseResultMap（没有 discount 的映射），
        // 查询结果回不来这一列；编辑表单拿不到现值，就既显示不出折扣、也没法显式改回满减
        fillDiscounts(param == null ? null : Collections.singletonList(param));
        return param;
    }

    /**
     * 后台券列表/详情的折扣守卫式回显（与 mall-portal 的 {@code fillDiscounts} 同一做法）。
     *
     * <p>为什么不能把 discount 加进 {@code Base_Column_List} 或 {@code getItem} 的 resultMap：那两处
     * 每一次券查询都会执行，而尚未执行升级 DDL 的库（含 {@code document/sql/mall.sql} 建表脚本与配套种子数据）
     * 压根没有这一列，每次查询都会报 {@code Unknown column 'discount'}。因此先查
     * {@code information_schema}（探列语句本身不引用该列，未升级库上也安全），确认列存在后才按 id 批量取出。
     *
     * <p>未升级库上这里只多发一条 {@code countDiscountColumn} 查询，从不引用该列，原有行为不变。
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
