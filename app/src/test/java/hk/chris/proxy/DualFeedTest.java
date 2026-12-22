package hk.chris.proxy;

import org.junit.Test;
import static org.junit.Assert.*;

public class DualFeedTest {
    @Test public void mirrorsRequireExplicitHttpsDirectories() {
        assertEquals("https://example.org/", DualFeed.primaryRoot("https://example.org/assets/chris-proxy.json"));
        assertEquals("https://example.org/static/", DualFeed.mirrorRoot("https://example.org/static/"));
        for (String bad : new String[]{"", "http://example.org/", "https://user@example.org/",
                "https://example.org/files", "https://example.org/?query=/", "https://example.org/../"}) {
            assertEquals("", DualFeed.mirrorRoot(bad));
        }
        assertFalse(DualFeed.enabledFor(""));
        assertEquals("", DualFeed.primaryRoot("https://example.org/custom.json"));
    }
}
