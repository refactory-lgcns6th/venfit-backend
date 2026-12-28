package com.venfit.backend.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 쿠버네티스가 없는 노트북(bootRun)에서만 정해 둔 값과 견준다. 값이 없으면 모두 거절한다. */
@Component
@Profile("local")
class LocalToolCaller implements ToolCaller {

    private final String expected;

    LocalToolCaller(@Value("${venfit.tools.local-token:}") String expected) {
        this.expected = expected;
    }

    @Override
    public boolean isAgent(String token) {
        return !expected.isBlank()
                && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8));
    }
}
