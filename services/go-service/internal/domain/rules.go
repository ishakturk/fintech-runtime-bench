package domain

import (
	"fmt"
	"regexp"
	"strings"

	"github.com/google/uuid"
	"github.com/shopspring/decimal"
)

const (
	CurrencyUSD = "USD"
	CurrencyEUR = "EUR"
	CurrencyGBP = "GBP"
	CurrencyTRY = "TRY"

	RiskTierStandard = "STANDARD"
	RiskTierHigh     = "HIGH"
	RiskTierVIP      = "VIP"

	TransferStatusSettled        = "SETTLED"
	TransferStatusFlaggedSettled = "FLAGGED_SETTLED"
	TransferStatusBlocked        = "BLOCKED"

	RiskDecisionApprove = "APPROVE"
	RiskDecisionReview  = "REVIEW"
	RiskDecisionBlock   = "BLOCK"

	EntryTypeDebit  = "DEBIT"
	EntryTypeCredit = "CREDIT"

	LegTypeOpening   = "OPENING"
	LegTypePrincipal = "PRINCIPAL"
	LegTypeFee       = "FEE"
	LegTypeFXBridge  = "FX_BRIDGE"

	TopicPaymentsSettled = "payments.settled"
	TopicPaymentsFlagged = "payments.flagged"
	TopicClearingIn      = "payments.clearing.in"
)

var (
	amountRegex = regexp.MustCompile(`^\d+(\.\d{1,2})?$`)

	DecZero          = decimal.Zero
	DecOne           = decimal.RequireFromString("1.00")
	DecOneRate       = decimal.RequireFromString("1.000000")
	decPoint50       = decimal.RequireFromString("0.50")
	decFifty         = decimal.RequireFromString("50.00")
	decHundred       = decimal.RequireFromString("100.00")
	decTenThousand   = decimal.RequireFromString("10000.00")
	decFiftyThousand = decimal.RequireFromString("50000.00")
	decOnePointFiveM = decimal.RequireFromString("1500000.00")

	rateDomTier2 = decimal.RequireFromString("0.0025")
	rateDomTier3 = decimal.RequireFromString("0.0010")
	rateFX       = decimal.RequireFromString("0.0065")
)

var feeRevenueAccounts = map[string]string{
	CurrencyUSD: "00000000-0000-0000-0000-000000000001",
	CurrencyEUR: "00000000-0000-0000-0000-000000000002",
	CurrencyGBP: "00000000-0000-0000-0000-000000000003",
	CurrencyTRY: "00000000-0000-0000-0000-000000000004",
}

var fxLiquidityAccounts = map[string]string{
	CurrencyUSD: "00000000-0000-0000-0000-000000000011",
	CurrencyEUR: "00000000-0000-0000-0000-000000000012",
	CurrencyGBP: "00000000-0000-0000-0000-000000000013",
	CurrencyTRY: "00000000-0000-0000-0000-000000000014",
}

var equityFundingAccounts = map[string]string{
	CurrencyUSD: "00000000-0000-0000-0000-000000000021",
	CurrencyEUR: "00000000-0000-0000-0000-000000000022",
	CurrencyGBP: "00000000-0000-0000-0000-000000000023",
	CurrencyTRY: "00000000-0000-0000-0000-000000000024",
}

var ibanCountryByCurrency = map[string]string{
	CurrencyUSD: "US",
	CurrencyEUR: "DE",
	CurrencyGBP: "GB",
	CurrencyTRY: "TR",
}

func IsValidCurrency(c string) bool {
	switch c {
	case CurrencyUSD, CurrencyEUR, CurrencyGBP, CurrencyTRY:
		return true
	default:
		return false
	}
}

func IsValidRiskTier(t string) bool {
	switch t {
	case RiskTierStandard, RiskTierHigh, RiskTierVIP:
		return true
	default:
		return false
	}
}

func FeeRevenueAccountID(currency string) string {
	return feeRevenueAccounts[currency]
}

func FXLiquidityAccountID(currency string) string {
	return fxLiquidityAccounts[currency]
}

func EquityFundingAccountID(currency string) string {
	return equityFundingAccounts[currency]
}

// GenerateIBAN generates a unique, valid-length IBAN (<= 34 chars) when omitted.
func GenerateIBAN(currency string, accountID uuid.UUID) string {
	cc, ok := ibanCountryByCurrency[currency]
	if !ok {
		cc = "XX"
	}
	hexID := strings.ToUpper(strings.ReplaceAll(accountID.String(), "-", ""))
	return fmt.Sprintf("%s00FRB%s", cc, hexID[:20])
}

// ParseMoney parses a strict non-negative monetary string with up to 2 decimal places.
func ParseMoney(raw string) (decimal.Decimal, error) {
	trimmed := strings.TrimSpace(raw)
	if !amountRegex.MatchString(trimmed) {
		return decimal.Zero, fmt.Errorf("invalid monetary amount %q", raw)
	}
	d, err := decimal.NewFromString(trimmed)
	if err != nil {
		return decimal.Zero, fmt.Errorf("invalid monetary amount %q: %w", raw, err)
	}
	return d.RoundBank(2), nil
}

// CalculateFee implements the exact tiered fee schedule using HALF_EVEN (RoundBank) rounding.
func CalculateFee(amount decimal.Decimal, sourceCurrency, targetCurrency string) decimal.Decimal {
	if sourceCurrency == targetCurrency {
		if amount.LessThanOrEqual(decHundred) {
			return decPoint50
		}
		if amount.LessThanOrEqual(decTenThousand) {
			fee := amount.Mul(rateDomTier2).RoundBank(2)
			if fee.LessThan(decPoint50) {
				return decPoint50
			}
			return fee
		}
		fee := amount.Mul(rateDomTier3).RoundBank(2)
		if fee.GreaterThan(decFifty) {
			return decFifty
		}
		return fee
	}

	fee := amount.Mul(rateFX).RoundBank(2)
	if fee.LessThan(DecOne) {
		return DecOne
	}
	if fee.GreaterThan(decHundred) {
		return decHundred
	}
	return fee
}

// CalculateTargetAmount converts amount using exact HALF_EVEN rounding to 2 decimal places.
func CalculateTargetAmount(amount, fxRate decimal.Decimal) decimal.Decimal {
	return amount.Mul(fxRate).RoundBank(2)
}

// EvaluateRisk computes the composite risk score (0..100) and decision per BUSINESS_RULES.md.
func EvaluateRisk(
	sanctionsWeight int,
	velocityCount int64,
	velocityLimit int64,
	amount decimal.Decimal,
	sourceCurrency string,
	targetCurrency string,
) (score int, decision string, status string, reason string) {
	var sanctionsScore int
	switch {
	case sanctionsWeight >= 90:
		sanctionsScore = 100
	case sanctionsWeight >= 50:
		sanctionsScore = 60
	default:
		sanctionsScore = 0
	}

	var velocityScore int
	if velocityCount > velocityLimit {
		velocityScore = 35
	}

	var amountScore int
	if (sourceCurrency == CurrencyTRY && amount.GreaterThanOrEqual(decOnePointFiveM)) ||
		(sourceCurrency != CurrencyTRY && amount.GreaterThanOrEqual(decFiftyThousand)) {
		amountScore = 25
	}

	var crossBorderScore int
	if sourceCurrency != targetCurrency {
		crossBorderScore = 10
	}

	score = sanctionsScore + velocityScore + amountScore + crossBorderScore
	if score > 100 {
		score = 100
	}

	switch {
	case score >= 80:
		return score, RiskDecisionBlock, TransferStatusBlocked, "Transfer blocked by sanctions/risk engine"
	case score >= 50:
		return score, RiskDecisionReview, TransferStatusFlaggedSettled, "Transfer flagged for compliance review"
	default:
		return score, RiskDecisionApprove, TransferStatusSettled, ""
	}
}
