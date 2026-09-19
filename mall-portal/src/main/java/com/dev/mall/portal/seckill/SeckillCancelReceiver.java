package com.dev.mall.portal.seckill;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 秒杀超时取消消费端。
 * 收 byte[] 而不是 Message/POJO：容器默认的 SimpleMessageConverter 会先尝试把 JSON 体
 * 按 Java 序列化反序列化，必然失败并把消息当毒消息丢弃；也不为此注册全局 Jackson 转换器，
 * 否则会打断老队列 mall.order.cancel 在途的裸 Long 消息。解析失败直接记日志丢弃，
 * 业务异常才交给 listener 重试策略。
 */
@Component
@RabbitListener(queues = "mall.seckill.cancel")
public class SeckillCancelReceiver {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillCancelReceiver.class);

    @Autowired
    private SeckillTradeService tradeService;
    @Autowired
    private ObjectMapper objectMapper;

    @RabbitHandler
    public void handle(byte[] body) {
        SeckillCancelMessage payload;
        try {
            payload = objectMapper.readValue(body, SeckillCancelMessage.class);
        } catch (Exception e) {
            LOGGER.error("秒杀取消消息无法解析，丢弃不重投: {}", new String(body, java.nio.charset.StandardCharsets.UTF_8), e);
            return;
        }
        boolean processed = tradeService.handleTimeoutCancel(payload);
        LOGGER.info("秒杀取消消息处理完成 orderId:{} processed:{}", payload.getOrderId(), processed);
    }
}
