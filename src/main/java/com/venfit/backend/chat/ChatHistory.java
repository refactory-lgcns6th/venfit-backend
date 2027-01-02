package com.venfit.backend.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.purchase.PurchaseRequestDetails;
import com.venfit.backend.rfq.RfqLines;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** U-003 과거 대화 목록, U-004 상세, U-005 이어쓰기. 읽기만 하며 대화의 활동 시각도 바꾸지 않는다. */
@Service
class ChatHistory {

    private static final TypeReference<List<Item>> ITEMS = new TypeReference<>() {};

    /** 본인의 대화 c. 담당자의 품목별 대화는 지금도 그 구매요청의 담당일 때만 본다. */
    private static final String MINE =
            """
            c.tenant_id = :tenant AND c.emp_no = :emp AND c.channel IN (:channels)
              AND (c.purchase_request_line_id IS NULL OR EXISTS (
                  SELECT 1 FROM venfit.purchase_request_line l JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                  WHERE l.purchase_request_line_id = c.purchase_request_line_id AND p.tenant_id = c.tenant_id AND p.buyer_emp_no = :emp))
            """;

    /**
     * 대화 c와 이어진 업무. 본문에 적힌 번호로는 잇지 않는다. 품목행이 아직 없는 구매요청도 한 줄이다. 채팅만 하면 생기는 빈 초안(empty)은 진행 중인 업무가
     * 아니다.
     */
    private static final String WORK =
            """
            SELECT p.purchase_request_id, p.status, p.status = 'DRAFTING' AND l.purchase_request_line_id IS NULL AS empty, p.erp_pr_no, p.status IN ('SUBMITTING', 'RESULT_WAIT') AS submitted, p.created_at, l.purchase_request_line_id, l.line_no, l.erp_item_code, l.item_name,
                   COALESCE(l.closed_reason, l.line_status) AS line_status,
                   p.status IN ('CANCELLED', 'DELETED') OR l.closed_at IS NOT NULL AS ended,
                   EXISTS (SELECT 1 FROM venfit.draft d WHERE d.purchase_request_line_id = l.purchase_request_line_id
                           AND d.kind = 'ERP_TRANSFER' AND d.status = 'DONE')
                     AND NOT EXISTS (SELECT 1 FROM venfit.draft d WHERE d.purchase_request_line_id = l.purchase_request_line_id
                           AND d.kind = 'ERP_TRANSFER' AND d.status NOT IN ('DONE', 'CLOSED')) AS transferred
            FROM (SELECT r.purchase_request_id, NULL::uuid AS line_id FROM venfit.purchase_request r
                  WHERE c.purchase_request_line_id IS NULL AND r.conversation_id = c.conversation_id AND r.requester_emp_no = c.emp_no
                  UNION ALL
                  SELECT o.purchase_request_id, o.purchase_request_line_id FROM venfit.purchase_request_line o
                  WHERE o.purchase_request_line_id = c.purchase_request_line_id) k
            JOIN venfit.purchase_request p ON p.purchase_request_id = k.purchase_request_id AND p.tenant_id = c.tenant_id
            LEFT JOIN venfit.purchase_request_line l ON l.purchase_request_id = p.purchase_request_id
              AND (k.line_id IS NULL OR l.purchase_request_line_id = k.line_id)
            """;

    private static final String SUMMARY =
            """
            SELECT c.conversation_id, c.active_at, c.status, c.expired, c.purchase_request_line_id AS line_id, s.*
            FROM found c CROSS JOIN LATERAL (
                SELECT COALESCE(bool_and(w.ended), false) AS ended,
                       COALESCE(array_agg(DISTINCT w.purchase_request_id) FILTER (WHERE w.active), '{}') AS active_requests,
                       max(w.status) FILTER (WHERE w.active) AS active_status,
                       CASE WHEN count(w.erp_pr_no) > 0 THEN 'LINKED'
                            WHEN COALESCE(bool_or(w.submitted), false) OR c.channel = 'BUYER' AND c.purchase_request_line_id IS NULL THEN 'UNVERIFIED'
                            WHEN count(w.purchase_request_line_id) > 0 AND count(w.erp_item_code) = 0 THEN 'ITEM_UNIDENTIFIED'
                            ELSE 'BEFORE_REGISTRATION' END AS link_status,
                       COALESCE(array_agg(DISTINCT w.erp_pr_no) FILTER (WHERE w.erp_pr_no IS NOT NULL), '{}') AS pr_nos,
                       COALESCE(jsonb_agg(jsonb_build_object('itemCode', w.erp_item_code, 'itemName', w.item_name) ORDER BY w.created_at, w.line_no)
                           FILTER (WHERE w.item_name IS NOT NULL), '[]')::text AS items
                FROM (SELECT k.*, NOT k.empty AND NOT k.ended AND NOT k.transferred AS active FROM (\
            """
                    + WORK
                    + ") k) w) s ORDER BY c.active_at DESC, c.conversation_id DESC";

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final PurchaseRequestDetails requests;

    ChatHistory(Access access, JdbcClient jdbc, JsonMapper json, PurchaseRequestDetails requests) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.requests = requests;
    }

    enum LinkStatus {
        LINKED,
        BEFORE_REGISTRATION,
        ITEM_UNIDENTIFIED,
        /** ERP 등록 결과를 아직 모르거나, 품목행이 없는 담당자 대화라 어느 업무의 것인지 알 수 없다. */
        UNVERIFIED
    }

    record Item(String itemCode, String itemName) {}

    record Summary(
            UUID conversationId,
            Instant lastActiveAt,
            boolean isReadOnly,
            LinkStatus linkStatus,
            List<String> prNos,
            List<Item> items,
            boolean hasActiveWork) {}

    record Message(
            UUID chatMessageId,
            UUID turnId,
            String role,
            String content,
            @JsonRawValue String refs,
            Instant createdAt) {}

    /** status는 품목행 상태이고, 삭제된 행이면 종료 사유다. */
    record LineStatus(UUID purchaseRequestLineId, String status, Instant asOf) {}

    record Detail(
            UUID conversationId,
            boolean isReadOnly,
            String readOnlyReason,
            LinkStatus linkStatus,
            List<Message> messages,
            List<LineStatus> currentStatus,
            boolean resumable) {}

    /**
     * taskRunId는 이 대화의 가장 최근 채팅 실행이다. stage는 등록 전이면 구매요청 status, 등록 뒤면 U-021의 stage이며 담당자의 품목별 대화면
     * 그 품목행의 것이다. 진행 중인 구매요청이 여럿이면 어느 것인지 정할 수 없어 stage는 null이고 purchaseRequestId는 없다.
     */
    record Resumed(
            UUID conversationId,
            UUID taskRunId,
            String stage,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID purchaseRequestId) {}

    /** 검색 조건. from과 to는 마지막 활동 시각의 한국 날짜이며 그날을 포함한다. */
    record Filter(String itemCode, String itemName, String prNo, LocalDate from, LocalDate to) {}

    /** activeRequests는 진행 중인 구매요청이고, activeStatus는 그것이 하나일 때만 뜻이 있다. lineId는 담당자의 품목별 대화에만 있다. */
    private record Found(
            Summary summary,
            boolean ended,
            boolean expired,
            List<UUID> activeRequests,
            String activeStatus,
            UUID lineId) {

        /** 메시지를 더 보낼 수 있고 진행 중인 업무가 있다. */
        boolean resumable() {
            return summary.hasActiveWork() && !summary.isReadOnly();
        }
    }

    private record Cursor(OffsetDateTime activeAt, UUID id) {

        static Cursor of(Summary last) {
            return new Cursor(last.lastActiveAt().atOffset(ZoneOffset.UTC), last.conversationId());
        }

        static Cursor parse(String value) {
            try {
                String[] parts = value.split("_", 2);
                return new Cursor(
                        inRange("cursor", OffsetDateTime.parse(parts[0])),
                        UUID.fromString(parts[1]));
            } catch (DateTimeException
                    | IllegalArgumentException
                    | ArrayIndexOutOfBoundsException e) {
                throw invalid("cursor");
            }
        }

        @Override
        public String toString() {
            return activeAt.toInstant() + "_" + id;
        }
    }

    /** U-003. 최근에 쓴 순서로 준다. 품목과 구매요청 번호 조건은 같은 품목행에서 모두 맞아야 한다. */
    Page<Summary> list(CurrentUser user, Filter filter, String cursor, Integer limit) {
        int size = Page.limit(limit);
        Cursor after = StringUtils.hasText(cursor) ? Cursor.parse(cursor) : null;
        String itemCode = text("itemCode", filter.itemCode());
        String itemName = text("itemName", filter.itemName());
        String prNo = text("prNo", filter.prNo());
        var rows =
                find(
                                user,
                                """
                                WHERE (:from::timestamptz IS NULL OR c.active_at >= :from::timestamptz)
                                  AND (:until::timestamptz IS NULL OR c.active_at < :until::timestamptz)
                                  AND (:afterId::uuid IS NULL OR (c.active_at, c.conversation_id) < (:afterTime::timestamptz, :afterId::uuid))
                                  AND (NOT :byWork OR EXISTS (SELECT 1 FROM (\
                                """
                                        + WORK
                                        + """
                                                ) w WHERE (:itemCode::text IS NULL OR w.erp_item_code = :itemCode::text)
                                                      AND (:itemName::text IS NULL OR strpos(lower(w.item_name), lower(:itemName::text)) > 0)
                                                      AND (:prNo::text IS NULL OR w.erp_pr_no = :prNo::text)))
                                        ORDER BY c.active_at DESC, c.conversation_id DESC LIMIT :limit\
                                        """)
                        .param("from", startOfDay("from", filter.from(), 0))
                        .param("until", startOfDay("to", filter.to(), 1))
                        .param("afterTime", after == null ? null : after.activeAt())
                        .param("afterId", after == null ? null : after.id())
                        .param("byWork", itemCode != null || itemName != null || prNo != null)
                        .param("itemCode", itemCode)
                        .param("itemName", itemName)
                        .param("prNo", prNo)
                        .param("limit", size + 1)
                        .query((rs, i) -> found(rs).summary())
                        .list();
        return Page.of(rows, size, Cursor::of);
    }

    /** U-004. 대화는 저장된 그대로, 품목행 상태는 지금 값을 준다. */
    Detail detail(UUID conversationId) {
        Found found = mine(conversationId);
        var messages =
                jdbc.sql(
                                """
                                SELECT chat_message_id, turn_id, role, content, refs::text AS refs, created_at FROM venfit.chat_message
                                WHERE tenant_id = ? AND conversation_id = ? ORDER BY created_at, role DESC, chat_message_id\
                                """)
                        .params(access.tenantId(), conversationId)
                        .query(Message.class)
                        .list();
        var lines =
                jdbc.sql(
                                "SELECT w.purchase_request_line_id, w.line_status AS status, now() AS as_of FROM venfit.conversation c CROSS JOIN LATERAL ("
                                        + WORK
                                        + ") w WHERE c.conversation_id = ? AND w.purchase_request_line_id IS NOT NULL ORDER BY w.created_at, w.line_no")
                        .param(conversationId)
                        .query(LineStatus.class)
                        .list();
        Summary summary = found.summary();
        String reason =
                !summary.isReadOnly()
                        ? null
                        : found.ended() ? "끝났거나 삭제된 업무의 대화입니다." : "끝난 대화입니다. 새 대화를 시작해 주세요.";
        return new Detail(
                conversationId,
                summary.isReadOnly(),
                reason,
                summary.linkStatus(),
                messages,
                lines,
                found.resumable());
    }

    /** U-005. 이어 쓸 수 있는지 확인만 한다. 업무는 사용자가 다음 메시지를 보낼 때 이어진다. */
    Resumed resume(UUID conversationId) {
        Found found = mine(conversationId);
        if (!found.resumable()) {
            throw new ApiException(ErrorCode.NOT_RESUMABLE, "이어 쓸 진행 중인 업무가 없습니다.");
        }
        UUID taskRunId =
                jdbc.sql(
                                """
                                SELECT t.task_run_id FROM venfit.task_run t JOIN venfit.chat_message m ON m.chat_message_id = t.chat_message_id
                                WHERE m.tenant_id = ? AND m.conversation_id = ? AND t.task = 'CHAT'
                                ORDER BY t.started_at DESC NULLS LAST, t.task_run_id LIMIT 1\
                                """)
                        .params(access.tenantId(), conversationId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        boolean one = found.activeRequests().size() == 1;
        return new Resumed(
                conversationId,
                taskRunId,
                one ? stage(found) : null,
                one ? found.activeRequests().getFirst() : null);
    }

    private String stage(Found found) {
        if (!"REGISTERED".equals(found.activeStatus())) {
            return found.activeStatus();
        }
        var stage =
                found.lineId() == null
                        ? requests.requestStage(found.activeRequests().getFirst())
                        : requests.stage(found.lineId());
        return stage == null ? null : stage.name();
    }

    private Found mine(UUID conversationId) {
        Found found =
                find(access.currentUser(), "WHERE c.conversation_id = :id")
                        .param("id", conversationId)
                        .query((rs, i) -> found(rs))
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        if (found.expired()) {
            throw new ApiException(ErrorCode.RETENTION_EXPIRED, "보존 기간이 지나 대화 내용을 볼 수 없습니다.");
        }
        return found;
    }

    /** where는 user 본인의 대화 c에 더하는 조건이다. */
    private JdbcClient.StatementSpec find(CurrentUser user, String where) {
        var channels =
                Arrays.stream(ChatTurns.Channel.values())
                        .filter(c -> user.roles().contains(c.role))
                        .map(Enum::name)
                        .toList();
        if (channels.isEmpty()) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자와 구매 담당자만 볼 수 있습니다.");
        }
        return jdbc.sql(
                        """
                        WITH mine AS (
                            SELECT c.*, COALESCE(c.last_turn_at, c.created_at) AS active_at,
                                   c.purchase_request_line_id IS NULL
                                     AND COALESCE(c.last_turn_at, c.created_at) <= now() - make_interval(days => :days) AS expired
                            FROM venfit.conversation c WHERE\s\
                        """
                                + MINE
                                + "), found AS (SELECT c.* FROM mine c "
                                + where
                                + ") "
                                + SUMMARY)
                .param("days", ChatTurns.RETENTION_DAYS)
                .param("tenant", access.tenantId())
                .param("emp", user.empNo())
                .param("channels", channels);
    }

    private Found found(ResultSet rs) throws SQLException {
        boolean ended = rs.getBoolean("ended");
        boolean expired = rs.getBoolean("expired");
        var active = List.of((UUID[]) rs.getArray("active_requests").getArray());
        return new Found(
                new Summary(
                        rs.getObject("conversation_id", UUID.class),
                        rs.getObject("active_at", OffsetDateTime.class).toInstant(),
                        ended || expired || !"OPEN".equals(rs.getString("status")),
                        LinkStatus.valueOf(rs.getString("link_status")),
                        List.of((String[]) rs.getArray("pr_nos").getArray()),
                        json.readValue(rs.getString("items"), ITEMS).stream().distinct().toList(),
                        !active.isEmpty()),
                ended,
                expired,
                active,
                rs.getString("active_status"),
                rs.getObject("line_id", UUID.class));
    }

    private static String text(String field, String value) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw invalid(field); // PostgreSQL이 받지 못하는 글자다
        }
        return StringUtils.hasText(value) ? value.strip() : null;
    }

    private static OffsetDateTime startOfDay(String field, LocalDate date, int plusDays) {
        if (date == null) {
            return null;
        }
        return inRange(field, date.atStartOfDay(ZoneId.of("Asia/Seoul")).toOffsetDateTime())
                .plusDays(plusDays);
    }

    /** 1~9999년 밖의 시각은 PostgreSQL이 읽지 못할 수 있다. */
    private static OffsetDateTime inRange(String field, OffsetDateTime at) {
        if (at.getYear() < 1 || at.getYear() > 9999) {
            throw invalid(field);
        }
        return at;
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", List.of(field));
    }
}
