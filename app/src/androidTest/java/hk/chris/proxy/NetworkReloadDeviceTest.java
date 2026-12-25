package hk.chris.proxy;

import android.content.Context;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.OverrideOptions;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Run on a device with a stable physical network. No system VPN or saved profiles required. */
@RunWith(AndroidJUnit4.class)
public final class NetworkReloadDeviceTest {
    @Test public void replacementListenerReceivesCurrentInterfaceImmediately() throws Exception {
        LibboxPlatform platform = new LibboxPlatform(ApplicationProvider.getApplicationContext(), null);
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<String> initial = new AtomicReference<>();
        InterfaceUpdateListener first = (name, index, expensive, constrained) -> {
            if (index > 0 && !name.isEmpty()) {
                initial.set(name + "/" + index);
                ready.countDown();
            }
        };
        try {
            platform.startDefaultInterfaceMonitor(first);
            assertTrue("Physical interface did not become available", ready.await(8, TimeUnit.SECONDS));
            for (int i = 0; i < 3; i++) {
                AtomicReference<String> next = new AtomicReference<>();
                platform.startDefaultInterfaceMonitor((name, index, expensive, constrained) ->
                        next.set(name + "/" + index));
                assertEquals(initial.get(), next.get());
                platform.closeDefaultInterfaceMonitor(first);
                assertTrue(platform.hasNetwork());
            }
        } finally {
            platform.closeTun();
        }
    }

    @Test public void directRequestSurvivesReloadIntoSelectedAppMode() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        LibboxRuntime.ensureSetup(context);
        LibboxPlatform platform = new LibboxPlatform(context, null);
        ProxyProfile node = ProxyProfileParser.parse("hy2://demo@node.example:443#Test");
        InetAddress local = InetAddress.getByName("127.0.0.1");
        synchronized (LibboxRuntime.SOCKET_OWNER) {
            try (ServerSocket origin = new ServerSocket(0, 4, local)) {
                origin.setSoTimeout(5000);
                int port;
                try (ServerSocket free = new ServerSocket(0, 1, local)) { port = free.getLocalPort(); }
                CommandServer core = new CommandServer(new ProxyCommandHandler(context, () -> {}, () -> {}), platform);
                core.start();
                try {
                    for (Routing.Mode mode : new Routing.Mode[]{Routing.Mode.DIRECT, Routing.Mode.RULE, Routing.Mode.DIRECT}) {
                        JSONObject box = new JSONObject(SingBoxConfig.build(Collections.singletonList(node), node,
                                Policy.defaults(), Routing.defaults().withMode(mode), Collections.emptyMap(),
                                Collections.singletonMap("com.example.chat", new AppRoute(AppRoute.Path.PROXY,
                                        AppRoute.Family.BOTH))));
                        // Keep production auto-detection. Substitute only the TUN with a loopback client.
                        box.put("inbounds", new JSONArray().put(new JSONObject().put("type", "http")
                                .put("listen", "127.0.0.1").put("listen_port", port)));
                        core.startOrReloadService(box.toString(), new OverrideOptions());
                        try (Socket client = new Socket(local, port)) {
                            client.setSoTimeout(5000);
                            String dest = "127.0.0.1:" + origin.getLocalPort();
                            String request = "GET http://" + dest + "/reload HTTP/1.1\r\nHost: " + dest
                                    + "\r\nConnection: close\r\n\r\n";
                            client.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                            try (Socket received = origin.accept()) {
                                received.setSoTimeout(5000);
                                BufferedReader reader = new BufferedReader(new InputStreamReader(received.getInputStream(),
                                        StandardCharsets.US_ASCII));
                                assertTrue(reader.readLine().contains("/reload"));
                                received.getOutputStream().write(("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
                                        .getBytes(StandardCharsets.US_ASCII));
                                assertTrue(new BufferedReader(new InputStreamReader(client.getInputStream(),
                                        StandardCharsets.US_ASCII)).readLine().contains("204"));
                            }
                        }
                    }
                } finally {
                    try { core.closeService(); } finally { core.close(); }
                }
            } finally {
                platform.closeTun();
            }
        }
    }
}
