package com.fintech.ledger.service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.domain.SanctionEntry;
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

    private final List<SanctionEntry> entries;
    private final Map<String, Integer> nameRiskMap;
    private final Map<String, Integer> ibanPrefixRiskMap;
    private final int[] ibanPrefixLengths;

    public SanctionsService(AppProperties properties) {
        Path path = Path.of(properties.sanctionsFile());
        if (!Files.exists(path)) {
            if (properties.aotTraining()) {
                log.info("AOT_TRAINING=true and sanctions file {} not found; initializing empty watchlist", path);
                this.entries = List.of();
                this.nameRiskMap = Map.of();
                this.ibanPrefixRiskMap = Map.of();
                this.ibanPrefixLengths = new int[0];
                return;
            }
            throw new IllegalStateException("Sanctions watchlist file not found: " + path);
        }

        List<SanctionEntry> loaded = new ArrayList<>(50_000);
        Map<String, Integer> names = new HashMap<>(65_536);
        Map<String, Integer> ibanPrefixes = new HashMap<>(32_768);
        TreeSet<Integer> prefixLengths = new TreeSet<>();

        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null) {
                throw new IllegalStateException("Sanctions watchlist file is empty: " + path);
            }

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] parts = parseCsvLine(line);
                if (parts.length < 5) {
                    continue;
                }
                String entityId = parts[0].trim();
                String normalizedName = normalizeName(parts[1]);
                String ibanPrefix = normalizeIban(parts[2]);
                String countryCode = parts[3].trim().toUpperCase(Locale.ROOT);
                int riskWeight = Integer.parseInt(parts[4].trim());

                SanctionEntry entry = new SanctionEntry(
                        entityId,
                        normalizedName,
                        ibanPrefix,
                        countryCode,
                        riskWeight
                );
                loaded.add(entry);

                if (!normalizedName.isEmpty()) {
                    names.merge(normalizedName, riskWeight, Math::max);
                }
                if (!ibanPrefix.isEmpty()) {
                    ibanPrefixes.merge(ibanPrefix, riskWeight, Math::max);
                    prefixLengths.add(ibanPrefix.length());
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load sanctions watchlist from " + path, ex);
        }

        this.entries = Collections.unmodifiableList(loaded);
        this.nameRiskMap = Collections.unmodifiableMap(names);
        this.ibanPrefixRiskMap = Collections.unmodifiableMap(ibanPrefixes);
        this.ibanPrefixLengths = prefixLengths.stream().mapToInt(Integer::intValue).toArray();

        log.info("Loaded {} sanctions watchlist entries ({} unique names, {} IBAN prefixes) from {}",
                this.entries.size(), this.nameRiskMap.size(), this.ibanPrefixRiskMap.size(), path);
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
        int maxRisk = 0;
        maxRisk = Math.max(maxRisk, matchName(fromOwnerName));
        maxRisk = Math.max(maxRisk, matchName(toOwnerName));
        maxRisk = Math.max(maxRisk, matchName(counterpartyName));
        maxRisk = Math.max(maxRisk, matchIban(fromIban));
        maxRisk = Math.max(maxRisk, matchIban(toIban));
        return maxRisk;
    }

    private int matchName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return 0;
        }
        String normalized = normalizeName(rawName);
        if (normalized.isEmpty()) {
            return 0;
        }
        return nameRiskMap.getOrDefault(normalized, 0);
    }

    private int matchIban(String rawIban) {
        if (rawIban == null || rawIban.isBlank() || ibanPrefixLengths.length == 0) {
            return 0;
        }
        String normalized = normalizeIban(rawIban);
        int len = normalized.length();
        int maxRisk = 0;
        for (int prefixLen : ibanPrefixLengths) {
            if (len < prefixLen) {
                break;
            }
            Integer weight = ibanPrefixRiskMap.get(normalized.substring(0, prefixLen));
            if (weight != null && weight > maxRisk) {
                maxRisk = weight;
            }
        }
        return maxRisk;
    }

    public static String normalizeName(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        boolean prevSpace = true;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(Character.toUpperCase(c));
                prevSpace = false;
            }
        }
        int sbLen = sb.length();
        if (sbLen > 0 && sb.charAt(sbLen - 1) == ' ') {
            sb.setLength(sbLen - 1);
        }
        return sb.toString();
    }

    public static String normalizeIban(String input) {
        if (input == null || input.isEmpty()) {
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

    private static String[] parseCsvLine(String line) {
        // Fast path for unquoted 5-column CSV lines generated by generate_watchlist.py
        if (line.indexOf('"') < 0) {
            return line.split(",", -1);
        }
        List<String> fields = new ArrayList<>(5);
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        fields.add(current.toString());
        return fields.toArray(String[]::new);
    }
}
