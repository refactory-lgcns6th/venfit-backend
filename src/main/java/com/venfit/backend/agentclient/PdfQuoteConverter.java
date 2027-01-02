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
                            String notice = failureNotice(res.getBody());
                            if (notice != null) {
                                throw new UnreadablePdf(notice);
                            }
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

    // R-05의 고정 안내와 쪽 번호만 허용한다. 원문이나 내부 오류가 섞이면 전체를 버린다.
    private String failureNotice(InputStream body) {
        try {
            byte[] raw = body.readNBytes(4097);
            if (raw.length > 4096) {
                return null;
            }
            JsonNode message = json.readTree(raw).path("error").path("message");
            if (!message.isString()) {
                return null;
            }
            String text = message.asString();
            return switch (text) {
                case "20MB를 넘는 파일입니다.",
                        "내용이 없는 PDF입니다.",
                        "PDF의 내용을 읽지 못했습니다.",
                        "20쪽을 넘는 PDF입니다.",
                        "쪽 크기가 너무 큰 PDF입니다.",
                        "암호나 보안 설정이 걸린 PDF입니다.",
                        "PDF가 아니거나 손상된 파일입니다." ->
                        text;
                default ->
                        text.matches("글자를 읽지 못한 쪽이 있습니다: [1-9][0-9]?(?:, [1-9][0-9]?){0,100}쪽")
                                ? (text.length() <= 100 ? text : text.substring(0, 99) + "…")
                                : null;
            };
        } catch (IOException | tools.jackson.core.JacksonException ignored) {
            return null;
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
