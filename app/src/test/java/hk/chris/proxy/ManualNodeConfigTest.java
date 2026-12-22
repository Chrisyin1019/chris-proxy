package hk.chris.proxy;

import org.json.JSONObject;
import org.junit.Test;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public class ManualNodeConfigTest {
    private final Map<String, String> fields = new HashMap<>();
    private final String password = " +p:@/?#密碼 ";
    private final String wgKey = Base64.getEncoder().encodeToString(new byte[32]);

    public ManualNodeConfigTest() {
        fields.put("host", "server.example");
        fields.put("port", "443");
        fields.put("name", "香港 + #1");
        fields.put("password", password);
    }

    private JSONObject outbound(ProxyProfile.Type type) throws Exception {
        String raw = ManualNodeConfig.build(type, fields);
        ProxyProfile profile = ProxyProfileParser.parseMany(raw).get(0);
        assertEquals(type, profile.type);
        assertEquals("香港 + #1", profile.label);
        assertEquals(raw, profile.rawConfig);
        JSONObject config = new JSONObject(SingBoxConfig.buildTestConfig(Collections.singletonList(profile)));
        return config.getJSONArray(type == ProxyProfile.Type.WIREGUARD ? "endpoints" : "outbounds").getJSONObject(0);
    }

    @Test public void shadowsocksPreservesPassword() throws Exception {
        fields.put("method", "aes-256-gcm");
        JSONObject node = outbound(ProxyProfile.Type.SHADOWSOCKS);
        assertEquals("aes-256-gcm", node.getString("method"));
        assertEquals(password, node.getString("password"));
    }

    @Test public void hy2PreservesIpv6AndObfuscation() throws Exception {
        fields.put("host", "2001:db8::3");
        fields.put("sni", "tls.example");
        fields.put("obfs-password", password);
        JSONObject node = outbound(ProxyProfile.Type.HY2);
        assertEquals("2001:db8::3", node.getString("server"));
        assertEquals(password, node.getString("password"));
        assertEquals(password, node.getJSONObject("obfs").getString("password"));
        assertEquals("tls.example", node.getJSONObject("tls").getString("server_name"));
        assertFalse(node.getJSONObject("tls").optBoolean("insecure"));
    }

    @Test public void vlessWebsocketAndReality() throws Exception {
        fields.put("uuid", "11111111-2222-4333-8444-555555555555");
        fields.put("type", "ws");
        fields.put("path", "/demo?x=1&y=2");
        fields.put("hostHeader", "cdn.example");
        JSONObject ws = outbound(ProxyProfile.Type.VLESS).getJSONObject("transport");
        assertEquals("/demo?x=1&y=2", ws.getString("path"));
        assertEquals("cdn.example", ws.getJSONObject("headers").getString("Host"));
        fields.put("type", "tcp");
        fields.put("security", "reality");
        fields.put("pbk", Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
        assertTrue(outbound(ProxyProfile.Type.VLESS).getJSONObject("tls").getJSONObject("reality").getBoolean("enabled"));
    }

    @Test public void wireguardKeepsPeerAddressAndName() throws Exception {
        fields.put("host", "[2001:db8::7]");
        fields.put("address", "10.0.0.2/32, fd00::2/128");
        fields.put("private", wgKey);
        fields.put("public", wgKey);
        fields.put("psk", wgKey);
        JSONObject wg = outbound(ProxyProfile.Type.WIREGUARD);
        assertEquals("fd00::2/128", wg.getJSONArray("address").getString(1));
        JSONObject peer = wg.getJSONArray("peers").getJSONObject(0);
        assertEquals("2001:db8::7", peer.getString("address"));
        assertEquals(wgKey, peer.getString("pre_shared_key"));
    }

    @Test public void invalidEntriesRejectedBeforeStorage() {
        fields.put("port", "65536");
        assertThrows(IllegalArgumentException.class, () -> ManualNodeConfig.build(ProxyProfile.Type.HY2, fields));
        fields.put("port", "443");
        fields.put("password", "first\nsecond");
        assertThrows(IllegalArgumentException.class, () -> ManualNodeConfig.build(ProxyProfile.Type.HY2, fields));
        fields.put("uuid", "1-1-1-1-1");
        fields.remove("password");
        assertThrows(IllegalArgumentException.class, () -> ManualNodeConfig.build(ProxyProfile.Type.VLESS, fields));
    }
}
