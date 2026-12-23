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
    final Set<String> directSsids;

    ProbePlan(int port, String user, String password, String target, Set<String> directSsids) {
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

    boolean wifiDirect(String ssid) {
        return ssid != null && !ssid.startsWith("<") && directSsids.contains(ssid.trim());
    }

    boolean isDirect(boolean wifi) {
        return wifi || SingBoxConfig.DIRECT.equals(target);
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
                    .put("action", "route").put("outbound", SingBoxConfig.DIRECT));
        }
        if (target != null) rules.put(match(false).put("action", "route").put("outbound", target));
        rules.put(new JSONObject().put("inbound", TAG).put("action", "reject"));
        for (int i = 0; i < regular.length(); i++) rules.put(regular.get(i));
        route.put("rules", rules);
        box.getJSONArray("inbounds").put(new JSONObject().put("type", "socks").put("tag", TAG)
                .put("listen", "127.0.0.1").put("listen_port", port).put("users", users));
    }
}
