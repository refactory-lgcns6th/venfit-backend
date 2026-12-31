package com.venfit.backend.common;

import tools.jackson.databind.JsonNode;

/** PostgreSQL은 NUL 문자를 저장하지 못한다. */
public final class NulChars {

    private NulChars() {}

    /** 객체의 키와 배열 안쪽 값까지 본다. */
    public static boolean in(JsonNode node) {
        if (node.isString()) {
            return node.asString().indexOf(0) >= 0;
        }
        if (node.isObject()) {
            return node.properties().stream()
                    .anyMatch(field -> field.getKey().indexOf(0) >= 0 || in(field.getValue()));
        }
        return node.valueStream().anyMatch(NulChars::in);
    }
}
