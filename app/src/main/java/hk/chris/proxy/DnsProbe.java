package hk.chris.proxy;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Proxy;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** Opt-in DNS-over-TCP to our own core. No system lookup from the excluded VPN app. */
final class DnsProbe {
    private final Routing routing;
    private final Policy policy;
    private final Map<String, RuleListParser.Parsed> sets;

    DnsProbe(Routing routing, Policy policy, Map<String, RuleListParser.Parsed> sets) {
        this.routing = routing;
        this.policy = policy;
        this.sets = sets;
    }

    // The preview has no application UID or IP. The request itself traverses
    // sing-box's ordinary domain, SSID and FINAL rules, not the health-check exit.
    String source(String host, boolean wifi) {
        ProxyRuleAdapter.Result match = ProxyRuleAdapter.dryRun(routing,
                new ProxyRuleAdapter.Sample(host, "", "", 0), sets, AppRoute.DEFAULT, wifi, policy.wifiPriority);
        if (RouteRule.TARGET_BLOCK.equals(match.target)) return null;
        boolean direct = RouteRule.TARGET_DIRECT.equals(match.target);
        if (routing.mode != Routing.Mode.DIRECT && !(wifi && policy.wifiPriority == WifiPriority.WIFI)
                && (policy.adScope == Policy.AdScope.STANDARD || (!direct && policy.adScope == Policy.AdScope.PROXY_ONLY))
                && DnsPacket.listed(host, policy.blockedDomains)) return null;
        if (direct) return policy.privateDns.isEmpty() ? "系統 DNS · 直連" : "私人 DNS · 直連";
        return RouteRule.TARGET_PROXY.equals(match.target) ? "DoH · 代理" : "DoH · 指定代理";
    }

    void run(ProbePlan plan, String host, boolean wifi, long revision) {
        String source = source(host, wifi);
        if (source == null) {
            DnsHistory.add("規則封鎖 · 未送出查詢\n" + host);
            return;
        }
        for (int type : new int[]{1, 28}) {
            if (!current(plan, revision)) break;
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                new SocksProbe().dns(socket, plan);
                byte[] query = DnsPacket.query(host, type, ThreadLocalRandom.current().nextInt(65536));
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                out.writeShort(query.length);
                out.write(query);
                out.flush();
                DataInputStream in = new DataInputStream(socket.getInputStream());
                byte[] response = new byte[in.readUnsignedShort()];
                in.readFully(response);
                DnsPacket reply = DnsPacket.answer(query, response);
                if (!current(plan, revision)) break;
                DnsHistory.observed("手動 · " + source, reply, DnsHistory.describe(reply, false, false));
            } catch (IOException | RuntimeException ignored) {
                if (!current(plan, revision)) break;
                DnsHistory.add("手動 · " + source + (type == 1 ? " · A" : " · AAAA") + "\n" + host + " · 查詢失敗");
            }
        }
        if (!current(plan, revision)) DnsHistory.add("網路或分流已變更，請重新查詢");
    }

    private static boolean current(ProbePlan plan, long revision) {
        return plan == ProxyVpnService.probePlan() && DnsHistory.revision() == revision;
    }
}
