package com.dev.mall.search.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.security.InternalAuthInterceptor;
import com.dev.mall.search.domain.EsProduct;
import com.dev.mall.search.service.EsProductService;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;

/**
 * ES 商品索引的**内部入口**，全部挂在 {@link InternalAuthInterceptor#PATH_PATTERN}（{@code /internal/**}）下。
 *
 * <p>为什么单独一个类而不是在同一条类级 {@code /esProduct} 前缀下加方法：守卫只认路径前缀，
 * 「写侧在不在覆盖面上」这件事必须由类级前缀一眼看出来、并且由
 * {@code EsProductInternalGuardTest} 钉住——把 4 个写方法留在 {@code EsProductController} 里，
 * 任何人都可能在不知情时把新写端点加到 {@code /esProduct} 下而绕过守卫（mall-search 只扫自己的包，
 * 网关的 {@code SaTokenConfig} 兜底也管不到直连 {@code :8081} 的那一跳）。
 *
 * <p>调用方只有两种：运维手工 curl，与将来 mall-admin 经 Feign 触发（Feign 走服务发现直连、不经网关）。
 * 全仓对旧路径 {@code /esProduct/importAll|delete|create} 的调用点是 0（两个前端仓只用 {@code /esProduct/search*}，
 * 网关白名单也只放行 {@code /mall-search/esProduct/search/**}），故挪动路径不破坏现有页面。
 *
 * <p>🆕 本批（MO-M11card3）加了一条**只读对账口** {@code GET /exists}：它 <b>⛔ 不改索引</b>，
 * 所以刻意用 <b>GET</b> —— {@code EsProductInternalGuardTest} 的「会改索引的端点**恰为 4 条**」
 * 是按动词判的（GET 一律算读），加这条读口不动那条断言；同时它落在 {@code /internal/} 下
 * 是**故意**的：ES 索引的在位情况是要内部凭据才给看的（⛔ 不是给免登录检索用的）。
 */
@Controller
@Hidden
@Tag(name = "EsProductInternalController", description = "搜索商品索引重建与只读对账（内部凭据）")
@RequestMapping("/internal/esProduct")
public class EsProductInternalController {
    @Autowired
    private EsProductService esProductService;

    @Operation(summary = "导入所有数据库中商品到ES")
    @RequestMapping(value = "/importAll", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Integer> importAllList() {
        int count = esProductService.importAll();
        return CommonResult.success(count);
    }

    /**
     * 只读对账：这批 id 里**在 ES 里有文档**的那些（⛔ 不改索引）。
     *
     * <p>为什么用 GET：守卫测试按动词判「会改索引的端点」，POST 会让它数成第 5 条写口 ⇒ 与本口
     * 「只读」的语义直接矛盾。故本口用 GET + query 参数（与 {@code delete/batch} 的 POST 形成对照）。
     */
    @Operation(summary = "按 id 读这批商品在 ES 里是否有文档（只读对账，内部凭据）")
    @RequestMapping(value = "/exists", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Long>> existsByIds(@RequestParam("ids") List<Long> ids) {
        return CommonResult.success(esProductService.existingDocIds(ids));
    }

    @Operation(summary = "根据id删除商品")
    //变更类接口不挂 GET：GET 语义下浏览器预取、代理缓存、<img src> 引用都能把它当读接口触发出去，而这条会真删 ES 文档
    @RequestMapping(value = "/delete/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Object> delete(@PathVariable Long id) {
        esProductService.delete(id);
        return CommonResult.success(null);
    }

    @Operation(summary = "根据id批量删除商品")
    @RequestMapping(value = "/delete/batch", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<Object> delete(@RequestParam("ids") List<Long> ids) {
        esProductService.delete(ids);
        return CommonResult.success(null);
    }

    @Operation(summary = "根据id创建商品")
    @RequestMapping(value = "/create/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<EsProduct> create(@PathVariable Long id) {
        EsProduct esProduct = esProductService.create(id);
        if (esProduct != null) {
            return CommonResult.success(esProduct);
        } else {
            return CommonResult.failed();
        }
    }
}
