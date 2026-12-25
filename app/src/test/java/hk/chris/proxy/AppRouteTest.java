package hk.chris.proxy;

import static hk.chris.proxy.AppRoute.Family.*;
import static hk.chris.proxy.AppRoute.Path.*;
import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public class AppRouteTest {
    private static final String PKG = "com.example.reader";
    private static final ProxyProfile NODE = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
    private static final Map<String, RuleListParser.Parsed> EMPTY = Collections.emptyMap();

    private Routing routing(Routing.Mode mode) {
        return new Routing(mode, Collections.singletonList(
                new RouteRule(RouteRule.Match.PACKAGE, PKG, RouteRule.TARGET_PROXY)), RouteRule.TARGET_DIRECT);
    }

    private JSONObject config(Routing.Mode mode, Map<String, AppRoute> apps) throws Exception {
        Policy policy = new Policy(Policy.Mode.PROXY_BLACKLIST, Collections.singleton("home"), null, null,
                Collections.singleton("ads.example"), "", Policy.AdScope.PROXY_ONLY);
        return new JSONObject(SingBoxConfig.build(Collections.singletonList(NODE), NODE, policy, routing(mode), EMPTY, apps));
    }

    private String preview(Routing.Mode mode, AppRoute app, String ip, boolean wifi) {
        return ProxyRuleAdapter.dryRun(routing(mode), new ProxyRuleAdapter.Sample("", ip, PKG, 443),
                EMPTY, app, wifi).target;
    }

    @Test public void previewOnlyAcceptsNumericAddresses() {
        assertNull(ProxyRuleAdapter.literal("a.de"));
        assertNull(ProxyRuleAdapter.literal("10.0.0.256"));
        assertNull(ProxyRuleAdapter.literal("fe80:::1"));
        assertEquals(4, ProxyRuleAdapter.literal("192.0.2.1").getAddress().length);
        assertEquals(16, ProxyRuleAdapter.literal("2001:db8::1").getAddress().length);
    }

    @Test public void settingsRequireSameIdentityAndBlockIgnoresFamily() {
        AppRoute app = new AppRoute(DIRECT, V6);
        String stored = app.encode("signer");
        assertEquals(DIRECT, AppRoute.decode(stored, "signer").path);
        assertEquals(V6, AppRoute.decode(stored, "signer").family);
        assertNull(AppRoute.decode(stored, "new"));
        assertNull(AppRoute.decode(stored, ""));
        assertNull(AppRoute.decode("signer|BOGUS|V4", "signer"));
        assertTrue(AppRoute.DEFAULT.isDefault());
        assertFalse(new AppRoute(FOLLOW, V4).isDefault());
        assertEquals(BOTH, new AppRoute(BLOCK, V4).family);
    }

    @Test public void defaultHasNoSideEffectsOnExistingConfiguration() throws Exception {
        for (Routing.Mode mode : Routing.Mode.values()) {
            assertEquals(config(mode, Collections.emptyMap()).toString(),
                    config(mode, Collections.singletonMap(PKG, AppRoute.DEFAULT)).toString());
        }
    }

    @Test public void denyPrecedesDnsLanAndWifiInAllModes() throws Exception {
        for (Routing.Mode mode : Routing.Mode.values()) {
            JSONObject root = config(mode, Collections.singletonMap(PKG, new AppRoute(BLOCK, BOTH)));
            for (String section : new String[]{"route", "dns"}) {
                JSONObject first = root.getJSONObject(section).getJSONArray("rules").getJSONObject(0);
                assertEquals("reject", first.getString("action"));
                assertEquals(PKG, first.getJSONArray("package_name").getString(0));
                assertFalse(first.has("outbound"));
            }
            assertEquals(RouteRule.TARGET_BLOCK, preview(mode, new AppRoute(BLOCK, BOTH), "192.168.0.1", true));
        }
    }

    @Test public void addressFamilyFiltersBothPacketsAndDnsQuestions() throws Exception {
        for (Routing.Mode mode : Routing.Mode.values()) {
            for (AppRoute.Family family : new AppRoute.Family[]{V4, V6}) {
                AppRoute app = new AppRoute(FOLLOW, family);
                JSONObject root = config(mode, Collections.singletonMap(PKG, app));
                JSONArray rules = root.getJSONObject("route").getJSONArray("rules");
                assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"));
                JSONObject guard = rules.getJSONObject(2);
                assertEquals("reject", guard.getString("action"));
                assertEquals(PKG, guard.getJSONArray("package_name").getString(0));
                assertEquals(family == V4 ? 6 : 4, guard.getInt("ip_version"));
                assertTrue(rules.getJSONObject(3).getBoolean("ip_is_private"));
                JSONObject dns = root.getJSONObject("dns").getJSONArray("rules").getJSONObject(0);
                assertEquals(PKG, dns.getJSONArray("package_name").getString(0));
                assertEquals(family == V4 ? "AAAA" : "A", dns.getString("query_type"));
                assertEquals("reject", dns.getString("action"));
                assertEquals(RouteRule.TARGET_BLOCK, preview(mode, app, family == V4 ? "fd00::1" : "192.168.1.1", true));
                assertEquals(RouteRule.TARGET_DIRECT, preview(mode, app, family == V4 ? "192.168.1.1" : "fd00::1", true));
            }
        }
    }

    @Test public void overridesAreScopedOrderedAndRespectProxyOnlyAdFiltering() throws Exception {
        Map<String, AppRoute> apps = new LinkedHashMap<>();
        apps.put(PKG, new AppRoute(DIRECT, BOTH));
        apps.put("com.example.video", new AppRoute(PROXY, BOTH));
        apps.put("com.example.notes", new AppRoute(DIRECT, BOTH));
        JSONObject root = config(Routing.Mode.RULE, apps);
        JSONArray rules = root.getJSONObject("route").getJSONArray("rules");
        assertTrue(rules.getJSONObject(3).has("wifi_ssid"));
        assertEquals("direct", rules.getJSONObject(4).getString("outbound"));
        assertEquals(2, rules.getJSONObject(4).getJSONArray("package_name").length());
        JSONObject guard = rules.getJSONObject(5);
        assertEquals("reject", guard.getString("action"));
        assertEquals("and", guard.getString("mode"));
        JSONArray conditions = guard.getJSONArray("rules");
        assertEquals("com.example.video", conditions.getJSONObject(0).getJSONArray("package_name").getString(0));
        assertEquals("ad-domains", conditions.getJSONObject(1).getString("rule_set"));
        assertEquals("proxy", rules.getJSONObject(6).getString("outbound"));
        JSONArray dns = root.getJSONObject("dns").getJSONArray("rules");
        assertTrue(dns.getJSONObject(0).has("wifi_ssid"));
        assertEquals("local", dns.getJSONObject(1).getString("server"));
        assertEquals("remote-proxy", dns.getJSONObject(2).getString("server"));
        assertEquals("com.example.video", dns.getJSONObject(2).getJSONArray("package_name").getString(0));
    }

    @Test public void dryRunPreservesGlobalSafetyAndAllowsFollowingRules() {
        assertEquals(RouteRule.TARGET_PROXY, preview(Routing.Mode.RULE, new AppRoute(FOLLOW, V4), "8.8.8.8", false));
        assertEquals(RouteRule.TARGET_DIRECT, preview(Routing.Mode.GLOBAL, new AppRoute(DIRECT, BOTH), "8.8.8.8", false));
        assertEquals(RouteRule.TARGET_DIRECT, preview(Routing.Mode.DIRECT, new AppRoute(PROXY, BOTH), "8.8.8.8", false));
        assertEquals(RouteRule.TARGET_DIRECT, preview(Routing.Mode.RULE, new AppRoute(PROXY, BOTH), "8.8.8.8", true));
        assertEquals(RouteRule.TARGET_DIRECT, preview(Routing.Mode.RULE, new AppRoute(PROXY, BOTH), "10.0.0.1", false));
        assertEquals(RouteRule.TARGET_BLOCK, preview(Routing.Mode.GLOBAL, new AppRoute(PROXY, V4), "2001:db8::123", false));
    }
}
