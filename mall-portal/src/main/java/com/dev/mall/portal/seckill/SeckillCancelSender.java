package com.dev.mall.portal.seckill;

import com.dev.mall.portal.domain.QueueEnum;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 秒杀超时取消消息发送者。
 * 刻意不注册全局 Jackson 转换器：老队列 mall.order.cancel 在途的是 Java 序列化的裸 Long，
 * 全局换掉会在上线瞬间反序列化失败，所以这里自己写 JSON 字节直接 send。
 */
@Component
public class SeckillCancelSender {
    private static final Logger LOGGER = LoggerFactory.getLogger(SeckillCancelSender.class);

    @Autowired
    private AmqpTemplate amqpTemplate;
    @Autowired
    private ObjectMapper objectMapper;

    public void sendDelayCancel(SeckillCancelMessage payload, long delayMs) throws Exception {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setExpiration(String.valueOf(delayMs));
        Message message = new Message(objectMapper.writeValueAsBytes(payload), properties);
        amqpTemplate.send(QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getExchange(),
                QueueEnum.QUEUE_TTL_SECKILL_CANCEL.getRouteKey(), message);
        LOGGER.info("已投递秒杀超时取消 orderId:{} delayMs:{}", payload.getOrderId(), delayMs);
    }
}
