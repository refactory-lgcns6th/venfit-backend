package com.venfit.backend.signal;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** U-103, U-104 */
class SignalPermissionTests extends RfqApiTest {

    private static final String PATH = "/api/v1/admin/signal-permission";
    private static final String CHANGES = "work_record WHERE kind = 'CONFIG_CHANGED'";

    @BeforeEach
    void admin() {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'signal/consent'").update();
        login("A00001", Role.ADMIN);
    }

    @Test
    void recordsEveryChangeInOrder() {
        var first = read(PATH).data();
        assertThat(first.path("status").asString()).isEqualTo("NOT_SET");
        assertThat(first.path("version").asInt(-1)).isZero();
        assertThat(first.has("decidedAt")).isFalse();
        assertThat(first.path("fields")).hasSize(5);

        var approved = change("APPROVED").data();
        assertThat(approved.path("version").asInt()).isEqualTo(1);
        assertThat(change("APPROVED").data()).isEqualTo(approved);
        assertThat(count(CHANGES)).isEqualTo(1);
        // 통지 작업이 남긴 값은 동의가 바뀌어도 지우지 않는다
        jdbc.sql(
                        "UPDATE venfit.app_config SET value = value || '{\"notified_version\": 1}' WHERE config_key = 'signal/consent'")
                .update();
        var withdrawn = change("WITHDRAWN").data();
        assertThat(withdrawn.path("version").asInt()).isEqualTo(2);
        var now = read(PATH).data();
        assertThat(now.path("status").asString()).isEqualTo("WITHDRAWN");
        assertThat(now.path("decidedBy").asString()).isEqualTo("A00001");
        assertThat(now.path("decidedAt")).isEqualTo(withdrawn.path("decidedAt"));
        assertThat(
                        value(
                                "SELECT value ->> 'notified_version' FROM venfit.app_config WHERE config_key = 'signal/consent'"))
                .isEqualTo("1");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT concat_ws(' ', detail ->> 'config_key', detail ->> 'previous_version', detail ->> 'version', detail ->> 'status') FROM venfit.work_record
                                        WHERE kind = 'CONFIG_CHANGED' AND target_type = 'APP_CONFIG' AND actor = 'A00001' ORDER BY work_record_id
                                        """)
                                .query(String.class)
                                .list())
                .containsExactly("signal/consent 0 1 APPROVED", "signal/consent 1 2 WITHDRAWN");
        assertThat(
                        value(
                                "SELECT count(DISTINCT (detail ->> 'request_id')::uuid) FROM venfit.work_record WHERE kind = 'CONFIG_CHANGED'"))
                .isEqualTo("2");
        assertThat(
                        value(
                                "SELECT detail ->> 'decidedAt' FROM venfit.work_record WHERE kind = 'CONFIG_CHANGED' ORDER BY work_record_id DESC LIMIT 1"))
                .isEqualTo(withdrawn.path("decidedAt").asString());
    }

    @Test
    void sameDecisionAtOnceIsRecordedOnce() {
        IntStream.range(0, 4).parallel().forEach(i -> change("APPROVED"));
        assertThat(read(PATH).data().path("version").asInt()).isEqualTo(1);
        assertThat(count(CHANGES)).isEqualTo(1);
    }

    @Test
    void onlyAdministrators() {
        for (Role role : List.of(Role.BUYER, Role.REQUESTER, Role.OPERATOR)) {
            login("P20101", role);
            assertThat(read(PATH).status()).isEqualTo(403);
            assertThat(change("APPROVED").status()).isEqualTo(403);
        }
        login("A00001", Role.ADMIN);
        assertThat(change("NOT_SET").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(write(PATH, null, Map.of()).code()).isEqualTo("VALIDATION_FAILED");
        // 숫자를 순서로 읽어 동의로 저장하면 안 된다
        assertThat(write(PATH, null, Map.of("status", 0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(count(CHANGES)).isZero();
    }

    private Reply change(String status) {
        return write(PATH, null, Map.of("status", status));
    }
}
