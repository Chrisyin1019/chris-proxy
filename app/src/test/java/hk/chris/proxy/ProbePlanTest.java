package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class ProbePlanTest {
    private final ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
    private JSONObject config(Routing routing, Map<String, AppRoute> apps) throws Exception {
        return new JSONObject(SingBoxConfig.build(Collections.singletonList(node), node, Policy.defaults(),
                routing, Collections.emptyMap(), apps));
    }

    @Test public void applicationProxyNeverTestsDirectFinal() throws Exception {
        Routing routing = Routing.defaults();
        JSONObject box = config(routing, Collections.singletonMap("example.app",
                new AppRoute(AppRoute.Path.PROXY, AppRoute.Family.BOTH)));
        JSONObject route = box.getJSONObject("route");
        String[] regular = new String[route.getJSONArray("rules").length()];
        for (int i = 0; i < regular.length; i++) regular[i] = route.getJSONArray("rules").get(i).toString();
        String dns = box.getJSONObject("dns").toString();
        ProbePlan plan = new ProbePlan(43210, "u", "p", ProbePlan.target(route, routing), Collections.emptySet());
        assertEquals("proxy", plan.target);
        plan.install(box);
        JSONArray rules = route.getJSONArray("rules");
        assertEquals("proxy", rules.getJSONObject(0).getString("outbound"));
        assertEquals("u", rules.getJSONObject(0).getString("auth_user"));
        assertEquals("reject", rules.getJSONObject(1).getString("action"));
        for (int i = 0; i < 2; i++) assertEquals(ProbePlan.TAG, rules.getJSONObject(i).getString("inbound"));
        for (int i = 0; i < regular.length; i++) assertEquals(regular[i], rules.get(i + 2).toString());
        assertEquals("direct", route.getString("final"));
        assertEquals(dns, box.getJSONObject("dns").toString());
        assertEquals("127.0.0.1", box.getJSONArray("inbounds").getJSONObject(1).getString("listen"));
    }

    @Test public void neverTreatBlockAsDirectAndUseExplicitNode() throws Exception {
        Routing block = Routing.defaults().withFinal(RouteRule.TARGET_BLOCK);
        assertNull(ProbePlan.target(config(block, Collections.emptyMap()).getJSONObject("route"), block));
        Routing named = block.withFinal(RouteRule.nodeTarget(node.id()));
        assertEquals("node-" + node.id(), ProbePlan.target(config(named, Collections.emptyMap()).getJSONObject("route"), named));
        Routing direct = named.withMode(Routing.Mode.DIRECT);
        assertEquals("direct", ProbePlan.target(config(direct, Collections.emptyMap()).getJSONObject("route"), direct));
    }

    @Test public void staleWifiCredentialsCannotMatchProxyOrGeneralRules() throws Exception {
        JSONObject box = config(Routing.defaults().withMode(Routing.Mode.GLOBAL), Collections.emptyMap());
        ProbePlan plan = new ProbePlan(45000, "one", "test", "proxy", Collections.singleton("office"));
        assertTrue(plan.matchesWifi("office"));
        assertFalse(plan.matchesWifi("<未知 SSID>"));
        assertFalse(plan.matchesWifi("other"));
        plan.install(box);
        JSONArray rules = box.getJSONObject("route").getJSONArray("rules");
        assertEquals("office", rules.getJSONObject(0).getJSONArray("wifi_ssid").getString(0));
        assertEquals("direct", rules.getJSONObject(0).getString("outbound"));
        assertNotEquals(rules.getJSONObject(0).getString("auth_user"), rules.getJSONObject(1).getString("auth_user"));
        assertEquals("proxy", rules.getJSONObject(1).getString("outbound"));
        assertEquals("reject", rules.getJSONObject(2).getString("action"));
    }

    @Test public void transitionalStatesCannotProbeDirectlyAndCanBeStopped() {
        for (ProxyVpnService.State s : ProxyVpnService.State.values()) {
            if (!s.live()) continue;
            assertFalse(EgressProbe.canProbe(s, 0));
            if (s != ProxyVpnService.State.RUNNING) assertFalse(EgressProbe.canProbe(s, 1234));
        }
    }
}
