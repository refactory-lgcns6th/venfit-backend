package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ManifestTests {

    private static final String PAYLOAD =
            """
            {"bundle_version": 9, "created_at": "2026-12-26T00:00:00Z", "schemas": [], "datasets": {"vendor": {
              "full": {"version": 3, "key": "vendor/full-v3.tar", "sha256": "a"},
              "deltas": [{"version": 4, "key": "vendor/delta-v4.tar", "sha256": "b"}, {"version": 5, "key": "vendor/delta-v5.tar", "sha256": "c"}]}}}
            """;

    private static KeyPair keys;

    @BeforeAll
    static void createKeys() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        keys = generator.generateKeyPair();
    }

    @Test
    void readsPublicKeyPem() {
        String pem =
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getMimeEncoder().encodeToString(keys.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----\n";
        assertThat(Manifest.publicKey(pem)).isEqualTo(keys.getPublic());
    }

    @Test
    void acceptsOnlyTheSignedBytes() throws Exception {
        assertThat(
                        Manifest.verify(
                                signed(PAYLOAD, PAYLOAD),
                                "ECDSA_SHA_256",
                                "key-1",
                                keys.getPublic()))
                .isEqualTo(PAYLOAD.getBytes());

        String changed = PAYLOAD.replace("full-v3", "full-v2");
        assertThatThrownBy(() ->
                        Manifest.verify(
                                signed(changed, PAYLOAD),
                                "ECDSA_SHA_256",
                                "key-1",
                                keys.getPublic()))
                .hasMessageContaining("서명이 맞지 않는다");
        assertThatThrownBy(() ->
                        Manifest.verify(
                                signed(PAYLOAD, PAYLOAD),
                                "ECDSA_SHA_256",
                                "key-2",
                                keys.getPublic()))
                .hasMessageContaining("설정과 다르다");
        assertThatThrownBy(() ->
                        Manifest.verify(
                                "{}".getBytes(), "ECDSA_SHA_256", "key-1", keys.getPublic()))
                .isInstanceOf(SyncException.class);
    }

    @Test
    void picksFilesAfterTheAppliedVersion() {
        var vendor = Manifest.parse(PAYLOAD.getBytes()).datasets().get("vendor");
        assertThat(vendor.latest()).isEqualTo(5);
        assertThat(versions(vendor, 0)).containsExactly(3L, 4L, 5L);
        assertThat(versions(vendor, 2)).containsExactly(3L, 4L, 5L);
        assertThat(versions(vendor, 3)).containsExactly(4L, 5L);
        assertThat(versions(vendor, 4)).containsExactly(5L);
        assertThat(versions(vendor, 5)).isEmpty();
    }

    @Test
    void rejectsMissingDeltaVersion() {
        String gap = PAYLOAD.replace("\"version\": 5", "\"version\": 6");
        assertThatThrownBy(() -> Manifest.parse(gap.getBytes())).hasMessageContaining("이어지지 않는다");
    }

    private static List<Long> versions(Manifest.Dataset dataset, long applied) {
        return dataset.after(applied).stream().map(Manifest.Entry::version).toList();
    }

    private static byte[] signed(String payload, String signedText) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(keys.getPrivate());
        signature.update(signedText.getBytes());
        var base64 = Base64.getEncoder();
        return """
        {"payload": "%s", "signature": {"alg": "ECDSA_SHA_256", "key_id": "key-1", "value": "%s"}}
        """
                .formatted(
                        base64.encodeToString(payload.getBytes()),
                        base64.encodeToString(signature.sign()))
                .getBytes();
    }
}
