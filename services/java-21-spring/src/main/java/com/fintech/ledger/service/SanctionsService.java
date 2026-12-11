package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.SanctionEntry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

@Service
public class SanctionsService {

    private static final Logger log = LoggerFactory.getLogger(SanctionsService.class);

    private final AppProperties properties;

    // Retain all 50,000 SanctionEntry records in memory for consistent cross-runtime memory footprint
    private List<SanctionEntry> entries = List.of();
    private Map<String, Integer> nameIndex = Map.of();
    private Map<String, Integer> ibanPrefixIndex = Map.of();
    private int[] ibanPrefixLengths = new int[0];

    public SanctionsService(AppProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    public void loadWatchlist() {
        Path path = Path.of(properties.sanctionsFile());
        if (!Files.exists(path)) {
            throw new IllegalStateException("Sanctions watchlist file not found at: " + path.toAbsolutePath());
        }

        long startNanos = System.nanoTime();
        List<SanctionEntry> loadedEntries = new ArrayList<>(50_000);
        Map<String, Integer> names = new HashMap<>(65_536);
        Map<String, Integer> ibans = new HashMap<>(32_768);
        TreeSet<Integer> prefixLengths = new TreeSet<>();

        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                throw new IllegalStateException("Sanctions watchlist file is empty: " + path);
            }

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] cols = line.split(",", -1);
                if (cols.length < 5) {
                    continue;
                }

                String entityId = unquote(cols[0]).trim();
                String normalizedName = normalize(unquote(cols[1]));
                String ibanPrefix = normalizeIban(unquote(cols[2]));
                String countryCode = unquote(cols[3]).trim().toUpperCase(Locale.ROOT);
                int riskWeight = Integer.parseInt(unquote(cols[4]).trim());

                SanctionEntry entry = new SanctionEntry(entityId, normalizedName, ibanPrefix, countryCode, riskWeight);
                loadedEntries.add(entry);

                if (!normalizedName.isEmpty()) {
                    names.merge(normalizedName, riskWeight, Math::max);
                }
                if (!ibanPrefix.isEmpty()) {
                    ibans.merge(ibanPrefix, riskWeight, Math::max);
                    prefixLengths.add(ibanPrefix.length());
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load sanctions watchlist from " + path, ex);
        }

        this.entries = Collections.unmodifiableList(loadedEntries);
        this.nameIndex = Collections.unmodifiableMap(names);
        this.ibanPrefixIndex = Collections.unmodifiableMap(ibans);
        this.ibanPrefixLengths = prefixLengths.stream().mapToInt(Integer::intValue).toArray();

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        log.info(
                "Loaded {} sanctions entries ({} unique names, {} IBAN prefixes) from {} in {} ms",
                this.entries.size(),
                this.nameIndex.size(),
                this.ibanPrefixIndex.size(),
                path,
                elapsedMs
        );
    }

    public int getLoadedCount() {
        return entries.size();
    }

    public int screen(
            String fromOwnerName,
            String toOwnerName,
            String counterpartyName,
            String fromIban,
            String toIban
    ) {
        int maxWeight = 0;
        maxWeight = Math.max(maxWeight, matchName(fromOwnerName));
        maxWeight = Math.max(maxWeight, matchName(toOwnerName));
        maxWeight = Math.max(maxWeight, matchName(counterpartyName));
        maxWeight = Math.max(maxWeight, matchIban(fromIban));
        maxWeight = Math.max(maxWeight, matchIban(toIban));
        return maxWeight;
    }

    public int matchName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return 0;
        }
        String normalized = normalize(rawName);
        if (normalized.isEmpty()) {
            return 0;
        }
        Integer weight = nameIndex.get(normalized);
        return weight != null ? weight : 0;
    }

    public int matchIban(String rawIban) {
        if (rawIban == null || rawIban.isBlank() || ibanPrefixLengths.length == 0) {
            return 0;
        }
        String normalized = normalizeIban(rawIban);
        if (normalized.isEmpty()) {
            return 0;
        }
        int maxWeight = 0;
        for (int len : ibanPrefixLengths) {
            if (normalized.length() < len) {
                break;
            }
            Integer weight = ibanPrefixIndex.get(normalized.substring(0, len));
            if (weight != null && weight > maxWeight) {
                maxWeight = weight;
            }
        }
        return maxWeight;
    }

    public static String normalize(String input) {
        if (input == null) {
            return "";
        }
        int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        boolean inWhitespace = true;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!inWhitespace) {
                    sb.append(' ');
                    inWhitespace = true;
                }
            } else {
                sb.append(Character.toUpperCase(c));
                inWhitespace = false;
            }
        }
        if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == ' ') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }

    private static String normalizeIban(String input) {
        if (input == null) {
            return "";
        }
        int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toUpperCase(c));
            }
        }
        return sb.toString();
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
