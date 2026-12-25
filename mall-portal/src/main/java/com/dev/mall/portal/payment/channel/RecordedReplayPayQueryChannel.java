package com.dev.mall.portal.payment.channel;

import com.alibaba.fastjson.JSONObject;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 录制回放查单通道（{@link PayQueryChannel} 的回放实现，P4-3）：从 JSONL 录制件逐单回放通道事实。
 *
 * <p>存在的理由：真实支付宝通道需要三项凭据，而本环境刻意不配（AGENTS 禁令）——回放通道让
 * 「通道返回什么」的判读逻辑可以在没有任何真凭据的环境里被端到端验证：同一套查单口、同一套
 * 失败关闭语义，事实源换成已录制的文件行。
 *
 * <p><b>事实源 = {@code mall.ops.pay-query.replay-file} 指向的 JSONL 文件</b>（缺省
 * {@code document/fixtures/pay-query-replay-sample.jsonl}），每行一个对象：
 * {@code order_sn / trade_status / amount / source_channel / recorded_at}（前三个必填）。
 * 按 {@code order_sn} 精确匹配；<b>未命中回 null（失败关闭），绝不猜、绝不静默换通道</b>——
 * 回放件没有的单，回放通道就该回答「不知道」。
 *
 * <p><b>档位 = 回放</b>：回放的是录制时的事实，不是实时事实；任何把回放结果当真通道验证通过的
 * 结论都是造假，证据面必须保留通道名 {@code replay} 与档位标注。
 */
@Component
@ConditionalOnProperty(name = "mall.ops.pay-query.channel", havingValue = "replay")
public class RecordedReplayPayQueryChannel implements PayQueryChannel {

    private final Path replayFile;

    /** orderSn → 事实的回放表；解析一次常驻（文件小，不值得做失效策略）。 */
    private volatile Map<String, Fact> replayTable;

    public RecordedReplayPayQueryChannel(
            @Value("${mall.ops.pay-query.replay-file:document/fixtures/pay-query-replay-sample.jsonl}")
            String replayFile) {
        this.replayFile = Paths.get(replayFile);
    }

    @Override
    public String name() {
        return "replay";
    }

    @Override
    public String tier() {
        return "回放";
    }

    /** 回放件在位且每一行可解析才算可用：坏行当场抛（带文件与行号），不带病回放。 */
    @Override
    public void ensureUsable() {
        loadReplayTable();
    }

    /** 按 {@code order_sn} 精确回放；未命中回 null（失败关闭，见类注）。 */
    @Override
    public Fact query(long orderId, String orderSn, BigDecimal localPayAmount, Integer orderStatus) {
        if (orderSn == null) {
            return null;
        }
        return loadReplayTable().get(orderSn);
    }

    private Map<String, Fact> loadReplayTable() {
        Map<String, Fact> table = replayTable;
        if (table != null) {
            return table;
        }
        synchronized (this) {
            if (replayTable == null) {
                replayTable = parseReplayFile(replayFile);
            }
            return replayTable;
        }
    }

    private static Map<String, Fact> parseReplayFile(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("回放件不存在：" + file + "（mall.ops.pay-query.replay-file）");
        }
        Map<String, Fact> table = new HashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("回放件读不到：" + file + "：" + ex.getMessage(), ex);
        }
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i).strip();
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue; // 空行与 # 注释行跳过
            }
            try {
                JSONObject line = JSONObject.parseObject(raw);
                String orderSn = line.getString("order_sn");
                String tradeStatus = line.getString("trade_status");
                String amount = line.getString("amount");
                if (orderSn == null || tradeStatus == null) {
                    throw new IllegalArgumentException("缺 order_sn 或 trade_status 字段");
                }
                table.put(orderSn, new Fact(tradeStatus, amount == null ? null : new BigDecimal(amount)));
            } catch (RuntimeException ex) {
                throw new IllegalStateException("回放件第 " + (i + 1) + " 行不可解析：" + file + "：" + ex.getMessage(), ex);
            }
        }
        return table;
    }
}
