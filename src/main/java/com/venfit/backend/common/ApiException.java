package com.venfit.backend.common;

import java.util.List;

/** message와 details에 토큰·금액·메일 본문·연락처를 넣지 않는다. */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final List<String> details;
    private final List<ErrorField> fields;

    public ApiException(ErrorCode code, String message) {
        this(code, message, List.of());
    }

    /** VALIDATION_FAILED와 MISSING_REQUIRED의 details에는 요청 필드나 헤더의 이름을 넣는다. */
    public ApiException(ErrorCode code, String message, List<String> details) {
        this(
                code,
                message,
                details,
                details.stream().map(name -> ErrorField.of(name, null)).toList());
    }

    /** 품목행을 함께 알리거나, details가 응답에 나가면 안 되는 내부 사유일 때 쓴다. */
    public ApiException(
            ErrorCode code, String message, List<String> details, List<ErrorField> fields) {
        super(message);
        this.code = code;
        this.details = details;
        this.fields = fields.stream().distinct().toList();
    }

    public ErrorCode code() {
        return code;
    }

    public List<String> details() {
        return details;
    }

    /** VALIDATION_FAILED와 MISSING_REQUIRED의 응답에 details 대신 나간다. */
    public List<ErrorField> fields() {
        return fields;
    }
}
