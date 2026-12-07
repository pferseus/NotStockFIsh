import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Shared 64-bit bitboard position state supporting four sliding/legality engine modes:
 *  - MODE_B_RUNTIME_DDA      : Runtime DDA ray stepping + make/unmake king safety
 *  - MODE_C0_MASK_MAKEUNMAKE : Precomputed 32 KB masks + make/unmake (RQ2 ablation)
 *  - MODE_C_POPCOUNT         : Precomputed 32 KB masks + 5-stage POPCNT pin filter + wall baking
 *  - MODE_CK_KERNIGHAN       : Identical to C except Kernighan (b & (b-1))==0 pin test (Stockfish variant)
 */
public final class BitboardEngines {
    public static final int MODE_B_RUNTIME_DDA = 1;
    public static final int MODE_C0_MASK_MAKEUNMAKE = 2;
    public static final int MODE_C_POPCOUNT = 3;
    public static final int MODE_CK_KERNIGHAN = 4;

    // Pieces: 0..5 = W P,N,B,R,Q,K; 6..11 = B p,n,b,r,q,k
    private final long[] bb = new long[12];
    private final long[] occ = new long[2];
    private long wallMask;
    private long allOcc; // occ[0] | occ[1] | wallMask
    private final int[] pieceAt = new int[64]; // -1=empty, -2=wall, 0..11=piece
    private int side;
    private int castling;
    private int epSq = -1;
    private final int[] kingSq = new int[2];

    private final Tables tables;
    private final int[][] moveStack = new int[32][256];
    private final int[] undoCap = new int[32];
    private final int[] undoCastle = new int[32];
    private final int[] undoEp = new int[32];
    private final int[] undoK0 = new int[32];
    private final int[] undoK1 = new int[32];
    private final long[] pinMask = new long[64];

    public BitboardEngines(Tables tables) {
        this.tables = tables;
    }

    public void loadFen(String fen, long wallMask) {
        this.wallMask = wallMask;
        for (int i = 0; i < 12; i++) bb[i] = 0L;
        occ[0] = 0L;
        occ[1] = 0L;
        for (int i = 0; i < 64; i++) {
            pieceAt[i] = (((wallMask >>> i) & 1L) != 0L) ? -2 : -1;
        }
        String[] parts = fen.trim().split("\\s+");
        String[] ranks = parts[0].split("/");
        for (int fenRank = 0; fenRank < 8; fenRank++) {
            int y = 7 - fenRank;
            int x = 0;
            for (char c : ranks[fenRank].toCharArray()) {
                if (Character.isDigit(c)) {
                    x += c - '0';
                } else {
                    int p = switch (c) {
                        case 'P' -> 0;
                        case 'N' -> 1;
                        case 'B' -> 2;
                        case 'R' -> 3;
                        case 'Q' -> 4;
                        case 'K' -> 5;
                        case 'p' -> 6;
                        case 'n' -> 7;
                        case 'b' -> 8;
                        case 'r' -> 9;
                        case 'q' -> 10;
                        case 'k' -> 11;
                        default -> throw new IllegalArgumentException("Bad FEN char: " + c);
                    };
                    int sq = (y << 3) | x;
                    long bit = 1L << sq;
                    bb[p] |= bit;
                    occ[p < 6 ? 0 : 1] |= bit;
                    pieceAt[sq] = p;
                    if (p == 5) kingSq[0] = sq;
                    if (p == 11) kingSq[1] = sq;
                    x++;
                }
            }
        }
        allOcc = occ[0] | occ[1] | wallMask;
        side = parts[1].equals("w") ? 0 : 1;
        castling = 0;
        if (parts.length > 2 && !parts[2].equals("-")) {
            String cs = parts[2];
            if (cs.contains("K")) castling |= 1;
            if (cs.contains("Q")) castling |= 2;
            if (cs.contains("k")) castling |= 4;
            if (cs.contains("q")) castling |= 8;
        }
        epSq = -1;
        if (parts.length > 3 && !parts[3].equals("-")) {
            int ex = parts[3].charAt(0) - 'a';
            int ey = parts[3].charAt(1) - '1';
            epSq = (ey << 3) | ex;
        }
    }

    /**
     * Isolated point-to-point path validation for Benchmark 2 (RQ1 & RQ3).
     * Engine B runs runtime DDA coordinate stepping with inner-loop wall checks.
     */
    public boolean checkPathRuntimeDDA(int s, int d) {
        if (((wallMask >>> s) & 1L) != 0L || ((wallMask >>> d) & 1L) != 0L) return false;
        int xs = s & 7, ys = s >>> 3;
        int xd = d & 7, yd = d >>> 3;
        int dx = xd - xs, dy = yd - ys;
        if (s == d || !(dx == 0 || dy == 0 || Math.abs(dx) == Math.abs(dy))) return false;
        int sx = Integer.compare(dx, 0);
        int sy = Integer.compare(dy, 0);
        int x = xs + sx, y = ys + sy;
        while (x != xd || y != yd) {
            int sq = (y << 3) | x;
            if (((wallMask >>> sq) & 1L) != 0L) return false;
            if (((allOcc >>> sq) & 1L) != 0L) return false;
            x += sx;
            y += sy;
        }
        return true;
    }

    /**
     * Isolated point-to-point path validation for Benchmark 2 (RQ1 & RQ3).
     * Engine C evaluates Eq. (4) with pre-baked WallMask in BetweenSquareMask.
     */
    public boolean checkPathMaskedDDA(int s, int d) {
        return tables.axisType[(s << 6) | d] != 0
                && (tables.betweenSquareMask[(s << 6) | d] & allOcc) == 0L;
    }

    private static int encode(int from, int to, int promo, int flag) {
        return from | (to << 6) | (promo << 12) | (flag << 15);
    }

    private static int pushPromo(int[] buf, int count, int from, int to) {
        buf[count++] = encode(from, to, Tables.PROMO_Q, Tables.FLAG_NORMAL);
        buf[count++] = encode(from, to, Tables.PROMO_R, Tables.FLAG_NORMAL);
        buf[count++] = encode(from, to, Tables.PROMO_B, Tables.FLAG_NORMAL);
        buf[count++] = encode(from, to, Tables.PROMO_N, Tables.FLAG_NORMAL);
        return count;
    }

    // -------------------------------------------------------------------------
    // Attack detection helpers
    // -------------------------------------------------------------------------
    private boolean isAttackedRuntimeDDA(int sq, int bySide) {
        int base = bySide * 6;
        if ((Tables.PAWN_ATT[bySide ^ 1][sq] & bb[base]) != 0L) return true;
        if ((Tables.KNIGHT_ATT[sq] & bb[base + 1]) != 0L) return true;
        if ((Tables.KING_ATT[sq] & bb[base + 5]) != 0L) return true;

        int sx = sq & 7, sy = sq >>> 3;
        long enemyRQ = bb[base + 3] | bb[base + 4];
        long enemyBQ = bb[base + 2] | bb[base + 4];

        // 4 orthogonal rays
        for (int dir = 0; dir < 4; dir++) {
            int dx = (dir == 0) ? 1 : (dir == 1 ? -1 : 0);
            int dy = (dir == 2) ? 1 : (dir == 3 ? -1 : 0);
            int x = sx + dx, y = sy + dy;
            while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                int cur = (y << 3) | x;
                long bit = 1L << cur;
                if ((wallMask & bit) != 0L) break;
                if ((allOcc & bit) != 0L) {
                    if ((enemyRQ & bit) != 0L) return true;
                    break;
                }
                x += dx;
                y += dy;
            }
        }
        // 4 diagonal rays
        for (int dir = 0; dir < 4; dir++) {
            int dx = ((dir & 1) == 0) ? 1 : -1;
            int dy = ((dir & 2) == 0) ? 1 : -1;
            int x = sx + dx, y = sy + dy;
            while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                int cur = (y << 3) | x;
                long bit = 1L << cur;
                if ((wallMask & bit) != 0L) break;
                if ((allOcc & bit) != 0L) {
                    if ((enemyBQ & bit) != 0L) return true;
                    break;
                }
                x += dx;
                y += dy;
            }
        }
        return false;
    }

    private boolean isAttackedByMask(int sq, int bySide, long occMask) {
        int base = bySide * 6;
        if ((Tables.PAWN_ATT[bySide ^ 1][sq] & bb[base]) != 0L) return true;
        if ((Tables.KNIGHT_ATT[sq] & bb[base + 1]) != 0L) return true;
        if ((Tables.KING_ATT[sq] & bb[base + 5]) != 0L) return true;

        long[] between = tables.betweenSquareMask;
        int row = sq << 6;

        long rq = Tables.ROOK_RAYS[sq] & (bb[base + 3] | bb[base + 4]);
        while (rq != 0L) {
            int q = Long.numberOfTrailingZeros(rq);
            rq &= rq - 1L;
            if ((between[row | q] & occMask) == 0L) return true;
        }
        long bq = Tables.BISHOP_RAYS[sq] & (bb[base + 2] | bb[base + 4]);
        while (bq != 0L) {
            int q = Long.numberOfTrailingZeros(bq);
            bq &= bq - 1L;
            if ((between[row | q] & occMask) == 0L) return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Shared Make / Unmake
    // -------------------------------------------------------------------------
    private void makeMove(int move, int ply) {
        int from = move & 63;
        int to = (move >>> 6) & 63;
        int promo = (move >>> 12) & 7;
        int flag = (move >>> 15) & 3;

        undoCastle[ply] = castling;
        undoEp[ply] = epSq;
        undoK0[ply] = kingSq[0];
        undoK1[ply] = kingSq[1];

        int us = side;
        int them = us ^ 1;
        int mover = pieceAt[from];
        int cap = pieceAt[to];
        long fromBit = 1L << from;
        long toBit = 1L << to;

        bb[mover] ^= fromBit;
        occ[us] ^= fromBit;
        pieceAt[from] = -1;

        if (flag == Tables.FLAG_EP) {
            int capSq = (us == 0) ? (to - 8) : (to + 8);
            int epCapPiece = pieceAt[capSq];
            undoCap[ply] = epCapPiece;
            long capBit = 1L << capSq;
            bb[epCapPiece] ^= capBit;
            occ[them] ^= capBit;
            pieceAt[capSq] = -1;
        } else {
            undoCap[ply] = cap;
            if (cap >= 0) {
                bb[cap] ^= toBit;
                occ[them] ^= toBit;
            } else if (flag == Tables.FLAG_CASTLE) {
                int rFrom, rTo;
                if ((to & 7) == 6) {
                    rFrom = to + 1;
                    rTo = to - 1;
                } else {
                    rFrom = to - 2;
                    rTo = to + 1;
                }
                int rPiece = pieceAt[rFrom];
                long rfBit = 1L << rFrom;
                long rtBit = 1L << rTo;
                bb[rPiece] ^= rfBit | rtBit;
                occ[us] ^= rfBit | rtBit;
                pieceAt[rFrom] = -1;
                pieceAt[rTo] = rPiece;
            }
        }

        int placed = (promo != 0) ? (us * 6 + promo) : mover;
        bb[placed] |= toBit;
        occ[us] |= toBit;
        pieceAt[to] = placed;

        if (mover == 5) kingSq[0] = to;
        else if (mover == 11) kingSq[1] = to;

        allOcc = occ[0] | occ[1] | wallMask;
        castling &= Tables.CASTLE_MASK[from] & Tables.CASTLE_MASK[to];
        epSq = (flag == Tables.FLAG_DOUBLE_PUSH) ? ((from + to) >>> 1) : -1;
        side = them;
    }

    private void unmakeMove(int move, int ply) {
        side ^= 1;
        int us = side;
        int them = us ^ 1;
        int from = move & 63;
        int to = (move >>> 6) & 63;
        int promo = (move >>> 12) & 7;
        int flag = (move >>> 15) & 3;

        long fromBit = 1L << from;
        long toBit = 1L << to;
        int placed = pieceAt[to];
        int mover = (promo != 0) ? (us * 6) : placed;

        bb[placed] ^= toBit;
        occ[us] ^= toBit;
        bb[mover] |= fromBit;
        occ[us] |= fromBit;
        pieceAt[from] = mover;

        if (flag == Tables.FLAG_EP) {
            pieceAt[to] = -1;
            int capSq = (us == 0) ? (to - 8) : (to + 8);
            int epCapPiece = undoCap[ply];
            long capBit = 1L << capSq;
            bb[epCapPiece] |= capBit;
            occ[them] |= capBit;
            pieceAt[capSq] = epCapPiece;
        } else {
            int cap = undoCap[ply];
            pieceAt[to] = cap;
            if (cap >= 0) {
                bb[cap] |= toBit;
                occ[them] |= toBit;
            } else if (flag == Tables.FLAG_CASTLE) {
                int rFrom, rTo;
                if ((to & 7) == 6) {
                    rFrom = to + 1;
                    rTo = to - 1;
                } else {
                    rFrom = to - 2;
                    rTo = to + 1;
                }
                int rPiece = pieceAt[rTo];
                long rfBit = 1L << rFrom;
                long rtBit = 1L << rTo;
                bb[rPiece] ^= rfBit | rtBit;
                occ[us] ^= rfBit | rtBit;
                pieceAt[rTo] = -1;
                pieceAt[rFrom] = rPiece;
            }
        }

        allOcc = occ[0] | occ[1] | wallMask;
        castling = undoCastle[ply];
        epSq = undoEp[ply];
        kingSq[0] = undoK0[ply];
        kingSq[1] = undoK1[ply];
    }

    // -------------------------------------------------------------------------
    // Pseudo-legal move generation (shared by Engine B and Engine C0)
    // -------------------------------------------------------------------------
    private int generatePseudoMoves(int[] buf, boolean useMaskForSliders) {
        int count = 0;
        int us = side;
        int base = us * 6;
        long friendly = occ[us];
        long enemy = occ[us ^ 1];
        long notFriendlyOrWall = ~(friendly | wallMask);

        // Pawns
        long pawns = bb[base];
        int pushDir = (us == 0) ? 8 : -8;
        int startRank = (us == 0) ? 1 : 6;
        int promoRank = (us == 0) ? 7 : 0;
        while (pawns != 0L) {
            int from = Long.numberOfTrailingZeros(pawns);
            pawns &= pawns - 1L;
            int rank = from >>> 3;
            int one = from + pushDir;
            if ((allOcc & (1L << one)) == 0L) {
                if ((one >>> 3) == promoRank) {
                    count = pushPromo(buf, count, from, one);
                } else {
                    buf[count++] = encode(from, one, 0, Tables.FLAG_NORMAL);
                    if (rank == startRank) {
                        int two = one + pushDir;
                        if ((allOcc & (1L << two)) == 0L) {
                            buf[count++] = encode(from, two, 0, Tables.FLAG_DOUBLE_PUSH);
                        }
                    }
                }
            }
            long capTargets = Tables.PAWN_ATT[us][from] & enemy;
            while (capTargets != 0L) {
                int to = Long.numberOfTrailingZeros(capTargets);
                capTargets &= capTargets - 1L;
                if ((to >>> 3) == promoRank) {
                    count = pushPromo(buf, count, from, to);
                } else {
                    buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                }
            }
            if (epSq != -1 && (Tables.PAWN_ATT[us][from] & (1L << epSq)) != 0L && (allOcc & (1L << epSq)) == 0L) {
                buf[count++] = encode(from, epSq, 0, Tables.FLAG_EP);
            }
        }

        // Knights
        long knights = bb[base + 1];
        while (knights != 0L) {
            int from = Long.numberOfTrailingZeros(knights);
            knights &= knights - 1L;
            long targets = Tables.KNIGHT_ATT[from] & notFriendlyOrWall;
            while (targets != 0L) {
                int to = Long.numberOfTrailingZeros(targets);
                targets &= targets - 1L;
                buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
            }
        }

        // Sliders (Bishops, Rooks, Queens)
        if (useMaskForSliders) {
            long[] between = tables.betweenSquareMask;
            long bishops = bb[base + 2];
            while (bishops != 0L) {
                int from = Long.numberOfTrailingZeros(bishops);
                bishops &= bishops - 1L;
                int row = from << 6;
                long targets = Tables.BISHOP_RAYS[from] & notFriendlyOrWall;
                while (targets != 0L) {
                    int to = Long.numberOfTrailingZeros(targets);
                    targets &= targets - 1L;
                    if ((between[row | to] & allOcc) == 0L) {
                        buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                    }
                }
            }
            long rooks = bb[base + 3];
            while (rooks != 0L) {
                int from = Long.numberOfTrailingZeros(rooks);
                rooks &= rooks - 1L;
                int row = from << 6;
                long targets = Tables.ROOK_RAYS[from] & notFriendlyOrWall;
                while (targets != 0L) {
                    int to = Long.numberOfTrailingZeros(targets);
                    targets &= targets - 1L;
                    if ((between[row | to] & allOcc) == 0L) {
                        buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                    }
                }
            }
            long queens = bb[base + 4];
            while (queens != 0L) {
                int from = Long.numberOfTrailingZeros(queens);
                queens &= queens - 1L;
                int row = from << 6;
                long targets = Tables.QUEEN_RAYS[from] & notFriendlyOrWall;
                while (targets != 0L) {
                    int to = Long.numberOfTrailingZeros(targets);
                    targets &= targets - 1L;
                    if ((between[row | to] & allOcc) == 0L) {
                        buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                    }
                }
            }
        } else {
            // Engine B: Runtime DDA ray stepping with wall checks
            count = genSlidersRuntimeDDA(buf, count, bb[base + 2], false, true, friendly, enemy);
            count = genSlidersRuntimeDDA(buf, count, bb[base + 3], true, false, friendly, enemy);
            count = genSlidersRuntimeDDA(buf, count, bb[base + 4], true, true, friendly, enemy);
        }

        // King + Castling
        int k = kingSq[us];
        long kTargets = Tables.KING_ATT[k] & notFriendlyOrWall;
        while (kTargets != 0L) {
            int to = Long.numberOfTrailingZeros(kTargets);
            kTargets &= kTargets - 1L;
            buf[count++] = encode(k, to, 0, Tables.FLAG_NORMAL);
        }
        if (us == 0 && k == 4) {
            if ((castling & 1) != 0 && (allOcc & ((1L << 5) | (1L << 6))) == 0L && pieceAt[7] == 3) {
                boolean safe = useMaskForSliders
                        ? (!isAttackedByMask(4, 1, allOcc) && !isAttackedByMask(5, 1, allOcc) && !isAttackedByMask(6, 1, allOcc))
                        : (!isAttackedRuntimeDDA(4, 1) && !isAttackedRuntimeDDA(5, 1) && !isAttackedRuntimeDDA(6, 1));
                if (safe) buf[count++] = encode(4, 6, 0, Tables.FLAG_CASTLE);
            }
            if ((castling & 2) != 0 && (allOcc & ((1L << 1) | (1L << 2) | (1L << 3))) == 0L && pieceAt[0] == 3) {
                boolean safe = useMaskForSliders
                        ? (!isAttackedByMask(4, 1, allOcc) && !isAttackedByMask(3, 1, allOcc) && !isAttackedByMask(2, 1, allOcc))
                        : (!isAttackedRuntimeDDA(4, 1) && !isAttackedRuntimeDDA(3, 1) && !isAttackedRuntimeDDA(2, 1));
                if (safe) buf[count++] = encode(4, 2, 0, Tables.FLAG_CASTLE);
            }
        } else if (us == 1 && k == 60) {
            if ((castling & 4) != 0 && (allOcc & ((1L << 61) | (1L << 62))) == 0L && pieceAt[63] == 9) {
                boolean safe = useMaskForSliders
                        ? (!isAttackedByMask(60, 0, allOcc) && !isAttackedByMask(61, 0, allOcc) && !isAttackedByMask(62, 0, allOcc))
                        : (!isAttackedRuntimeDDA(60, 0) && !isAttackedRuntimeDDA(61, 0) && !isAttackedRuntimeDDA(62, 0));
                if (safe) buf[count++] = encode(60, 62, 0, Tables.FLAG_CASTLE);
            }
            if ((castling & 8) != 0 && (allOcc & ((1L << 57) | (1L << 58) | (1L << 59))) == 0L && pieceAt[56] == 9) {
                boolean safe = useMaskForSliders
                        ? (!isAttackedByMask(60, 0, allOcc) && !isAttackedByMask(59, 0, allOcc) && !isAttackedByMask(58, 0, allOcc))
                        : (!isAttackedRuntimeDDA(60, 0) && !isAttackedRuntimeDDA(59, 0) && !isAttackedRuntimeDDA(58, 0));
                if (safe) buf[count++] = encode(60, 58, 0, Tables.FLAG_CASTLE);
            }
        }
        return count;
    }

    private int genSlidersRuntimeDDA(int[] buf, int count, long pieces, boolean ortho, boolean diag, long friendly, long enemy) {
        while (pieces != 0L) {
            int from = Long.numberOfTrailingZeros(pieces);
            pieces &= pieces - 1L;
            int sx = from & 7, sy = from >>> 3;
            if (ortho) {
                for (int dir = 0; dir < 4; dir++) {
                    int dx = (dir == 0) ? 1 : (dir == 1 ? -1 : 0);
                    int dy = (dir == 2) ? 1 : (dir == 3 ? -1 : 0);
                    int x = sx + dx, y = sy + dy;
                    while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                        int cur = (y << 3) | x;
                        long bit = 1L << cur;
                        if ((wallMask & bit) != 0L) break;
                        if ((allOcc & bit) != 0L) {
                            if ((enemy & bit) != 0L) buf[count++] = encode(from, cur, 0, Tables.FLAG_NORMAL);
                            break;
                        }
                        buf[count++] = encode(from, cur, 0, Tables.FLAG_NORMAL);
                        x += dx;
                        y += dy;
                    }
                }
            }
            if (diag) {
                for (int dir = 0; dir < 4; dir++) {
                    int dx = ((dir & 1) == 0) ? 1 : -1;
                    int dy = ((dir & 2) == 0) ? 1 : -1;
                    int x = sx + dx, y = sy + dy;
                    while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                        int cur = (y << 3) | x;
                        long bit = 1L << cur;
                        if ((wallMask & bit) != 0L) break;
                        if ((allOcc & bit) != 0L) {
                            if ((enemy & bit) != 0L) buf[count++] = encode(from, cur, 0, Tables.FLAG_NORMAL);
                            break;
                        }
                        buf[count++] = encode(from, cur, 0, Tables.FLAG_NORMAL);
                        x += dx;
                        y += dy;
                    }
                }
            }
        }
        return count;
    }

    // -------------------------------------------------------------------------
    // Component B: Strictly Legal Move Generation (No make/unmake king check!)
    // -------------------------------------------------------------------------
    private int generateLegalMaskedMoves(int[] buf, boolean usePopcount) {
        int count = 0;
        int us = side;
        int them = us ^ 1;
        int ourBase = us * 6;
        int theirBase = them * 6;
        int k = kingSq[us];
        long friendly = occ[us];
        long enemy = occ[them];
        long notFriendlyOrWall = ~(friendly | wallMask);
        long[] between = tables.betweenSquareMask;

        // Stage 1-4: Checks and Absolute Pins via BetweenSquareMask + POPCNT / Kernighan
        int checkCount = 0;
        long evasionMask = -1L;
        long pinnedBB = 0L;

        long enemyRQ = bb[theirBase + 3] | bb[theirBase + 4];
        long enemyBQ = bb[theirBase + 2] | bb[theirBase + 4];
        long snipers = (Tables.ROOK_RAYS[k] & enemyRQ) | (Tables.BISHOP_RAYS[k] & enemyBQ);
        int kRow = k << 6;

        while (snipers != 0L) {
            int q = Long.numberOfTrailingZeros(snipers);
            snipers &= snipers - 1L;
            long bmask = between[kRow | q];
            if (bmask == -1L) continue; // Static wall shields King completely
            long blockers = bmask & allOcc;
            if (blockers == 0L) {
                checkCount++;
                evasionMask &= (bmask | (1L << q));
            } else {
                boolean isSingle = usePopcount
                        ? (Long.bitCount(blockers) == 1)
                        : ((blockers & (blockers - 1L)) == 0L); // blockers != 0 already
                if (isSingle && (blockers & friendly) != 0L) {
                    int p = Long.numberOfTrailingZeros(blockers);
                    pinnedBB |= blockers;
                    pinMask[p] = bmask | (1L << q);
                }
            }
        }

        // Non-slider checkers (Knights & Pawns)
        long knCheck = Tables.KNIGHT_ATT[k] & bb[theirBase + 1];
        if (knCheck != 0L) {
            checkCount += Long.bitCount(knCheck);
            evasionMask &= knCheck;
        }
        long pCheck = Tables.PAWN_ATT[us][k] & bb[theirBase];
        if (pCheck != 0L) {
            checkCount += Long.bitCount(pCheck);
            evasionMask &= pCheck;
        }

        // Always generate legal King escapes (removing King bit avoids X-ray slider misses)
        long occNoKing = allOcc ^ (1L << k);
        long kTargets = Tables.KING_ATT[k] & notFriendlyOrWall;
        while (kTargets != 0L) {
            int to = Long.numberOfTrailingZeros(kTargets);
            kTargets &= kTargets - 1L;
            if (!isAttackedByMask(to, them, occNoKing)) {
                buf[count++] = encode(k, to, 0, Tables.FLAG_NORMAL);
            }
        }

        // Double check: only King moves are legal
        if (checkCount >= 2) {
            return count;
        }

        // Castling (only when not in check)
        if (checkCount == 0) {
            if (us == 0 && k == 4) {
                if ((castling & 1) != 0 && (allOcc & ((1L << 5) | (1L << 6))) == 0L && pieceAt[7] == 3) {
                    if (!isAttackedByMask(5, 1, allOcc) && !isAttackedByMask(6, 1, allOcc)) {
                        buf[count++] = encode(4, 6, 0, Tables.FLAG_CASTLE);
                    }
                }
                if ((castling & 2) != 0 && (allOcc & ((1L << 1) | (1L << 2) | (1L << 3))) == 0L && pieceAt[0] == 3) {
                    if (!isAttackedByMask(3, 1, allOcc) && !isAttackedByMask(2, 1, allOcc)) {
                        buf[count++] = encode(4, 2, 0, Tables.FLAG_CASTLE);
                    }
                }
            } else if (us == 1 && k == 60) {
                if ((castling & 4) != 0 && (allOcc & ((1L << 61) | (1L << 62))) == 0L && pieceAt[63] == 9) {
                    if (!isAttackedByMask(61, 0, allOcc) && !isAttackedByMask(62, 0, allOcc)) {
                        buf[count++] = encode(60, 62, 0, Tables.FLAG_CASTLE);
                    }
                }
                if ((castling & 8) != 0 && (allOcc & ((1L << 57) | (1L << 58) | (1L << 59))) == 0L && pieceAt[56] == 9) {
                    if (!isAttackedByMask(59, 0, allOcc) && !isAttackedByMask(58, 0, allOcc)) {
                        buf[count++] = encode(60, 58, 0, Tables.FLAG_CASTLE);
                    }
                }
            }
        }

        // Pawns
        long pawns = bb[ourBase];
        int pushDir = (us == 0) ? 8 : -8;
        int startRank = (us == 0) ? 1 : 6;
        int promoRank = (us == 0) ? 7 : 0;
        while (pawns != 0L) {
            int from = Long.numberOfTrailingZeros(pawns);
            pawns &= pawns - 1L;
            long pm = ((pinnedBB & (1L << from)) != 0L) ? pinMask[from] : -1L;
            long allowed = evasionMask & pm;

            int one = from + pushDir;
            if ((allOcc & (1L << one)) == 0L) {
                if (((1L << one) & allowed) != 0L) {
                    if ((one >>> 3) == promoRank) {
                        count = pushPromo(buf, count, from, one);
                    } else {
                        buf[count++] = encode(from, one, 0, Tables.FLAG_NORMAL);
                    }
                }
                if ((from >>> 3) == startRank) {
                    int two = one + pushDir;
                    if ((allOcc & (1L << two)) == 0L && ((1L << two) & allowed) != 0L) {
                        buf[count++] = encode(from, two, 0, Tables.FLAG_DOUBLE_PUSH);
                    }
                }
            }
            long capTargets = Tables.PAWN_ATT[us][from] & enemy & allowed;
            while (capTargets != 0L) {
                int to = Long.numberOfTrailingZeros(capTargets);
                capTargets &= capTargets - 1L;
                if ((to >>> 3) == promoRank) {
                    count = pushPromo(buf, count, from, to);
                } else {
                    buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                }
            }
            // En passant + Stage 5 Horizontal Double-Pawn Removal Guard
            if (epSq != -1 && (Tables.PAWN_ATT[us][from] & (1L << epSq)) != 0L && (allOcc & (1L << epSq)) == 0L) {
                long epBit = 1L << epSq;
                int capSq = (us == 0) ? (epSq - 8) : (epSq + 8);
                long capBit = 1L << capSq;
                // Must obey pin mask on 'from' AND evade check (either blocks slider at epSq or captures checking pawn at capSq)
                boolean pinOk = (epBit & pm) != 0L;
                boolean evadeOk = (checkCount == 0) || (((epBit | capBit) & evasionMask) != 0L);
                if (pinOk && evadeOk && isHorizontalEpLegal(k, from, capSq, epSq, enemyRQ, between)) {
                    buf[count++] = encode(from, epSq, 0, Tables.FLAG_EP);
                }
            }
        }

        // Knights (Eq. 6 collapses pinned knights automatically to 0L without piece-type branch)
        long knights = bb[ourBase + 1];
        while (knights != 0L) {
            int from = Long.numberOfTrailingZeros(knights);
            knights &= knights - 1L;
            long pm = ((pinnedBB & (1L << from)) != 0L) ? pinMask[from] : -1L;
            long targets = Tables.KNIGHT_ATT[from] & notFriendlyOrWall & evasionMask & pm;
            while (targets != 0L) {
                int to = Long.numberOfTrailingZeros(targets);
                targets &= targets - 1L;
                buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
            }
        }

        // Bishops
        long bishops = bb[ourBase + 2];
        while (bishops != 0L) {
            int from = Long.numberOfTrailingZeros(bishops);
            bishops &= bishops - 1L;
            long pm = ((pinnedBB & (1L << from)) != 0L) ? pinMask[from] : -1L;
            long targets = Tables.BISHOP_RAYS[from] & notFriendlyOrWall & evasionMask & pm;
            int row = from << 6;
            while (targets != 0L) {
                int to = Long.numberOfTrailingZeros(targets);
                targets &= targets - 1L;
                if ((between[row | to] & allOcc) == 0L) {
                    buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                }
            }
        }

        // Rooks
        long rooks = bb[ourBase + 3];
        while (rooks != 0L) {
            int from = Long.numberOfTrailingZeros(rooks);
            rooks &= rooks - 1L;
            long pm = ((pinnedBB & (1L << from)) != 0L) ? pinMask[from] : -1L;
            long targets = Tables.ROOK_RAYS[from] & notFriendlyOrWall & evasionMask & pm;
            int row = from << 6;
            while (targets != 0L) {
                int to = Long.numberOfTrailingZeros(targets);
                targets &= targets - 1L;
                if ((between[row | to] & allOcc) == 0L) {
                    buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                }
            }
        }

        // Queens
        long queens = bb[ourBase + 4];
        while (queens != 0L) {
            int from = Long.numberOfTrailingZeros(queens);
            queens &= queens - 1L;
            long pm = ((pinnedBB & (1L << from)) != 0L) ? pinMask[from] : -1L;
            long targets = Tables.QUEEN_RAYS[from] & notFriendlyOrWall & evasionMask & pm;
            int row = from << 6;
            while (targets != 0L) {
                int to = Long.numberOfTrailingZeros(targets);
                targets &= targets - 1L;
                if ((between[row | to] & allOcc) == 0L) {
                    buf[count++] = encode(from, to, 0, Tables.FLAG_NORMAL);
                }
            }
        }

        return count;
    }

    /**
     * Stage 5: Horizontal En Passant Double-Pawn Removal Guard (Algorithm 2 Lines 15-21).
     */
    private boolean isHorizontalEpLegal(int k, int sPawn, int capSq, int dEp, long enemyOrthoSliders, long[] between) {
        int kRank = k >>> 3;
        if ((sPawn >>> 3) != kRank) return true;
        long modOcc = (allOcc ^ (1L << sPawn) ^ (1L << capSq)) | (1L << dEp);
        long rankSliders = enemyOrthoSliders & (0xFFL << (kRank << 3));
        int kRow = k << 6;
        while (rankSliders != 0L) {
            int q = Long.numberOfTrailingZeros(rankSliders);
            rankSliders &= rankSliders - 1L;
            long bmask = between[kRow | q];
            if (bmask != -1L && (bmask & modOcc) == 0L) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Public Perft Drivers (Non-Bulk Depth 0 + Optional Bulk Depth 1)
    // -------------------------------------------------------------------------
    public long perft(int depth, int mode) {
        return perftRec(depth, 0, mode, false);
    }

    public long perftBulk(int depth, int mode) {
        return perftRec(depth, 0, mode, true);
    }

    private long perftRec(int depth, int ply, int mode, boolean bulkCount) {
        if (depth == 0) return 1L;
        int[] buf = moveStack[ply];
        if (mode == MODE_C_POPCOUNT || mode == MODE_CK_KERNIGHAN) {
            boolean pop = (mode == MODE_C_POPCOUNT);
            int n = generateLegalMaskedMoves(buf, pop);
            if (bulkCount && depth == 1) return n;
            long nodes = 0L;
            for (int i = 0; i < n; i++) {
                makeMove(buf[i], ply);
                nodes += perftRec(depth - 1, ply + 1, mode, bulkCount);
                unmakeMove(buf[i], ply);
            }
            return nodes;
        } else {
            boolean useMask = (mode == MODE_C0_MASK_MAKEUNMAKE);
            int n = generatePseudoMoves(buf, useMask);
            long nodes = 0L;
            for (int i = 0; i < n; i++) {
                makeMove(buf[i], ply);
                int usBefore = side ^ 1;
                boolean illegal = useMask
                        ? isAttackedByMask(kingSq[usBefore], side, allOcc)
                        : isAttackedRuntimeDDA(kingSq[usBefore], side);
                if (!illegal) {
                    nodes += perftRec(depth - 1, ply + 1, mode, false);
                }
                unmakeMove(buf[i], ply);
            }
            return nodes;
        }
    }

    public List<String> sortedLegalUciMoves(int mode) {
        int[] buf = moveStack[0];
        List<String> out = new ArrayList<>();
        if (mode == MODE_C_POPCOUNT || mode == MODE_CK_KERNIGHAN) {
            int n = generateLegalMaskedMoves(buf, mode == MODE_C_POPCOUNT);
            for (int i = 0; i < n; i++) out.add(Tables.moveToUci(buf[i]));
        } else {
            boolean useMask = (mode == MODE_C0_MASK_MAKEUNMAKE);
            int n = generatePseudoMoves(buf, useMask);
            for (int i = 0; i < n; i++) {
                makeMove(buf[i], 0);
                int usBefore = side ^ 1;
                boolean illegal = useMask
                        ? isAttackedByMask(kingSq[usBefore], side, allOcc)
                        : isAttackedRuntimeDDA(kingSq[usBefore], side);
                if (!illegal) out.add(Tables.moveToUci(buf[i]));
                unmakeMove(buf[i], 0);
            }
        }
        Collections.sort(out);
        return out;
    }
}
