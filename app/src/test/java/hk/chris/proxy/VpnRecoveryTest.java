package hk.chris.proxy;

import org.junit.Test;
import static org.junit.Assert.*;
import static hk.chris.proxy.LinkHealth.Action.*;
import static hk.chris.proxy.LinkHealth.Result.*;

public class VpnRecoveryTest {
    @Test public void extendedOutageCapsDelayRatherThanStoppingVpn() {
        int attempt = 0;
        for (int i = 0; i < 80; i++) {
            attempt = VpnRecovery.nextAttempt(5000, 1000, attempt);
            assertEquals(i < 5 ? 2000L << i : 60000L, VpnRecovery.delayMillis(attempt));
        }
        assertEquals(60_000, VpnRecovery.delayMillis(Integer.MAX_VALUE));
    }

    @Test public void aStablePeriodOrARebootRestoresTheBudget() {
        assertEquals(1, VpnRecovery.nextAttempt(10 + VpnRecovery.STABLE_MS, 10, 3));
        assertEquals(1, VpnRecovery.nextAttempt(5, 10, 3));
    }

    @Test public void localCoreFailuresNeedThreeConsecutiveMisses() {
        LinkHealth health = new LinkHealth();
        assertEquals(CONFIRM, health.accept(health.ticket(), LOCAL_FAILURE));
        assertEquals(RESET_NETWORK, health.accept(health.ticket(), LOCAL_FAILURE));
        assertEquals(REBUILD, health.accept(health.ticket(), LOCAL_FAILURE));
    }

    @Test public void remoteFailureNeverDropsTunnelAndSuccessRestoresNormalChecks() {
        LinkHealth h = new LinkHealth();
        assertEquals(CONFIRM, h.accept(h.ticket(), UNREACHABLE));
        assertEquals(3000, h.delay());
        assertEquals(RESET_NETWORK, h.accept(h.ticket(), UNREACHABLE));
        for (int i = 0; i < 90; i++) {
            assertNotEquals(REBUILD, h.accept(h.ticket(), UNREACHABLE));
            assertTrue(h.delay() <= 60000);
        }
        assertEquals(HEALTHY, h.accept(h.ticket(), ONLINE));
        assertEquals(CONFIRM, h.accept(h.ticket(), UNREACHABLE));
    }

    @Test public void longOutageDoesNotResetAllConnectionsEveryMinute() {
        LinkHealth h = new LinkHealth();
        for (int i = 0; i < 30; ++i) h.accept(h.ticket(), UNREACHABLE);
        for (int i = 1; i <= 24; ++i) {
            assertEquals(i % 6 == 0 ? RESET_NETWORK : BACK_OFF, h.accept(h.ticket(), UNREACHABLE));
            assertEquals(60_000, h.delay());
        }
    }

    @Test public void lostNetworkOrReloadInvalidatesOldCallbacksAndTimeouts() {
        LinkHealth h = new LinkHealth();
        long first = h.ticket();
        h.invalidate();
        assertEquals(STALE, h.accept(first, ONLINE));
        long next = h.ticket();
        assertEquals(CONFIRM, h.accept(next, LOCAL_FAILURE));
        assertEquals(STALE, h.accept(next, ONLINE));
        assertEquals(HEALTHY, h.accept(h.ticket(), ONLINE));
    }

    @Test public void tunnelOwnershipChangesOnlyAfterNewDescriptorIsReady() {
        TunLease<java.io.Closeable> lease = new TunLease<>();
        java.util.List<Integer> closed = new java.util.ArrayList<>();
        lease.replace(() -> closed.add(1));
        assertThrows(IllegalArgumentException.class, () -> lease.replace(null));
        assertTrue(lease.active());
        assertTrue(closed.isEmpty());
        lease.replace(() -> closed.add(2));
        assertEquals(java.util.Arrays.asList(1), closed);
        lease.close();
        lease.close();
        assertFalse(lease.active());
        assertEquals(java.util.Arrays.asList(1, 2), closed);
    }
}
