package com.dev.mall.portal.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 查单通道端到端（P4-3）：{@code GET /internal/ops/payments/active-query} 与 {@code GET /channels}
 * 在 {@code mall.ops.pay-query.channel=replay} 下的真实形状。
 *
 * <p>验证三件事：① 回放命中——订单号在录制件里 ⇒ 事实透传 + channel=replay + channel_tier=回放
 * （「不配真凭据也能跑通回放」的本批验收，走的正是这发）；② 档位登记口——静态三行全集 +
 * active 两字段来自在场的回放通道；③ 回放件没有的单 ⇒ 409 该单无通道事实（失败关闭）。
 *
 * <p>通道选 replay 而不是 local：local 桩靠 ops_fault_injection 活动行供事实（别的 IT 在用那套），
 * 回放通道只需要一个仓内样例件，互不踩夹具。订单用 996_9xx 号段（避开 995_8xx / 997_xxx 段），
 * ⛔ 注意 SeckillGuardIT 有 oms_order id ≥ 980000 必须为 0 的全局断言，996_9xx 在线下，用完删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.ops.enabled=true",
        "mall.ops.pay-query.channel=replay",
        "mall.internal.token=it-p43replay-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.sentinel.eager=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@DisplayName("P4-3 查单通道端到端（replay 回放命中 / 档位登记 / 失败关闭）")
class PayQueryChannelEndpointIT {

    private static final String TOKEN = "it-p43replay-placeholder-not-a-secret";
    private static final String QUERY_PATH = "/internal/ops/payments/active-query";
    private static final String CHANNELS_PATH = "/internal/ops/payments/channels";
    private static final String TEST_ONLY_JWT_SECRET = "it-p43replay-" + UUID.randomUUID();

    private static final long ORDER_HIT_ID = 996_901L;
    private static final long ORDER_MISS_ID = 996_902L;
    private static final String ORDER_HIT_SN = "IT-P43-REPLAY-001"; // 与样例回放件第一行同号
    private static final String ORDER_MISS_SN = "IT-P43-REPLAY-404"; // 刻意不在录制件里

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    /** 回放件定位：surefire 工作目录可能是模块目录或仓库根，两处候选与 MallMysqlContainer 同法。 */
    private static String replayFile() {
        Path fromModule = Paths.get("..", "document", "fixtures", "pay-query-replay-sample.jsonl");
        Path fromRepo = Paths.get("document", "fixtures", "pay-query-replay-sample.jsonl");
        return Files.isRegularFile(fromModule) ? fromModule.toString() : fromRepo.toString();
    }

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        PortalItMiddleware.start();
        registry.add("spring.datasource.url", MallMysqlContainer::jdbcUrl);
        registry.add("spring.datasource.username", MallMysqlContainer::username);
        registry.add("spring.datasource.password", MallMysqlContainer::password);
        registry.add("mall.ops.pay-query.replay-file", PayQueryChannelEndpointIT::replayFile);
        registry.add("spring.data.redis.host", PortalItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(PortalItMiddleware.redisPort()));
        registry.add("spring.rabbitmq.host", PortalItMiddleware::rabbitHost);
        registry.add("spring.rabbitmq.port", () -> String.valueOf(PortalItMiddleware.rabbitPort()));
        registry.add("spring.rabbitmq.username", PortalItMiddleware::rabbitUsername);
        registry.add("spring.rabbitmq.password", PortalItMiddleware::rabbitPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");
        registry.add("sa-token.jwt-secret-key", () -> TEST_ONLY_JWT_SECRET);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM oms_order WHERE id IN (?, ?)", ORDER_HIT_ID, ORDER_MISS_ID);
    }

    private void seedOrder(long id, String orderSn, String payAmount) {
        jdbc.update("INSERT INTO oms_order (id, member_id, order_sn, create_time, status, pay_type, order_type,"
                        + " source_type, total_amount, pay_amount, confirm_status, delete_status, receiver_name, receiver_phone)"
                        + " VALUES (?, 996901, ?, NOW(), 0, 2, 0, 1, ?, ?, 0, 0, 'IT-P43', '19900099601')",
                id, orderSn, payAmount, payAmount);
    }

    @Test
    @DisplayName("① 回放命中：录制件里的订单号 ⇒ 事实透传 + channel=replay + channel_tier=回放")
    void replayHitPassesFactThroughWithChannelLabels() throws Exception {
        seedOrder(ORDER_HIT_ID, ORDER_HIT_SN, "88.00");

        mockMvc.perform(get(QUERY_PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", ORDER_HIT_SN).param("orderId", String.valueOf(ORDER_HIT_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.order_id").value((int) ORDER_HIT_ID))
                .andExpect(jsonPath("$.data.trade_status").value("TRADE_SUCCESS"))
                .andExpect(jsonPath("$.data.amount").value("88.00"))
                .andExpect(jsonPath("$.data.channel").value("replay"))
                .andExpect(jsonPath("$.data.channel_tier").value("回放"));
    }

    @Test
    @DisplayName("② 档位登记：静态三行全集（桩/未验/回放）+ active 两字段=在场的回放通道")
    void channelsRegistryListsAllThreeWithActiveReplay() throws Exception {
        mockMvc.perform(get(CHANNELS_PATH).header("X-Mall-Internal-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.channels.length()").value(3))
                .andExpect(jsonPath("$.data.channels[0].name").value("local"))
                .andExpect(jsonPath("$.data.channels[0].tier").value("桩"))
                .andExpect(jsonPath("$.data.channels[1].name").value("alipay"))
                .andExpect(jsonPath("$.data.channels[1].tier").value("未验"))
                .andExpect(jsonPath("$.data.channels[2].name").value("replay"))
                .andExpect(jsonPath("$.data.channels[2].tier").value("回放"))
                .andExpect(jsonPath("$.data.active").value("replay"))
                .andExpect(jsonPath("$.data.active_tier").value("回放"));
    }

    @Test
    @DisplayName("③ 回放件没有的单 ⇒ HTTP 200 + code=409 该单无通道事实（失败关闭，不猜）")
    void replayMissFailsClosed() throws Exception {
        seedOrder(ORDER_MISS_ID, ORDER_MISS_SN, "66.00");

        mockMvc.perform(get(QUERY_PATH).header("X-Mall-Internal-Token", TOKEN)
                        .param("orderSn", ORDER_MISS_SN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("CHANNEL_UNAVAILABLE")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("该单无通道事实")));
    }
}
