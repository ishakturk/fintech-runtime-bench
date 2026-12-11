package com.fintech.ledger.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fintech.ledger.config.AppProperties;
import com.fintech.ledger.model.SanctionEntry;

@Service
public class SanctionsService {

    private static final Logger log = LoggerFactory.getLogger(SanctionsService.class);

    private final AppProperties properties;

    // Retain all loaded SanctionEntry objects in memory as required by the benchmark specification.
    private List<SanctionEntry> entries = Collections.emptyList();
    private Map<String, Integer> nameIndex = Collections.emptyMap();
    private Map<String, Integer> ibanPrefixIndex = Collections.emptyMap();
    private int[] ibanPrefixLengths = new int[0];

    public SanctionsService(AppProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    public void loadWatchlist() {
        Path path = Paths.get(properties.getSanctionsFile());
        if (!Files.exists(path)) {
            throw new IllegalStateException("Sanctions watchlist file not found at: " + path.toAbsolutePath());
        }

        List<SanctionEntry> loaded = new ArrayList<SanctionEntry>(50000);
        Map<String, Integer> names = new HashMap<String, Integer>(65536);
        Map<String, Integer> prefixes = new HashMap<String, Integer>(32768);
        Set<Integer> lengths = new HashSet<Integer>();

        long startMs = System.currentTimeMillis();
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line = reader.readLine(); // skip header
            if (line == null) {
                throw new IllegalStateException("Sanctions watchlist CSV is empty: " + path.toAbsolutePath());
            }

            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                String[] cols = splitCsvLine(line);
                if (cols.length < 5) {
                    continue;
                }
                String entityId = cols[0].trim();
                String normalizedName = normalizeText(cols[1]);
                String ibanPrefix = normalizeIban(cols[2]);
                String countryCode = cols[3].trim().toUpperCase();
                int riskWeight = Integer.parseInt(cols[4].trim());

                SanctionEntry entry = new SanctionEntry(entityId, normalizedName, ibanPrefix, countryCode, riskWeight);
                loaded.add(entry);

                if (!normalizedName.isEmpty()) {
                    Integer existing = names.get(normalizedName);
                    if (existing == null || riskWeight > existing.intValue()) {
                        names.put(normalizedName, Integer.valueOf(riskWeight));
                    }
                }
                if (!ibanPrefix.isEmpty()) {
                    Integer existing = prefixes.get(ibanPrefix);
                    if (existing == null || riskWeight > existing.intValue()) {
                        prefixes.put(ibanPrefix, Integer.valueOf(riskWeight));
                    }
                    lengths.add(Integer.valueOf(ibanPrefix.length()));
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load sanctions watchlist from " + path.toAbsolutePath(), ex);
        }

        int[] lenArr = new int[lengths.size()];
        int idx = 0;
        for (Integer len : lengths) {
            lenArr[idx++] = len.intValue();
        }
        Arrays.sort(lenArr);

        this.entries = Collections.unmodifiableList(loaded);
        this.nameIndex = Collections.unmodifiableMap(names);
        this.ibanPrefixIndex = Collections.unmodifiableMap(prefixes);
        this.ibanPrefixLengths = lenArr;

        log.info(
                "Loaded {} sanctions entries ({} unique names, {} IBAN prefixes) in {} ms",
                this.entries.size(),
                this.nameIndex.size(),
                this.ibanPrefixIndex.size(),
                System.currentTimeMillis() - startMs
        );
    }

    public int getLoadedCount() {
        return entries.size();
    }

    public List<SanctionEntry> getEntries() {
        return entries;
    }

    public int maxRiskWeight(
            String fromOwnerName,
            String toOwnerName,
            String counterpartyName,
            String fromIban,
            String toIban) {
        int maxWeight = 0;
        maxWeight = Math.max(maxWeight, matchName(fromOwnerName));
        maxWeight = Math.max(maxWeight, matchName(toOwnerName));
        maxWeight = Math.max(maxWeight, matchName(counterpartyName));
        maxWeight = Math.max(maxWeight, matchIban(fromIban));
        maxWeight = Math.max(maxWeight, matchIban(toIban));
        return maxWeight;
    }

    public int matchName(String rawName) {
        String normalized = normalizeText(rawName);
        if (normalized.isEmpty()) {
            return 0;
        }
        Integer weight = nameIndex.get(normalized);
        return weight != null ? weight.intValue() : 0;
    }

    public int matchIban(String rawIban) {
        String normalized = normalizeIban(rawIban);
        if (normalized.isEmpty() || ibanPrefixLengths.length == 0) {
            return 0;
        }
        int maxWeight = 0;
        for (int len : ibanPrefixLengths) {
            if (normalized.length() >= len) {
                Integer weight = ibanPrefixIndex.get(normalized.substring(0, len));
                if (weight != null && weight.intValue() > maxWeight) {
                    maxWeight = weight.intValue();
                }
            }
        }
        return maxWeight;
    }

    public static String normalizeText(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean prevSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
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
        return sb.toString();
    }

    public static String normalizeIban(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toUpperCase(c));
            }
        }
        return sb.toString();
    }

    private static String[] splitCsvLine(String line) {
        if (line.indexOf('"') < 0) {
            return line.split(",", -1);
        }
        List<String> fields = new ArrayList<String>(5);
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    current.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (c == ',' && !inQuotes) {
                fields.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        fields.add(current.toString());
        return fields.toArray(new String[fields.size()]);
    }
}
