package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Collections;

import static org.junit.Assert.*;

public class WarpRegistrationTest {
    @Test public void publicRequestAndPrivateResponseStaySeparate() throws Exception {
        KeyPair pair = KeyPairGenerator.getInstance("XDH").generateKeyPair();
        String privateKey = WarpRegistration.wireGuardKey(pair.getPrivate().getEncoded(), true);
        String publicKey = WarpRegistration.wireGuardKey(pair.getPublic().getEncoded(), false);
        assertEquals(32, Base64.getDecoder().decode(privateKey).length);
        JSONObject request = WarpRegistration.request(publicKey);
        assertEquals(publicKey, request.getString("key"));
        assertFalse(request.toString().contains(privateKey));
        JSONObject peer = new JSONObject().put("public_key", publicKey);
        JSONObject addresses = new JSONObject().put("v4", "172.16.0.2").put("v6", "fd00::1");
        JSONObject config = new JSONObject().put("peers", new JSONArray().put(peer))
                .put("interface", new JSONObject().put("addresses", addresses)).put("client_id", "/wAB");
        JSONObject response = new JSONObject().put("config", config).put("token", "do-not-store");
        String raw = WarpRegistration.profile(response, privateKey, WarpConfig.DIRECT);
        assertFalse(raw.contains("do-not-store"));
        ProxyProfile node = ProxyProfileParser.parse(raw);
        JSONObject ep = new JSONObject(SingBoxConfig.buildTestConfig(Collections.singletonList(node)))
                .getJSONArray("endpoints").getJSONObject(0);
        assertEquals("Cloudflare WARP", node.label);
        assertEquals(privateKey, ep.getString("private_key"));
        assertEquals("[255,0,1]", ep.getJSONArray("peers").getJSONObject(0).getJSONArray("reserved").toString());
        addresses.put("v4", "172.16.0.2\nPostUp = invalid");
        assertThrows(org.json.JSONException.class, () -> WarpRegistration.profile(response, privateKey, WarpConfig.DIRECT));
    }
}
