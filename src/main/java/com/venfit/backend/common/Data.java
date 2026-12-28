package com.venfit.backend.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** 공통 성공 형식 {"data": ..., "meta": ...}. meta는 일부를 불러오지 못했을 때만 있다. */
public record Data<T>(T data, @JsonInclude(JsonInclude.Include.NON_NULL) Meta meta) {

    public Data(T data) {
        this(data, null);
    }

    public record Meta(boolean partial, List<String> failedSources) {}
}
