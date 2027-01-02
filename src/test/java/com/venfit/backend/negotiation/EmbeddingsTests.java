package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.SocketTimeoutException;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import software.amazon.awssdk.services.bedrockruntime.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelRequest;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class EmbeddingsTests {

    private static final String QUERY = "금속 부품의 단가 인하 근거";
    private static final String FACT = "가상 업체와 30개 계약";
    private static final String BODY = "시험용 Bedrock 오류 응답 본문";
    private static final String ERROR_MESSAGE = QUERY + " " + FACT + " " + BODY;

    @ParameterizedTest(name = "{index}: {1}")
    @MethodSource("failures")
    void logsOnlySafeFailureDetails(SdkException failure, String details, CapturedOutput output) {
        BedrockRuntimeClient bedrock = mock();
        when(bedrock.invokeModel(ArgumentMatchers.<Consumer<InvokeModelRequest.Builder>>any()))
                .thenThrow(failure);
        var embeddings = new Embeddings(bedrock, "test-model", 1024, new JsonMapper());

        assertThatThrownBy(() -> embeddings.embed(QUERY + "\n" + FACT, 1024))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode().value()).isEqualTo(503))
                .hasNoCause();
        assertThat(output.getAll()).contains(details).doesNotContain(QUERY, FACT, BODY);
    }

    private static Stream<Arguments> failures() {
        return Stream.of(
                Arguments.of(
                        AccessDeniedException.builder()
                                .statusCode(403)
                                .message(ERROR_MESSAGE)
                                .build(),
                        "exception=AccessDeniedException bedrock_status=403"),
                Arguments.of(
                        ApiCallTimeoutException.create(ERROR_MESSAGE, null),
                        "exception=ApiCallTimeoutException bedrock_status=none"),
                Arguments.of(
                        ApiCallAttemptTimeoutException.create(ERROR_MESSAGE, null),
                        "exception=ApiCallAttemptTimeoutException bedrock_status=none"),
                Arguments.of(
                        SdkClientException.create(BODY, new SocketTimeoutException(ERROR_MESSAGE)),
                        "exception=SocketTimeoutException bedrock_status=none"));
    }
}
