package hk.chris.proxy;

import static org.junit.Assert.*;
import org.junit.Test;

public class VpnExclusionsTest {
    @Test public void onlyOneExplicitPackage() {
        String self = "hk.chris.proxy", pkg = "example.panel";
        assertTrue(VpnExclusions.singlePackage(self, pkg, new String[]{pkg}));
        assertFalse(VpnExclusions.singlePackage(self, pkg, new String[]{pkg, "other.app"}));
        assertFalse(VpnExclusions.singlePackage(self, self, new String[]{self}));
        assertFalse(VpnExclusions.singlePackage(self, pkg, new String[]{"other.app"}));
        assertFalse(VpnExclusions.singlePackage(self, pkg, null));
    }
    @Test public void requireSameSigner() {
        assertTrue(VpnExclusions.matches("one", "one"));
        assertFalse(VpnExclusions.matches("one", "two"));
        assertFalse(VpnExclusions.matches("", ""));
        assertFalse(VpnExclusions.matches(null, "one"));
    }
}
