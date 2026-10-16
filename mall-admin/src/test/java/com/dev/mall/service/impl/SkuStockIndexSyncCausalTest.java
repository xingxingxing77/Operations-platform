package com.dev.mall.service.impl;

import com.dev.mall.service.ProductIndexSyncService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * MO-D104-ES · 「后台改 SKU 库存要不要刷 ES 文档」这条因果的真值。
 *
 * <p>它钉的不是"挂没挂"，而是<strong>挂与不挂的判断依据</strong>：ES 那篇文档的库存与价格取自
 * {@code pms_product}（见 mall-search 的 {@code EsProductDao.xml} 的 {@code esProductJoinSelect}），
 * 取数 SQL 里没有 {@code pms_sku_stock}，库里也没有把 SKU 库存汇总回写商品表的触发器/例程
 * （MO-D104-ES 现库实测：{@code information_schema.triggers}=0、{@code routines}=7 且无一条读写
 * {@code pms_sku_stock}/{@code pms_product}）。⇒ 改 {@code pms_sku_stock.stock} 不改动文档里的任何一个字节，
 * 给 SKU 写口补一次刷新，得到的是<strong>把同一篇文档重刷一遍</strong>的空转动作（还占走容量 200 的待刷队列）。
 *
 * <p>🔴 与 {@code ProductIndexHookCoverageTest}（批25）同形制：那一格钉"字段在不在文档里"来决定
 * {@code verify_status} 该不该挂钩，本类把同一条规则套到 SKU 库存上，并且<strong>双向</strong>都判：
 * <ul>
 *   <li>文档开始读 SKU 级库存而不挂钩 ⇒ 缺触发点（红）；</li>
 *   <li>文档不读 SKU 级库存却挂钩 ⇒ 空转挂钩（红）。</li>
 * </ul>
 * 于是"将来谁把 SKU 库存/聚合价加进文档取数 SQL"必须同时把触发点补上，否则这条判据当场红 ——
 * 这才是「SKU 改库存要刷搜索」真正的守门条件，而不是今天先挂一次空转。
 *
 * <p>⚠️ 判据读的是<strong>盘上的取数 SQL 文本</strong>与<strong>类加载后的协作者形状</strong>（反射读字段类型，
 * 不是数花括号），两者都是本仓批25 认定可用的取证形状；文件读不到、SQL 片段切不出来一律 fail-loud 抛，
 * ⛔ 不许把"没读到"当成"没有"。
 */
class SkuStockIndexSyncCausalTest {

    /** 归一化后用于识别「文档开始从 SKU 库存表取数」的片段。 */
    private static final String SKU_STOCK_TABLE = "pms_sku_stock";
    /** {@code SUM(s2.stock)} 这一类「对非 pms_product 的别名求库存和」= 文档改成按 SKU 聚合库存的形状。 */
    private static final Pattern SKU_SIDE_STOCK_AGGREGATE =
            Pattern.compile("(?i)sum\\s*\\(\\s*(?!p\\.)[a-zA-Z_][a-zA-Z0-9_]*\\.stock\\b");

    @Test
    @DisplayName("依据本身可读：文档带库存/价格列，且这两列的源是 pms_product（阳性对照，防「零命中」是空匹配）")
    void docFetchSqlCarriesStockAndPriceFromProductTable() throws IOException {
        String sql = docFetchSql();
        assertThat(sql).as("取数片段要切得出来，否则下面的「零命中」没有任何意义")
                .contains("from pms_product p")
                .contains("p.stock stock")
                .contains("p.price price");
        assertThat(normalize(sql)).as("🔴 现状：文档的库存/价格只由 pms_product 决定，SKU 表一个字节都不进")
                .doesNotContain(normalize(SKU_STOCK_TABLE));
    }

    @Test
    @DisplayName("现状零违规：文档不读 SKU 库存 + SKU 写口没有 ES 协作者（两边必须同时成立）")
    void currentShapeIsConsistent() throws IOException {
        assertThat(ruleViolations(docFetchSql(), skuWritePathHasEsSyncHook()))
                .as("文档取数与 SKU 写口的挂钩必须同侧，见类注释")
                .isEmpty();
        assertThat(skuWritePathHasEsSyncHook())
                .as("SKU 写口（PmsSkuStockServiceImpl）现在确实不刷 ES —— 这是「改库存不刷搜索」的一句真话，不是漏做")
                .isFalse();
    }

    @Test
    @DisplayName("活门①：文档取数一旦 join 进 SKU 库存表 ⇒ 必须报「缺触发点」（同形状内存变异，不碰盘上 SQL）")
    void tripwireRequiresHookOnceDocReadsSkuStockTable() throws IOException {
        String mutated = docFetchSql() + "\n left join pms_sku_stock sk on sk.product_id = p.id\n";
        List<String> violations = ruleViolations(mutated, false);
        assertThat(violations).as("文档开始读 SKU 库存却没挂钩 ⇒ 判据必须有牙").hasSize(1);
        assertThat(violations.get(0)).contains("refreshAfterCommit");
        assertThat(ruleViolations(mutated, true)).as("补了触发点就应当放行，⛔ 不许把两种形状都判红").isEmpty();
    }

    @Test
    @DisplayName("活门②：文档按 SKU 聚合库存（只出现 SUM(别名.stock)、表名藏在子查询里）⇒ 同样要报")
    void tripwireAlsoFiresOnSkuSideStockAggregate() throws IOException {
        // 形状取自"把文档库存改成 SKU 求和"最可能的写法：聚合别名不留表名痕迹 ⇒ 判据不能只认字符串 pms_sku_stock
        String mutated = docFetchSql().replace("p.stock stock,", "IFNULL(SUM(sk.stock), 0) stock,");
        assertThat(mutated).as("桩本身要真换成聚合形状，否则这条是恒真").doesNotContain("pms_sku_stock");
        assertThat(ruleViolations(mutated, false)).as("聚合形状不出现表名，也要认出来").hasSize(1);
        assertThat(ruleViolations(mutated, true)).isEmpty();
    }

    @Test
    @DisplayName("活门③：文档不读 SKU 库存却给 SKU 写口挂了刷新 ⇒ 报「空转挂钩」（白占待刷队列，批25 阴性对照同款）")
    void tripwireFlagsIdleHook() throws IOException {
        List<String> violations = ruleViolations(docFetchSql(), true);
        assertThat(violations).as("挂钩不带来任何文档变化 ⇒ 不许悄悄挂着当「已交付」").hasSize(1);
        assertThat(violations.get(0)).contains("空转");
    }

    // ── 取证与规则本体 ────────────────────────────────────────────────

    /** 违规清单（空 = 形状自洽）。规则只有一条：文档读不读 SKU 库存，必须与 SKU 写口挂不挂钩同侧。 */
    private static List<String> ruleViolations(String fetchSql, boolean skuWritePathHasHook) {
        List<String> violations = new ArrayList<>();
        boolean docReadsSkuStock = normalize(fetchSql).contains(normalize(SKU_STOCK_TABLE))
                || SKU_SIDE_STOCK_AGGREGATE.matcher(fetchSql).find();
        if (docReadsSkuStock && !skuWritePathHasHook) {
            violations.add("ES 文档的取数 SQL 已开始读 SKU 级库存 ⇒ SKU 写口（PmsSkuStockServiceImpl#update / #deleteSku）"
                    + "必须挂 ProductIndexSyncService#refreshAfterCommit，照 D53/D54 的成对写 + pms_es_sync_fail_log 落账形制，"
                    + "⛔ 不新造第二套同步器");
        }
        if (!docReadsSkuStock && skuWritePathHasHook) {
            violations.add("ES 文档的库存/价格仍只由 pms_product 决定 ⇒ SKU 写口的刷新是空转挂钩"
                    + "（同一篇文档重刷一遍、还占走容量 200 的待刷队列）；要么把 SKU 级库存/聚合价加进取数 SQL，要么摘掉挂钩");
        }
        return violations;
    }

    /** 反射读协作者类型（不是扫源码数花括号）：SKU 写口里有没有一枚 {@link ProductIndexSyncService}。 */
    private static boolean skuWritePathHasEsSyncHook() {
        for (Field field : PmsSkuStockServiceImpl.class.getDeclaredFields()) {
            if (ProductIndexSyncService.class.isAssignableFrom(field.getType())) {
                return true;
            }
        }
        return false;
    }

    /** {@code esProductJoinSelect} 片段原文 —— 文档内容的唯一来源（单条 create 与 importAll 都 include 它）。 */
    private static String docFetchSql() throws IOException {
        String xml = readSearchFetchSql();
        int start = xml.indexOf("<sql id=\"esProductJoinSelect\">");
        int end = start < 0 ? -1 : xml.indexOf("</sql>", start);
        if (start < 0 || end < 0) {
            throw new IOException("EsProductDao.xml 里切不出 esProductJoinSelect 片段"
                    + "（文件在但形状变了 ⇒ 本类的依据失效，必须人工看一眼前台文档还是不是这条 SQL）");
        }
        return xml.substring(start, end);
    }

    /** 去空白、去下划线并小写：SQL 里的换行缩进与 {@code pms_sku_stock} 的分行写法都不该让判据漏检。 */
    private static String normalize(String sql) {
        return sql.replaceAll("\\s+", "").replace("_", "").toLowerCase();
    }

    /** surefire 的工作目录可能是模块目录也可能是仓库根（同 {@code ProductIndexHookCoverageTest#readSearchFetchSql}）。 */
    private static String readSearchFetchSql() throws IOException {
        for (Path candidate : List.of(
                Paths.get("..", "mall-search", "src", "main", "resources", "dao", "EsProductDao.xml"),
                Paths.get("mall-search", "src", "main", "resources", "dao", "EsProductDao.xml"))) {
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate, StandardCharsets.UTF_8);
            }
        }
        throw new IOException("找不到 mall-search 的 EsProductDao.xml —— 这条判据不许拿「没读到」当通过");
    }
}
