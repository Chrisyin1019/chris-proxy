package hk.chris.proxy;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import static org.junit.Assert.*;

public class WarpUpstreamTest {
    @Test public void registrationUsesOnlyTheChosenFirstHop() throws Exception {
        ProxyProfile a = ProxyProfileParser.parse("hy2://demo@first.example:443/#A");
        ProxyProfile b = ProxyProfileParser.parse("hy2://demo@second.example:443/#B");
        ProxyProfile chosen = WarpUpstream.find(Arrays.asList(a, b), b.id());
        JSONObject box = new JSONObject(WarpUpstream.config(chosen, 45678));
        JSONArray out = box.getJSONArray("outbounds");
        assertEquals(1, out.length());
        assertEquals("second.example", out.getJSONObject(0).getString("server"));
        JSONObject in = box.getJSONArray("inbounds").getJSONObject(0);
        assertEquals("127.0.0.1", in.getString("listen"));
        assertEquals(45678, in.getInt("listen_port"));
        JSONArray rules = box.getJSONObject("route").getJSONArray("rules");
        assertEquals(SingBoxConfig.nodeTag(b.id()), rules.getJSONObject(0).getString("outbound"));
        assertEquals(WarpRegistration.HOST, rules.getJSONObject(0).getString("domain"));
        assertEquals(443, rules.getJSONObject(0).getInt("port"));
        assertEquals("reject", rules.getJSONObject(1).getString("action"));
        assertThrows(IOException.class, () -> WarpUpstream.find(Arrays.asList(a), b.id()));
    }
}
