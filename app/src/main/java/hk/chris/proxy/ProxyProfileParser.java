package hk.chris.proxy;

import java.util.ArrayList;
import java.util.List;

public final class ProxyProfileParser {
    private ProxyProfileParser() {}

    public static ProxyProfile parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("代理內容不可為空");
        String normalized = raw.trim();
        if (normalized.startsWith("[Interface]\r\n# ChrisProxy-WARP ")) {
            normalized = normalized.replace("\r\n", "\n");
        }
        ProxyProfile.Type type = ProxyProfile.detect(normalized);
        String label = type.name();
        int hash = normalized.indexOf('#');
        if (WarpConfig.via(normalized) != null) {
            label = "Cloudflare WARP";
            hash = normalized.lastIndexOf("\n#");
            if (hash >= 0) hash++;
        }
        if (hash >= 0 && hash + 1 < normalized.length()) {
            String fragment = normalized.substring(hash + 1).trim();
            if (!fragment.isEmpty() && !fragment.contains("\n")) label = decodeLabel(fragment);
        }
        return new ProxyProfile(type, label, normalized);
    }

    /** Subscription links percent-encode names (e.g. #%E6%97%A5%E6%9C%AC); show them readable. */
    static String decodeLabel(String fragment) {
        if (!fragment.contains("%")) return fragment;
        try {
            return java.net.URLDecoder.decode(fragment.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return fragment;
        }
    }

    public static List<ProxyProfile> parseMany(String raw) {
        ArrayList<ProxyProfile> result = new ArrayList<>();
        if (raw == null) return result;
        StringBuilder wireguard = new StringBuilder();
        for (String line : raw.split("(?<=\\n)", -1)) {
            String value = line.trim();
            boolean uri = value.matches("(?i)(vless|ss|hy2|hysteria2|wg)://.*");
            boolean section = value.equalsIgnoreCase("[Interface]");
            if ((uri || section) && wireguard.length() > 0) {
                result.add(parse(wireguard.toString()));
                wireguard.setLength(0);
            }
            if (uri) result.add(parse(value));
            else if (section || wireguard.length() > 0) wireguard.append(line);
        }
        if (wireguard.length() > 0) result.add(parse(wireguard.toString()));
        if (result.isEmpty()) result.add(parse(raw));
        return result;
    }
}
