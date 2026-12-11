package com.fintech.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.Currency;
import com.fintech.ledger.service.SanctionsService;
import com.fintech.ledger.util.MoneyUtil;

class MoneyAndSanctionsTest {

    @Test
    void domesticTieredFeesHalfEven() {
        assertEquals("0.50", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("50.00"), Currency.USD, Currency.USD)));
        assertEquals("0.50", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("100.00"), Currency.USD, Currency.USD)));
        assertEquals("0.50", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("150.00"), Currency.USD, Currency.USD)));
        // 250 * 0.0025 = 0.625 -> HALF_EVEN rounds down to 0.62
        assertEquals("0.62", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("250.00"), Currency.USD, Currency.USD)));
        // 254 * 0.0025 = 0.635 -> HALF_EVEN rounds up to 0.64
        assertEquals("0.64", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("254.00"), Currency.USD, Currency.USD)));
        assertEquals("20.00", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("20000.00"), Currency.USD, Currency.USD)));
        assertEquals("50.00", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("60000.00"), Currency.USD, Currency.USD)));
    }

    @Test
    void fxFeesAndConversion() {
        assertEquals("6.50", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("1000.00"), Currency.USD, Currency.EUR)));
        assertEquals("1.00", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("50.00"), Currency.USD, Currency.EUR)));
        assertEquals("100.00", MoneyUtil.formatAmount(MoneyUtil.calculateFee(new BigDecimal("50000.00"), Currency.USD, Currency.EUR)));
        assertEquals("920.00", MoneyUtil.formatAmount(MoneyUtil.convertFx(new BigDecimal("1000.00"), new BigDecimal("0.920000"))));
    }

    @Test
    void sanctionsNormalizationAndPrefixMatching(@TempDir Path tempDir) throws Exception {
        Path csv = tempDir.resolve("sanctions.csv");
        String content = "entity_id,normalized_name,iban_prefix,country_code,risk_weight\n"
                + "WLIST-000001,SANCTIONED ENTITY ALPHA,XX99SANC,XX,100\n"
                + "WLIST-000002,HIGH RISK ENTITY BETA,XX88RISK,XX,60\n"
                + "WLIST-000003,NO IBAN ENTITY,,IR,90\n";
        Files.write(csv, content.getBytes(StandardCharsets.UTF_8));

        AppProperties props = new AppProperties();
        props.setSanctionsFile(csv.toString());

        SanctionsService service = new SanctionsService(props);
        service.loadWatchlist();

        assertEquals(3, service.getLoadedCount());
        assertEquals(100, service.matchName("  sanctioned   entity  alpha "));
        assertEquals(60, service.matchName("HIGH RISK ENTITY BETA"));
        assertEquals(100, service.matchIban("xx99sanc1234567890"));
        assertEquals(60, service.matchIban("XX88RISK00000000"));
        assertEquals(0, service.matchIban("US001234567890"));
        assertEquals(0, service.matchName("Regular Customer"));
    }
}
