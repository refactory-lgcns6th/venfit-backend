package com.venfit.erp.mail.mailpit;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ContractValues;
import com.venfit.erp.port.MailTokenAuthorizer;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Keycloak OIDC JWKS 공개키로 RS256 access token을 로컬 검증해 독립 메일을 ERP 장애와 격리한다. */
@Component
@ConditionalOnExpression(
        "!'${venfit.auth.issuer:}'.isBlank() || !'${venfit.auth.jwks-uri:}'.isBlank()")
class JwksTokenVerifier implements MailTokenAuthorizer {

    private static final Duration FETCH_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final Duration UNKNOWN_KID_COOLDOWN = Duration.ofSeconds(30);
    private static final Duration FAILED_FETCH_COOLDOWN = Duration.ofSeconds(5);
    private static final long LEEWAY_SECONDS = 30L;
    private static final String DEFAULT_AUDIENCE = "erp-dodam";

    private final ObjectMapper json;
    private final String expectedIssuer;
    private final URI jwksUri;
    private final String expectedAudience;
    private final HttpClient http;
    private final Clock clock;
    private final Duration unknownKidCooldown;

    private record KeyCache(Map<String, RSAPublicKey> keys, Instant expiresAt) {

        RSAPublicKey find(String kid, Instant now) {
            return now.isBefore(expiresAt) ? keys.get(kid) : null;
        }
    }

    private final Object cacheLock = new Object();
    private volatile KeyCache cache = new KeyCache(Map.of(), Instant.MIN);
    private Instant lastFetchAt;
    private boolean lastFetchFailed;

    @Autowired
    JwksTokenVerifier(
            ObjectMapper json,
            @Value("${venfit.auth.issuer:}") String issuer,
            @Value("${venfit.auth.jwks-uri:}") String jwksUri,
            @Value("${venfit.auth.expected-audience:}") String expectedAudience) {
        this(json, issuer, jwksUri, expectedAudience, Clock.systemUTC(), UNKNOWN_KID_COOLDOWN);
    }

    JwksTokenVerifier(
            ObjectMapper json,
            String issuer,
            String jwksUri,
            String expectedAudience,
            Clock clock,
            Duration unknownKidCooldown) {
        this.json = json;
        Assert.state(
                issuer != null && !issuer.isBlank(),
                "ERP_TOKEN_JWKS_URL을 쓰려면 ERP_TOKEN_ISSUER가 필요합니다.");
        this.expectedIssuer = issuer.trim();
        String resolvedUri =
                jwksUri == null || jwksUri.isBlank()
                        ? deriveJwksUri(this.expectedIssuer)
                        : jwksUri.trim();
        this.jwksUri = URI.create(resolvedUri);
        this.expectedAudience =
                expectedAudience == null || expectedAudience.isBlank()
                        ? DEFAULT_AUDIENCE
                        : expectedAudience.trim();
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(FETCH_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        this.clock = clock;
        this.unknownKidCooldown = unknownKidCooldown;
    }

    @Override
    public void verify(String rawToken, boolean requireWrite) {
        if (rawToken == null || rawToken.isBlank()) {
            throw ApiException.authRequired();
        }
        String[] parts = rawToken.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            throw ApiException.authRequired();
        }
        JsonNode header = decodeJsonObject(parts[0]);
        JsonNode claims = decodeJsonObject(parts[1]);
        byte[] signatureBytes = decodeBase64Url(parts[2]);

        if (!"RS256".equals(header.path("alg").stringValue(null))) {
            throw ApiException.authRequired();
        }
        String kid = header.path("kid").stringValue(null);
        if (kid == null || kid.isBlank()) {
            throw ApiException.authRequired();
        }

        RSAPublicKey publicKey = resolveKey(kid);
        verifySignature(publicKey, parts[0] + "." + parts[1], signatureBytes);
        validateClaims(claims, requireWrite);
    }

    /** 아는 키는 잠금 없이 준다. 인증 서버가 느려도 이미 아는 키로 온 요청은 기다리지 않는다. */
    private RSAPublicKey resolveKey(String kid) {
        Instant now = clock.instant();
        RSAPublicKey key = cache.find(kid, now);
        if (key != null) {
            return key;
        }
        synchronized (cacheLock) {
            key = cache.find(kid, now);
            if (key == null && mayFetch(now)) {
                lastFetchAt = now;
                lastFetchFailed = true;
                cache = new KeyCache(fetchJwks(), now.plus(CACHE_TTL));
                lastFetchFailed = false;
                key = cache.find(kid, now);
            }
            if (key == null) {
                throw lastFetchFailed ? jwksUnavailable() : ApiException.authRequired();
            }
            return key;
        }
    }

    private boolean mayFetch(Instant now) {
        return lastFetchAt == null
                || !now.isBefore(
                        lastFetchAt.plus(
                                lastFetchFailed ? FAILED_FETCH_COOLDOWN : unknownKidCooldown));
    }

    private Map<String, RSAPublicKey> fetchJwks() {
        HttpRequest request =
                HttpRequest.newBuilder(jwksUri).header("Accept", "application/json").GET().build();
        // 요청의 timeout은 응답 헤더까지만 재므로 본문까지 받는 전체 시간을 여기서 묶는다.
        var fetch = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        HttpResponse<byte[]> response;
        try {
            response = fetch.get(FETCH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            fetch.cancel(true);
            Thread.currentThread().interrupt();
            throw jwksUnavailable();
        } catch (ExecutionException | TimeoutException e) {
            fetch.cancel(true);
            throw jwksUnavailable();
        }
        if (response.statusCode() != 200 || response.body() == null) {
            throw jwksUnavailable();
        }
        JsonNode root;
        try {
            root = json.readTree(response.body());
        } catch (JacksonException e) {
            throw jwksUnavailable();
        }
        JsonNode keysNode = root.path("keys");
        if (!keysNode.isArray()) {
            throw jwksUnavailable();
        }
        var keys = new HashMap<String, RSAPublicKey>();
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            for (JsonNode entry : keysNode) {
                if (!entry.isObject()) {
                    throw jwksUnavailable();
                }
                if (!"RSA".equals(entry.path("kty").stringValue(null))) {
                    continue;
                }
                String use = entry.path("use").stringValue(null);
                if (use != null && !use.isBlank() && !"sig".equals(use)) {
                    continue;
                }
                String kid = entry.path("kid").stringValue(null);
                String n = entry.path("n").stringValue(null);
                String e = entry.path("e").stringValue(null);
                if (kid == null
                        || kid.isBlank()
                        || n == null
                        || n.isBlank()
                        || e == null
                        || e.isBlank()) {
                    continue;
                }
                BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(n));
                BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(e));
                var publicKey =
                        (RSAPublicKey)
                                factory.generatePublic(new RSAPublicKeySpec(modulus, exponent));
                keys.put(kid, publicKey);
            }
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw jwksUnavailable();
        }
        return Collections.unmodifiableMap(keys);
    }

    private static void verifySignature(
            RSAPublicKey key, String signingInput, byte[] signatureBytes) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(signatureBytes)) {
                throw ApiException.authRequired();
            }
        } catch (GeneralSecurityException e) {
            throw ApiException.authRequired();
        }
    }

    private void validateClaims(JsonNode claims, boolean requireWrite) {
        long nowSec = clock.instant().getEpochSecond();

        JsonNode expNode = claims.path("exp");
        if (!expNode.isNumber()) {
            throw ApiException.authRequired();
        }
        long exp = expNode.longValue();
        if (nowSec - LEEWAY_SECONDS > exp) {
            throw ApiException.authRequired();
        }

        JsonNode nbfNode = claims.path("nbf");
        if (!nbfNode.isMissingNode() && !nbfNode.isNull()) {
            if (!nbfNode.isNumber() || nbfNode.longValue() > nowSec + LEEWAY_SECONDS) {
                throw ApiException.authRequired();
            }
        }

        String iss = claims.path("iss").stringValue(null);
        if (!expectedIssuer.equals(iss)) {
            throw ApiException.authRequired();
        }

        if (!audienceMatches(claims.path("aud"))) {
            throw ApiException.authRequired();
        }

        String empNo = claims.path("empNo").stringValue(null);
        if (empNo == null || empNo.isBlank()) {
            throw ApiException.authRequired();
        }

        if (requireWrite && !ContractValues.hasWriteScope(claims)) {
            throw new ApiException(403, "ERP_FORBIDDEN", "ERP 권한이 없습니다.");
        }
    }

    private boolean audienceMatches(JsonNode audNode) {
        if (audNode.isString()) {
            return expectedAudience.equals(audNode.stringValue());
        }
        if (audNode.isArray()) {
            for (JsonNode entry : audNode) {
                if (entry.isString() && expectedAudience.equals(entry.stringValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private JsonNode decodeJsonObject(String encoded) {
        byte[] bytes = decodeBase64Url(encoded);
        try {
            JsonNode node = json.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw ApiException.authRequired();
            }
            return node;
        } catch (JacksonException e) {
            throw ApiException.authRequired();
        }
    }

    private static byte[] decodeBase64Url(String encoded) {
        try {
            return Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw ApiException.authRequired();
        }
    }

    private static String deriveJwksUri(String issuer) {
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        return base + "/protocol/openid-connect/certs";
    }

    private static ApiException jwksUnavailable() {
        return new ApiException(503, "MAIL_UNAVAILABLE", "메일 인증 공개키를 확인하지 못했습니다.");
    }
}
