package com.venfit.backend.common;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler
    ResponseEntity<Object> api(ApiException e) {
        String trace = MDC.get("trace_id");
        boolean input =
                e.code() == ErrorCode.VALIDATION_FAILED || e.code() == ErrorCode.MISSING_REQUIRED;
        return ResponseEntity.status(e.code().status)
                .contentType(MediaType.APPLICATION_JSON) // SSE나 PDF를 요청했어도 오류는 JSON으로 준다
                .body(
                        Map.of(
                                "error",
                                Map.of(
                                        "code",
                                        e.code(),
                                        "message",
                                        e.getMessage(),
                                        "details",
                                        input ? e.fields() : e.details(),
                                        "traceId",
                                        trace == null ? "" : trace)));
    }

    @ExceptionHandler
    ResponseEntity<Object> invalid(MethodArgumentNotValidException e) {
        var fields =
                e.getFieldErrors().stream()
                        .map(f -> ErrorField.of(f.getField(), lineId(e, f.getField())))
                        .toList();
        return api(
                new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.of(), fields));
    }

    /** 본문 바로 아래 배열의 원소가 품목행이면 그 ID. 더 안쪽은 getter가 없는 본문(U-011)에서 읽다가 실패하므로 보지 않는다. */
    private static UUID lineId(MethodArgumentNotValidException e, String path) {
        String first = path.split("\\.", 2)[0];
        return first.endsWith("]")
                        && e.getBindingResult().getRawFieldValue(first) instanceof LineInput line
                ? line.purchaseRequestLineId()
                : null;
    }

    @ExceptionHandler
    ResponseEntity<Object> header(MissingRequestHeaderException e) {
        return api(
                new ApiException(
                        ErrorCode.VALIDATION_FAILED, "필수 헤더가 없습니다.", List.of(e.getHeaderName())));
    }

    @ExceptionHandler
    ResponseEntity<Object> unreadable(HttpMessageNotReadableException e) {
        List<String> fields = List.of();
        if (e.getCause() instanceof JacksonException binding
                && !(binding instanceof UnrecognizedPropertyException)) {
            fields =
                    binding.getPath().reversed().stream()
                            .filter(ref ->
                                    !(ref.from() instanceof Map)
                                            && !(ref.from() instanceof Class<?> type
                                                    && Map.class.isAssignableFrom(type)))
                            .map(ref -> ref.getPropertyName())
                            .filter(Objects::nonNull)
                            .limit(1)
                            .toList();
        }
        return api(new ApiException(ErrorCode.VALIDATION_FAILED, "요청 본문을 읽을 수 없습니다.", fields));
    }

    /** 숫자나 UUID가 아닌 값. 주소에 있으면 없는 대상이고, 검색 조건이면 형식이 잘못된 것이다. */
    @ExceptionHandler
    ResponseEntity<Object> mismatch(MethodArgumentTypeMismatchException e) {
        return api(
                e.getParameter().hasParameterAnnotation(PathVariable.class)
                        ? new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.")
                        : new ApiException(
                                ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", List.of(e.getName())));
    }
}
