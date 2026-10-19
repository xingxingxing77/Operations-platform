package com.dev.mall.service.impl;

import cn.hutool.core.collection.CollUtil;
import com.github.pagehelper.PageHelper;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.*;
import com.dev.mall.dto.PmsProductParam;
import com.dev.mall.dto.PmsProductQueryParam;
import com.dev.mall.dto.PmsProductResult;
import com.dev.mall.mapper.*;
import com.dev.mall.model.*;
import com.dev.mall.service.PmsProductService;
import com.dev.mall.service.UmsAdminService;
import com.dev.mall.service.ProductIndexSyncService;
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
 * 商品管理Service实现类
 */
@Service
public class PmsProductServiceImpl implements PmsProductService {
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
    /** 批173 · 核验记录的只读口用 MBG 那份 mapper（⛔ 不新增手写 SQL）。 */
    @Autowired
    private com.dev.mall.mapper.PmsProductVertifyRecordMapper vertifyRecordMapper;
    /** 批175 · 转移前核验目标分类真实存在（读 MBG 那份 mapper，⛔ 不新增手写 SQL）。 */
    @Autowired
    private PmsProductCategoryMapper productCategoryMapper;
    /** 批178 · 价检操作日志的读写口（MBG 那份 mapper，⛔ 不新增手写 SQL）。 */
    @Autowired
    private PmsProductOperateLogMapper productOperateLogMapper;
    /** 批21 乙档：商品写成功后刷单条 ES 文档（只告警、不回滚业务，见 ProductIndexSyncService 的类注释）。 */
    @Autowired
    private ProductIndexSyncService productIndexSyncService;

    @Override
    // 批345（E 段复核）：create 一次写商品主行 + 会员价/阶梯价/满减价/属性值/SKU/关联六族 —— 改前无事务，
    // 中途任一族失败会留一个"半成品商品"在库里（前台可见、规格不全）。补齐与 update()（:144 那枚）同款的回滚面。
    // ⚠️ refreshAfterCommit（本方法内）在事务下会延到提交后触发 —— 那正是它名字的语义（未提交就该挂起）。
    @Transactional(rollbackFor = Exception.class)
    public int create(PmsProductParam productParam) {
        int count;
        //批336 · 阶梯价占位行 = 整件免单，所以建任何关联行之前先拒（口径与 update() 共用 assertLadderRowsUsable）
        assertLadderRowsUsable(productParam.getProductLadderList());
        //批350 · SKU 数上限门：批349 现证 create 无此门而 update 有 ⇒ >100 SKU 的商品「建得进、改不动」。
        // 统一口径：建单也在任何写之前拒（与 update() 共用同一把门，见 assertSkuCountWithinProductCap）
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
        //批21：新建也要刷 —— 未发布的商品在这里会走"从 ES 删文档"那一支（此刻本没有文档，删是幂等的）
        productIndexSyncService.refreshAfterCommit(productId);
        return count;
    }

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

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int update(Long id, PmsProductParam productParam) {
        int count;
        //🔴 批15 实测更正（两次变异，读数以 logs/2026-09-23-批15-*.md §4 为准）：
        //   事务**不是本批才有的** —— 接口 PmsProductService.update() 上那份 @Transactional 自 748bde5 就在，
        //   只摘掉本行（M1）四条判据照样全绿；必须接口与本行同时摘掉（M6）才会退化成裸写序列（当场红：
        //   expected "IT-T42-committed" / but was "IT-T42-should-not-stick"）。
        //   那这行留着干什么：Spring 自己就不推荐"只在接口上标"（换成 CGLIB 代理或从实现类内部自调用时静默失效），
        //   所以这里是把既有事务**显式钉在被代理的那个类上**，不是新增能力；判据的价值在"回滚有没有被钉住"这件事上。
        PmsProduct dbProduct = productMapper.selectByPrimaryKey(id);
        if (dbProduct == null || Integer.valueOf(1).equals(dbProduct.getDeleteStatus())) {
            Asserts.fail("商品不存在或已删除");
        }
        //批194 · 空提交早退：MBG 的 updateByPrimaryKeySelective 在**所有列都是 null** 时会生成
        //   `update pms_product where id = ?`（**没有 SET 子句**）⇒ MySQL 语法错（批193 真库现证）。
        //   只带 id、或只带那 7 个关联列表（它们不是 pms_product 的列）的提交都算"没有列要写"。
        if (!hasProductColumnToUpdate(productParam)) {
            Asserts.fail("这次提交里没有任何商品字段要更新（只带关联列表或空 body 都不改 pms_product）");
        }
        validateSkuStockUpdate(id, productParam);
        //批336 · 与 create() 同一把刀：阶梯价占位行不许进库
        assertLadderRowsUsable(productParam.getProductLadderList());
        //更新商品信息
        PmsProduct product = productParam;
        product.setId(id);
        productMapper.updateByPrimaryKeySelective(product);
        //批178 · 价检操作日志：四维任一**真**变化才记一行（selective 语义：param 没提交的维度不会更新，不算变化）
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
        //批21：注册在 afterCommit —— 本方法返回时才提交（代理在 PmsProductController.java:53 那一层），
        //   所以这里不能直接发 Feign：那会读到未提交行，且回滚的写也会去建索引。
        productIndexSyncService.refreshAfterCommit(id);
        return count;
    }

    /**
     * 批194 · 「这次提交里有没有 {@code pms_product} 的**列**要写」。
     *
     * <p>🔴 存在的理由：MBG 的 {@code updateByPrimaryKeySelective} 逐列生成 {@code <if test="xx != null">}，
     * 全列皆 null 时那条件句集合为空 ⇒ SQL 变成 {@code update pms_product where id = ?}（**没有 SET**）⇒
     * MySQL 报语法错（批193 用真库复现）。{@code PmsProductParam} 自己声明的那 7 个 List 字段**不是**
     * {@code pms_product} 的列（它们走各自的关联表）⇒ 只带列表的提交同样"没有列要写"。
     *
     * @return 除 {@code id} 与静态字段外，{@link PmsProduct} 上**任一非 null 字段** ⇒ true
     */
    static boolean hasProductColumnToUpdate(PmsProduct product) {
        for (java.lang.reflect.Field f : PmsProduct.class.getDeclaredFields()) {
            if ("id".equals(f.getName()) || java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            try {
                f.setAccessible(true);
                if (f.get(product) != null) {
                    return true;
                }
            } catch (IllegalAccessException e) {
                // 读不出来的字段按"有"算 —— 宁可让写路径照旧跑（失败也是响亮的），⛔ 不静默吞掉一次真更新
                return true;
            }
        }
        return false;
    }

    /**
     * {@code T-42}「只改不删」第一步：删除的范围由**调用方有没有提交这一类**决定。
     *
     * <p>改前这七类关系表是无条件「按 productId 全删 → 按 payload 插」，于是只带 SKU 打一次
     * {@code /product/update/{id}}，属性值 5 条、满减 1 条、阶梯 2 条就一起清零了，而响应仍是
     * {@code code:200 操作成功}（一手读数在 {@code docs/security-review.md} 的 T-42 行）。
     *
     * <p>🔴 三档语义要分清，别读成"空数组也不动"：
     * {@code null}（这个键根本没提交）⇒ <b>整类不碰</b>；
     * {@code []}（提交了、且是空的）⇒ <b>清空这一类</b>；
     * 非空 ⇒ 整类替换。中间那一档必须保留，因为后台商品页删规格删到底就是提交空数组，
     * ⚠️ 但<b>产生方式在 2026-10-06 之后变了</b>（本行原写「splice 到 []」，那条已被前端仓 {@code 4e66f2d} 作废）：
     * 现在是一行一次点名调 {@code DELETE /sku/delete/{pid}/{skuId}}（前端 `src/views/pms/product/components/ProductAttrDetail.vue:475`，摘行按身份不按旧下标 `:478-479`），
     * 逐行删完 ⇒ 保存时带着空数组提交 ⇒ {@code []} 这一档<b>仍可达</b>，⛔ 摘掉；
     * 属性值那一类仍是"merge 前置空"的形状（`src/views/pms/product/components/ProductAttrDetail.vue:415-433`，置空那一行是 `:416`），
     * 且该页提交的是从 {@code GET /product/updateInfo/{id}} 拿回的<b>全量对象本体</b>（`src/views/pms/product/components/ProductDetail.vue:96` 读、`:143` 写 —— 前端仓批78 起原 `:124` 已下移，2026-10-19 现读 :143）
     * ⇒ 正常保存永远带着这七把键，收窄只挡住"第三方/脚本少提交键"这一种形状。
     *
     * <p>⚪ 没有一并改的：{@code create()} 同样是多表裸写序列而无事务（新建中途失败会留下半件商品），
     * 但它不在本批验收条款里，登记在批15 日志 §6。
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
     * 批336 · 阶梯价行的下限（资损守卫，create 与 update 共用同一份）。
     *
     * <p>为什么两列都要钉：后台商品页新增/删空阶梯行时填的是占位值 {@code {count:0,discount:0,price:0}}，
     * 而门户算价是「按 count 从大到小排，第一行满足 {@code 购买数量 >= count} 就命中」——
     * {@code count=0} 对任何数量都成立 ⇒ 命中 {@code discount=0} 那行 ⇒ 优惠额 = 原价 − 0×原价 =
     * <b>整件原价</b>，商品被白拿。故 {@code count >= 1}（占位行不参与命中）且
     * {@code 0 < discount < 1}（0 = 免单，1 = 不打折）。
     *
     * <p>只校验**提交了**的行：null / 空列表按「这次不动阶梯价」处理，与 {@link #replaceOnlyWhenSubmitted} 同口径。
     */
    /**
     * 单个商品的 SKU 数上限门（create 与 update 共用同一把，口径不许各写一套）。
     * 上限值 `MAX_SKU_PER_PRODUCT` 与用户拍板的安全阈值同族（母仓 `docs/security-review.md:184` 的「单次 SKU 上限 100」）。
     * 🔴 批350 补的正是 create 这一侧：批349 现证 create 无门而 update 有 ⇒ >100 SKU 的商品「建得进、改不动」
     * （建单成功，之后商品编辑页整单保存恒被 update 侧同一条上限拒）。
     */
    static void assertSkuCountWithinProductCap(List<PmsSkuStock> skuList) {
        if (!CollectionUtils.isEmpty(skuList) && skuList.size() > MAX_SKU_PER_PRODUCT) {
            Asserts.fail("单个商品提交的 SKU 数量过多，上限 " + MAX_SKU_PER_PRODUCT + " 条");
        }
    }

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
     * 商品更新前的 SKU 前置校验（与 T-31 同源）。
     * 仍然排在所有写操作之前：本方法跑在事务里（改坏了会整体回滚），
     * 但"先拒非法入参"能让失败长在第一行，而不是白跑一遍写入再回滚。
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

    private void handleUpdateSkuStockList(Long id, PmsProductParam productParam) {
        List<PmsSkuStock> currSkuList = productParam.getSkuStockList();
        if (currSkuList == null) {
            //🔴 T-42 第一步：没提交 skuStockList 这个键 ⇒ 该商品的 SKU 一行都不碰。
            //改前 null 与 [] 同形，都会走到下面那条"全删"（第三方只改商品头/只带一个 SKU 的 payload 就清零 SKU）
            LOGGER.info("T-42 只改不删：本次提交未带 skuStockList ⇒ 商品 {} 的 SKU 保持原样（改前是整商品清空）", id);
            return;
        }
        //提交了但是空数组 = 后台把规格逐行删完（每行点名调 DELETE /sku/delete/{pid}/{skuId}，前端 `src/views/pms/product/components/ProductAttrDetail.vue:475`）后保存时带空数组 ⇒ 这个清空能力必须保留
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
        //🔴 T-42 第一步：这里**不再删除**「库里在、本次没提交」的 SKU 行。
        //旧写法把"少提交一行"当成"请删掉这一行"，于是任何只带部分 SKU 的调用（脚本、第三方、改一半前端）
        //都会静默删掉兄弟行，而响应仍是 code:200（09-21 那手读数：商品 27 的 98/99/100 就是这么消失的）。
        //代价说清楚（🔴 2026-10-07 更正：这条**已经不是"没有能力"了**，本行原写"要恢复必须加显式删除入口"）：
        //后台"删掉某一行规格"现在走**显式删除端点** `DELETE /sku/delete/{pid}/{skuId}`（与内部口共用同一段守卫，见 D52），
        //前端 mall-admin-web 的 `src/views/pms/product/components/ProductAttrDetail.vue:475` 逐行点名调它 ⇒ "把那一行从数组里拿掉"不再是删除的表达方式。
        //⇒ 少提交一行仍然**不等于**删一行，两种意图在接口上是分开的；清空整个商品的 SKU 也仍然可行：提交空数组走上面那条分支。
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
     * 批345（E 段复核）：审核留痕的"核验人" —— 改前硬编码 {@code "test"}，审核记录全是假名（审计面失真）。
     * 取当前后台登录账号的 username；无登录上下文（单测直调 / 未来定时链）或账号已删的行 ⇒ 退回 {@code "system"}。
     * ⛔ 不抛：本方法挂在改状态的主链上，留痕缺名不该把审核动作整体打回。
     */
    private String currentOperatorName() {
        try {
            UmsAdmin admin = umsAdminService.getCurrentAdmin();
            return admin != null && StringUtils.hasText(admin.getUsername()) ? admin.getUsername() : "system";
        } catch (RuntimeException e) {
            return "system";
        }
    }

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

    @Override
    public int updatePublishStatus(List<Long> ids, Integer publishStatus) {
        PmsProduct record = new PmsProduct();
        record.setPublishStatus(publishStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        //批21：上下架是 ES 侧最看得见的一条 —— search 的取数 SQL 带 publish_status=1，
        //   不挂钩就是"后台已下架、前台还搜得到"。本方法没有 @Transactional，走 runAfterCommit 的当场分支。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    @Override
    public int updateRecommendStatus(List<Long> ids, Integer recommendStatus) {
        PmsProduct record = new PmsProduct();
        record.setRecommandStatus(recommendStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        //批25：`recommand_status` 是 ES 文档里的字段（`mall-search:EsProductDao.xml:28` 取的正是它），
        //   不挂钩就是后台标了首页推荐、前台按推荐排序搜不到。本方法没有 @Transactional ⇒ 走当场分支。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    @Override
    public int updateNewStatus(List<Long> ids, Integer newStatus) {
        PmsProduct record = new PmsProduct();
        record.setNewStatus(newStatus);
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids);
        int count = productMapper.updateByExampleSelective(record, example);
        //批25：同上，`new_status` 也在 ES 文档里（`EsProductDao.xml:27`）。
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /**
     * MO-D104-2b · 商品软删/恢复，两处守卫各管各的失效：
     * <ul>
     *   <li>**状态门**只在「删」的方向上查（{@code deleteStatus=1}）：商品头上还挂着已付款未完成的订单 ⇒ 整批拒，
     *       ⛔ 不出现「拒一半、另一半已经删掉」。恢复方向不查 —— 把已软删的商品放回来正是既有合法路径
     *       （D104 第 2 条代价①：CAS 让合法路径拿 0 行必须回滚，不是放宽判据）。</li>
     *   <li>**状态 CAS**（{@code delete_status <> 目标值}）：改前 {@code WHERE id IN (...)} 一句话什么状态都改、
     *       重复点名第二发照样返回 1 行 ⇒ 调用方分不清「我改的」还是「别人早改好了」。现在第二发拿 0 行。
     *       用 {@code is null or <>} 是因为这列可空（现库 0 行 NULL，但 {@code IS_NULLABLE=YES}），
     *       裸 {@code <>} 会把 NULL 行判成「已经是目标值」而静默不删。</li>
     * </ul>
     * 残余边界如实写：门是「先查后写」，两句之间新落的一单挡不住 —— 软删商品不动库存账、订单靠自身快照履约，
     * 没有 SKU 删除那种资损面（那处才把判定塞进 DELETE 的 WHERE，见 {@code PmsSkuStockServiceImpl.deleteSku}）。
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
        // 两个 criteria 相或才是 mbg 的 OR 语义（`criteria.or()` 无参 = 开一组新条件）；
        // 把 `andDeleteStatusIsNull()` 直接接在同一组后面会 AND 成恒假谓词 ⇒ 谁都删不掉。
        PmsProductExample example = new PmsProductExample();
        example.createCriteria().andIdIn(ids).andDeleteStatusNotEqualTo(deleteStatus);
        example.or().andIdIn(ids).andDeleteStatusIsNull();
        int count = productMapper.updateByExampleSelective(record, example);
        //批21：软删同理，文档必须跟着走
        productIndexSyncService.refreshAfterCommit(ids);
        return count;
    }

    /**
     * 批173 · 见接口注释。两步：① 先确认商品在（不存在 ⇒ 空表，⛔ 不带 example 去查子表）；
     * ② {@code create_time desc} 排序 —— 后台那格要看的是「最近一次核验说了什么」。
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
     * 批175 · 见接口注释。守卫**先于一切写路径**：缺参 / 源=目标 / 目标分类不存在 ⇒ 原话抛出，
     * {@code productMapper} 一次都不许被调（⛔ 守卫失守绝不走到 UPDATE，那会把
     * {@code product_category_id} 写悬空或清空 —— update 族「先删后插静默清兄弟行」的教训）。
     * 转移本体是一条**定点 UPDATE**（只动 {@code product_category_id} 与冗余列
     * {@code product_category_name}）；🔴 不按 {@code delete_status} 过滤：分类撤并语义下
     * 回收站里的商品也必须跟着走，否则「还原」后会挂在已撤并的旧分类上。移动的行随后刷
     * ES 文档（{@code EsProduct} 两格都带分类字段）。回放幂等：源下已无商品 ⇒ 0 行、不算错。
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
            // 回放（或空源分类）：无事可做就是成功，⛔ 不是 failed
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
     * 批178 · 价检操作日志的**读侧**。口径与核验记录（批173）同族：先判商品在
     * （不存在 ⇒ 空表且**一次都不查**子表），按 {@code create_time} 倒序（最近一次改价在最前）。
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
     * 批178 · 组一行价检日志；四维都**没真变** ⇒ 返回 null（⛔ 不许每次 update 都记噪声行）。
     * <p>🔴 selective 语义：{@code updateByPrimaryKeySelective} 只更新 param 里**非 null** 的列
     * ⇒ param 为 null 的维度根本不会被写进库，不算变化（判据③钉这一格，摘掉这个短路会记假变化行）。
     * BigDecimal 用 {@code compareTo} 判等（2.00 与 2.0 是同一个价，判据②钉）。
     * 列映射走宏原设计：price_* ← {@code originalPrice}（市场价）、sale_price_* ← {@code price}（销售价）。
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

    /** selective 更新语义下的「真变化」：新值为 null = 没提交 = 不算变化。 */
    /** selective 更新语义下的「真变化」（BigDecimal）：新值为 null = 没提交 = 不算变化；compareTo 判等（scale 不是变化）。 */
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
     * 批180 · 见接口注释。与批175 同族：守卫先于写路径、两列同改、幂等 0 行也算成功。
     * 🔴 UPDATE 条件刻意写成「{@code id IN ids AND category <> target} **OR** {@code id IN ids AND category IS NULL}」：
     * 只写 {@code <>} 会把分类为 NULL 的商品漏在 WHERE 外（SQL 三值逻辑），它们恰好是最需要被指派分类的那批。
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
        //已在目标分类的商品也被刷一次文档是刻意省掉的预查——同值刷写无副作用，省一次 SELECT
        productIndexSyncService.refreshAfterCommit(ids);
        LOGGER.info("商品按 ids 转移完成：targetCategoryId={}（{}），勾选 {} 个，移动 {} 行",
                targetCategoryId, target.getName(), ids.size(), count);
        return count;
    }

    /** 批178 · 操作人取当前后台登录 id；无会话上下文（系统内调用/单测）⇒ "system" 兜底。 */
    String currentOperator() {
        try {
            return cn.dev33.satoken.stp.StpUtil.getLoginIdAsString();
        } catch (Exception e) {
            return "system";
        }
    }

    @Override
    public List<PmsProduct> list(String keyword) {
        // 批345（E 段复核）：这条口径是"下拉框模糊查"，改前无分页无上限 —— 关键词打宽（或空）时整表都回来，
        // 列表页一多就是一次全表搬运。封顶 50 并按 id 倒序（新商品优先，且顺序确定、翻页无意义的下拉不抖）。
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
     * 建立和插入关系表操作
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
