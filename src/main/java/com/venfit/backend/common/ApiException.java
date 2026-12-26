package com.venfit.backend.common;

import java.util.List;

/** message와 details에 토큰·금액·메일 본문·연락처를 넣지 않는다. */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final List<String> details;

    public ApiException(ErrorCode code, String message) {
        this(code, message, List.of());
    }

    public ApiException(ErrorCode code, String message, List<String> details) {
        super(message);
        this.code = code;
        this.details = details;
    }

    public ErrorCode code() {
        return code;
    }

    public List<String> details() {
        return details;
    }
}
