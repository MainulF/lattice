"""
plot_poc.py — Generate thesis charts for the Lattice PoC benchmark.

Reads two CSVs from docs/poc/:
  poc-singleregion.csv  — MSPT and hash at 1/2/4/8 cores (intra-region axis B)
  poc-multiregion.csv   — MSPT and hash at various (coordA × schedB) configs (inter-region axis A)

Emits into docs/poc/:
  mspt-vs-cores.png     — MSPT vs core count (speedup curve) for both axes
  hash-vs-cores.png     — World-state hash vs core count (must be a flat line)
  poc-summary.png       — Combined two-panel figure (the thesis chart)

Run from repo root:
  python3 tools/plot_poc.py

Override CSV paths via argv:
  python3 tools/plot_poc.py <single-region.csv> <multi-region.csv>
"""

import csv
import sys
from pathlib import Path

import matplotlib
matplotlib.use("Agg")  # non-interactive backend — no display required
import matplotlib.pyplot as plt
import matplotlib.ticker as ticker

# ---------------------------------------------------------------------------
# Paths
# ---------------------------------------------------------------------------

REPO_ROOT = Path(__file__).resolve().parent.parent
DOCS_POC = REPO_ROOT / "docs" / "poc"

if len(sys.argv) == 3:
    SINGLE_CSV = Path(sys.argv[1])
    MULTI_CSV = Path(sys.argv[2])
else:
    SINGLE_CSV = DOCS_POC / "poc-singleregion.csv"
    MULTI_CSV = DOCS_POC / "poc-multiregion.csv"

OUT_MSPT = DOCS_POC / "mspt-vs-cores.png"
OUT_HASH = DOCS_POC / "hash-vs-cores.png"
OUT_SUMMARY = DOCS_POC / "poc-summary.png"

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def read_csv(path: Path) -> list[dict]:
    with open(path, newline="") as f:
        reader = csv.DictReader(f)
        return [row for row in reader]


def hash_to_int(h: str) -> int:
    """Interpret the hex hash as an unsigned 64-bit integer for numeric plotting."""
    return int(h, 16)


# ---------------------------------------------------------------------------
# Load data
# ---------------------------------------------------------------------------

single_rows = read_csv(SINGLE_CSV)
multi_rows = read_csv(MULTI_CSV)

# Single-region: columns — entities, cores, mspt_ms, compute_ms, commit_ms, speedup, hash
# Sorted by core count (already sorted in the CSV, but be explicit)
single_rows.sort(key=lambda r: int(r["cores"]))
single_cores = [int(r["cores"]) for r in single_rows]
single_mspt = [float(r["mspt_ms"]) for r in single_rows]
single_hash = [r["hash"].strip() for r in single_rows]
single_speedup = [float(r["speedup"]) for r in single_rows]

# Multi-region: columns — entities, coordA, schedB, axb, mspt_ms, speedup, hash
# Use axb (total effective cores = coordA × schedB) as the x-axis, pick the
# best MSPT at each distinct axb value so the curve is Pareto-optimal.
from collections import defaultdict

axb_groups: dict[int, list[float]] = defaultdict(list)
axb_hash_groups: dict[int, list[str]] = defaultdict(list)
for r in multi_rows:
    axb = int(r["axb"])
    axb_groups[axb].append(float(r["mspt_ms"]))
    axb_hash_groups[axb].append(r["hash"].strip())

multi_axb_sorted = sorted(axb_groups.keys())
# Best (lowest) MSPT at each axb
multi_mspt_best = [min(axb_groups[x]) for x in multi_axb_sorted]
# Speedup relative to axb=1 baseline
multi_baseline_mspt = axb_groups[1][0]
multi_speedup_best = [multi_baseline_mspt / m for m in multi_mspt_best]
# Hashes — all should be identical; take first for display
multi_hash_repr = [axb_hash_groups[x][0] for x in multi_axb_sorted]

CANONICAL_HASH = single_hash[0]  # should match every row

# Sanity check: all hashes must match
all_hashes = set(single_hash) | {h for hs in axb_hash_groups.values() for h in hs}
assert all_hashes == {CANONICAL_HASH}, (
    f"Hash divergence detected! Got: {all_hashes}"
)

# ---------------------------------------------------------------------------
# Shared style
# ---------------------------------------------------------------------------

LATTICE_BLUE = "#1f6fba"
LATTICE_ORANGE = "#e07b39"
GRID_COLOR = "#e0e0e0"
ANNOTATION_COLOR = "#333333"

plt.rcParams.update({
    "font.family": "sans-serif",
    "axes.spines.top": False,
    "axes.spines.right": False,
    "axes.grid": True,
    "grid.color": GRID_COLOR,
    "grid.linewidth": 0.7,
    "figure.dpi": 150,
})

# ---------------------------------------------------------------------------
# Chart 1 — MSPT vs. core count
# ---------------------------------------------------------------------------

fig1, ax1 = plt.subplots(figsize=(7, 4.5))

ax1.plot(single_cores, single_mspt, "o-", color=LATTICE_BLUE, linewidth=2,
         markersize=6, label="Single-region (axis B)")
ax1.plot(multi_axb_sorted, multi_mspt_best, "s--", color=LATTICE_ORANGE, linewidth=2,
         markersize=6, label="Multi-region best (axis A×B)")

# Annotate speedup at rightmost point for each series
ax1.annotate(
    f"{single_speedup[-1]:.2f}×",
    xy=(single_cores[-1], single_mspt[-1]),
    xytext=(single_cores[-1] - 0.4, single_mspt[-1] - 0.25),
    color=LATTICE_BLUE, fontsize=9, fontweight="bold",
)
ax1.annotate(
    f"{multi_speedup_best[-1]:.2f}×",
    xy=(multi_axb_sorted[-1], multi_mspt_best[-1]),
    xytext=(multi_axb_sorted[-1] - 0.6, multi_mspt_best[-1] - 0.25),
    color=LATTICE_ORANGE, fontsize=9, fontweight="bold",
)

ax1.set_xlabel("Core count", fontsize=11)
ax1.set_ylabel("MSPT (ms)", fontsize=11)
ax1.set_title("Lattice PoC — MSPT vs. core count\n(10 000 entities, fixed seed)", fontsize=12)
ax1.legend(fontsize=9)
ax1.xaxis.set_major_locator(ticker.MaxNLocator(integer=True))
ax1.set_ylim(bottom=0)

fig1.tight_layout()
fig1.savefig(OUT_MSPT)
plt.close(fig1)
print(f"Wrote {OUT_MSPT}")

# ---------------------------------------------------------------------------
# Chart 2 — World-state hash vs. core count (flat line)
# ---------------------------------------------------------------------------

fig2, ax2 = plt.subplots(figsize=(7, 3.5))

# Encode hash as a numeric y-value (all identical → flat line)
HASH_INT = hash_to_int(CANONICAL_HASH)

# Collect all (x, label) pairs from both datasets
xs_single = single_cores
xs_multi = multi_axb_sorted
all_xs = sorted(set(xs_single + xs_multi))

# Draw the flat reference line across the full x range
ax2.axhline(y=HASH_INT, color="#888888", linewidth=1.0, linestyle="--", zorder=1)

# Plot single-region points
ax2.scatter(xs_single, [HASH_INT] * len(xs_single),
            marker="o", s=60, color=LATTICE_BLUE, zorder=3,
            label="Single-region (axis B)")

# Plot multi-region points
ax2.scatter(xs_multi, [HASH_INT] * len(xs_multi),
            marker="s", s=60, color=LATTICE_ORANGE, zorder=3,
            label="Multi-region (axis A×B)")

# Annotate every x-tick with the hash string (rotated, small)
for x in all_xs:
    ax2.annotate(
        f"0x{CANONICAL_HASH}",
        xy=(x, HASH_INT),
        xytext=(0, 10),
        textcoords="offset points",
        ha="center", va="bottom",
        fontsize=6.5, color=ANNOTATION_COLOR, rotation=45,
    )

ax2.set_xlabel("Core count", fontsize=11)
ax2.set_ylabel("World-state hash (numeric)\n← identical at every config →", fontsize=9)
ax2.set_title(
    "Lattice PoC — World-state hash vs. core count\n"
    "Flat line = provably zero behaviour change",
    fontsize=12,
)
ax2.legend(fontsize=9)
ax2.xaxis.set_major_locator(ticker.MaxNLocator(integer=True))

# Hide y numeric ticks (the value is meaningless; the flatness is the point)
ax2.yaxis.set_major_formatter(ticker.NullFormatter())
ax2.yaxis.set_minor_formatter(ticker.NullFormatter())
ax2.set_ylim(HASH_INT - HASH_INT * 0.0001, HASH_INT + HASH_INT * 0.0001)

fig2.tight_layout()
fig2.savefig(OUT_HASH)
plt.close(fig2)
print(f"Wrote {OUT_HASH}")

# ---------------------------------------------------------------------------
# Chart 3 — Combined two-panel summary (the thesis chart)
# ---------------------------------------------------------------------------

fig3, (top_ax, bot_ax) = plt.subplots(
    2, 1, figsize=(7, 8),
    gridspec_kw={"height_ratios": [3, 2]},
)

# — Top panel: MSPT —
top_ax.plot(single_cores, single_mspt, "o-", color=LATTICE_BLUE, linewidth=2,
            markersize=6, label="Single-region (axis B)")
top_ax.plot(multi_axb_sorted, multi_mspt_best, "s--", color=LATTICE_ORANGE, linewidth=2,
            markersize=6, label="Multi-region best (axis A×B)")
top_ax.annotate(
    f"{single_speedup[-1]:.2f}×  ",
    xy=(single_cores[-1], single_mspt[-1]),
    xytext=(single_cores[-1] - 0.5, single_mspt[-1] - 0.22),
    color=LATTICE_BLUE, fontsize=9, fontweight="bold",
)
top_ax.annotate(
    f"{multi_speedup_best[-1]:.2f}×  ",
    xy=(multi_axb_sorted[-1], multi_mspt_best[-1]),
    xytext=(multi_axb_sorted[-1] - 0.7, multi_mspt_best[-1] - 0.22),
    color=LATTICE_ORANGE, fontsize=9, fontweight="bold",
)
top_ax.set_ylabel("MSPT (ms)", fontsize=11)
top_ax.set_title(
    "Lattice PoC — MSPT + hash vs. core count\n(10 000 entities, fixed seed)",
    fontsize=12,
)
top_ax.legend(fontsize=9)
top_ax.xaxis.set_major_locator(ticker.MaxNLocator(integer=True))
top_ax.set_ylim(bottom=0)
top_ax.set_xlabel("")

# — Bottom panel: hash —
bot_ax.axhline(y=HASH_INT, color="#888888", linewidth=1.0, linestyle="--", zorder=1)
bot_ax.scatter(xs_single, [HASH_INT] * len(xs_single),
               marker="o", s=60, color=LATTICE_BLUE, zorder=3,
               label="Single-region")
bot_ax.scatter(xs_multi, [HASH_INT] * len(xs_multi),
               marker="s", s=60, color=LATTICE_ORANGE, zorder=3,
               label="Multi-region")
for x in all_xs:
    bot_ax.annotate(
        f"0x{CANONICAL_HASH}",
        xy=(x, HASH_INT),
        xytext=(0, 10),
        textcoords="offset points",
        ha="center", va="bottom",
        fontsize=6.5, color=ANNOTATION_COLOR, rotation=45,
    )
bot_ax.set_xlabel("Core count", fontsize=11)
bot_ax.set_ylabel("World-state hash\n← flat = zero behaviour change →", fontsize=9)
bot_ax.legend(fontsize=9)
bot_ax.xaxis.set_major_locator(ticker.MaxNLocator(integer=True))
bot_ax.yaxis.set_major_formatter(ticker.NullFormatter())
bot_ax.yaxis.set_minor_formatter(ticker.NullFormatter())
bot_ax.set_ylim(HASH_INT - HASH_INT * 0.0001, HASH_INT + HASH_INT * 0.0001)

# Shared caption
fig3.text(
    0.5, 0.01,
    f"Hash 0x{CANONICAL_HASH} — identical across all {len(all_xs)} configurations. "
    "Folia/MCMT/Bevy cannot draw this line.",
    ha="center", fontsize=8, color="#555555",
    style="italic",
)

fig3.tight_layout(rect=[0, 0.04, 1, 1])
fig3.savefig(OUT_SUMMARY)
plt.close(fig3)
print(f"Wrote {OUT_SUMMARY}")
