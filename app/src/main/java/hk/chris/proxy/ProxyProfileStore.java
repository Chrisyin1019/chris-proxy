package hk.chris.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Keystore-backed at-rest storage. SharedPreferences contains ciphertext only. */
public final class ProxyProfileStore {
    private static final String PREFS = "proxy_profiles";
    private static final String DATA = "encrypted_data";
    private static final String SELECTED = "selected_index";
    private static final String KEY_ALIAS = "chrisproxy.profile.aes.v1";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";

    private ProxyProfileStore() {}

    public static List<ProxyProfile> load(Context context) {
        try {
            return readProfiles(context);
        } catch (IllegalStateException e) {
            return new ArrayList<>();
        }
    }

    static List<ProxyProfile> readProfiles(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String packed = prefs.getString(DATA, "");
        if (packed == null || packed.isEmpty()) return new ArrayList<>();
        try {
            return decodeProfiles(decrypt(packed));
        } catch (Exception e) {
            throw new IllegalStateException("無法讀取已加密節點，已保留原資料", e);
        }
    }

    static List<ProxyProfile> decodeProfiles(String clear) throws org.json.JSONException {
        ArrayList<ProxyProfile> result = new ArrayList<>();
        if (clear.startsWith("v2:")) {
            org.json.JSONArray records = new org.json.JSONArray(clear.substring(3));
            for (int i = 0; i < records.length(); i++) result.add(ProxyProfileParser.parse(records.getString(i)));
        } else if (!clear.isEmpty()) {
            // Legacy records were joined with two LFs. Internal WireGuard sections
            // and comments belong to the current record, including their newlines.
            StringBuilder record = new StringBuilder();
            boolean wireguard = false;
            for (String block : clear.split("\\n\\n", -1)) {
                boolean startsRecord;
                try {
                    ProxyProfile.detect(block);
                    startsRecord = true;
                } catch (IllegalArgumentException e) {
                    startsRecord = false;
                }
                if (startsRecord && record.length() > 0) {
                    result.add(ProxyProfileParser.parse(record.toString()));
                    record.setLength(0);
                } else if (!startsRecord && !wireguard) {
                    throw new IllegalArgumentException("舊版節點格式無法讀取");
                }
                if (startsRecord) wireguard = block.toLowerCase(java.util.Locale.ROOT).contains("[interface]");
                if (record.length() > 0) record.append("\n\n");
                record.append(block);
            }
            result.add(ProxyProfileParser.parse(record.toString()));
        }
        return result;
    }

    public static synchronized void add(Context context, ProxyProfile profile) {
        List<ProxyProfile> profiles = readProfiles(context);
        profiles.add(profile);
        replace(context, profiles);
    }

    public static synchronized void replace(Context context, List<ProxyProfile> profiles) {
        readProfiles(context); // Every writer must be able to read the previous ciphertext.
        WarpConfig.validateLinks(profiles);
        org.json.JSONArray records = new org.json.JSONArray();
        for (ProxyProfile profile : profiles) records.put(profile.rawConfig);
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int selected = Math.max(0, Math.min(prefs.getInt(SELECTED, 0), profiles.size() - 1));
            prefs.edit().putString(DATA, encrypt("v2:" + records)).putInt(SELECTED, selected).apply();
        } catch (Exception e) {
            throw new IllegalStateException("無法使用 Android Keystore 加密保存節點", e);
        }
    }

    static synchronized void setWarpUpstream(Context context, String id, String via) {
        List<ProxyProfile> profiles = readProfiles(context);
        for (int i = 0; i < profiles.size(); i++) {
            ProxyProfile profile = profiles.get(i);
            if (profile.id().equals(id) && WarpConfig.via(profile.rawConfig) != null) {
                profiles.set(i, ProxyProfileParser.parse(WarpConfig.withVia(profile.rawConfig, via)));
                replace(context, profiles);
                return;
            }
        }
        throw new IllegalStateException("WARP 節點已移除");
    }

    /** Removes one node and keeps the node in use pointing at the same entry. */
    public static synchronized void remove(Context context, int index) {
        List<ProxyProfile> profiles = load(context);
        if (index < 0 || index >= profiles.size()) return;
        int selected = selectedIndex(context);
        profiles.remove(index);
        replace(context, profiles);
        if (index < selected) setSelectedIndex(context, selected - 1);
        else if (index == selected) setSelectedIndex(context, 0);
    }

    public static int selectedIndex(Context context) {
        int selected = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(SELECTED, 0);
        List<ProxyProfile> profiles = load(context);
        return profiles.isEmpty() ? 0 : Math.max(0, Math.min(selected, profiles.size() - 1));
    }

    public static void setSelectedIndex(Context context, int index) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(SELECTED, Math.max(0, index)).apply();
    }

    public static ProxyProfile selected(Context context) {
        List<ProxyProfile> profiles = load(context);
        int index = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(SELECTED, 0);
        return profiles.isEmpty() ? null : profiles.get(Math.max(0, Math.min(index, profiles.size() - 1)));
    }

    /** Plaintext is returned only for an explicit user-selected export operation. */
    public static String exportPlaintext(Context context) {
        StringBuilder clear = new StringBuilder();
        for (ProxyProfile item : readProfiles(context)) {
            if (clear.length() > 0) clear.append("\n\n");
            clear.append(item.rawConfig);
        }
        return clear.toString();
    }

    /** Keystore AES-GCM for other secrets at rest (subscription URLs carry tokens). */
    static String seal(String clear) {
        try {
            return encrypt(clear);
        } catch (Exception e) {
            throw new IllegalStateException("無法使用 Android Keystore 加密", e);
        }
    }

    static String unseal(String packed) {
        try {
            return decrypt(packed);
        } catch (Exception e) {
            throw new IllegalStateException("無法讀取已加密訂閱", e);
        }
    }

    private static String encrypt(String clear) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getKey(true));
        byte[] encrypted = cipher.doFinal(clear.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        packed.write(cipher.getIV().length);
        packed.write(cipher.getIV());
        packed.write(encrypted);
        return Base64.getEncoder().encodeToString(packed.toByteArray());
    }

    private static String decrypt(String packedText) throws Exception {
        byte[] packed = Base64.getDecoder().decode(packedText);
        int ivLength = packed[0] & 0xff;
        byte[] iv = java.util.Arrays.copyOfRange(packed, 1, 1 + ivLength);
        byte[] encrypted = java.util.Arrays.copyOfRange(packed, 1 + ivLength, packed.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getKey(false), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    private static synchronized SecretKey getKey(boolean create) throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) keyStore.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        if (!create) throw new java.security.KeyStoreException("節點金鑰不存在");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
