package com.venfit.erp.tck;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.venfit.erp.port.MailTokenAuthorizer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class JwksMailAuthTests {

    private static final String ISSUER = "https://auth.venfit.test/realms/dodam";
    private static final String KID = "kid-rsa-1";
    private static final String KEY_1 = "00000000000000000000000000000101";
    private static final String POST_BODY =
            """
            {"kind":"RFQ","mailboxId":"purchase","to":["sales@vendor.example"],
            "subject":"JWKS 메일 테스트","body":"도담 ERP 장애 시 독립 메일 검증","attachments":[]}
            """;

    private static WireMockServer erpDownServer;
    private static WireMockServer mailpitServer;
    private static WireMockServer jwksServer;
    private static ServerSocket smtpServer;
    private static volatile boolean smtpRunning = true;
    private static KeyPair rsaKeyPair;
    private static final ObjectMapper mapper = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired ApplicationContext context;

    @BeforeAll
    static void generateKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        rsaKeyPair = generator.generateKeyPair();
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        if (rsaKeyPair == null) {
            generateKeys();
        }
        erpDownServer = new WireMockServer(wireMockConfig().dynamicPort());
        mailpitServer = new WireMockServer(wireMockConfig().dynamicPort());
        jwksServer = new WireMockServer(wireMockConfig().dynamicPort());
        erpDownServer.start();
        mailpitServer.start();
        jwksServer.start();

        smtpServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread acceptor = new Thread(JwksMailAuthTests::runSmtp, "jwks-fake-smtp");
        acceptor.setDaemon(true);
        acceptor.start();

        registry.add("venfit.erp.connector", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("venfit.mail.address", () -> "purchasing@dodam.example");
        registry.add(
                "spring.http.serviceclient.dodam.base-url",
                () -> "http://127.0.0.1:" + erpDownServer.port());
        registry.add(
                "spring.http.serviceclient.mailpit.base-url",
                () -> "http://127.0.0.1:" + mailpitServer.port());
        registry.add("venfit.auth.issuer", () -> ISSUER);
        registry.add(
                "venfit.auth.jwks-uri",
                () -> "http://127.0.0.1:" + jwksServer.port() + "/protocol/openid-connect/certs");
        registry.add("venfit.auth.expected-audience", () -> "erp-dodam");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> smtpServer.getLocalPort());
    }

    @AfterAll
    static void stop() throws IOException {
        smtpRunning = false;
        if (smtpServer != null) {
            smtpServer.close();
        }
        if (erpDownServer != null) {
            erpDownServer.stop();
        }
        if (mailpitServer != null) {
            mailpitServer.stop();
        }
        if (jwksServer != null) {
            jwksServer.stop();
        }
    }

    @BeforeEach
    void stubServers() {
        erpDownServer.resetAll();
        mailpitServer.resetAll();
        jwksServer.resetAll();

        // 도담 ERP는 완전히 503 장애 상태
        erpDownServer.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(503).withBody("{}")));

        jwksServer.stubFor(
                WireMock.get(urlPathEqualTo("/protocol/openid-connect/certs"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                jwksJson(
                                                        KID,
                                                        (RSAPublicKey) rsaKeyPair.getPublic()))));

        mailpitServer.stubFor(
                WireMock.get(urlPathEqualTo("/api/v1/search"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"total\":0,\"messages_count\":0,\"messages\":[]}")));
        mailpitServer.stubFor(
                WireMock.get(urlPathEqualTo("/api/v1/messages"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"total\":0,\"messages_count\":0,\"messages\":[]}")));
    }

    @Test
    void activatesJwksVerifierAndDeactivatesGatewayAuthorizer() {
        var beans = context.getBeansOfType(MailTokenAuthorizer.class);
        assertEquals(1, beans.size());
        assertEquals(
                "JwksTokenVerifier", beans.values().iterator().next().getClass().getSimpleName());
    }

    @Test
    void sendsAndListsMailWithValidJwksTokenEvenWhenDodamErpIsDown(CapturedOutput logs)
            throws Exception {
        String writeToken =
                signJwt(
                        Map.of("alg", "RS256", "kid", KID),
                        claims(
                                ISSUER,
                                "erp-dodam",
                                Instant.now().getEpochSecond() + 300,
                                "E1001",
                                "openid erp.write"));
        mvc.perform(
                        post("/mail/v1/messages")
                                .header("X-ERP-Access-Token", writeToken)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(POST_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"));

        // aud 배열 형식 + 30초 leeway 이내 만료도 허용
        String arrayAudLeewayToken =
                signJwt(
                        Map.of("alg", "RS256", "kid", KID),
                        claims(
                                ISSUER,
                                List.of("account", "erp-dodam"),
                                Instant.now().getEpochSecond() - 15,
                                "E1001",
                                "openid"));
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .header("X-ERP-Access-Token", arrayAudLeewayToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages").isArray());

        // 도담 ERP 게이트웨이는 단 1회도 호출되지 않는다
        erpDownServer.verify(0, anyRequestedFor(anyUrl()));
        assertFalse(logs.getAll().contains(writeToken));
    }

    @Test
    void enforcesErpWriteScopeOnlyOnSend() throws Exception {
        String readOnlyToken =
                signJwt(
                        Map.of("alg", "RS256", "kid", KID),
                        claims(
                                ISSUER,
                                "erp-dodam",
                                Instant.now().getEpochSecond() + 300,
                                "E1001",
                                "openid erp.read erp.write.other"));

        mvc.perform(
                        post("/mail/v1/messages")
                                .header("X-ERP-Access-Token", readOnlyToken)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(POST_BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));

        mvc.perform(get("/mail/v1/messages/" + KEY_1).header("X-ERP-Access-Token", readOnlyToken))
                .andExpect(status().isOk());

        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .header("X-ERP-Access-Token", readOnlyToken))
                .andExpect(status().isOk());

        erpDownServer.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void rejectsWrongIssuerAudienceExpiredMissingEmpNoOrUnknownKidWith401() throws Exception {
        long future = Instant.now().getEpochSecond() + 300;
        List<String> invalidTokens =
                List.of(
                        signJwt(
                                Map.of("alg", "RS256", "kid", KID),
                                claims(
                                        "https://wrong.issuer",
                                        "erp-dodam",
                                        future,
                                        "E1001",
                                        "erp.write")),
                        signJwt(
                                Map.of("alg", "RS256", "kid", KID),
                                claims(ISSUER, "erp-vdf", future, "E1001", "erp.write")),
                        signJwt(
                                Map.of("alg", "RS256", "kid", KID),
                                claims(
                                        ISSUER,
                                        "erp-dodam",
                                        Instant.now().getEpochSecond() - 60,
                                        "E1001",
                                        "erp.write")),
                        signJwt(
                                Map.of("alg", "RS256", "kid", KID),
                                claims(ISSUER, "erp-dodam", future, "   ", "erp.write")),
                        signJwt(
                                Map.of("alg", "HS256", "kid", KID),
                                claims(ISSUER, "erp-dodam", future, "E1001", "erp.write")),
                        signJwt(
                                Map.of("alg", "RS256"),
                                claims(ISSUER, "erp-dodam", future, "E1001", "erp.write")),
                        signJwt(
                                Map.of("alg", "RS256", "kid", "unknown-kid"),
                                claims(ISSUER, "erp-dodam", future, "E1001", "erp.write")));
        for (String token : invalidTokens) {
            mvc.perform(
                            get("/mail/v1/mailboxes/purchase/messages")
                                    .header("X-ERP-Access-Token", token))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        }

        // 쿨다운 내 unknown kid 재시도는 JWKS를 다시 호출하지 않는다
        jwksServer.resetRequests();
        String unknownKidToken =
                signJwt(
                        Map.of("alg", "RS256", "kid", "another-unknown-kid"),
                        claims(ISSUER, "erp-dodam", future, "E1001", "erp.write"));
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .header("X-ERP-Access-Token", unknownKidToken))
                .andExpect(status().isUnauthorized());
        jwksServer.verify(0, getRequestedFor(urlPathEqualTo("/protocol/openid-connect/certs")));
    }

    private static Map<String, Object> claims(
            String iss, Object aud, long exp, String empNo, String scope) {
        var map = new LinkedHashMap<String, Object>();
        map.put("iss", iss);
        map.put("aud", aud);
        map.put("exp", exp);
        if (empNo != null) {
            map.put("empNo", empNo);
        }
        if (scope != null) {
            map.put("scope", scope);
        }
        return map;
    }

    private static String signJwt(Map<String, Object> header, Map<String, Object> payload)
            throws Exception {
        var enc = Base64.getUrlEncoder().withoutPadding();
        String h = enc.encodeToString(mapper.writeValueAsBytes(header));
        String p = enc.encodeToString(mapper.writeValueAsBytes(payload));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(rsaKeyPair.getPrivate());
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

    private static void runSmtp() {
        while (smtpRunning) {
            try {
                Socket socket = smtpServer.accept();
                Thread worker = new Thread(() -> handleSmtp(socket));
                worker.setDaemon(true);
                worker.start();
            } catch (IOException ignored) {
            }
        }
    }

    private static void handleSmtp(Socket socket) {
        try (socket;
                var reader =
                        new BufferedReader(
                                new InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.UTF_8));
                var writer =
                        new PrintWriter(
                                new OutputStreamWriter(
                                        socket.getOutputStream(), StandardCharsets.UTF_8),
                                true)) {
            writer.print("220 fake-smtp ready\r\n");
            writer.flush();
            String line;
            while ((line = reader.readLine()) != null) {
                String upper = line.toUpperCase();
                if (upper.equals("DATA")) {
                    writer.print("354 End data\r\n");
                    writer.flush();
                    while ((line = reader.readLine()) != null && !".".equals(line)) {}
                    writer.print("250 OK\r\n");
                    writer.flush();
                } else if (upper.equals("QUIT")) {
                    writer.print("221 Bye\r\n");
                    writer.flush();
                    return;
                } else {
                    writer.print("250 OK\r\n");
                    writer.flush();
                }
            }
        } catch (Exception ignored) {
        }
    }
}
