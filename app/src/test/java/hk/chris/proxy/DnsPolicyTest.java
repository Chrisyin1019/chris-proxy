package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class DnsPolicyTest {
    private static final String HOST = "www.example.org";
    private static final byte[] Q = DnsPacket.query(HOST, 1, 345);

    private static byte[] wire(byte[] request, int ttl, String... ips) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.write(request, 0, 2);
        out.writeShort(0x8180);
        out.writeShort(1);
        out.writeShort(ips.length);
        out.writeInt(0);
        out.write(request, 12, request.length - 12);
        for (String ip : ips) {
            byte[] address = InetAddress.getByName(ip).getAddress();
            out.writeShort(0xc00c);
            out.writeShort(address.length == 4 ? 1 : 28);
            out.writeShort(1);
            out.writeInt(ttl);
            out.writeShort(address.length);
            out.write(address);
        }
        return bytes.toByteArray();
    }

    @Test public void publicSinkholesReturnNonCacheableNoDataWithOriginalQuestion() throws Exception {
        for (String ip : Arrays.asList("127.1.1.2", "0.0.0.0", "::", "::1", "2001::1", "ff02::1")) {
            byte[] q = DnsPacket.query(HOST, ip.contains(":") ? 28 : 1, 555);
            DnsPacket packet = DnsPacket.answer(q, wire(q, 300, ip));
            assertTrue(ip, packet.refuse());
            assertEquals(0, packet.cacheSeconds);
            byte[] empty = DnsPacket.noData(q);
            assertEquals(q.length, empty.length);
            DnsPacket result = DnsPacket.answer(q, empty);
            assertEquals(0, result.rcode);
            assertEquals(0, result.cacheSeconds);
            assertEquals(HOST, result.name);
            assertEquals("無位址", result.result);
        }
    }

    @Test public void scansEntireReplyAndDoesNotRejectCdnOrLanAddresses() throws Exception {
        DnsPacket mixed = DnsPacket.answer(Q, wire(Q, 20, "192.0.2.1", "192.0.2.2", "192.0.2.3", "127.0.0.1"));
        assertTrue(mixed.refuse());
        assertTrue(mixed.result.contains("127.0.0.1"));
        assertFalse(DnsPacket.answer(Q, wire(Q, 20, "192.168.1.1", "10.0.0.5")).refuse());
        byte[] q = DnsPacket.query(HOST, 28, 1);
        assertFalse(DnsPacket.answer(q, wire(q, 30, "2001:4860:4860::8888", "fd00::1")).refuse());
    }

    @Test public void localNamesAndAdSuffixesRemainDistinct() throws Exception {
        for (String name : Arrays.asList("localhost", "printer.local", "intranet", "nas.home.arpa", "host.lan")) {
            byte[] q = DnsPacket.query(name, 1, 1);
            assertFalse(DnsPacket.answer(q, wire(q, 20, "127.0.0.1")).refuse());
        }
        assertTrue(DnsPacket.listed("a.ads.example.org", Collections.singleton("ads.example.org")));
        assertFalse(DnsPacket.listed("badads.example.org", Collections.singleton("ads.example.org")));
        DnsPacket blocked = DnsPacket.answer(Q, wire(Q, 300, "0.0.0.0"));
        assertTrue(DnsHistory.describe(blocked, true, true).contains("保留封鎖"));
        assertFalse(DnsHistory.describe(blocked, false, false).contains("已拒絕"));
    }

    @Test public void rejectsMalformedOrUnrelatedResponsesAndUnsafeInput() throws Exception {
        byte[] data = wire(Q, 300, "127.0.0.1");
        for (int i = 0; i < data.length; i++) {
            byte[] truncated = Arrays.copyOf(data, i);
            assertThrows(IOException.class, () -> DnsPacket.answer(Q, truncated));
        }
        assertThrows(IOException.class, () -> DnsPacket.answer(DnsPacket.query("a.example.org", 1, 345), data));
        assertThrows(IOException.class, () -> DnsPacket.answer(DnsPacket.query(HOST, 1, 344), data));
        for (String bad : Arrays.asList("", "a..b", "127.0.0.1", "https://example.org/a", "a@b.org", "name:53"))
            assertThrows(IllegalArgumentException.class, () -> DnsPacket.host(bad));
        assertEquals("example.org", DnsPacket.host(" Example.Org. "));
    }

    @Test public void cacheBoundedBySessionAndRealExpiryAndPreservesTransactionId() throws Exception {
        DnsSession first = new DnsSession(), next = new DnsSession();
        byte[] wire = wire(Q, 240, "192.0.2.14");
        DnsPacket answer = DnsPacket.answer(Q, wire);
        first.store(Q, wire, answer, 100);
        byte[] q2 = DnsPacket.query(HOST, 1, 1199);
        byte[] hit = first.lookup(q2, 30099);
        assertEquals("192.0.2.14", DnsPacket.answer(q2, hit).result);
        assertNull(next.lookup(q2, 101));
        assertNull(first.lookup(DnsPacket.query(HOST, 28, 1), 101));
        assertNull(first.lookup(q2, 30100));
        byte[] shortLife = wire(Q, 1, "192.0.2.14");
        next.store(Q, shortLife, DnsPacket.answer(Q, shortLife), 501);
        assertNull(next.lookup(Q, 1501));
    }

    @Test public void neverStoreNegativeSinkholeTruncatedOrEdnsPackets() throws Exception {
        DnsSession session = new DnsSession();
        for (byte[] wire : new byte[][]{wire(Q, 300), wire(Q, 300, "127.0.0.1"), wire(Q, 0, "192.0.2.1"),
                wire(Q, 300, "::"), DnsPacket.noData(Q)}) {
            session.store(Q, wire, DnsPacket.answer(Q, wire), 0);
            assertNull(session.lookup(Q, 1));
        }
        byte[] truncated = wire(Q, 300, "192.0.2.1");
        truncated[2] |= 2;
        session.store(Q, truncated, DnsPacket.answer(Q, truncated), 0);
        assertNull(session.lookup(Q, 1));
        byte[] extension = Q.clone();
        extension[11] = 1;
        byte[] response = wire(extension, 300, "192.0.2.1");
        session.store(extension, response, DnsPacket.answer(extension, response), 0);
        assertNull(session.lookup(extension, 1));
    }

    @Test public void allVpnRoutesIncludingWifiAndFinalHaveZeroTtlAndKeepAppLimits() throws Exception {
        ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
        for (Routing.Mode mode : Routing.Mode.values()) {
            for (String resolver : new String[]{"", "https://example.org/dns-query"}) {
                Policy p = new Policy(null, Collections.singleton("office"), null, null, null, resolver);
                Routing r = Routing.defaults().withMode(mode).withFinal(RouteRule.TARGET_PROXY);
                JSONObject root = new JSONObject(SingBoxConfig.build(Collections.singletonList(node), node, p, r,
                        Collections.emptyMap(), Collections.singletonMap("app.selected",
                        new AppRoute(AppRoute.Path.PROXY, AppRoute.Family.V6))));
                JSONObject dns = root.getJSONObject("dns");
                JSONArray rules = dns.getJSONArray("rules");
                assertTrue(dns.getBoolean("disable_cache"));
                assertEquals("reject", rules.getJSONObject(0).getString("action"));
                assertEquals("A", rules.getJSONObject(0).getString("query_type"));
                for (int i = 1; i < rules.length(); i++) {
                    assertEquals(0, rules.getJSONObject(i).getInt("rewrite_ttl"));
                    assertTrue(rules.getJSONObject(i).getBoolean("disable_cache"));
                }
                JSONObject last = rules.getJSONObject(rules.length() - 1);
                assertEquals(dns.getString("final"), last.getString("server"));
                assertEquals("tun-in", last.getJSONArray("inbound").getString(0));
            }
        }
    }

    @Test public void diagnosticRespectsAdScopeAndNeverOpensAnotherListener() throws Exception {
        Routing rule = Routing.defaults().withFinal(RouteRule.TARGET_PROXY);
        Policy policy = new Policy(null, Collections.singleton("wifi"), null, null, Collections.singleton("ads.example.org"),
                "tls://example.net", Policy.AdScope.PROXY_ONLY);
        DnsProbe probe = new DnsProbe(rule, policy, Collections.emptyMap());
        assertNull(probe.source("ads.example.org", false));
        assertEquals("私人 DNS · 直連", probe.source("ads.example.org", true));
        assertEquals("DoH · 代理", probe.source(HOST, false));
        ProbePlan plan = new ProbePlan(9900, "demo", "pwd", "proxy", Collections.emptySet());
        plan.diagnostic = probe;
        JSONObject config = new JSONObject("{\"inbounds\":[],\"route\":{\"rules\":[]}}");
        plan.install(config);
        assertEquals(1, config.getJSONArray("inbounds").length());
        JSONArray rules = config.getJSONObject("route").getJSONArray("rules");
        JSONObject dns = rules.getJSONObject(1);
        assertEquals(ProbePlan.TAG, dns.getString("inbound"));
        assertEquals("demo-dns", dns.getString("auth_user"));
        assertEquals("hijack-dns", dns.getString("action"));
        assertEquals("172.19.0.2/32", dns.getString("ip_cidr"));
        assertEquals(53, dns.getInt("port"));
        assertEquals("reject", rules.getJSONObject(2).getString("action"));
    }

    @Test public void historyCanBeClearedAndNewNetworkInvalidatesWork() {
        DnsHistory.clear();
        long before = DnsHistory.revision();
        DnsHistory.add("first host");
        for (int i = 0; i < 50; i++) DnsHistory.add("next host");
        assertFalse(DnsHistory.text().contains("first host"));
        DnsHistory.reset("test");
        assertNotEquals(before, DnsHistory.revision());
        DnsHistory.clear();
        assertFalse(DnsHistory.text().contains("next host"));
    }
}
