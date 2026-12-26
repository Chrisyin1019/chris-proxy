package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Collections;

/** Read the compiled policy and add a private diagnostic inlet to the same Go instance.
 * Only the authenticated inlet can match these extra rules. Never modify TUN rules or FINAL.
 */
final class ProbePlan {
    static final String TAG = "probe-in";
    final int port;
    final String user;
    final String password;
    final String target;
    DnsProbe diagnostic;
    final String wifiTarget;
    final boolean directFallback;
    final Set<String> directSsids;

    ProbePlan(int port, String user, String password, String target, Set<String> directSsids) {
        this(port, user, password, target, directSsids, SingBoxConfig.DIRECT, false);
    }

    private ProbePlan(int port, String user, String password, String target, Set<String> directSsids,
                      String wifiTarget, boolean directFallback) {
        this.directFallback = directFallback;
        this.wifiTarget = wifiTarget;
        this.port = port;
        this.user = user;
        this.password = password;
        this.target = target;
        this.directSsids = Collections.unmodifiableSet(new LinkedHashSet<>(directSsids));
    }

    static String target(JSONObject route, Routing routing) throws JSONException {
        if (routing.mode == Routing.Mode.DIRECT) return SingBoxConfig.DIRECT;
        String preferred = route.getString("final");
        if (!SingBoxConfig.DIRECT.equals(preferred)) return preferred;
        JSONArray rules = route.getJSONArray("rules");
        String named = null;
        for (int i = 0; i < rules.length(); i++) {
            String out = rules.getJSONObject(i).optString("outbound");
            if (SingBoxConfig.PROXY.equals(out)) return out;
            if (named == null && out.startsWith("node-")) named = out;
        }
        if (named != null) return named;
        // FINAL reject is compiled as reject-all followed by an unreachable direct final.
        return RouteRule.TARGET_BLOCK.equals(routing.finalTarget) ? null : SingBoxConfig.DIRECT;
    }

    // Only probe proxy paths that can actually precede the compiled Wi-Fi rule.
    static ProbePlan fromRoute(int port, String user, String password, JSONObject route, Routing routing,
                               Policy policy) throws JSONException {
        String normal = target(route, routing);
        boolean directFallback = routing.mode == Routing.Mode.RULE
                && RouteRule.TARGET_DIRECT.equals(routing.finalTarget);
        JSONArray rules = route.getJSONArray("rules");
        String wifi = SingBoxConfig.DIRECT;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (rule.has("wifi_ssid")) {
                return new ProbePlan(port, user, password, normal, policy.directSsids, wifi, directFallback);
            }
            String out = rule.optString("outbound");
            if (SingBoxConfig.PROXY.equals(out) || (SingBoxConfig.DIRECT.equals(wifi) && out.startsWith("node-"))) {
                wifi = out;
            }
        }
        return new ProbePlan(port, user, password, normal, Collections.emptySet(), SingBoxConfig.DIRECT, directFallback);
    }

    String outbound(boolean wifi) { return wifi ? wifiTarget : target; }

    boolean matchesWifi(String ssid) {
        return Policy.matchesWifi(directSsids, ssid);
    }

    boolean isDirect(boolean wifi) {
        return SingBoxConfig.DIRECT.equals(outbound(wifi));
    }

    String username(boolean wifi) { return wifi ? user + "-wifi" : user; }

    private JSONObject account(boolean wifi) throws JSONException {
        return new JSONObject().put("username", username(wifi)).put("password", password);
    }

    private JSONObject match(boolean wifi) throws JSONException {
        return new JSONObject().put("inbound", TAG).put("auth_user", username(wifi));
    }

    void install(JSONObject box) throws JSONException {
        JSONObject route = box.getJSONObject("route");
        JSONArray regular = route.getJSONArray("rules");
        JSONArray rules = new JSONArray();
        JSONArray users = new JSONArray().put(account(false));
        if (!directSsids.isEmpty()) {
            users.put(account(true));
            // Require both the Android observation and libbox's SSID matcher to agree.
            rules.put(match(true).put("wifi_ssid", new JSONArray(directSsids))
                    .put("action", "route").put("outbound", wifiTarget));
        }
        if (target != null) rules.put(match(false).put("action", "route").put("outbound", target));
        if (diagnostic != null) {
            // No extra listener. A dedicated random account can only query
            // the running router, never make outbound SOCKS connections.
            users.put(new JSONObject().put("username", user + "-dns").put("password", password));
            rules.put(new JSONObject().put("inbound", TAG).put("auth_user", user + "-dns")
                    .put("network", "tcp").put("ip_cidr", "172.19.0.2/32").put("port", 53)
                    .put("action", "hijack-dns"));
        }
        rules.put(new JSONObject().put("inbound", TAG).put("action", "reject"));
        for (int i = 0; i < regular.length(); i++) rules.put(regular.get(i));
        route.put("rules", rules);
        box.getJSONArray("inbounds").put(new JSONObject().put("type", "socks").put("tag", TAG)
                .put("listen", "127.0.0.1").put("listen_port", port).put("users", users));
    }
}
