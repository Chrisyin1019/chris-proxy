package hk.chris.proxy;

/** Main-thread state shared by the service and dashboard for this process. */
final class RouteRefresh {
    private boolean applying;
    private boolean queued;
    private long revision;

    // The engine reads the latest saved configuration on each pass.
    boolean request(boolean ready) {
        if (applying || !ready) {
            queued = true;
            return false;
        }
        applying = true;
        revision++;
        return true;
    }

    /** Called after initial startup or a reload, including validation failure. */
    boolean finish() {
        boolean again = queued;
        reset();
        return again;
    }

    void reset() {
        applying = queued = false;
        revision++;
    }

    void networkChanged() {
        revision++;
    }

    boolean busy() {
        return applying || queued;
    }

    String key(ProxyVpnService.State state, String ssid) {
        return revision + "|" + state + "|" + ssid;
    }
}
