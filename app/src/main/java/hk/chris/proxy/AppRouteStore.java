package hk.chris.proxy;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;
import java.util.TreeMap;

/** Local only. A rule for one installation must not follow a replacement signer. */
final class AppRouteStore {
    private AppRouteStore() {}

    static String file(String id) { return id.isEmpty() ? "app_routes_v1" : "app_routes_v1_" + id; }

    static SharedPreferences prefs(Context context, String id) {
        return context.getSharedPreferences(file(id), Context.MODE_PRIVATE);
    }

    private static SharedPreferences prefs(Context context) {
        return prefs(context, ModeStore.selected(context));
    }

    static Map<String, String> snapshot(Context context) {
        Map<String, String> raw = new TreeMap<>();
        for (Map.Entry<String, ?> e : prefs(context).getAll().entrySet()) {
            if (e.getValue() instanceof String) raw.put(e.getKey(), (String) e.getValue());
        }
        return raw;
    }

    static boolean inAnyMode(Context context, String pkg) {
        for (String id : ModeStore.ids(context)) if (prefs(context, id).contains(pkg)) return true;
        return false;
    }

    static int count(Context context) { return prefs(context).getAll().size(); }

    static boolean contains(Context context, String pkg) { return prefs(context).contains(pkg); }

    static AppRoute read(Context context, String pkg, String signer) {
        return AppRoute.decode(prefs(context).getString(pkg, null), signer);
    }

    static void reset(Context context, String pkg) {
        prefs(context).edit().remove(pkg).apply();
    }

    static boolean save(Context context, String pkg, String signer, AppRoute route) {
        if (route.isDefault()) {
            reset(context, pkg);
            return true;
        }
        if (!VpnExclusions.matches(signer, VpnExclusions.identity(context, pkg))
                || VpnExclusions.valid(context, pkg)) return false;
        prefs(context).edit().putString(pkg, route.encode(signer)).apply();
        return true;
    }

    // A null entry stays visible for removal, but never enters the core config.
    static Map<String, AppRoute> load(Context context, boolean includeInactive) {
        return resolve(context, snapshot(context), includeInactive);
    }

    static Map<String, AppRoute> resolve(Context context, Map<String, String> raw, boolean includeInactive) {
        Map<String, AppRoute> apps = new TreeMap<>();
        java.util.List<String> excluded = VpnExclusions.packages(context);
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String pkg = entry.getKey();
            AppRoute route = excluded.contains(pkg) && VpnExclusions.valid(context, pkg) ? null
                    : AppRoute.decode(String.valueOf(entry.getValue()), VpnExclusions.identity(context, pkg));
            if (includeInactive || route != null) apps.put(pkg, route);
        }
        return apps;
    }
}
