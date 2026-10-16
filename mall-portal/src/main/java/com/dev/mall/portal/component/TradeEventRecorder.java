package com.dev.mall.portal.component;

import com.alibaba.fastjson.JSONObject;
import com.dev.mall.portal.constant.TradeEventType;
import com.dev.mall.portal.dao.TradeEventDao;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 支付域事件台账的**唯一写口**（MO-D104-7b）。三处入账写点都只经过它：
 * 入账（{@code paySuccess}）、回调到达、回调被拒（{@code AlipayServiceImpl.notify}）。
 *
 * <p>🔴 开关 {@code mall.trade-event.enabled} 默认 false：关闭时第一行短路 ⇒ 主流程逐字回到改前
 * （细化稿 §8 的代码面回滚，判据 T1 的对照组）。
 *
 * <p>🔴 这里**刻意没有 try/catch**：台账写与业务写同事务，写失败就让整笔回滚，靠通道重发通知收敛（决策 D5）。
 * 同仓另一族「旁账不阻断主流程」（{@code ProductIndexSyncServiceImpl} 的失败账）是**钱已扣、账没记**的不可逆分裂，
 * 与这里不同族 ⇒ ⛔ 别把那句口径抄进本类。
 */
@Component
public class TradeEventRecorder {

    /** 入账入口四条 + 一条兜底（细化稿 §1「入账入口四条」；判据 T4 要的就是这五个值彼此不同） */
    public static final String SOURCE_ALIPAY_NOTIFY = "alipay-notify";
    public static final String SOURCE_PAY_QUERY = "pay-query";
    public static final String SOURCE_DEV_OPS = "dev-ops";
    public static final String SOURCE_OPS_REPAIR = "ops-repair";
    /** 走旧的无源入口（两参 {@code paySuccess}）：保留它是为了「没传源」与「传错源」在读数上分得开。 */
    public static final String SOURCE_UNKNOWN = "unknown";

    /** payload 形状版本（决策 D8）；改结构要升这一枚值。 */
    public static final String SCHEMA_VERSION = "v1";

    @Autowired
    private TradeEventDao tradeEventDao;

    @Value("${mall.trade-event.enabled:false}")
    private boolean enabled;

    public boolean isEnabled() {
        return enabled;
    }

    /** 入账事件：只有把订单 CAS 成「已支付」的那一次调用会走到这里 ⇒ 重复通知天然只有一行。 */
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
     * 回调被拒：{@code stage} 只允许 {@code sign}（验签没过）或 {@code verdict}（逐字段核对没过），
     * 诊断侧 H2 要区分的就是这两格。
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
     * 键取「类型 + 订单主键」，主键缺失（回调查无此单）时退回「类型 + out_trade_no」。
     * ⚠️ 两者都缺 ⇒ 键退化成 {@code <type>:}，同一阶段的乱串会并成一行；这是刻意的封顶（台账不为垃圾通知无限增长），
     * 细节留在 payload 里，不做第二枚键。
     */
    private static String idempotencyKey(TradeEventType type, Long orderId, String orderSn) {
        String target = orderId != null ? String.valueOf(orderId) : (orderSn == null ? "" : orderSn);
        return type.code() + ":" + target;
    }
}
