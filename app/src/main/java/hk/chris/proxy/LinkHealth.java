package hk.chris.proxy;

/** All decisions are serialized on the service main thread. */
final class LinkHealth {
    enum Result { ONLINE, UNREACHABLE, LOCAL_FAILURE }
    enum Action { HEALTHY, CONFIRM, RESET_NETWORK, REBUILD, BACK_OFF, STALE }
    private long epoch;
    private int failures;
    private int localFailures;

    long invalidate() {
        failures = localFailures = 0;
        return ++epoch;
    }

    long ticket() { return epoch; }

    Action accept(long ticket, Result result) {
        if (ticket != epoch) return Action.STALE;
        ++epoch; // a timeout and a late completion must never both count
        if (result == Result.ONLINE) {
            failures = localFailures = 0;
            return Action.HEALTHY;
        }
        failures = failures == 30 ? 25 : failures + 1; // keep the six-check cadence during long outages
        localFailures = result == Result.LOCAL_FAILURE ? localFailures + 1 : 0;
        if (localFailures >= 3) return Action.REBUILD;
        if (failures == 1) return Action.CONFIRM;
        // An outage at the node or a test provider cannot justify dropping the VPN.
        if (failures == 2 || failures == 4 || failures % 6 == 0) return Action.RESET_NETWORK;
        return Action.BACK_OFF;
    }

    long delay() {
        if (failures == 0) return 60_000;
        return Math.min(60_000L, 3_000L << Math.min(5, failures - 1));
    }
}
