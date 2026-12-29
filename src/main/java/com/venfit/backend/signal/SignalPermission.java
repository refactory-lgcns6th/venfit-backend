package com.venfit.backend.signal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 업체 품목 신호 전송 동의(U-103, U-104). 중앙 통지는 여기서 남긴 변경 기록을 버전 순으로 읽어 따로 한다. */
@RestController
@RequestMapping("/api/v1/admin/signal-permission")
class SignalPermission {

    private static final String KEY = "signal/consent";

    /** 설정은 UUID가 없어 키의 해시로 기록의 대상을 가리킨다. */
    private static final UUID TARGET = UUID.nameUUIDFromBytes(KEY.getBytes(StandardCharsets.UTF_8));

    /** 보내는 항목은 명세에 고정돼 있다. */
    private static final List<String> FIELDS =
            List.of("businessRegNo", "itemName", "specs", "evidenceKind", "baseMonth");

    /** 열거형으로 받으면 숫자 0이 APPROVED로 읽힌다. */
    record Change(@NotNull @Pattern(regexp = "APPROVED|WITHDRAWN") String status) {}

    record Changed(int version, String status, Instant decidedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Permission(
            int version, String status, String decidedBy, Instant decidedAt, List<String> fields) {}

    private record Saved(int version, String status, String decidedBy, String decidedAt) {}

    private final Access access;
    private final JdbcClient jdbc;

    SignalPermission(Access access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    /** U-103 */
    @GetMapping
    Data<Permission> read() {
        requireAdmin();
        return new Data<>(
                saved().map(s ->
                                new Permission(
                                        s.version(),
                                        s.status(),
                                        s.decidedBy(),
                                        Instant.parse(s.decidedAt()),
                                        FIELDS))
                        .orElseGet(() -> new Permission(0, "NOT_SET", null, null, FIELDS)));
    }

    /** U-104. 같은 결정을 다시 보내면 바뀐 것이 없으므로 처음 결정을 돌려준다. */
    @PostMapping
    @Transactional
    public Data<Changed> change(@Valid @RequestBody Change request) {
        String admin = requireAdmin();
        String status = request.status();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        int changed =
                jdbc.sql(
                                """
                                INSERT INTO venfit.app_config AS c (config_key, tenant_id, value, updated_by)
                                VALUES (:key, :tenant, jsonb_build_object('status', :status::text, 'decided_by', :admin::text, 'decided_at', :now::text), :admin)
                                ON CONFLICT (config_key) DO UPDATE SET value = c.value || excluded.value, version = c.version + 1, updated_by = excluded.updated_by, updated_at = now()
                                WHERE c.tenant_id = excluded.tenant_id AND c.value ->> 'status' IS DISTINCT FROM excluded.value ->> 'status'
                                """)
                        .param("key", KEY)
                        .param("tenant", access.tenantId())
                        .param("status", status)
                        .param("admin", admin)
                        .param("now", now.toString())
                        .update();
        Saved saved = saved().orElseThrow();
        if (changed == 1) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.work_record (tenant_id, kind, actor_kind, actor, target_type, target_id, detail)
                            VALUES (:tenant, 'CONFIG_CHANGED', 'USER', :admin, 'APP_CONFIG', :target,
                                    jsonb_build_object('config_key', :key::text, 'previous_version', :version::int - 1, 'version', :version::int, 'status', :status::text, 'decidedAt', :now::text, 'request_id', gen_random_uuid()))
                            """)
                    .param("tenant", access.tenantId())
                    .param("admin", admin)
                    .param("key", KEY)
                    .param("target", TARGET)
                    .param("version", saved.version())
                    .param("status", status)
                    .param("now", now.toString())
                    .update();
        }
        return new Data<>(
                new Changed(saved.version(), saved.status(), Instant.parse(saved.decidedAt())));
    }

    private Optional<Saved> saved() {
        return jdbc.sql(
                        """
                        SELECT version, value ->> 'status' AS status, value ->> 'decided_by' AS decided_by, value ->> 'decided_at' AS decided_at
                        FROM venfit.app_config WHERE tenant_id = ? AND config_key = ?
                        """)
                .params(access.tenantId(), KEY)
                .query(Saved.class)
                .optional();
    }

    private String requireAdmin() {
        var user = access.currentUser();
        if (!user.roles().contains(Role.ADMIN)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "관리자만 할 수 있습니다.");
        }
        return user.empNo();
    }
}
