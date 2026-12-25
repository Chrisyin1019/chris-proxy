package hk.chris.proxy;

import org.junit.Test;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import static hk.chris.proxy.AppRoute.Family.*;
import static hk.chris.proxy.AppRoute.Path.*;
import static org.junit.Assert.*;

public class ModeStoreTest {
    @Test public void namesAreUniqueExceptDuringRename() {
        Map<String, String> names = Collections.singletonMap("id", "僅代理 Claude");
        assertEquals("日常模式", ModeStore.checkedName(" 日常模式 ", names, null));
        assertEquals("僅代理 Claude", ModeStore.checkedName("僅代理 Claude", names, "id"));
        for (String invalid : new String[]{"  ", "有\n換行", "規則模式", "全部直連", "全局代理", "Wi-Fi 直連",
                "  僅代理 claude ", "A\u202eB", "012345678901234567890123456789012"}) {
            assertThrows(IllegalArgumentException.class, () -> ModeStore.checkedName(invalid, names, null));
        }
    }

    @Test public void onlySelectedAppsProxyWithoutMutatingOriginal() {
        Map<String, String> original = new HashMap<>(), selected = new HashMap<>();
        original.put("chat", new AppRoute(DIRECT, V4).encode("a"));
        original.put("music", new AppRoute(PROXY, BOTH).encode("b"));
        original.put("game", new AppRoute(PROXY, V6).encode("c"));
        original.put("blocked", new AppRoute(BLOCK, BOTH).encode("d"));
        selected.put("chat", "a");
        selected.put("browser", "e");
        Map<String, String> result = ModeStore.onlyApps(original, selected);
        assertEquals(new AppRoute(PROXY, V4).encode("a"), result.get("chat"));
        assertEquals(new AppRoute(PROXY, BOTH).encode("e"), result.get("browser"));
        assertEquals(new AppRoute(FOLLOW, V6).encode("c"), result.get("game"));
        assertEquals(original.get("blocked"), result.get("blocked"));
        assertFalse(result.containsKey("music"));
        assertEquals(DIRECT, AppRoute.decode(original.get("chat"), "a").path);
        assertFalse(original.containsKey("browser"));
        assertEquals(RouteRule.TARGET_DIRECT, Routing.defaults().finalTarget);
        assertTrue(Routing.defaults().rules.isEmpty());
    }

    @Test public void cannotReenableBlockedAppOrAcceptChangedIdentity() {
        Map<String, String> original = Collections.singletonMap("pkg", new AppRoute(BLOCK, BOTH).encode("sig"));
        assertThrows(IllegalArgumentException.class, () -> ModeStore.onlyApps(original, Collections.emptyMap()));
        for (String signer : new String[]{"sig", "other", ""}) {
            assertThrows(IllegalArgumentException.class,
                    () -> ModeStore.onlyApps(original, Collections.singletonMap("pkg", signer)));
        }
    }

    @Test public void builtinsKeepOriginalFilesAndCustomModesHaveSeparateFiles() {
        assertEquals("app_routes_v1", AppRouteStore.file(""));
        assertEquals("routing", RoutingStore.file(""));
        assertNotEquals(AppRouteStore.file("one"), AppRouteStore.file("two"));
        assertNotEquals(RoutingStore.file("one"), RoutingStore.file("two"));
    }
}
