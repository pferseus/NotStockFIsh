# NotStockFish — Bitboard-Masked DDA Sliding Path Validation

**Authors:** IHALAS & BODOLLO

Implementation, empirical benchmark harness, and interactive browser visualizer for the research paper *"Improving DDA Sliding Path Validation via Precomputed Bitboard Masks, Pin Detection, and Obstacle Pre-Baking"*.

## Components

- **`demo.html`** — Zero-dependency interactive browser visualizer (open directly in Chrome or Edge) demonstrating:
  - **Component A & C:** Clickable 8×8 board comparing `O(k)` Runtime Integer DDA loops vs. `O(1)` 32 KB `BetweenSquareMask[64][64]` lookup and static `WallMask` pre-baking (`~0ULL`).
  - **Component B:** Five-stage hardware `popcount` pin detection (`Long.bitCount` / `POPCNT`), pinned-knight zeroing, wall-shielded slider handling, and the horizontal *en passant* double-pawn removal guard (`ModifiedOcc`).
  - **Empirical Charts:** Interactive SVG charts plotting all recorded Java 25 benchmark runs.
- **`src/Tables.java`** — Pre-game Algorithm 1 DDA compiler (`32 KB` `betweenSquareMask`, `4 KB` `axisType`, `WallMask` sentinel baking) and shared non-sliding attack tables.
- **`src/ArrayEngineA.java`** — Independent `int[8][8]` 2D array ground-truth oracle (`Engine A`).
- **`src/BitboardEngines.java`** — Unified 64-bit bitboard engine supporting Runtime DDA (`Engine B`), Masked + Make/Unmake ablation (`Engine C0`), Proposed Masked + Popcount (`Engine C`), and Stockfish Kernighan comparison (`Engine C-Kernighan`).
- **`src/BenchmarkRunner.java`** — Automated canonical Perft verification gate, 1,000-board obstructed differential oracle (`5%`–`20%` wall density), and multi-run timing harness.
- **`results/benchmark_results.json`** — Machine-readable timing data from Java 25 HotSpot C2 on Intel Core i5-1135G7.

## Quick Start

### 1. Open the Interactive Visualizer
Open `demo.html` directly in Chrome or Edge (`file:///.../demo.html`) — no web server or build step required.

### 2. Build & Run the Java 25 Benchmark Suite
```powershell
javac -d out src\*.java
java -Xms256m -Xmx512m -cp out BenchmarkRunner
```

## Verified Results Summary (Java 25 HotSpot C2 · Intel Core i5-1135G7)

- **Startup Precomputation (`Algorithm 1`):** `300.30 µs` (`0.30 ms`) across 4,096 square pairs (`32 KB` lookup table)
- **Canonical Perft Verification (Gate 1):** 100% exact across all 5 modes (`Startpos D6 = 119,060,324`, `Kiwipete D5 = 193,690,690`, `Pos 3 Pin/EP D6 = 11,030,083`)
- **Differential Oracle (Gate 2):** `1,000 / 1,000` randomized walled 8×8 boards (`5%`, `10%`, `15%`, `20%` walls) matched the 2D array oracle with zero discrepancies
- **Non-Bulk Perft Throughput (`Mean ± SD`, 10 runs):** `17.20 ± 1.73 MN/s` (Start D5), `19.94 ± 1.33 MN/s` (Kiwipete D4), `18.43 ± 2.07 MN/s` (Pos 3 D5) — **`1.92x–2.08x`** faster than Runtime DDA (`Engine B`) and **`2.81x–3.37x`** faster than 2D Array (`Engine A`)
- **Bulk-Counted Reference (`Engine C` Depth 1):** `86.65 MN/s` (Start D6), `114.28 MN/s` (Kiwipete D5), `85.12 MN/s` (Pos 3 D6)
- **Isolated Path Validation (`10M` queries):** `2.45–2.88 ns/query` (`9.33x–11.69x` faster than Runtime DDA across `0%–20%` wall coverage)
