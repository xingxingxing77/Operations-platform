package com.dev.mall.portal.ops.controller;

import com.alibaba.fastjson.JSON;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.portal.ops.dao.TradeEventDao;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;

/**
 * 支付域事件流水表 {@code ops_trade_event} 的<b>只读</b>查询入口。
 *
 * <p>它解决一个诊断盲区：排查"支付通道说已付、本地订单说未付"时，以前分不清回调
 * <b>压根没到达</b>还是<b>到达了但被校验拒绝</b>；现在通过本口读 {@code pay.callback.rejected}
 * 那一行，连同拒因（{@code payload.stage} = {@code sign} / {@code verdict}）一次 HTTP 就能拿到。
 *
 * <p><strong>读这张表只有这一条 HTTP 口</strong>：数据库账号 {@code ops_reader} / {@code ops_writer}
 * 对本表没有任何授权，本控制器走 portal 自己的应用账号。
 * 不要为省掉这个端点而给 ops 账号放权——那会破坏已建立的最小权限边界。
 *
 * <p>双门形制（与 {@code InternalOpsPayQueryController}、{@code StockReconcileController} 相同）：
 * 整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)}，开关关闭时路由不注册（404 语义）；
 * 路径在 {@code /internal/**} 下，{@code InternalAuthInterceptor} 自动要求 {@code X-Mall-Internal-Token}。
 *
 * <p>只提供 GET：本表唯一的写路径是 {@code TradeEventRecorder}（与业务写同事务）。
 * 从这里手工补一条事件会造出"业务没发生但流水里有"的假账，比缺数据更糟。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsTradeEventController", description = "支付域事件台账只读（内部接口，服务间调用）")
@RequestMapping("/internal/ops/trade-events")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsTradeEventController {

    /** 行数上界 200 与 mall-ai 侧只读工具的 {@code MAX_ROWS} 同值；越界一律报错，不静默截断 */
    private static final int MAX_LIMIT = 200;

    @Autowired
    private TradeEventDao tradeEventDao;

    @Autowired
    private OmsOrderMapper orderMapper;

    /** 按订单读事件流水：最近 limit 条（id 倒序）；payload 字段输出为结构化 JSON */
    @Operation(summary = "读支付域事件台账（内部接口：需 X-Mall-Internal-Token；只读）")
    @RequestMapping(method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> list(
            @RequestParam("orderId") Long orderId,
            @RequestParam(value = "limit", required = false, defaultValue = "50") Integer limit) {
        if (limit == null || limit < 1 || limit > MAX_LIMIT) {
            // 与全局入参守卫同形制（validateFailed 对应 code 404）：越界要报错，不许静默截到 200
            return CommonResult.validateFailed("limit 必须在 1~" + MAX_LIMIT + " 之间");
        }
        // 订单号必须由这一侧解析出 orderSn：被拒的回调那一行 order_id 为 NULL，只按 id 过滤就读不到"已到达但被拒"的记录
        OmsOrder order = orderMapper.selectByPrimaryKey(orderId);
        String orderSn = order == null ? null : order.getOrderSn();
        List<Map<String, Object>> rows = tradeEventDao.selectByOrder(orderId, orderSn, limit);
        for (Map<String, Object> row : rows) {
            Object payload = row.get("payload");
            if (payload instanceof String) {
                row.put("payload", JSON.parse((String) payload));
            }
        }
        return CommonResult.success(rows);
    }
}
