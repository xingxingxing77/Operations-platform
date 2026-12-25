package com.dev.mall.portal.payment.channel;

import com.alibaba.fastjson.JSONObject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * 查单事实录制钩子（P4-3）：把真通道的成功查单事实追加成 JSONL，供 {@code replay} 通道离线回放。
 *
 * <p><b>录制是旁路</b>：写文件失败只留告警，绝不让查单事实本身失败——录制缺一两条只是回放少一行，
 * 不值得为它引入新的失败面。落点由 {@code mall.ops.pay-query.record-file} 配置（缺省
 * {@code document/fixtures/pay-query-recordings.jsonl}）；文件不存在自动创建，逐行追加不覆盖。
 *
 * <p>只有 {@code alipay} 通道的成功响应会走到这里——桩与回放通道本身不产生新事实，无可录。
 */
@Component
public class PayQueryRecorder {

    private static final Logger LOGGER = LoggerFactory.getLogger(PayQueryRecorder.class);

    private final Path recordFile;

    public PayQueryRecorder(@Value("${mall.ops.pay-query.record-file:document/fixtures/pay-query-recordings.jsonl}")
                            String recordFile) {
        this.recordFile = Paths.get(recordFile);
    }

    /** 追加一行录制事实；任何 IO 失败只告警不抛（见类注：录制是旁路）。 */
    public synchronized void record(String orderSn, String tradeStatus, String amount, String recordedAt) {
        JSONObject line = new JSONObject();
        line.put("order_sn", orderSn);
        line.put("trade_status", tradeStatus);
        line.put("amount", amount);
        line.put("source_channel", "alipay");
        line.put("recorded_at", recordedAt);
        try {
            Path parent = recordFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(recordFile, line.toJSONString() + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ex) {
            LOGGER.warn("查单事实录制失败（旁路，不影响查单）orderSn={} file={} err={}",
                    orderSn, recordFile, ex.getMessage());
        }
    }
}
