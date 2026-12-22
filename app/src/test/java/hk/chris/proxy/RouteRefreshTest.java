package hk.chris.proxy;

import org.junit.Test;
import static hk.chris.proxy.ProxyVpnService.State.*;
import static org.junit.Assert.*;

public class RouteRefreshTest {
    @Test public void rapidChangesScheduleOnePassWithLatestSettings() {
        RouteRefresh r = new RouteRefresh();
        String original = r.key(RUNNING, "wifi");
        assertTrue(r.request(true));
        assertTrue(r.busy());
        assertNotEquals(original, r.key(RUNNING, "wifi"));
        assertFalse(r.request(true));
        assertFalse(r.request(true));
        assertTrue(r.finish());
        assertTrue(r.request(true));
        assertFalse(r.finish());
        assertFalse(r.busy());
        assertNotEquals(original, r.key(RUNNING, "wifi"));
    }

    @Test public void changesDuringStartupAreReplayedButCancelledOnStop() {
        RouteRefresh r = new RouteRefresh();
        assertFalse(r.request(false));
        assertTrue(r.finish());
        assertTrue(r.request(true));
        assertFalse(r.request(true));
        r.reset();
        assertFalse(r.busy());
        assertFalse(r.finish());
    }

    @Test public void staleResultsExpireEvenOnSameWifiAndSameServiceState() {
        RouteRefresh r = new RouteRefresh();
        String initial = r.key(RUNNING, "wifi");
        assertNotEquals(initial, r.key(STOPPED, "wifi"));
        assertNotEquals(initial, r.key(RUNNING, "other"));
        r.networkChanged();
        assertNotEquals(initial, r.key(RUNNING, "wifi"));
        String old = r.key(RUNNING, "wifi");
        assertFalse(r.finish());
        assertNotEquals(old, r.key(RUNNING, "wifi"));
    }

    @Test public void missingProbePortNeverFallsBackToDirectWhileConnected() {
        assertTrue(EgressProbe.canProbe(RUNNING, 54321));
        assertTrue(EgressProbe.canProbe(STOPPED, 0));
        assertFalse(EgressProbe.canProbe(FAILED, 0));
        assertFalse(EgressProbe.canProbe(RUNNING, 0));
        assertFalse(EgressProbe.canProbe(STARTING, 0));
        assertFalse(EgressProbe.canProbe(RECONNECTING, 0));
        assertFalse(EgressProbe.canProbe(STOPPING, 0));
        assertFalse(EgressProbe.canProbe(STOPPED, 54321));
    }
}
