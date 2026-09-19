package com.dev.mall.portal.seckill;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitHandler;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 秒杀超时取消消费端。手动反序列化，不依赖全局消息转换器；
 * 处理逻辑内部完成幂等闸门与归属校验，失败按 listener 重试配置进 DLQ。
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
    public void handle(Message message) throws Exception {
        SeckillCancelMessage payload = objectMapper.readValue(message.getBody(), SeckillCancelMessage.class);
        boolean processed = tradeService.handleTimeoutCancel(payload);
        LOGGER.info("秒杀取消消息处理完成 orderId:{} processed:{}", payload.getOrderId(), processed);
    }
}
