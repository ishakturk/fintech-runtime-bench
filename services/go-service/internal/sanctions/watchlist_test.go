package sanctions

import (
	"os"
	"path/filepath"
	"testing"
)

func TestWatchlistScreening(t *testing.T) {
	tmp := t.TempDir()
	csvPath := filepath.Join(tmp, "watchlist.csv")
	content := "entity_id,normalized_name,iban_prefix,country_code,risk_weight\n" +
		"WLIST-000001,SANCTIONED ENTITY ALPHA,XX99SANC,XX,100\n" +
		"WLIST-000002,HIGH RISK ENTITY BETA,XX88RISK,XX,60\n" +
		"WLIST-000003,NO IBAN ENTITY,,ZZ,90\n"

	if err := os.WriteFile(csvPath, []byte(content), 0o600); err != nil {
		t.Fatalf("write csv: %v", err)
	}

	wl, err := LoadFromCSV(csvPath)
	if err != nil {
		t.Fatalf("LoadFromCSV: %v", err)
	}
	if wl.Count() != 3 {
		t.Fatalf("Count() = %d, want 3", wl.Count())
	}

	if wt := wl.ScreenNamesAndIBANs([]string{"  sanctioned   entity alpha  "}, nil); wt != 100 {
		t.Fatalf("expected weight 100, got %d", wt)
	}
	if wt := wl.ScreenNamesAndIBANs([]string{"Clean User"}, []string{"xx88risk000000123456"}); wt != 60 {
		t.Fatalf("expected weight 60 from IBAN prefix, got %d", wt)
	}
	if wt := wl.ScreenNamesAndIBANs([]string{"Clean User"}, []string{"US00FRB1234567890"}); wt != 0 {
		t.Fatalf("expected weight 0 for clean entity, got %d", wt)
	}
}
