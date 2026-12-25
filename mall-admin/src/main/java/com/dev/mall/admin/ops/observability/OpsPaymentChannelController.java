package com.dev.mall.admin.ops.observability;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.admin.shared.client.PortalOpsClient;
import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * MallOps 支付查单通道档位（P4-3 UI 数据源）的只读 admin 代理。
 *
 * <p>portal 的档位登记口在 {@code /internal/**} 下，浏览器不能直连（内部令牌只能待在服务端）；
 * 本类把读到的 {@code data} 原样交给前端。档位是诚实标注，不在本类做任何自动判断或改写。
 */
@Controller
@Hidden
@Tag(name = "OpsPaymentChannelController", description = "MallOps 支付查单通道档位（只读）")
@RequestMapping("/ops")
@ConditionalOnProperty(name = "mall.ops.enabled", havingValue = "true")
public class OpsPaymentChannelController {

    private static final Logger LOGGER = LoggerFactory.getLogger(OpsPaymentChannelController.class);

    @Autowired
    private PortalOpsClient portalOpsClient;

    /** 通道档位登记：静态全集 + 当前生效通道；portal 不可用时明确报没读到，⛔ 回空表冒充“没有通道”。 */
    @Operation(summary = "支付查单通道档位登记（只读代理）")
    @RequestMapping(value = "/payments/channels", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<Map<String, Object>> channels() {
        try {
            Map<String, Object> envelope = portalOpsClient.paymentChannels();
            if (envelope == null) {
                return CommonResult.failed("PAY_CHANNEL_REGISTRY_UNAVAILABLE");
            }
            Object code = envelope.get("code");
            if (!(code instanceof Number) || ((Number) code).longValue() != 200) {
                return CommonResult.failed(String.valueOf(envelope.get("message")));
            }
            Object data = envelope.get("data");
            if (!(data instanceof Map)) {
                return CommonResult.failed("PAY_CHANNEL_REGISTRY_UNREADABLE");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> registry = (Map<String, Object>) data;
            return CommonResult.success(registry);
        } catch (Exception e) {
            LOGGER.warn("PAY_CHANNEL_REGISTRY_UNAVAILABLE（portal 档位口不可用）", e);
            return CommonResult.failed("PAY_CHANNEL_REGISTRY_UNAVAILABLE");
        }
    }
}
