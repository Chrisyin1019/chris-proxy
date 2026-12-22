package hk.chris.proxy;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;

/** Fixed release origins only. Never inherit an account, subscription or node URL. */
final class DualFeed {
    private static final String FEED = "chris-proxy.json";
    private static final String PATH = "assets/" + FEED;
    private static final String PUBLIC = primaryRoot(BuildConfig.DEFAULT_UPDATE_URL);
    private static final String NAS = mirrorRoot(BuildConfig.UPDATE_MIRROR_ROOT);

    static String primaryRoot(String value) {
        if (value == null || !value.endsWith(PATH)) return "";
        String base = value.substring(0, value.length() - PATH.length());
        return mirrorRoot(base);
    }

    static String mirrorRoot(String value) {
        if (value == null || !value.endsWith("/")) return "";
        try {
            URL url = UpdatePolicy.checkedUrl(value);
            if (url.getQuery() != null || !url.toExternalForm().equals(value)) return "";
            return value;
        } catch (Exception invalid) { return ""; }
    }

    static boolean enabledFor(String feed) {
        return !PUBLIC.isEmpty() && !NAS.isEmpty() && !PUBLIC.equals(NAS) && (PUBLIC + PATH).equals(feed);
    }

    static boolean isMirror(URL site) {
        return !NAS.isEmpty() && (NAS + "updates/" + FEED).equals(site.toExternalForm());
    }

    private static final String APP = "hk.chris.proxy";
    private static final String PREFIX = "Chris-Proxy-";
    private static final String PLATFORM = "proxy";
    private static final long LIMIT = 128L << 20;

    interface Reader { JSONObject read(URL url) throws Exception; }
    interface Check { void run() throws Exception; }

    static JSONObject read(URL url) throws Exception {
        HttpURLConnection c = (HttpURLConnection)url.openConnection();
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(5000);
        c.setReadTimeout(6000);
        try {
            if (c.getResponseCode() != 200) throw new IOException("更新站無法使用");
            try (InputStream in = c.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (out.size() + n > 32768 || Thread.currentThread().isInterrupted())
                        throw new IOException("更新清單過大或已取消");
                    out.write(buffer, 0, n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally { c.disconnect(); }
    }

    static JSONObject validate(JSONObject m, boolean nas) throws Exception {
        if (PUBLIC.isEmpty() || NAS.isEmpty()) throw new IOException("未設定更新來源");
        String version = m.getString("version");
        String file = PREFIX + version + ".apk";
        String address = m.getString("url");
        long size = m.getLong("size");
        if (!version.matches("[0-9]+[.][0-9]+[.][0-9]+") || !APP.equals(m.getString("package"))
                || (!PLATFORM.isEmpty() && !PLATFORM.equals(m.getString("platform")))
                || m.getLong("versionCode") <= 0 || size <= 0 || size > LIMIT
                || !m.getString("sha256").matches("[a-fA-F0-9]{64}")
                || !Boolean.FALSE.equals(m.opt("containsNodeData")))
            throw new IOException("無效的更新資料");
        String exact = (nas ? NAS + "downloads/" : PUBLIC) + file;
        if (!address.equals(exact))
            throw new IOException("安裝檔來源不符");
        return m.put("url", exact);
    }

    static JSONObject latest(Reader reader, Check check) throws Exception {
        check.run();
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "release-feed");
            t.setDaemon(true);
            return t;
        });
        CompletionService<JSONObject> results = new ExecutorCompletionService<>(pool);
        try {
            results.submit(() -> validate(reader.read(new URL(PUBLIC + "assets/" + FEED)), false));
            results.submit(() -> validate(reader.read(new URL(NAS + "updates/" + FEED)), true));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            JSONObject best = null;
            int left = 2;
            while (left > 0 && System.nanoTime() < end) {
                check.run();
                Future<JSONObject> f = results.poll(150, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                --left;
                JSONObject m;
                try { m = f.get(); } catch (ExecutionException unavailable) { continue; }
                long code = m.getLong("versionCode");
                if (best != null && best.getLong("versionCode") == code &&
                        (!m.getString("sha256").equalsIgnoreCase(best.getString("sha256"))
                         || !m.getString("version").equals(best.getString("version"))))
                    throw new IOException("兩站版本內容不一致，請稍後重試");
                if (best == null || code > best.getLong("versionCode")) best = m;
                end = Math.min(end, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500));
            }
            check.run();
            if (best == null) throw new IOException("無法取得有效更新清單，請確認網路或更新站設定");
            return best;
        } finally { pool.shutdownNow(); }
    }

    // The alternate file must match the already selected digest and version.
    static String[] downloads(String url) throws IOException {
        String privatePrefix = NAS + "downloads/";
        boolean nas = url.startsWith(privatePrefix);
        if (!nas && !url.startsWith(PUBLIC)) throw new IOException("未知的更新站");
        String name = url.substring(nas ? privatePrefix.length() : PUBLIC.length());
        if (!name.matches(java.util.regex.Pattern.quote(PREFIX) + "[0-9]+[.][0-9]+[.][0-9]+[.]apk"))
            throw new IOException("無效的安裝檔路徑");
        return new String[]{url, (nas ? PUBLIC : privatePrefix) + name};
    }
}
