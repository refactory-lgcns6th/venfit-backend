package com.venfit.backend.agentclient;

import com.venfit.backend.quote.QuoteCallException;
import com.venfit.backend.quote.QuoteExtractor;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** R-04. 호출할 때마다 마운트된 서비스 계정 토큰을 다시 읽는다. */
public class AgentQuoteExtractor implements QuoteExtractor {

    static final Duration TIMEOUT = Duration.ofSeconds(120);

    private static final Set<String> FIELD_NAMES =
            Set.of(
                    "vendorQuoteNo",
                    "rawItemText",
                    "quotedQty",
                    "uom",
                    "finalAmount",
                    "unitPrice",
                    "deliveryDate",
                    "leadTimeDays",
                    "leadTimeBasis",
                    "deliveryRaw",
                    "moq",
                    "priceTerms",
                    "paymentTerms",
                    "validUntil");

    private final RestClient client;
    private final Path tokenFile;
    private final JsonMapper json;

    public AgentQuoteExtractor(String baseUrl, Path tokenFile, JsonMapper json) {
        this(baseUrl, tokenFile, TIMEOUT, json);
    }

    public AgentQuoteExtractor(String baseUrl, Path tokenFile, Duration timeout, JsonMapper json) {
        // 기본값(HTTP/2 전환 요청)이면 uvicorn 설정에 따라 POST 본문이 사라진다.
        var http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(3))
                        .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(timeout);
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.tokenFile = tokenFile;
        this.json = json;
    }

    @Override
    public Extracted extract(Request request, String traceId) {
        if (request == null || request.itemName() == null || request.itemName().isBlank()) {
            throw new IllegalArgumentException("품목명이 필요합니다.");
        }
        String token = readToken();
        String effectiveTrace = resolveTraceId(traceId);
        byte[] payload = json.writeValueAsBytes(request);
        try {
            return client.post()
                    .uri("/agent/v1/quotes/extract")
                    .headers(h -> h.setBearerAuth(token))
                    .header("X-Trace-Id", effectiveTrace)
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .exchange((req, res) -> {
                        int status = res.getStatusCode().value();
                        if (status != 200) {
                            // 오류 응답 본문에는 원문·금액이 담길 수 있어 읽지 않는다.
                            throw QuoteCallException.status(status);
                        }
                        return parse(res.getBody());
                    });
        } catch (QuoteCallException e) {
            throw e;
        } catch (ResourceAccessException e) {
            throw QuoteCallException.transport(e);
        }
    }

    private String readToken() {
        String token;
        try {
            token = Files.readString(tokenFile).strip();
        } catch (IOException e) {
            throw QuoteCallException.tokenUnavailable();
        }
        if (token.isEmpty()) {
            throw QuoteCallException.tokenUnavailable();
        }
        return token;
    }

    private static String resolveTraceId(String traceId) {
        if (traceId != null && !traceId.isBlank()) {
            return traceId;
        }
        String fromMdc = MDC.get("trace_id");
        if (fromMdc != null && !fromMdc.isBlank()) {
            return fromMdc;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    private Extracted parse(InputStream body) throws IOException {
        byte[] raw = body.readAllBytes();
        if (raw.length == 0 || new String(raw, StandardCharsets.UTF_8).isBlank()) {
            throw QuoteCallException.invalidResponse();
        }
        try {
            JsonNode root = json.readTree(raw);
            if (!root.isObject() || (!root.has("mail") && !root.has("pdf"))) {
                throw QuoteCallException.invalidResponse();
            }
            validateFields(root.get("mail"));
            validateFields(root.get("pdf"));
            Extracted extracted = json.treeToValue(root, Extracted.class);
            if (extracted == null) {
                throw QuoteCallException.invalidResponse();
            }
            return extracted;
        } catch (QuoteCallException e) {
            throw e;
        } catch (RuntimeException e) {
            // Jackson 오류 메시지에 응답 본문이 실릴 수 있어 원인을 그대로 넘기지 않는다.
            throw QuoteCallException.invalidResponse();
        }
    }

    private static void validateFields(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            throw QuoteCallException.invalidResponse();
        }
        boolean hasAnyProperty = false;
        boolean hasRecognizedProperty = false;
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            hasAnyProperty = true;
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if ("itemMatched".equals(key)) {
                hasRecognizedProperty = true;
                if (val != null && !val.isNull() && !val.isBoolean()) {
                    throw QuoteCallException.invalidResponse();
                }
            } else if ("itemMatchReason".equals(key)) {
                hasRecognizedProperty = true;
                if (val != null && !val.isNull() && !val.isString()) {
                    throw QuoteCallException.invalidResponse();
                }
            } else if (FIELD_NAMES.contains(key)) {
                hasRecognizedProperty = true;
                validateField(val);
            }
        }
        if (hasAnyProperty && !hasRecognizedProperty) {
            throw QuoteCallException.invalidResponse();
        }
    }

    private static void validateField(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            throw QuoteCallException.invalidResponse();
        }
        for (String key : Set.of("value", "snippet", "location")) {
            JsonNode prop = node.get(key);
            if (prop != null && !prop.isNull() && !prop.isValueNode()) {
                throw QuoteCallException.invalidResponse();
            }
        }
    }
}
