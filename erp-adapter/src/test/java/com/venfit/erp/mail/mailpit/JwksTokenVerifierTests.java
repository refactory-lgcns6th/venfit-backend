package com.venfit.erp.mail.mailpit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.venfit.erp.ApiException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class JwksTokenVerifierTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant FIXED_NOW = Instant.parse("2026-12-26T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private static WireMockServer server;
    private static KeyPair keyPair;

    @BeforeAll
    static void start() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        keyPair = gen.generateKeyPair();
        server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop();
        }
    }

    @BeforeEach
    void reset() {
        server.resetAll();
    }

    @Test
    void derivesJwksUriFromIssuerAndDefaultsAudienceToErpDodam() throws Exception {
        String issuer = "http://127.0.0.1:" + server.port() + "/realms/dodam";
        server.stubFor(
                get(urlPathEqualTo("/realms/dodam/protocol/openid-connect/certs"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                jwksJson(
                                                        "k1",
                                                        (RSAPublicKey) keyPair.getPublic()))));

        var verifier =
                new JwksTokenVerifier(JSON, issuer, "", "", FIXED_CLOCK, Duration.ofSeconds(30));
        String token =
                sign(
                        "k1",
                        Map.of(
                                "iss", issuer,
                                "aud", "erp-dodam",
                                "exp", FIXED_NOW.getEpochSecond() + 60,
                                "empNo", "E1001",
                                "scope", "erp.write"));
        assertDoesNotThrow(() -> verifier.verify(token, true));
    }

    @Test
    void mapsJwksFetchAndParseErrorsTo503MailUnavailable() throws Exception {
        String jwksUrl = "http://127.0.0.1:" + server.port() + "/certs";
        String token =
                sign(
                        "k1",
                        Map.of(
                                "iss", "https://issuer.test",
                                "aud", "erp-dodam",
                                "exp", FIXED_NOW.getEpochSecond() + 60,
                                "empNo", "E1001"));

        server.stubFor(get(urlPathEqualTo("/certs")).willReturn(aResponse().withStatus(503)));
        var downVerifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        jwksUrl,
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ofSeconds(30));
        ApiException downErr =
                assertThrows(ApiException.class, () -> downVerifier.verify(token, false));
        assertEquals(503, downErr.status());
        assertEquals("MAIL_UNAVAILABLE", downErr.code());

        server.resetAll();
        server.stubFor(
                get(urlPathEqualTo("/certs"))
                        .willReturn(aResponse().withStatus(200).withBody("{broken")));
        var brokenVerifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        jwksUrl,
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ofSeconds(30));
        ApiException parseErr =
                assertThrows(ApiException.class, () -> brokenVerifier.verify(token, false));
        assertEquals(503, parseErr.status());
        assertEquals("MAIL_UNAVAILABLE", parseErr.code());
    }

    @Test
    void requiresIssuerEvenWhenJwksUrlIsSet() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        new JwksTokenVerifier(
                                JSON,
                                "",
                                "http://127.0.0.1/certs",
                                "",
                                FIXED_CLOCK,
                                Duration.ofSeconds(30)));
    }

    @Test
    void failedFetchIsNotRepeatedForEveryRequest() throws Exception {
        server.stubFor(get(urlPathEqualTo("/certs")).willReturn(aResponse().withStatus(503)));
        var verifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        "http://127.0.0.1:" + server.port() + "/certs",
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ofSeconds(30));
        String token = sign("k1", Map.of("iss", "https://issuer.test"));
        for (int i = 0; i < 3; i++) {
            assertEquals(
                    503,
                    assertThrows(ApiException.class, () -> verifier.verify(token, false)).status());
        }
        server.verify(1, getRequestedFor(urlPathEqualTo("/certs")));
    }

    /** 헤더만 오고 본문이 늦어도 시간 제한 안에 끝난다. */
    @Test
    void slowBodyEndsWithinTheTimeout() throws Exception {
        server.stubFor(
                get(urlPathEqualTo("/certs"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withBody(
                                                jwksJson("k1", (RSAPublicKey) keyPair.getPublic()))
                                        .withChunkedDribbleDelay(5, 12_000)));
        var verifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        "http://127.0.0.1:" + server.port() + "/certs",
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ofSeconds(30));
        String token = sign("k1", Map.of("iss", "https://issuer.test"));
        org.junit.jupiter.api.Assertions.assertTimeout(
                Duration.ofSeconds(8),
                () ->
                        assertEquals(
                                503,
                                assertThrows(
                                                ApiException.class,
                                                () -> verifier.verify(token, false))
                                        .status()));
    }

    @Test
    void knownKeyDoesNotWaitForSlowFetch() throws Exception {
        server.stubFor(
                get(urlPathEqualTo("/certs"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withBody(
                                                jwksJson(
                                                        "k1",
                                                        (RSAPublicKey) keyPair.getPublic()))));
        var verifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        "http://127.0.0.1:" + server.port() + "/certs",
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ZERO);
        var claims =
                Map.<String, Object>of(
                        "iss",
                        "https://issuer.test",
                        "aud",
                        "erp-dodam",
                        "exp",
                        FIXED_NOW.getEpochSecond() + 60,
                        "empNo",
                        "E1001");
        String known = sign("k1", claims);
        String unknown = sign("k2", claims);
        verifier.verify(known, false);
        server.stubFor(
                get(urlPathEqualTo("/certs"))
                        .willReturn(aResponse().withStatus(503).withFixedDelay(3000)));
        var slow =
                Thread.ofVirtual()
                        .start(() ->
                                assertThrows(
                                        ApiException.class, () -> verifier.verify(unknown, false)));
        Thread.sleep(500);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(1), () -> verifier.verify(known, false));
        slow.join();
    }

    @Test
    void rejectsFutureNbfAndTamperedSignatureWith401() throws Exception {
        String jwksUrl = "http://127.0.0.1:" + server.port() + "/certs";
        server.stubFor(
                get(urlPathEqualTo("/certs"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                jwksJson(
                                                        "k1",
                                                        (RSAPublicKey) keyPair.getPublic()))));

        var verifier =
                new JwksTokenVerifier(
                        JSON,
                        "https://issuer.test",
                        jwksUrl,
                        "erp-dodam",
                        FIXED_CLOCK,
                        Duration.ofSeconds(30));
        String futureNbf =
                sign(
                        "k1",
                        Map.of(
                                "iss", "https://issuer.test",
                                "aud", "erp-dodam",
                                "exp", FIXED_NOW.getEpochSecond() + 600,
                                "nbf", FIXED_NOW.getEpochSecond() + 60,
                                "empNo", "E1001"));
        assertEquals(
                401,
                assertThrows(ApiException.class, () -> verifier.verify(futureNbf, false)).status());

        String valid =
                sign(
                        "k1",
                        Map.of(
                                "iss", "https://issuer.test",
                                "aud", "erp-dodam",
                                "exp", FIXED_NOW.getEpochSecond() + 600,
                                "empNo", "E1001"));
        String tampered =
                valid.substring(0, valid.length() - 2) + (valid.endsWith("AA") ? "BB" : "AA");
        assertEquals(
                401,
                assertThrows(ApiException.class, () -> verifier.verify(tampered, false)).status());
    }

    private static String sign(String kid, Map<String, Object> payload) throws Exception {
        var enc = Base64.getUrlEncoder().withoutPadding();
        var header = new LinkedHashMap<String, Object>();
        header.put("alg", "RS256");
        header.put("kid", kid);
        String h = enc.encodeToString(JSON.writeValueAsBytes(header));
        String p = enc.encodeToString(JSON.writeValueAsBytes(payload));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update((h + "." + p).getBytes(StandardCharsets.US_ASCII));
        return h + "." + p + "." + enc.encodeToString(sig.sign());
    }

    private static String jwksJson(String kid, RSAPublicKey key) {
        var enc = Base64.getUrlEncoder().withoutPadding();
        String n = enc.encodeToString(unsignedBytes(key.getModulus()));
        String e = enc.encodeToString(unsignedBytes(key.getPublicExponent()));
        return "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\""
                + kid
                + "\",\"n\":\""
                + n
                + "\",\"e\":\""
                + e
                + "\"}]}";
    }

    private static byte[] unsignedBytes(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            byte[] stripped = new byte[raw.length - 1];
            System.arraycopy(raw, 1, stripped, 0, stripped.length);
            return stripped;
        }
        return raw;
    }
}
