package hk.chris.proxy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.nekohasekai.libbox.CommandServer;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.OverrideOptions;

public final class ProxyVpnService extends VpnService {
    static final String ACTION_START = "hk.chris.proxy.action.START";
    private static final String ACTION_RESUME = "hk.chris.proxy.action.RESUME";
    static final String ACTION_CHECK = "hk.chris.proxy.action.CHECK";
    static final String ACTION_RELOAD = "hk.chris.proxy.action.RELOAD";
    static final String ACTION_STOP = "hk.chris.proxy.action.STOP";
    private static final int NOTIFICATION_ID = 401;
    private static final String CHANNEL_ID = "chris_proxy";

    private static final long CORE_TIMEOUT_MS = 25_000;
    private static final long CHECK_TIMEOUT_MS = 12_000;
    private static final String RECOVERY_PREFS = "vpn_recovery";
    private static final String WANTED = "wanted";
    private static final String ATTEMPTS = "attempts";
    private static final String LAST_ATTEMPT = "last_attempt";

    enum State {
        STOPPED("未連線"), STARTING("連線中…"), VERIFYING("正在驗證連線"), RUNNING("已連線"),
        WAITING("等待網路"), DIRECT_UNVERIFIED("直連已啟用"), DEGRADED("連線異常"), RESTRICTED("規則已生效"),
        RECONNECTING("正在恢復連線"), STALLED("核心無回應"), STOPPING("正在中斷…"), FAILED("連線失敗");

        final String label;
        State(String label) { this.label = label; }
        boolean live() { return this != STOPPED && this != FAILED && this != STOPPING; }
    }

    private static volatile State state = State.STOPPED;
    private static volatile String lastError = "";

    static State state() { return state; }
    static String lastError() { return lastError; }

    static final String PROBE_TAG = ProbePlan.TAG;
    static final String PROBE_TYPE = "socks";
    private static volatile ProbePlan applied;
    private static volatile boolean wifiMatched;
    private static volatile long verifiedAt;
    private static final long STALE_MS = 90_000;
    static ProbePlan probePlan() { return applied; }
    static boolean wifiMatched() { return wifiMatched; }
    private static volatile boolean rejectedSettings;
    static boolean rejectedSettings() { return rejectedSettings; }
    static long verifiedAt() { return verifiedAt; }
    static boolean stale(long now) { return state == State.RUNNING && now - verifiedAt >= STALE_MS; }
    static String direction() {
        ProbePlan plan = applied;
        if (plan == null) return "";
        String outbound = plan.outbound(wifiMatched);
        if (outbound == null) return "預設禁止連線";
        if (SingBoxConfig.DIRECT.equals(outbound)) return wifiMatched ? "Wi-Fi 直連" : "本地直連";
        return SingBoxConfig.PROXY.equals(outbound) ? "目前代理節點" : "指定代理節點";
    }

    static void recheckIfStale(Context context) {
        if (stale(SystemClock.elapsedRealtime())) {
            context.startService(new Intent(context, ProxyVpnService.class).setAction(ACTION_CHECK));
        }
    }

    /** Resume from the foreground if Android has deferred restarting the sticky service. */
    static void resumeIfRequested(Context context) {
        if (state != State.STOPPED || VpnService.prepare(context) != null
                || !context.getSharedPreferences(RECOVERY_PREFS, MODE_PRIVATE).getBoolean(WANTED, false)) return;
        try {
            context.startForegroundService(new Intent(context, ProxyVpnService.class).setAction(ACTION_RESUME));
        } catch (IllegalStateException | SecurityException error) {
            AppLogger.log(context, "WARN", "Android 延後 VPN 自動恢復：" + error.getClass().getSimpleName());
        }
    }

    /** Stops the requested connection, including a pending automatic retry. */
    static void stop(Context context) {
        if (state == State.STOPPED) return;
        context.startService(new Intent(context, ProxyVpnService.class).setAction(ACTION_STOP));
    }

    static void reloadIfRunning(Context context) {
        if (!state.live()) return;
        context.startService(new Intent(context, ProxyVpnService.class).setAction(ACTION_RELOAD));
    }

    private static final ExecutorService ENGINE = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable healthCheck = this::checkHealth;
    private Runnable pendingRetry;
    private volatile long generation;
    private final TunLease<ParcelFileDescriptor> lease = new TunLease<>();
    private final LinkHealth link = new LinkHealth();
    private final ExecutorService checks = Executors.newSingleThreadExecutor();
    private SocksProbe runningProbe;
    private Future<?> pendingCheck;
    private Runnable deadline;
    private boolean engineReady;
    private boolean stalled;
    private final android.content.BroadcastReceiver wakeReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (wanted && engineReady && !routes.busy() && runningProbe == null
                    && (stale(SystemClock.elapsedRealtime()) || state == State.WAITING || state == State.DEGRADED
                    || state == State.DIRECT_UNVERIFIED)) {
                publish(State.VERIFYING, "");
                scheduleProbe(0);
            }
        }
    };
    private final Runnable networkRefresh = this::resetOnChange;
    private static final long COALESCE_MS = 600;

    void keepTunnel(ParcelFileDescriptor established) { lease.replace(established); }

    private boolean wanted;
    static final RouteRefresh routes = new RouteRefresh();
    private void publish(State next, String reason) {
        boolean changed = state != next || !lastError.equals(reason);
        lastError = reason;
        state = next;
        if (!changed || !wanted) return;
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification());
        } catch (RuntimeException ignored) {
            AppLogger.log(this, "WARN", "未能更新 VPN 通知");
        }
        AppLogger.log(this, reason.isEmpty() ? "INFO" : "WARN",
                next.label + (reason.isEmpty() ? "" : " · " + reason));
    }

    private int latestStartId;

    // Native resources and their port are owned by the engine executor.
    private volatile LibboxPlatform platform;
    private CommandServer commandServer;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        androidx.core.content.ContextCompat.registerReceiver(this, wakeReceiver,
                new android.content.IntentFilter(Intent.ACTION_SCREEN_ON),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    private void enterForeground() {
        Notification notification = notification();
        if (Build.VERSION.SDK_INT >= 29 && wantsLocationType()) {
            try {
                int types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                        | (Build.VERSION.SDK_INT >= 34 ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);
                startForeground(NOTIFICATION_ID, notification, types);
                if (!wanted) AppLogger.log(this, "INFO", "前景服務含位置類型：背景也能判斷 Wi-Fi 例外");
            } catch (SecurityException | IllegalStateException e) {
                // Started from the background or permission revoked: run without SSID access.
                AppLogger.log(this, "WARN", "無法以位置類型啟動前景服務，背景時 Wi-Fi 例外可能失效");
                startPlainForeground(notification);
            }
        } else {
            startPlainForeground(notification);
        }
    }

    private void startPlainForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /** Only when there are Wi-Fi exceptions and location is granted; otherwise no location type. */
    private boolean wantsLocationType() {
        return !PolicyStore.load(this).directSsids.isEmpty()
                && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private android.content.SharedPreferences recoveryPrefs() {
        return getSharedPreferences(RECOVERY_PREFS, MODE_PRIVATE);
    }

    private void cancelPendingWork() {
        main.removeCallbacks(healthCheck);
        if (pendingRetry != null) main.removeCallbacks(pendingRetry);
        pendingRetry = null;
        engineReady = false;
        main.removeCallbacks(networkRefresh);
        cancelProbe();
        link.invalidate();
        applied = null;
        rejectedSettings = false;
        verifiedAt = 0;
        wifiMatched = false;
        routes.reset();
    }

    private void stopConnection(String failure) {
        wanted = false;
        recoveryPrefs().edit().putBoolean(WANTED, false).commit();
        cancelPendingWork();
        long token = ++generation;
        if (failure != null) lastError = failure;
        state = State.STOPPING;
        if (stalled) {
            // Explicit stop or system revocation: the blocked JNI thread cannot drain.
            android.os.Process.killProcess(android.os.Process.myPid());
            return;
        }
        submit(() -> {
            closeEngine();
            lease.close();
            main.post(() -> {
                if (generation != token) return;
                state = failure == null ? State.STOPPED : State.FAILED;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelfResult(latestStartId);
            });
        });
    }

    private void closeEngine() {
        LibboxPlatform previousPlatform = platform;
        CommandServer previousServer = commandServer;
        platform = null;
        commandServer = null;
        if (previousPlatform != null) previousPlatform.onNetworkChanged = null;
        if (previousPlatform != null) previousPlatform.closeTun();
        try { if (previousServer != null) previousServer.closeService(); }
        catch (Exception e) { AppLogger.log(this, "WARN", "資料面關閉失敗=" + describe(e)); }
        try { if (previousServer != null) previousServer.close(); }
        catch (Exception e) { AppLogger.log(this, "WARN", "控制通道關閉失敗=" + describe(e)); }
    }

    private void submit(Runnable operation) {
        ENGINE.execute(() -> {
            AtomicBoolean finished = new AtomicBoolean();
            AtomicBoolean timedOut = new AtomicBoolean();
            Runnable timeout = () -> {
                if (finished.get()) return;
                // A stuck JNI call must not silently release the service's VPN descriptor.
                if (wanted && lease.active()) {
                    timedOut.set(true);
                    stalled = true;
                    cancelPendingWork();
                    ++generation;
                    publish(State.STALLED, "已保留 VPN，等待核心回應或手動中斷");
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                }
            };
            main.postDelayed(timeout, CORE_TIMEOUT_MS);
            try { operation.run(); }
            finally {
                finished.set(true);
                main.removeCallbacks(timeout);
                main.post(() -> {
                    if (!timedOut.get() || !wanted || !stalled) return;
                    stalled = false;
                    recoverIfCurrent(generation, "核心已回應，重新建立連線");
                });
            }
        });
    }

    private void startEngine(long token, boolean recovering) {
        submit(() -> {
            synchronized (LibboxRuntime.SOCKET_OWNER) {
                if (generation == token) openEngine(token, recovering, true);
            }
        });
    }

    // Runs only on ENGINE. On sticky restart the old process no longer owns a TUN.
    private void retainDuringRestart() throws Exception {
        if (lease.active() || VpnService.prepare(this) != null) return;
        VpnService.Builder b = new Builder().setSession("Chris Proxy")
                .addAddress("172.19.0.1", 30).addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("0.0.0.0", 0).addRoute("::", 0)
                .addDnsServer("172.19.0.2").addDisallowedApplication(getPackageName());
        VpnExclusions.configure(this, b);
        ParcelFileDescriptor guard = b.establish();
        if (guard == null) throw new IOException("系統未建立防護介面");
        keepTunnel(guard);
    }

    private void openEngine(long token, boolean recovering, boolean retryProbe) {
        Built next = null;
        try {
            closeEngine();
            next = buildConfig(null);
            LibboxRuntime.ensureSetup(this);
            Libbox.promoteOOMDraft();
            Libbox.checkConfig(next.config);
            if (generation != token) return;
            LibboxPlatform nextPlatform = new LibboxPlatform(this);
            platform = nextPlatform;
            nextPlatform.onNetworkChanged = () -> main.post(() -> networkEvent(token));
            ProxyCommandHandler handler = new ProxyCommandHandler(this,
                    () -> main.post(() -> recoverIfCurrent(token, "核心要求重新連線")),
                    () -> main.post(() -> reloadEngine(token)));
            commandServer = new CommandServer(handler, nextPlatform);
            commandServer.start();
            if (generation != token) return;
            commandServer.startOrReloadService(next.config, new OverrideOptions());
            nextPlatform.applyDns(next.policy, next.routing);
            ProbePlan plan = next.plan;
            main.post(() -> ready(token, plan));
        } catch (Exception e) {
            String message = e.getMessage();
            if (retryProbe && generation == token && next != null && message != null
                    && message.contains("127.0.0.1:" + next.plan.port + ":") && message.contains("address already in use")) {
                openEngine(token, recovering, false);
                return;
            }
            String reason = describe(e);
            AppLogger.log(this, "ERROR", "資料面啟動失敗=" + reason);
            main.post(() -> {
                if (!wanted || generation != token) return;
                if (recovering || lease.active()) recoverIfCurrent(token, reason);
                else stopConnection(reason);
            });
        }
    }

    private void ready(long token, ProbePlan plan) {
        ready(token, plan, false);
    }

    private void ready(long token, ProbePlan plan, boolean rejected) {
        if (!wanted || token != generation) return;
        rejectedSettings = rejected;
        engineReady = true;
        applied = plan;
        if (routes.finish()) {
            reloadEngine(token);
            return;
        }
        invalidateProbe();
        if (platform == null || !platform.hasTun()) {
            recoverIfCurrent(token, "VPN 介面未就緒");
            return;
        }
        if (platform.monitorFailed()) {
            recoverIfCurrent(token, "底層網路監聽未就緒");
            return;
        }
        publish(State.VERIFYING, "");
        scheduleProbe(250);
    }

    private void recoverIfCurrent(long token, String reason) {
        if (!wanted || generation != token || stalled) return;
        if (VpnService.prepare(this) != null) {
            stopConnection("VPN 權限已撤銷");
            return;
        }
        cancelPendingWork();
        long now = SystemClock.elapsedRealtime();
        android.content.SharedPreferences prefs = recoveryPrefs();
        int attempt = VpnRecovery.nextAttempt(now, prefs.getLong(LAST_ATTEMPT, 0), prefs.getInt(ATTEMPTS, 0));
        long delay = VpnRecovery.delayMillis(attempt);
        prefs.edit().putInt(ATTEMPTS, attempt).putLong(LAST_ATTEMPT, now).apply();
        long next = ++generation;
        publish(State.RECONNECTING, reason + " · " + delay / 1000 + " 秒後重試");
        submit(() -> {
            if (generation != next) return;
            try { retainDuringRestart(); }
            catch (Exception e) {
                AppLogger.log(this, "ERROR", "防護介面未建立，請確認系統 VPN 設定");
            }
            closeEngine(); // lease is released only on explicit stop/revoke or replaced by the next TUN
        });
        pendingRetry = () -> {
            if (wanted && generation == next) startEngine(next, true);
        };
        main.postDelayed(pendingRetry, delay);
    }

    private void cancelProbe() {
        main.removeCallbacks(healthCheck);
        if (deadline != null) main.removeCallbacks(deadline);
        deadline = null;
        if (runningProbe != null) runningProbe.cancel();
        if (pendingCheck != null) pendingCheck.cancel(true);
        pendingCheck = null;
        runningProbe = null;
    }

    private void invalidateProbe() {
        cancelProbe();
        link.invalidate();
        verifiedAt = 0;
        wifiMatched = false;
    }

    private void scheduleProbe(long delay) {
        main.removeCallbacks(healthCheck);
        if (wanted && engineReady && !routes.busy()) main.postDelayed(healthCheck, delay);
    }

    private void checkHealth() {
        if (!wanted || !engineReady || runningProbe != null || routes.busy()) return;
        LibboxPlatform current = platform;
        ProbePlan plan = applied;
        if (current == null || !current.hasTun() || !lease.active() || plan == null) {
            recoverIfCurrent(generation, "VPN 介面失效");
            return;
        }
        if (!current.hasNetwork()) {
            current.reconcileMissingNetwork();
            publish(State.WAITING, "");
            scheduleProbe(15_000);
            return;
        }
        boolean wifi = plan.matchesWifi(current.currentSsid());
        if (wifi != wifiMatched) {
            wifiMatched = wifi;
            current.renewDns("Wi-Fi 規則變更");
            routes.networkChanged();
            publish(State.VERIFYING, "");
            refreshCore(generation, false);
            return;
        }
        if (!wifi && plan.target == null) {
            publish(State.RESTRICTED, "");
            scheduleProbe(30_000);
            return;
        }
        if (stale(SystemClock.elapsedRealtime()) || state == State.WAITING) publish(State.VERIFYING, "");
        long ticket = link.ticket();
        SocksProbe task = new SocksProbe();
        runningProbe = task;
        deadline = () -> completeProbe(ticket, task, task.failure());
        main.postDelayed(deadline, CHECK_TIMEOUT_MS);
        pendingCheck = checks.submit(() -> {
            LinkHealth.Result result = task.check(plan, wifi);
            main.post(() -> completeProbe(ticket, task, result));
        });
    }

    private void completeProbe(long ticket, SocksProbe task, LinkHealth.Result result) {
        if (!wanted || task != runningProbe || ticket != link.ticket()) return;
        cancelProbe();
        LibboxPlatform current = platform;
        ProbePlan plan = applied;
        if (current == null || !current.hasTun() || !lease.active() || plan == null) {
            recoverIfCurrent(generation, "VPN 介面失效");
            return;
        }
        if (!current.hasNetwork() || plan.matchesWifi(current.currentSsid()) != wifiMatched) {
            networkEvent(generation);
            return;
        }
        boolean direct = plan.isDirect(wifiMatched);
        LinkHealth.Action action = link.accept(ticket, result, direct, current.validatedNetwork(), plan.directFallback);
        if (action == LinkHealth.Action.HEALTHY) {
            verifiedAt = SystemClock.elapsedRealtime();
            publish(State.RUNNING, "");
            scheduleProbe(link.delay());
        } else if (action == LinkHealth.Action.DIRECT_UNVERIFIED) {
            verifiedAt = 0;
            publish(State.DIRECT_UNVERIFIED, "");
            scheduleProbe(30_000);
        } else if (action == LinkHealth.Action.CONFIRM && direct) {
            verifiedAt = 0;
            publish(State.VERIFYING, "");
            scheduleProbe(link.delay());
        } else if (action == LinkHealth.Action.REBUILD) {
            recoverIfCurrent(generation, "本機核心連續無回應");
        } else if (action != LinkHealth.Action.STALE) {
            String why = result == LinkHealth.Result.LOCAL_FAILURE ? "核心入口未回應"
                    : plan.directFallback && !direct ? "代理出口驗證失敗，直連規則維持生效" : "出口 HTTPS 驗證失敗";
            publish(State.DEGRADED, why);
            if (action == LinkHealth.Action.RESET_NETWORK) refreshCore(generation, true);
            else scheduleProbe(link.delay());
        }
    }

    private void networkEvent(long token) {
        if (!wanted || token != generation || !engineReady || routes.busy()) return;
        boolean clearWifi = wifiMatched || (applied != null && !applied.directSsids.isEmpty());
        invalidateProbe();
        routes.networkChanged();
        main.removeCallbacks(networkRefresh);
        // Drop stale SSID state promptly, even while waiting for the next physical link.
        if (clearWifi) submit(() -> {
            if (generation != token || commandServer == null) return;
            try { commandServer.updateWIFIState(); }
            catch (RuntimeException e) {
                main.post(() -> recoverIfCurrent(token, "更新 Wi-Fi 狀態失敗"));
            }
        });
        if (platform == null || !platform.hasNetwork()) {
            publish(State.WAITING, "");
            scheduleProbe(15_000);
            return;
        }
        publish(State.VERIFYING, "");
        main.postDelayed(networkRefresh, COALESCE_MS);
    }

    private void resetOnChange() {
        if (!engineReady || routes.busy()) return;
        if (platform != null && applied != null) wifiMatched = applied.matchesWifi(platform.currentSsid());
        refreshCore(generation, false);
    }

    private void refreshCore(long token, boolean outage) {
        long ticket = link.ticket();
        submit(() -> {
            if (generation != token || commandServer == null) return;
            try {
                commandServer.updateWIFIState();
                commandServer.resetNetwork();
                main.post(() -> {
                    if (generation != token || ticket != link.ticket() || !wanted || routes.busy()) return;
                    routes.networkChanged();
                    scheduleProbe(outage ? link.delay() : 250);
                });
            } catch (RuntimeException e) {
                main.post(() -> {
                    if (ticket == link.ticket()) recoverIfCurrent(token, "核心網路重設失敗");
                });
            }
        });
    }

    private static final class Built {
        final String config;
        final ProbePlan plan;
        final Policy policy;
        final Routing routing;
        Built(String config, ProbePlan plan, Policy policy, Routing routing) {
            this.config = config;
            this.plan = plan;
            this.policy = policy;
            this.routing = routing;
        }
    }

    private Built buildConfig(ProbePlan current) throws Exception {
        List<ProxyProfile> profiles = ProxyProfileStore.readProfiles(this);
        if (profiles.isEmpty()) throw new IllegalStateException("沒有節點設定");
        ProxyProfile selected = ProxyProfileStore.selected(this);
        for (ProxyProfile profile : profiles) {
            String names = SingBoxConfig.parameterNames(profile);
            AppLogger.log(this, "INFO", "節點 " + profile.id() + " " + profile.type.name()
                    + (names.isEmpty() ? "" : " 參數名稱=" + names));
        }
        Policy policy = PolicyStore.load(this);
        Routing routing;
        Map<String, String> savedApps;
        synchronized (RoutingStore.class) {
            routing = RoutingStore.load(this);
            savedApps = AppRouteStore.snapshot(this);
        }
        Map<String, AppRoute> apps = AppRouteStore.resolve(this, savedApps, false);
        Map<String, RuleListParser.Parsed> sets = RuleSetStore.loadEntries(this);
        String config = SingBoxConfig.build(profiles, selected, policy, routing, sets, apps);
        // Core log goes to a file next to the app log, so data-plane failures are diagnosable.
        org.json.JSONObject json = new org.json.JSONObject(config);
        java.io.File core = new java.io.File(getFilesDir(), "logs/core.log");
        if (core.length() > 1024 * 1024 && !core.delete()) AppLogger.log(this, "WARN", "無法清理核心記錄");
        // DNS info lines contain browsing history. Keep the detailed view in memory only.
        json.getJSONObject("log").put("level", "warn").put("output", core.getPath());
        int port;
        if (current == null) {
            try (java.net.ServerSocket free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                port = free.getLocalPort();
            }
        } else port = current.port;
        ProbePlan plan = ProbePlan.fromRoute(port, TransferServer.b64(TransferCrypto.random(9)),
                TransferServer.b64(TransferCrypto.random(18)), json.getJSONObject("route"), routing, policy);
        plan.diagnostic = new DnsProbe(routing, policy, sets);
        plan.install(json);
        return new Built(json.toString(), plan, policy, routing);
    }

    /**
     * Error text for the log/UI. Our own exceptions carry fixed Chinese
     * messages; anything else is reduced to its type so node secrets that a
     * parser might echo never reach the log.
     */
    private static String describe(Throwable e) {
        String message = e.getMessage();
        // Go errors arrive as go.Universe$proxyerror; their text is the useful part.
        // Anything that looks like it could echo a node URI is reduced to its type.
        if (message == null || message.isEmpty() || message.contains("://")) return e.getClass().getSimpleName();
        return message.length() > 300 ? message.substring(0, 300) : message;
    }

    private void reloadEngine(long token) {
        if (!wanted || stalled || generation != token || !routes.request(engineReady)) return;
        invalidateProbe();
        publish(State.VERIFYING, "");
        ProbePlan old = applied;
        submit(() -> {
            if (generation != token || commandServer == null) return;
            Built next;
            try {
                next = buildConfig(old);
                Libbox.checkConfig(next.config);
            } catch (Exception e) {
                AppLogger.log(this, "ERROR", "設定驗證失敗，沿用目前分流=" + describe(e));
                main.post(() -> ready(token, old, true));
                return;
            }
            try {
                if (generation != token) return;
                platform.renewDns("切換分流");
                commandServer.startOrReloadService(next.config, new OverrideOptions());
                platform.applyDns(next.policy, next.routing);
                AppLogger.log(this, "INFO", "分流設定已套用");
                main.post(() -> ready(token, next.plan));
            } catch (Exception e) {
                main.post(() -> recoverIfCurrent(token, describe(e)));
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopConnection(null);
            return START_NOT_STICKY;
        }
        if (ACTION_CHECK.equals(action)) {
            if (wanted && engineReady && !routes.busy() && runningProbe == null) {
                publish(State.VERIFYING, "");
                scheduleProbe(0);
            }
            return wanted ? START_STICKY : START_NOT_STICKY;
        }
        if (ACTION_RELOAD.equals(action)) {
            reloadEngine(generation);
            return wanted ? START_STICKY : START_NOT_STICKY;
        }
        if (wanted) return START_STICKY;
        boolean redelivered = (flags & (START_FLAG_RETRY | START_FLAG_REDELIVERY)) != 0;
        boolean explicit = ACTION_START.equals(action) && !redelivered;
        boolean resume = recoveryPrefs().getBoolean(WANTED, false);
        if (VpnService.prepare(this) != null || (!resume && (intent == null || ACTION_RESUME.equals(action) || redelivered))) {
            if (ACTION_RESUME.equals(action)) enterForeground();
            stopConnection(null);
            return START_NOT_STICKY;
        }
        wanted = true;
        state = State.STARTING;
        lastError = "";
        enterForeground();
        long token = ++generation;
        if (resume && !explicit) {
            recoverIfCurrent(token, "VPN 程序重新啟動");
        } else {
            recoveryPrefs().edit().putBoolean(WANTED, true).remove(ATTEMPTS).remove(LAST_ATTEMPT).commit();
            startEngine(token, false);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(wakeReceiver);
        wanted = false;
        ++generation;
        cancelPendingWork();
        checks.shutdownNow();
        submit(() -> {
            closeEngine();
            lease.close();
        });
        if (state != State.FAILED) state = State.STOPPED;
        super.onDestroy();
    }

    @Override
    public void onRevoke() {
        main.post(() -> {
            AppLogger.log(this, "WARN", "系統撤銷 VPN 權限");
            stopConnection(null);
        });
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(state == State.RUNNING ? "已驗證 · " + direction()
                        : state == State.DIRECT_UNVERIFIED ? direction() + " · 出口待驗證" : state.label)
                .setOnlyAlertOnce(true)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pending)
                .setOngoing(true)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.vpn_channel_name), NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }
}
