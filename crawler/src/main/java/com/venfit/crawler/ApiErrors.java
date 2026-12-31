package com.venfit.crawler;

import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler
    ResponseEntity<Object> failed(ReadFailure e) {
        return body(e.reason.status, e.reason.code, e.reason.message);
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MethodArgumentNotValidException.class
    })
    ResponseEntity<Object> invalid() {
        return body(422, "VALIDATION_FAILED", "읽을 주소(url)를 확인해 주세요.");
    }

    private static ResponseEntity<Object> body(int status, String code, String message) {
        return ResponseEntity.status(status)
                .body(
                        Map.of(
                                "error",
                                Map.of(
                                        "code",
                                        code,
                                        "message",
                                        message,
                                        "details",
                                        status == 422 ? List.of("url") : List.of(),
                                        "traceId",
                                        MDC.get("trace_id"))));
    }
}
