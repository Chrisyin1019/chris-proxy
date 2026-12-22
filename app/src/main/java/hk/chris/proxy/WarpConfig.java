package hk.chris.proxy;

import org.json.JSONArray;

import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** WARP uses an ordinary WireGuard peer. The optional first hop is a local node ID. */
final class WarpConfig {
    private static final String PREFIX = "[Interface]\n# ChrisProxy-WARP ";
    static final String DIRECT = "direct";

    private WarpConfig() {}

    static String via(String raw) {
        if (!raw.startsWith(PREFIX)) return null;
        int end = raw.indexOf('\n', PREFIX.length());
        return end < 0 ? "" : raw.substring(PREFIX.length(), end);
    }

    static String withVia(String raw, String via) {
        if (!via.equals(DIRECT) && !via.matches("[0-9a-f]{12}")) {
            throw new IllegalArgumentException("WARP 前置節點無效");
        }
        int start = raw.startsWith(PREFIX) ? PREFIX.length() : 0;
        int newline = raw.indexOf('\n', start);
        if (newline < 0) throw new IllegalArgumentException("WARP 設定不完整");
        return PREFIX + via + raw.substring(newline);
    }

    static void validateLinks(List<ProxyProfile> profiles) {
        Set<String> required = new HashSet<>();
        for (ProxyProfile profile : profiles) {
            String via = via(profile.rawConfig);
            if (via != null && !DIRECT.equals(via)) required.add(via);
        }
        if (required.isEmpty()) return;
        for (ProxyProfile p : profiles) {
            if (p.type != ProxyProfile.Type.WIREGUARD) required.remove(p.id());
        }
        if (!required.isEmpty()) {
            throw new IllegalStateException("WARP 需要指定的前置節點，請先變更前置代理或一併匯入");
        }
    }

    static JSONArray reserved(String value) {
        String text = value.trim();
        JSONArray bytes = new JSONArray();
        if (text.startsWith("[") && text.endsWith("]")) text = text.substring(1, text.length() - 1).trim();
        if (text.matches("[A-Za-z0-9+/]{4}")) {
            for (byte b : Base64.getDecoder().decode(text)) bytes.put(b & 255);
            return bytes;
        }
        String[] parts = text.split("\\s*,\\s*", -1);
        if (parts.length == 3) {
            for (String part : parts) {
                if (!part.matches("[0-9]{1,3}") || Integer.parseInt(part) > 255) break;
                bytes.put(Integer.parseInt(part));
            }
            if (bytes.length() == 3) return bytes;
        }
        throw new IllegalArgumentException("Reserved 請填 3 個 0–255 數字，以逗號分隔，或填 4 碼 Base64");
    }

    /** Read wg-quick profiles, including separate IPv4 and IPv6 Address lines. */
    static Map<String, String> read(String raw, boolean singlePeer) {
        Map<String, String> values = new HashMap<>();
        String section = "";
        int interfaces = 0;
        int peers = 0;
        for (String line : raw.split("\\R")) {
            String item = line.split("#", 2)[0].trim();
            if (item.startsWith("[") && item.endsWith("]")) {
                section = item.substring(1, item.length() - 1).toLowerCase(Locale.ROOT);
                if (section.equals("interface")) interfaces++;
                if (section.equals("peer")) peers++;
            } else if (item.contains("=")) {
                String[] parts = item.split("=", 2);
                String key = section + "." + parts[0].trim().toLowerCase(Locale.ROOT);
                String value = parts[1].trim();
                if (key.equals("interface.address") || key.equals("peer.allowedips")) {
                    values.merge(key, value, (a, b) -> a + ", " + b);
                } else {
                    values.put(key, value);
                }
            }
        }
        if (singlePeer && (interfaces != 1 || peers != 1)) {
            throw new IllegalArgumentException("請貼上一組含 [Interface] 及 [Peer] 的 WARP 設定");
        }
        return values;
    }

    static Map<String, String> fields(String raw) {
        Map<String, String> values = read(raw, true);
        Map<String, String> fields = new HashMap<>();
        String endpoint = values.getOrDefault("peer.endpoint", "");
        int split = endpoint.lastIndexOf(':');
        if (split <= 0) throw new IllegalArgumentException("請檢查 WARP Endpoint 與連接埠");
        fields.put("host", endpoint.substring(0, split));
        fields.put("port", endpoint.substring(split + 1));
        fields.put("private", values.getOrDefault("interface.privatekey", ""));
        fields.put("public", values.getOrDefault("peer.publickey", ""));
        fields.put("address", values.getOrDefault("interface.address", ""));
        fields.put("mtu", values.getOrDefault("interface.mtu", "1280"));
        fields.put("allowed", values.getOrDefault("peer.allowedips", "0.0.0.0/0, ::/0"));
        fields.put("reserved", values.getOrDefault("peer.reserved", values.getOrDefault("interface.reserved", "")));
        fields.put("psk", values.getOrDefault("peer.presharedkey", ""));
        fields.put("keepalive", values.getOrDefault("peer.persistentkeepalive", ""));
        return fields;
    }
}
