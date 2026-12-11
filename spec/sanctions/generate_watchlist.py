#!/usr/bin/env python3
"""
Deterministic 50,000-entry Sanctions / Watchlist CSV generator.
All 5 runtimes load the exact same file at startup to ensure identical
memory footprint and screening behavior.
"""

import argparse
import csv
import random
from pathlib import Path

SEED = 20261211
DEFAULT_COUNT = 50_000

FIRST_PARTS = [
    "ALFA", "OMEGA", "GLOBAL", "NORTH", "SOUTH", "EAST", "WEST", "APEX",
    "VERTEX", "DELTA", "SIGMA", "NEXUS", "CREST", "PRIME", "VECTOR", "IRON",
    "SILVER", "GOLDEN", "PACIFIC", "ATLANTIC", "BALTIC", "CASPIAN", "ORION", "TITAN",
]
SECOND_PARTS = [
    "TRADING", "HOLDINGS", "LOGISTICS", "MARITIME", "CAPITAL", "VENTURES",
    "COMMODITIES", "ENERGY", "METALS", "FINANCE", "SYNDICATE", "TRUST",
    "EXPORTS", "IMPORTS", "SHIPPING", "MINING", "SHELL", "ENTERPRISES",
]
SUFFIXES = ["LTD", "LLC", "CORP", "SA", "GMBH", "FZCO", "INC", "AG", "BV", "PLC"]
COUNTRIES = ["IR", "KP", "SY", "CU", "VE", "MM", "BY", "RU", "XX", "ZZ"]

FIXED_TEST_ENTRIES = [
    ("WLIST-000001", "SANCTIONED ENTITY ALPHA", "XX99SANC", "XX", 100),
    ("WLIST-000002", "HIGH RISK ENTITY BETA", "XX88RISK", "XX", 60),
    ("WLIST-000003", "BLOCKED SYNDICATE GAMMA", "ZZ77BLCK", "ZZ", 95),
    ("WLIST-000004", "REVIEW HOLDINGS DELTA", "ZZ66REVW", "ZZ", 55),
]


def generate(output_path: Path, count: int = DEFAULT_COUNT) -> None:
    rng = random.Random(SEED)
    output_path.parent.mkdir(parents=True, exist_ok=True)

    with output_path.open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["entity_id", "normalized_name", "iban_prefix", "country_code", "risk_weight"])

        for row in FIXED_TEST_ENTRIES:
            writer.writerow(row)

        for idx in range(len(FIXED_TEST_ENTRIES) + 1, count + 1):
            p1 = rng.choice(FIRST_PARTS)
            p2 = rng.choice(SECOND_PARTS)
            suf = rng.choice(SUFFIXES)
            country = rng.choice(COUNTRIES)
            name = f"{p1} {p2} {idx:06d} {suf}"
            iban_prefix = f"{country}{rng.randint(10, 99)}W{idx:05d}" if idx % 3 == 0 else ""
            weight = rng.choice([55, 60, 70, 90, 95, 100])
            writer.writerow([f"WLIST-{idx:06d}", name, iban_prefix, country, weight])

    print(f"Generated {count} deterministic watchlist entries at {output_path}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--output",
        type=Path,
        default=Path(__file__).resolve().parent / "sanctions_watchlist.csv",
    )
    parser.add_argument("--count", type=int, default=DEFAULT_COUNT)
    args = parser.parse_args()
    generate(args.output, args.count)
