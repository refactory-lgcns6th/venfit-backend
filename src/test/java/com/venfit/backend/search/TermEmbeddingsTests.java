package com.venfit.backend.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse;
import tools.jackson.databind.json.JsonMapper;

/** T-01 Bedrock 임베딩 응답·오류 처리 단위 시험. */
class TermEmbeddingsTests {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void embedsAndHandlesMismatchMalformedJsonAndSdkFailure() {
        BedrockRuntimeClient bedrock = mock(BedrockRuntimeClient.class);
        var embeddings = new TermEmbeddings(bedrock, "amazon.titan-embed-text-v2:0", 2, json);
        assertThat(embeddings.configured()).isTrue();

        when(bedrock.invokeModel(any(Consumer.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(SdkBytes.fromUtf8String("{\"embedding\":[0.25,0.75]}"))
                                .build());
        assertThat(embeddings.embed("밸브")).containsExactly(0.25, 0.75);

        when(bedrock.invokeModel(any(Consumer.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(SdkBytes.fromUtf8String("{\"embedding\":[0.25]}"))
                                .build());
        assertThatThrownBy(() -> embeddings.embed("밸브"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.EMBEDDING_MODEL_MISMATCH);

        when(bedrock.invokeModel(any(Consumer.class)))
                .thenReturn(
                        InvokeModelResponse.builder()
                                .body(SdkBytes.fromUtf8String("{not-json"))
                                .build());
        assertThatThrownBy(() -> embeddings.embed("밸브"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.SEARCH_UNAVAILABLE);

        when(bedrock.invokeModel(any(Consumer.class)))
                .thenThrow(SdkClientException.create("timeout"));
        assertThatThrownBy(() -> embeddings.embed("밸브"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.SEARCH_UNAVAILABLE);

        var unconfigured = new TermEmbeddings(null, "", 1024, json);
        assertThat(unconfigured.configured()).isFalse();
        assertThatThrownBy(() -> unconfigured.embed("밸브"))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.SEARCH_UNAVAILABLE);
    }
}
