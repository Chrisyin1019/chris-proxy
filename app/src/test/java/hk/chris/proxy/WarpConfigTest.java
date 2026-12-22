package hk.chris.proxy;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;

public class WarpConfigTest {
    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String CONFIG = "[Interface]\r\nPrivateKey = " + KEY
            + "\r\nAddress = 172.16.0.2/32\r\nAddress = fd00::1/128\r\n\r\n[Peer]\r\n"
            + "PublicKey = " + KEY + "\r\nEndpoint = [2001:db8::1]:2408\r\nReserved = AQID # client id";
    private final ProxyProfile relay = ProxyProfileParser.parse("hy2://demo@relay.example:443/#Relay");

    private ProxyProfile warp(String via) {
        Map<String, String> fields = WarpConfig.fields(CONFIG);
        fields.put("name", "WARP + HK");
        fields.put("via", via);
        return ProxyProfileParser.parseMany(ManualNodeConfig.build(ProxyProfile.Type.WIREGUARD, fields)).get(0);
    }

    @Test public void standalonePreservesDualStackAndReservedBytes() throws Exception {
        ProxyProfile p = warp(WarpConfig.DIRECT);
        assertEquals("WARP + HK", p.label);
        JSONObject config = new JSONObject(SingBoxConfig.buildTestConfig(Collections.singletonList(p)));
        JSONObject ep = config.getJSONArray("endpoints").getJSONObject(0);
        assertFalse(ep.has("detour"));
        assertEquals(1280, ep.getInt("mtu"));
        assertEquals("fd00::1/128", ep.getJSONArray("address").getString(1));
        JSONObject peer = ep.getJSONArray("peers").getJSONObject(0);
        assertEquals("2001:db8::1", peer.getString("address"));
        assertEquals(2408, peer.getInt("port"));
        assertEquals("[1,2,3]", peer.getJSONArray("reserved").toString());
    }

    @Test public void upstreamChangePreservesRoutingAndMatchesLatencyPath() throws Exception {
        ProxyProfile p = warp(relay.id());
        ProxyProfile standalone = ProxyProfileParser.parse(WarpConfig.withVia(p.rawConfig, WarpConfig.DIRECT));
        assertEquals(standalone.id(), p.id());
        RouteRule rule = new RouteRule(RouteRule.Match.DOMAIN, "example.org", RouteRule.nodeTarget(p.id()));
        Routing routing = Routing.defaults().withRules(Collections.singletonList(rule));
        JSONObject vpn = new JSONObject(SingBoxConfig.build(Arrays.asList(relay, p), relay, Policy.defaults(), routing));
        JSONObject test = new JSONObject(SingBoxConfig.buildTestConfig(Arrays.asList(p, relay)));
        for (JSONObject config : Arrays.asList(vpn, test)) {
            JSONObject ep = config.getJSONArray("endpoints").getJSONObject(0);
            assertEquals(SingBoxConfig.nodeTag(relay.id()), ep.getString("detour"));
            assertEquals(SingBoxConfig.nodeTag(p.id()), ep.getString("tag"));
        }
        assertEquals(SingBoxConfig.DIRECT, vpn.getJSONObject("route").getString("final"));
        assertTrue(vpn.getJSONObject("route").getJSONArray("rules").toString().contains(SingBoxConfig.nodeTag(p.id())));
        assertEquals(WarpConfig.DIRECT, WarpConfig.via(standalone.rawConfig));
        assertEquals(relay.id(), WarpConfig.via(ProxyProfileParser.parseMany(
                p.rawConfig.replace("\n", "\r\n") + "\r\n" + relay.rawConfig).get(0).rawConfig));
    }

    @Test public void missingOrCircularUpstreamFailsClosed() {
        ProxyProfile p = warp(relay.id());
        assertThrows(IllegalStateException.class, () -> SingBoxConfig.buildTestConfig(Collections.singletonList(p)));
        ProxyProfile self = warp(p.id());
        assertThrows(IllegalStateException.class, () -> WarpConfig.validateLinks(Arrays.asList(relay, self)));
    }

    @Test public void invalidProfilesAreRejectedBeforeSaving() {
        assertEquals("[0,128,255]", WarpConfig.reserved("[0, 128, 255]").toString());
        for (String value : new String[]{"0,256,1", "1,2", "-1,2,3", "1,2,3,4", "AA=="}) {
            assertThrows(IllegalArgumentException.class, () -> WarpConfig.reserved(value));
        }
        assertThrows(IllegalArgumentException.class, () -> WarpConfig.fields(CONFIG + "\n[Peer]\n"));
        assertThrows(IllegalArgumentException.class, () -> WarpConfig.fields("license only"));
    }
}
