package com.venfit.erp;

import java.util.List;

/** API 명세서의 오류 코드로 끝나는 실패. message에 토큰·금액·메일 본문·연락처를 넣지 않는다. */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final List<String> details;

    public ApiException(int status, String code, String message) {
        this(status, code, message, List.of());
    }

    public ApiException(int status, String code, String message, List<String> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = List.copyOf(details);
    }

    public List<String> details() {
        return details;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException unavailable() {
        return new ApiException(503, "ERP_UNAVAILABLE", "ERP 응답을 확인하지 못했습니다.");
    }

    public static ApiException validation() {
        return new ApiException(422, "VALIDATION_FAILED", "요청 값을 확인해 주세요.");
    }

    public static ApiException authRequired() {
        return new ApiException(401, "AUTH_REQUIRED", "유효한 ERP 토큰이 필요합니다.");
    }
}
