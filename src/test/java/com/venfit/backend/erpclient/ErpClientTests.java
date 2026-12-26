package com.venfit.backend.erpclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class ErpClientTests {

    static HttpServer server;
    static volatile String query;

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                ex -> {
                    query = ex.getRequestURI().getRawQuery();
                    String path = ex.getRequestURI().getPath();
                    if (path.endsWith("/drop")) {
                        ex.close();
                        return;
                    }
                    boolean ok = path.endsWith("/0010001046") || path.endsWith("/submissions");
                    byte[] body =
                            (path.endsWith("/submissions")
                                            ? "{\"data\":{\"results\":[{\"transferKey\":\"a\",\"status\":\"NOT_FOUND\"}]}}"
                                            : ok
                                                    ? "{\"data\":{\"prNo\":\"0010001046\",\"lines\":[{\"lineNo\":\"00001\",\"qty\":\"2\",\"desiredDate\":\"2027-01-20\"}],"
                                                            + "\"erpCondition\":{\"ready\":false,\"reason\":\"NOT_APPROVED\"}}}"
                                                    : path.endsWith("/new-code")
                                                            ? "{\"error\":{\"code\":\"RFQ_INPUT_INVALID\",\"message\":\"거절\",\"details\":[\"MAIL_CLOSED\"],\"traceId\":\"\"}}"
                                                            : path.endsWith("/html")
                                                                    ? "<html>"
                                                                    : "{\"error\":{\"code\":\"ERP_FORBIDDEN\",\"message\":\"ERP 권한이 없습니다.\",\"details\":[],\"traceId\":\"\"}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(ok ? 200 : 403, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.start();
        registry.add(
                "spring.http.serviceclient.erp.base-url",
                () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired ErpClient erp;

    @Test
    void readsData() {
        var pr = erp.pr("t", "0010001046").data();
        assertThat(pr.lines().getFirst().desiredDate()).isEqualTo("2027-01-20");
        assertThat(pr.erpCondition()).isEqualTo(new ErpClient.Condition(false, "NOT_APPROVED"));
        assertThat(erp.submissions("t", List.of("a", "b")).data().results()).hasSize(1);
        assertThat(query).isEqualTo("transferKeys=a&transferKeys=b");
    }

    @Test
    void keepsAdapterErrorCode() {
        assertCode(() -> erp.pr("t", "other"), ErrorCode.ERP_FORBIDDEN);
    }

    @Test
    void unknownRejectionStaysARejectionAndKeepsDetails() {
        assertThatThrownBy(() -> erp.mail("t", "new-code"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                            assertThat(e.details())
                                    .containsExactly("MAIL_CLOSED", "RFQ_INPUT_INVALID");
                        });
        assertCode(() -> erp.mail("t", "html"), ErrorCode.MAIL_UNAVAILABLE);
    }

    @Test
    void lostResponseIsUnavailable() {
        assertCode(() -> erp.pr("t", "drop"), ErrorCode.ERP_UNAVAILABLE);
        assertCode(() -> erp.mail("t", "drop"), ErrorCode.MAIL_UNAVAILABLE);
    }

    private static void assertCode(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
}
