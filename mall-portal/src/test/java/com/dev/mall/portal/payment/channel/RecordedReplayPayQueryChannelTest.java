package com.dev.mall.portal.payment.channel;

import com.dev.mall.portal.payment.channel.PayQueryChannel.Fact;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 回放查单通道的解析与失败关闭行为（纯 JUnit + 临时目录，不起 Spring）。
 *
 * <p>验证五件事：① 命中行逐字段映射成事实；② 未命中回 null（失败关闭，不猜）；
 * ③ 文件缺席时 ensureUsable 当场报（带配置键与路径）；④ 坏行报错带行号；
 * ⑤ 空行与 # 注释行跳过、amount 缺字段的行照收（amount=null）。
 * 回放件格式：每行一个 JSON 对象（order_sn / trade_status 必填），见样例件。
 */
class RecordedReplayPayQueryChannelTest {

    @TempDir
    Path tempDir;

    private RecordedReplayPayQueryChannel channelAt(String fileName, String content) throws Exception {
        Path file = tempDir.resolve(fileName);
        if (content != null) {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        }
        return new RecordedReplayPayQueryChannel(file.toString());
    }

    @Test
    @DisplayName("命中行逐字段映射：trade_status/amount 原样进 Fact")
    void hitRowMapsIntoFact() throws Exception {
        RecordedReplayPayQueryChannel channel = channelAt("replay.jsonl", """
                {"order_sn":"SN-001","trade_status":"TRADE_SUCCESS","amount":"88.00"}
                {"order_sn":"SN-002","trade_status":"WAIT_BUYER_PAY","amount":"25.50"}
                """);

        PayQueryChannel.Fact first = channel.query(1L, "SN-001", null, 0);
        assertThat(first.tradeStatus()).isEqualTo("TRADE_SUCCESS");
        assertThat(first.amount()).isEqualByComparingTo("88.00");
        assertThat(channel.query(2L, "SN-002", null, 0).tradeStatus()).isEqualTo("WAIT_BUYER_PAY");
    }

    @Test
    @DisplayName("未命中回 null（失败关闭）；orderSn 缺参也回 null")
    void missFailsClosed() throws Exception {
        RecordedReplayPayQueryChannel channel = channelAt("replay.jsonl",
                "{\"order_sn\":\"SN-001\",\"trade_status\":\"TRADE_SUCCESS\",\"amount\":\"88.00\"}\n");

        assertThat(channel.query(1L, "SN-999", null, 0)).isNull();
        assertThat(channel.query(1L, null, null, 0)).isNull();
    }

    @Test
    @DisplayName("文件缺席：ensureUsable 当场抛，报文里带配置键与路径")
    void missingFileThrowsLoudly() {
        RecordedReplayPayQueryChannel channel = new RecordedReplayPayQueryChannel(
                tempDir.resolve("absent.jsonl").toString());

        assertThatThrownBy(channel::ensureUsable)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("absent.jsonl")
                .hasMessageContaining("mall.ops.pay-query.replay-file");
    }

    @Test
    @DisplayName("坏行当场抛且带行号；空行与 # 注释行跳过不炸")
    void badLineReportsLineNumber() throws Exception {
        RecordedReplayPayQueryChannel good = channelAt("with-comments.jsonl", """

                # 上面是空行，这里是注释
                {"order_sn":"SN-001","trade_status":"TRADE_SUCCESS","amount":"1.00"}
                """);
        assertThatCode(good::ensureUsable).doesNotThrowAnyException();
        assertThat(good.query(1L, "SN-001", null, 0).amount()).isEqualByComparingTo("1.00");

        RecordedReplayPayQueryChannel bad = channelAt("bad.jsonl", """
                {"order_sn":"SN-001","trade_status":"TRADE_SUCCESS","amount":"1.00"}
                这不是JSON
                """);
        assertThatThrownBy(bad::ensureUsable)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("第 2 行");
    }

    @Test
    @DisplayName("amount 缺字段的行：事实保留 trade_status、amount 为 null")
    void missingAmountFieldYieldsNullAmount() throws Exception {
        RecordedReplayPayQueryChannel channel = channelAt("no-amount.jsonl",
                "{\"order_sn\":\"SN-001\",\"trade_status\":\"TRADE_CLOSED\"}\n");

        Fact fact = channel.query(1L, "SN-001", null, 0);
        assertThat(fact.tradeStatus()).isEqualTo("TRADE_CLOSED");
        assertThat(fact.amount()).isNull();
    }
}
