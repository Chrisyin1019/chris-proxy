package hk.chris.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Built-ins share the original files. Each named mode owns its rules, history and signed app overrides. */
final class ModeStore {
    static final String WIFI = "Wi-Fi 直連";
    private static final String SELECTED = "selected";
    private static final String NAME = "name.";
    private ModeStore() {}

    private static SharedPreferences index(Context c) {
        return c.getSharedPreferences("route_modes_v1", Context.MODE_PRIVATE);
    }

    static String selected(Context c) {
        SharedPreferences prefs = index(c);
        String id = prefs.getString(SELECTED, "");
        return prefs.contains(NAME + id) ? id : "";
    }

    static String label(Context c, Routing routing) {
        return index(c).getString(NAME + selected(c), routing.mode.label);
    }

    static Map<String, String> list(Context c) {
        Map<String, String> result = new LinkedHashMap<>();
        List<Map.Entry<String, ?>> entries = new ArrayList<>(index(c).getAll().entrySet());
        entries.removeIf(e -> !e.getKey().startsWith(NAME));
        entries.sort((a, b) -> a.getValue().toString().compareToIgnoreCase(b.getValue().toString()));
        for (Map.Entry<String, ?> e : entries) result.put(e.getKey().substring(NAME.length()), e.getValue().toString());
        return result;
    }

    static String checkedName(String raw, Map<String, String> names, String except) {
        String value = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC);
        if (value.isEmpty() || value.codePointCount(0, value.length()) > 32
                || value.matches("(?s).*[\\p{Cc}\\p{Zl}\\p{Zp}\\u202a-\\u202e\\u2066-\\u2069].*"))
            throw new IllegalArgumentException("請輸入 1 至 32 個字的模式名稱");
        for (Routing.Mode m : Routing.Mode.values()) if (value.equals(m.label))
            throw new IllegalArgumentException("這是內建模式名稱");
        if (value.equalsIgnoreCase(WIFI)) throw new IllegalArgumentException("這是自動模式名稱");
        for (Map.Entry<String, String> e : names.entrySet())
            if (!e.getKey().equals(except) && value.equalsIgnoreCase(e.getValue()))
                throw new IllegalArgumentException("已有同名模式");
        return value;
    }

    // A new selective mode has no domain routes and FINAL direct. Carry across app
    // blocks and address-family limits, never unrelated proxy destinations.
    static Map<String, String> onlyApps(Map<String, String> current, Map<String, String> selected) {
        if (selected.isEmpty()) throw new IllegalArgumentException("請先選擇 App");
        Map<String, String> result = new TreeMap<>();
        for (Map.Entry<String, String> e : current.entrySet()) {
            String signer = e.getValue().split("[|]", 2)[0];
            AppRoute old = AppRoute.decode(e.getValue(), signer);
            if (old == null) continue;
            AppRoute kept = old.path == AppRoute.Path.BLOCK ? old : new AppRoute(AppRoute.Path.FOLLOW, old.family);
            if (!kept.isDefault()) result.put(e.getKey(), kept.encode(signer));
        }
        for (Map.Entry<String, String> e : selected.entrySet()) {
            String signer = e.getValue();
            AppRoute old = AppRoute.decode(current.get(e.getKey()), signer);
            if (signer.isEmpty() || (old == null && current.containsKey(e.getKey())))
                throw new IllegalArgumentException("App 身分已變更，請先重新確認應用分流");
            if (old != null && old.path == AppRoute.Path.BLOCK)
                throw new IllegalArgumentException("選擇的 App 已禁止連線，請先調整應用分流");
            AppRoute.Family family = old == null ? AppRoute.Family.BOTH : old.family;
            result.put(e.getKey(), new AppRoute(AppRoute.Path.PROXY, family).encode(signer));
        }
        return result;
    }

    // Use the routing lock also taken by the VPN config reader. Publish the ID last.
    static Routing create(Context c, String rawName, Map<String, String> selectedApps) {
        synchronized (RoutingStore.class) {
            String name = checkedName(rawName, list(c), null);
            String id = UUID.randomUUID().toString();
            Map<String, String> apps = AppRouteStore.snapshot(c);
            Routing routing = RoutingStore.load(c).withMode(Routing.Mode.RULE);
            if (selectedApps != null) {
                for (Map.Entry<String, String> e : selectedApps.entrySet()) {
                    String pkg = e.getKey();
                    if (!VpnExclusions.matches(e.getValue(), VpnExclusions.identity(c, pkg))
                            || VpnExclusions.valid(c, pkg))
                        throw new IllegalArgumentException("App 身分或 VPN 排除設定已變更，請重新選擇");
                }
                apps = onlyApps(apps, selectedApps);
                routing = Routing.defaults();
            }
            RoutingStore.initialize(c, id, routing);
            SharedPreferences.Editor editor = AppRouteStore.prefs(c, id).edit();
            for (Map.Entry<String, String> e : apps.entrySet()) editor.putString(e.getKey(), e.getValue());
            editor.apply();
            index(c).edit().putString(NAME + id, name).putString(SELECTED, id).apply();
            return routing;
        }
    }

    static Routing select(Context c, String id, Routing.Mode builtin) {
        synchronized (RoutingStore.class) {
            if (id.isEmpty()) {
                Routing base = RoutingStore.load(c, "").withMode(builtin);
                RoutingStore.save(c, "", base, "切換出站模式");
                index(c).edit().remove(SELECTED).apply();
                return base;
            }
            if (!index(c).contains(NAME + id)) throw new IllegalArgumentException("找不到這個模式");
            Routing next = RoutingStore.load(c, id);
            index(c).edit().putString(SELECTED, id).apply();
            return next;
        }
    }

    static void rename(Context c, String id, String rawName) {
        if (!index(c).contains(NAME + id)) throw new IllegalArgumentException("找不到這個模式");
        index(c).edit().putString(NAME + id, checkedName(rawName, list(c), id)).apply();
    }

    static Routing delete(Context c, String id) {
        synchronized (RoutingStore.class) {
            if (id.isEmpty() || !index(c).contains(NAME + id)) throw new IllegalArgumentException("找不到這個模式");
            if (id.equals(selected(c))) select(c, "", Routing.Mode.RULE);
            index(c).edit().remove(NAME + id).apply();
            c.deleteSharedPreferences(RoutingStore.file(id));
            c.deleteSharedPreferences(AppRouteStore.file(id));
            return RoutingStore.load(c);
        }
    }

    // Rule sets are shared across modes. An inactive mode must not silently
    // lose a match when deleting or replacing the current mode's rule sets.
    static java.util.Set<String> otherRuleSets(Context c) {
        java.util.Set<String> sets = new java.util.HashSet<>();
        String active = selected(c);
        for (String id : ids(c)) {
            if (id.equals(active)) continue;
            for (RouteRule rule : RoutingStore.load(c, id).rules)
                if (rule.match == RouteRule.Match.RULE_SET) sets.add(rule.value);
        }
        return sets;
    }

    static List<String> ids(Context c) {
        List<String> result = new ArrayList<>(list(c).keySet());
        result.add("");
        return result;
    }
}
