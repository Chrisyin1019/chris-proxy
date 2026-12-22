package hk.chris.proxy;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ProfileStorageDeviceTest {
    private final Context app = new ContextWrapper(ApplicationProvider.getApplicationContext()) {
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences("audit_fixture_" + name, mode);
        }
    };
    private final SharedPreferences prefs = app.getSharedPreferences("proxy_profiles", 0);
    private static final String NODE = "hy2://sample@test.invalid:443/#demo";
    private static final String WG = "[Interface]\nPrivateKey = fixture\n\n[Peer]\nPublicKey = fixture";

    @Test public void unreadableCiphertextSurvivesAppendAndReplace() {
        String unreadable = "unreadable-test-fixture";
        prefs.edit().putString("encrypted_data", unreadable).commit();
        try {
            assertThrows(IllegalStateException.class, () -> ProxyProfileStore.add(app, ProxyProfileParser.parse(NODE)));
            assertThrows(IllegalStateException.class, () -> ProxyProfileStore.replace(app, Collections.emptyList()));
            assertEquals(unreadable, prefs.getString("encrypted_data", null));
        } finally {
            prefs.edit().clear().commit();
        }
    }

    @Test public void legacyWireGuardKeepsIdentityAcrossMigration() {
        prefs.edit().putString("encrypted_data", ProxyProfileStore.seal(WG + "\n\n" + NODE)).commit();
        try {
            String oldId = ProxyProfileParser.parse(WG).id();
            assertEquals(oldId, ProxyProfileStore.readProfiles(app).get(0).id());
            ProxyProfileStore.add(app, ProxyProfileParser.parse("wg://fixture"));
            List<ProxyProfile> current = ProxyProfileStore.readProfiles(app);
            assertEquals(3, current.size());
            assertEquals(oldId, current.get(0).id());
            assertEquals(WG, current.get(0).rawConfig);
            assertTrue(ProxyProfileStore.unseal(prefs.getString("encrypted_data", "")).startsWith("v2:"));
        } finally {
            prefs.edit().clear().commit();
        }
    }

    @Test public void invalidRuleSetIdLeavesExistingNodesIntact() throws Exception {
        String initial = ProxyProfileStore.seal(NODE);
        prefs.edit().putString("encrypted_data", initial).commit();
        try {
            JSONObject candidate = new JSONObject(TransferBundle.build(app));
            candidate.put("nodes", new JSONArray()).put("ruleSets",
                    new JSONArray().put(new JSONObject().put("id", "invalid")));
            assertThrows(IllegalArgumentException.class, () -> TransferBundle.apply(app, candidate, true));
            assertEquals(initial, prefs.getString("encrypted_data", null));
        } finally {
            prefs.edit().clear().commit();
        }
    }
}
