package com.venfit.erp.connector.vdf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.ObjectMapper;

class VdfWritesTests {

    @Test
    void doesNotResendAfterCsrfRejectionWhenTimeIsShort() {
        var headers = new HttpHeaders();
        headers.set("X-CSRF-Token", "Required");
        var sent = new AtomicInteger();
        var session =
                new VdfWrites(null, new ObjectMapper())
                        .session(
                                () -> ResponseEntity.ok().header("X-CSRF-Token", "token").build(),
                                () -> false);
        assertThrows(
                VdfWrites.CsrfRejected.class,
                () ->
                        session.post(
                                Map.of(),
                                (csrf, payload) -> {
                                    sent.incrementAndGet();
                                    throw HttpClientErrorException.create(
                                            HttpStatus.FORBIDDEN, "", headers, new byte[0], null);
                                }));
        assertEquals(1, sent.get());
    }
}
