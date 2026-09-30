package com.dev.mall.service;

import com.dev.mall.dto.AiQueryParam;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 批76 · 判据⑧ —— **P99 增耗**，口径由用户 2026-09-30 19:3x 定死：
 *
 * <blockquote>量<b>四道闸门的纯开销</b>：同一个结构化查询对象，「过闸门 / 不过闸门」的耗时差。
 * ⛔ 不含 DB 往返、⛔ 不含 LLM 生成。</blockquote>
 *
 * <p>本机裸循环（不是 JMH：这里要的是一条能落在日志里、随时能复跑的读数，不是微基准论文）。
 * 阳性对照 = 同一段循环体**只少掉那次 {@code check()} 调用** —— 不然把 JIT/循环本身的开销
 * 也算进"闸门开销"里，数字就没有意义。
 *
 * <p>🔴 阈值 5 ms 相对实测是 <b>三个数量级</b>的余量，所以它不会因为机器忙就抖动 ——
 * 但真把闸门写成"每次查库/联网"那种形状，它会立刻红。
 */
class AiQueryGateP99Test {

    private static final int WARMUP = 2_000;
    private static final int N = 5_000;
    /** 用户拍板的口径阈值。 */
    private static final double BUDGET_MS = 5.0;

    @Test
    void gateOverheadP99IsUnderBudget() {
        AiQueryParam query = validQuery();

        // 阳性对照：同一循环、只少掉闸门调用
        long[] withoutGate = measure(() -> null);
        long[] withGate = measure(() -> AiQueryGate.check(query));

        double offP99 = p99Ms(withoutGate);
        double onP99 = p99Ms(withGate);
        double overhead = onP99 - offP99;

        System.out.printf(
                "[A6.1 判据⑧] N=%d warmup=%d | 不过闸门 P50=%.4fms P99=%.4fms | 过闸门 P50=%.4fms P99=%.4fms | 增耗(P99差)=%.4fms | 预算=%.1fms%n",
                N, WARMUP, p50Ms(withoutGate), offP99, p50Ms(withGate), onP99, overhead, BUDGET_MS);

        // 顺带留一条形状读数：生产白名单那条路径必须真的是"放行"
        assertThat(AiQueryGate.check(query).passed()).isTrue();
        assertThat(overhead).as("四道闸门的 P99 增耗").isLessThan(BUDGET_MS);
    }

    private static long[] measure(Supplier<?> body) {
        for (int i = 0; i < WARMUP; i++) {
            body.get();
        }
        long[] samples = new long[N];
        for (int i = 0; i < N; i++) {
            long t0 = System.nanoTime();
            body.get();
            samples[i] = System.nanoTime() - t0;
        }
        Arrays.sort(samples);
        return samples;
    }

    private static double p50Ms(long[] sorted) {
        return sorted[sorted.length / 2] / 1_000_000.0;
    }

    private static double p99Ms(long[] sorted) {
        return sorted[(int) Math.floor(sorted.length * 0.99)] / 1_000_000.0;
    }

    /** 一个**打满四道闸门**的合法对象：白名单 + 过滤 + 排序 + limit 都走到。 */
    private static AiQueryParam validQuery() {
        AiQueryParam p = new AiQueryParam();
        p.setView("v_ai_product_overview");
        p.setColumns(List.of("product_id", "product_name", "price", "sale"));
        AiQueryParam.Filter f = new AiQueryParam.Filter();
        f.setCol("product_name");
        f.setOp("like");
        f.setValue("%耳机%");
        AiQueryParam.Filter f2 = new AiQueryParam.Filter();
        f2.setCol("stock");
        f2.setOp("gt");
        f2.setValue(0);
        p.setFilters(List.of(f, f2));
        AiQueryParam.OrderBy o = new AiQueryParam.OrderBy();
        o.setCol("sale");
        o.setDir("desc");
        p.setOrderBy(List.of(o));
        p.setLimit(50);
        return p;
    }
}
