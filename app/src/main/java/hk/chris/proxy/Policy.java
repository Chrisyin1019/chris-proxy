package hk.chris.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * App-wide policy: Wi-Fi exceptions inside the VPN, the ad-block domain
 * list and the in-app private DNS. Per-traffic routing lives in {@link Routing};
 * mode/direct/proxy domains are kept only to migrate old installs.
 */
public final class Policy {
    public enum Mode {
        DIRECT_WHITELIST, // 白名單：清單內直連，其餘代理
        PROXY_BLACKLIST,  // 黑名單：清單內代理，其餘直連
        CUSTOM            // 自定義：逐條指定，未命中預設直連
    }

    public final Mode mode;
    public final Set<String> directSsids;
    public final Set<String> directDomains;
    public final Set<String> proxyDomains;
    public final Set<String> blockedDomains;
    public final String privateDns;
    public enum AdScope {
        STANDARD("廣告清單優先"), PROXY_ONLY("只過濾代理，直連略過"), OFF("暫停廣告過濾");

        public final String label;
        AdScope(String label) { this.label = label; }

        static AdScope parse(String name) {
            for (AdScope value : values()) if (value.name().equals(name)) return value;
            return STANDARD;
        }
    }
    public final AdScope adScope;

    public Policy(Mode mode,
                  Set<String> directSsids,
                  Set<String> directDomains,
                  Set<String> proxyDomains,
                  Set<String> blockedDomains) {
        this(mode, directSsids, directDomains, proxyDomains, blockedDomains, "");
    }

    public Policy(Mode mode,
                  Set<String> directSsids,
                  Set<String> directDomains,
                  Set<String> proxyDomains,
                  Set<String> blockedDomains,
                  String privateDns) {
        this(mode, directSsids, directDomains, proxyDomains, blockedDomains, privateDns, AdScope.STANDARD);
    }

    public Policy(Mode mode, Set<String> directSsids, Set<String> directDomains,
                  Set<String> proxyDomains, Set<String> blockedDomains, String privateDns, AdScope adScope) {
        this(mode, directSsids, directDomains, proxyDomains, blockedDomains, privateDns, adScope, WifiPriority.WIFI);
    }

    final WifiPriority wifiPriority;

    Policy(Mode mode, Set<String> directSsids, Set<String> directDomains, Set<String> proxyDomains,
           Set<String> blockedDomains, String privateDns, AdScope adScope, WifiPriority priority) {
        this.wifiPriority = priority;
        this.adScope = adScope;
        this.mode = mode == null ? Mode.PROXY_BLACKLIST : mode;
        this.directSsids = immutableNormalized(directSsids, false);
        this.directDomains = immutableNormalized(directDomains, true);
        this.proxyDomains = immutableNormalized(proxyDomains, true);
        this.blockedDomains = immutableNormalized(blockedDomains, true);
        this.privateDns = privateDns == null ? "" : privateDns.trim();
    }

    Policy withWifiPriority(WifiPriority priority) {
        return new Policy(mode, directSsids, directDomains, proxyDomains, blockedDomains, privateDns, adScope, priority);
    }

    boolean matchesWifi(String ssid) { return matchesWifi(directSsids, ssid); }

    static boolean matchesWifi(Set<String> ssids, String ssid) {
        return ssid != null && !ssid.startsWith("<") && ssids.contains(ssid.trim());
    }

    public static Policy defaults() {
        return new Policy(Mode.PROXY_BLACKLIST,
                new LinkedHashSet<>(), new LinkedHashSet<>(),
                new LinkedHashSet<>(), new LinkedHashSet<>(), "");
    }

    public static String normalize(String value) {
        if (value == null) return "";
        String s = value.trim().toLowerCase(Locale.ROOT);
        while (s.startsWith(".")) s = s.substring(1);
        if (s.startsWith("http://")) s = s.substring(7);
        if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        return s;
    }

    private static Set<String> immutableNormalized(Set<String> source, boolean domain) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (source != null) {
            for (String item : source) {
                String normalized = domain ? normalize(item) : item == null ? "" : item.trim();
                if (!normalized.isEmpty() && !normalized.startsWith("#")) result.add(normalized);
            }
        }
        return Collections.unmodifiableSet(result);
    }
}
