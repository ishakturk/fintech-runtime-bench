package com.fintech.ledger;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.service.FeeCalculator;
import com.fintech.ledger.service.MoneyFormat;
import com.fintech.ledger.service.SanctionsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FinancialRulesTest {

    private final FeeCalculator feeCalculator = new FeeCalculator();

    @Test
    void domesticTieredFeesAndBankersRounding() {
        assertEquals("0.50", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("50.00"), Currency.USD, Currency.USD)));
        assertEquals("0.50", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("100.00"), Currency.USD, Currency.USD)));
        assertEquals("0.50", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("150.00"), Currency.USD, Currency.USD)));
        assertEquals("0.62", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("250.00"), Currency.USD, Currency.USD)));
        assertEquals("0.64", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("254.00"), Currency.USD, Currency.USD)));
        assertEquals("20.00", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("20000.00"), Currency.USD, Currency.USD)));
        assertEquals("50.00", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("60000.00"), Currency.USD, Currency.USD)));
    }

    @Test
    void crossCurrencyFxFeesAndClamping() {
        assertEquals("1.00", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("50.00"), Currency.USD, Currency.EUR)));
        assertEquals("6.50", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("1000.00"), Currency.USD, Currency.EUR)));
        assertEquals("100.00", MoneyFormat.formatMoney(feeCalculator.calculateFee(new BigDecimal("50000.00"), Currency.USD, Currency.EUR)));
    }

    @Test
    void sanctionsNormalizationAndIbanPrefixMatching(@TempDir Path tempDir) throws Exception {
        Path csv = tempDir.resolve("sanctions.csv");
        Files.writeString(csv, """
                entity_id,normalized_name,iban_prefix,country_code,risk_weight
                WLIST-000001,SANCTIONED ENTITY ALPHA,XX99SANC,XX,100
                WLIST-000002,HIGH RISK ENTITY BETA,XX88RISK,XX,60
                WLIST-000003,LONG PREFIX CORP,IR42W00005,IR,90
                """);

        AppProperties props = new AppProperties(
                "java-21-spring",
                "api",
                csv.toString(),
                50,
                true,
                new AppProperties.Kafka("localhost:9092", "clearing-worker")
        );
        SanctionsService sanctions = new SanctionsService(props);
        sanctions.loadWatchlist();

        assertEquals(3, sanctions.getLoadedCount());
        assertEquals(100, sanctions.screen("Regular", "Merchant", "  sanctioned   entity\talpha  ", "US00123", "US00456"));
        assertEquals(60, sanctions.screen("Regular", "Merchant", "HIGH RISK ENTITY BETA", "US00123", "US00456"));
        assertEquals(90, sanctions.screen("Clean A", "Clean B", null, "ir42w00005999999999", "US00456"));
        assertEquals(0, sanctions.screen("Clean A", "Clean B", "Clean C", "US00123", "EU00456"));
    }
}
