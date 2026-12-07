import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Engine A: Independent Naive 2D Array Traversal Oracle.
 * Zero shared bitboard state; validates moves via 8x8 int[][] loops and full make/unmake king checks.
 */
public final class ArrayEngineA {
    public static final int WALL = -1;
    public static final int EMPTY = 0;
    // White: 1..6 (P,N,B,R,Q,K), Black: 7..12 (p,n,b,r,q,k)
    public static final int WP = 1, WN = 2, WB = 3, WR = 4, WQ = 5, WK = 6;
    public static final int BP = 7, BN = 8, BB = 9, BR = 10, BQ = 11, BK = 12;

    private final int[][] board = new int[8][8]; // [rank][file]
    private int side; // 0 = White, 1 = Black
    private int castling; // bit0=WK, bit1=WQ, bit2=BK, bit3=BQ
    private int epX = -1, epY = -1;
    private int wkx, wky, bkx, bky;

    private final int[][] moveStack = new int[32][256];
    private final int[] undoCap = new int[32];
    private final int[] undoCastle = new int[32];
    private final int[] undoEpX = new int[32];
    private final int[] undoEpY = new int[32];
    private final int[] undoWkx = new int[32];
    private final int[] undoWky = new int[32];
    private final int[] undoBkx = new int[32];
    private final int[] undoBky = new int[32];

    public void loadFen(String fen, long wallMask) {
        for (int r = 0; r < 8; r++) {
            for (int f = 0; f < 8; f++) {
                int idx = (r << 3) | f;
                board[r][f] = (((wallMask >>> idx) & 1L) != 0L) ? WALL : EMPTY;
            }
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
                        case 'P' -> WP;
                        case 'N' -> WN;
                        case 'B' -> WB;
                        case 'R' -> WR;
                        case 'Q' -> WQ;
                        case 'K' -> WK;
                        case 'p' -> BP;
                        case 'n' -> BN;
                        case 'b' -> BB;
                        case 'r' -> BR;
                        case 'q' -> BQ;
                        case 'k' -> BK;
                        default -> throw new IllegalArgumentException("Bad FEN piece: " + c);
                    };
                    board[y][x] = p;
                    if (p == WK) { wkx = x; wky = y; }
                    if (p == BK) { bkx = x; bky = y; }
                    x++;
                }
            }
        }
        side = parts[1].equals("w") ? 0 : 1;
        castling = 0;
        if (parts.length > 2 && !parts[2].equals("-")) {
            String cs = parts[2];
            if (cs.contains("K")) castling |= 1;
            if (cs.contains("Q")) castling |= 2;
            if (cs.contains("k")) castling |= 4;
            if (cs.contains("q")) castling |= 8;
        }
        epX = -1;
        epY = -1;
        if (parts.length > 3 && !parts[3].equals("-")) {
            epX = parts[3].charAt(0) - 'a';
            epY = parts[3].charAt(1) - '1';
        }
    }

    /**
     * Isolated point-to-point path validation over the 2D array for Benchmark 2 (RQ1 & RQ3).
     */
    public boolean checkPointToPointPath(int s, int d) {
        int xs = s & 7, ys = s >>> 3;
        int xd = d & 7, yd = d >>> 3;
        if (board[ys][xs] == WALL || board[yd][xd] == WALL) return false;
        int dx = xd - xs, dy = yd - ys;
        if (s == d || !(dx == 0 || dy == 0 || Math.abs(dx) == Math.abs(dy))) return false;
        int sx = Integer.compare(dx, 0);
        int sy = Integer.compare(dy, 0);
        int x = xs + sx, y = ys + sy;
        while (x != xd || y != yd) {
            if (board[y][x] != EMPTY) return false; // handles both pieces (>0) and WALL (-1)
            x += sx;
            y += sy;
        }
        return true;
    }

    private boolean isFriendly(int p, int s) {
        return s == 0 ? (p >= WP && p <= WK) : (p >= BP && p <= BK);
    }

    private boolean isEnemy(int p, int s) {
        return s == 0 ? (p >= BP && p <= BK) : (p >= WP && p <= WK);
    }

    private static final int[][] ROOK_DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] BISHOP_DIRS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    private static final int[][] KNIGHT_D = {{-2, -1}, {-2, 1}, {-1, -2}, {-1, 2}, {1, -2}, {1, 2}, {2, -1}, {2, 1}};
    private static final int[][] KING_D = {{-1, -1}, {0, -1}, {1, -1}, {-1, 0}, {1, 0}, {-1, 1}, {0, 1}, {1, 1}};

    public boolean isSquareAttacked(int tx, int ty, int bySide) {
        // Enemy pawns
        int pawn = (bySide == 0) ? WP : BP;
        int py = (bySide == 0) ? ty - 1 : ty + 1;
        if (py >= 0 && py < 8) {
            if (tx - 1 >= 0 && board[py][tx - 1] == pawn) return true;
            if (tx + 1 < 8 && board[py][tx + 1] == pawn) return true;
        }
        // Enemy knights
        int knight = (bySide == 0) ? WN : BN;
        for (int[] d : KNIGHT_D) {
            int nx = tx + d[0], ny = ty + d[1];
            if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8 && board[ny][nx] == knight) return true;
        }
        // Enemy king
        int king = (bySide == 0) ? WK : BK;
        for (int[] d : KING_D) {
            int nx = tx + d[0], ny = ty + d[1];
            if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8 && board[ny][nx] == king) return true;
        }
        // Enemy rooks/queens
        int rook = (bySide == 0) ? WR : BR;
        int queen = (bySide == 0) ? WQ : BQ;
        for (int[] d : ROOK_DIRS) {
            int x = tx + d[0], y = ty + d[1];
            while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                int p = board[y][x];
                if (p == WALL) break;
                if (p != EMPTY) {
                    if (p == rook || p == queen) return true;
                    break;
                }
                x += d[0];
                y += d[1];
            }
        }
        // Enemy bishops/queens
        int bishop = (bySide == 0) ? WB : BB;
        for (int[] d : BISHOP_DIRS) {
            int x = tx + d[0], y = ty + d[1];
            while (x >= 0 && x < 8 && y >= 0 && y < 8) {
                int p = board[y][x];
                if (p == WALL) break;
                if (p != EMPTY) {
                    if (p == bishop || p == queen) return true;
                    break;
                }
                x += d[0];
                y += d[1];
            }
        }
        return false;
    }

    private int encode(int fx, int fy, int tx, int ty, int promo, int flag) {
        int from = (fy << 3) | fx;
        int to = (ty << 3) | tx;
        return from | (to << 6) | (promo << 12) | (flag << 15);
    }

    private int generatePseudoMoves(int[] buf) {
        int count = 0;
        int s = side;
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int p = board[y][x];
                if (!isFriendly(p, s)) continue;
                int pt = (s == 0) ? p : (p - 6);
                switch (pt) {
                    case WP -> {
                        int dir = (s == 0) ? 1 : -1;
                        int startRank = (s == 0) ? 1 : 6;
                        int promoRank = (s == 0) ? 7 : 0;
                        int ny = y + dir;
                        if (ny >= 0 && ny < 8) {
                            if (board[ny][x] == EMPTY) {
                                if (ny == promoRank) {
                                    for (int pr = 1; pr <= 4; pr++) buf[count++] = encode(x, y, x, ny, pr, Tables.FLAG_NORMAL);
                                } else {
                                    buf[count++] = encode(x, y, x, ny, 0, Tables.FLAG_NORMAL);
                                    if (y == startRank && board[y + 2 * dir][x] == EMPTY) {
                                        buf[count++] = encode(x, y, x, y + 2 * dir, 0, Tables.FLAG_DOUBLE_PUSH);
                                    }
                                }
                            }
                            for (int dx : new int[]{-1, 1}) {
                                int nx = x + dx;
                                if (nx >= 0 && nx < 8) {
                                    int target = board[ny][nx];
                                    if (isEnemy(target, s)) {
                                        if (ny == promoRank) {
                                            for (int pr = 1; pr <= 4; pr++) buf[count++] = encode(x, y, nx, ny, pr, Tables.FLAG_NORMAL);
                                        } else {
                                            buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                        }
                                    } else if (nx == epX && ny == epY && board[ny][nx] == EMPTY) {
                                        buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_EP);
                                    }
                                }
                            }
                        }
                    }
                    case WN -> {
                        for (int[] d : KNIGHT_D) {
                            int nx = x + d[0], ny = y + d[1];
                            if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) {
                                int t = board[ny][nx];
                                if (t != WALL && !isFriendly(t, s)) {
                                    buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                }
                            }
                        }
                    }
                    case WB, WR, WQ -> {
                        if (pt == WB || pt == WQ) {
                            for (int[] d : BISHOP_DIRS) {
                                int nx = x + d[0], ny = y + d[1];
                                while (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) {
                                    int t = board[ny][nx];
                                    if (t == WALL) break;
                                    if (t == EMPTY) {
                                        buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                    } else {
                                        if (isEnemy(t, s)) buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                        break;
                                    }
                                    nx += d[0];
                                    ny += d[1];
                                }
                            }
                        }
                        if (pt == WR || pt == WQ) {
                            for (int[] d : ROOK_DIRS) {
                                int nx = x + d[0], ny = y + d[1];
                                while (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) {
                                    int t = board[ny][nx];
                                    if (t == WALL) break;
                                    if (t == EMPTY) {
                                        buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                    } else {
                                        if (isEnemy(t, s)) buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                        break;
                                    }
                                    nx += d[0];
                                    ny += d[1];
                                }
                            }
                        }
                    }
                    case WK -> {
                        for (int[] d : KING_D) {
                            int nx = x + d[0], ny = y + d[1];
                            if (nx >= 0 && nx < 8 && ny >= 0 && ny < 8) {
                                int t = board[ny][nx];
                                if (t != WALL && !isFriendly(t, s)) {
                                    buf[count++] = encode(x, y, nx, ny, 0, Tables.FLAG_NORMAL);
                                }
                            }
                        }
                        // Castling
                        if (s == 0 && x == 4 && y == 0) {
                            if ((castling & 1) != 0 && board[0][5] == EMPTY && board[0][6] == EMPTY && board[0][7] == WR) {
                                if (!isSquareAttacked(4, 0, 1) && !isSquareAttacked(5, 0, 1) && !isSquareAttacked(6, 0, 1)) {
                                    buf[count++] = encode(4, 0, 6, 0, 0, Tables.FLAG_CASTLE);
                                }
                            }
                            if ((castling & 2) != 0 && board[0][3] == EMPTY && board[0][2] == EMPTY && board[0][1] == EMPTY && board[0][0] == WR) {
                                if (!isSquareAttacked(4, 0, 1) && !isSquareAttacked(3, 0, 1) && !isSquareAttacked(2, 0, 1)) {
                                    buf[count++] = encode(4, 0, 2, 0, 0, Tables.FLAG_CASTLE);
                                }
                            }
                        } else if (s == 1 && x == 4 && y == 7) {
                            if ((castling & 4) != 0 && board[7][5] == EMPTY && board[7][6] == EMPTY && board[7][7] == BR) {
                                if (!isSquareAttacked(4, 7, 0) && !isSquareAttacked(5, 7, 0) && !isSquareAttacked(6, 7, 0)) {
                                    buf[count++] = encode(4, 7, 6, 7, 0, Tables.FLAG_CASTLE);
                                }
                            }
                            if ((castling & 8) != 0 && board[7][3] == EMPTY && board[7][2] == EMPTY && board[7][1] == EMPTY && board[7][0] == BR) {
                                if (!isSquareAttacked(4, 7, 0) && !isSquareAttacked(3, 7, 0) && !isSquareAttacked(2, 7, 0)) {
                                    buf[count++] = encode(4, 7, 2, 7, 0, Tables.FLAG_CASTLE);
                                }
                            }
                        }
                    }
                }
            }
        }
        return count;
    }

    private boolean makeMove(int move, int ply) {
        int from = move & 63;
        int to = (move >>> 6) & 63;
        int promo = (move >>> 12) & 7;
        int flag = (move >>> 15) & 3;

        int fx = from & 7, fy = from >>> 3;
        int tx = to & 7, ty = to >>> 3;

        undoCastle[ply] = castling;
        undoEpX[ply] = epX;
        undoEpY[ply] = epY;
        undoWkx[ply] = wkx;
        undoWky[ply] = wky;
        undoBkx[ply] = bkx;
        undoBky[ply] = bky;

        int mover = board[fy][fx];
        int cap = board[ty][tx];
        undoCap[ply] = cap;

        board[fy][fx] = EMPTY;
        if (flag == Tables.FLAG_EP) {
            int capY = (side == 0) ? ty - 1 : ty + 1;
            undoCap[ply] = board[capY][tx];
            board[capY][tx] = EMPTY;
        } else if (flag == Tables.FLAG_CASTLE) {
            if (tx == 6) {
                board[ty][5] = board[ty][7];
                board[ty][7] = EMPTY;
            } else {
                board[ty][3] = board[ty][0];
                board[ty][0] = EMPTY;
            }
        }

        if (promo != 0) {
            int base = (side == 0) ? 1 : 7;
            board[ty][tx] = base + promo;
        } else {
            board[ty][tx] = mover;
        }

        if (mover == WK) { wkx = tx; wky = ty; }
        else if (mover == BK) { bkx = tx; bky = ty; }

        castling &= Tables.CASTLE_MASK[from] & Tables.CASTLE_MASK[to];
        if (flag == Tables.FLAG_DOUBLE_PUSH) {
            epX = fx;
            epY = (fy + ty) >>> 1;
        } else {
            epX = -1;
            epY = -1;
        }

        int us = side;
        side ^= 1;
        int kx = (us == 0) ? wkx : bkx;
        int ky = (us == 0) ? wky : bky;
        return !isSquareAttacked(kx, ky, side);
    }

    private void unmakeMove(int move, int ply) {
        side ^= 1;
        int from = move & 63;
        int to = (move >>> 6) & 63;
        int promo = (move >>> 12) & 7;
        int flag = (move >>> 15) & 3;
        int fx = from & 7, fy = from >>> 3;
        int tx = to & 7, ty = to >>> 3;

        int mover = (promo != 0) ? ((side == 0) ? WP : BP) : board[ty][tx];
        board[fy][fx] = mover;

        if (flag == Tables.FLAG_EP) {
            board[ty][tx] = EMPTY;
            int capY = (side == 0) ? ty - 1 : ty + 1;
            board[capY][tx] = undoCap[ply];
        } else {
            board[ty][tx] = undoCap[ply];
            if (flag == Tables.FLAG_CASTLE) {
                if (tx == 6) {
                    board[ty][7] = board[ty][5];
                    board[ty][5] = EMPTY;
                } else {
                    board[ty][0] = board[ty][3];
                    board[ty][3] = EMPTY;
                }
            }
        }

        castling = undoCastle[ply];
        epX = undoEpX[ply];
        epY = undoEpY[ply];
        wkx = undoWkx[ply];
        wky = undoWky[ply];
        bkx = undoBkx[ply];
        bky = undoBky[ply];
    }

    public long perft(int depth) {
        return perftRec(depth, 0);
    }

    private long perftRec(int depth, int ply) {
        if (depth == 0) return 1L;
        int[] buf = moveStack[ply];
        int n = generatePseudoMoves(buf);
        long nodes = 0L;
        for (int i = 0; i < n; i++) {
            int mv = buf[i];
            if (makeMove(mv, ply)) {
                nodes += perftRec(depth - 1, ply + 1);
            }
            unmakeMove(mv, ply);
        }
        return nodes;
    }

    public List<String> sortedLegalUciMoves() {
        int[] buf = moveStack[0];
        int n = generatePseudoMoves(buf);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int mv = buf[i];
            if (makeMove(mv, 0)) {
                out.add(Tables.moveToUci(mv));
            }
            unmakeMove(mv, 0);
        }
        Collections.sort(out);
        return out;
    }
}
