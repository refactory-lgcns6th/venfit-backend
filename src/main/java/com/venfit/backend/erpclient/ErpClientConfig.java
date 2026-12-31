package com.venfit.backend.erpclient;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.support.RestClientHttpServiceGroupConfigurer;
import org.springframework.web.service.registry.ImportHttpServices;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Configuration
@ImportHttpServices(group = "erp", types = ErpClient.class)
class ErpClientConfig {

    private static final Logger log = LoggerFactory.getLogger(ErpClientConfig.class);

    @Bean
    RestClientHttpServiceGroupConfigurer erpGroup(JsonMapper json, Access access) {
        return groups ->
                groups.filterByName("erp")
                        .forEachClient((group, client) ->
                                client.requestInterceptor(
                                                (request, body, next) -> {
                                                    String trace = MDC.get("trace_id");
                                                    if (trace != null) {
                                                        request.getHeaders()
                                                                .set("X-Trace-Id", trace);
                                                    }
                                                    boolean mail =
                                                            request.getURI()
                                                                    .getPath()
                                                                    .startsWith("/mail/");
                                                    try {
                                                        ClientHttpResponse response =
                                                                next.execute(request, body);
                                                        String token =
                                                                request.getHeaders()
                                                                        .getFirst(ErpClient.TOKEN);
                                                        if (response.getStatusCode().value() != 401
                                                                || token == null) {
                                                            return response;
                                                        }
                                                        // 401은 ERP가 일을 시작하기 전에 거절한 것이라 쓰기도 같은 요청 키로
                                                        // 다시 불러도 된다. 한 번만 한다
                                                        response.close();
                                                        request.getHeaders()
                                                                .set(
                                                                        ErpClient.TOKEN,
                                                                        renew(access, token));
                                                        return next.execute(request, body);
                                                    } catch (IOException e) {
                                                        throw new ApiException(
                                                                mail
                                                                        ? ErrorCode.MAIL_UNAVAILABLE
                                                                        : ErrorCode.ERP_UNAVAILABLE,
                                                                "ERP 어댑터의 응답을 확인하지 못했습니다.");
                                                    }
                                                })
                                        .defaultStatusHandler(
                                                HttpStatusCode::isError,
                                                (request, response) -> {
                                                    throw error(
                                                            json,
                                                            request.getURI()
                                                                    .getPath()
                                                                    .startsWith("/mail/"),
                                                            response);
                                                }));
    }

    private static String renew(Access access, String token) {
        try {
            return access.renewErpToken(token);
        } catch (ApiException e) {
            throw e.code() == ErrorCode.ERP_UNAVAILABLE
                    ? new ApiException(e.code(), e.getMessage(), List.of(ErpClient.NOT_PROCESSED))
                    : e;
        }
    }

    /** 어댑터가 준 공통 오류 코드를 그대로 올린다. 모르는 4xx 코드는 거절로, 읽을 수 없으면 결과를 모르는 것으로 본다. */
    private static ApiException error(JsonMapper json, boolean mail, ClientHttpResponse response)
            throws IOException {
        if (response.getStatusCode().value() == 401) {
            // 새로 받은 토큰도 거절했다. 직원의 로그인 문제가 아니므로 다시 로그인하라고 하지 않는다
            log.error("ERP 어댑터가 새로 받은 토큰도 거절함(401). 어댑터와 Keycloak의 토큰 설정 확인 필요");
            return new ApiException(
                    ErrorCode.ERP_UNAVAILABLE,
                    "ERP가 벤핏의 인증을 받아들이지 않았습니다.",
                    List.of(ErpClient.NOT_PROCESSED));
        }
        try (InputStream body = response.getBody()) {
            var error = json.readTree(body).path("error");
            String code = error.path("code").asString("");
            var details = new ArrayList<String>();
            error.path("details").forEach(d -> details.add(d.asString("")));
            for (ErrorCode known : ErrorCode.values()) {
                if (known.name().equals(code)) {
                    // 어댑터의 사유는 우리 요청의 필드 이름이 아니다
                    return new ApiException(
                            known, error.path("message").asString(""), details, List.of());
                }
            }
            if (!code.isBlank() && response.getStatusCode().is4xxClientError()) {
                details.add(code);
                return new ApiException(
                        ErrorCode.VALIDATION_FAILED, "ERP 어댑터가 요청을 거절했습니다.", details, List.of());
            }
        } catch (JacksonException e) {
            // 아래에서 결과를 모르는 것으로 답한다.
        }
        return new ApiException(
                mail ? ErrorCode.MAIL_UNAVAILABLE : ErrorCode.ERP_UNAVAILABLE,
                "ERP 어댑터의 응답을 읽지 못했습니다.");
    }
}
