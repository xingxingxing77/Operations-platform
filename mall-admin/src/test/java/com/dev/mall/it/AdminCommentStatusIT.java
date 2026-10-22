package com.dev.mall.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 管理端 {@code POST /comment/{id}/status} 的接口契约：成功时返回受影响行数（{@code int count}）；
 * 影响行数为 0（id 不存在，或重复置同一状态）时返回 409 + 具名错误码
 * {@code COMMENT_STATUS_NOT_CHANGED}，而不是 200。
 *
 * <p>为什么要钉住这个契约：接口曾无条件返回 {@code success(null)}——影响行数不上抛、id 不存在也是 200，
 * 前端只能把「200 即改成功」当真，「改了一条不存在的评价」与「真的改成了」在响应上完全同形。
 * 本类覆盖三个场景：
 * <ol>
 *   <li>合法修改 ⇒ 200 + {@code data=1} + 库里 show_status 真的翻转（没有这一条，
 *       后两个 409 用例即使通过也可能只是路径写错之类的无关原因，证明不了接口真的在改数据）；</li>
 *   <li>id 不存在 ⇒ 409 + 具名错误码 + 零写入（夹具行的 show_status 逐值不变）；</li>
 *   <li>重复置同一状态 ⇒ 409 + 同一错误码（MySQL 对"值没变"的 UPDATE 记 0 行；若驱动改成
 *       返回匹配行数的语义，这个用例会失败——那正是本类要暴露的契约缺口，不是可以绕过的噪声）。</li>
 * </ol>
 *
 * <p>夹具 id 用 997_35x 号段（集成测试夹具的保留号段），{@code @AfterEach} 删净。
 */
@Tag("integration")
@ActiveProfiles("it")
@SpringBootTest(properties = {
        "mall.internal.token=it-h4-comment-status-placeholder-not-a-secret",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "management.tracing.enabled=false",
})
@AutoConfigureMockMvc
@Import(AdminItAuthSeam.class) // 接口位于 /comment/** 的登录守卫之下，业务用例必须带登录态才能调通
class AdminCommentStatusIT {

    private static final String TEST_ONLY_JWT_SECRET = "it-h4-" + UUID.randomUUID();
    private static final long PRODUCT_ID = 997_301L;
    private static final long COMMENT = 997_350L;
    private static final long COMMENT_MISSING = 997_359L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void middleware(DynamicPropertyRegistry registry) {
        AdminItMiddleware.start();
        registry.add("spring.datasource.url", AdminItMiddleware::jdbcUrl);
        registry.add("spring.datasource.username", AdminItMiddleware::username);
        registry.add("spring.datasource.password", AdminItMiddleware::password);
        registry.add("spring.data.redis.host", AdminItMiddleware::redisHost);
        registry.add("spring.data.redis.port", () -> String.valueOf(AdminItMiddleware.redisPort()));
        registry.add("SA_TOKEN_JWT_SECRET", () -> TEST_ONLY_JWT_SECRET);
    }

    @BeforeEach
    void fixture() throws Exception {
        removeFixtures();
        update("INSERT INTO pms_comment (id, product_id, member_id, order_item_id, member_nick_name, product_name,"
                + " star, create_time, show_status, content) VALUES ("
                + COMMENT + ", " + PRODUCT_ID + ", 998999001, 997450, 'IT-昵称-状态', 'IT-商品-降噪耳机',"
                + " 5, NOW(), 1, 'IT-正文-H4')");
    }

    @AfterEach
    void cleanup() throws Exception {
        removeFixtures();
        assertThat(countFixtures()).as("只还原自己造的行").isZero();
    }

    @Test
    @DisplayName("阳性：合法修改 ⇒ 200 + data=1 + 库里真的翻了")
    void validChangeReturnsCountOneAndWritesThrough() throws Exception {
        MvcResult ok = mockMvc.perform(post("/comment/" + COMMENT + "/status")
                .param("showStatus", "0")).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(ok.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(body.path("data").asInt()).as("回的就是影响行数（H-4：改为回 int count）").isEqualTo(1);
        assertThat(showStatusOf(COMMENT)).as("库里必须真的翻过去（⛔ 不只信响应）").isZero();
    }

    @Test
    @DisplayName("不存在 id ⇒ 409 + COMMENT_STATUS_NOT_CHANGED + 零写")
    void missingIdIsRejectedWith409AndZeroWrite() throws Exception {
        int before = showStatusOf(COMMENT);
        MvcResult denied = mockMvc.perform(post("/comment/" + COMMENT_MISSING + "/status")
                .param("showStatus", "0")).andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(denied.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(409);
        assertThat(body.path("message").asText()).contains("COMMENT_STATUS_NOT_CHANGED");
        assertThat(showStatusOf(COMMENT)).as("零写：别的行一个字都不许动").isEqualTo(before);
    }

    @Test
    @DisplayName("重复置同一状态 ⇒ 0 行 ⇒ 409 + COMMENT_STATUS_NOT_CHANGED")
    void repeatingSameStatusIsRejectedWith409() throws Exception {
        // 先把库摁在 show_status=1（夹具默认即 1；显式 UPDATE 一次让"当前态"不依赖插入默认值）
        update("UPDATE pms_comment SET show_status = 1 WHERE id = " + COMMENT);
        MvcResult denied = mockMvc.perform(post("/comment/" + COMMENT + "/status")
                .param("showStatus", "1")).andReturn();
        assertThat(denied.getResponse().getStatus()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(denied.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(409);
        assertThat(body.path("message").asText()).contains("COMMENT_STATUS_NOT_CHANGED");
    }

    // ===== 夹具 =====

    private int showStatusOf(long commentId) throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT show_status FROM pms_comment WHERE id = ?")) {
            ps.setLong(1, commentId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("夹具行必须在场：%s", commentId).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private void removeFixtures() throws Exception {
        update("DELETE FROM pms_comment WHERE id IN (" + COMMENT + "," + COMMENT_MISSING + ")");
    }

    private int countFixtures() throws Exception {
        try (Connection c = AdminItMiddleware.connect();
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM pms_comment WHERE id IN ("
                     + COMMENT + "," + COMMENT_MISSING + ")")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void update(String sql) throws Exception {
        try (Connection c = AdminItMiddleware.connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
