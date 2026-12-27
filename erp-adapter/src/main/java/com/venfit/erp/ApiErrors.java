package com.venfit.erp;

import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler
    ResponseEntity<Object> api(ApiException e) {
        return body(e.status(), e.code(), e.getMessage(), e.details());
    }

    @ExceptionHandler
    ResponseEntity<Object> unauthorized(HttpClientErrorException.Unauthorized e) {
        return api(ApiException.authRequired());
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        ServletRequestBindingException.class,
        MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<Object> invalid() {
        return api(ApiException.validation());
    }

    @ExceptionHandler
    ResponseEntity<Object> forbidden(HttpClientErrorException.Forbidden e) {
        return body(403, "ERP_FORBIDDEN", "ERP 권한이 없습니다.", List.of());
    }

    @ExceptionHandler
    ResponseEntity<Object> erp(RestClientException e) {
        return body(503, "ERP_UNAVAILABLE", "ERP에 연결하지 못했습니다.", List.of());
    }

    private static ResponseEntity<Object> body(
            int status, String code, String message, List<String> details) {
        // 메일 원문(message/rfc822)을 요청한 경우에도 오류는 JSON으로 준다.
        String traceId = MDC.get("trace_id");
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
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
                                        traceId == null ? "" : traceId)));
    }
}
