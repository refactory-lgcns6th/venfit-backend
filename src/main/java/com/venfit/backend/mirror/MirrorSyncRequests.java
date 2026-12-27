package com.venfit.backend.mirror;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.rfq.RfqLines;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class MirrorSyncRequests {

    record Accepted(UUID taskRunId) {}

    private final Access access;
    private final JdbcClient jdbc;
    private final Tasks tasks;
    private final RfqLines lines;

    MirrorSyncRequests(Access access, JdbcClient jdbc, Tasks tasks, RfqLines lines) {
        this.access = access;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.lines = lines;
    }

    @Transactional
    public Accepted enqueue(String key, Map<String, Object> body) {
        CurrentUser user = access.currentUser();
        if (!user.roles().contains(Role.ADMIN) && !user.roles().contains(Role.OPERATOR)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
        if (!body.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "동기화 요청 본문은 빈 객체여야 합니다.");
        }
        String eventId = key.strip();
        String normalized = RfqLines.key(eventId);
        UUID tenant = access.tenantId();
        // MirrorSync가 대기 요청을 확인하고 정기 실행을 등록하는 사이에 새 요청이 끼어들지 않게 한다.
        lines.serialize("mirror-sync.start");
        var previous =
                jdbc.sql(
                                """
                                SELECT task_run_id FROM venfit.task_run
                                WHERE tenant_id = ? AND task = 'MIRROR_SYNC' AND start_kind = 'USER_ACTION'
                                  AND lower(replace(event_id, '-', '')) = ?
                                """)
                        .params(tenant, normalized)
                        .query(UUID.class)
                        .optional();
        if (previous.isPresent()) {
            return new Accepted(previous.get());
        }
        boolean busy =
                jdbc.sql(
                                """
                                SELECT EXISTS (SELECT FROM venfit.task_run
                                    WHERE tenant_id = ? AND task = 'MIRROR_SYNC' AND status IN ('PENDING', 'RUNNING'))
                                """)
                        .param(tenant)
                        .query(Boolean.class)
                        .single();
        if (busy) {
            throw new ApiException(ErrorCode.SYNC_IN_PROGRESS, "이미 대기 중이거나 실행 중인 동기화가 있습니다.");
        }
        return new Accepted(
                tasks.enqueue(
                        new Tasks.TaskCommand(
                                "USER_ACTION",
                                eventId,
                                "MIRROR_SYNC",
                                null,
                                user.empNo(),
                                Map.of())));
    }
}
