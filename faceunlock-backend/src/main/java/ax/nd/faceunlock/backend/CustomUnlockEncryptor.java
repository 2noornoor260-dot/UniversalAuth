package ax.nd.faceunlock.backend;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import com.megvii.facepp.sdk.UnlockEncryptor;

import java.io.ByteArrayOutputStream;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Hardware-backed AES-256-GCM encryptor using AndroidKeyStore TEE.
 * Protects enrolled facial embeddings at rest with authenticated encryption.
 */
public class CustomUnlockEncryptor implements UnlockEncryptor {
    public static final String AKS_PROVIDER = "AndroidKeyStore";
    public static final String SEED_ALIAS = "seed_faceunlock_v2";
    private static final String LEGACY_SEED_ALIAS = "seed_faceunlock";
    private static final int PROFILE_KEY_IV_SIZE = 12;
    private static final int GCM_TAG_BIT_LENGTH = 128;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String TAG = CustomUnlockEncryptor.class.getSimpleName();

    public CustomUnlockEncryptor() {
        ensureKeyExists(SEED_ALIAS);
    }

    private synchronized SecretKey getOrCreateKey(String alias) {
        try {
            KeyStore keyStore = KeyStore.getInstance(AKS_PROVIDER);
            keyStore.load(null);
            if (keyStore.containsAlias(alias)) {
                SecretKey existing = (SecretKey) keyStore.getKey(alias, null);
                if (existing != null) {
                    return existing;
                }
            }
            if (SEED_ALIAS.equals(alias)) {
                KeyGenerator keyGenerator = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, AKS_PROVIDER);
                KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .setUserAuthenticationRequired(false)
                        .build();
                keyGenerator.init(spec);
                SecretKey key = keyGenerator.generateKey();
                Log.i(TAG, "Generated hardware-backed AES-256-GCM key in AndroidKeyStore");
                return key;
            }
        } catch (Exception e) {
            Log.e(TAG, "KeyStore key acquisition failed for alias=" + alias, e);
        }
        return null;
    }

    private void ensureKeyExists(String alias) {
        getOrCreateKey(alias);
    }

    private synchronized byte[] encryptData(byte[] plaintext) {
        if (plaintext == null || plaintext.length == 0) {
            return new byte[0];
        }
        try {
            SecretKey secretKey = getOrCreateKey(SEED_ALIAS);
            if (secretKey == null) {
                Log.e(TAG, "Encryption aborted: unable to obtain KeyStore key");
                return new byte[0];
            }
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey);
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != PROFILE_KEY_IV_SIZE) {
                Log.e(TAG, "Unexpected GCM IV length");
                return new byte[0];
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(iv.length + ciphertext.length);
            out.write(iv);
            out.write(ciphertext);
            return out.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "AES-GCM encryption failed", e);
            return new byte[0];
        }
    }

    private synchronized byte[] decryptWithAlias(byte[] payload, String alias) {
        try {
            KeyStore keyStore = KeyStore.getInstance(AKS_PROVIDER);
            keyStore.load(null);
            if (!keyStore.containsAlias(alias)) {
                return null;
            }
            SecretKey secretKey = (SecretKey) keyStore.getKey(alias, null);
            if (secretKey == null) {
                return null;
            }
            byte[] iv = Arrays.copyOfRange(payload, 0, PROFILE_KEY_IV_SIZE);
            byte[] ciphertext = Arrays.copyOfRange(payload, PROFILE_KEY_IV_SIZE, payload.length);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BIT_LENGTH, iv));
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            return null;
        }
    }

    private synchronized byte[] decryptData(byte[] payload) {
        if (payload == null || payload.length <= PROFILE_KEY_IV_SIZE) {
            return new byte[0];
        }
        byte[] result = decryptWithAlias(payload, SEED_ALIAS);
        if (result != null && result.length > 0) {
            return result;
        }
        // Seamless migration fallback for templates encrypted with legacy key alias
        byte[] legacyResult = decryptWithAlias(payload, LEGACY_SEED_ALIAS);
        if (legacyResult != null && legacyResult.length > 0) {
            return legacyResult;
        }
        Log.e(TAG, "AES-GCM decryption failed with both current and legacy keys");
        return new byte[0];
    }

    @Override
    public byte[] encrypt(byte[] bArr) {
        return encryptData(bArr);
    }

    @Override
    public byte[] decrypt(byte[] bArr) {
        return decryptData(bArr);
    }
}
