package com.dev.mall.feign;

import com.dev.mall.common.api.CommonResult;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 商品索引同步侧的 Feign 客户端（批21 乙档，取舍见 docs/decisions.md D53）。
 *
 * <p>刻意复用 mall-search <strong>已有</strong>的两条写端点，不在 search 侧新造「刷新单条」接口：
 * {@code EsProductInternalGuardTest} 把「写端点恰为 4 条」钉成断言，而且每多一条会改索引的端点
 * 就多一处要凭据的面（架构口径见 docs/architecture.md §「写侧守卫」）。
 *
 * <p>和 {@link PortalRefundClient} 同理：Feign 经服务发现直连提供者、<strong>不经过网关</strong>，
 * 所以 {@code /internal/esProduct/**} 必须带 {@code X-Mall-Internal-Token}，由
 * {@link SearchIndexFeignConfig} 统一注入。
 *
 * <p>⚠️ 本仓失败体是 {@code HTTP 200 + body code}，只有内部凭据被拒才是真 401 ⇒
 * 调用方必须读 body 的 code，不能只看 HTTP 状态码。
 */
@FeignClient(name = "mall-search", configuration = SearchIndexFeignConfig.class)
public interface SearchIndexClient {

    /**
     * 按 DB 当前行重建单个商品的 ES 文档。
     *
     * <p>🔴 返回值可能是 {@code code:200 + data:null}：search 侧的 SQL 带
     * {@code delete_status = 0 and publish_status = 1} 过滤（{@code EsProductDao.xml:41}），
     * 商品一旦下架/软删就查不出行，此时它<strong>不会</strong>删除 ES 里的旧文档。
     * 所以「该建还是该删」的判断放在调用方（见 ProductIndexSyncService），不能拿本方法当「同步」用。
     */
    @RequestMapping(value = "/internal/esProduct/create/{id}", method = RequestMethod.POST)
    CommonResult<Object> reindex(@PathVariable("id") Long id);

    /** 从 ES 删掉指定商品的文档（下架、软删、真删除都走这条）。 */
    @RequestMapping(value = "/internal/esProduct/delete/{id}", method = RequestMethod.POST)
    CommonResult<Object> remove(@PathVariable("id") Long id);

    /**
     * 这批 id 里**在 ES 里有文档**的那些（只读对账口，MO-M11card3 新增）。
     *
     * <p>🔴 刻意用 **GET**：{@code EsProductInternalGuardTest} 按动词判「会改索引的端点恰为 4 条」，
     * 写成 POST 会被数成第 5 条写口（与「本口只读」的语义矛盾）。它落在 {@code /internal/} 下是故意的 ——
     * 索引在位情况要内部凭据才给看（{@link SearchIndexFeignConfig} 统一注入 {@code X-Mall-Internal-Token}）。
     *
     * <p>与另两条写口同纪律：本仓失败体是 {@code HTTP 200 + body code} ⇒ 调用方读 {@code code}，⛔ 不看 HTTP 状态码。
     */
    @RequestMapping(value = "/internal/esProduct/exists", method = RequestMethod.GET)
    CommonResult<List<Long>> existingDocIds(@RequestParam("ids") List<Long> ids);
}
