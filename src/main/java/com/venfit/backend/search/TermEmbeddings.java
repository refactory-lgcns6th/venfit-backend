package com.venfit.backend.search;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.annotation.PreDestroy;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-01 표현 검색용 Bedrock Titan V2 임베딩 호출. 입력 원문은 로그에 남기지 않는다. */
@Component
class TermEmbeddings {

    private static final Logger log = LoggerFactory.getLogger(TermEmbeddings.class);

    private final BedrockRuntimeClient bedrock;
    private final String modelId;
    private final int dimension;
    private final JsonMapper json;

    @org.springframework.beans.factory.annotation.Autowired
    TermEmbeddings(
            @Value("${TERM_EMBEDDING_MODEL_ID:}") String modelId,
            @Value("${TERM_EMBEDDING_DIMENSION:1024}") int dimension,
            JsonMapper json) {
        this(
                modelId == null || modelId.isBlank()
                        ? null
                        : BedrockRuntimeClient.builder()
                                .httpClientBuilder(
                                        UrlConnectionHttpClient.builder()
                                                .connectionTimeout(Duration.ofSeconds(3))
                                                .socketTimeout(Duration.ofSeconds(5)))
                                .overrideConfiguration(config ->
                                        config.apiCallTimeout(Duration.ofSeconds(12))
                                                .apiCallAttemptTimeout(Duration.ofSeconds(5)))
                                .build(),
                modelId,
                dimension,
                json);
    }

    TermEmbeddings(BedrockRuntimeClient bedrock, String modelId, int dimension, JsonMapper json) {
        this.bedrock = bedrock;
        this.modelId = modelId == null ? "" : modelId.trim();
        this.dimension = dimension;
        this.json = json;
    }

    boolean configured() {
        return bedrock != null && dimension > 0;
    }

    @PreDestroy
    void close() {
        if (bedrock != null) {
            bedrock.close();
        }
    }

    String modelId() {
        return modelId;
    }

    int dimension() {
        return dimension;
    }

    double[] embed(String input) {
        if (bedrock == null || dimension <= 0) {
            throw unavailable();
        }
        byte[] body = json.writeValueAsBytes(Map.of("inputText", input, "dimensions", dimension));
        JsonNode vector;
        try {
            var answer =
                    bedrock.invokeModel(r ->
                            r.modelId(modelId)
                                    .contentType("application/json")
                                    .accept("application/json")
                                    .body(SdkBytes.fromByteArray(body)));
            vector = json.readTree(answer.body().asByteArray()).path("embedding");
        } catch (SdkException e) {
            log.warn(
                    "표현 검색 임베딩 호출 실패 exception={} bedrock_status={}",
                    failureType(e),
                    e instanceof SdkServiceException service ? service.statusCode() : "none");
            throw unavailable();
        } catch (JacksonException e) {
            log.warn("표현 검색 임베딩 응답 파싱 실패 exception={}", e.getClass().getSimpleName());
            throw unavailable();
        }
        if (!vector.isArray() || vector.size() != dimension) {
            throw new ApiException(ErrorCode.EMBEDDING_MODEL_MISMATCH, "임베딩 차원이 일치하지 않습니다.");
        }
        double[] result = new double[dimension];
        for (int i = 0; i < dimension; i++) {
            JsonNode item = vector.get(i);
            if (item == null || !item.isNumber()) {
                throw unavailable();
            }
            result[i] = item.doubleValue();
        }
        return result;
    }

    private static String failureType(SdkException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiCallTimeoutException
                    || cause instanceof ApiCallAttemptTimeoutException
                    || cause instanceof SocketTimeoutException) {
                return cause.getClass().getSimpleName();
            }
        }
        return error.getClass().getSimpleName();
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.SEARCH_UNAVAILABLE, "표현 검색 임베딩을 사용할 수 없습니다.");
    }
}
