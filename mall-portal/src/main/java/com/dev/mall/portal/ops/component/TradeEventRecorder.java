package com.dev.mall.portal.ops.component;

import com.alibaba.fastjson.JSONObject;
import com.dev.mall.portal.shared.constant.TradeEventType;
import com.dev.mall.portal.ops.dao.TradeEventDao;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 交易事件记录表的唯一写入入口。三处入账写点都只经过它：
 * 支付入账（{@code paySuccess}）、回调到达、回调被拒（{@code AlipayServiceImpl.notify}）。
 *
 * <p>开关 {@code mall.trade-event.enabled} 默认 false：关闭时写入直接短路，
 * 业务主流程与引入本组件之前完全一致。
 *
 * <p>这里刻意没有 try/catch：事件写与业务写同在一个数据库事务里，写失败就让整笔业务一起回滚，
 * 由支付通道重发通知最终补齐。项目中另一族"旁路记录失败不阻断主流程"的处理
 * （{@code ProductIndexSyncServiceImpl} 的失败账）针对的是无法与本库同事务的外部存储，
 * 与这里的前提不同，不要照搬那种放行策略。
 */
@Component
public class TradeEventRecorder {

    /** 支付入账的四个来源 + 一条兜底；这五个值必须彼此不同，便于事后区分事件从哪条路径进来。 */
    public static final String SOURCE_ALIPAY_NOTIFY = "alipay-notify";
    public static final String SOURCE_PAY_QUERY = "pay-query";
    public static final String SOURCE_DEV_OPS = "dev-ops";
    public static final String SOURCE_OPS_REPAIR = "ops-repair";
    /** 走旧的无源入口（两参 {@code paySuccess}）的事件：保留它是为了让"没传源"与"传错源"在对账时区分得开。 */
    public static final String SOURCE_UNKNOWN = "unknown";

    /** payload 的结构版本号；字段结构变更时必须递增该值。 */
    public static final String SCHEMA_VERSION = "v1";

    @Autowired
    private TradeEventDao tradeEventDao;

    @Value("${mall.trade-event.enabled:false}")
    private boolean enabled;

    public boolean isEnabled() {
        return enabled;
    }

    /** 记录支付成功事件：只有把订单 CAS 更新为"已支付"的那一次调用会走到这里，重复通知天然只产生一行。 */
    public void recordPaid(Long orderId, String orderSn, String source, Integer payType, int itemCount) {
        JSONObject payload = new JSONObject();
        payload.put("pay_type", payType);
        payload.put("item_count", itemCount);
        insert(TradeEventType.ORDER_PAID, source, orderId, orderSn, payload.toJSONString());
    }

    /** 回调到达（验签与逐字段核对都过）。 */
    public void recordCallbackReceived(String outTradeNo, Long orderId, Map<String, String> params) {
        JSONObject payload = new JSONObject();
        payload.put("trade_status", params.get("trade_status"));
        payload.put("total_amount", params.get("total_amount"));
        payload.put("trade_no", params.get("trade_no"));
        insert(TradeEventType.PAY_CALLBACK_RECEIVED, SOURCE_ALIPAY_NOTIFY, orderId, outTradeNo, payload.toJSONString());
    }

    /**
     * 记录被拒的支付回调。{@code stage} 只允许 {@code sign}（验签未通过）或 {@code verdict}（逐字段核对未通过）
     * 两种取值，便于按阶段分别排查。
     */
    public void recordCallbackRejected(String outTradeNo, String stage, Object detail, Map<String, String> params) {
        JSONObject payload = new JSONObject();
        payload.put("stage", stage);
        payload.put("detail", String.valueOf(detail));
        payload.put("trade_status", params == null ? null : params.get("trade_status"));
        payload.put("total_amount", params == null ? null : params.get("total_amount"));
        insert(TradeEventType.PAY_CALLBACK_REJECTED, SOURCE_ALIPAY_NOTIFY, null, outTradeNo, payload.toJSONString());
    }

    private void insert(TradeEventType type, String source, Long orderId, String orderSn, String payload) {
        if (!enabled) {
            return;
        }
        tradeEventDao.insertIdempotent(type.code(), source, orderId, orderSn, SCHEMA_VERSION, payload,
                idempotencyKey(type, orderId, orderSn));
    }

    /**
     * 幂等键取「类型 + 订单主键」；主键缺失（回调里查无此单）时退回「类型 + out_trade_no」。
     * 两者都缺时键退化为 {@code <type>:}，同一阶段的垃圾通知会合并成一行——这是刻意的封顶，
     * 避免事件表被无效通知无限撑大；差异细节都留在 payload 里，不引入第二把键。
     */
    private static String idempotencyKey(TradeEventType type, Long orderId, String orderSn) {
        String target = orderId != null ? String.valueOf(orderId) : (orderSn == null ? "" : orderSn);
        return type.code() + ":" + target;
    }
}
