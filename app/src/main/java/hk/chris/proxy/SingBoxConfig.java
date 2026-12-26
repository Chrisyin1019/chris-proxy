package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Converts saved nodes, the Surge-style rule list and app policy into a
 * sing-box JSON config. Every saved node becomes its own outbound
 * ("node-&lt;id&gt;"), and "proxy" is a selector defaulting to the node in use,
 * so a rule can send specific traffic through a specific upstream proxy.
 */
final class SingBoxConfig {
    static final String DIRECT = "direct";
    static final String PROXY = "proxy";

    private SingBoxConfig() {}

    static String build(List<ProxyProfile> profiles, ProxyProfile selected, Policy policy, Routing routing) {
        return build(profiles, selected, policy, routing, java.util.Collections.emptyMap());
    }

    static String build(List<ProxyProfile> profiles, ProxyProfile selected, Policy policy, Routing routing,
                        Map<String, RuleListParser.Parsed> ruleSets) {
        return build(profiles, selected, policy, routing, ruleSets, java.util.Collections.emptyMap());
    }

    static String build(List<ProxyProfile> profiles, ProxyProfile selected, Policy policy, Routing routing,
                        Map<String, RuleListParser.Parsed> ruleSets, Map<String, AppRoute> appRoutes) {
        AppMatchers apps = new AppMatchers(appRoutes);
        if (profiles.isEmpty() || selected == null) throw new IllegalArgumentException("沒有可用節點");
        try {
            WarpConfig.validateLinks(profiles);
            JSONObject root = new JSONObject();
            root.put("log", new JSONObject().put("level", "info").put("timestamp", true));
            root.put("inbounds", new JSONArray().put(new JSONObject()
                    .put("type", "tun")
                    .put("tag", "tun-in")
                    .put("address", new JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
                    .put("auto_route", true)
                    .put("strict_route", false)
                    .put("stack", "gvisor")));

            JSONArray outbounds = new JSONArray();
            JSONArray endpoints = new JSONArray();
            JSONArray selectorMembers = new JSONArray();
            Set<String> nodeIds = new LinkedHashSet<>();
            for (ProxyProfile profile : profiles) {
                String id = profile.id();
                if (!nodeIds.add(id)) continue;
                JSONObject node = outbound(profile, nodeTag(id));
                if (profile.type == ProxyProfile.Type.WIREGUARD) endpoints.put(node); else outbounds.put(node);
                selectorMembers.put(nodeTag(id));
            }
            outbounds.put(new JSONObject()
                    .put("type", "selector")
                    .put("tag", PROXY)
                    .put("outbounds", selectorMembers)
                    .put("default", nodeTag(selected.id())));
            outbounds.put(new JSONObject().put("type", "direct").put("tag", DIRECT));
            root.put("outbounds", outbounds);
            if (endpoints.length() > 0) root.put("endpoints", endpoints);

            CompiledRules compiled = new CompiledRules(policy, routing, nodeIds, ruleSets, apps);
            root.put("route", route(policy, routing, nodeIds, compiled));
            root.put("dns", vpnDns(splitDns(policy, routing, nodeIds, compiled)));
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException("無法產生 sing-box 設定", e);
        }
    }

    /**
     * Config for the in-app latency engine: every node as an outbound plus the
     * "proxy" selector, no inbounds and no TUN, so it touches no other traffic.
     */
    static String buildTestConfig(List<ProxyProfile> profiles) {
        if (profiles.isEmpty()) throw new IllegalArgumentException("沒有可用節點");
        try {
            WarpConfig.validateLinks(profiles);
            JSONObject root = new JSONObject();
            // debug: the URL-test failure reason ("unavailable: …") is a debug line. Not written to disk.
            root.put("log", new JSONObject().put("level", "debug"));
            root.put("dns", new JSONObject()
                    .put("servers", new JSONArray().put(new JSONObject().put("type", "local").put("tag", "local")))
                    .put("final", "local"));
            JSONArray outbounds = new JSONArray();
            JSONArray endpoints = new JSONArray();
            JSONArray members = new JSONArray();
            Set<String> ids = new LinkedHashSet<>();
            for (ProxyProfile profile : profiles) {
                if (!ids.add(profile.id())) continue;
                JSONObject node = outbound(profile, nodeTag(profile.id()));
                if (profile.type == ProxyProfile.Type.WIREGUARD) endpoints.put(node); else outbounds.put(node);
                members.put(nodeTag(profile.id()));
            }
            outbounds.put(new JSONObject().put("type", "selector").put("tag", PROXY).put("outbounds", members));
            outbounds.put(new JSONObject().put("type", "direct").put("tag", DIRECT));
            root.put("outbounds", outbounds);
            if (endpoints.length() > 0) root.put("endpoints", endpoints);
            root.put("route", new JSONObject().put("auto_detect_interface", true)
                    .put("default_domain_resolver", "local").put("final", DIRECT));
            return root.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // The Android resolver caches answers by VPN netId, which usually survives a
    // mode reload, Wi-Fi handoff or SIM change. Only cache inside the current
    // physical-network generation. Never give Android a reusable TUN answer.
    private static JSONObject vpnDns(JSONObject dns) throws JSONException {
        JSONArray rules = dns.optJSONArray("rules");
        if (rules == null) rules = new JSONArray();
        // Include the implicit FINAL, without redirecting the core's own lookups.
        rules.put(new JSONObject().put("inbound", new JSONArray().put("tun-in").put(ProbePlan.TAG))
                .put("action", "route").put("server", dns.getString("final")));
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.getJSONObject(i);
            if (rule.has("server")) rule.put("rewrite_ttl", 0).put("disable_cache", true);
        }
        return dns.put("disable_cache", true).put("rules", rules);
    }

    static String nodeTag(String id) {
        return "node-" + id;
    }

    // Keep signed overrides device-local. Once verified they are ordinary package rules.
    // Both DNS and connections walk this same list. The boundary preserves Wi-Fi priority.
    private static final class CompiledRules {
        final AppMatchers apps;
        final List<JSONObject> entries = new ArrayList<>();
        final int appEnd;
        final boolean packagesOnly;

        CompiledRules(Policy policy, Routing routing, Set<String> nodeIds,
                      Map<String, RuleListParser.Parsed> ruleSets, AppMatchers apps) throws JSONException {
            this.apps = apps;
            if (apps.direct.length() != 0) entries.add(packageRule(apps.direct, RouteRule.TARGET_DIRECT, nodeIds));
            if (apps.proxy.length() != 0 && (routing.mode == Routing.Mode.RULE || explicitGlobalApps(policy, routing))) {
                entries.add(packageRule(apps.proxy, RouteRule.TARGET_PROXY, nodeIds));
            }
            appEnd = entries.size();
            boolean onlyPackages = routing.mode == Routing.Mode.RULE;
            if (routing.mode == Routing.Mode.RULE) {
                for (RouteRule r : ProxyRuleAdapter.enabledRules(routing)) {
                    JSONObject entry = rule(r, nodeIds, ruleSets);
                    if (entry == null) continue;
                    entries.add(entry);
                    if (r.match != RouteRule.Match.PACKAGE) onlyPackages = false;
                }
            }
            packagesOnly = onlyPackages && !entries.isEmpty();
        }
    }

    private static JSONObject route(Policy policy, Routing routing, Set<String> nodeIds,
                                    CompiledRules compiled) throws JSONException {
        AppMatchers apps = compiled.apps;
        JSONArray rules = new JSONArray();
        apps.rejectBlocked(rules);
        if (compiled.packagesOnly && (policy.adScope == Policy.AdScope.OFF || policy.blockedDomains.isEmpty())) {
            // Package matches need no payload. Route browser TCP/QUIC immediately and
            // intercept both TCP and UDP DNS before the VPN resolver can match LAN.
            rules.put(new JSONObject().put("port", 53).put("action", "hijack-dns"));
        } else {
            rules.put(new JSONObject().put("action", "sniff"));
            rules.put(new JSONObject().put("protocol", "dns").put("action", "hijack-dns"));
        }
        apps.restrictFamilies(rules, false);
        // LAN, router admin pages and printers never leave through a proxy.
        rules.put(new JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", DIRECT));
        addWifi(rules, policy, routing, WifiPriority.WIFI, null);

        String finalOutbound;
        boolean filterProxyRules = (routing.mode == Routing.Mode.RULE || explicitGlobalApps(policy, routing))
                && policy.adScope == Policy.AdScope.PROXY_ONLY && !policy.blockedDomains.isEmpty();
        JSONObject routeConfig = new JSONObject();
        if (filterProxyRules) {
            JSONObject adSet = new JSONObject().put("type", "inline").put("tag", "ad-domains")
                    .put("rules", new JSONArray().put(new JSONObject()
                            .put("domain_suffix", new JSONArray(policy.blockedDomains))));
            routeConfig.put("rule_set", new JSONArray().put(adSet));
        }
        if (routing.mode != Routing.Mode.DIRECT && policy.adScope == Policy.AdScope.STANDARD) {
            addBlocklist(rules, policy);
        }
        for (int i = 0; i <= compiled.entries.size(); i++) {
            if (i == compiled.appEnd) addWifi(rules, policy, routing, WifiPriority.APPS, null);
            if (i == compiled.entries.size()) break;
            JSONObject entry = compiled.entries.get(i);
            if (filterProxyRules && entry.has("outbound") && !DIRECT.equals(entry.getString("outbound"))) {
                JSONObject matcher = new JSONObject(entry.toString());
                matcher.remove("action");
                matcher.remove("outbound");
                rules.put(new JSONObject().put("type", "logical").put("mode", "and")
                        .put("rules", new JSONArray().put(matcher)
                                .put(new JSONObject().put("rule_set", "ad-domains")))
                        .put("action", "reject"));
            }
            rules.put(entry);
        }
        switch (routing.mode) {
            case DIRECT:
                finalOutbound = DIRECT;
                break;
            case GLOBAL:
                if (policy.adScope == Policy.AdScope.PROXY_ONLY) addBlocklist(rules, policy);
                finalOutbound = PROXY;
                break;
            default:
                addWifi(rules, policy, routing, WifiPriority.RULES, null);
                finalOutbound = outboundFor(routing.finalTarget, nodeIds);
                if (filterProxyRules && finalOutbound != null && !DIRECT.equals(finalOutbound)) {
                    rules.put(new JSONObject().put("rule_set", "ad-domains").put("action", "reject"));
                }
                if (finalOutbound == null) {
                    // FINAL = BLOCK: everything unmatched is rejected.
                    rules.put(new JSONObject().put("action", "reject"));
                    finalOutbound = DIRECT;
                }
        }
        return routeConfig
                .put("auto_detect_interface", true)
                .put("default_domain_resolver", "local")
                .put("rules", rules)
                .put("final", finalOutbound);
    }

    private static boolean explicitGlobalApps(Policy policy, Routing routing) {
        return routing.mode == Routing.Mode.GLOBAL && policy.wifiPriority == WifiPriority.APPS
                && !policy.directSsids.isEmpty();
    }

    // Insert the same exception at the same precedence in both routing and DNS.
    private static void addWifi(JSONArray rules, Policy policy, Routing routing, WifiPriority position,
                                String dnsServer) throws JSONException {
        if (policy.directSsids.isEmpty() || policy.wifiPriority != position || !position.applies(routing.mode)) return;
        rules.put(new JSONObject().put("wifi_ssid", new JSONArray(policy.directSsids))
                .put("action", "route").put(dnsServer == null ? "outbound" : "server",
                        dnsServer == null ? DIRECT : dnsServer));
    }

    private static void addBlocklist(JSONArray rules, Policy policy) throws JSONException {
        if (policy.adScope == Policy.AdScope.OFF || policy.blockedDomains.isEmpty()) return;
        // One rule with an array: sing-box builds a suffix trie, thousands of
        // single-domain rules would be evaluated linearly.
        rules.put(new JSONObject()
                .put("domain_suffix", new JSONArray(policy.blockedDomains))
                .put("action", "reject"));
    }

    /** Returns null when the rule can never match (e.g. an empty or missing rule set). */
    static JSONObject rule(RouteRule rule, Set<String> nodeIds,
                           Map<String, RuleListParser.Parsed> ruleSets) throws JSONException {
        JSONObject json = new JSONObject();
        switch (rule.match) {
            case RULE_SET: {
                RuleListParser.Parsed set = ruleSets.get(rule.value);
                if (set == null || set.size() == 0) return null;
                // Fields inside one sing-box rule are OR-ed across domain/ip
                // types, so one rule matches "any entry of the list".
                if (!set.domains.isEmpty()) json.put("domain", new JSONArray(set.domains));
                if (!set.suffixes.isEmpty()) json.put("domain_suffix", new JSONArray(set.suffixes));
                if (!set.keywords.isEmpty()) json.put("domain_keyword", new JSONArray(set.keywords));
                if (!set.cidrs.isEmpty()) json.put("ip_cidr", new JSONArray(set.cidrs));
                break;
            }
            case DOMAIN: json.put("domain", new JSONArray().put(rule.value)); break;
            case DOMAIN_SUFFIX: json.put("domain_suffix", new JSONArray().put(rule.value)); break;
            case DOMAIN_KEYWORD: json.put("domain_keyword", new JSONArray().put(rule.value)); break;
            case IP_CIDR: json.put("ip_cidr", new JSONArray().put(rule.value)); break;
            case PACKAGE: return packageRule(new JSONArray().put(rule.value), rule.target, nodeIds);
            case PORT: {
                JSONArray ports = new JSONArray();
                JSONArray ranges = new JSONArray();
                for (String item : rule.value.split(",")) {
                    if (item.contains("-")) ranges.put(item.replace('-', ':'));
                    else ports.put(Integer.parseInt(item));
                }
                if (ports.length() > 0) json.put("port", ports);
                if (ranges.length() > 0) json.put("port_range", ranges);
                break;
            }
            default: throw new IllegalArgumentException("未支援的規則類型");
        }
        return routeTo(json, rule.target, nodeIds);
    }

    private static JSONObject packageRule(JSONArray packages, String target, Set<String> nodeIds) throws JSONException {
        return routeTo(AppMatchers.match(packages), target, nodeIds);
    }

    private static JSONObject routeTo(JSONObject json, String target, Set<String> nodeIds) throws JSONException {
        String outbound = outboundFor(target, nodeIds);
        if (outbound == null) return json.put("action", "reject");
        return json.put("action", "route").put("outbound", outbound);
    }

    /** Returns the outbound tag for a rule target, or null for BLOCK. */
    static String outboundFor(String target, Set<String> nodeIds) {
        if (RouteRule.TARGET_BLOCK.equals(target)) return null;
        if (RouteRule.TARGET_DIRECT.equals(target)) return DIRECT;
        if (target.startsWith("node:")) {
            String id = target.substring("node:".length());
            // A rule pointing at a deleted node falls back to the node in use.
            return nodeIds.contains(id) ? nodeTag(id) : PROXY;
        }
        return PROXY;
    }

    /**
     * Traffic that leaves through a node also resolves through that node.
     * Local DNS can be wrong for proxied names (e.g. poisoned answers), and the
     * proxy would then be asked to reach the wrong IP. Direct traffic keeps
     * using the local (or user-chosen private) resolver. DNS rules mirror the
     * route rules in order, so the first matching rule decides both.
     */
    static JSONObject splitDns(Policy policy, Routing routing, Set<String> nodeIds,
                               Map<String, RuleListParser.Parsed> ruleSets) throws JSONException {
        return splitDns(policy, routing, nodeIds,
                new CompiledRules(policy, routing, nodeIds, ruleSets, new AppMatchers(java.util.Collections.emptyMap())));
    }

    private static JSONObject splitDns(Policy policy, Routing routing, Set<String> nodeIds,
                                       CompiledRules compiled) throws JSONException {
        AppMatchers apps = compiled.apps;
        JSONObject dns = dns(policy.privateDns);
        String directServer = dns.getString("final");
        JSONArray rules = new JSONArray();
        apps.rejectBlocked(rules);
        apps.restrictFamilies(rules, true);
        if (routing.mode == Routing.Mode.DIRECT) {
            if (rules.length() > 0) dns.put("rules", rules);
            return dns;
        }
        JSONArray servers = dns.getJSONArray("servers");
        LinkedHashSet<String> remotes = new LinkedHashSet<>();
        addWifi(rules, policy, routing, WifiPriority.WIFI, directServer);
        for (int i = 0; i <= compiled.entries.size(); i++) {
            if (i == compiled.appEnd) addWifi(rules, policy, routing, WifiPriority.APPS, directServer);
            if (i == compiled.entries.size()) break;
            JSONObject entry = compiled.entries.get(i);
            if (!entry.has("outbound")) continue;
            // Never mutate the connection rule and never turn an IP/port match into catch-all DNS.
            JSONObject matcher = new JSONObject();
            for (String key : new String[]{"package_name", "domain", "domain_suffix", "domain_keyword"}) {
                if (entry.has(key)) matcher.put(key, entry.get(key));
            }
            if (matcher.length() == 0) continue;
            String outbound = entry.getString("outbound");
            String server = DIRECT.equals(outbound) ? directServer : remoteFor(outbound, remotes);
            rules.put(matcher.put("action", "route").put("server", server));
        }
        addWifi(rules, policy, routing, WifiPriority.RULES, directServer);
        String finalOutbound = routing.mode == Routing.Mode.GLOBAL ? PROXY : outboundFor(routing.finalTarget, nodeIds);
        String finalServer = finalOutbound == null || DIRECT.equals(finalOutbound)
                ? directServer : remoteFor(finalOutbound, remotes);
        for (String outbound : remotes) {
            servers.put(new JSONObject()
                    .put("type", "https")
                    .put("tag", "remote-" + outbound)
                    .put("server", "1.1.1.1")
                    .put("path", "/dns-query")
                    .put("tls", new JSONObject().put("enabled", true).put("server_name", "cloudflare-dns.com"))
                    .put("detour", outbound));
        }
        if (rules.length() > 0) dns.put("rules", rules);
        return dns.put("final", finalServer);
    }

    private static String remoteFor(String outbound, LinkedHashSet<String> remotes) {
        remotes.add(outbound);
        return "remote-" + outbound;
    }

    private static JSONObject dns(String privateDns) throws JSONException {
        JSONObject local = new JSONObject().put("type", "local").put("tag", "local");
        String value = privateDns == null ? "" : privateDns.trim();
        if (value.isEmpty()) {
            return new JSONObject().put("servers", new JSONArray().put(local)).put("final", "local");
        }
        URI uri = URI.create(value);
        String type = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(type.equals("https") || type.equals("tls") || type.equals("quic")
                || type.equals("h3") || type.equals("udp")) || uri.getHost() == null) {
            throw new IllegalArgumentException("私人 DNS 只接受 DoH/DoT/DoQ/UDP 位址");
        }
        int defaultPort = type.equals("udp") ? 53 : (type.equals("https") || type.equals("h3")) ? 443 : 853;
        JSONObject server = new JSONObject()
                .put("type", type)
                .put("tag", "private")
                .put("server", uri.getHost())
                .put("server_port", uri.getPort() > 0 ? uri.getPort() : defaultPort)
                .put("domain_resolver", "local")
                .put("detour", DIRECT);
        if (type.equals("https") || type.equals("h3")) {
            String path = uri.getRawPath();
            server.put("path", path == null || path.isEmpty() ? "/dns-query" : path);
        }
        if (!type.equals("udp")) {
            server.put("tls", new JSONObject().put("enabled", true).put("server_name", uri.getHost()));
        }
        return new JSONObject().put("servers", new JSONArray().put(local).put(server)).put("final", "private");
    }

    static JSONObject outbound(ProxyProfile profile, String tag) {
        try {
            switch (profile.type) {
                case VLESS: return vless(profile.rawConfig, tag);
                case SHADOWSOCKS: return shadowsocks(profile.rawConfig, tag);
                case HY2: return hy2(profile.rawConfig, tag);
                case WIREGUARD: return wireguard(profile.rawConfig, tag);
                default: throw new IllegalArgumentException("未支援的代理類型");
            }
        } catch (UnsupportedCertificatePin e) {
            throw e;
        } catch (Exception e) {
            // The message names the node label only, never its secret content.
            throw new IllegalArgumentException("節點「" + profile.label + "」內容無法轉成 sing-box 設定", e);
        }
    }

    static boolean skipsCertificateVerification(ProxyProfile profile) {
        if (profile.type != ProxyProfile.Type.VLESS && profile.type != ProxyProfile.Type.HY2) return false;
        try {
            JSONObject tls = outbound(profile, "preview").optJSONObject("tls");
            return tls != null && tls.optBoolean("insecure");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static JSONObject vless(String raw, String tag) throws Exception {
        URI uri = URI.create(raw);
        JSONObject out = new JSONObject()
                .put("type", "vless")
                .put("tag", tag)
                .put("server", requireHost(uri))
                .put("server_port", requirePort(uri))
                .put("uuid", uri.getUserInfo());
        Map<String, String> query = query(uri.getRawQuery());
        if (query.containsKey("flow")) out.put("flow", query.get("flow"));
        String security = query.getOrDefault("security", "tls");
        if (!"none".equalsIgnoreCase(security)) {
            JSONObject tls = new JSONObject().put("enabled", true);
            if (query.containsKey("sni")) tls.put("server_name", query.get("sni"));
            if (query.containsKey("fp")) tls.put("utls", new JSONObject().put("enabled", true).put("fingerprint", query.get("fp")));
            if ("reality".equalsIgnoreCase(security)) {
                JSONObject reality = new JSONObject().put("enabled", true);
                if (query.containsKey("pbk")) reality.put("public_key", query.get("pbk"));
                if (query.containsKey("sid")) reality.put("short_id", query.get("sid"));
                tls.put("reality", reality);
            }
            // Share links spell "skip certificate verification" three ways.
            if (truthy(query.get("insecure")) || truthy(query.get("allowInsecure")) || truthy(query.get("skip-cert-verify"))) {
                tls.put("insecure", true);
            }
            if (query.containsKey("alpn") && !"reality".equalsIgnoreCase(security)) tls.put("alpn", csv(query.get("alpn")));
            out.put("tls", tls);
        }
        String network = query.getOrDefault("type", "tcp");
        if ("ws".equalsIgnoreCase(network)) {
            JSONObject transport = new JSONObject().put("type", "ws");
            if (query.containsKey("path")) transport.put("path", query.get("path"));
            if (query.containsKey("host")) transport.put("headers", new JSONObject().put("Host", query.get("host")));
            out.put("transport", transport);
        } else if ("grpc".equalsIgnoreCase(network)) {
            out.put("transport", new JSONObject().put("type", "grpc")
                    .put("service_name", query.getOrDefault("serviceName", query.getOrDefault("service_name", ""))));
        }
        return out;
    }

    private static JSONObject shadowsocks(String raw, String tag) throws Exception {
        URI uri = URI.create(raw);
        String userInfo = uri.getUserInfo();
        String host = uri.getHost();
        int port = uri.getPort();
        if (userInfo == null) {
            // Legacy form: ss://base64(method:password@host:port)#label
            String encoded = raw.substring(raw.indexOf("://") + 3).split("[?#]", 2)[0];
            String decoded = decodeBase64(encoded);
            int at = decoded.lastIndexOf('@');
            if (at < 0) throw new IllegalArgumentException("ss 節點缺少主機");
            userInfo = decoded.substring(0, at);
            String hostPort = decoded.substring(at + 1);
            int colon = hostPort.lastIndexOf(':');
            host = hostPort.substring(0, colon);
            port = Integer.parseInt(hostPort.substring(colon + 1));
        } else if (!userInfo.contains(":")) {
            // SIP002: userinfo is base64(method:password)
            userInfo = decodeBase64(userInfo);
        }
        int colon = userInfo.indexOf(':');
        if (colon <= 0 || host == null || port <= 0) throw new IllegalArgumentException("ss 節點缺少 method/password/主機");
        return new JSONObject()
                .put("type", "shadowsocks")
                .put("tag", tag)
                .put("server", host)
                .put("server_port", port)
                .put("method", userInfo.substring(0, colon))
                .put("password", userInfo.substring(colon + 1));
    }

    /**
     * hysteria2:// / hy2:// in the common share format:
     * hy2://auth@host:port[,hop-ports]/?sni=&insecure=&obfs=salamander&obfs-password=&alpn=&pinSHA256=&mport=&upmbps=&downmbps=
     * Missing obfs on an obfuscated server looks exactly like a dead server
     * (handshakes silently time out), so every common parameter is honored.
     */
    static JSONObject hy2(String raw, String tag) throws Exception {
        String rest = raw.substring(raw.indexOf("://") + 3);
        int hashAt = rest.indexOf('#');
        if (hashAt >= 0) rest = rest.substring(0, hashAt);
        String queryPart = "";
        int q = rest.indexOf('?');
        if (q >= 0) { queryPart = rest.substring(q + 1); rest = rest.substring(0, q); }
        if (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        int at = rest.lastIndexOf('@');
        // Userinfo uses URI escaping. Only form fields interpret a literal '+' as a space.
        String auth = at >= 0 ? rest.substring(0, at) : "";
        String password = URLDecoder.decode(auth.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        String hostPort = at >= 0 ? rest.substring(at + 1) : rest;
        String host;
        String ports;
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            if (close < 0 || (close + 1 < hostPort.length() && hostPort.charAt(close + 1) != ':')) {
                throw new IllegalArgumentException("HY2 IPv6 位址格式錯誤");
            }
            host = hostPort.substring(1, close);
            ports = hostPort.length() > close + 1 ? hostPort.substring(close + 2) : "443";
        } else {
            int colon = hostPort.indexOf(':');
            host = colon >= 0 ? hostPort.substring(0, colon) : hostPort;
            ports = colon >= 0 ? hostPort.substring(colon + 1) : "443";
        }
        if (host.isEmpty()) throw new IllegalArgumentException("節點缺少主機");
        Map<String, String> query = query(queryPart);

        JSONObject out = new JSONObject().put("type", "hysteria2").put("tag", tag).put("server", host).put("password", password);
        String hop = query.getOrDefault("mport", "").trim();
        boolean inlineHopping = ports.contains(",") || ports.contains("-");
        if (!inlineHopping) {
            int port = hysteriaPort(ports.trim());
            if (hop.isEmpty()) out.put("server_port", port);
        }
        if (inlineHopping || !hop.isEmpty()) {
            // The core ignores server_port when hopping. Include every inline endpoint.
            Set<String> ranges = new LinkedHashSet<>();
            if (inlineHopping) addHysteriaPorts(ranges, ports);
            if (!hop.isEmpty()) addHysteriaPorts(ranges, hop);
            out.put("server_ports", new JSONArray(ranges));
            String interval = query.get("hop-interval");
            if (interval != null) out.put("hop_interval", interval.matches("\\d+") ? interval + "s" : interval);
        }

        String obfs = query.get("obfs");
        if (obfs != null && !obfs.isEmpty() && !"none".equalsIgnoreCase(obfs)) {
            out.put("obfs", new JSONObject().put("type", obfs.toLowerCase(Locale.ROOT))
                    .put("password", query.getOrDefault("obfs-password", query.getOrDefault("obfs_password", ""))));
        }
        if (query.containsKey("upmbps")) out.put("up_mbps", Integer.parseInt(query.get("upmbps").replaceAll("[^0-9]", "")));
        if (query.containsKey("downmbps")) out.put("down_mbps", Integer.parseInt(query.get("downmbps").replaceAll("[^0-9]", "")));

        JSONObject tls = new JSONObject().put("enabled", true)
                .put("server_name", query.getOrDefault("sni", query.getOrDefault("peer", host)));
        if (truthy(query.get("insecure")) || truthy(query.get("allowInsecure")) || truthy(query.get("skip-cert-verify"))) {
            tls.put("insecure", true);
        }
        String authority = query.get("ca");
        if (authority != null && !authority.isEmpty()) {
            if (authority.length() > 32768) throw new IllegalArgumentException("節點憑證過大");
            byte[] pem = Base64.getDecoder().decode(authority);
            if (java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificates(new java.io.ByteArrayInputStream(pem)).isEmpty())
                throw new IllegalArgumentException("節點憑證無效");
            tls.put("certificate", new String(pem, StandardCharsets.UTF_8));
            tls.put("insecure", false);
        }
        if (query.containsKey("alpn")) tls.put("alpn", csv(query.get("alpn")));
        String pin = query.getOrDefault("pinSHA256", query.get("pinsha256"));
        if (pin != null && !pin.isEmpty()) throw new UnsupportedCertificatePin();
        out.put("tls", tls);
        return out;
    }

    // HY2 pins the whole certificate. This libbox only supports public-key pins.
    private static final class UnsupportedCertificatePin extends IllegalArgumentException {
        UnsupportedCertificatePin() {
            super("目前核心無法驗證 HY2 pinSHA256 的整張憑證指紋");
        }
    }

    private static int hysteriaPort(String value) {
        if (!value.matches("[0-9]{1,5}")) throw new IllegalArgumentException("HY2 埠號格式錯誤");
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("HY2 埠號超出範圍");
        return port;
    }

    private static void addHysteriaPorts(Set<String> ranges, String list) {
        for (String item : list.split(",", -1)) {
            String[] bounds = item.trim().split("-", 2);
            int first = hysteriaPort(bounds[0]);
            int last = bounds.length == 1 ? first : hysteriaPort(bounds[1]);
            if (first > last) throw new IllegalArgumentException("HY2 跳埠範圍顛倒");
            ranges.add(first + ":" + last);
        }
    }

    private static boolean truthy(String value) {
        return "1".equals(value) || "true".equalsIgnoreCase(value);
    }

    /** Parameter names (never values) a node uses, for diagnosing unsupported options. */
    static String parameterNames(ProxyProfile profile) {
        if (profile.type == ProxyProfile.Type.WIREGUARD) return "";
        String raw = profile.rawConfig;
        int q = raw.indexOf('?');
        if (q < 0) return "";
        String query = raw.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        StringBuilder names = new StringBuilder();
        for (String pair : query.split("&")) {
            String name = pair.split("=", 2)[0];
            if (name.isEmpty()) continue;
            if (names.length() > 0) names.append(',');
            names.append(name);
        }
        return names.toString();
    }

    private static JSONObject wireguard(String raw, String tag) throws JSONException {
        String via = WarpConfig.via(raw);
        Map<String, String> values = WarpConfig.read(raw, via != null);
        String endpoint = values.get("peer.endpoint");
        String publicKey = values.get("peer.publickey");
        String privateKey = values.get("interface.privatekey");
        String address = values.get("interface.address");
        if (endpoint == null || publicKey == null || privateKey == null || address == null) {
            throw new IllegalArgumentException("WireGuard 缺少 Endpoint/PublicKey/PrivateKey/Address");
        }
        String host;
        String port;
        if (endpoint.startsWith("[")) {
            host = endpoint.substring(1, endpoint.indexOf(']'));
            port = endpoint.substring(endpoint.indexOf(']') + 2);
        } else {
            host = endpoint.substring(0, endpoint.lastIndexOf(':'));
            port = endpoint.substring(endpoint.lastIndexOf(':') + 1);
        }
        JSONObject peer = new JSONObject()
                .put("address", host)
                .put("port", Integer.parseInt(port))
                .put("public_key", publicKey)
                .put("allowed_ips", csv(values.getOrDefault("peer.allowedips", "0.0.0.0/0, ::/0")));
        String reserved = values.getOrDefault("peer.reserved", values.get("interface.reserved"));
        if (reserved != null && !reserved.isEmpty()) peer.put("reserved", WarpConfig.reserved(reserved));
        String preSharedKey = values.get("peer.presharedkey");
        if (preSharedKey != null && !preSharedKey.isEmpty()) peer.put("pre_shared_key", preSharedKey);
        String keepalive = values.get("peer.persistentkeepalive");
        if (keepalive != null && !keepalive.isEmpty()) peer.put("persistent_keepalive_interval", Integer.parseInt(keepalive));
        JSONObject out = new JSONObject()
                .put("type", "wireguard")
                .put("tag", tag)
                .put("address", csv(address))
                .put("private_key", privateKey)
                .put("peers", new JSONArray().put(peer));
        if (via != null && !WarpConfig.DIRECT.equals(via)) out.put("detour", nodeTag(via));
        String mtu = values.get("interface.mtu");
        if (mtu != null && !mtu.isEmpty()) out.put("mtu", Integer.parseInt(mtu));
        return out;
    }

    private static JSONArray csv(String value) {
        JSONArray result = new JSONArray();
        for (String item : value.split(",")) {
            if (!item.trim().isEmpty()) result.put(item.trim());
        }
        return result;
    }

    private static String requireHost(URI uri) {
        if (uri.getHost() == null || uri.getHost().isEmpty()) throw new IllegalArgumentException("節點缺少主機");
        return uri.getHost();
    }

    private static int requirePort(URI uri) {
        if (uri.getPort() <= 0) throw new IllegalArgumentException("節點缺少埠號");
        return uri.getPort();
    }

    private static Map<String, String> query(String raw) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null) return result;
        for (String pair : raw.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2) {
                result.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8.name()),
                        URLDecoder.decode(parts[1], StandardCharsets.UTF_8.name()));
            }
        }
        return result;
    }

    private static String decodeBase64(String value) {
        String clean = value.trim().replace('+', '-').replace('/', '_').replace("=", "");
        String padded = clean + "=".repeat((4 - clean.length() % 4) % 4);
        return new String(Base64.getUrlDecoder().decode(padded), StandardCharsets.UTF_8);
    }
}
