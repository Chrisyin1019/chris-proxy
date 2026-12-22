package hk.chris.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.VpnService;
import android.os.Build;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Device-local exceptions. Kept out of rule imports, exports and histories. */
final class VpnExclusions {
    private VpnExclusions() {}
    private static SharedPreferences store(Context c) {
        return c.getSharedPreferences("vpn_local_exclusions", Context.MODE_PRIVATE);
    }
    static List<String> packages(Context c) {
        List<String> result = new ArrayList<>(store(c).getAll().keySet());
        Collections.sort(result);
        return result;
    }

    // VpnService excludes a whole UID. Never expand a choice to other apps.
    static boolean singlePackage(String self, String pkg, String[] owners) {
        return pkg != null && !pkg.isEmpty() && !pkg.equals(self)
                && owners != null && owners.length == 1 && pkg.equals(owners[0]);
    }

    @SuppressWarnings("deprecation")
    static String identity(Context c, String pkg) {
        try {
            PackageManager pm = c.getPackageManager();
            PackageInfo info = pm.getPackageInfo(pkg, Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES);
            if (info.applicationInfo == null || !singlePackage(c.getPackageName(), pkg,
                    pm.getPackagesForUid(info.applicationInfo.uid))) return "";
            Signature[] certs = Build.VERSION.SDK_INT >= 28
                    ? (info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners())
                    : info.signatures;
            if (certs == null || certs.length != 1) return "";
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(certs[0].toByteArray());
            return android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP);
        } catch (PackageManager.NameNotFoundException | SecurityException | NoSuchAlgorithmException e) {
            return "";
        }
    }

    static boolean matches(String stored, String actual) {
        return stored != null && !stored.isEmpty() && stored.equals(actual);
    }

    static boolean add(Context c, String pkg, String expected) {
        if (!matches(expected, identity(c, pkg))) return false;
        store(c).edit().putString(pkg, expected).apply();
        return true;
    }
    static void remove(Context c, String pkg) {
        store(c).edit().remove(pkg).apply();
    }
    static boolean valid(Context c, String pkg) {
        return matches(store(c).getString(pkg, ""), identity(c, pkg));
    }
    static void configure(Context c, VpnService.Builder builder) {
        for (String pkg : packages(c)) {
            if (!valid(c, pkg)) continue;
            try {
                builder.addDisallowedApplication(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
                // App disappeared during tunnel setup. Keep all other apps routed.
            }
        }
    }
}
