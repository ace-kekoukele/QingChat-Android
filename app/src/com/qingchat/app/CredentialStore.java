package com.qingchat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 本地凭据保险箱：
 * - 每个 issued client_id + 已验证 subject 单独一条记录；
 * - 全部令牌（access/refresh/id）与账号元数据用 Android Keystore 的 AES-256-GCM 加密；
 * - 写入 noBackupFilesDir，临时文件 + 原子替换，失败时回滚内存状态；
 * - 不写日志、不进入系统备份。
 */
final class CredentialStore {

    private static final String KEY_ALIAS = "qingchat_vault_aes_gcm_v1";
    private static final String VAULT_FILE = "qingchat-vault.bin";
    private static final String PREFS_NAME = "qingchat_prefs";
    private static final String PREF_HOST_ID = "host_id";
    private static final byte[] MAGIC = {'Q', 'C', 'V', '1'};
    private static final int IV_LENGTH = 12;
    private static final int MAX_VAULT_BYTES = 4 * 1024 * 1024;

    private final Context context;
    private final File vaultFile;
    private final SharedPreferences prefs;
    private final List<Models.Account> accounts = new ArrayList<>();
    private String activeKey = "";
    private boolean loaded = false;
    private String loadWarning = "";

    CredentialStore(Context context) {
        this.context = context.getApplicationContext();
        this.vaultFile = new File(this.context.getNoBackupFilesDir(), VAULT_FILE);
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** 稳定 host ID：在首次登录前生成并持久化；不是凭据，但跨登录复用。 */
    synchronized String getHostId() {
        String existing = prefs.getString(PREF_HOST_ID, "");
        if (existing != null && !existing.isEmpty()) return existing;
        String generated = "urn:uuid:" + UUID.randomUUID();
        prefs.edit().putString(PREF_HOST_ID, generated).commit();
        return generated;
    }

    synchronized String getLoadWarning() {
        loadIfNeeded();
        return loadWarning;
    }

    synchronized Models.Account getActiveAccount() {
        loadIfNeeded();
        if (activeKey.isEmpty()) return null;
        return findLocked(activeKey);
    }

    synchronized List<Models.Account> getAccounts() {
        loadIfNeeded();
        List<Models.Account> out = new ArrayList<>();
        for (Models.Account a : accounts) out.add(a.snapshot());
        return out;
    }

    synchronized Models.Account findAccount(String key) {
        loadIfNeeded();
        return findLocked(key);
    }

    synchronized void upsertAndActivate(Models.Account account) throws AuthException {
        loadIfNeeded();
        if (account == null || account.key.isEmpty()) {
            throw new AuthException("账号记录无效", "invalid_account");
        }
        List<Models.Account> next = copiesLocked();
        Models.Account copy = account.snapshot();
        copy.hostId = getHostId();
        boolean replaced = false;
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).key.equals(copy.key)) {
                next.set(i, copy);
                replaced = true;
                break;
            }
        }
        if (!replaced) next.add(copy);
        commitLocked(next, copy.key);
    }

    synchronized void updateAccount(Models.Account account) throws AuthException {
        loadIfNeeded();
        if (account == null) throw new AuthException("账号记录无效", "invalid_account");
        List<Models.Account> next = copiesLocked();
        Models.Account copy = account.snapshot();
        copy.hostId = getHostId();
        boolean found = false;
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).key.equals(copy.key)) {
                next.set(i, copy);
                found = true;
                break;
            }
        }
        if (!found) throw new AuthException("找不到要更新的账号记录", "account_not_found");
        commitLocked(next, activeKey);
    }

    synchronized void setActive(String key) throws AuthException {
        loadIfNeeded();
        if (findIndexLocked(key) < 0) throw new AuthException("找不到账号记录", "account_not_found");
        commitLocked(copiesLocked(), key);
    }

    /** 退出登录/续期令牌失效：清除令牌与授权范围，保留账号/client 映射与 host ID。 */
    synchronized void clearTokens(String key) throws AuthException {
        loadIfNeeded();
        List<Models.Account> next = copiesLocked();
        int idx = -1;
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).key.equals(key)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return;
        Models.Account a = next.get(idx);
        a.idToken = "";
        a.accessToken = "";
        a.refreshToken = "";
        a.tokenType = "Bearer";
        a.expiresInSec = 0;
        a.expiresAtMs = 0;
        a.scopes = new LinkedHashSet<>();
        a.savedAt = "";
        a.earliestRefreshAt = "";
        next.set(idx, a);
        commitLocked(next, activeKey);
    }

    private Models.Account findLocked(String key) {
        int idx = findIndexLocked(key);
        return idx < 0 ? null : accounts.get(idx).snapshot();
    }

    private int findIndexLocked(String key) {
        if (key == null) return -1;
        for (int i = 0; i < accounts.size(); i++) {
            if (accounts.get(i).key.equals(key)) return i;
        }
        return -1;
    }

    private List<Models.Account> copiesLocked() {
        List<Models.Account> out = new ArrayList<>();
        for (Models.Account a : accounts) out.add(a.snapshot());
        return out;
    }

    private void commitLocked(List<Models.Account> next, String nextActive) throws AuthException {
        List<Models.Account> old = copiesLocked();
        String oldActive = activeKey;
        accounts.clear();
        accounts.addAll(next);
        activeKey = nextActive == null ? "" : nextActive;
        try {
            saveLocked();
        } catch (Exception e) {
            accounts.clear();
            accounts.addAll(old);
            activeKey = oldActive;
            throw new AuthException("无法安全保存登录凭据，请重试", "vault_save_failed");
        }
    }

    private void loadIfNeeded() {
        if (loaded) return;
        loaded = true;
        loadWarning = "";
        if (!vaultFile.exists()) return;
        try {
            if (vaultFile.length() <= 0 || vaultFile.length() > MAX_VAULT_BYTES) {
                throw new IllegalStateException("bad vault size");
            }
            byte[] raw = readAll(vaultFile);
            if (raw.length < MAGIC.length + 1 + IV_LENGTH + 16) throw new IllegalStateException("short vault");
            for (int i = 0; i < MAGIC.length; i++) {
                if (raw[i] != MAGIC[i]) throw new IllegalStateException("bad magic");
            }
            int ivLen = raw[MAGIC.length] & 0xff;
            if (ivLen != IV_LENGTH) throw new IllegalStateException("bad iv");
            int offset = MAGIC.length + 1;
            byte[] iv = new byte[ivLen];
            System.arraycopy(raw, offset, iv, 0, ivLen);
            offset += ivLen;
            byte[] ciphertext = new byte[raw.length - offset];
            System.arraycopy(raw, offset, ciphertext, 0, ciphertext.length);
            SecretKey key = getOrCreateKey(false);
            if (key == null) throw new IllegalStateException("no key");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(ciphertext);
            JSONObject obj = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            String loadedActive = obj.optString("activeKey", "");
            JSONArray arr = obj.optJSONArray("accounts");
            List<Models.Account> parsed = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject ao = arr.optJSONObject(i);
                    if (ao == null) continue;
                    Models.Account a = parseAccount(ao);
                    if (a != null) parsed.add(a);
                }
            }
            accounts.clear();
            accounts.addAll(parsed);
            activeKey = loadedActive;
            if (findIndexLocked(activeKey) < 0) activeKey = "";
        } catch (Exception e) {
            // 无法解密/解析时不保留半损坏状态；不记录任何密文或令牌内容。
            accounts.clear();
            activeKey = "";
            loadWarning = "本地登录凭据无法读取，已重置，请重新登录";
            try {
                //noinspection ResultOfMethodCallIgnored
                vaultFile.delete();
            } catch (Exception ignored) {
            }
        }
    }

    private Models.Account parseAccount(JSONObject o) {
        String subject = o.optString("subject", "");
        String clientId = o.optString("client_id", "");
        if (subject.isEmpty() || clientId.isEmpty()) return null;
        Models.Account a = new Models.Account();
        a.subject = subject;
        a.clientId = clientId;
        a.key = Models.accountKey(subject, clientId);
        a.email = o.optString("email", "");
        a.label = o.optString("label", "");
        a.issuer = o.optString("issuer", OAuthPkce.ISSUER);
        a.hostId = getHostId();
        a.idToken = o.optString("id_token", "");
        a.accessToken = o.optString("access_token", "");
        a.refreshToken = o.optString("refresh_token", "");
        a.tokenType = o.optString("token_type", "Bearer");
        a.expiresInSec = o.optLong("expires_in", 0);
        a.expiresAtMs = o.optLong("expires_at_ms", 0);
        a.savedAt = o.optString("saved_at", "");
        a.earliestRefreshAt = o.optString("earliest_refresh_at", "");
        a.lastUsedAtMs = o.optLong("last_used_at_ms", 0);
        Set<String> scopes = new LinkedHashSet<>();
        JSONArray scopeArr = o.optJSONArray("scopes");
        if (scopeArr != null) {
            for (int i = 0; i < scopeArr.length(); i++) {
                String s = scopeArr.optString(i, "");
                if (!s.isEmpty()) scopes.add(s);
            }
        }
        a.scopes = scopes;
        return a;
    }

    private void saveLocked() throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("activeKey", activeKey);
        JSONArray arr = new JSONArray();
        for (Models.Account a : accounts) {
            JSONObject o = new JSONObject();
            o.put("key", a.key);
            o.put("label", a.label);
            o.put("email", a.email);
            o.put("issuer", a.issuer);
            o.put("subject", a.subject);
            o.put("client_id", a.clientId);
            o.put("ext_agent_host_id", getHostId());
            o.put("id_token", a.idToken);
            o.put("access_token", a.accessToken);
            o.put("refresh_token", a.refreshToken);
            o.put("token_type", a.tokenType);
            o.put("expires_in", a.expiresInSec);
            o.put("expires_at_ms", a.expiresAtMs);
            JSONArray scopes = new JSONArray();
            if (a.scopes != null) for (String s : a.scopes) scopes.put(s);
            o.put("scopes", scopes);
            o.put("saved_at", a.savedAt);
            o.put("earliest_refresh_at", a.earliestRefreshAt);
            o.put("last_used_at_ms", a.lastUsedAtMs);
            arr.put(o);
        }
        root.put("accounts", arr);

        byte[] plain = root.toString().getBytes(StandardCharsets.UTF_8);
        SecretKey key = getOrCreateKey(true);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_LENGTH) throw new IllegalStateException("unexpected IV length");
        byte[] ciphertext = cipher.doFinal(plain);
        byte[] out = new byte[MAGIC.length + 1 + iv.length + ciphertext.length];
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
        out[MAGIC.length] = (byte) iv.length;
        System.arraycopy(iv, 0, out, MAGIC.length + 1, iv.length);
        System.arraycopy(ciphertext, 0, out, MAGIC.length + 1 + iv.length, ciphertext.length);

        File dir = vaultFile.getParentFile();
        if (dir != null && !dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File tmp = new File(dir, VAULT_FILE + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(out);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Exception ignored) {
            }
        }
        try {
            Files.move(tmp.toPath(), vaultFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception atomicFailed) {
            Files.move(tmp.toPath(), vaultFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
    }

    static synchronized SecretKey getOrCreateKey(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            java.security.Key k = ks.getKey(KEY_ALIAS, null);
            if (k instanceof SecretKey) return (SecretKey) k;
        }
        if (!create) return null;
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build();
        kg.init(spec);
        return kg.generateKey();
    }

    private static byte[] readAll(File file) throws Exception {
        long len = file.length();
        if (len > MAX_VAULT_BYTES) throw new IllegalStateException("vault too large");
        byte[] data = new byte[(int) len];
        int off = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
        }
        if (off != data.length) throw new IllegalStateException("short read");
        return data;
    }
}
