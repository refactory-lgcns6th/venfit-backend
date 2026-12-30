package com.venfit.backend.agentclient;

import com.venfit.backend.quote.QuoteCallException;
import com.venfit.backend.quote.QuoteConverter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** R-05. 호출할 때마다 마운트된 전용 서비스 계정 토큰을 다시 읽는다. */
public class PdfQuoteConverter implements QuoteConverter {

    public static final Duration TIMEOUT = Duration.ofSeconds(330);

    private final RestClient client;
    private final Path tokenFile;
    private final JsonMapper json;

    public PdfQuoteConverter(String baseUrl, Path tokenFile, JsonMapper json) {
        this(baseUrl, tokenFile, TIMEOUT, json);
    }

    public PdfQuoteConverter(String baseUrl, Path tokenFile, Duration timeout, JsonMapper json) {
        this.client = QuoteClients.http11Client(baseUrl, timeout);
        this.tokenFile = tokenFile;
        this.json = json;
    }

    @Override
    public Optional<String> convert(byte[] pdf) {
        if (pdf == null || pdf.length == 0) {
            return Optional.empty();
        }
        String token = QuoteClients.readToken(tokenFile);
        String traceId = QuoteClients.resolveTraceId(null);
        try {
            return client.post()
                    .uri("/convert")
                    .headers(h -> h.setBearerAuth(token))
                    .header("X-Trace-Id", traceId)
                    .accept(MediaType.APPLICATION_JSON)
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(pdf)
                    .exchange((req, res) -> {
                        int status = res.getStatusCode().value();
                        if (status == 422) {
                            // 오류 응답 본문에는 원문이나 변환 내용이 담길 수 있어 읽지 않는다.
                            return Optional.empty();
                        }
                        if (status != 200) {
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

    private Optional<String> parse(InputStream body) throws IOException {
        byte[] raw = body.readAllBytes();
        if (raw.length == 0 || new String(raw, StandardCharsets.UTF_8).isBlank()) {
            throw QuoteCallException.invalidResponse();
        }
        try {
            JsonNode root = json.readTree(raw);
            if (!root.isObject()) {
                throw QuoteCallException.invalidResponse();
            }
            JsonNode markdownNode = root.get("markdown");
            JsonNode scannedNode = root.get("scanned");
            if (markdownNode == null
                    || !markdownNode.isString()
                    || scannedNode == null
                    || !scannedNode.isBoolean()) {
                throw QuoteCallException.invalidResponse();
            }
            // scanned 저장 위치는 #224에서 미확정이므로 여기서는 형식만 확인한다.
            String markdown = markdownNode.asString();
            return markdown.isBlank() ? Optional.empty() : Optional.of(markdown);
        } catch (QuoteCallException e) {
            throw e;
        } catch (RuntimeException e) {
            // Jackson 오류 메시지에 변환된 글이나 금액이 실릴 수 있어 원인을 그대로 넘기지 않는다.
            throw QuoteCallException.invalidResponse();
        }
    }
}
