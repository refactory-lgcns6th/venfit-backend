package com.venfit.erp.vdf;

import com.venfit.erp.ApiException;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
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
        // VDF gateway는 Content-Length로 본문을 읽는다.
        byte[] payload = json.writeValueAsBytes(body);
        String csrf = csrf(fetch);
        try {
            return send.apply(csrf, payload);
        } catch (HttpClientErrorException.Forbidden e) {
            if (!requiresCsrf(e)) {
                throw e;
            }
            String refreshed = csrf(fetch);
            try {
                return send.apply(refreshed, payload);
            } catch (HttpClientErrorException.Forbidden retry) {
                if (requiresCsrf(retry)) {
                    throw new CsrfRejected();
                }
                throw retry;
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

    JsonNode error(HttpStatusCodeException response) {
        try {
            return json.readTree(response.getResponseBodyAsByteArray()).path("error");
        } catch (JacksonException e) {
            throw ApiException.unavailable();
        }
    }
}
