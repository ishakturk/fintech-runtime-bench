package com.fintech.ledger.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MetricsConfig {

    @Bean
    public Counter clearingMessagesProcessedCounter(MeterRegistry meterRegistry) {
        // Micrometer Prometheus registry exports Counter "clearing_messages_processed"
        // as "clearing_messages_processed_total" in Prometheus exposition format.
        return Counter.builder("clearing_messages_processed")
                .description("Total number of clearing messages processed from payments.clearing.in")
                .register(meterRegistry);
    }
}
