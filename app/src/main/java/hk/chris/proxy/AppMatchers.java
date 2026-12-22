package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;

/** Group packages with identical actions so configuration size grows with apps, not domains. */
final class AppMatchers {
    final JSONArray block = new JSONArray();
    final JSONArray direct = new JSONArray();
    final JSONArray proxy = new JSONArray();
    final JSONArray onlyV4 = new JSONArray();
    final JSONArray onlyV6 = new JSONArray();

    AppMatchers(Map<String, AppRoute> apps) {
        for (Map.Entry<String, AppRoute> entry : apps.entrySet()) {
            AppRoute app = entry.getValue();
            String pkg = entry.getKey();
            if (app.path == AppRoute.Path.BLOCK) block.put(pkg);
            if (app.path == AppRoute.Path.DIRECT) direct.put(pkg);
            if (app.path == AppRoute.Path.PROXY) proxy.put(pkg);
            if (app.family == AppRoute.Family.V4) onlyV4.put(pkg);
            if (app.family == AppRoute.Family.V6) onlyV6.put(pkg);
        }
    }

    static JSONObject match(JSONArray packages) throws JSONException {
        return new JSONObject().put("package_name", packages);
    }

    void rejectBlocked(JSONArray rules) throws JSONException {
        if (block.length() > 0) rules.put(match(block).put("action", "reject"));
    }

    // The DNS transport may use either family. Filter A/AAAA by question,
    // then enforce the actual IP version on non-DNS connections as well.
    void restrictFamilies(JSONArray rules, boolean dns) throws JSONException {
        if (onlyV4.length() > 0) rules.put(match(onlyV4).put("action", "reject")
                .put(dns ? "query_type" : "ip_version", dns ? "AAAA" : 6));
        if (onlyV6.length() > 0) rules.put(match(onlyV6).put("action", "reject")
                .put(dns ? "query_type" : "ip_version", dns ? "A" : 4));
    }
}
