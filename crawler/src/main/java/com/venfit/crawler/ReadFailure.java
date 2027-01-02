package com.venfit.crawler;

/** 페이지를 읽지 못한 까닭. 메시지에 주소와 본문을 넣지 않는다. */
class ReadFailure extends RuntimeException {

    enum Reason {
        SEARCH_FAILED(503, "POLICY_UNAVAILABLE", "웹 검색 결과를 받지 못했습니다."),
        URL_NOT_ALLOWED(422, "VALIDATION_FAILED", "http·https의 80·443 포트로 열리는 주소만 읽을 수 있습니다."),
        ADDRESS_BLOCKED(422, "VALIDATION_FAILED", "인터넷에 공개된 주소만 읽을 수 있습니다."),
        UNSUPPORTED_TYPE(422, "VALIDATION_FAILED", "글로 된 페이지만 읽을 수 있습니다."),
        TOO_LARGE(422, "VALIDATION_FAILED", "페이지가 너무 커서 읽지 않았습니다."),
        TOO_MANY_REDIRECTS(422, "VALIDATION_FAILED", "다른 주소로 너무 여러 번 넘어가 읽지 않았습니다."),
        PAGE_NOT_FOUND(404, "NOT_FOUND", "페이지가 없습니다."),
        SITE_ERROR(503, "POLICY_UNAVAILABLE", "사이트가 페이지를 주지 않았습니다."),
        CONNECTION_FAILED(503, "POLICY_UNAVAILABLE", "사이트에 연결하지 못했습니다."),
        TIMEOUT(503, "POLICY_UNAVAILABLE", "사이트가 제때 답하지 않았습니다."),
        BUSY(503, "POLICY_UNAVAILABLE", "웹 탐색 요청이 많습니다. 잠시 뒤 다시 시도해 주세요.");

        final int status;
        final String code;
        final String message;

        Reason(int status, String code, String message) {
            this.status = status;
            this.code = code;
            this.message = message;
        }
    }

    final Reason reason;

    ReadFailure(Reason reason) {
        super(reason.message);
        this.reason = reason;
    }
}
