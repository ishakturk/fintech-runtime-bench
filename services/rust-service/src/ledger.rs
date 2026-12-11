use rust_decimal::Decimal;
use rust_decimal_macros::dec;

use crate::models::round_money;

/// Computes exact tiered transfer fee using HALF_EVEN (MidpointNearestEven) rounding.
pub fn calculate_fee(amount: Decimal, source_currency: &str, target_currency: &str) -> Decimal {
    if source_currency == target_currency {
        // Domestic fee schedule
        if amount <= dec!(100.00) {
            dec!(0.50)
        } else if amount <= dec!(10000.00) {
            let pct = round_money(amount * dec!(0.0025));
            pct.max(dec!(0.50))
        } else {
            let pct = round_money(amount * dec!(0.0010));
            pct.min(dec!(50.00))
        }
    } else {
        // Cross-currency FX fee schedule: clamp(round_half_even(amount * 0.0065, 2), 1.00, 100.00)
        let pct = round_money(amount * dec!(0.0065));
        pct.clamp(dec!(1.00), dec!(100.00))
    }
}

/// Converts source amount to target currency with HALF_EVEN rounding to 2 decimal places.
pub fn convert_fx(amount: Decimal, rate: Decimal) -> Decimal {
    round_money(amount * rate)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RiskDecision {
    Approve,
    Review,
    Block,
}

impl RiskDecision {
    pub fn as_str(self) -> &'static str {
        match self {
            RiskDecision::Approve => "APPROVE",
            RiskDecision::Review => "REVIEW",
            RiskDecision::Block => "BLOCK",
        }
    }

    pub fn transfer_status(self) -> &'static str {
        match self {
            RiskDecision::Approve => "SETTLED",
            RiskDecision::Review => "FLAGGED_SETTLED",
            RiskDecision::Block => "BLOCKED",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RiskAssessment {
    pub risk_score: i32,
    pub decision: RiskDecision,
}

pub fn evaluate_risk(
    sanctions_weight: i32,
    velocity_count: i64,
    velocity_limit: i64,
    amount: Decimal,
    source_currency: &str,
    target_currency: &str,
) -> RiskAssessment {
    let sanctions_score = if sanctions_weight >= 90 {
        100
    } else if sanctions_weight >= 50 {
        60
    } else {
        0
    };

    let velocity_score = if velocity_count > velocity_limit {
        35
    } else {
        0
    };

    let amount_score = if (source_currency == "TRY" && amount >= dec!(1500000.00))
        || (source_currency != "TRY" && amount >= dec!(50000.00))
    {
        25
    } else {
        0
    };

    let cross_border_score = if source_currency != target_currency {
        10
    } else {
        0
    };

    let risk_score = (sanctions_score + velocity_score + amount_score + cross_border_score).min(100);

    let decision = if risk_score >= 80 {
        RiskDecision::Block
    } else if risk_score >= 50 {
        RiskDecision::Review
    } else {
        RiskDecision::Approve
    };

    RiskAssessment {
        risk_score,
        decision,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::format_money;

    #[test]
    fn test_domestic_tiered_fees_half_even() {
        assert_eq!(format_money(calculate_fee(dec!(50.00), "USD", "USD")), "0.50");
        assert_eq!(format_money(calculate_fee(dec!(100.00), "USD", "USD")), "0.50");
        // 250 * 0.0025 = 0.625 -> HALF_EVEN rounds down to 0.62
        assert_eq!(format_money(calculate_fee(dec!(250.00), "USD", "USD")), "0.62");
        // 254 * 0.0025 = 0.635 -> HALF_EVEN rounds up to 0.64
        assert_eq!(format_money(calculate_fee(dec!(254.00), "USD", "USD")), "0.64");
        // 150 * 0.0025 = 0.375 -> 0.38 -> floored to 0.50
        assert_eq!(format_money(calculate_fee(dec!(150.00), "USD", "USD")), "0.50");
        // 20000 * 0.0010 = 20.00
        assert_eq!(format_money(calculate_fee(dec!(20000.00), "USD", "USD")), "20.00");
        // 60000 * 0.0010 = 60.00 -> capped at 50.00
        assert_eq!(format_money(calculate_fee(dec!(60000.00), "USD", "USD")), "50.00");
    }

    #[test]
    fn test_fx_fees_and_conversion() {
        assert_eq!(format_money(calculate_fee(dec!(1000.00), "USD", "EUR")), "6.50");
        assert_eq!(format_money(calculate_fee(dec!(50.00), "USD", "EUR")), "1.00");
        assert_eq!(format_money(calculate_fee(dec!(50000.00), "USD", "EUR")), "100.00");
        assert_eq!(format_money(convert_fx(dec!(1000.00), dec!(0.920000))), "920.00");
        assert_eq!(format_money(convert_fx(dec!(50.00), dec!(0.920000))), "46.00");
    }

    #[test]
    fn test_risk_scoring() {
        let block = evaluate_risk(100, 1, 50, dec!(200.00), "USD", "USD");
        assert_eq!(block.risk_score, 100);
        assert_eq!(block.decision, RiskDecision::Block);

        let review = evaluate_risk(60, 1, 50, dec!(100.00), "USD", "USD");
        assert_eq!(review.risk_score, 60);
        assert_eq!(review.decision, RiskDecision::Review);

        let large_dom = evaluate_risk(0, 1, 50, dec!(60000.00), "USD", "USD");
        assert_eq!(large_dom.risk_score, 25);
        assert_eq!(large_dom.decision, RiskDecision::Approve);

        let fx = evaluate_risk(0, 1, 50, dec!(1000.00), "USD", "EUR");
        assert_eq!(fx.risk_score, 10);
        assert_eq!(fx.decision, RiskDecision::Approve);

        let high_vel_amt_fx = evaluate_risk(0, 51, 50, dec!(50000.00), "USD", "EUR");
        assert_eq!(high_vel_amt_fx.risk_score, 70);
        assert_eq!(high_vel_amt_fx.decision, RiskDecision::Review);

        let try_below = evaluate_risk(0, 1, 50, dec!(50000.00), "TRY", "TRY");
        assert_eq!(try_below.risk_score, 0);

        let try_above = evaluate_risk(0, 1, 50, dec!(1500000.00), "TRY", "TRY");
        assert_eq!(try_above.risk_score, 25);
    }
}
