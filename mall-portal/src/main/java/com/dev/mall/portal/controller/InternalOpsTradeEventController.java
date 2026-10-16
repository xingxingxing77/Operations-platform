package com.dev.mall.portal.controller;

import com.alibaba.fastjson.JSON;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.OmsOrder;
import com.dev.mall.mapper.OmsOrderMapper;
import com.dev.mall.portal.dao.TradeEventDao;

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
 * 支付域事件台账 {@code ops_trade_event} 的**只读**入口（MO-D104-7c，细化稿 §4 步骤 2）。
 *
 * <p>它是 H2「回调到达但被拒」从 {@code unknown} 转实的那条取数路（{@code Plan1/05} §4 H2 行明写
 * 「M9 事件化后转实」）：诊断侧以前只能并列「通道说已付」与「本地说没付」两个读数，分不清回调
 * <b>压根没来</b>（H1）还是 <b>来了被拒</b>（H2）；现在 {@code pay.callback.rejected} 那一行连同
 * 拒因（{@code payload.stage} = {@code sign} / {@code verdict}）一次 HTTP 就读得到。
 *
 * <p>🔴 <strong>台账的读法只有这一条 HTTP 口</strong>（细化稿 §2 目标 4 + §7 禁做第三条）：
 * {@code ops_reader} / {@code ops_writer} 对本表零授权（7b 的 T6 现证），本控制器走 portal
 * 自己的应用账号。⛔ 别「顺手」给 ops 账号放权来省掉这枚端点 —— 那会松动 M1 那条已实测的安全性质。
 *
 * <p>双门形制（照 {@code InternalOpsPayQueryController} + {@code StockReconcileController}）：
 * 整类 {@code @ConditionalOnProperty(mall.ops.enabled=true)} ⇒ 门控关时路由不注册（404 语义）；
 * 路径在 {@code /internal/**} 下 ⇒ {@code InternalAuthInterceptor} 自动要 {@code X-Mall-Internal-Token}。
 *
 * <p>⛔ 只有 GET：本表唯一的写路径是 {@code TradeEventRecorder}（与业务写同事务，决策 D5）。
 * 从这儿补一行事件 = 造出「业务没发生但台账有」的假账，比不写更坏。
 */
@Controller
@Hidden
@Tag(name = "InternalOpsTradeEventController", description = "支付域事件台账只读（内部接口，服务间调用）")
@RequestMapping("/internal/ops/trade-events")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class InternalOpsTradeEventController {

    /** 上界 200 与 {@code MAX_ROWS}（mall-ai 侧只读工具的行上限）同值；越界一律拒，⛔ 不静默少给 */
    private static final int MAX_LIMIT = 200;

    @Autowired
    private TradeEventDao tradeEventDao;

    @Autowired
    private OmsOrderMapper orderMapper;

    /** 按订单读台账：最近 limit 条（id 倒序）；payload 出成结构化 JSON（决策 D8） */
    @Operation(summary = "读支付域事件台账（内部接口：需 X-Mall-Internal-Token；只读）")
    @RequestMapping(method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> list(
            @RequestParam("orderId") Long orderId,
            @RequestParam(value = "limit", required = false, defaultValue = "50") Integer limit) {
        if (limit == null || limit < 1 || limit > MAX_LIMIT) {
            // 与 T-29/D33 那族入参守卫同形制（`validateFailed` ⇒ code 404）：越界要报错，不许静默截到 200
            return CommonResult.validateFailed("limit 必须在 1~" + MAX_LIMIT + " 之间");
        }
        // 🔴 订单号必须由这一侧解析：被拒的通知那一行 order_id 是 NULL，只按 id 过滤就读不到 H2（判据 R1）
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
