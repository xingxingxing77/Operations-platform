package com.dev.mall.admin.shared.observability;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class HttpMetricsHistogramConfig {

    @Bean
    MeterRegistryCustomizer<MeterRegistry> httpHistogramWindowCustomizer() {
        return registry -> registry.config()
                .meterFilter(MetricsSnapshotCollector.httpHistogramWindowFilter());
    }
}
