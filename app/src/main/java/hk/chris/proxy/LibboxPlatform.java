package hk.chris.proxy;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.Notification;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.RoutePrefix;
import io.nekohasekai.libbox.RoutePrefixIterator;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

final class LibboxPlatform implements PlatformInterface {
    /** App context for everything except the VPN itself. */
    private final Context service;
    /** Null for the test-only engine, which never opens a TUN. */
    private final VpnService vpn;
    private final ConnectivityManager connectivity;
    private volatile ParcelFileDescriptor tun;
    private HandlerThread networkThread;
    private volatile Handler networkHandler;
    private volatile ConnectivityManager.NetworkCallback networkCallback;
    private volatile Network defaultNetwork;
    private volatile InterfaceUpdateListener interfaceListener;
    /** Called when the underlying network changes, so the core re-reads the Wi-Fi SSID. */
    volatile Runnable onNetworkChanged;
    private volatile boolean blocked;
    private volatile boolean wifi;
    private volatile boolean validated;
    private volatile boolean monitorFailed;
    private volatile LinkProperties lastLink;

    boolean hasNetwork() { return !blocked && defaultNetwork != null; }

    boolean validatedNetwork() { return hasNetwork() && validated; }

    // Recover a missing callback after sleep. Never override an explicit blocked state.
    void reconcileMissingNetwork() {
        Handler handler = networkHandler;
        ConnectivityManager.NetworkCallback expected = networkCallback;
        if (handler == null || expected == null) return;
        handler.post(() -> {
            if (expected != networkCallback || defaultNetwork != null || blocked) return;
            try {
                Network active = physicalNetwork();
                if (active == null) return;
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(active);
                LinkProperties properties = connectivity.getLinkProperties(active);
                if (caps == null || properties == null || expected != networkCallback) return;
                expected.onAvailable(active);
                expected.onCapabilitiesChanged(active, caps);
                expected.onLinkPropertiesChanged(active, properties);
            } catch (RuntimeException ignored) {
                AppLogger.log(service, "WARN", "底層網路尚未就緒");
            }
        });
    }
    boolean monitorFailed() { return monitorFailed; }
    String currentSsid() { return wifi && !blocked ? SsidResolver.currentSsid(service) : "<非 Wi-Fi>"; }
    boolean hasTun() {
        ParcelFileDescriptor fd = tun;
        return fd != null && fd.getFileDescriptor().valid();
    }

    private volatile String lastWifiVerdict = "";

    LibboxPlatform(VpnService service) {
        this(service, service);
    }

    LibboxPlatform(Context context, VpnService vpn) {
        this.service = context;
        this.vpn = vpn;
        this.connectivity = context.getSystemService(ConnectivityManager.class);
    }

    @Override
    public int openTun(TunOptions options) throws Exception {
        if (vpn == null) throw new IllegalStateException("test engine has no TUN");
        if (VpnService.prepare(service) != null) throw new IllegalStateException("VPN permission is not prepared");
        VpnService.Builder builder = vpn.new Builder()
                .setSession("Chris Proxy")
                .setMtu(options.getMTU() > 0 ? options.getMTU() : 1500);
        addPrefixes(builder, options.getInet4Address());
        addPrefixes(builder, options.getInet6Address());
        addDns(builder, options.getDNSServerAddress());
        if (options.getAutoRoute()) {
            if (addRoutes(builder, options.getInet4RouteAddress(), false) == 0) {
                builder.addRoute("0.0.0.0", 0);
            }
            if (addRoutes(builder, options.getInet6RouteAddress(), true) == 0) {
                builder.addRoute("::", 0);
            }
            addRoutes(builder, options.getInet4RouteExcludeAddress(), false, true);
            addRoutes(builder, options.getInet6RouteExcludeAddress(), true, true);
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false);
        Network underlying = defaultNetwork;
        if (underlying != null) builder.setUnderlyingNetworks(new Network[]{underlying});
        StringIterator include = options.getIncludePackage();
        if (include != null && include.hasNext()) {
            addAllowed(builder, include, true);
        } else {
            // The app's own latency probes and rule-list downloads go direct,
            // so they measure the real network instead of looping through the tunnel.
            builder.addDisallowedApplication(service.getPackageName());
            VpnExclusions.configure(service, builder);
            addAllowed(builder, options.getExcludePackage(), false);
        }
        ParcelFileDescriptor established = builder.establish();
        if (established == null) throw new IllegalStateException("VPN interface could not be established");
        // Android hands traffic to the new interface at establish(). The service
        // keeps the original even while Go releases and rebuilds its own handles.
        ParcelFileDescriptor working = established;
        if (vpn instanceof ProxyVpnService) {
            ((ProxyVpnService) vpn).keepTunnel(established);
            working = established.dup();
        }
        closeTunDescriptor();
        tun = working;
        AppLogger.log(service, "INFO", "sing-box TUN interface established");
        return working.getFd();
    }

    private void addPrefixes(VpnService.Builder builder, RoutePrefixIterator iterator) {
        while (iterator != null && iterator.hasNext()) {
            RoutePrefix prefix = iterator.next();
            builder.addAddress(prefix.address(), prefix.prefix());
        }
    }

    private int addRoutes(VpnService.Builder builder, RoutePrefixIterator iterator, boolean ipv6) throws Exception {
        return addRoutes(builder, iterator, ipv6, false);
    }

    private int addRoutes(VpnService.Builder builder, RoutePrefixIterator iterator, boolean ipv6, boolean exclude) throws Exception {
        int count = 0;
        while (iterator != null && iterator.hasNext()) {
            RoutePrefix prefix = iterator.next();
            if (exclude && Build.VERSION.SDK_INT >= 33) {
                builder.excludeRoute(new IpPrefix(InetAddress.getByName(prefix.address()), prefix.prefix()));
            }
            else if (!exclude) {
                builder.addRoute(prefix.address(), prefix.prefix());
            }
            count++;
        }
        return count;
    }

    private void addDns(VpnService.Builder builder, StringIterator iterator) {
        while (iterator != null && iterator.hasNext()) builder.addDnsServer(iterator.next());
    }

    private void addAllowed(VpnService.Builder builder, StringIterator iterator, boolean allow) throws Exception {
        while (iterator != null && iterator.hasNext()) {
            if (allow) builder.addAllowedApplication(iterator.next());
            else builder.addDisallowedApplication(iterator.next());
        }
    }

    void closeTun() {
        renewDns("VPN 介面已關閉");
        closeTunDescriptor();
        stopNetworkMonitor();
    }

    private void closeTunDescriptor() {
        if (tun != null) {
            try { tun.close(); } catch (Exception ignored) {}
            tun = null;
        }
    }

    @Override public void autoDetectInterfaceControl(int fd) {
        // Without a VPN (test engine) sockets already use the physical network.
        if (vpn != null && !vpn.protect(fd)) AppLogger.log(service, "WARN", "系統未接受核心連線保護");
    }
    @Override public boolean usePlatformAutoDetectInterfaceControl() { return true; }
    @Override public boolean useProcFS() { return Build.VERSION.SDK_INT < 29; }
    @Override public boolean includeAllNetworks() { return false; }
    @Override public boolean underNetworkExtension() { return false; }
    @Override public boolean usePlatformBridge() { return false; }
    @Override public boolean usePlatformShell() { return false; }
    @Override public String tailscaleHostname() { return ""; }
    @Override public void registerMyInterface(String name) {}
    private volatile DnsSession dns = new DnsSession();
    private volatile java.util.Set<String> filtered = Collections.emptySet();

    // In-flight callbacks hold their old session. They cannot populate the new
    // cache or deliver an old answer after a policy or interface handoff.
    void renewDns(String reason) {
        dns = new DnsSession();
        if (vpn != null) DnsHistory.reset(reason);
    }

    void applyDns(Policy policy, Routing routing) {
        filtered = policy.adScope == Policy.AdScope.STANDARD && routing.mode != Routing.Mode.DIRECT
                ? policy.blockedDomains : Collections.emptySet();
        renewDns("分流設定已套用");
    }

    @Override public void clearDNSCache() { renewDns("核心要求更新"); }

    private String dnsSource() { return "系統 DNS · 直連 · " + (wifi ? "Wi-Fi" : "底層網路"); }

    private void deliver(io.nekohasekai.libbox.ExchangeContext ctx, Network network, DnsSession session,
                         byte[] request, byte[] answer, boolean hit) {
        if (session != dns || !network.equals(currentNetwork())) {
            ctx.errnoCode(android.system.OsConstants.ENETDOWN);
            return;
        }
        try {
            DnsPacket reply = DnsPacket.answer(request, answer);
            if (reply.type == 1 || reply.type == 28) {
                boolean ad = DnsPacket.listed(reply.name, filtered);
                boolean refuse = reply.refuse();
                if (vpn != null) {
                    DnsHistory.observed(dnsSource() + (hit ? " · 快取" : ""), reply,
                            DnsHistory.describe(reply, ad && refuse, true));
                }
                // Keep intentional sinkholes blocked. Never look up the same name
                // on a third-party resolver or connect to a phone-local service.
                if (refuse) answer = DnsPacket.noData(request);
                else if (!hit) session.store(request, answer, reply, android.os.SystemClock.elapsedRealtime());
            }
        } catch (java.io.IOException ignored) {
            // Not a supported diagnostic packet. Leave full wire validation to the core.
        }
        if (session != dns || !network.equals(currentNetwork())) ctx.errnoCode(android.system.OsConstants.ENETDOWN);
        else ctx.rawSuccess(answer);
    }

    @Override public synchronized void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        interfaceListener = listener;
        if (connectivity == null) return;
        if (networkCallback != null) {
            // A hot reload installs a new Go listener on the existing Android callback.
            // Android will not resend an unchanged physical interface on its own.
            Network active = defaultNetwork;
            LinkProperties link = lastLink;
            if (!blocked && active != null && link != null) notifyInterface(active, link);
            return;
        }
        networkThread = new HandlerThread("chris-proxy-network-monitor");
        networkThread.start();
        networkHandler = new Handler(networkThread.getLooper());
        monitorFailed = false;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (networkCallback != this || network.equals(defaultNetwork)) return;
                lastLink = null;
                defaultNetwork = network;
                blocked = wifi = validated = false;
                networkChanged();
            }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                if (networkCallback != this || !network.equals(defaultNetwork)) return;
                boolean nextWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                boolean nextValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (wifi == nextWifi && validated == nextValidated) return;
                wifi = nextWifi;
                validated = nextValidated;
                networkChanged();
            }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                if (networkCallback != this || !network.equals(defaultNetwork)) return;
                boolean changed = !properties.equals(lastLink);
                lastLink = properties;
                notifyInterface(network, properties);
                if (changed) networkChanged();
            }
            @Override public void onBlockedStatusChanged(Network network, boolean value) {
                if (networkCallback != this || !network.equals(defaultNetwork) || blocked == value) return;
                blocked = value;
                LinkProperties link = lastLink;
                if (!value && link != null) notifyInterface(network, link);
                networkChanged();
            }
            @Override public void onLost(Network network) {
                if (networkCallback != this || !network.equals(defaultNetwork)) return;
                defaultNetwork = null;
                lastLink = null;
                blocked = wifi = validated = false;
                networkChanged();
                InterfaceUpdateListener current = interfaceListener;
                if (current != null) current.updateDefaultInterface("", -1, false, false);
                AppLogger.log(service, "WARN", "底層網路已中斷，保留 VPN 等待網路");
            }
        };
        NetworkRequest request = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build();
        try {
            Network active = physicalNetwork();
            if (active != null) {
                defaultNetwork = active;
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(active);
                wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                validated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                lastLink = connectivity.getLinkProperties(active);
                if (lastLink != null) notifyInterface(active, lastLink);
                networkChanged();
            }
            if (Build.VERSION.SDK_INT >= 31) {
                connectivity.registerBestMatchingNetworkCallback(request, networkCallback, networkHandler);
            } else {
                connectivity.requestNetwork(request, networkCallback, networkHandler);
            }
        } catch (RuntimeException error) {
            monitorFailed = true;
            networkChanged();
            AppLogger.log(service, "WARN", "底層網路監聽啟動失敗=" + error.getClass().getSimpleName());
        }
    }

    @Override public synchronized void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        if (interfaceListener != listener) return;
        interfaceListener = null;
        stopNetworkMonitor();
    }

    private void networkChanged() {
        Network network = defaultNetwork;
        renewDns(blocked || network == null ? "底層網路不可用" : wifi ? "Wi-Fi 更新" : "底層網路更新");
        if (vpn != null) {
            try {
                vpn.setUnderlyingNetworks(network == null || blocked ? new Network[0] : new Network[]{network});
            } catch (RuntimeException ignored) {
                AppLogger.log(service, "WARN", "底層網路尚未套用");
            }
        }
        Runnable hook = onNetworkChanged;
        if (hook != null) hook.run();
    }

    private void notifyInterface(Network network, LinkProperties properties) {
        String name = properties.getInterfaceName();
        if (name == null || name.isEmpty()) return;
        try {
            NetworkInterface systemInterface = NetworkInterface.getByName(name);
            if (systemInterface == null) return;
            InterfaceUpdateListener current = interfaceListener;
            if (current != null && network.equals(defaultNetwork) && !blocked) {
                current.updateDefaultInterface(name, systemInterface.getIndex(), false, false);
                AppLogger.log(service, "INFO", "底層網路已更新=" + name);
            }
        } catch (Exception error) {
            AppLogger.log(service, "WARN", "底層介面更新失敗=" + error.getClass().getSimpleName());
        }
    }

    private synchronized void stopNetworkMonitor() {
        ConnectivityManager.NetworkCallback callback = networkCallback;
        networkCallback = null;
        interfaceListener = null;
        if (connectivity != null && callback != null) {
            try { connectivity.unregisterNetworkCallback(callback); } catch (Exception ignored) {}
        }
        defaultNetwork = null;
        lastLink = null;
        blocked = wifi = validated = false;
        if (networkThread != null) networkThread.quitSafely();
        networkThread = null;
        networkHandler = null;
    }
    @Override public void startNeighborMonitor(io.nekohasekai.libbox.NeighborUpdateListener listener) {}
    @Override public void closeNeighborMonitor(io.nekohasekai.libbox.NeighborUpdateListener listener) {}
    @Override public void sendNotification(Notification notification) {}
    @Override public void cancelNotification(String identifier, int typeId) {}
    @Override public void checkPlatformShell() {}
    @Override public String lookupSFTPServer() { return ""; }
    @Override public String readSystemSSHHostKey() { return ""; }
    @Override public PlatformUser lookupUser(String name) { return null; }
    @Override public ShellSession openShellSession(PlatformUser user, String command, StringIterator environment, String workdir, int uid, int gid) { return null; }
    @Override public BridgeSession createBridge(BridgeOptions options) { return null; }
    /**
     * DNS for sing-box's "local" server. Without it the core falls back to
     * resolv.conf ([::1]:53), which does not exist on Android, and every
     * lookup fails. Queries go to the current physical network, not the tunnel.
     */
    @Override public LocalDNSTransport localDNSTransport() {
        return new LocalDNSTransport() {
            @Override public boolean raw() { return Build.VERSION.SDK_INT >= 29; }

            // SDK 36 declares QueryFlag as an enum, but rawQuery explicitly documents
            // combining the bit flags. Keep NO_RETRY and request both cache controls.
            @android.annotation.SuppressLint("WrongConstant")
            @androidx.annotation.RequiresApi(29)
            @Override public void exchange(io.nekohasekai.libbox.ExchangeContext ctx, byte[] message) throws Exception {
                DnsSession session = dns;
                Network network = currentNetwork();
                if (network == null) { ctx.errnoCode(android.system.OsConstants.ENETDOWN); return; }
                byte[] cached = session.lookup(message, android.os.SystemClock.elapsedRealtime());
                if (cached != null) { deliver(ctx, network, session, message, cached, true); return; }
                java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.atomic.AtomicBoolean complete = new java.util.concurrent.atomic.AtomicBoolean();
                android.os.CancellationSignal cancel = new android.os.CancellationSignal();
                ctx.onCancel(() -> {
                    if (complete.compareAndSet(false, true)) {
                        cancel.cancel();
                        done.countDown();
                    }
                });
                int flags = android.net.DnsResolver.FLAG_NO_RETRY
                        | android.net.DnsResolver.FLAG_NO_CACHE_LOOKUP | android.net.DnsResolver.FLAG_NO_CACHE_STORE;
                android.net.DnsResolver.getInstance().rawQuery(network, message, flags,
                        Runnable::run, cancel, new android.net.DnsResolver.Callback<byte[]>() {
                            @Override public void onAnswer(byte[] answer, int rcode) {
                                if (!complete.compareAndSet(false, true)) return;
                                try { deliver(ctx, network, session, message, answer, false); } finally { done.countDown(); }
                            }
                            @Override public void onError(android.net.DnsResolver.DnsException error) {
                                if (!complete.compareAndSet(false, true)) return;
                                try {
                                    if (vpn != null && session == dns) DnsHistory.add(dnsSource() + " · 查詢失敗");
                                    if (error.getCause() instanceof android.system.ErrnoException) {
                                        ctx.errnoCode(((android.system.ErrnoException) error.getCause()).errno);
                                    } else {
                                        ctx.errorCode(error.code);
                                    }
                                } finally { done.countDown(); }
                            }
                        });
                if (!done.await(8, java.util.concurrent.TimeUnit.SECONDS)) {
                    if (complete.compareAndSet(false, true)) {
                        cancel.cancel();
                        ctx.errnoCode(android.system.OsConstants.ETIMEDOUT);
                    } else {
                        done.await();
                    }
                }
            }

            @Override public void lookup(io.nekohasekai.libbox.ExchangeContext ctx, String network, String domain) throws Exception {
                DnsSession session = dns;
                Network underlying = currentNetwork();
                if (underlying == null) { ctx.errnoCode(android.system.OsConstants.ENETDOWN); return; }
                try {
                    StringBuilder out = new StringBuilder();
                    for (InetAddress address : underlying.getAllByName(domain)) {
                        boolean v6 = address instanceof java.net.Inet6Address;
                        if ("ip4".equals(network) && v6 || "ip6".equals(network) && !v6) continue;
                        if (out.length() > 0) out.append('\n');
                        String host = address.getHostAddress();
                        int zone = host.indexOf('%');
                        out.append(zone >= 0 ? host.substring(0, zone) : host);
                    }
                    if (session != dns || !underlying.equals(currentNetwork())) ctx.errnoCode(android.system.OsConstants.ENETDOWN);
                    else ctx.success(out.toString());
                } catch (java.net.UnknownHostException e) {
                    ctx.errorCode(3); // NXDOMAIN
                }
            }
        };
    }

    private Network currentNetwork() {
        Network network = defaultNetwork;
        return blocked ? null : network != null ? network : physicalNetwork();
    }

    private Network physicalNetwork() {
        if (connectivity == null) return null;
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : connectivity.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ? active : null;
    }
    /**
     * Lets sing-box match package_name rules. Android only answers this for
     * the active VPN app, and only on API 29+; older systems fall back to procfs.
     */
    @Override public ConnectionOwner findConnectionOwner(int protocol, String sourceAddress, int sourcePort, String destinationAddress, int destinationPort) {
        ConnectionOwner owner = new ConnectionOwner();
        if (Build.VERSION.SDK_INT < 29 || connectivity == null) return owner;
        try {
            int uid = connectivity.getConnectionOwnerUid(protocol,
                    new java.net.InetSocketAddress(InetAddress.getByName(sourceAddress), sourcePort),
                    new java.net.InetSocketAddress(InetAddress.getByName(destinationAddress), destinationPort));
            if (uid == android.os.Process.INVALID_UID) return owner;
            owner.setUserId(uid);
            String[] packages = service.getPackageManager().getPackagesForUid(uid);
            if (packages != null) {
                owner.setAndroidPackageNames(LibboxIterators.strings(java.util.Arrays.asList(packages)));
            }
        } catch (Exception ignored) {
            // Unknown owner simply means package rules do not match this connection.
        }
        return owner;
    }

    @Override public WIFIState readWIFIState() {
        String ssid = currentSsid();
        String verdict = ssid.startsWith("<") ? "讀不到（" + ssid + "）"
                : PolicyStore.load(service).directSsids.contains(ssid.trim()) ? "命中 Wi-Fi 例外" : "非例外 Wi-Fi";
        if (!verdict.equals(lastWifiVerdict)) {
            lastWifiVerdict = verdict;
            AppLogger.log(service, "INFO", "核心讀取 Wi-Fi：" + verdict);
        }
        return new WIFIState(ssid.startsWith("<") ? "" : ssid, "");
    }

    /**
     * Physical networks as sing-box sees them. Flags must be Linux IFF_* values;
     * with flags 0 every interface looks down and the core reports
     * "no available network interface" for all direct dials, including DNS.
     */
    @Override public NetworkInterfaceIterator getInterfaces() {
        ArrayList<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
        if (connectivity == null) return LibboxIterators.networkInterfaces(result);
        for (Network network : connectivity.getAllNetworks()) {
            try {
                LinkProperties link = connectivity.getLinkProperties(network);
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                if (link == null || caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                String name = link.getInterfaceName();
                if (name == null) continue;
                NetworkInterface system = NetworkInterface.getByName(name);
                if (system == null) continue;
                io.nekohasekai.libbox.NetworkInterface out = new io.nekohasekai.libbox.NetworkInterface();
                out.setName(name);
                out.setIndex(system.getIndex());
                out.setMTU(system.getMTU());
                List<String> addresses = new ArrayList<>();
                for (android.net.LinkAddress address : link.getLinkAddresses()) {
                    // Java appends "%iface" to link-local IPv6; Go's netip.ParsePrefix
                    // panics on zones and takes the whole process down.
                    String host = address.getAddress().getHostAddress();
                    int zone = host.indexOf('%');
                    if (zone >= 0) host = host.substring(0, zone);
                    addresses.add(host + "/" + address.getPrefixLength());
                }
                out.setAddresses(LibboxIterators.strings(addresses));
                List<String> dns = new ArrayList<>();
                for (InetAddress server : link.getDnsServers()) {
                    String host = server.getHostAddress();
                    int zone = host.indexOf('%');
                    dns.add(zone >= 0 ? host.substring(0, zone) : host);
                }
                out.setDNSServer(LibboxIterators.strings(dns));
                out.setGateway(LibboxIterators.strings(Collections.emptyList()));
                int flags = 0;
                if (system.isUp()) flags |= android.system.OsConstants.IFF_UP | android.system.OsConstants.IFF_RUNNING;
                if (system.isLoopback()) flags |= android.system.OsConstants.IFF_LOOPBACK;
                if (system.isPointToPoint()) flags |= android.system.OsConstants.IFF_POINTOPOINT;
                if (system.supportsMulticast()) flags |= android.system.OsConstants.IFF_MULTICAST;
                out.setFlags(flags);
                out.setType(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? io.nekohasekai.libbox.Libbox.InterfaceTypeWIFI
                        : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? io.nekohasekai.libbox.Libbox.InterfaceTypeCellular
                        : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? io.nekohasekai.libbox.Libbox.InterfaceTypeEthernet
                        : io.nekohasekai.libbox.Libbox.InterfaceTypeOther);
                out.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
                result.add(out);
            } catch (Exception ignored) {
                // Skip interfaces that vanish while being enumerated.
            }
        }
        return LibboxIterators.networkInterfaces(result);
    }

}
