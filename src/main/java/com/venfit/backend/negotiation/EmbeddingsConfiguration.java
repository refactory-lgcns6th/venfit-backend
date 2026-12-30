package com.venfit.backend.negotiation;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class EmbeddingsConfiguration {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingsConfiguration.class);

    /** 노트북에는 AWS가 없으므로 모델이 없어도 뜨고, 부를 때 503으로 답한다. */
    @Bean
    Embeddings embeddings(
            @Value("${TERM_EMBEDDING_MODEL_ID:}") String modelId,
            @Value("${TERM_EMBEDDING_DIMENSION:1024}") int dimension,
            JsonMapper json) {
        if (modelId.isBlank()) {
            log.warn("TERM_EMBEDDING_MODEL_ID가 없어 법령 검색을 쓸 수 없습니다.");
            return new Embeddings(null, modelId, dimension, json);
        }
        return new Embeddings(
                BedrockRuntimeClient.builder()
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
}
