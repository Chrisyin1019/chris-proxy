package hk.chris.proxy;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;

/** Consumer WARP registration. Send only the public half of a fresh X25519 pair. */
final class WarpRegistration {
    static final String HOST = "api.cloudflareclient.com";
    private static final String URL_REG = "https://" + HOST + "/v0a4005/reg";

    private WarpRegistration() {}

    static String register(String via, Proxy proxy) throws IOException, GeneralSecurityException, JSONException {
        KeyPair pair = KeyPairGenerator.getInstance("XDH").generateKeyPair();
        String privateKey = wireGuardKey(pair.getPrivate().getEncoded(), true);
        String publicKey = wireGuardKey(pair.getPublic().getEncoded(), false);
        byte[] body = request(publicKey).toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection connection = (HttpsURLConnection) new URL(URL_REG).openConnection(proxy);
        connection.setRequestMethod("POST");
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("User-Agent", "ChrisProxy/Android");
        connection.setRequestProperty("CF-Client-Version", "a-6.30-3596");
        connection.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) throw new Rejected(code);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream response = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int n;
                while ((n = input.read(buffer)) != -1) {
                    if (response.size() + n > 65536) throw new IOException();
                    response.write(buffer, 0, n);
                }
                JSONObject identity = new JSONObject(response.toString("UTF-8"));
                if (!publicKey.equals(identity.optString("key", publicKey))) throw new IOException();
                return profile(identity, privateKey, via);
            }
        } finally {
            connection.disconnect();
        }
    }

    static final class Rejected extends IOException {
        final int status;
        Rejected(int status) { this.status = status; }
    }

    static JSONObject request(String publicKey) throws JSONException {
        return new JSONObject().put("key", publicKey).put("type", "Android")
                .put("model", "Android").put("locale", Locale.getDefault().toString())
                .put("tos", Instant.now().toString()).put("warp_enabled", true)
                .put("install_id", "").put("fcm_token", "");
    }

    // RFC 8410 X25519 PKCS#8 / SubjectPublicKeyInfo. Reject other XDH algorithms.
    static String wireGuardKey(byte[] encoded, boolean secret) throws GeneralSecurityException {
        byte[] prefix = Base64.getDecoder().decode(secret ? "MC4CAQAwBQYDK2VuBCIEIA==" : "MCowBQYDK2VuAyEA");
        if (encoded == null || encoded.length != prefix.length + 32
                || !Arrays.equals(prefix, Arrays.copyOf(encoded, prefix.length))) {
            throw new GeneralSecurityException();
        }
        byte[] raw = Arrays.copyOfRange(encoded, prefix.length, encoded.length);
        if (secret) {
            raw[0] &= 248;
            raw[31] = (byte) ((raw[31] & 127) | 64);
        }
        return Base64.getEncoder().encodeToString(raw);
    }

    static String profile(JSONObject identity, String privateKey, String via) throws JSONException {
        JSONObject config = identity.getJSONObject("config");
        JSONObject addresses = config.getJSONObject("interface").getJSONObject("addresses");
        JSONObject peer = config.getJSONArray("peers").getJSONObject(0);
        String v4 = addresses.getString("v4");
        String v6 = addresses.optString("v6", "");
        if (!v4.matches("[0-9.]+") || !v6.matches("[a-fA-F0-9:]*")) {
            throw new JSONException("無效的 WARP 位址");
        }
        Map<String, String> fields = new HashMap<>();
        fields.put("name", "Cloudflare WARP");
        fields.put("host", "engage.cloudflareclient.com");
        fields.put("port", "2408");
        fields.put("private", privateKey);
        fields.put("public", peer.getString("public_key"));
        fields.put("address", v4 + "/32" + (v6.isEmpty() ? "" : ", " + v6 + "/128"));
        fields.put("allowed", v6.isEmpty() ? "0.0.0.0/0" : "0.0.0.0/0, ::/0");
        fields.put("mtu", "1280");
        fields.put("reserved", config.getString("client_id"));
        fields.put("via", via);
        return ManualNodeConfig.build(ProxyProfile.Type.WIREGUARD, fields);
    }
}
