use std::collections::{BTreeSet, HashMap};
use std::path::Path;

use anyhow::{Context, Result};
use serde::Deserialize;

#[derive(Debug, Clone, Deserialize)]
pub struct SanctionEntry {
    #[allow(dead_code)]
    pub entity_id: String,
    pub normalized_name: String,
    pub iban_prefix: String,
    #[allow(dead_code)]
    pub country_code: String,
    pub risk_weight: i32,
}

/// In-memory 50,000-entry sanctions watchlist index.
/// Retains all loaded `SanctionEntry` structs alongside O(1) normalized-name
/// and IBAN-prefix lookup maps.
#[derive(Debug)]
pub struct SanctionsIndex {
    entries: Vec<SanctionEntry>,
    by_name: HashMap<String, i32>,
    by_iban_prefix: HashMap<String, i32>,
    iban_prefix_lengths: Vec<usize>,
}

impl SanctionsIndex {
    pub fn load_from_csv(path: impl AsRef<Path>) -> Result<Self> {
        let path_ref = path.as_ref();
        let mut reader = csv::ReaderBuilder::new()
            .has_headers(true)
            .trim(csv::Trim::All)
            .from_path(path_ref)
            .with_context(|| format!("Failed to open sanctions CSV at {}", path_ref.display()))?;

        let mut entries = Vec::with_capacity(50_000);
        let mut by_name: HashMap<String, i32> = HashMap::with_capacity(50_000);
        let mut by_iban_prefix: HashMap<String, i32> = HashMap::with_capacity(20_000);
        let mut prefix_lengths = BTreeSet::new();

        for result in reader.deserialize::<SanctionEntry>() {
            let mut entry = result.context("Failed to parse sanctions CSV row")?;
            entry.normalized_name = normalize_text(&entry.normalized_name);
            entry.iban_prefix = normalize_iban(&entry.iban_prefix);

            if !entry.normalized_name.is_empty() {
                by_name
                    .entry(entry.normalized_name.clone())
                    .and_modify(|w| {
                        if entry.risk_weight > *w {
                            *w = entry.risk_weight;
                        }
                    })
                    .or_insert(entry.risk_weight);
            }

            if !entry.iban_prefix.is_empty() {
                prefix_lengths.insert(entry.iban_prefix.len());
                by_iban_prefix
                    .entry(entry.iban_prefix.clone())
                    .and_modify(|w| {
                        if entry.risk_weight > *w {
                            *w = entry.risk_weight;
                        }
                    })
                    .or_insert(entry.risk_weight);
            }

            entries.push(entry);
        }

        let iban_prefix_lengths: Vec<usize> = prefix_lengths.into_iter().collect();

        Ok(Self {
            entries,
            by_name,
            by_iban_prefix,
            iban_prefix_lengths,
        })
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn screen_name(&self, raw: &str) -> i32 {
        let normalized = normalize_text(raw);
        if normalized.is_empty() {
            return 0;
        }
        self.by_name.get(&normalized).copied().unwrap_or(0)
    }

    pub fn screen_iban(&self, raw: &str) -> i32 {
        let normalized = normalize_iban(raw);
        if normalized.is_empty() {
            return 0;
        }
        let mut max_weight = 0;
        for &prefix_len in &self.iban_prefix_lengths {
            if prefix_len > normalized.len() {
                break;
            }
            if normalized.is_char_boundary(prefix_len) {
                if let Some(&weight) = self.by_iban_prefix.get(&normalized[..prefix_len]) {
                    if weight > max_weight {
                        max_weight = weight;
                    }
                }
            }
        }
        max_weight
    }

    pub fn max_risk_weight(&self, names: &[&str], ibans: &[&str]) -> i32 {
        let mut max_weight = 0;
        for name in names {
            let w = self.screen_name(name);
            if w > max_weight {
                max_weight = w;
            }
        }
        for iban in ibans {
            let w = self.screen_iban(iban);
            if w > max_weight {
                max_weight = w;
            }
        }
        max_weight
    }
}

pub fn normalize_text(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for (idx, word) in input.split_whitespace().enumerate() {
        if idx > 0 {
            out.push(' ');
        }
        for ch in word.chars() {
            for upper in ch.to_uppercase() {
                out.push(upper);
            }
        }
    }
    out
}

pub fn normalize_iban(input: &str) -> String {
    input
        .chars()
        .filter(|c| !c.is_whitespace())
        .flat_map(|c| c.to_uppercase())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_text() {
        assert_eq!(
            normalize_text("  sanctioned   entity\talpha  "),
            "SANCTIONED ENTITY ALPHA"
        );
        assert_eq!(normalize_text(""), "");
    }

    #[test]
    fn test_screening_name_and_iban() {
        let mut by_name = HashMap::new();
        by_name.insert("SANCTIONED ENTITY ALPHA".to_string(), 100);
        by_name.insert("HIGH RISK ENTITY BETA".to_string(), 60);

        let mut by_iban_prefix = HashMap::new();
        by_iban_prefix.insert("XX99SANC".to_string(), 100);
        by_iban_prefix.insert("IR45W00006".to_string(), 90);

        let index = SanctionsIndex {
            entries: vec![],
            by_name,
            by_iban_prefix,
            iban_prefix_lengths: vec![8, 10],
        };

        assert_eq!(index.screen_name("  sanctioned entity alpha  "), 100);
        assert_eq!(index.screen_name("HIGH RISK ENTITY BETA"), 60);
        assert_eq!(index.screen_name("Regular Customer"), 0);
        assert_eq!(index.screen_iban("xx99sanc1234567890"), 100);
        assert_eq!(index.screen_iban("IR45W000061111"), 90);
        assert_eq!(index.screen_iban("US001234567890"), 0);
        assert_eq!(
            index.max_risk_weight(&["Regular", "high risk entity beta"], &["XX99SANC000"]),
            100
        );
    }
}
