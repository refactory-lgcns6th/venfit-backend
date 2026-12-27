package com.venfit.backend.auth;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** AES-256-GCM. 앞 12바이트는 매번 새로 만드는 IV다. context가 다르면 풀리지 않아 암호문을 다른 행으로 옮겨 쓸 수 없다. */
@Component
class TokenCipher {

    private static final int IV = 12;

    private final SecretKeySpec key;

    private final SecureRandom random = new SecureRandom();

    TokenCipher(AuthProperties properties) {
        byte[] raw = Base64.getDecoder().decode(properties.sessionKey());
        if (raw.length != 32) {
            throw new IllegalStateException("SESSION_ENCRYPTION_KEY는 Base64로 적은 32바이트여야 합니다.");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    byte[] encrypt(byte[] plain, byte[] context) {
        byte[] iv = new byte[IV];
        random.nextBytes(iv);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, context).doFinal(plain);
            return ByteBuffer.allocate(IV + sealed.length).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("암호화하지 못했습니다.", e);
        }
    }

    /** 키가 바뀌었거나 값이 손상되면 예외를 던진다. */
    byte[] decrypt(byte[] sealed, byte[] context) throws GeneralSecurityException {
        if (sealed.length <= IV) {
            throw new GeneralSecurityException("암호문이 짧습니다.");
        }
        return cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(sealed, IV), context)
                .doFinal(sealed, IV, sealed.length - IV);
    }

    private Cipher cipher(int mode, byte[] iv, byte[] context) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, iv));
        cipher.updateAAD(context);
        return cipher;
    }
}
