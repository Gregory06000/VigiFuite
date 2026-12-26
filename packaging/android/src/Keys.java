package fr.vigifuite.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Chiffre la clé du coffre avec un secret créé et gardé par le téléphone, souvent dans
 * une puce dédiée. Il n'en sort jamais : copiés ailleurs, les fichiers sont illisibles.
 */
final class Keys {
    private static final String STORE = "AndroidKeyStore";
    private static final String NAME = "coffre";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int NONCE = 12; // octets placés devant la clé chiffrée

    private Keys() {}

    static byte[] protect(byte[] key) throws GeneralSecurityException, IOException {
        SecretKey secret = secret();
        if (secret == null) {
            KeyGenerator maker = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
            maker.init(new KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            secret = maker.generateKey();
        }
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.ENCRYPT_MODE, secret);
        byte[] sealed = cipher.doFinal(key);
        return ByteBuffer.allocate(NONCE + sealed.length).put(cipher.getIV()).put(sealed).array();
    }

    static byte[] unprotect(byte[] blob) throws GeneralSecurityException, IOException {
        SecretKey secret = secret();
        if (secret == null) throw new KeyStoreException("le téléphone n'a plus la clé qui protégeait vos données");
        Cipher cipher = Cipher.getInstance(CIPHER);
        cipher.init(Cipher.DECRYPT_MODE, secret, new GCMParameterSpec(128, blob, 0, NONCE));
        return cipher.doFinal(blob, NONCE, blob.length - NONCE);
    }

    private static SecretKey secret() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        return (SecretKey) store.getKey(NAME, null);
    }
}
