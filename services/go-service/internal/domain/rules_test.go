package domain

import (
	"testing"

	"github.com/shopspring/decimal"
)

func TestCalculateFeeHalfEvenAndTiers(t *testing.T) {
	cases := []struct {
		name     string
		amount   string
		src      string
		tgt      string
		expected string
	}{
		{"domestic tier 1 flat", "50.00", "USD", "USD", "0.50"},
		{"domestic tier 1 boundary", "100.00", "USD", "USD", "0.50"},
		{"domestic tier 2 min floor", "101.00", "USD", "USD", "0.50"},
		{"domestic tier 2 half-even down", "250.00", "USD", "USD", "0.62"},
		{"domestic tier 2 half-even up", "254.00", "USD", "USD", "0.64"},
		{"domestic tier 3 percent", "20000.00", "USD", "USD", "20.00"},
		{"domestic tier 3 cap", "60000.00", "USD", "USD", "50.00"},
		{"fx normal", "1000.00", "USD", "EUR", "6.50"},
		{"fx min floor", "50.00", "USD", "EUR", "1.00"},
		{"fx max cap", "20000.00", "USD", "EUR", "100.00"},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			amt := decimal.RequireFromString(tc.amount)
			got := CalculateFee(amt, tc.src, tc.tgt).StringFixed(2)
			if got != tc.expected {
				t.Fatalf("CalculateFee(%s, %s->%s) = %s, want %s", tc.amount, tc.src, tc.tgt, got, tc.expected)
			}
		})
	}
}

func TestEvaluateRisk(t *testing.T) {
	score, decision, status, _ := EvaluateRisk(100, 1, 50, decimal.RequireFromString("200.00"), "USD", "USD")
	if score != 100 || decision != RiskDecisionBlock || status != TransferStatusBlocked {
		t.Fatalf("expected BLOCK/BLOCKED/100, got %s/%s/%d", decision, status, score)
	}

	score, decision, status, _ = EvaluateRisk(60, 1, 50, decimal.RequireFromString("100.00"), "USD", "USD")
	if score != 60 || decision != RiskDecisionReview || status != TransferStatusFlaggedSettled {
		t.Fatalf("expected REVIEW/FLAGGED_SETTLED/60, got %s/%s/%d", decision, status, score)
	}

	score, decision, status, _ = EvaluateRisk(0, 51, 50, decimal.RequireFromString("60000.00"), "USD", "EUR")
	if score != 70 || decision != RiskDecisionReview || status != TransferStatusFlaggedSettled {
		t.Fatalf("expected REVIEW/FLAGGED_SETTLED/70, got %s/%s/%d", decision, status, score)
	}

	score, decision, status, _ = EvaluateRisk(0, 5, 50, decimal.RequireFromString("60000.00"), "USD", "USD")
	if score != 25 || decision != RiskDecisionApprove || status != TransferStatusSettled {
		t.Fatalf("expected APPROVE/SETTLED/25, got %s/%s/%d", decision, status, score)
	}
}
