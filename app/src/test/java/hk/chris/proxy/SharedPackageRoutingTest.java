package hk.chris.proxy;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import static hk.chris.proxy.RouteRule.*;
import static hk.chris.proxy.LinkHealth.Action.*;
import static hk.chris.proxy.LinkHealth.Result.*;

public final class SharedPackageRoutingTest {
    private static final String SELECTED = "example.selected";
    private static final String BROWSER = "example.browser";
    private static final ProxyProfile NODE = ProxyProfileParser.parse("hy2://dummy@node.example:443#Test");
    private static final AppRoute PROXIED = new AppRoute(AppRoute.Path.PROXY, AppRoute.Family.BOTH);
    private static final RouteRule PACKAGE = new RouteRule(Match.PACKAGE, SELECTED, TARGET_PROXY);

    private JSONObject config(Policy policy, Routing routing, Map<String, AppRoute> apps) throws Exception {
        return new JSONObject(SingBoxConfig.build(Collections.singletonList(NODE), NODE, policy, routing,
                Collections.emptyMap(), apps));
    }

    private JSONObject selected(Policy policy) throws Exception {
        return config(policy, Routing.defaults(), Collections.singletonMap(SELECTED, PROXIED));
    }

    @Test public void selectedAppUsesTheSamePacketAndDnsRulesAsManualPackage() throws Exception {
        for (Policy policy : new Policy[]{Policy.defaults(),
                new Policy(null, null, null, null, Collections.singleton("ads.example"), "", Policy.AdScope.STANDARD),
                new Policy(null, null, null, null, Collections.singleton("ads.example"), "", Policy.AdScope.PROXY_ONLY),
                new Policy(null, null, null, null, null, "tls://dns.example")}) {
            JSONObject manual = config(policy, Routing.defaults().withRules(Collections.singletonList(PACKAGE)),
                    Collections.emptyMap());
            JSONObject shortcut = selected(policy);
            for (String section : Arrays.asList("route", "dns")) {
                assertEquals(manual.getJSONObject(section).toString(), shortcut.getJSONObject(section).toString());
            }
            assertEquals("direct", shortcut.getJSONObject("route").getString("final"));
            assertEquals(policy.privateDns.isEmpty() ? "local" : "private", shortcut.getJSONObject("dns").getString("final"));
        }
    }

    @Test public void unselectedBrowserHasNoProxyMatchOrPayloadInspection() throws Exception {
        JSONObject config = selected(Policy.defaults());
        JSONArray route = config.getJSONObject("route").getJSONArray("rules");
        assertEquals(3, route.length());
        assertEquals("hijack-dns", route.getJSONObject(0).getString("action"));
        assertEquals(53, route.getJSONObject(0).getInt("port"));
        assertTrue(route.getJSONObject(1).getBoolean("ip_is_private"));
        assertEquals("direct", route.getJSONObject(1).getString("outbound"));
        assertEquals("proxy", route.getJSONObject(2).getString("outbound"));
        JSONArray dns = config.getJSONObject("dns").getJSONArray("rules");
        assertEquals(2, dns.length());
        assertEquals("local", dns.getJSONObject(1).getString("server"));
        assertEquals("remote-proxy", dns.getJSONObject(0).getString("server"));
        for (JSONObject match : Arrays.asList(route.getJSONObject(2), dns.getJSONObject(0))) {
            JSONArray packages = match.getJSONArray("package_name");
            assertEquals(1, packages.length());
            assertEquals(SELECTED, packages.getString(0));
        }
        for (String ip : Arrays.asList("192.0.2.10", "2001:db8::1")) {
            assertEquals(TARGET_DIRECT, ProxyRuleAdapter.dryRun(Routing.defaults(),
                    new ProxyRuleAdapter.Sample("example.org", ip, BROWSER, 443),
                    Collections.emptyMap(), AppRoute.DEFAULT, false).target);
        }
    }

    @Test public void applicationRestrictionsAndDomainFiltersAreStillEnforced() throws Exception {
        Map<String, AppRoute> apps = new LinkedHashMap<>();
        apps.put(SELECTED, PROXIED);
        apps.put("example.deny", new AppRoute(AppRoute.Path.BLOCK, AppRoute.Family.BOTH));
        apps.put(BROWSER, new AppRoute(AppRoute.Path.FOLLOW, AppRoute.Family.V4));
        JSONObject config = config(Policy.defaults(), Routing.defaults(), apps);
        JSONArray packets = config.getJSONObject("route").getJSONArray("rules");
        assertEquals("reject", packets.getJSONObject(0).getString("action"));
        assertEquals("hijack-dns", packets.getJSONObject(1).getString("action"));
        assertEquals(6, packets.getJSONObject(2).getInt("ip_version"));
        JSONArray dns = config.getJSONObject("dns").getJSONArray("rules");
        assertEquals("reject", dns.getJSONObject(0).getString("action"));
        assertEquals("AAAA", dns.getJSONObject(1).getString("query_type"));
        RouteRule domain = new RouteRule(Match.DOMAIN, "test.example", TARGET_BLOCK);
        JSONObject mixed = config(Policy.defaults(), Routing.defaults().withRules(Collections.singletonList(domain)), apps);
        assertEquals("sniff", mixed.getJSONObject("route").getJSONArray("rules").getJSONObject(1).getString("action"));
        assertTrue(mixed.getJSONObject("route").toString().contains("test.example"));
    }

    @Test public void proxyOutageDoesNotResetUnrelatedDirectBrowserConnections() throws Exception {
        JSONObject box = selected(Policy.defaults());
        ProbePlan plan = ProbePlan.fromRoute(12345, "u", "p", box.getJSONObject("route"), Routing.defaults(), Policy.defaults());
        assertTrue(plan.directFallback);
        assertFalse(plan.isDirect(false));
        LinkHealth health = new LinkHealth();
        for (int i = 0; i < 100; i++) {
            assertEquals(i == 0 ? CONFIRM : BACK_OFF, health.accept(health.ticket(), UNREACHABLE,
                    plan.isDirect(false), i % 2 == 0, plan.directFallback));
        }
        assertEquals(HEALTHY, health.accept(health.ticket(), ONLINE, false, true, true));
        assertEquals(CONFIRM, health.accept(health.ticket(), LOCAL_FAILURE, false, true, true));
        assertEquals(RESET_NETWORK, health.accept(health.ticket(), LOCAL_FAILURE, false, true, true));
        assertEquals(REBUILD, health.accept(health.ticket(), LOCAL_FAILURE, false, true, true));
        Routing deny = Routing.defaults().withFinal(TARGET_BLOCK);
        JSONObject denied = config(Policy.defaults(), deny, Collections.singletonMap(SELECTED, PROXIED));
        assertFalse(ProbePlan.fromRoute(12345, "u", "p", denied.getJSONObject("route"), deny,
                Policy.defaults()).directFallback);
    }
}
