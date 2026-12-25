package com.dev.mall.admin.ai.dto;

import com.dev.mall.admin.ai.service.AiQueryGate;

import com.dev.mall.admin.ai.dto.AiQueryParam;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 查询闸门 {@link AiQueryGate} 的性能预算测试：四道校验的 P99 增耗必须小于 {@link #BUDGET_MS} 毫秒。
 *
 * <p>只度量闸门本身的纯开销：对同一个结构化查询对象，比较「执行闸门校验」与「不执行校验」
 * 两种循环的耗时差；不含数据库往返，也不含 LLM 生成时间。
 *
 * <p>用普通循环计时而非 JMH：这里要的是一条能直接打印到输出、随时可复跑的读数，不是微基准级精度。
 * 对照组与实验组共用同一段循环体，唯一差别是少掉那次 {@code check()} 调用——否则 JIT 与循环
 * 本身的开销会被算进「闸门开销」，数字失去意义。
 *
 * <p>5 ms 阈值相对实测值有三个数量级的余量，机器繁忙不会造成误报；
 * 但若闸门被改成每次查库或联网的形状，这条测试会立即失败。
 */
class AiQueryGateP99Test {

    private static final int WARMUP = 2_000;
    private static final int N = 5_000;
    /** 性能预算阈值：闸门引入的 P99 额外耗时不得超过该毫秒数。 */
    private static final double BUDGET_MS = 5.0;

    @Test
    void gateOverheadP99IsUnderBudget() {
        AiQueryParam query = validQuery();

        // 对照组：同一段循环体，只去掉闸门调用，用于扣除循环本身的耗时
        long[] withoutGate = measure(() -> null);
        long[] withGate = measure(() -> AiQueryGate.check(query));

        double offP99 = p99Ms(withoutGate);
        double onP99 = p99Ms(withGate);
        double overhead = onP99 - offP99;

        System.out.printf(
                "[A6.1 判据⑧] N=%d warmup=%d | 不过闸门 P50=%.4fms P99=%.4fms | 过闸门 P50=%.4fms P99=%.4fms | 增耗(P99差)=%.4fms | 预算=%.1fms%n",
                N, WARMUP, p50Ms(withoutGate), offP99, p50Ms(withGate), onP99, overhead, BUDGET_MS);

        // 顺带验证基本行为：命中白名单的合法查询必须真的被"放行"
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
