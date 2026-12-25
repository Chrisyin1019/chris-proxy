package hk.chris.proxy;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ModeStoreDeviceTest {
    // Namespace every preference file. Never read, modify or delete the user's configuration.
    private final Context real = ApplicationProvider.getApplicationContext();
    private final String prefix = "test_" + UUID.randomUUID() + "_";
    private final Set<String> files = new HashSet<>();
    private final Context isolated = new ContextWrapper(real) {
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            files.add(name);
            return real.getSharedPreferences(prefix + name, mode);
        }
        @Override public boolean deleteSharedPreferences(String name) {
            return real.deleteSharedPreferences(prefix + name);
        }
    };

    @After public void cleanup() {
        for (String name : files) isolated.deleteSharedPreferences(name);
    }

    @Test public void duplicateSwitchRenameAndDeletePreserveBaseline() {
        Routing original = Routing.defaults().withRules(Collections.singletonList(
                new RouteRule(RouteRule.Match.DOMAIN, "example.test", RouteRule.TARGET_PROXY)));
        RoutingStore.save(isolated, original);
        long version = RoutingStore.currentVersion(isolated);
        String encoded = new AppRoute(AppRoute.Path.PROXY, AppRoute.Family.V4).encode("test");
        AppRouteStore.prefs(isolated, "").edit().putString("app.one", encoded).apply();
        Routing copy = ModeStore.create(isolated, "日常模式", null);
        String id = ModeStore.selected(isolated);
        assertEquals(RoutingCodec.encode(original), RoutingCodec.encode(copy));
        assertEquals(encoded, AppRouteStore.snapshot(isolated).get("app.one"));
        assertTrue(RoutingStore.history(isolated).isEmpty());
        AppRouteStore.reset(isolated, "app.one");
        assertTrue(AppRouteStore.inAnyMode(isolated, "app.one"));
        RoutingStore.save(isolated, copy.withFinal(RouteRule.TARGET_BLOCK));
        ModeStore.rename(isolated, id, "工作");
        ModeStore.select(isolated, "", Routing.Mode.GLOBAL);
        assertEquals(version + 1, RoutingStore.currentVersion(isolated));
        assertEquals(encoded, AppRouteStore.snapshot(isolated).get("app.one"));
        assertEquals(Routing.Mode.GLOBAL, RoutingStore.load(isolated).mode);
        ModeStore.select(isolated, id, null);
        assertEquals("工作", ModeStore.label(isolated, RoutingStore.load(isolated)));
        assertEquals(RouteRule.TARGET_BLOCK, RoutingStore.load(isolated).finalTarget);
        assertEquals(1, RoutingStore.history(isolated).size());
        assertFalse(AppRouteStore.contains(isolated, "app.one"));
        assertEquals(RoutingCodec.encode(original), RoutingCodec.encode(ModeStore.delete(isolated, id)));
        assertTrue(ModeStore.selected(isolated).isEmpty());
        assertTrue(ModeStore.list(isolated).isEmpty());
        assertTrue(AppRouteStore.contains(isolated, "app.one"));
    }

    @Test public void configuredWifiDoesNotOverwriteTheSavedSelection() {
        Policy p = new Policy(Policy.Mode.CUSTOM, Collections.singleton("demo"), null, null, null);
        PolicyStore.save(isolated, p);
        ModeStore.create(isolated, "日常模式", null);
        String first = ModeStore.selected(isolated);
        ModeStore.create(isolated, "出差", null);
        String second = ModeStore.selected(isolated);
        for (WifiPriority priority : WifiPriority.values()) {
            PolicyStore.save(isolated, p.withWifiPriority(priority));
            assertEquals(priority, PolicyStore.load(isolated).wifiPriority);
            assertTrue(PolicyStore.load(isolated).matchesWifi("demo"));
            assertEquals(second, ModeStore.selected(isolated));
        }
        ModeStore.delete(isolated, first);
        assertEquals(second, ModeStore.selected(isolated));
        assertEquals("出差", ModeStore.label(isolated, RoutingStore.load(isolated)));
    }
}
