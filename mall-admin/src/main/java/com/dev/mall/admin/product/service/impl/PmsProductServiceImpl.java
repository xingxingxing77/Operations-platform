package com.dev.mall.admin.product.service.impl;

import com.dev.mall.admin.content.dao.CmsSubjectProductRelationDao;
import com.dev.mall.admin.content.dao.CmsPrefrenceAreaProductRelationDao;

import cn.hutool.core.collection.CollUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.product.dao.*;
import com.dev.mall.admin.product.dto.PmsProductParam;
import com.dev.mall.admin.product.dto.PmsProductQueryParam;
import com.dev.mall.admin.product.dto.PmsProductResult;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.admin.product.service.PmsProductService;
import com.dev.mall.admin.auth.service.UmsAdminService;
import com.dev.mall.admin.product.service.ProductIndexSyncService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 商品管理：创建、编辑、批量改状态、软删除与分类转移。
 *
 * <p>商品主表 pms_product 之外还有会员价、阶梯价、满减、SKU、属性值、专题与优选关联等多张子表。
 * 创建时它们与主表在同一个事务里写入；更新时只替换调用方明确提交的子表，未提交的保持原样。
 *
 * <p>商品内容、上下架、推荐、新品、删除状态与分类归属发生变化后，都会异步刷新该商品在 Elasticsearch
 * 中的文档；刷新失败只记录告警，不回滚已经提交的数据库写入。
 */
@Service
public class PmsProductServiceImpl implements PmsProductService {
    /** 单个商品一次允许提交的 SKU 上限。 */
    private static final int MAX_SKU_PER_PRODUCT = 100;
    private static final Logger LOGGER = LoggerFactory.getLogger(PmsProductServiceImpl.class);
    @Autowired
    private PmsProductMapper productMapper;
    @Autowired
    private PmsMemberPriceDao memberPriceDao;
    @Autowired
    private PmsMemberPriceMapper memberPriceMapper;
    @Autowired
    private PmsProductLadderDao productLadderDao;
    @Autowired
    private PmsProductLadderMapper productLadderMapper;
    @Autowired
    private PmsProductFullReductionDao productFullReductionDao;
    @Autowired
    private PmsProductFullReductionMapper productFullReductionMapper;
    @Autowired
    private PmsSkuStockDao skuStockDao;
    @Autowired
    private PmsSkuStockMapper skuStockMapper;
    @Autowired
    private PmsProductAttributeValueDao productAttributeValueDao;
    @Autowired
    private PmsProductAttributeValueMapper productAttributeValueMapper;
    @Autowired
    private CmsSubjectProductRelationDao subjectProductRelationDao;
    @Autowired
    private CmsSubjectProductRelationMapper subjectProductRelationMapper;
    @Autowired
    private CmsPrefrenceAreaProductRelationDao prefrenceAreaProductRelationDao;
    @Autowired
    private CmsPrefrenceAreaProductRelationMapper prefrenceAreaProductRelationMapper;
    @Autowired
    private PmsProductDao productDao;
    @Autowired
    private PmsProductVertifyRecordDao productVertifyRecordDao;
    @Autowired
    private UmsAdminService umsAdminService;
    /** 审核记录查询使用 MyBatis Generator 生成的 mapper，不额外维护手写 SQL。 */
    @Autowired
    private com.dev.mall.mapper.PmsProductVertifyRecordMapper vertifyRecordMapper;
    /** 分类转移前用它确认目标分类真实存在。 */
    @Autowired
    private PmsProductCategoryMapper productCategoryMapper;
    /** 商品改价操作日志的读写入口。 */
    @Autowired
    private PmsProductOperateLogMapper productOperateLogMapper;
    /** 商品写成功后异步刷新对应的 ES 文档；失败只告警，不影响数据库事务。 */
    @Autowired
    private ProductIndexSyncService productIndexSyncService;

    /**
     * 创建商品：写入商品主表以及会员价、阶梯价、满减、属性值、SKU、专题与优选关联。
     *
     * <p>整体在一个事务内，任一子表写入失败都会回滚，避免留下主表可见、规格不全的半成品。
     * 刷新 ES 的回调安排在事务提交之后，回滚时不会触发。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int create(PmsProductParam productParam) {
        int count;
        // 阶梯价里的占位行会让商品被零元买走，因此在任何写入之前先拒绝（与 update() 共用同一校验）。
        assertLadderRowsUsable(productParam.getProductLadderList());
        // 建单与改单共用同一个 SKU 数量上限，否则超限商品能创建却再也保存不了。
        assertSkuCountWithinProductCap(productParam.getSkuStockList());
        //创建商品
        PmsProduct product = productParam;
        product.setId(null);
        productMapper.insertSelective(product);
        //根据促销类型设置价格：会员价格、阶梯价格、满减价格
        Long productId = product.getId();
        //会员价格
        relateAndInsertList(memberPriceDao, productParam.getMemberPriceList(), productId);
        //阶梯价格
        relateAndInsertList(productLadderDao, productParam.getProductLadderList(), productId);
        //满减价格
        relateAndInsertList(productFullReductionDao, productParam.getProductFullReductionList(), productId);
        //处理sku的编码
        handleSkuStockCode(productParam.getSkuStockList(),productId);
        //添加sku库存信息
        relateAndInsertList(skuStockDao, productParam.getSkuStockList(), productId);
        //添加商品参数,添加自定义商品规格
        relateAndInsertList(productAttributeValueDao, productParam.getProductAttributeValueList(), productId);
        //关联专题
        relateAndInsertList(subjectProductRelationDao, productParam.getSubjectProductRelationList(), productId);
        //关联优选
        relateAndInsertList(prefrenceAreaProductRelationDao, productParam.getPrefrenceAreaProductRelationList(), productId);
        count = 1;
        // 新建也要刷新：未上架的商品会走删除 ES 文档的分支，此时本来没有文档，删除是幂等的。
        productIndexSyncService.refreshAfterCommit(productId);
        return count;
    }

    /** 为没有编码的 SKU 生成编码：日期 8 位 + 商品 id 4 位 + 行号 3 位。 */
    private void handleSkuStockCode(List<PmsSkuStock> skuStockList, Long productId) {
        if(CollectionUtils.isEmpty(skuStockList))return;
        for(int i=0;i<skuStockList.size();i++){
            PmsSkuStock skuStock = skuStockList.get(i);
            if(StringUtils.isEmpty(skuStock.getSkuCode())){
                SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd");
                StringBuilder sb = new StringBuilder();
                //日期
                sb.append(sdf.format(new Date()));
                //四位商品id
                sb.append(String.format("%04d", productId));
                //三位索引id
                sb.append(String.format("%03d", i+1));
                skuStock.setSkuCode(sb.toString());
            }
        }
    }

    @Override
    public PmsProductResult getUpdateInfo(Long id) {
        return productDao.getUpdateInfo(id);
    }

    /**
     * 更新商品：只覆盖本次提交的字段与子表，没提交的部分保持原样。
     *
     * <p>整体在一个事务内。提交里没有任何主表字段（只带关联列表或空请求体）时直接拒绝。
     * 价格、赠积分或积分使用限额发生变化时写一条改价日志；事务提交后再刷新 ES 文档。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int update(Long id, PmsProductParam productParam) {
        int count;
        // 事务注解同时留在接口与实现类上：只标在接口上时，改用 CGLIB 代理或从实现类内部自调用会让事务静默失效，
        // 这里把它显式固定在实现类上，保证写序列失败时整体回滚。
        PmsProduct dbProduct = productMapper.selectByPrimaryKey(id);
        if (dbProduct == null || Integer.valueOf(1).equals(dbProduct.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        // 换商家保护（B-MT2）：有有效购物车或未完成父单（0/1/2）时禁止改归属。
        // 检查放在任何写入之前；商家面改归属已在 MerchantProductServiceImpl 拒绝，平台面走这里。
        long currentMerchantId = dbProduct.getMerchantId() == null ? 0L : dbProduct.getMerchantId();
        if (productParam.getMerchantId() != null && !productParam.getMerchantId().equals(currentMerchantId)) {
            if (productDao.countActiveCartItems(id) > 0 || productDao.countInFlightOrderItems(id) > 0) {
                throw new ApiException(MerchantErrorCode.PMS_PRODUCT_MERCHANT_CHANGE_BLOCKED);
            }
        }
        // 空提交直接拒绝：MyBatis Generator 的 updateByPrimaryKeySelective 在所有列都为 null 时
        // 会生成没有 SET 子句的 UPDATE，MySQL 报语法错。只带 id 或只带关联列表都算“没有列要写”。
        if (!hasProductColumnToUpdate(productParam)) {
            Asserts.fail("这次提交里没有任何商品字段要更新（只带关联列表或空 body 都不改 pms_product）");
        }
        validateSkuStockUpdate(id, productParam);
        // 与 create() 相同：阶梯价的占位行不允许入库。
        assertLadderRowsUsable(productParam.getProductLadderList());
        //更新商品信息
        PmsProduct product = productParam;
        product.setId(id);
        productMapper.updateByPrimaryKeySelective(product);
        // 市场价、销售价、赠积分、积分使用限额四项中任一真实变化才记一行；
        // 未提交的字段不会被更新，不算变化。
        PmsProductOperateLog operateLog = buildOperateLog(dbProduct, product, currentOperator());
        if (operateLog != null) {
            productOperateLogMapper.insert(operateLog);
        }
        //会员价格
        replaceOnlyWhenSubmitted("pms_member_price", id, productParam.getMemberPriceList(),
                () -> {
                    PmsMemberPriceExample example = new PmsMemberPriceExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    memberPriceMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(memberPriceDao, list, id));
        //阶梯价格
        replaceOnlyWhenSubmitted("pms_product_ladder", id, productParam.getProductLadderList(),
                () -> {
                    PmsProductLadderExample example = new PmsProductLadderExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    productLadderMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(productLadderDao, list, id));
        //满减价格
        replaceOnlyWhenSubmitted("pms_product_full_reduction", id, productParam.getProductFullReductionList(),
                () -> {
                    PmsProductFullReductionExample example = new PmsProductFullReductionExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    productFullReductionMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(productFullReductionDao, list, id));
        //修改sku库存信息
        handleUpdateSkuStockList(id, productParam);
        //修改商品参数,添加自定义商品规格
        replaceOnlyWhenSubmitted("pms_product_attribute_value", id, productParam.getProductAttributeValueList(),
                () -> {
                    PmsProductAttributeValueExample example = new PmsProductAttributeValueExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    productAttributeValueMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(productAttributeValueDao, list, id));
        //关联专题
        replaceOnlyWhenSubmitted("cms_subject_product_relation", id, productParam.getSubjectProductRelationList(),
                () -> {
                    CmsSubjectProductRelationExample example = new CmsSubjectProductRelationExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    subjectProductRelationMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(subjectProductRelationDao, list, id));
        //关联优选
        replaceOnlyWhenSubmitted("cms_prefrence_area_product_relation", id, productParam.getPrefrenceAreaProductRelationList(),
                () -> {
                    CmsPrefrenceAreaProductRelationExample example = new CmsPrefrenceAreaProductRelationExample();
                    example.createCriteria().andProductIdEqualTo(id);
                    prefrenceAreaProductRelationMapper.deleteByExample(example);
                },
                list -> relateAndInsertList(prefrenceAreaProductRelationDao, list, id));
        count = 1;
        // 刷新注册在事务提交之后：本方法返回时事务才提交，直接发请求会读到未提交的数据，
        // 而且已回滚的写入也会去建索引。
        productIndexSyncService.refreshAfterCommit(id);
        return count;
    }

    /**
     * 判断这次提交里有没有 {@code pms_product} 的列要写。
     *
     * <p>{@code updateByPrimaryKeySelective} 逐列生成 {@code <if test="xx != null">}，所有列都为 null 时
     * 生成的 SQL 没有 SET 子句，MySQL 会报语法错。{@code PmsProductParam} 声明的关联列表不走主表，不算列。
     *
     * @return 除 {@code id} 与静态字段外，{@link PmsProduct} 上存在任一非 null 字段时返回 true
     */
    static boolean hasProductColumnToUpdate(PmsProduct product) {
        for (java.lang.reflect.Field f : PmsProduct.class.getDeclaredFields()) {
            if ("id".equals(f.getName()) || "merchantName".equals(f.getName())
                    || java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            try {
                f.setAccessible(true);
                if (f.get(product) != null) {
                    return true;
                }
            } catch (IllegalAccessException e) {
                // 读不出来的字段按“有”算：宁可让写路径照旧执行并失败，也不静默吞掉一次真实更新
                return true;
            }
        }
        return false;
    }

    /**
     * 按“调用方是否提交了这一类子表”决定怎么处理，避免只改一部分字段时把其他子表清空。
     *
     * <p>三种语义：字段为 {@code null}（请求里没有这个键）时整类不碰；空列表表示清空这一类；
     * 非空列表则整类替换。空列表这一档必须保留：后台把规格逐行删完后保存，提交的就是空数组。
     *
     * <p>改前这里是无条件“按 productId 全删再插入”，只带 SKU 调一次更新接口，
     * 属性值、满减、阶梯价也会一起被清零，而响应仍然返回成功。
     */
    private <T> void replaceOnlyWhenSubmitted(String tableName, Long productId, List<T> submitted,
                                              Runnable deleteWholeClass, Consumer<List<T>> insertSubmitted) {
        if (submitted == null) {
            LOGGER.info("T-42 只改不删：本次提交未带 {} ⇒ 商品 {} 的该类保持原样（改前是整类清空再插）", tableName, productId);
            return;
        }
        deleteWholeClass.run();
        insertSubmitted.accept(submitted);
    }

    /**
     * 单个商品一次最多提交 100 条 SKU，create 与 update 共用同一上限。
     *
     * <p>若只在更新时校验，超过上限的商品仍能创建成功，之后在商品编辑页整单保存却永远被拒。
     */
    static void assertSkuCountWithinProductCap(List<PmsSkuStock> skuList) {
        if (!CollectionUtils.isEmpty(skuList) && skuList.size() > MAX_SKU_PER_PRODUCT) {
            Asserts.fail("单个商品提交的 SKU 数量过多，上限 " + MAX_SKU_PER_PRODUCT + " 条");
        }
    }

    /**
     * 校验阶梯价每一行可用，create 与 update 共用同一份。
     *
     * <p>后台新增或删空阶梯行时会留下占位值 {@code {count:0,discount:0,price:0}}。门户算价按数量从大到小匹配，
     * 第一个满足“购买数量 >= count”的行生效，而 {@code count=0} 对任何数量都成立，会命中 {@code discount=0} 那一行，
     * 优惠额等于整件原价，商品被零元买走。因此要求 {@code count >= 1}（占位行不参与匹配），
     * 且 {@code 0 < discount < 1}（0 等于免单，1 等于不打折）。
     *
     * <p>只校验提交了的行：null 或空列表表示这次不改阶梯价。
     */
    static void assertLadderRowsUsable(List<PmsProductLadder> ladderList) {
        if (CollectionUtils.isEmpty(ladderList)) {
            return;
        }
        for (int i = 0; i < ladderList.size(); i++) {
            PmsProductLadder ladder = ladderList.get(i);
            String row = "阶梯价格第 " + (i + 1) + " 行";
            if (ladder == null) {
                Asserts.fail(row + "是空行");
            }
            Integer count = ladder.getCount();
            if (count == null || count < 1) {
                Asserts.fail(row + "的满足数量必须是从 1 开始的整数（0 是本页占位行的默认值，任何数量都会命中它）");
            }
            BigDecimal discount = ladder.getDiscount();
            if (discount == null || discount.signum() <= 0 || discount.compareTo(BigDecimal.ONE) >= 0) {
                Asserts.fail(row + "的折扣必须在 0 与 1 之间（0 等于整件免单，1 等于不打折）");
            }
        }
    }

    /**
     * 更新商品前校验 SKU 入参：数量上限、空元素、售价大于 0、库存非负且不低于已锁定数量、
     * 已有 SKU 必须属于本商品。
     *
     * <p>校验排在所有写操作之前：事务虽然会整体回滚，但先拒绝非法入参能让请求立刻失败，
     * 不必白跑一遍写入再回滚。
     */
    private void validateSkuStockUpdate(Long id, PmsProductParam productParam) {
        List<PmsSkuStock> currSkuList = productParam.getSkuStockList();
        if (CollectionUtils.isEmpty(currSkuList)) {
            return;
        }
        assertSkuCountWithinProductCap(currSkuList);
        PmsSkuStockExample example = new PmsSkuStockExample();
        example.createCriteria().andProductIdEqualTo(id);
        Map<Long, PmsSkuStock> oriSkuMap = new HashMap<>();
        for (PmsSkuStock ori : skuStockMapper.selectByExample(example)) {
            oriSkuMap.put(ori.getId(), ori);
        }
        for (PmsSkuStock skuStock : currSkuList) {
            if (skuStock == null) {
                Asserts.fail("SKU 列表存在空元素");
            }
            if (skuStock.getPrice() != null && skuStock.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
                Asserts.fail("售价必须大于 0：" + skuStock.getSkuCode());
            }
            if (skuStock.getStock() != null && skuStock.getStock() < 0) {
                Asserts.fail("库存不能为负：" + skuStock.getSkuCode());
            }
            if (skuStock.getId() == null) {
                continue;//新增 SKU 由 relateAndInsertList 统一打上本商品的 productId
            }
            PmsSkuStock exist = oriSkuMap.get(skuStock.getId());
            if (exist == null) {
                Asserts.fail("SKU " + skuStock.getId() + " 不属于商品 " + id);
            }
            if (skuStock.getStock() != null && exist.getLockStock() != null
                    && skuStock.getStock() < exist.getLockStock()) {
                Asserts.fail("库存不能小于已锁定数量 " + exist.getLockStock() + "：" + skuStock.getSkuCode());
            }
            //锁定库存只由下单/支付/取消链路持有，不接受调用方提交值
            skuStock.setLockStock(null);
        }
    }

    /**
     * 按提交的 SKU 列表更新库存：新增无 id 的行，更新有 id 的行，库里有但本次没提交的行保持不动。
     */
    private void handleUpdateSkuStockList(Long id, PmsProductParam productParam) {
        List<PmsSkuStock> currSkuList = productParam.getSkuStockList();
        if (currSkuList == null) {
            // 没提交 skuStockList 时一行都不碰。改前 null 与空列表同形，都会走下面的整类删除，
            // 第三方只改商品头或只带一个 SKU 的请求就会把其余 SKU 清零。
            LOGGER.info("T-42 只改不删：本次提交未带 skuStockList ⇒ 商品 {} 的 SKU 保持原样（改前是整商品清空）", id);
            return;
        }
        // 提交空数组表示清空该商品的全部 SKU：后台逐行调用 DELETE /sku/delete/{pid}/{skuId} 删完规格后，
        // 保存时提交的就是空数组，因此这个清空能力必须保留。
        if(CollUtil.isEmpty(currSkuList)){
            PmsSkuStockExample skuStockExample = new PmsSkuStockExample();
            skuStockExample.createCriteria().andProductIdEqualTo(id);
            skuStockMapper.deleteByExample(skuStockExample);
            return;
        }
        //获取初始sku信息
        PmsSkuStockExample skuStockExample = new PmsSkuStockExample();
        skuStockExample.createCriteria().andProductIdEqualTo(id);
        List<PmsSkuStock> oriStuList = skuStockMapper.selectByExample(skuStockExample);
        //获取新增sku信息
        List<PmsSkuStock> insertSkuList = currSkuList.stream().filter(item->item.getId()==null).collect(Collectors.toList());
        //获取需要更新的sku信息
        List<PmsSkuStock> updateSkuList = currSkuList.stream().filter(item->item.getId()!=null).collect(Collectors.toList());
        List<Long> updateSkuIds = updateSkuList.stream().map(PmsSkuStock::getId).collect(Collectors.toList());
        handleSkuStockCode(insertSkuList,id);
        handleSkuStockCode(updateSkuList,id);
        //新增sku
        if(CollUtil.isNotEmpty(insertSkuList)){
            relateAndInsertList(skuStockDao, insertSkuList, id);
        }
        // 这里不再删除“库里有、本次没提交”的 SKU 行。旧写法把“少提交一行”当成“请删掉这一行”，
        // 任何只带部分 SKU 的调用都会静默删除其余行，而响应仍然成功。
        // 删除单行有独立入口 DELETE /sku/delete/{pid}/{skuId}，后台规格编辑页逐行调用它，
        // 因此少提交一行不等于删除；要清空全部 SKU 则提交空数组，走上面的分支。
        List<Long> retainedSkuIds = oriStuList.stream()
                .map(PmsSkuStock::getId)
                .filter(skuId -> !updateSkuIds.contains(skuId))
                .collect(Collectors.toList());
        if (!retainedSkuIds.isEmpty()) {
            LOGGER.info("T-42 只改不删：商品 {} 本次未提交 {} 条 SKU（id:{}），已保留；改前会把它们删掉",
                    id, retainedSkuIds.size(), retainedSkuIds);
        }
        //修改sku
        if(CollUtil.isNotEmpty(updateSkuList)){
            for (PmsSkuStock pmsSkuStock : updateSkuList) {
                skuStockMapper.updateByPrimaryKeySelective(pmsSkuStock);
            }
        }

    }

    /** 分页查询未删除的商品，可按上下架状态、审核状态、名称、货号、品牌与分类过滤。 */
    @Override
    public List<PmsProduct> list(PmsProductQueryParam productQueryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        PmsProductExample productExample = new PmsProductExample();
        PmsProductExample.Criteria criteria = productExample.createCriteria();
        criteria.andDeleteStatusEqualTo(0);
        if (productQueryParam.getPublishStatus() != null) {
            criteria.andPublishStatusEqualTo(productQueryParam.getPublishStatus());
        }
        if (productQueryParam.getVerifyStatus() != null) {
            criteria.andVerifyStatusEqualTo(productQueryParam.getVerifyStatus());
        }
        if (!StringUtils.isEmpty(productQueryParam.getKeyword())) {
            criteria.andNameLike("%" + productQueryParam.getKeyword() + "%");
        }
        if (!StringUtils.isEmpty(productQueryParam.getProductSn())) {
            criteria.andProductSnEqualTo(productQueryParam.getProductSn());
        }
        if (productQueryParam.getBrandId() != null) {
            criteria.andBrandIdEqualTo(productQueryParam.getBrandId());
        }
        if (productQueryParam.getProductCategoryId() != null) {
            criteria.andProductCategoryIdEqualTo(productQueryParam.getProductCategoryId());
        }
        return productMapper.selectByExample(productExample);
    }

    /**
     * 审核记录里的核验人：取当前后台登录账号的用户名。
     *
     * <p>没有登录上下文（单测直调或定时任务）或账号已被删除时返回 {@code "system"}。
     * 这里不抛异常：留痕缺少名字不应该把审核动作整体打回。
     */
    private String currentOperatorName() {
        try {
            UmsAdmin admin = umsAdminService.getCurrentAdmin();
            return admin != null && StringUtils.hasText(admin.getUsername()) ? admin.getUsername() : "system";
        } catch (RuntimeException e) {
            return "system";
        }
    }

    /** 批量修改审核状态，并为每个商品写一条审核记录（核验人取当前登录账号）。 */
    @Override
    public int updateVerifyStatus(List<Long> ids, Integer verifyStatus, String detail) {
        PmsProduct product = new PmsProduct();
        product.setVerifyStatus(verifyStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        List<PmsProductVertifyRecord> list = new ArrayList<>();
        int count = productMapper.updateByExampleSelective(product, example);
        //修改完审核状态后插入审核记录
        for (Long id : ids) {
            PmsProductVertifyRecord record = new PmsProductVertifyRecord();
            record.setProductId(id);
            record.setCreateTime(new Date());
            record.setDetail(detail);
            record.setStatus(verifyStatus);
            record.setVertifyMan(currentOperatorName());
            list.add(record);
        }
        productVertifyRecordDao.insertList(list);
        return count;
    }

    /** 批量上架或下架商品，并同步刷新 ES 文档。 */
    @Override
    public int updatePublishStatus(List<Long> ids, Integer publishStatus) {
        PmsProduct record = new PmsProduct();
        record.setPublishStatus(publishStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        // 上下架必须同步到 ES：搜索侧只取 publish_status=1 的商品，
        // 不同步就会出现后台已下架、前台仍能搜到。本方法没有事务，刷新会当场排队执行。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /** 批量设置推荐状态，并同步刷新 ES 文档。 */
    @Override
    public int updateRecommendStatus(List<Long> ids, Integer recommendStatus) {
        PmsProduct record = new PmsProduct();
        record.setRecommandStatus(recommendStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        // recommand_status 是 ES 文档中的字段，不同步会出现后台标了首页推荐、前台按推荐排序却搜不到。
        // 本方法没有事务，刷新会当场排队执行。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /** 批量设置新品状态，并同步刷新 ES 文档。 */
    @Override
    public int updateNewStatus(List<Long> ids, Integer newStatus) {
        PmsProduct record = new PmsProduct();
        record.setNewStatus(newStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        // new_status 同样存在于 ES 文档中，需要同步刷新。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /**
     * 批量软删除或恢复商品。
     *
     * <p>删除方向先检查商品是否挂着已付款且未完成的订单，有则整批拒绝，不会出现删一半的情况；
     * 恢复方向不检查，把已软删除的商品放回来是正常业务。
     *
     * <p>更新条件带上“当前状态不等于目标状态”，重复提交同一批时第二次返回 0 行，
     * 调用方能分清“这次改的”和“早就改好了”。该列可为空，因此条件里额外包含 IS NULL 那一组，
     * 否则 NULL 行会被判成已经是目标值而漏改。
     *
     * <p>检查与写入是两条语句，两步之间新产生的订单拦不住；软删除不改库存，订单按下单时的快照履约，
     * 没有资金损失风险，因此这里不把判定并入 UPDATE 条件。
     */
    @Override
    public int updateDeleteStatus(List<Long> ids, Integer deleteStatus) {
        if (Integer.valueOf(1).equals(deleteStatus)) {
            List<Long> blocked = productDao.listIdsWithPaidUnfinishedOrder(ids);
            if (blocked != null && !blocked.isEmpty()) {
                Asserts.fail("PMS_PRODUCT_DELETE_PAID_ORDER: 以下商品存在已付款未完成的订单，不能删除：" + blocked);
            }
        }
        PmsProduct record = new PmsProduct();
        record.setDeleteStatus(deleteStatus);
        // 两个 criteria 用 or 组合才是 OR 语义（criteria.or() 无参开启一组新条件）；
        // 把 andDeleteStatusIsNull() 接在同一组后面会与原条件 AND 成恒假，结果谁都删不掉。
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids).andDeleteStatusNotEqualTo(deleteStatus);
        example.or().andIdIn(ids).andDeleteStatusIsNull();
        int count = productMapper.updateByExampleSelective(record, example);
        // 软删除同样要让 ES 文档跟着更新。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /**
     * 查询某商品的审核记录，按创建时间倒序，最近一次核验在最前。
     * 商品不存在时返回空列表，不查询子表。
     */
    @Override
    public java.util.List<com.dev.mall.model.PmsProductVertifyRecord> listVertifyRecords(Long productId) {
        if (productId == null || productMapper.selectByPrimaryKey(productId) == null) {
            return java.util.Collections.emptyList();
        }
        com.dev.mall.model.PmsProductVertifyRecordExample example = new com.dev.mall.model.PmsProductVertifyRecordExample();
        example.createCriteria().andProductIdEqualTo(productId);
        example.setOrderByClause("create_time desc");
        return vertifyRecordMapper.selectByExample(example);
    }

    /**
     * 把一个分类下的商品整体转移到另一个分类。
     *
     * <p>三条前置校验先于任何写入：两个 id 必填、源分类与目标分类不同、目标分类真实存在。
     * 校验不过直接抛 {@link IllegalArgumentException}，不会把 {@code product_category_id} 写成空值或悬空值。
     *
     * <p>只更新 {@code product_category_id} 与冗余列 {@code product_category_name} 两列；不按
     * {@code delete_status} 过滤，回收站里的商品也要跟着转移，否则恢复后会挂在已撤销的旧分类上。
     * 转移后刷新这些商品的 ES 文档。
     *
     * <p>重复调用是安全的：源分类下已无商品时返回 0，也算成功。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int transferProductCategory(Long sourceCategoryId, Long targetCategoryId) {
        if (sourceCategoryId == null || targetCategoryId == null) {
            throw new IllegalArgumentException("源分类与目标分类都必须填写");
        }
        if (sourceCategoryId.equals(targetCategoryId)) {
            throw new IllegalArgumentException("目标分类不能与源分类相同（id=" + targetCategoryId + "）");
        }
        PmsProductCategory target = productCategoryMapper.selectByPrimaryKey(targetCategoryId);
        if (target == null) {
            throw new IllegalArgumentException("目标分类不存在（id=" + targetCategoryId + "），没有移动任何商品");
        }
        PmsProductExample queryExample = new PmsProductExample();
        queryExample.createCriteria().andProductCategoryIdEqualTo(sourceCategoryId);
        List<PmsProduct> moving = productMapper.selectByExample(queryExample);
        if (moving.isEmpty()) {
            // 重复调用或源分类本来就是空的：无事可做就是成功，不当作失败。
            return 0;
        }
        PmsProduct record = new PmsProduct();
        record.setProductCategoryId(targetCategoryId);
        record.setProductCategoryName(target.getName());
        PmsProductExample updateExample = new PmsProductExample();
        updateExample.createCriteria().andProductCategoryIdEqualTo(sourceCategoryId);
        int count = productMapper.updateByExampleSelective(record, updateExample);
        List<Long> movedIds = moving.stream().map(PmsProduct::getId).collect(Collectors.toList());
        productIndexSyncService.refreshAfterCommit(movedIds);
        LOGGER.info("商品转移完成：sourceCategoryId={} → targetCategoryId={}（{}），移动 {} 行",
                sourceCategoryId, targetCategoryId, target.getName(), count);
        return count;
    }

    /**
     * 查询某商品的改价操作日志，按创建时间倒序，最近一次改价在最前。
     * 商品不存在时返回空列表，不查询子表。
     */
    @Override
    public java.util.List<PmsProductOperateLog> listOperateLogs(Long productId) {
        if (productId == null || productMapper.selectByPrimaryKey(productId) == null) {
            return java.util.Collections.emptyList();
        }
        PmsProductOperateLogExample example = new PmsProductOperateLogExample();
        example.createCriteria().andProductIdEqualTo(productId);
        example.setOrderByClause("create_time desc");
        return productOperateLogMapper.selectByExample(example);
    }

    /**
     * 组装一条改价日志；市场价、销售价、赠积分、积分使用限额四项都没有真实变化时返回 null，
     * 避免每次更新都写入无意义的记录。
     *
     * <p>更新使用 selective 语义，只写非 null 的列，因此新值为 null 表示没有提交、不算变化。
     * BigDecimal 用 {@code compareTo} 比较，2.00 与 2.0 视为同一个价格。
     *
     * <p>列名沿用原设计：{@code price_*} 对应市场价 {@code originalPrice}，
     * {@code sale_price_*} 对应销售价 {@code price}。
     */
    PmsProductOperateLog buildOperateLog(PmsProduct oldProduct, PmsProduct newProduct, String operator) {
        boolean priceChanged = changedBySelectiveUpdate(oldProduct.getOriginalPrice(), newProduct.getOriginalPrice());
        boolean salePriceChanged = changedBySelectiveUpdate(oldProduct.getPrice(), newProduct.getPrice());
        boolean giftPointChanged = changedBySelectiveUpdate(oldProduct.getGiftPoint(), newProduct.getGiftPoint());
        boolean usePointLimitChanged = changedBySelectiveUpdate(oldProduct.getUsePointLimit(), newProduct.getUsePointLimit());
        if (!priceChanged && !salePriceChanged && !giftPointChanged && !usePointLimitChanged) {
            return null;
        }
        PmsProductOperateLog log = new PmsProductOperateLog();
        log.setProductId(oldProduct.getId());
        log.setPriceOld(oldProduct.getOriginalPrice());
        log.setPriceNew(newProduct.getOriginalPrice());
        log.setSalePriceOld(oldProduct.getPrice());
        log.setSalePriceNew(newProduct.getPrice());
        log.setGiftPointOld(oldProduct.getGiftPoint());
        log.setGiftPointNew(newProduct.getGiftPoint());
        log.setUsePointLimitOld(oldProduct.getUsePointLimit());
        log.setUsePointLimitNew(newProduct.getUsePointLimit());
        log.setOperateMan(operator);
        log.setCreateTime(new Date());
        return log;
    }

    /** selective 更新语义下的“真变化”：新值为 null 表示没提交，不算变化；BigDecimal 用 compareTo 判等，scale 差异不算变化。 */
    static boolean changedBySelectiveUpdate(BigDecimal oldV, BigDecimal newV) {
        if (newV == null) {
            return false;
        }
        return oldV == null || oldV.compareTo(newV) != 0;
    }

    static boolean changedBySelectiveUpdate(Integer oldV, Integer newV) {
        if (newV == null) {
            return false;
        }
        return oldV == null || !oldV.equals(newV);
    }

    /**
     * 把勾选的商品转移到指定分类，与整类转移共用同一套校验和更新方式。
     *
     * <p>只更新 {@code product_category_id} 与 {@code product_category_name} 两列，已在目标分类的商品不参与更新。
     * 条件写成“category 不等于目标值 OR category 为 NULL”：SQL 的三值逻辑会让 NULL 行在单独使用
     * {@code <>} 时被漏掉，而这些商品恰恰最需要被指派分类。重复调用返回 0 也算成功。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public int transferProductCategoryByIds(java.util.List<Long> ids, Long targetCategoryId) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("请先勾选要转移的商品");
        }
        if (targetCategoryId == null) {
            throw new IllegalArgumentException("目标分类必须填写");
        }
        PmsProductCategory target = productCategoryMapper.selectByPrimaryKey(targetCategoryId);
        if (target == null) {
            throw new IllegalArgumentException("目标分类不存在（id=" + targetCategoryId + "），没有移动任何商品");
        }
        PmsProduct record = new PmsProduct();
        record.setProductCategoryId(targetCategoryId);
        record.setProductCategoryName(target.getName());
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids).andProductCategoryIdNotEqualTo(targetCategoryId);
        example.or(example.createCriteria().andIdIn(ids).andProductCategoryIdIsNull());
        int count = productMapper.updateByExampleSelective(record, example);
        // 已在目标分类的商品也会被刷新一次文档，这是刻意省掉预查：同值重写没有副作用，还能少一次查询。
        productIndexSyncService.refreshAfterCommit(ids);
        LOGGER.info("商品按 ids 转移完成：targetCategoryId={}（{}），勾选 {} 个，移动 {} 行",
                targetCategoryId, target.getName(), ids.size(), count);
        return count;
    }

    /** 操作人取当前后台登录 id；没有会话上下文（系统内调用或单测）时返回 "system"。 */
    String currentOperator() {
        try {
            return cn.dev33.satoken.stp.StpUtil.getLoginIdAsString();
        } catch (Exception e) {
            return "system";
        }
    }

    /** 按名称或货号模糊查询未删除的商品，最多返回 50 条，供下拉框使用。 */
    @Override
    public List<PmsProduct> list(String keyword) {
        // 供下拉框使用。关键词很宽或为空时会命中整表，因此限制 50 条并按 id 倒序：新商品优先，顺序稳定。
        PageHelper.startPage(1, 50);
        PmsProductExample productExample = new PmsProductExample();
        PmsProductExample.Criteria criteria = productExample.createCriteria();
        criteria.andDeleteStatusEqualTo(0);
        if(!StringUtils.isEmpty(keyword)){
            criteria.andNameLike("%" + keyword + "%");
            productExample.or().andDeleteStatusEqualTo(0).andProductSnLike("%" + keyword + "%");
        }
        productExample.setOrderByClause("id desc");
        return productMapper.selectByExample(productExample);
    }

    /**
     * 把子表数据挂到商品上并批量插入：先清空每行的 id、写入 productId，再调用 DAO 的 insertList。
     * 七类关联子表共用这段逻辑，因此通过反射调用读写方法；异常统一转成 RuntimeException 抛出，使调用方事务回滚。
     *
     * @param dao       可以操作的dao
     * @param dataList  要插入的数据
     * @param productId 建立关系的id
     */
    private void relateAndInsertList(Object dao, List dataList, Long productId) {
        try {
            if (CollectionUtils.isEmpty(dataList)) return;
            for (Object item : dataList) {
                Method setId = item.getClass().getMethod("setId", Long.class);
                setId.invoke(item, (Long) null);
                Method setProductId = item.getClass().getMethod("setProductId", Long.class);
                setProductId.invoke(item, productId);
            }
            Method insertList = dao.getClass().getMethod("insertList", List.class);
            insertList.invoke(dao, dataList);
        } catch (Exception e) {
            LOGGER.warn("创建产品出错:{}", e.getMessage());
            throw new RuntimeException(e.getMessage());
        }
    }

}
