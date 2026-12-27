package ir.chesselo;

public final class EloMath {
    private static final double K = 32;

    /** Rating change for white. score: 1 = white wins, 0 = black wins, 0.5 = draw. Black gets the negative. */
    public static int change(int white, int black, double score) {
        double expected = 1.0 / (1.0 + Math.pow(10, (black - white) / 400.0));
        return (int) Math.round(K * (score - expected));
    }
}
