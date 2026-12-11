package com.fintech.ledger.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.domain.Currency;
import com.fintech.ledger.domain.MoneyUtil;
import io.micrometer.core.instrument.Counter;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class ClearingConsumerService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ClearingConsumerService.class);
    private static final String CLEARING_TOPIC = "payments.clearing.in";
    private static final BigDecimal DEFAULT_AMOUNT = new BigDecimal("100.00");

    private final AppProperties properties;
    private final SanctionsService sanctionsService;
    private final FeeCalculator feeCalculator;
    private final ObjectMapper objectMapper;
    private final Counter clearingMessagesProcessedCounter;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile KafkaConsumer<String, String> consumer;
    private volatile Thread workerThread;

    public ClearingConsumerService(
            AppProperties properties,
            SanctionsService sanctionsService,
            FeeCalculator feeCalculator,
            ObjectMapper objectMapper,
            Counter clearingMessagesProcessedCounter
    ) {
        this.properties = properties;
        this.sanctionsService = sanctionsService;
        this.feeCalculator = feeCalculator;
        this.objectMapper = objectMapper;
        this.clearingMessagesProcessedCounter = clearingMessagesProcessedCounter;
    }

    @Override
    public void start() {
        if (!properties.isConsumerMode() || properties.aotTraining()) {
            return;
        }
        if (!running.compareAndSet(false, true)) {
            return;
        }

        workerThread = Thread.ofPlatform()
                .name("clearing-consumer")
                .daemon(true)
                .start(this::runLoop);

        log.info("Started async clearing consumer on topic {} (brokers={}, group={})",
                CLEARING_TOPIC, properties.kafkaBrokers(), properties.kafkaGroupId());
    }

    private void runLoop() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, properties.kafkaBrokers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, properties.kafkaGroupId());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");

        try (KafkaConsumer<String, String> kafkaConsumer = new KafkaConsumer<>(props)) {
            this.consumer = kafkaConsumer;
            kafkaConsumer.subscribe(List.of(CLEARING_TOPIC));

            while (running.get()) {
                try {
                    ConsumerRecords<String, String> records = kafkaConsumer.poll(Duration.ofMillis(250));
                    if (records.isEmpty()) {
                        continue;
                    }

                    int batchProcessed = 0;
                    for (ConsumerRecord<String, String> record : records) {
                        processRecord(record.value());
                        batchProcessed++;
                    }

                    if (batchProcessed > 0) {
                        clearingMessagesProcessedCounter.increment(batchProcessed);
                        kafkaConsumer.commitSync();
                    }
                } catch (WakeupException ex) {
                    if (!running.get()) {
                        break;
                    }
                } catch (Exception ex) {
                    log.warn("Error in clearing consumer poll/commit loop: {}", ex.getMessage());
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            this.consumer = null;
            running.set(false);
            log.info("Async clearing consumer stopped");
        }
    }

    private void processRecord(String payload) {
        if (payload == null || payload.isBlank()) {
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(payload);
            String fromOwner = firstText(root, "from_owner_name", "sender_name", "owner_name");
            String toOwner = firstText(root, "to_owner_name", "receiver_name");
            String counterparty = firstText(root, "counterparty_name", "counterparty");
            String fromIban = firstText(root, "from_iban", "sender_iban", "iban");
            String toIban = firstText(root, "to_iban", "receiver_iban");

            Currency sourceCurrency = parseCurrencyOrDefault(
                    firstText(root, "source_currency", "currency"),
                    Currency.USD
            );
            Currency targetCurrency = parseCurrencyOrDefault(
                    firstText(root, "target_currency"),
                    sourceCurrency
            );
            BigDecimal amount = parseAmountOrDefault(root.get("amount"));

            // Execute inline 50k sanctions screening and exact BigDecimal tiered fee calculation
            int riskWeight = sanctionsService.screen(fromOwner, toOwner, counterparty, fromIban, toIban);
            BigDecimal fee = feeCalculator.calculateFee(amount, sourceCurrency, targetCurrency);
            if (riskWeight < 0 || fee.signum() < 0) {
                log.debug("Unexpected clearing result weight={} fee={}", riskWeight, fee);
            }
        } catch (Exception ex) {
            log.debug("Skipping malformed clearing message: {}", ex.getMessage());
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.get(key);
            if (child != null && !child.isNull()) {
                String value = child.asText();
                if (!value.isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static Currency parseCurrencyOrDefault(String raw, Currency fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Currency.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }

    private static BigDecimal parseAmountOrDefault(JsonNode amountNode) {
        if (amountNode == null || amountNode.isNull()) {
            return DEFAULT_AMOUNT;
        }
        try {
            BigDecimal parsed = MoneyUtil.scaleMoney(new BigDecimal(amountNode.asText().trim()));
            return parsed.compareTo(BigDecimal.ZERO) > 0 ? parsed : DEFAULT_AMOUNT;
        } catch (Exception ex) {
            return DEFAULT_AMOUNT;
        }
    }

    @Override
    public void stop() {
        running.set(false);
        KafkaConsumer<String, String> active = this.consumer;
        if (active != null) {
            active.wakeup();
        }
        Thread thread = this.workerThread;
        if (thread != null) {
            try {
                thread.join(5000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }
}
