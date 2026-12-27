package com.venfit.backend.common;

import java.util.List;
import java.util.function.Function;

/** 공통 목록 형식 {"data": [...], "meta": {"nextCursor": ...}}. 마지막 쪽이면 nextCursor가 null이다. */
public record Page<T>(List<T> data, Meta meta) {

    public record Meta(String nextCursor) {}

    /** 기본 20, 최대 100(API 명세서 공통 규칙). */
    public static int limit(Integer requested) {
        if (requested != null && (requested < 1 || requested > 100)) {
            throw new ApiException(ErrorCode.INVALID_QUERY, "limit은 1~100입니다.", List.of("limit"));
        }
        return requested == null ? 20 : requested;
    }

    /** rows는 limit보다 한 건 더 읽은 것이다. 커서는 이 쪽의 마지막 항목에서 만든다. */
    public static <T> Page<T> of(List<T> rows, int limit, Function<T, Object> cursor) {
        boolean more = rows.size() > limit;
        List<T> page = more ? rows.subList(0, limit) : rows;
        return new Page<>(page, new Meta(more ? cursor.apply(page.getLast()).toString() : null));
    }
}
