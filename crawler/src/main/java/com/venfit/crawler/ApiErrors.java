package com.venfit.crawler;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler
    ResponseEntity<Object> failed(ReadFailure e) {
        return body(
                e.reason.status,
                e.reason.code,
                e.reason.message,
                e.reason.status == 422 ? List.of("url") : List.of());
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MethodArgumentNotValidException.class
    })
    ResponseEntity<Object> invalid(HttpServletRequest request) {
        if (SearchController.PATH.equals(
                request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))) {
            return invalidSearch(new SearchController.InvalidSearch(List.of("query")));
        }
        return body(422, "VALIDATION_FAILED", "읽을 주소(url)를 확인해 주세요.", List.of("url"));
    }

    @ExceptionHandler
    ResponseEntity<Object> invalidSearch(SearchController.InvalidSearch e) {
        return body(422, "VALIDATION_FAILED", "검색 입력값을 확인해 주세요.", e.fields);
    }

    private static ResponseEntity<Object> body(
            int status, String code, String message, List<String> details) {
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
                                        details,
                                        "traceId",
                                        MDC.get("trace_id"))));
    }
}
