package com.venfit.backend.negotiation;

import java.net.SocketTimeoutException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 검색 문장을 Bedrock Titan으로 임베딩한다. 저장된 벡터와 모델·차원이 같아야 한다. */
class Embeddings {

    private static final Logger log = LoggerFactory.getLogger(Embeddings.class);

    private final BedrockRuntimeClient bedrock;
    private final String modelId;
    private final int dimension;
    private final JsonMapper json;

    /** bedrock이 null이면 모델을 정하지 않은 설치본이다. */
    Embeddings(BedrockRuntimeClient bedrock, String modelId, int dimension, JsonMapper json) {
        this.bedrock = bedrock;
        this.modelId = modelId;
        this.dimension = dimension;
        this.json = json;
    }

    /** pgvector가 읽는 [0.1,0.2] 모양의 글자. 설정이 저장된 벡터의 차원(stored)과 다르면 모델을 부르지 않는다. */
    String embed(String text, int stored) {
        if (bedrock == null || dimension != stored) {
            throw unavailable();
        }
        byte[] body = json.writeValueAsBytes(Map.of("inputText", text, "dimensions", dimension));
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
                    "법령 검색 임베딩 호출 실패 exception={} bedrock_status={}",
                    failureType(e),
                    e instanceof SdkServiceException service ? service.statusCode() : "none");
            throw unavailable();
        }
        if (vector.size() != dimension) {
            throw unavailable();
        }
        return vector.toString();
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

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "검색용 임베딩 모델을 사용할 수 없습니다.");
    }
}
