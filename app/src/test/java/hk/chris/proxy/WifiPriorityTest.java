package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.Collections;
import java.util.Map;
import static hk.chris.proxy.AppRoute.Path.*;
import static hk.chris.proxy.AppRoute.Family.*;
import static hk.chris.proxy.RouteRule.*;
import static org.junit.Assert.*;

public class WifiPriorityTest {
    private final ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
    private final Policy base = new Policy(Policy.Mode.CUSTOM, Collections.singleton("Office"), null, null, null);
    private final AppRoute proxy = new AppRoute(PROXY, BOTH);
    private final Routing routing = Routing.defaults().withRules(Collections.singletonList(
            new RouteRule(Match.DOMAIN, "test.example", TARGET_PROXY))).withFinal(TARGET_BLOCK);

    private JSONObject config(Policy policy, Routing r, AppRoute app) throws Exception {
        Map<String, AppRoute> apps = app == null ? Collections.emptyMap() : Collections.singletonMap("a.b", app);
        return new JSONObject(SingBoxConfig.build(Collections.singletonList(node), node, policy,
                r, Collections.emptyMap(), apps));
    }

    private String trial(WifiPriority priority, AppRoute app, boolean wifi, String domain) {
        return ProxyRuleAdapter.dryRun(routing, new ProxyRuleAdapter.Sample(domain, "8.8.8.8", "a.b", 443),
                Collections.emptyMap(), app, wifi, priority).target;
    }

    private int find(JSONArray rules, String key) throws Exception {
        for (int i = 0; i < rules.length(); i++) if (rules.getJSONObject(i).has(key)) return i;
        throw new AssertionError("No " + key + " in " + rules);
    }

    @Test public void oldAndUnknownPreferencesUseWifiFirstAndRequireExactSsid() {
        assertEquals(WifiPriority.WIFI, base.wifiPriority);
        assertEquals(WifiPriority.WIFI, WifiPriority.parse(null));
        assertEquals(WifiPriority.WIFI, WifiPriority.parse("future"));
        assertTrue(base.matchesWifi("Office"));
        assertFalse(base.matchesWifi("office"));
        assertFalse(base.matchesWifi("<未知 SSID>"));
        assertFalse(base.matchesWifi(null));
    }

    @Test public void compiledTrafficAndDnsAgreeWithPreviewAndTestInlet() throws Exception {
        for (WifiPriority priority : WifiPriority.values()) {
            Policy policy = base.withWifiPriority(priority);
            JSONObject box = config(policy, routing, proxy);
            boolean appFirst = priority != WifiPriority.WIFI;
            boolean rulesFirst = priority == WifiPriority.RULES;
            for (String part : new String[]{"route", "dns"}) {
                JSONArray rules = box.getJSONObject(part).getJSONArray("rules");
                int wifi = find(rules, "wifi_ssid"), app = find(rules, "package_name"), domain = find(rules, "domain");
                assertTrue(app < domain);
                assertEquals(appFirst, app < wifi);
                assertEquals(rulesFirst, domain < wifi);
                assertEquals("Office", rules.getJSONObject(wifi).getJSONArray("wifi_ssid").getString(0));
            }
            assertEquals(appFirst ? TARGET_PROXY : TARGET_DIRECT, trial(priority, proxy, true, "other.example"));
            assertEquals(rulesFirst ? TARGET_PROXY : TARGET_DIRECT, trial(priority, null, true, "test.example"));
            assertEquals(TARGET_DIRECT, trial(priority, null, true, "other.example"));
            assertEquals(TARGET_BLOCK, trial(priority, null, false, "other.example"));
            assertEquals(TARGET_PROXY, trial(priority, null, false, "test.example"));
            JSONObject route = box.getJSONObject("route");
            ProbePlan plan = ProbePlan.fromRoute(43100, "test", "pass", route, routing, policy);
            assertEquals("proxy", plan.outbound(false));
            assertEquals(appFirst ? "proxy" : "direct", plan.outbound(true));
            plan.install(box);
            assertEquals(plan.outbound(true), route.getJSONArray("rules").getJSONObject(0).getString("outbound"));
        }
    }

    @Test public void probeOnlyUsesExplicitRulesBeforeWifiNotFinal() throws Exception {
        Routing byNode = routing.withRules(Collections.singletonList(
                new RouteRule(Match.DOMAIN, "test.example", nodeTarget(node.id())))).withFinal(TARGET_PROXY);
        for (WifiPriority priority : WifiPriority.values()) {
            Policy p = base.withWifiPriority(priority);
            JSONObject route = config(p, byNode, null).getJSONObject("route");
            ProbePlan plan = ProbePlan.fromRoute(43100, "test", "pass", route, byNode, p);
            assertEquals("proxy", plan.outbound(false));
            assertEquals(priority == WifiPriority.RULES ? "node-" + node.id() : "direct", plan.outbound(true));
        }
    }

    @Test public void addressAndAppRestrictionsCannotBeOverridden() throws Exception {
        for (WifiPriority priority : WifiPriority.values()) {
            for (AppRoute app : new AppRoute[]{new AppRoute(BLOCK, BOTH), new AppRoute(PROXY, V6)}) {
                assertEquals(TARGET_BLOCK, trial(priority, app, true, "test.example"));
                JSONObject box = config(base.withWifiPriority(priority), routing, app);
                for (String part : new String[]{"route", "dns"}) {
                    JSONArray rules = box.getJSONObject(part).getJSONArray("rules");
                    assertTrue(find(rules, "package_name") < find(rules, "wifi_ssid"));
                    assertEquals("reject", rules.getJSONObject(find(rules, "package_name")).getString("action"));
                }
            }
        }
    }

    @Test public void globalAndDirectRemainConsistentWithRulesPriority() throws Exception {
        for (Routing.Mode mode : new Routing.Mode[]{Routing.Mode.GLOBAL, Routing.Mode.DIRECT}) {
            Routing r = routing.withMode(mode);
            for (WifiPriority priority : WifiPriority.values()) {
                Policy p = base.withWifiPriority(priority);
                JSONObject box = config(p, r, proxy);
                JSONObject route = box.getJSONObject("route");
                ProbePlan plan = ProbePlan.fromRoute(43100, "test", "pass", route, r, p);
                assertEquals(priority.applies(mode), plan.matchesWifi("Office"));
                String actual = plan.outbound(plan.matchesWifi("Office"));
                boolean direct = mode == Routing.Mode.DIRECT || priority == WifiPriority.WIFI;
                assertEquals(direct ? "direct" : "proxy", actual);
                assertEquals(direct ? TARGET_DIRECT : TARGET_PROXY, ProxyRuleAdapter.dryRun(r,
                        new ProxyRuleAdapter.Sample("", "8.8.8.8", "a.b", 443),
                        Collections.emptyMap(), proxy, true, priority).target);
            }
        }
    }
}
