package hk.chris.proxy;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.core.app.ActivityScenario;
import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.*;
import static org.hamcrest.CoreMatchers.startsWith;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.OverrideOptions;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class AdScopeDeviceTest {
    private static final String HOST = "ads.fixture.test";

    @Test public void settingsRetainsProxyOnlyAfterRecreate() {
        Context app = ApplicationProvider.getApplicationContext();
        Policy original = PolicyStore.load(app);
        try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
            openSettings();
            onView(withContentDescription(startsWith("廣告過濾範圍，"))).perform(scrollTo(), click());
            onView(withText("只過濾代理，直連略過")).perform(click());
            assertEquals(Policy.AdScope.PROXY_ONLY, PolicyStore.load(app).adScope);
            screen.recreate();
            openSettings();
            onView(withContentDescription("廣告過濾範圍，只過濾代理，直連略過"))
                    .perform(scrollTo()).check(matches(isDisplayed()));
        } finally {
            PolicyStore.save(app, original);
        }
    }

    private static void openSettings() {
        onView(withContentDescription("設定")).perform(click());
    }

    private static ServerSocket listener() throws IOException {
        return new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    }

    @Test public void adDomainFollowsSelectedOutbound() throws Exception {
        Context app = ApplicationProvider.getApplicationContext();
        LibboxRuntime.ensureSetup(app);
        try (ServerSocket origin = listener(); ServerSocket upstream = listener()) {
            upstream.setSoTimeout(1200);
            origin.setSoTimeout(8000);
            ProxyProfile node = ProxyProfileParser.parse("ss://YWVzLTI1Ni1nY206c2VjcmV0@127.0.0.1:"
                    + upstream.getLocalPort() + "#fixture");
            int port;
            try (ServerSocket available = listener()) { port = available.getLocalPort(); }
            CommandServer core = new CommandServer(new ProxyCommandHandler(app, () -> {}, () -> {}),
                    new LibboxPlatform(app, null));
            core.start();
            try {
                for (Policy.AdScope scope : Arrays.asList(Policy.AdScope.PROXY_ONLY, Policy.AdScope.OFF)) {
                    Set<String> empty = Collections.emptySet();
                    Policy policy = new Policy(Policy.Mode.CUSTOM, empty, empty, empty,
                            Collections.singleton(HOST), "", scope);
                    Routing routing = new Routing(Routing.Mode.RULE, Collections.singletonList(
                            new RouteRule(RouteRule.Match.PORT, "443", RouteRule.TARGET_PROXY)), RouteRule.TARGET_DIRECT);
                    JSONObject config = new JSONObject(SingBoxConfig.build(Collections.singletonList(node), node, policy, routing));
                    config.put("inbounds", new JSONArray().put(new JSONObject().put("type","http")
                            .put("listen","127.0.0.1").put("listen_port",port)));
                    config.put("dns", new JSONObject().put("servers", new JSONArray().put(new JSONObject()
                            .put("type","hosts").put("tag","fixture").put("predefined", new JSONObject().put(HOST,"127.0.0.1"))))
                            .put("final","fixture"));
                    config.getJSONObject("route").put("default_domain_resolver","fixture")
                            .put("auto_detect_interface", false);
                    core.startOrReloadService(config.toString(), new OverrideOptions());
                    try (Socket client = request(port, origin.getLocalPort());
                         Socket received = origin.accept()) {
                        received.setSoTimeout(4000);
                        assertTrue(new BufferedReader(new InputStreamReader(received.getInputStream())).readLine().contains("/probe"));
                        received.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
                        assertTrue(new BufferedReader(new InputStreamReader(client.getInputStream())).readLine().contains("200"));
                    }
                    try (Socket client = request(port,443)) {
                        if (scope == Policy.AdScope.OFF) {
                            try (Socket reached = upstream.accept()) {
                                reached.setSoTimeout(4000);
                                assertTrue(reached.getInputStream().read() >= 0);
                            }
                        } else {
                            try (Socket unwanted = upstream.accept()) { fail("Blocked ad reached proxy"); }
                            catch (SocketTimeoutException expected) { /* no connection to the test node */ }
                            try {
                                String status = new BufferedReader(new InputStreamReader(client.getInputStream())).readLine();
                                assertTrue("Expected rejection: " + status, status == null || status.matches("HTTP/\\S+ [45]\\d\\d.*"));
                            } catch (SocketException reset) { /* connection rejected */ }
                        }
                    }
                }
            } finally {
                try { core.closeService(); } finally { core.close(); }
            }
        }
    }

    private static Socket request(int listenerPort, int destinationPort) throws IOException {
        Socket socket = new Socket("127.0.0.1", listenerPort);
        socket.setSoTimeout(5000);
        String authority = HOST + ":" + destinationPort;
        socket.getOutputStream().write(("GET http://" + authority + "/probe HTTP/1.1\r\nHost: "
                + authority + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        return socket;
    }
}
