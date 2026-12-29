package com.venfit.backend.auth;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Keycloak을 흉내 낸 로그인 서버. */
class FakeIdp {

    final List<Map<String, String>> tokenCalls = Collections.synchronizedList(new ArrayList<>());

    final List<Map<String, String>> logoutCalls = Collections.synchronizedList(new ArrayList<>());

    volatile String nonce;

    volatile Object empNo = "P20101";

    volatile String azp = "venfit-backend";

    volatile List<String> roles = List.of("BUYER", "offline_access");

    /** 새로 주는 로그인 토큰이 살아 있는 시간(초). */
    volatile int life = 300;

    /** 0이 아니면 토큰과 로그아웃 요청에 이 상태로 답한다. */
    volatile int failure;

    volatile String failureCode = "invalid_grant";

    volatile String failureText = "";

    /** 있으면 토큰과 로그인 확인 요청에 failure 상태와 이 본문으로 답한다. */
    volatile String rawBody;

    /** 있으면 토큰과 로그인 확인 요청의 답을 이것이 풀릴 때까지 미룬다. */
    volatile CountDownLatch slow;

    /** 참이면 갱신은 되지만 로그인 확인에는 끝났다고 답한다. */
    volatile boolean revoked;

    /** 로그인 확인에 답하기 직전에 할 일. */
    volatile Runnable beforeAnswer = () -> {};

    /** 만료됐거나 로그인이 끝나 교환을 거절할 로그인 토큰. */
    volatile String refusedLogin;

    /** 거짓이면 Keycloak처럼 오류 없이 erp.write만 빼고 준다. */
    volatile boolean erpWrite = true;

    volatile List<String> erpAudience = List.of("erp-vdf");

    private final HttpServer server;

    private final RSAKey key;

    FakeIdp() {
        try {
            this.key = new RSAKeyGenerator(2048).keyID("k").generate();
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        String base = "/realms/test/protocol/openid-connect";
        server.createContext(
                base + "/certs", x -> reply(x, 200, new JWKSet(key.toPublicJWK()).toString()));
        server.createContext(
                base + "/token",
                x -> {
                    var form = form(x);
                    tokenCalls.add(form);
                    pause();
                    if (rawBody != null) {
                        reply(x, failure, rawBody);
                        return;
                    }
                    if (refusedLogin != null && refusedLogin.equals(form.get("subject_token"))) {
                        reply(
                                x,
                                400,
                                "{\"error\":\"invalid_request\",\"error_description\":\"Invalid token\"}");
                        return;
                    }
                    if (failure != 0) {
                        reply(
                                x,
                                failure,
                                "{\"error\":\""
                                        + failureCode
                                        + "\",\"error_description\":\""
                                        + failureText
                                        + "\"}");
                        return;
                    }
                    if (!form.get("grant_type").equals("authorization_code")
                            && !form.get("grant_type").equals("refresh_token")) {
                        boolean service = form.get("grant_type").equals("client_credentials");
                        String scope =
                                form.getOrDefault("scope", "")
                                        .replace(erpWrite ? "-" : "erp.write", erpWrite ? "-" : "")
                                        .strip();
                        String token =
                                sign(
                                        claims(300)
                                                .audience(erpAudience)
                                                .claim("azp", form.get("client_id"))
                                                .claim("scope", scope)
                                                .claim("empNo", service ? "VENFIT_COMM" : empNo)
                                                .jwtID("erp-" + tokenCalls.size()));
                        reply(
                                x,
                                200,
                                "{\"access_token\":\""
                                        + token
                                        + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\""
                                        + scope
                                        + "\"}");
                        return;
                    }
                    reply(
                            x,
                            200,
                            "{\"access_token\":\""
                                    + access(life)
                                    + "\",\"id_token\":\""
                                    + sign(
                                            claims(300)
                                                    .audience("venfit-backend")
                                                    .claim("nonce", nonce))
                                    + "\",\"refresh_token\":\"refresh-"
                                    + tokenCalls.size()
                                    + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                                    + Math.max(life, 1)
                                    + "}");
                });
        // 끝난 로그인은 오류가 아니라 200과 active: false로 답한다
        server.createContext(
                base + "/token/introspect",
                x -> {
                    pause();
                    if (rawBody != null) {
                        reply(x, failure, rawBody);
                        return;
                    }
                    boolean refresh = form(x).getOrDefault("token", "").startsWith("refresh");
                    beforeAnswer.run();
                    boolean answers = failure == 0 || failureCode.equals("invalid_grant");
                    reply(
                            x,
                            answers ? 200 : failure,
                            answers
                                    ? "{\"active\":" + (refresh && failure == 0 && !revoked) + "}"
                                    : "{\"error\":\"" + failureCode + "\"}");
                });
        server.createContext(
                base + "/logout",
                x -> {
                    logoutCalls.add(form(x));
                    reply(
                            x,
                            failure == 0 ? 204 : failure,
                            failure == 0 ? "" : "{\"error\":\"" + failureCode + "\"}");
                });
        server.start();
    }

    String issuer() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/realms/test";
    }

    void reset() {
        tokenCalls.clear();
        logoutCalls.clear();
        empNo = "P20101";
        azp = "venfit-backend";
        roles = List.of("BUYER", "offline_access");
        life = 300;
        failure = 0;
        failureCode = "invalid_grant";
        failureText = "";
        beforeAnswer = () -> {};
        refusedLogin = null;
        rawBody = null;
        slow = null;
        revoked = false;
        erpWrite = true;
        erpAudience = List.of("erp-vdf");
    }

    /** 제한 시간이 없어도 시험이 멈추지 않고 실패하게 20초 뒤에는 답한다. */
    private void pause() {
        var waiting = slow;
        try {
            if (waiting != null) {
                waiting.await(20, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String access(int seconds) {
        return sign(
                claims(seconds)
                        .jwtID(UUID.randomUUID().toString())
                        .claim("azp", azp)
                        .claim("realm_access", Map.of("roles", roles)));
    }

    private JWTClaimsSet.Builder claims(int seconds) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(issuer())
                .subject("sub-1")
                .claim("empNo", empNo)
                .issueTime(Date.from(now.minusSeconds(600)))
                .expirationTime(Date.from(now.plusSeconds(seconds)));
    }

    private String sign(JWTClaimsSet.Builder claims) {
        try {
            var jwt =
                    new SignedJWT(
                            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k").build(),
                            claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> form(HttpExchange x) throws IOException {
        return Arrays.stream(
                        new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                                .split("&"))
                .map(p -> p.split("=", 2))
                .collect(
                        Collectors.toMap(
                                p -> p[0], p -> URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }
}
