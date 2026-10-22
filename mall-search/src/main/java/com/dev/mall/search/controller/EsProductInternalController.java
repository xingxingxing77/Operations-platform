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
 * ES 商品索引的内部维护入口，全部挂在 {@link InternalAuthInterceptor#PATH_PATTERN}（{@code /internal/**}）下，
 * 由内部令牌统一鉴权。
 *
 * <p>为什么单独一个类，而不是把写方法留在 {@code /esProduct} 前缀下：内部鉴权只按路径前缀匹配，
 * "写端点是否在覆盖范围内"必须由类级前缀一眼看出来。若写方法留在 {@code EsProductController} 里，
 * 后续新增写端点很容易加到 {@code /esProduct} 下而绕过鉴权（mall-search 只扫描自己的包，
 * 网关的 {@code SaTokenConfig} 兜底也管不到直连 {@code :8081} 的那一跳）；
 * {@code EsProductInternalGuardTest} 负责钉住这条约束。
 *
 * <p>调用方只有两种：运维手工调用，以及 mall-admin 经 Feign 触发（Feign 走服务发现直连、不经网关）。
 * 旧路径 {@code /esProduct/importAll|delete|create} 已无任何调用方（两个前端仓只用 {@code /esProduct/search*}，
 * 网关白名单也只放行 {@code /mall-search/esProduct/search/**}），因此挪动路径不影响现有页面。
 *
 * <p>{@code GET /exists} 是只读对账口：只查询、不改索引，所以刻意用 GET——
 * {@code EsProductInternalGuardTest} 按 HTTP 动词断言"会改索引的端点恰好 4 条"（POST 一律算写、GET 一律算读），
 * 加这条读口不影响该断言；它落在 {@code /internal/} 下也是故意的：ES 索引的在位情况属于内部信息，需要内部凭据才能查看。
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
     * 只读对账：返回这批 id 中在 ES 里已有文档的那些，不改索引。
     *
     * <p>用 GET 是刻意的：守卫测试按动词判定"会改索引的端点"，若用 POST 会被数成第 5 条写接口，
     * 与本接口"只读"的语义直接矛盾。因此本接口用 GET + query 参数，与 {@code delete/batch} 的 POST 形成对照。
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
