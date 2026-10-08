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
 * ES 商品索引的**写侧**入口，全部挂在 {@link InternalAuthInterceptor#PATH_PATTERN}（{@code /internal/**}）下。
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
 */
@Controller
@Hidden
@Tag(name = "EsProductInternalController", description = "搜索商品索引重建（内部凭据）")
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
