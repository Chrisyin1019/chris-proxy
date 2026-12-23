package hk.chris.proxy;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class GitHubReleaseTest {
    private static final String CDN = "https://release-assets.githubusercontent.com/github-production-release-asset/1460095926/abc-123";
    private static final String HASH = "a".repeat(64);
    private static final String NAME = "Chris-Proxy-1.5.10-arm64.apk";
    private static final String URL = "https://github.com/Chrisyin1019/chris-proxy/releases/download/v1.5.10/" + NAME;

    private JSONObject apk() throws Exception {
        return new JSONObject().put("name", NAME).put("state", "uploaded")
                .put("browser_download_url", URL).put("size", 32000000).put("digest", "sha256:" + HASH);
    }
    private JSONObject release(JSONObject apk) throws Exception {
        return new JSONObject().put("tag_name", "v1.5.10").put("draft", false)
                .put("prerelease", false).put("body", "測試")
                .put("assets", new JSONArray().put(new JSONObject().put("name", "SHA256SUMS")).put(apk));
    }

    @Test public void stableUsesNumericComponentsAndExactAsset() throws Exception {
        GitHubRelease r = GitHubRelease.parse(release(apk()));
        assertEquals(HASH, r.sha256);
        assertEquals(URL, r.url.toString());
        assertEquals(32000000, r.size);
        assertTrue(r.newerThan("1.5.9"));
        assertFalse(r.newerThan("1.5.10"));
        assertFalse(r.newerThan("1.6.0"));
        assertFalse(r.newerThan("2.0.0"));
        assertThrows(IOException.class, () -> r.newerThan("1.5"));
    }

    @Test public void noDraftsPreviewsOrAmbiguousAssets() throws Exception {
        for (String flag : new String[]{"draft", "prerelease"})
            assertThrows(IOException.class, () -> GitHubRelease.parse(release(apk()).put(flag, true)));
        for (String tag : new String[]{"1.5.10", "v1.5.010", "v1.5.10-beta", "v1.5.11", "v../"})
            assertThrows(IOException.class, () -> GitHubRelease.parse(release(apk()).put("tag_name", tag)));
        JSONObject repeated = release(apk());
        repeated.getJSONArray("assets").put(apk());
        assertThrows(IOException.class, () -> GitHubRelease.parse(repeated));
    }

    @Test public void rejectsWrongSourceOrBadIntegrity() throws Exception {
        for (JSONObject asset : new JSONObject[]{apk().put("name", "other.apk"),
                apk().put("browser_download_url", URL + "?ref=other"),
                apk().put("browser_download_url", URL.replace("Chrisyin1019", "other")),
                apk().put("state", "starter"), apk().put("digest", JSONObject.NULL),
                apk().put("digest", "sha256:invalid"), apk().put("size", 0),
                apk().put("size", ApkTransfer.LIMIT + 1)})
            assertThrows(IOException.class, () -> GitHubRelease.parse(release(asset)));
    }

    @Test public void onlySignedAssetHostAndRepositoryPathAreAllowed() throws Exception {
        assertEquals(CDN + "?q=a%2Fb", GitHubRelease.assetRedirect(CDN + "?q=a%2Fb").toString());
        for (String bad : new String[]{null, "", CDN.replace("https:", "http:"), CDN+"#fragment",
                CDN.replace("1460095926", "99"), CDN.replace(".com/", ".com.example.org/"),
                CDN.replace(".com/", ".com:8443/"), CDN.replace("https://", "https://user@"),
                CDN + "/../x", "https://github.com/", "//example.org/"})
            assertThrows(IOException.class, () -> GitHubRelease.assetRedirect(bad));
    }
}
