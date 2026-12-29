package com.venfit.backend.quote;

import java.net.SocketTimeoutException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.server.ResponseStatusException;

/** R-04(추출)·R-05(변환) 외부 호출 실패와 재시도 구분. 연결 실패·시간 초과·5xx·401만 다시 시도한다. */
public class QuoteCallException extends RuntimeException {

    private final boolean retryable;
    private final String reason;

    private QuoteCallException(boolean retryable, String reason, String message) {
        super(message);
        this.retryable = retryable;
        this.reason = reason;
    }

    public boolean retryable() {
        return retryable;
    }

    public String reason() {
        return reason;
    }

    /** 연결 실패·시간 초과 외에 HTTP 상태로는 5xx와 401만 다시 시도한다. 400·403·404·409·422·429 등은 바로 실패한다. */
    public static boolean isRetryableStatus(int status) {
        return status == 401 || (status >= 500 && status <= 599);
    }

    public static QuoteCallException status(int status) {
        return new QuoteCallException(
                isRetryableStatus(status), "HTTP_" + status, "외부 호출 응답 " + status);
    }

    public static QuoteCallException transport(Throwable cause) {
        boolean timeout = isTimeout(cause);
        return new QuoteCallException(
                true,
                timeout ? "TIMEOUT" : "CONNECTION_FAILED",
                timeout ? "외부 호출 시간이 초과되었습니다." : "외부 호출에 연결하지 못했습니다.");
    }

    public static QuoteCallException invalidResponse() {
        return new QuoteCallException(false, "INVALID_RESPONSE", "외부 호출 응답 형식이 올바르지 않습니다.");
    }

    public static QuoteCallException tokenUnavailable() {
        return new QuoteCallException(true, "TOKEN_UNAVAILABLE", "에이전트 서비스 토큰을 읽을 수 없습니다.");
    }

    /** 예외(또는 cause)가 재시도 대상인지 판정한다. R-04와 R-05가 같은 기준을 쓴다. */
    static boolean isRetryable(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof QuoteCallException call) {
            return call.retryable();
        }
        if (cause instanceof HttpStatusCodeException http) {
            return isRetryableStatus(http.getStatusCode().value());
        }
        if (cause instanceof ResourceAccessException) {
            return true;
        }
        return true;
    }

    /** 로그와 task_run.result.reason에 남길 안전한 사유. 응답 본문이나 원문은 담지 않는다. */
    static String reasonOf(Throwable error) {
        Throwable cause = unwrap(error);
        if (cause instanceof QuoteCallException call) {
            return call.reason();
        }
        if (cause instanceof HttpStatusCodeException http) {
            return "HTTP_" + http.getStatusCode().value();
        }
        if (cause instanceof ResourceAccessException) {
            return isTimeout(cause) ? "TIMEOUT" : "CONNECTION_FAILED";
        }
        return cause.getClass().getSimpleName();
    }

    private static Throwable unwrap(Throwable error) {
        if (error instanceof ResponseStatusException rse && rse.getCause() != null) {
            return rse.getCause();
        }
        return error;
    }

    private static boolean isTimeout(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof SocketTimeoutException
                    || "java.net.http.HttpTimeoutException".equals(cur.getClass().getName())) {
                return true;
            }
        }
        return false;
    }
}
