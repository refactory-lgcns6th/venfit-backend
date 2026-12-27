package com.venfit.erp.connector.vdf;

import com.venfit.erp.ApiException;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnExpression(
        "'VDF'.equals('${venfit.erp.connector:}') || 'VDF_MAIL'.equals('${venfit.mail.connector:}')")
class VdfWrites {

    private final VdfApi vdf;
    private final ObjectMapper json;

    VdfWrites(VdfApi vdf, ObjectMapper json) {
        this.vdf = vdf;
        this.json = json;
    }

    ResponseEntity<JsonNode> post(
            String auth,
            String service,
            Map<String, Object> body,
            BiFunction<String, byte[], ResponseEntity<JsonNode>> send) {
        return post(
                () ->
                        service == null
                                ? vdf.fetchMailCsrf(auth, "Fetch")
                                : vdf.fetchCsrf(service, auth, "Fetch"),
                body,
                send);
    }

    ResponseEntity<JsonNode> post(
            Supplier<ResponseEntity<Void>> fetch,
            Map<String, Object> body,
            BiFunction<String, byte[], ResponseEntity<JsonNode>> send) {
        return session(fetch, () -> true).post(body, send);
    }

    /** 요청 스코프 로컬 변수로만 생성해 배치 안에서 CSRF 토큰을 1회 조회·재사용한다. */
    CsrfSession session(Supplier<ResponseEntity<Void>> fetch, BooleanSupplier mayRetry) {
        return new CsrfSession(fetch, mayRetry);
    }

    final class CsrfSession {

        private final Supplier<ResponseEntity<Void>> fetch;
        private final BooleanSupplier mayRetry;
        private String token;

        private CsrfSession(Supplier<ResponseEntity<Void>> fetch, BooleanSupplier mayRetry) {
            this.fetch = fetch;
            this.mayRetry = mayRetry;
        }

        boolean hasToken() {
            return token != null;
        }

        ResponseEntity<JsonNode> post(
                Map<String, Object> body,
                BiFunction<String, byte[], ResponseEntity<JsonNode>> send) {
            // VDF gateway는 Content-Length로 본문을 읽는다.
            byte[] payload = json.writeValueAsBytes(body);
            if (token == null) {
                token = csrf(fetch);
            }
            try {
                return send.apply(token, payload);
            } catch (HttpClientErrorException.Forbidden e) {
                if (!requiresCsrf(e)) {
                    throw e;
                }
                token = null;
                if (!mayRetry.getAsBoolean()) {
                    throw new CsrfRejected();
                }
                String refreshed = csrf(fetch);
                token = refreshed;
                try {
                    return send.apply(refreshed, payload);
                } catch (HttpClientErrorException.Forbidden retry) {
                    if (requiresCsrf(retry)) {
                        token = null;
                        throw new CsrfRejected();
                    }
                    throw retry;
                }
            }
        }
    }

    private static boolean requiresCsrf(HttpClientErrorException.Forbidden error) {
        return error.getResponseHeaders() != null
                && "Required".equalsIgnoreCase(error.getResponseHeaders().getFirst("X-CSRF-Token"));
    }

    private String csrf(Supplier<ResponseEntity<Void>> fetch) {
        String csrf;
        try {
            csrf = fetch.get().getHeaders().getFirst("X-CSRF-Token");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException e) {
            throw new CsrfUnavailable();
        }
        if (csrf == null || csrf.isBlank() || "Required".equalsIgnoreCase(csrf)) {
            throw new CsrfUnavailable();
        }
        return csrf;
    }

    static class CsrfUnavailable extends RestClientException {
        CsrfUnavailable() {
            super("ERP CSRF 토큰을 확인하지 못했습니다.");
        }
    }

    static final class CsrfRejected extends CsrfUnavailable {}

    /** 등록 응답의 행을 조회(OData) 응답의 행과 같은 모양으로 바꾼다. */
    List<Map<String, Object>> rows(JsonNode results) {
        if (!results.valueStream().allMatch(JsonNode::isObject)) {
            throw ApiException.unavailable();
        }
        return json.convertValue(results, new TypeReference<>() {});
    }

    JsonNode error(HttpStatusCodeException response) {
        try {
            return json.readTree(response.getResponseBodyAsByteArray()).path("error");
        } catch (JacksonException e) {
            throw ApiException.unavailable();
        }
    }
}
