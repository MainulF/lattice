# Lattice PoC benchmark — charts and data

## Data files

| File | Schema | Description |
|------|--------|-------------|
| `poc-singleregion.csv` | `entities, cores, mspt_ms, compute_ms, commit_ms, speedup, hash` | Intra-region parallelism (scheduler axis B). 10 000 entities, 8 data points: cores 1, 2, 3, 4, 6, 8, 12, 16. |
| `poc-multiregion.csv` | `entities, coordA, schedB, axb, mspt_ms, speedup, hash` | Inter-region parallelism (axis A × B). 10 000 entities, 13 data points; various (coordA, schedB) pairings; `axb = coordA × schedB` is the effective total core count, swept 1 → 16. |

Both CSVs share a `hash` column: the 64-bit FNV world-state hash after 30 ticks.

## Charts

| File | What it shows |
|------|---------------|
| `mspt-vs-cores.png` | MSPT vs. core count for both axes — the speedup curve. Peak: **1.62× single-region**, **3.58× multi-region** (8 / 13 data points; 1 → 16 effective cores). |
| `hash-vs-cores.png` | World-state hash vs. core count — must be a flat horizontal line. Every point carries the same value `af101c41295ec22d`. |
| `poc-summary.png` | Combined two-panel figure: MSPT (top) + hash (bottom). This is the thesis chart. |

## How to regenerate

From the repo root:

```bash
python3 tools/plot_poc.py
```

No arguments needed. Override CSV paths if needed:

```bash
python3 tools/plot_poc.py path/to/single.csv path/to/multi.csv
```

Requires `matplotlib` and `Pillow` (`python3 -m pip install --user matplotlib Pillow`).

## The thesis

The hash-vs-cores chart is a flat line: hash `af101c41295ec22d` is identical across all core counts and region configurations. **Speedup with provably zero behaviour change** — Folia lacks a determinism claim, MCMT has data races, and Bevy cannot guarantee ambiguity-freedom; Lattice is the only system that can draw both lines on the same chart.
