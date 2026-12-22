package hk.chris.proxy;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.util.List;

import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.OverrideOptions;

/** A short-lived HTTP CONNECT route for registration, independent of the live VPN. */
final class WarpUpstream {
    private WarpUpstream() {}

    static ProxyProfile find(List<ProxyProfile> profiles, String via) throws IOException {
        for (ProxyProfile node : profiles) {
            if (node.type != ProxyProfile.Type.WIREGUARD && node.id().equals(via)) return node;
        }
        throw new IOException("指定的前置代理已不存在");
    }

    static String config(ProxyProfile node, int port) throws JSONException {
        String tag = SingBoxConfig.nodeTag(node.id());
        JSONObject inbound = new JSONObject().put("type", "http")
                .put("listen", "127.0.0.1").put("listen_port", port);
        JSONObject allow = new JSONObject().put("domain", WarpRegistration.HOST)
                .put("port", 443).put("network", "tcp").put("action", "route").put("outbound", tag);
        JSONArray rules = new JSONArray().put(allow).put(new JSONObject().put("action", "reject"));
        return new JSONObject()
                .put("log", new JSONObject().put("disabled", true))
                .put("inbounds", new JSONArray().put(inbound))
                .put("outbounds", new JSONArray().put(SingBoxConfig.outbound(node, tag)))
                .put("dns", new JSONObject().put("servers", new JSONArray().put(
                        new JSONObject().put("type", "local").put("tag", "local"))))
                .put("route", new JSONObject().put("default_domain_resolver", "local")
                        .put("auto_detect_interface", true).put("rules", rules).put("final", tag))
                .toString();
    }

    static String register(Context app, String via) throws Exception {
        if (WarpConfig.DIRECT.equals(via)) return WarpRegistration.register(via, Proxy.NO_PROXY);
        ProxyProfile node = find(ProxyProfileStore.readProfiles(app), via);
        LibboxRuntime.ensureSetup(app);
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        LibboxPlatform platform = new LibboxPlatform(app, null);
        CommandServer server = new CommandServer(new ProxyCommandHandler(app, () -> {}, () -> {}), platform);
        try {
            // start() would claim the VPN's command socket. Only start the data plane.
            int port;
            try (ServerSocket free = new ServerSocket(0, 1, loopback)) {
                port = free.getLocalPort();
            }
            server.startOrReloadService(config(node, port), new OverrideOptions());
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(loopback, port));
            return WarpRegistration.register(via, proxy);
        } finally {
            try { server.closeService(); } catch (Exception ignored) {}
            server.close();
            platform.closeTun();
        }
    }
}
