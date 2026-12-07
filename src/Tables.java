public final class Tables {
    public static final int PROMO_NONE = 0;
    public static final int PROMO_N = 1;
    public static final int PROMO_B = 2;
    public static final int PROMO_R = 3;
    public static final int PROMO_Q = 4;

    public static final int FLAG_NORMAL = 0;
    public static final int FLAG_DOUBLE_PUSH = 1;
    public static final int FLAG_EP = 2;
    public static final int FLAG_CASTLE = 3;

    public static final long[] KNIGHT_ATT = new long[64];
    public static final long[] KING_ATT = new long[64];
    public static final long[][] PAWN_ATT = new long[2][64];
    public static final long[] ROOK_RAYS = new long[64];
    public static final long[] BISHOP_RAYS = new long[64];
    public static final long[] QUEEN_RAYS = new long[64];
    public static final int[] CASTLE_MASK = new int[64];

    static {
        for (int i = 0; i < 64; i++) {
            CASTLE_MASK[i] = 15;
        }
        CASTLE_MASK[0] = 15 & ~2;   // a1 WQ
        CASTLE_MASK[4] = 15 & ~3;   // e1 WK+WQ
        CASTLE_MASK[7] = 15 & ~1;   // h1 WK
        CASTLE_MASK[56] = 15 & ~8;  // a8 BQ
        CASTLE_MASK[60] = 15 & ~12; // e8 BK+BQ
        CASTLE_MASK[63] = 15 & ~4;  // h8 BK

        int[] knDx = {-2, -2, -1, -1, 1, 1, 2, 2};
        int[] knDy = {-1, 1, -2, 2, -2, 2, -1, 1};
        int[] kgDx = {-1, 0, 1, -1, 1, -1, 0, 1};
        int[] kgDy = {-1, -1, -1, 0, 0, 1, 1, 1};

        for (int sq = 0; sq < 64; sq++) {
            int x = sq & 7;
            int y = sq >>> 3;

            long kn = 0L;
            for (int i = 0; i < 8; i++) {
                int nx = x + knDx[i], ny = y + knDy[i];
                if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) kn |= 1L << ((ny << 3) | nx);
            }
            KNIGHT_ATT[sq] = kn;

            long kg = 0L;
            for (int i = 0; i < 8; i++) {
                int nx = x + kgDx[i], ny = y + kgDy[i];
                if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) kg |= 1L << ((ny << 3) | nx);
            }
            KING_ATT[sq] = kg;

            long wp = 0L;
            if (y + 1 < 8) {
                if (x - 1 >= 0) wp |= 1L << (((y + 1) << 3) | (x - 1));
                if (x + 1 < 8) wp |= 1L << (((y + 1) << 3) | (x + 1));
            }
            PAWN_ATT[0][sq] = wp;

            long bp = 0L;
            if (y - 1 >= 0) {
                if (x - 1 >= 0) bp |= 1L << (((y - 1) << 3) | (x - 1));
                if (x + 1 < 8) bp |= 1L << (((y - 1) << 3) | (x + 1));
            }
            PAWN_ATT[1][sq] = bp;

            long rr = 0L, br = 0L;
            for (int t = 0; t < 64; t++) {
                if (t == sq) continue;
                int tx = t & 7, ty = t >>> 3;
                if (tx == x || ty == y) rr |= 1L << t;
                if (Math.abs(tx - x) == Math.abs(ty - y)) br |= 1L << t;
            }
            ROOK_RAYS[sq] = rr;
            BISHOP_RAYS[sq] = br;
            QUEEN_RAYS[sq] = rr | br;
        }
    }

    public final long[] betweenSquareMask = new long[4096]; // 32 KB (64 * 64 * 8 B)
    public final byte[] axisType = new byte[4096];          // 4 KB (0=none, 1=ortho, 2=diag)
    public long lastCompileTimeNs;

    public Tables(long wallMask) {
        buildMasks(wallMask);
    }

    /**
     * Algorithm 1: Pre-Game Integer DDA Compilation of BetweenSquareMask, AxisType, and Static WallMask.
     */
    public void buildMasks(long wallMask) {
        long t0 = System.nanoTime();
        for (int s = 0; s < 64; s++) {
            int xs = s & 7;
            int ys = s >>> 3;
            int rowBase = s << 6;
            for (int d = 0; d < 64; d++) {
                int xd = d & 7;
                int yd = d >>> 3;
                int dx = xd - xs;
                int dy = yd - ys;
                boolean ortho = (s != d) && (dx == 0 || dy == 0);
                boolean diag = (s != d) && (Math.abs(dx) == Math.abs(dy));
                int idx = rowBase | d;
                if (!(ortho || diag)) {
                    axisType[idx] = 0;
                    betweenSquareMask[idx] = 0L;
                    continue;
                }
                axisType[idx] = (byte) (ortho ? 1 : 2);
                int stepX = Integer.compare(dx, 0);
                int stepY = Integer.compare(dy, 0);
                int k = Math.max(Math.abs(dx), Math.abs(dy)) - 1;
                boolean wallHit = (((wallMask >>> s) & 1L) != 0L) || (((wallMask >>> d) & 1L) != 0L);
                long mask = 0L;
                for (int m = 1; m <= k; m++) {
                    int inter = ((ys + m * stepY) << 3) | (xs + m * stepX);
                    mask |= (1L << inter);
                    if (((wallMask >>> inter) & 1L) != 0L) {
                        wallHit = true;
                    }
                }
                betweenSquareMask[idx] = wallHit ? -1L : mask; // -1L == ~0ULL
            }
        }
        lastCompileTimeNs = System.nanoTime() - t0;
    }

    public static String moveToUci(int move) {
        int from = move & 63;
        int to = (move >>> 6) & 63;
        int promo = (move >>> 12) & 7;
        char f1 = (char) ('a' + (from & 7));
        char r1 = (char) ('1' + (from >>> 3));
        char f2 = (char) ('a' + (to & 7));
        char r2 = (char) ('1' + (to >>> 3));
        if (promo == 0) {
            return "" + f1 + r1 + f2 + r2;
        }
        char pc = switch (promo) {
            case PROMO_N -> 'n';
            case PROMO_B -> 'b';
            case PROMO_R -> 'r';
            case PROMO_Q -> 'q';
            default -> '?';
        };
        return "" + f1 + r1 + f2 + r2 + pc;
    }
}
