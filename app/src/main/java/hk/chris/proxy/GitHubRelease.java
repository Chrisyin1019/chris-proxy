package hk.chris.proxy;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** The public channel accepts one ARM64 asset from this repository's latest stable release. */
final class GitHubRelease {
    private static final String REPO = "Chrisyin1019/chris-proxy";
    static final String API = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String DOWNLOAD = "https://github.com/" + REPO + "/releases/download/";
    private static final String CDN = "release-assets.githubusercontent.com";
    private static final Pattern VERSION = Pattern.compile("(?:0|[1-9][0-9]{0,8})(?:[.](?:0|[1-9][0-9]{0,8})){2}");

    final String version, sha256, notes;
    final long size;
    final URL url;

    private GitHubRelease(String version, String sha256, long size, URL url, String notes) {
        this.version = version;
        this.sha256 = sha256;
        this.size = size;
        this.url = url;
        this.notes = notes;
    }

    static GitHubRelease parse(JSONObject release) throws Exception {
        String tag = release.getString("tag_name");
        if (!Boolean.FALSE.equals(release.opt("draft")) || !Boolean.FALSE.equals(release.opt("prerelease"))
                || !tag.startsWith("v") || !VERSION.matcher(tag.substring(1)).matches())
            throw new IOException("GitHub 正式版標籤無效");
        String version = tag.substring(1);
        String name = "Chris-Proxy-" + version + "-arm64.apk";
        String exact = DOWNLOAD + tag + "/" + name;
        JSONArray assets = release.getJSONArray("assets");
        JSONObject apk = null;
        for (int i = 0; i < assets.length(); ++i) {
            JSONObject item = assets.getJSONObject(i);
            if (!name.equals(item.optString("name"))) continue;
            if (apk != null) throw new IOException("GitHub 正式版有重複的安裝檔");
            apk = item;
        }
        if (apk == null || !"uploaded".equals(apk.optString("state"))
                || !exact.equals(apk.optString("browser_download_url")))
            throw new IOException("找不到此版本的 GitHub ARM64 正式安裝檔");
        String digest = apk.optString("digest");
        long size = apk.optLong("size", -1);
        if (size <= 0 || size > ApkTransfer.LIMIT || !digest.matches("sha256:[0-9a-f]{64}"))
            throw new IOException("GitHub 安裝檔大小或 SHA-256 無效");
        String notes = release.isNull("body") ? "" : release.getString("body").trim();
        if (notes.length() > 1600) notes = notes.substring(0, 1600) + "…";
        return new GitHubRelease(version, digest.substring(7), size, new URL(exact), notes);
    }

    // GitHub does not report Android versionCode. Verify the signed APK's code before installation.
    boolean newerThan(String installed) throws IOException {
        if (installed == null || !VERSION.matcher(installed).matches())
            throw new IOException("無法判斷已安裝版本");
        String[] a = version.split("[.]"), b = installed.split("[.]");
        for (int i = 0; i < 3; ++i) {
            int diff = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (diff != 0) return diff > 0;
        }
        return false;
    }

    static URL assetRedirect(String location) throws IOException {
        try {
            URI uri = new URI(location == null ? "" : location);
            if ("https".equals(uri.getScheme()) && CDN.equals(uri.getRawAuthority())
                    && uri.getRawFragment() == null
                    && uri.getRawPath().matches("/github-production-release-asset/1460095926/[a-zA-Z0-9-]+"))
                return uri.toURL();
        } catch (java.net.URISyntaxException ignored) {
            // Never include a temporary signed URL in a message.
        }
        throw new IOException("GitHub 安裝檔轉址不符合專案來源");
    }
}
