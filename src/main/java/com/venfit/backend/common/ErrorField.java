package com.venfit.backend.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

/**
 * VALIDATION_FAILED와 MISSING_REQUIRED의 details 원소. field는 요청 필드나 헤더 이름이고, 품목행의 문제일 때만 lineId가 있다.
 */
public record ErrorField(String field, @JsonInclude(JsonInclude.Include.NON_NULL) UUID lineId) {

    /** 중첩된 필드의 경로는 마지막 이름만 남긴다. lines[0].requestedQty는 requestedQty다. */
    static ErrorField of(String path, UUID lineId) {
        return new ErrorField(
                path.substring(path.lastIndexOf('.') + 1).replaceAll("\\[.*", ""), lineId);
    }
}
