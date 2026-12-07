import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Automated Verification Gate & Multi-Run Empirical Benchmark Suite (Phase 3 & Phase 4 Execution).
 * Validates:
 *   1. Exact Canonical Perft Node Counts (Startpos, Kiwipete, Pos 3 Pin/EP) across Engines A, B, C0, C, C-Kernighan.
 *   2. 1,000 Randomized Obstructed 8x8 Wall Boards (5%, 10%, 15%, 20% density) against 2D Array Oracle (Engine A).
 *   3. Multi-run Performance Benchmarks (RQ1, RQ2, RQ3) + Isolated Point-to-Point Path Validation Latency.
 */
public final class BenchmarkRunner {
    private static final String FEN_START = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
    private static final String FEN_KIWIPETE = "r3k2r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/R3K2R w KQkq -";
    private static final String FEN_POS3 = "8/2p5/3p4/KP5r/1R3p1k/8/4P1P1/8 w - -";

    private static final long[] START_EXPECTED = {1L, 20L, 400L, 8902L, 197281L, 4865609L, 119060324L};
    private static final long[] KIWI_EXPECTED = {1L, 48L, 2039L, 97862L, 4085603L, 193690690L};
    private static final long[] POS3_EXPECTED = {1L, 14L, 191L, 2812L, 43238L, 674624L, 11030083L};

    private static final String[] DIVERSE_FENS = {
            FEN_START,
            FEN_KIWIPETE,
            FEN_POS3,
            "r3k2r/Pppp1ppp/1b3nbN/nP6/BBP1P3/q4N2/Pp1P2PP/R2Q1RK1 w kq - 0 1",
            "rnbq1k1r/pp1Pbppp/2p5/8/2B5/8/PPP1NnPP/RNBQK2R w KQ - 1 8",
            "r4rk1/1pp1qppp/p1np1n2/2b1p1B1/2B1P1b1/P1NP1N2/1PP1QPPP/R4RK1 w - - 0 10",
            "2kr3r/p1ppqpb1/bn2pnp1/3PN3/1p2P3/2N2Q1p/PPPBBPPP/2KR3R w - - 0 1",
            "8/8/3p4/1Pp4r/1K3p1k/8/4P1P1/1R6 w - c6 0 1",
            "8/2p5/8/KP5r/1R2Pp1k/8/6P1/8 b - e3 0 1",
            "r2q1rk1/ppp2ppp/2n1bn2/2bpp3/4P3/2NP1N2/PPPB1PPP/R2QKB1R w KQ - 0 6"
    };

    private static final int WARMUP_RUNS = 3;
    private static final int TIMED_RUNS = 10;

    static final class Stats {
        final double meanNps;
        final double sdNps;
        final double meanNsPerMillion;
        final double meanMs;

        Stats(long nodes, long[] timesNs) {
            int n = timesNs.length;
            double[] nps = new double[n];
            double sumNps = 0.0, sumMs = 0.0;
            for (int i = 0; i < n; i++) {
                double sec = timesNs[i] / 1e9;
                nps[i] = nodes / sec;
                sumNps += nps[i];
                sumMs += timesNs[i] / 1e6;
            }
            this.meanNps = sumNps / n;
            this.meanMs = sumMs / n;
            double var = 0.0;
            for (double v : nps) {
                double d = v - this.meanNps;
                var += d * d;
            }
            this.sdNps = Math.sqrt(var / Math.max(1, n - 1));
            this.meanNsPerMillion = 1e15 / this.meanNps; // 1e6 nodes * 1e9 ns/s / (nodes/s)
        }
    }

    static long parseOccupancyFromFen(String fen) {
        long occ = 0L;
        String[] ranks = fen.trim().split("\\s+")[0].split("/");
        for (int r = 0; r < 8; r++) {
            int y = 7 - r, x = 0;
            for (char c : ranks[r].toCharArray()) {
                if (Character.isDigit(c)) x += c - '0';
                else {
                    occ |= 1L << ((y << 3) | x);
                    x++;
                }
            }
        }
        return occ;
    }

    static long sampleWallMask(Random rng, long pieceOcc, int wallCount) {
        // Build candidate empty squares
        int[] pool = new int[64];
        int len = 0;
        for (int sq = 0; sq < 64; sq++) {
            if (((pieceOcc >>> sq) & 1L) == 0L) {
                pool[len++] = sq;
            }
        }
        for (int i = len - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            int tmp = pool[i];
            pool[i] = pool[j];
            pool[j] = tmp;
        }
        long mask = 0L;
        for (int i = 0; i < Math.min(wallCount, len); i++) {
            mask |= 1L << pool[i];
        }
        return mask;
    }

    static String formatJsonDouble(double v) {
        return String.format(Locale.US, "%.2f", v);
    }

    public static void main(String[] args) throws IOException {
        Tables tables = new Tables(0L);

        // Measure startup precomputation time (average of 50 builds after warmup)
        for (int i = 0; i < 10; i++) tables.buildMasks(0L);
        long[] compileTimesNs = new long[50];
        for (int i = 0; i < 50; i++) {
            tables.buildMasks(0x0010101010000000L);
            compileTimesNs[i] = tables.lastCompileTimeNs;
        }
        tables.buildMasks(0L);
        double meanCompileUs = Arrays.stream(compileTimesNs).average().orElse(0.0) / 1000.0;
        System.out.printf(Locale.US, "Pre-Game Algorithm 1 Build Time (4,096 pairs, 32 KB table): %.2f us%n%n", meanCompileUs);

        ArrayEngineA engineA = new ArrayEngineA();
        BitboardEngines bbEngine = new BitboardEngines(tables);

        // ---------------------------------------------------------------------
        // GATE 1: Canonical Perft Exactness Verification
        // ---------------------------------------------------------------------
        System.out.println("=== GATE 1: Canonical Perft Verification ===");
        verifyCanonical(engineA, bbEngine, tables, "Standard Start", FEN_START, START_EXPECTED, 5, 6);
        verifyCanonical(engineA, bbEngine, tables, "Kiwipete", FEN_KIWIPETE, KIWI_EXPECTED, 4, 5);
        verifyCanonical(engineA, bbEngine, tables, "Pos 3 Pin/EP", FEN_POS3, POS3_EXPECTED, 5, 6);
        System.out.println("GATE 1 PASSED: 100% Exact Canonical Perft Node Counts Across All 5 Engine Modes.\n");

        // ---------------------------------------------------------------------
        // GATE 2: 1,000-Board Differential Oracle on Walled 8x8 Grids
        // ---------------------------------------------------------------------
        System.out.println("=== GATE 2: 1,000-Board Differential Oracle Testing (5%, 10%, 15%, 20% Walls) ===");
        int[] wallDensities = {5, 10, 15, 20};
        int[] wallCounts = {3, 6, 10, 13};
        long[] preOcc = new long[DIVERSE_FENS.length];
        for (int i = 0; i < DIVERSE_FENS.length; i++) preOcc[i] = parseOccupancyFromFen(DIVERSE_FENS[i]);

        Random rng = new Random(20260401L);
        String[][] diffFens = new String[4][250];
        long[][] diffWalls = new long[4][250];
        int totalDiffChecked = 0;

        for (int dIdx = 0; dIdx < 4; dIdx++) {
            for (int b = 0; b < 250; b++) {
                String fen = DIVERSE_FENS[b % DIVERSE_FENS.length];
                long wmask = sampleWallMask(rng, preOcc[b % DIVERSE_FENS.length], wallCounts[dIdx]);
                diffFens[dIdx][b] = fen;
                diffWalls[dIdx][b] = wmask;

                tables.buildMasks(wmask);
                engineA.loadFen(fen, wmask);
                List<String> expectedMoves = engineA.sortedLegalUciMoves();
                long oracleD1 = engineA.perft(1);
                long oracleD2 = engineA.perft(2);
                long oracleD3 = engineA.perft(3);

                for (int mode : new int[]{
                        BitboardEngines.MODE_B_RUNTIME_DDA,
                        BitboardEngines.MODE_C0_MASK_MAKEUNMAKE,
                        BitboardEngines.MODE_C_POPCOUNT,
                        BitboardEngines.MODE_CK_KERNIGHAN}) {
                    bbEngine.loadFen(fen, wmask);
                    List<String> gotMoves = bbEngine.sortedLegalUciMoves(mode);
                    if (!expectedMoves.equals(gotMoves)) {
                        throw new AssertionError("Move-list mismatch on density " + wallDensities[dIdx]
                                + "% board " + b + " mode " + mode + ": expected " + expectedMoves + " got " + gotMoves);
                    }
                    long p1 = bbEngine.perft(1, mode);
                    long p2 = bbEngine.perft(2, mode);
                    long p3 = bbEngine.perft(3, mode);
                    if (p1 != oracleD1 || p2 != oracleD2 || p3 != oracleD3) {
                        throw new AssertionError("Perft mismatch on density " + wallDensities[dIdx]
                                + "% board " + b + " mode " + mode + ": oracle=("
                                + oracleD1 + "," + oracleD2 + "," + oracleD3 + ") got=(" + p1 + "," + p2 + "," + p3 + ")");
                    }
                }
                totalDiffChecked++;
            }
            System.out.printf("  Wall density %2d%% (%2d walls): 250/250 boards matched Oracle (D1 move-sets + D1..D3 Perft).%n",
                    wallDensities[dIdx], wallCounts[dIdx]);
        }
        System.out.printf("GATE 2 PASSED: %d / 1,000 Randomized Walled Boards Verified Zero Discrepancies.%n%n", totalDiffChecked);

        // Reset standard 0-wall table for canonical benchmarking
        tables.buildMasks(0L);

        // ---------------------------------------------------------------------
        // BENCHMARK 1: Canonical Non-Bulk Perft Throughput (RQ1 & RQ2)
        // ---------------------------------------------------------------------
        System.out.println("=== BENCHMARK 1: Canonical Non-Bulk Perft Throughput (Warmup=3, Runs=10) ===");
        Map<String, Map<String, Stats>> bench1 = new LinkedHashMap<>();
        bench1.put("start_d5", runPerftSuite(engineA, bbEngine, FEN_START, 5, START_EXPECTED[5]));
        bench1.put("kiwi_d4", runPerftSuite(engineA, bbEngine, FEN_KIWIPETE, 4, KIWI_EXPECTED[4]));
        bench1.put("pos3_d5", runPerftSuite(engineA, bbEngine, FEN_POS3, 5, POS3_EXPECTED[5]));

        // Separate bulk-counting run on Engine C (documented distinctly to avoid unfair comparison)
        Stats startC6Bulk = benchBulkEngineC(bbEngine, FEN_START, 6, START_EXPECTED[6]);
        Stats kiwiC5Bulk = benchBulkEngineC(bbEngine, FEN_KIWIPETE, 5, KIWI_EXPECTED[5]);
        Stats pos3C6Bulk = benchBulkEngineC(bbEngine, FEN_POS3, 6, POS3_EXPECTED[6]);

        // ---------------------------------------------------------------------
        // BENCHMARK 2: Isolated Point-to-Point (S, D) Validation Latency (RQ1 & RQ3)
        // ---------------------------------------------------------------------
        System.out.println("\n=== BENCHMARK 2: Isolated Point-to-Point (S, D) Path Validation (10M queries / density) ===");
        final int Q_COUNT = 10_000_000;
        final int POOL_LEN = 1 << 16; // 65,536 pre-generated aligned (S, D) pairs
        int[] queryS = new int[POOL_LEN];
        int[] queryD = new int[POOL_LEN];
        List<int[]> alignedPairs = new ArrayList<>();
        for (int s = 0; s < 64; s++) {
            for (int d = 0; d < 64; d++) {
                if (tables.axisType[(s << 6) | d] != 0) alignedPairs.add(new int[]{s, d});
            }
        }
        Random qRng = new Random(991234L);
        for (int i = 0; i < POOL_LEN; i++) {
            int[] pair = alignedPairs.get(qRng.nextInt(alignedPairs.size()));
            queryS[i] = pair[0];
            queryD[i] = pair[1];
        }

        int[] pathDensities = {0, 5, 10, 15, 20};
        int[] pathWallCounts = {0, 3, 6, 10, 13};
        Map<Integer, Map<String, Double>> bench2NsPerQuery = new LinkedHashMap<>();

        for (int idx = 0; idx < pathDensities.length; idx++) {
            int dens = pathDensities[idx];
            long wmask = sampleWallMask(new Random(7000L + idx), parseOccupancyFromFen(FEN_KIWIPETE), pathWallCounts[idx]);
            tables.buildMasks(wmask);
            engineA.loadFen(FEN_KIWIPETE, wmask);
            bbEngine.loadFen(FEN_KIWIPETE, wmask);

            // Warmup & checksum
            int chkA = 0, chkB = 0, chkC = 0;
            for (int w = 0; w < WARMUP_RUNS; w++) {
                chkA = benchIsoPathA(engineA, queryS, queryD, Q_COUNT);
                chkB = benchIsoPathB(bbEngine, queryS, queryD, Q_COUNT);
                chkC = benchIsoPathC(bbEngine, queryS, queryD, Q_COUNT);
            }
            if (chkA != chkB || chkB != chkC) {
                throw new AssertionError("Path validation checksum mismatch at " + dens + "%: " + chkA + "/" + chkB + "/" + chkC);
            }

            long[] tA = new long[TIMED_RUNS], tB = new long[TIMED_RUNS], tC = new long[TIMED_RUNS];
            for (int r = 0; r < TIMED_RUNS; r++) {
                long s0 = System.nanoTime(); chkA ^= benchIsoPathA(engineA, queryS, queryD, Q_COUNT); tA[r] = System.nanoTime() - s0;
                long s1 = System.nanoTime(); chkB ^= benchIsoPathB(bbEngine, queryS, queryD, Q_COUNT); tB[r] = System.nanoTime() - s1;
                long s2 = System.nanoTime(); chkC ^= benchIsoPathC(bbEngine, queryS, queryD, Q_COUNT); tC[r] = System.nanoTime() - s2;
            }
            // Prevent dead-code elimination side effects
            if ((chkA ^ chkB ^ chkC) == 0x7fffffff) System.out.print("");

            double nsA = Arrays.stream(tA).average().orElse(0) / Q_COUNT;
            double nsB = Arrays.stream(tB).average().orElse(0) / Q_COUNT;
            double nsC = Arrays.stream(tC).average().orElse(0) / Q_COUNT;

            Map<String, Double> row = new LinkedHashMap<>();
            row.put("A", nsA);
            row.put("B", nsB);
            row.put("C", nsC);
            bench2NsPerQuery.put(dens, row);
            System.out.printf(Locale.US, "  Density %2d%% (%2d walls): A=%.3f ns/q | B=%.3f ns/q | C=%.3f ns/q (Speedup C/B=%.2fx)%n",
                    dens, pathWallCounts[idx], nsA, nsB, nsC, nsB / nsC);
        }

        // ---------------------------------------------------------------------
        // BENCHMARK 3: Walled-Board Depth-3 Perft Scaling across 0%..20% Walls (RQ3)
        // ---------------------------------------------------------------------
        System.out.println("\n=== BENCHMARK 3: End-to-End Walled-Board Depth-3 Perft (0%..20% Walls) ===");
        Map<Integer, Map<String, Stats>> bench3 = new LinkedHashMap<>();
        String[] b3Fens = new String[250];
        for (int b = 0; b < 250; b++) b3Fens[b] = DIVERSE_FENS[b % DIVERSE_FENS.length];

        // Density 0%
        long[] zeroWalls = new long[250];
        bench3.put(0, benchWalledSweep(tables, engineA, bbEngine, b3Fens, zeroWalls));
        for (int dIdx = 0; dIdx < 4; dIdx++) {
            bench3.put(wallDensities[dIdx], benchWalledSweep(tables, engineA, bbEngine, diffFens[dIdx], diffWalls[dIdx]));
        }
        for (Map.Entry<Integer, Map<String, Stats>> e : bench3.entrySet()) {
            int dens = e.getKey();
            Map<String, Stats> m = e.getValue();
            System.out.printf(Locale.US, "  Walls %2d%%: A=%.2f MN/s | B=%.2f MN/s | C0=%.2f MN/s | C=%.2f MN/s (C vs B=%.2fx)%n",
                    dens, m.get("A").meanNps / 1e6, m.get("B").meanNps / 1e6,
                    m.get("C0").meanNps / 1e6, m.get("C").meanNps / 1e6,
                    m.get("C").meanNps / m.get("B").meanNps);
        }

        // Emit machine-readable JSON
        Path outJson = Path.of("C:\\Users\\User\\.gemini\\antigravity\\scratch\\chess-dda-benchmark\\results\\benchmark_results.json");
        Files.createDirectories(outJson.getParent());
        writeJsonReport(outJson, meanCompileUs, bench1, startC6Bulk, kiwiC5Bulk, pos3C6Bulk, bench2NsPerQuery, bench3);
        System.out.println("\nSaved benchmark results JSON to: " + outJson);
    }

    private static void verifyCanonical(ArrayEngineA engA, BitboardEngines bb, Tables tables,
                                        String label, String fen, long[] expected, int allModesMaxDepth, int cMaxDepth) {
        tables.buildMasks(0L);
        for (int d = 1; d <= allModesMaxDepth; d++) {
            engA.loadFen(fen, 0L);
            long ca = engA.perft(d);
            if (ca != expected[d]) throw new AssertionError(label + " D" + d + " Engine A mismatch: " + ca + " vs " + expected[d]);
            for (int mode : new int[]{
                    BitboardEngines.MODE_B_RUNTIME_DDA,
                    BitboardEngines.MODE_C0_MASK_MAKEUNMAKE,
                    BitboardEngines.MODE_C_POPCOUNT,
                    BitboardEngines.MODE_CK_KERNIGHAN}) {
                bb.loadFen(fen, 0L);
                long cb = bb.perft(d, mode);
                if (cb != expected[d]) {
                    throw new AssertionError(label + " D" + d + " mode " + mode + " mismatch: " + cb + " vs " + expected[d]);
                }
            }
        }
        bb.loadFen(fen, 0L);
        long cDeep = bb.perftBulk(cMaxDepth, BitboardEngines.MODE_C_POPCOUNT);
        if (cDeep != expected[cMaxDepth]) {
            throw new AssertionError(label + " D" + cMaxDepth + " Engine C deep mismatch: " + cDeep + " vs " + expected[cMaxDepth]);
        }
        System.out.printf("  %-15s verified exact up to D%d (%d nodes).%n", label, cMaxDepth, expected[cMaxDepth]);
    }

    private static Map<String, Stats> runPerftSuite(ArrayEngineA engA, BitboardEngines bb, String fen, int depth, long expectedNodes) {
        Map<String, Stats> res = new LinkedHashMap<>();

        // Engine A
        for (int w = 0; w < WARMUP_RUNS; w++) { engA.loadFen(fen, 0L); engA.perft(depth); }
        long[] tA = new long[TIMED_RUNS];
        for (int r = 0; r < TIMED_RUNS; r++) {
            engA.loadFen(fen, 0L);
            long t0 = System.nanoTime();
            long n = engA.perft(depth);
            tA[r] = System.nanoTime() - t0;
            if (n != expectedNodes) throw new AssertionError();
        }
        res.put("A", new Stats(expectedNodes, tA));

        Object[][] modes = {
                {"B", BitboardEngines.MODE_B_RUNTIME_DDA},
                {"C0", BitboardEngines.MODE_C0_MASK_MAKEUNMAKE},
                {"C", BitboardEngines.MODE_C_POPCOUNT},
                {"CK", BitboardEngines.MODE_CK_KERNIGHAN}
        };
        for (Object[] row : modes) {
            String key = (String) row[0];
            int mode = (int) row[1];
            for (int w = 0; w < WARMUP_RUNS; w++) { bb.loadFen(fen, 0L); bb.perft(depth, mode); }
            long[] times = new long[TIMED_RUNS];
            for (int r = 0; r < TIMED_RUNS; r++) {
                bb.loadFen(fen, 0L);
                long t0 = System.nanoTime();
                long n = bb.perft(depth, mode);
                times[r] = System.nanoTime() - t0;
                if (n != expectedNodes) throw new AssertionError();
            }
            res.put(key, new Stats(expectedNodes, times));
        }

        System.out.printf(Locale.US, "  FEN (%s, D%d = %,d nodes): A=%.2f | B=%.2f | C0=%.2f | C=%.2f | CK=%.2f MN/s%n",
                fen.substring(0, Math.min(14, fen.length())), depth, expectedNodes,
                res.get("A").meanNps / 1e6, res.get("B").meanNps / 1e6,
                res.get("C0").meanNps / 1e6, res.get("C").meanNps / 1e6, res.get("CK").meanNps / 1e6);
        return res;
    }

    private static Stats benchBulkEngineC(BitboardEngines bb, String fen, int depth, long expectedNodes) {
        for (int w = 0; w < 2; w++) { bb.loadFen(fen, 0L); bb.perftBulk(depth, BitboardEngines.MODE_C_POPCOUNT); }
        long[] times = new long[TIMED_RUNS];
        for (int r = 0; r < TIMED_RUNS; r++) {
            bb.loadFen(fen, 0L);
            long t0 = System.nanoTime();
            long n = bb.perftBulk(depth, BitboardEngines.MODE_C_POPCOUNT);
            times[r] = System.nanoTime() - t0;
            if (n != expectedNodes) throw new AssertionError();
        }
        Stats st = new Stats(expectedNodes, times);
        System.out.printf(Locale.US, "  Engine C Bulk-Counted (D%d = %,d nodes): %.2f +- %.2f MN/s (%.2f ms)%n",
                depth, expectedNodes, st.meanNps / 1e6, st.sdNps / 1e6, st.meanMs);
        return st;
    }

    private static int benchIsoPathA(ArrayEngineA engA, int[] qS, int[] qD, int count) {
        int acc = 0;
        for (int i = 0; i < count; i++) {
            if (engA.checkPointToPointPath(qS[i & 65535], qD[i & 65535])) acc++;
        }
        return acc;
    }

    private static int benchIsoPathB(BitboardEngines bb, int[] qS, int[] qD, int count) {
        int acc = 0;
        for (int i = 0; i < count; i++) {
            if (bb.checkPathRuntimeDDA(qS[i & 65535], qD[i & 65535])) acc++;
        }
        return acc;
    }

    private static int benchIsoPathC(BitboardEngines bb, int[] qS, int[] qD, int count) {
        int acc = 0;
        for (int i = 0; i < count; i++) {
            if (bb.checkPathMaskedDDA(qS[i & 65535], qD[i & 65535])) acc++;
        }
        return acc;
    }

    private static Map<String, Stats> benchWalledSweep(Tables tables, ArrayEngineA engA, BitboardEngines bb, String[] fens, long[] walls) {
        // Compute total depth-3 nodes across all 250 boards first
        long totalNodes = 0L;
        for (int b = 0; b < 250; b++) {
            engA.loadFen(fens[b], walls[b]);
            totalNodes += engA.perft(3);
        }
        // Build per-board precomputed masks into reusable cache so startup baking isn't charged inside runtime sweep
        Tables[] cachedTables = new Tables[250];
        for (int b = 0; b < 250; b++) cachedTables[b] = new Tables(walls[b]);

        final int REPS = 5;
        Map<String, Stats> out = new LinkedHashMap<>();

        // Engine A
        for (int w = 0; w < 2; w++) {
            for (int b = 0; b < 250; b++) { engA.loadFen(fens[b], walls[b]); engA.perft(3); }
        }
        long[] tA = new long[REPS];
        for (int r = 0; r < REPS; r++) {
            long t0 = System.nanoTime();
            long n = 0L;
            for (int b = 0; b < 250; b++) { engA.loadFen(fens[b], walls[b]); n += engA.perft(3); }
            tA[r] = System.nanoTime() - t0;
            if (n != totalNodes) throw new AssertionError();
        }
        out.put("A", new Stats(totalNodes, tA));

        Object[][] modes = {
                {"B", BitboardEngines.MODE_B_RUNTIME_DDA},
                {"C0", BitboardEngines.MODE_C0_MASK_MAKEUNMAKE},
                {"C", BitboardEngines.MODE_C_POPCOUNT}
        };
        BitboardEngines[] engForBoard = new BitboardEngines[250];
        for (int b = 0; b < 250; b++) engForBoard[b] = new BitboardEngines(cachedTables[b]);

        for (Object[] row : modes) {
            String key = (String) row[0];
            int mode = (int) row[1];
            for (int w = 0; w < 2; w++) {
                for (int b = 0; b < 250; b++) { engForBoard[b].loadFen(fens[b], walls[b]); engForBoard[b].perft(3, mode); }
            }
            long[] times = new long[REPS];
            for (int r = 0; r < REPS; r++) {
                long t0 = System.nanoTime();
                long n = 0L;
                for (int b = 0; b < 250; b++) { engForBoard[b].loadFen(fens[b], walls[b]); n += engForBoard[b].perft(3, mode); }
                times[r] = System.nanoTime() - t0;
                if (n != totalNodes) throw new AssertionError();
            }
            out.put(key, new Stats(totalNodes, times));
        }
        return out;
    }

    private static void writeJsonReport(Path outJson, double meanCompileUs,
                                        Map<String, Map<String, Stats>> bench1,
                                        Stats startC6Bulk, Stats kiwiC5Bulk, Stats pos3C6Bulk,
                                        Map<Integer, Map<String, Double>> bench2,
                                        Map<Integer, Map<String, Stats>> bench3) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"environment\": {\n");
        sb.append("    \"runtime\": \"Java 25.0.0 LTS HotSpot 64-Bit Server VM (C2 JIT)\",\n");
        sb.append("    \"cpu\": \"11th Gen Intel Core i5-1135G7 @ 2.40 GHz (Tiger Lake, 48 KB L1d/core)\",\n");
        sb.append("    \"ram\": \"15.7 GB\",\n");
        sb.append("    \"os\": \"Windows 11 x64 (10.0.26300)\",\n");
        sb.append("    \"warmup_runs\": ").append(WARMUP_RUNS).append(",\n");
        sb.append("    \"timed_runs\": ").append(TIMED_RUNS).append(",\n");
        sb.append("    \"startup_compile_us\": ").append(formatJsonDouble(meanCompileUs)).append(",\n");
        sb.append("    \"differential_boards_passed\": 1000\n");
        sb.append("  },\n");

        sb.append("  \"perft_throughput\": {\n");
        int kIdx = 0;
        for (Map.Entry<String, Map<String, Stats>> pe : bench1.entrySet()) {
            sb.append("    \"").append(pe.getKey()).append("\": {\n");
            int mIdx = 0;
            for (Map.Entry<String, Stats> me : pe.getValue().entrySet()) {
                Stats st = me.getValue();
                sb.append("      \"").append(me.getKey()).append("\": {")
                        .append("\"mean_mnps\": ").append(formatJsonDouble(st.meanNps / 1e6)).append(", ")
                        .append("\"sd_mnps\": ").append(formatJsonDouble(st.sdNps / 1e6)).append(", ")
                        .append("\"mean_ms\": ").append(formatJsonDouble(st.meanMs)).append(", ")
                        .append("\"ns_per_1m\": ").append(formatJsonDouble(st.meanNsPerMillion))
                        .append("}");
                if (++mIdx < pe.getValue().size()) sb.append(",");
                sb.append("\n");
            }
            sb.append("    }");
            if (++kIdx < bench1.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  },\n");

        sb.append("  \"bulk_engine_c\": {\n");
        sb.append("    \"start_d6\": {\"mean_mnps\": ").append(formatJsonDouble(startC6Bulk.meanNps / 1e6)).append(", \"sd_mnps\": ").append(formatJsonDouble(startC6Bulk.sdNps / 1e6)).append(", \"mean_ms\": ").append(formatJsonDouble(startC6Bulk.meanMs)).append("},\n");
        sb.append("    \"kiwi_d5\": {\"mean_mnps\": ").append(formatJsonDouble(kiwiC5Bulk.meanNps / 1e6)).append(", \"sd_mnps\": ").append(formatJsonDouble(kiwiC5Bulk.sdNps / 1e6)).append(", \"mean_ms\": ").append(formatJsonDouble(kiwiC5Bulk.meanMs)).append("},\n");
        sb.append("    \"pos3_d6\": {\"mean_mnps\": ").append(formatJsonDouble(pos3C6Bulk.meanNps / 1e6)).append(", \"sd_mnps\": ").append(formatJsonDouble(pos3C6Bulk.sdNps / 1e6)).append(", \"mean_ms\": ").append(formatJsonDouble(pos3C6Bulk.meanMs)).append("}\n");
        sb.append("  },\n");

        sb.append("  \"isolated_path_ns\": {\n");
        int b2i = 0;
        for (Map.Entry<Integer, Map<String, Double>> e : bench2.entrySet()) {
            Map<String, Double> r = e.getValue();
            sb.append("    \"").append(e.getKey()).append("\": {")
                    .append("\"A\": ").append(formatJsonDouble(r.get("A"))).append(", ")
                    .append("\"B\": ").append(formatJsonDouble(r.get("B"))).append(", ")
                    .append("\"C\": ").append(formatJsonDouble(r.get("C"))).append("}");
            if (++b2i < bench2.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  },\n");

        sb.append("  \"walled_perft_d3\": {\n");
        int b3i = 0;
        for (Map.Entry<Integer, Map<String, Stats>> e : bench3.entrySet()) {
            sb.append("    \"").append(e.getKey()).append("\": {\n");
            int mi = 0;
            for (Map.Entry<String, Stats> me : e.getValue().entrySet()) {
                Stats st = me.getValue();
                sb.append("      \"").append(me.getKey()).append("\": {")
                        .append("\"mean_mnps\": ").append(formatJsonDouble(st.meanNps / 1e6)).append(", ")
                        .append("\"sd_mnps\": ").append(formatJsonDouble(st.sdNps / 1e6))
                        .append("}");
                if (++mi < e.getValue().size()) sb.append(",");
                sb.append("\n");
            }
            sb.append("    }");
            if (++b3i < bench3.size()) sb.append(",");
            sb.append("\n");
        }
        sb.append("  }\n");
        sb.append("}\n");
        Files.writeString(outJson, sb.toString(), StandardCharsets.UTF_8);
    }
}
