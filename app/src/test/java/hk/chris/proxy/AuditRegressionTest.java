package hk.chris.proxy;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class AuditRegressionTest {
    @Test public void mixedNodePastePreservesWireGuardBoundaries() {
        String wg = "[Interface]\nPrivateKey = fixture\n\n[Peer]\nPublicKey = fixture";
        List<ProxyProfile> nodes = ProxyProfileParser.parseMany(wg + "\n\n" + wg + "\n\nwg://example");
        assertEquals(3, nodes.size());
        assertEquals(wg, nodes.get(0).rawConfig);
        assertEquals(wg, nodes.get(1).rawConfig);
    }

    @Test public void acceptsOnlyHttpsDownloadTargets() {
        assertTrue(RuleSetStore.isHttpsUrl("HTTPS://example.org/list"));
        assertFalse(RuleSetStore.isHttpsUrl("http://example.org/list"));
        assertFalse(RuleSetStore.isHttpsUrl("https:///list"));
    }

    @Test public void nodeWarningTracksEffectiveTlsConfig() {
        assertTrue(SingBoxConfig.skipsCertificateVerification(ProxyProfileParser.parse(
                "hy2://fixture@test.invalid:443/?skip-cert-verify=1")));
        assertFalse(SingBoxConfig.skipsCertificateVerification(ProxyProfileParser.parse(
                "hy2://fixture@test.invalid:443/?insecure=0")));
        assertFalse(SingBoxConfig.skipsCertificateVerification(ProxyProfileParser.parse(
                "vless://fixture@test.invalid:443/?security=none&insecure=1")));
    }
}
