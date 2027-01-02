package com.venfit.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.test.context.TestPropertySource;

/** 실제 보안 설정에서 Swagger 주소가 켰을 때만 열리는지 본다. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SwaggerTests {

    @Autowired ServletWebServerApplicationContext server;

    HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
                    BodyHandlers.ofString());
        }
    }

    int port() {
        return server.getWebServer().getPort();
    }

    int toolPort() {
        for (Connector c :
                ((TomcatWebServer) server.getWebServer())
                        .getTomcat()
                        .getService()
                        .findConnectors()) {
            if (c.getLocalPort() != port()) {
                return c.getLocalPort();
            }
        }
        throw new IllegalStateException();
    }

    @Test
    void closedByDefault() throws Exception {
        for (String path : new String[] {"/swagger-ui/index.html", "/v3/api-docs/user-api"}) {
            assertThat(get(port(), path).statusCode()).as(path).isEqualTo(401);
        }
    }

    @Nested
    @TestPropertySource(properties = "springdoc.api-docs.enabled=true")
    class Enabled {

        @Test
        void showsBothApisWithoutOpeningThem() throws Exception {
            assertThat(get(port(), "/swagger-ui/index.html").statusCode()).isEqualTo(200);
            assertThat(get(port(), "/v3/api-docs/user-api").body())
                    .contains("\"/api/v1/me\"")
                    .doesNotContain("\"/tools/v1/");
            assertThat(get(port(), "/v3/api-docs/tool-api").body())
                    .contains("\"/tools/v1/runs/{taskRunId}/budget\"")
                    .doesNotContain("\"/api/v1/");
            assertThat(get(port(), "/api/v1/me").statusCode()).isEqualTo(401);
            assertThat(get(toolPort(), "/v3/api-docs/tool-api").statusCode()).isEqualTo(403);
        }
    }
}
