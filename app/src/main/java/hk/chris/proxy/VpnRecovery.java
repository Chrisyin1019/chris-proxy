package hk.chris.proxy;

/** Bound the retry frequency, never the lifetime of VPN protection. */
final class VpnRecovery {
    private static final int MAX_STEP = 6;
    static final long STABLE_MS = 5 * 60_000L;

    private VpnRecovery() {}

    static int nextAttempt(long now, long lastAttempt, int previousAttempts) {
        if (now < lastAttempt || now - lastAttempt >= STABLE_MS || previousAttempts < 1) return 1;
        return previousAttempts >= MAX_STEP ? MAX_STEP : previousAttempts + 1;
    }

    static long delayMillis(int attempt) {
        return Math.min(60_000L, 2_000L << (Math.max(1, Math.min(MAX_STEP, attempt)) - 1));
    }
}
