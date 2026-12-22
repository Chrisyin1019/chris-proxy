package hk.chris.proxy;

import java.net.IDN;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/** Builds the same share formats used by paste, encrypted storage and export. */
final class ManualNodeConfig {
    private ManualNodeConfig() {}

    static String build(ProxyProfile.Type type, Map<String, String> fields) {
        for (String value : fields.values()) {
            if (value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("欄位內不能包含換行或控制字元");
        }
        String host = host(required(fields, "host", "伺服器"));
        int port = number(required(fields, "port", "連接埠"), 1, 65535, "連接埠");
        String endpoint = host + ":" + port;
        String name = fields.getOrDefault("name", "").trim();
        String label = name.isEmpty() ? "" : "#" + encode(name);
        switch (type) {
            case VLESS:
                String uuid = required(fields, "uuid", "UUID");
                try {
                    if (!UUID.fromString(uuid).toString().equalsIgnoreCase(uuid)) throw new IllegalArgumentException();
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("請輸入完整的 UUID");
                }
                String security = fields.getOrDefault("security", "tls");
                String network = fields.getOrDefault("type", "tcp");
                StringBuilder vless = new StringBuilder("vless://").append(uuid).append('@').append(endpoint)
                        .append("?security=").append(security).append("&type=").append(network);
                if (!security.equals("none")) {
                    append(vless, fields, "sni", "fp");
                    if (security.equals("tls")) append(vless, fields, "insecure");
                    if (network.equals("tcp")) append(vless, fields, "flow");
                    if (security.equals("reality")) {
                        String publicKey = required(fields, "pbk", "REALITY 公鑰");
                        checkKey(publicKey, true, 32, "REALITY 公鑰");
                        if (fields.getOrDefault("fp", "").isEmpty()) vless.append("&fp=chrome");
                        if (!fields.getOrDefault("sid", "").matches("(?i)([0-9a-f]{2}){0,8}")) {
                            throw new IllegalArgumentException("Short ID 須為最多 16 位的偶數長度十六進位值");
                        }
                        append(vless, fields, "pbk", "sid");
                    }
                }
                if (network.equals("ws")) append(vless, fields, "path", "hostHeader");
                if (network.equals("grpc")) append(vless, fields, "serviceName");
                return vless + label;
            case SHADOWSOCKS:
                String method = required(fields, "method", "加密方式");
                String password = secret(fields, "password", "密碼");
                if (method.startsWith("2022-")) {
                    for (String key : password.split(":", -1)) {
                        checkKey(key, false, method.contains("aes-128") ? 16 : 32, "SS 2022 密鑰");
                    }
                }
                String credentials = method + ":" + password;
                return "ss://" + Base64.getUrlEncoder().withoutPadding().encodeToString(
                        credentials.getBytes(StandardCharsets.UTF_8)) + "@" + endpoint + label;
            case HY2:
                StringBuilder hy2 = new StringBuilder("hy2://").append(encode(secret(fields, "password", "密碼")))
                        .append('@').append(endpoint).append('/');
                append(hy2, fields, "sni", "alpn", "insecure");
                if (!fields.getOrDefault("obfs-password", "").isEmpty()) {
                    hy2.append(hy2.indexOf("?") < 0 ? '?' : '&').append("obfs=salamander");
                    append(hy2, fields, "obfs-password");
                }
                return hy2 + label;
            case WIREGUARD:
                String privateKey = required(fields, "private", "本機私鑰");
                String peerKey = required(fields, "public", "對端公鑰");
                checkKey(privateKey, false, 32, "本機私鑰");
                checkKey(peerKey, false, 32, "對端公鑰");
                String address = cidrs(required(fields, "address", "本機介面位址"), "本機介面位址");
                StringBuilder wg = new StringBuilder("[Interface]\nPrivateKey = ").append(privateKey)
                        .append("\nAddress = ").append(address);
                String mtu = fields.getOrDefault("mtu", "").trim();
                if (!mtu.isEmpty()) wg.append("\nMTU = ").append(number(mtu, 1280, 65535, "MTU"));
                wg.append("\n\n[Peer]\nPublicKey = ").append(peerKey)
                        .append("\nEndpoint = ").append(endpoint);
                String allowed = fields.getOrDefault("allowed", "").trim();
                if (!allowed.isEmpty()) wg.append("\nAllowedIPs = ").append(cidrs(allowed, "Allowed IPs"));
                String psk = fields.getOrDefault("psk", "").trim();
                if (!psk.isEmpty()) {
                    checkKey(psk, false, 32, "預共享金鑰");
                    wg.append("\nPresharedKey = ").append(psk);
                }
                String keepalive = fields.getOrDefault("keepalive", "").trim();
                if (!keepalive.isEmpty()) wg.append("\nPersistentKeepalive = ").append(number(keepalive, 0, 65535, "Keepalive"));
                String reserved = fields.getOrDefault("reserved", "").trim();
                if (!reserved.isEmpty()) {
                    String bytes = WarpConfig.reserved(reserved).toString();
                    wg.append("\nReserved = ").append(bytes, 1, bytes.length() - 1);
                }
                if (!label.isEmpty()) wg.append('\n').append(label);
                return fields.containsKey("via") ? WarpConfig.withVia(wg.toString(), fields.get("via")) : wg.toString();
            default: throw new IllegalArgumentException("未支援的協議");
        }
    }

    private static String host(String value) {
        try {
            if (value.contains(":")) {
                String literal = value.startsWith("[") ? value : "[" + value + "]";
                if (literal.contains("%") || !literal.equals(URI.create("https://" + literal).getHost())) {
                    throw new IllegalArgumentException();
                }
                return literal;
            }
            return IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("伺服器請填網域或 IP 位址");
        }
    }

    private static String cidrs(String value, String label) {
        for (String item : value.split(",", -1)) {
            String[] parts = item.trim().split("/", -1);
            if (parts.length != 2) throw new IllegalArgumentException(label + " 請填 IP/前綴長度");
            String ip = parts[0];
            if (ip.contains(":")) {
                if (!ip.matches("[a-fA-F0-9:.]+")) throw new IllegalArgumentException(label + " 的 IPv6 格式錯誤");
                host(ip);
            } else {
                String[] octets = ip.split("\\.", -1);
                if (octets.length != 4) throw new IllegalArgumentException(label + " 的 IPv4 格式錯誤");
                for (String octet : octets) number(octet, 0, 255, label);
            }
            number(parts[1], 0, ip.contains(":") ? 128 : 32, label);
        }
        return value;
    }

    private static int number(String value, int min, int max, String label) {
        try {
            int n = Integer.parseInt(value);
            if (value.matches("[0-9]+") && n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException(label + " 須為 " + min + " 至 " + max + " 的整數");
    }

    private static void checkKey(String value, boolean urlSafe, int size, String label) {
        try {
            if ((urlSafe ? Base64.getUrlDecoder() : Base64.getDecoder()).decode(value).length == size) return;
        } catch (IllegalArgumentException ignored) {}
        throw new IllegalArgumentException(label + " 格式錯誤，請檢查完整金鑰");
    }

    private static String secret(Map<String, String> fields, String key, String label) {
        String value = fields.getOrDefault(key, "");
        if (value.isEmpty()) throw new IllegalArgumentException("請填寫" + label);
        return value;
    }

    private static String required(Map<String, String> fields, String key, String label) {
        String value = fields.getOrDefault(key, "").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("請填寫" + label);
        return value;
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static void append(StringBuilder uri, Map<String, String> fields, String... keys) {
        for (String key : keys) {
            String value = fields.getOrDefault(key, "");
            if (value.isEmpty()) continue;
            uri.append(uri.indexOf("?") < 0 ? '?' : '&').append(key.equals("hostHeader") ? "host" : key)
                    .append('=').append(encode(value));
        }
    }
}
