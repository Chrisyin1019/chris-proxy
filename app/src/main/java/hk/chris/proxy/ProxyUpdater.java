package hk.chris.proxy;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

final class ProxyUpdater {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static final UpdateFeed FEED = new UpdateFeed(SystemClock::elapsedRealtime);
    private final AppCompatActivity activity;
    private final ActivityResultLauncher<Intent> permission;
    private Job active;
    private File pendingInstall;

    ProxyUpdater(AppCompatActivity activity) {
        this.activity = activity;
        String stateKey = "chris-proxy-update-install";
        Bundle saved = activity.getSavedStateRegistry().consumeRestoredStateForKey(stateKey);
        String name = saved == null ? null : saved.getString("file");
        if (name != null && name.matches("[0-9a-f]{64}\\.apk")) {
            pendingInstall = new File(new File(activity.getCacheDir(), "updates"), name);
        }
        activity.getSavedStateRegistry().registerSavedStateProvider(stateKey, () -> {
            Bundle state = new Bundle();
            if (pendingInstall != null) state.putString("file", pendingInstall.getName());
            return state;
        });
        permission = activity.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            File apk = pendingInstall;
            pendingInstall = null;
            if (apk == null || !alive()) return;
            if (activity.getPackageManager().canRequestPackageInstalls()) install(apk);
            else toast("已取消安裝，驗證完成的更新已保留");
        });
        activity.getLifecycle().addObserver((LifecycleEventObserver) (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY && active != null) active.cancel();
        });
    }

    private boolean alive() { return !activity.isFinishing() && !activity.isDestroyed(); }
    private MaterialAlertDialogBuilder dialog() { return new MaterialAlertDialogBuilder(activity); }
    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show(); }

    private interface Work { Runnable run(Job job) throws Exception; }

    /** One window, connection and cancellation token per operation. All window operations run on main. */
    private final class Job implements ApkTransfer.Request, UpdateFeed.Request {
        URL url;
        final UpdateUiGate gate = new UpdateUiGate(ProxyUpdater.this::alive, activity::runOnUiThread, BUSY);
        volatile boolean cancelled;
        private HttpURLConnection socket;
        private AlertDialog window;
        private TextView label;
        private LinearProgressIndicator bar;
        private long lastUi;
        private String phase = "";

        Job(URL url) { this.url = url; }

        public HttpURLConnection open() throws IOException {
            return connect(url);
        }

        public HttpURLConnection redirect(String location) throws IOException {
            if (!UpdatePolicy.usesGitHub()) throw new IOException("不允許更新站轉址");
            return connect(GitHubRelease.assetRedirect(location));
        }

        private synchronized HttpURLConnection connect(URL address) throws IOException {
            check();
            HttpURLConnection c = (HttpURLConnection) address.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setUseCaches(false);
            c.setRequestProperty("Accept-Encoding", "identity");
            if (UpdatePolicy.usesGitHub()) {
                c.setRequestProperty("User-Agent", "Chris-Proxy-Android");
                if (GitHubRelease.API.equals(address.toExternalForm()))
                    c.setRequestProperty("Accept", "application/vnd.github+json");
            }
            socket = c;
            return c;
        }

        public void close(HttpURLConnection c) {
            synchronized (this) { if (socket == c) socket = null; }
            c.disconnect();
        }

        public void check() throws InterruptedIOException {
            if (cancelled) throw new InterruptedIOException("已取消");
        }

        void cancel() {
            final HttpURLConnection c;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                c = socket;
                socket = null;
            }
            if (active == this) active = null;
            gate.cancel(this::dismiss);
            if (c != null) new Thread(c::disconnect, "proxy-update-cancel").start();
        }

        void dismiss() { if (window != null && window.isShowing()) window.dismiss(); }

        public void progress(String next, long done, long total) {
            long now = SystemClock.elapsedRealtime();
            if (phase.equals(next) && now - lastUi < 200 && done != total) return;
            lastUi = now;
            phase = next;
            gate.progress(() -> {
                if (!window.isShowing()) return;
                if (bar.isIndeterminate() && total > 0) bar.setProgressCompat(0, false);
                if (total > 0) {
                    int percent = (int)(100 * done / total);
                    bar.setProgressCompat(percent, false);
                    label.setText(next + "  " + percent + "%\n" + size(done) + " / " + size(total));
                } else {
                    label.setText(next + "  " + size(done));
                }
            });
        }

        void start(String title, Work work) {
            if (!gate.begin()) { if (alive()) toast("更新作業進行中"); return; }
            active = this;
            LinearLayout content = new LinearLayout(activity);
            content.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(activity.getResources().getDisplayMetrics().density * 24);
            content.setPadding(pad, pad / 2, pad, pad / 2);
            label = new TextView(activity);
            label.setText("正在連線…");
            label.setPadding(0, 0, 0, pad / 2);
            bar = new LinearProgressIndicator(activity);
            bar.setIndeterminate(true);
            content.addView(label);
            content.addView(bar);
            window = dialog().setTitle(title).setView(content)
                    .setNegativeButton("取消", (d, w) -> cancel())
                    .setOnCancelListener(d -> cancel()).create();
            if (!show(window)) { cancel(); return; }
            new Thread(() -> {
                Runnable result;
                try {
                    check();
                    result = work.run(this);
                } catch (Exception e) {
                    String detail = e.getMessage();
                    result = () -> error(detail == null ? "請檢查網路後再試一次。" : detail);
                }
                gate.complete(() -> {
                    if (active == this) active = null;
                    dismiss();
                }, result);
            }, "proxy-update").start();
        }
    }

    void check() { check(null); }

    void check(String custom) {
        boolean github = UpdatePolicy.usesGitHub();
        String feed = github || custom == null || custom.trim().isEmpty()
                ? UpdatePolicy.getUpdateUrl(activity) : custom.trim();
        if (feed.isEmpty()) { error("請先在設定中填寫更新伺服器網址。"); return; }
        try {
            new Job(UpdatePolicy.checkedUrl(feed)).start(github ? "檢查 GitHub Releases" : "檢查更新", job -> {
                PackageInfo installed = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
                if (github) {
                    UpdateFeed.Response data = FEED.read(job.url, job);
                    GitHubRelease release = GitHubRelease.parse(new JSONObject(data.body));
                    data.remember();
                    if (!release.newerThan(installed.versionName))
                        return () -> toast("目前已是最新版本 " + installed.versionName);
                    return offer(installed.versionName, release.version, release.notes, release.url,
                            0, release.size, release.sha256, false, release);
                }
                boolean official = DualFeed.enabledFor(feed);
                UpdateFeed.Response response = official ? null : FEED.read(job.url, job);
                JSONObject manifest = official ? DualFeed.latest(site -> {
                    UpdateFeed.Response data = FEED.read(site, new Job(site));
                    JSONObject checked = DualFeed.validate(new JSONObject(data.body), DualFeed.isMirror(site));
                    data.remember();
                    return checked;
                }, job::check) : new JSONObject(response.body);
                String pkg = manifest.optString("package", "");
                if (!pkg.isEmpty() && !activity.getPackageName().equals(pkg)) throw new IOException("更新資訊套件名稱不符");
                long code = manifest.getLong("versionCode");
                if (code <= 0) throw new IOException("更新版本無效");
                String hash = manifest.getString("sha256").toLowerCase(Locale.ROOT);
                if (!hash.matches("[0-9a-f]{64}")) throw new IOException("更新資訊缺少有效 SHA-256");
                URL url = official ? new URL(manifest.getString("url")) : UpdatePolicy.downloadUrl(manifest.getString("url"), feed);
                long bytes = manifest.has("size") ? manifest.getLong("size") : -1;
                if (manifest.has("size") && (bytes <= 0 || bytes > ApkTransfer.LIMIT)) throw new IOException("更新套件大小無效");
                if (response != null) response.remember();
                if (code <= version(installed)) return () -> toast("目前已是最新版本 " + installed.versionName);
                String version = manifest.optString("version", String.valueOf(code));
                return offer(installed.versionName, version, manifest.optString("notes"), url,
                        code, bytes, hash, official, null);
            });
        } catch (Exception e) { error("更新伺服器網址無效"); }
    }

    private String size(long bytes) { return Formatter.formatShortFileSize(activity, bytes); }

    private Runnable offer(String current, String version, String notes, URL url, long code, long bytes,
                           String hash, boolean official, GitHubRelease github) {
        String detail = current + " → " + version + (bytes > 0 ? " · 安裝檔 " + size(bytes) : "");
        return () -> show(dialog().setTitle("Chris Proxy " + version)
                .setMessage(notes.isEmpty() ? detail : detail + "\n\n" + notes)
                .setNegativeButton("稍後", null)
                .setPositiveButton("下載並安裝", (d, w) ->
                        download(url, code, bytes, hash, official, github)).create());
    }

    private void download(URL url, long code, long bytes, String hash, boolean official, GitHubRelease github) {
        new Job(url).start("準備更新", job -> {
            File dir = new File(activity.getCacheDir(), "updates");
            Files.createDirectories(dir.toPath());
            File apk = new File(dir, hash + ".apk");
            // Android can kill a process without running finally. Reclaim abandoned
            // downloads and obsolete cache files after a week.
            long cutoff = System.currentTimeMillis() - 7L * 86400000;
            File[] expired = dir.listFiles(f -> !f.equals(apk) && f.lastModified() < cutoff
                    && (f.getName().endsWith(".part") || f.getName().endsWith(".apk")));
            if (expired != null) for (File file : expired) file.delete();
            if (ApkTransfer.matches(job, apk, bytes, hash, new byte[256 << 10])) {
                verifyPackage(apk, code, github);
            } else {
                File part = File.createTempFile("proxy-", ".part", dir);
                try {
                    String[] sources = official ? DualFeed.downloads(url.toString()) : new String[]{url.toString()};
                    for (int index = 0; index < sources.length; ++index) {
                        job.check();
                        try {
                            job.url = new URL(sources[index]);
                            ApkTransfer.download(job, new File(activity.getApplicationInfo().sourceDir), part, bytes, hash);
                            break;
                        } catch (Exception failure) {
                            job.check();
                            if (index + 1 == sources.length) throw failure;
                        }
                    }
                    job.check();
                    verifyPackage(part, code, github);
                    job.check();
                    Files.move(part.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { part.delete(); }
            }
            return () -> install(apk);
        });
    }

    private void install(File apk) {
        if (!alive()) return;
        if (!apk.isFile()) { error("更新暫存已清除，請重新檢查更新"); return; }
        try {
            if (!activity.getPackageManager().canRequestPackageInstalls()) {
                show(dialog().setTitle("允許安裝更新").setMessage("請在系統設定允許這個來源。返回後會繼續安裝。")
                        .setNegativeButton("稍後", null).setPositiveButton("開啟設定", (d, w) -> {
                            pendingInstall = apk;
                            try { permission.launch(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName()))); }
                            catch (RuntimeException e) { pendingInstall = null; error("無法開啟安裝權限設定"); }
                        }).create());
                return;
            }
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", apk);
            activity.startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException e) { error("無法啟動系統安裝程式"); }
    }

    private boolean show(AlertDialog window) {
        if (!alive()) return false;
        try { window.show(); return true; }
        catch (android.view.WindowManager.BadTokenException | IllegalStateException e) { return false; }
    }

    private void error(String detail) {
        show(dialog().setTitle("更新未完成").setMessage(detail).setPositiveButton("關閉", null).create());
    }
    private void verifyPackage(File apk, long expected, GitHubRelease github) throws Exception {
        PackageManager pm = activity.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo current = pm.getPackageInfo(activity.getPackageName(), flags);
        PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (candidate == null || !activity.getPackageName().equals(candidate.packageName)
                || version(candidate) <= version(current)
                || (github == null ? version(candidate) != expected : !github.version.equals(candidate.versionName))) {
            throw new Exception("更新套件名稱或版本號無效");
        }
        if (!Arrays.equals(signers(current), signers(candidate))) {
            throw new Exception("更新套件簽名證書與現有 App 不符，已終止安裝");
        }
    }

    private static String[] signers(PackageInfo info) throws Exception {
        Signature[] signatures = Build.VERSION.SDK_INT >= 28
                ? info.signingInfo.getApkContentsSigners() : info.signatures;
        if (signatures == null || signatures.length == 0) throw new Exception("缺少簽名資訊");
        String[] result = new String[signatures.length];
        for (int i = 0; i < signatures.length; i++) {
            result[i] = hex(MessageDigest.getInstance("SHA-256").digest(signatures[i].toByteArray()));
        }
        Arrays.sort(result);
        return result;
    }

    private static long version(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) {
            result.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        }
        return result.toString();
    }

}
