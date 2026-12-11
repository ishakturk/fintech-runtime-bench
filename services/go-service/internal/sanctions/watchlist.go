package sanctions

import (
	"encoding/csv"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
)

// SanctionEntry represents a single row from the 50,000-entry sanctions watchlist CSV.
// All entries are retained in memory to mirror real-world watchlist heap footprint.
type SanctionEntry struct {
	EntityID       string
	NormalizedName string
	IBANPrefix     string
	CountryCode    string
	RiskWeight     int
}

// Watchlist holds all loaded sanction entries and O(1) lookup indices.
type Watchlist struct {
	entries        []SanctionEntry
	byName         map[string]int
	byIBANPrefix   map[string]int
	ibanPrefixLens []int
}

// LoadFromCSV loads the sanctions watchlist CSV file into memory.
func LoadFromCSV(path string) (*Watchlist, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("open sanctions file %q: %w", path, err)
	}
	defer f.Close()

	reader := csv.NewReader(f)
	reader.FieldsPerRecord = 5

	// Skip header row: entity_id,normalized_name,iban_prefix,country_code,risk_weight
	if _, err := reader.Read(); err != nil {
		return nil, fmt.Errorf("read sanctions header: %w", err)
	}

	entries := make([]SanctionEntry, 0, 50000)
	byName := make(map[string]int, 50000)
	byIBANPrefix := make(map[string]int, 20000)
	prefixLenSet := make(map[int]struct{}, 8)

	for {
		rec, err := reader.Read()
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil, fmt.Errorf("read sanctions csv row: %w", err)
		}

		weight, err := strconv.Atoi(strings.TrimSpace(rec[4]))
		if err != nil {
			return nil, fmt.Errorf("parse risk_weight %q: %w", rec[4], err)
		}

		normName := NormalizeText(rec[1])
		normIBANPrefix := NormalizeIBAN(rec[2])

		entry := SanctionEntry{
			EntityID:       strings.TrimSpace(rec[0]),
			NormalizedName: normName,
			IBANPrefix:     normIBANPrefix,
			CountryCode:    strings.TrimSpace(rec[3]),
			RiskWeight:     weight,
		}
		entries = append(entries, entry)

		if normName != "" {
			if existing, ok := byName[normName]; !ok || weight > existing {
				byName[normName] = weight
			}
		}

		if normIBANPrefix != "" {
			if existing, ok := byIBANPrefix[normIBANPrefix]; !ok || weight > existing {
				byIBANPrefix[normIBANPrefix] = weight
			}
			prefixLenSet[len(normIBANPrefix)] = struct{}{}
		}
	}

	prefixLens := make([]int, 0, len(prefixLenSet))
	for l := range prefixLenSet {
		prefixLens = append(prefixLens, l)
	}

	return &Watchlist{
		entries:        entries,
		byName:         byName,
		byIBANPrefix:   byIBANPrefix,
		ibanPrefixLens: prefixLens,
	}, nil
}

// Count returns the total number of retained watchlist entries.
func (w *Watchlist) Count() int {
	return len(w.entries)
}

// ScreenNamesAndIBANs returns the maximum matched risk_weight across all provided names and IBANs (0 if none).
func (w *Watchlist) ScreenNamesAndIBANs(names []string, ibans []string) int {
	maxWeight := 0

	for _, rawName := range names {
		norm := NormalizeText(rawName)
		if norm == "" {
			continue
		}
		if wt, ok := w.byName[norm]; ok && wt > maxWeight {
			maxWeight = wt
		}
	}

	for _, rawIBAN := range ibans {
		normIBAN := NormalizeIBAN(rawIBAN)
		if normIBAN == "" {
			continue
		}
		for _, pLen := range w.ibanPrefixLens {
			if len(normIBAN) < pLen {
				continue
			}
			if wt, ok := w.byIBANPrefix[normIBAN[:pLen]]; ok && wt > maxWeight {
				maxWeight = wt
			}
		}
	}

	return maxWeight
}

// NormalizeText trims whitespace, collapses internal spaces, and uppercases input.
func NormalizeText(s string) string {
	trimmed := strings.TrimSpace(s)
	if trimmed == "" {
		return ""
	}
	return strings.Join(strings.Fields(strings.ToUpper(trimmed)), " ")
}

// NormalizeIBAN uppercases and removes all whitespace from an IBAN or IBAN prefix.
func NormalizeIBAN(s string) string {
	trimmed := strings.TrimSpace(s)
	if trimmed == "" {
		return ""
	}
	return strings.Join(strings.Fields(strings.ToUpper(trimmed)), "")
}
