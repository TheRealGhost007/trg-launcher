package net.kdt.pojavlaunch.value;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts and decrypts saved MinecraftAccount JSON payloads at rest using
 * an AES-256-GCM key stored in AndroidKeyStore (API 23+).
 */
public final class AccountCrypto {
    private static final String TAG = "AccountCrypto";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "trg_launcher_account_aes_key";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String MAGIC_PREFIX = "TRGENC1:";
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;

    private AccountCrypto() {}

    public static boolean isEncrypted(String payload) {
        return payload != null && payload.startsWith(MAGIC_PREFIX);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER);
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return null;
        }
        KeyGenerator keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build();
        keyGenerator.init(spec);
        return keyGenerator.generateKey();
    }

    public static String encrypt(String plaintext) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Log.w(TAG, "AndroidKeyStore AES-GCM requires API 23+; storing unencrypted on legacy device");
            return plaintext;
        }
        try {
            SecretKey key = getOrCreateKey();
            if (key == null) return plaintext;
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            ByteBuffer buffer = ByteBuffer.allocate(iv.length + ciphertext.length);
            buffer.put(iv);
            buffer.put(ciphertext);
            return MAGIC_PREFIX + Base64.encodeToString(buffer.array(), Base64.NO_WRAP);
        } catch (Exception e) {
            Log.e(TAG, "Failed to encrypt account payload; refusing to downgrade silently", e);
            throw new IllegalStateException("Account encryption failed", e);
        }
    }

    public static String decrypt(String payload) throws Exception {
        if (!isEncrypted(payload)) {
            return payload;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            throw new IllegalStateException("Encrypted account payload cannot be decrypted on API < 23");
        }
        byte[] raw = Base64.decode(payload.substring(MAGIC_PREFIX.length()), Base64.NO_WRAP);
        if (raw.length <= GCM_IV_LENGTH) {
            throw new IllegalArgumentException("Corrupted encrypted account payload");
        }
        byte[] iv = new byte[GCM_IV_LENGTH];
        byte[] ciphertext = new byte[raw.length - GCM_IV_LENGTH];
        System.arraycopy(raw, 0, iv, 0, GCM_IV_LENGTH);
        System.arraycopy(raw, GCM_IV_LENGTH, ciphertext, 0, ciphertext.length);

        SecretKey key = getOrCreateKey();
        if (key == null) {
            throw new IllegalStateException("Keystore key unavailable");
        }
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));
        byte[] plainBytes = cipher.doFinal(ciphertext);
        return new String(plainBytes, StandardCharsets.UTF_8);
    }
}
