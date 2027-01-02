package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.PrDetail;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqTargets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** U-020 구매요청 목록과 U-021 상세. 읽기만 하고 아무것도 바꾸지 않는다. */
@Service
public class PurchaseRequestDetails {

    private static final Logger log = LoggerFactory.getLogger(PurchaseRequestDetails.class);

    private final Access access;
    private final ErpClient erp;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final QuoteComparisons comparisons;

    PurchaseRequestDetails(
            Access access,
            ErpClient erp,
            JdbcClient jdbc,
            JsonMapper json,
            QuoteComparisons comparisons) {
        this.access = access;
        this.erp = erp;
        this.jdbc = jdbc;
        this.json = json;
        this.comparisons = comparisons;
    }

    /** 등록 뒤 진행 단계. 순서는 SLOWEST_FIRST가 정한다. */
    public enum Stage {
        RECOMMEND,
        RFQ,
        REPLY,
        COMPARE,
        ERP_TRANSFER
    }

    /** 현재 사용자가 어느 자격으로 볼 수 있는지. 둘 다일 수 있다. */
    record Viewer(boolean requester, boolean buyer) {}

    /** 요청자에게 보이는 상세. 담당자에게만 보이는 값은 넣지 않는다. */
    record RequesterDetail(
            String erpPrNo,
            String status,
            String erpDocStatus,
            Stage stage,
            List<Line> lines,
            Instant asOf) {}

    /** stage는 추천이 끝나기 전이면 null이다. */
    record Line(
            int lineNo,
            String itemName,
            JsonNode specs,
            String requestedQty,
            String requestedUom,
            String erpQty,
            String erpUom,
            JsonNode conversionEvidence,
            LocalDate requestedDeliveryDate,
            Stage stage,
            boolean onHold,
            @JsonInclude(JsonInclude.Include.NON_NULL) String closedReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant closedAt) {}

    /** 구매 담당자에게 보이는 상세. nextActions는 요청 전체의 것이다(#105). */
    record BuyerDetail(
            UUID purchaseRequestId,
            String erpPrNo,
            String status,
            String erpScope,
            String erpDocStatus,
            List<BuyerLine> lines,
            List<NextAction> nextActions,
            Instant asOf) {}

    /** 담당자가 할 일. target은 그 일을 하는 API가 받는 ID다. */
    record NextAction(String type, UUID target, UUID purchaseRequestLineId) {}

    record RfqVendorStatus(UUID rfqVendorId, long vendorId, String vendorName, String status) {}

    /** 선정한 업체. */
    record Selection(UUID rfqVendorId, long vendorId, String vendorName) {}

    /**
     * evalRunStatus는 최신 추천 실행의 eval_run.status다. rfqVendorStatuses는 업체를 고른 순서이며 해제한 업체도 U-051처럼
     * 보인다.
     */
    record BuyerLine(
            UUID purchaseRequestLineId,
            String erpLineRef,
            String erpItemCode,
            @JsonUnwrapped Line line,
            String lineStatus,
            String evalRunStatus,
            List<RfqVendorStatus> rfqVendorStatuses,
            @JsonInclude(JsonInclude.Include.NON_NULL) Selection selection,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer latestComparisonVersionNo,
            @JsonInclude(JsonInclude.Include.NON_NULL) String erpTransferStatus) {}

    /** 목록 한 건. itemNames와 lineCount에는 삭제된 행을 넣지 않는다. */
    record Summary(
            UUID purchaseRequestId,
            String erpPrNo,
            String status,
            Instant registeredAt,
            List<String> itemNames,
            int lineCount,
            Stage stage,
            boolean onHold,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant deletedAt,
            Instant asOf) {}

    /** T-05 후보 한 건. */
    record Candidate(UUID purchaseRequestId, String erpPrNo, List<String> itemNames) {}

    /** T-05 상태. lines는 U-021 요청자 응답과 같다. */
    record Status(
            UUID purchaseRequestId, String erpPrNo, Stage stage, List<Line> lines, Instant asOf) {}

    /** T-05 응답. 한 건이면 status만, 0건이거나 여러 건이면 candidates만 담는다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record StatusResult(List<Candidate> candidates, Status status) {

        static StatusResult of(Status status) {
            return new StatusResult(null, status);
        }

        static StatusResult of(List<Candidate> candidates) {
            return new StatusResult(candidates, null);
        }
    }

    /** 목록의 검색 조건. from과 to는 생성 시각의 한국 날짜이며 그날을 포함한다. */
    record Filter(boolean mine, String q, String prNo, Stage stage, LocalDate from, LocalDate to) {}

    /** 정렬에 쓰는 두 값. 남의 구매요청 ID를 넣어도 존재가 드러나지 않게 시각을 DB에서 찾지 않는다. */
    private record Cursor(Instant createdAt, UUID id) {

        static Cursor parse(String value) {
            try {
                String[] parts = value.split("_", 2);
                Instant createdAt = Instant.parse(parts[0]);
                timestamp("cursor", createdAt);
                return new Cursor(createdAt, UUID.fromString(parts[1]));
            } catch (DateTimeParseException
                    | IllegalArgumentException
                    | ArrayIndexOutOfBoundsException e) {
                throw invalid("cursor");
            }
        }

        @Override
        public String toString() {
            return createdAt + "_" + id;
        }
    }

    /** 단계는 품목행과 어긋나지 않게 같은 SQL 문에서 읽은 것이다. */
    record Lines(Stage stage, List<BuyerLine> lines) {}

    private record Row(Cursor cursor, Summary summary) {}

    private record Header(String erpPrNo, String status, String erpScope) {}

    /** 담당 요청이면 담당자 응답, 본인 요청이기만 하면 요청자 응답이다. ERP 조회 장애에도 저장된 내용은 준다. */
    Data<Object> detail(UUID purchaseRequestId) {
        Viewer viewer = viewer(purchaseRequestId);
        String prNo = header(purchaseRequestId).erpPrNo();
        String erpDocStatus = null;
        Data.Meta meta = null;
        if (prNo != null) {
            try {
                PrDetail pr = erp.pr(access.erpToken(false), prNo).data();
                if (!prNo.equals(pr.prNo())) {
                    throw new IllegalStateException("다른 구매요청의 응답");
                }
                erpDocStatus = PrSubmissions.documentStatus(pr);
            } catch (RuntimeException e) {
                if (e instanceof ApiException refused
                        && (refused.code() == ErrorCode.AUTH_REQUIRED
                                || refused.code() == ErrorCode.ERP_FORBIDDEN)) {
                    throw e; // 조회 장애가 아니라 볼 자격이 없는 것이다
                }
                log.warn(
                        "ERP 구매요청 조회 실패 api=A-03 purchaseRequestId={} error={}",
                        purchaseRequestId,
                        e instanceof ApiException failure
                                ? failure.code()
                                : e.getClass().getSimpleName());
                meta = new Data.Meta(true, List.of("ERP"));
            }
        }
        return new Data<>(
                viewer.buyer()
                        ? buyerDetail(purchaseRequestId, erpDocStatus)
                        : requesterDetail(purchaseRequestId, erpDocStatus),
                meta);
    }

    /** erpDocStatus는 A-03으로 확인한 값이다. 확인하지 못했으면 null을 받는다. */
    RequesterDetail requesterDetail(UUID purchaseRequestId, String erpDocStatus) {
        if (!viewer(purchaseRequestId).requester()) {
            throw RfqLines.notFound();
        }
        Instant asOf = Instant.now();
        Header header = header(purchaseRequestId);
        Lines lines = lines(purchaseRequestId);
        return new RequesterDetail(
                header.erpPrNo(),
                header.status(),
                erpDocStatus,
                lines.stage(),
                lines.lines().stream().map(BuyerLine::line).toList(),
                asOf);
    }

    /** erpDocStatus는 requesterDetail과 같다. */
    BuyerDetail buyerDetail(UUID purchaseRequestId, String erpDocStatus) {
        if (!viewer(purchaseRequestId).buyer()) {
            throw RfqLines.notFound();
        }
        Instant asOf = Instant.now();
        Header header = header(purchaseRequestId);
        return new BuyerDetail(
                purchaseRequestId,
                header.erpPrNo(),
                header.status(),
                header.erpScope(),
                erpDocStatus,
                lines(purchaseRequestId).lines(),
                nextActions(purchaseRequestId),
                asOf);
    }

    private Header header(UUID purchaseRequestId) {
        return jdbc.sql(
                        "SELECT erp_pr_no, status, erp_scope FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ?")
                .params(purchaseRequestId, access.tenantId())
                .query(Header.class)
                .single();
    }

    /** 본인 요청도 담당 요청도 아니면 없는 것으로 답한다. 채팅만 하고 저장하지 않은 빈 초안도 없는 것이다. */
    Viewer viewer(UUID purchaseRequestId) {
        var user = reader();
        boolean requester = user.roles().contains(Role.REQUESTER);
        boolean buyer = user.roles().contains(Role.BUYER);
        return jdbc.sql(
                        """
                        SELECT ? AND requester_emp_no = ? AS requester, ? AND COALESCE(buyer_emp_no = ?, false) AS buyer
                        FROM venfit.purchase_request p WHERE purchase_request_id = ? AND tenant_id = ?
                          AND (status <> 'DRAFTING' OR EXISTS (SELECT 1 FROM venfit.purchase_request_line l WHERE l.purchase_request_id = p.purchase_request_id))\
                        """)
                .params(
                        requester,
                        user.empNo(),
                        buyer,
                        user.empNo(),
                        purchaseRequestId,
                        access.tenantId())
                .query(Viewer.class)
                .optional()
                .filter(v -> v.requester() || v.buyer())
                .orElseThrow(RfqLines::notFound);
    }

    private CurrentUser reader() {
        var user = access.currentUser();
        if (!user.roles().contains(Role.REQUESTER) && !user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자와 구매 담당자만 볼 수 있습니다.");
        }
        return user;
    }

    /** 보류 중인 품목행 l인지. 같은 범위(품목행 또는 구매요청 전체)의 HOLD 뒤에 RESUME이 없는 것이다. */
    static final String ON_HOLD =
            """
            EXISTS (SELECT 1 FROM venfit.work_record h
                    WHERE h.kind = 'HOLD' AND h.purchase_request_id = l.purchase_request_id
                      AND (h.purchase_request_line_id = l.purchase_request_line_id OR h.purchase_request_line_id IS NULL)
                      AND NOT EXISTS (SELECT 1 FROM venfit.work_record r
                                      WHERE r.kind = 'RESUME' AND r.purchase_request_id = h.purchase_request_id
                                        AND r.purchase_request_line_id IS NOT DISTINCT FROM h.purchase_request_line_id
                                        AND r.work_record_id > h.work_record_id))\
            """;

    /** 품목행 l(id)에 담당자가 고를 수 있는 추천 업체가 있는지. */
    static final String SELECTABLE =
            """
            EXISTS (SELECT 1 FROM venfit.eval_run e JOIN venfit.eval_candidate c ON c.eval_run_id = e.eval_run_id
                    WHERE e.purchase_request_line_id = l.id AND e.status = 'DONE' AND e.result = 'RECOMMENDED'
                      AND c.status = 'RECOMMENDABLE' AND c.shown_round IS NOT NULL)\
            """;

    /** 품목행 l(id)의 견적요청 대상을 이미 확정했는지. */
    static final String TARGET_CONFIRMED =
            """
            EXISTS (SELECT 1 FROM venfit.rfq r JOIN venfit.rfq_vendor v ON v.rfq_id = r.rfq_id
                    WHERE r.purchase_request_line_id = l.id AND r.status = 'OPEN' AND v.status <> 'REMOVED' AND\s\
            """
                    + RfqTargets.CONFIRMED
                    + ")";

    static final String VENDOR_SELECTION_PENDING =
            """
            FROM line l JOIN LATERAL (
                SELECT c.quote_comparison_id, c.status, c.created_at FROM venfit.quote_comparison c
                WHERE c.purchase_request_line_id = l.id AND c.kind = 'FINAL_REVIEW' ORDER BY c.version_no DESC LIMIT 1) c ON true
            WHERE l.open AND NOT l.selected AND c.status = 'READY'
              AND EXISTS (SELECT 1 FROM venfit.quote_comparison_row w
                          WHERE w.quote_comparison_id = c.quote_comparison_id AND w.inclusion = 'INCLUDED' AND w.meets_required)\
            """;

    static final String TRANSFER_DRAFT_READY =
            """
            EXISTS (SELECT 1 FROM venfit.draft d
                    WHERE d.purchase_request_line_id = l.id AND d.kind = 'ERP_TRANSFER' AND d.status IN ('WRITING', 'APPROVAL_WAIT')
                      AND d.quote_comparison_id = c.quote_comparison_id)\
            """;

    /**
     * 품목행 l과 그 단계 s.stage. 품목행마다 도달한 가장 앞선 단계. ERP 전송은 접수를 모두 확인해 끝난 묶음이 있고, 보낸 뒤 아직 끝나지 않은 묶음이 없을
     * 때다. 담당자가 뺀 업체와 견적 일치는 묶음을 DONE으로 바꿀 때 이미 따졌다.
     */
    private static final String LINES =
            """
            venfit.purchase_request_line l
            CROSS JOIN LATERAL (
                SELECT bool_or(kind = 'COMPARISON_CREATED') AS compared, bool_or(kind = 'REPLY_RECEIVED') AS replied,
                       bool_or(kind = 'MAIL_SENT') AS sent, bool_or(kind = 'RECOMMEND_DONE') AS recommended
                FROM venfit.work_record WHERE tenant_id = l.tenant_id AND purchase_request_line_id = l.purchase_request_line_id) w
            CROSS JOIN LATERAL (
                SELECT bool_or(d.status = 'DONE') AS done,
                       bool_or(d.status NOT IN ('DONE', 'CLOSED') AND EXISTS (
                           SELECT 1 FROM venfit.handoff_receipt r JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                           WHERE dv.draft_id = d.draft_id)) AS unfinished
                FROM venfit.draft d WHERE d.purchase_request_line_id = l.purchase_request_line_id AND d.kind = 'ERP_TRANSFER') t
            CROSS JOIN LATERAL (
                SELECT CASE WHEN t.done AND NOT t.unfinished THEN 'ERP_TRANSFER'
                            WHEN w.compared THEN 'COMPARE'
                            WHEN w.replied THEN 'REPLY'
                            WHEN w.sent THEN 'RFQ'
                            WHEN w.recommended THEN 'RECOMMEND' END AS stage) s\
            """;

    /** 첫 품목행의 단계가 구매요청의 단계인 순서. 삭제로 끝난 행은 더 나아가지 않으므로 뒤에 두고, 열린 행은 늦은 단계부터 둔다. */
    private static final String SLOWEST_FIRST =
            " ORDER BY l.closed_at IS NOT NULL, array_position(ARRAY['RECOMMEND', 'RFQ', 'REPLY', 'COMPARE', 'ERP_TRANSFER'], s.stage) NULLS FIRST";

    /** 구매요청 p의 단계. */
    private static final String STAGE =
            "(SELECT s.stage FROM "
                    + LINES
                    + " WHERE l.purchase_request_id = p.purchase_request_id AND l.tenant_id = p.tenant_id"
                    + SLOWEST_FIRST
                    + " LIMIT 1)";

    /** T-05(요청자). 검색 조건이 없으면 경로의 상태를, 있으면 본인 등록 요청에서 찾아 한 건이면 상태를, 아니면 후보를 준다. */
    StatusResult requesterStatus(
            ToolRun run, UUID headerPrId, UUID purchaseRequestId, String erpPrNo, String itemName) {
        if (!headerPrId.equals(purchaseRequestId)) {
            throw RfqLines.notFound();
        }
        Header pathHeader =
                jdbc.sql(
                                "SELECT erp_pr_no, status, erp_scope FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ? AND requester_emp_no = ?")
                        .params(purchaseRequestId, access.tenantId(), run.actor())
                        .query(Header.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        String prNo = text("erpPrNo", erpPrNo);
        String item = text("itemName", itemName);
        if (prNo == null && item == null) {
            return StatusResult.of(status(purchaseRequestId, pathHeader.erpPrNo()));
        }
        var found =
                list(
                                new CurrentUser(run.actor(), Set.of(Role.REQUESTER)),
                                new Filter(true, item, prNo, null, null, null),
                                null,
                                null)
                        .data();
        if (found.size() == 1) {
            Summary only = found.getFirst();
            return StatusResult.of(status(only.purchaseRequestId(), only.erpPrNo()));
        }
        return StatusResult.of(
                found.stream()
                        .map(s -> new Candidate(s.purchaseRequestId(), s.erpPrNo(), s.itemNames()))
                        .toList());
    }

    /** T-05(구매 담당자). 품목행의 구매요청 상태만 준다. 검색 조건은 받지 않는다. */
    StatusResult buyerStatus(
            ToolRun run,
            UUID headerLineId,
            UUID purchaseRequestId,
            String erpPrNo,
            String itemName) {
        boolean matches =
                jdbc.sql(
                                """
                                SELECT EXISTS (
                                    SELECT 1 FROM venfit.purchase_request_line l
                                    JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                                    JOIN venfit.conversation c ON c.tenant_id = l.tenant_id AND c.purchase_request_line_id = l.purchase_request_line_id
                                    JOIN venfit.chat_message m ON m.tenant_id = c.tenant_id AND m.conversation_id = c.conversation_id
                                    JOIN venfit.task_run t ON t.tenant_id = m.tenant_id AND t.chat_message_id = m.chat_message_id
                                    WHERE l.tenant_id = ? AND l.purchase_request_line_id = ?
                                      AND l.purchase_request_id = ? AND p.tenant_id = l.tenant_id
                                      AND p.buyer_emp_no = ? AND c.emp_no = p.buyer_emp_no AND c.channel = 'BUYER'
                                      AND t.task_run_id = ? AND t.task = 'CHAT' AND t.start_kind = 'CHAT_TURN')\
                                """)
                        .params(
                                access.tenantId(),
                                headerLineId,
                                purchaseRequestId,
                                run.actor(),
                                run.taskRunId())
                        .query(Boolean.class)
                        .single();
        if (!matches) {
            throw RfqLines.notFound();
        }
        String prNo = text("erpPrNo", erpPrNo);
        String item = text("itemName", itemName);
        var extra = new ArrayList<String>();
        if (prNo != null) {
            extra.add("erpPrNo");
        }
        if (item != null) {
            extra.add("itemName");
        }
        if (!extra.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", extra);
        }
        return StatusResult.of(status(purchaseRequestId, header(purchaseRequestId).erpPrNo()));
    }

    private Status status(UUID purchaseRequestId, String erpPrNo) {
        Instant asOf = Instant.now();
        Lines lines = lines(purchaseRequestId);
        return new Status(
                purchaseRequestId,
                erpPrNo,
                lines.stage(),
                lines.lines().stream().map(BuyerLine::line).toList(),
                asOf);
    }

    /** U-020. 등록된 적이 있는 구매요청을 최근에 만든 순서로 준다. 볼 수 없는 것은 조건에서 빠진다. */
    Page<Summary> list(Filter filter, String cursor, Integer limit) {
        return list(reader(), filter, cursor, limit);
    }

    private Page<Summary> list(CurrentUser user, Filter filter, String cursor, Integer limit) {
        int size = Page.limit(limit);
        Cursor after = StringUtils.hasText(cursor) ? Cursor.parse(cursor) : null;
        String until = null;
        if (filter.to() != null) {
            startOfDay("to", filter.to()); // 다음 날을 계산할 수 있는 날짜인지 먼저 본다
            until = startOfDay("to", filter.to().plusDays(1));
        }
        Instant asOf = Instant.now();
        var rows =
                jdbc.sql(
                                """
                                SELECT p.purchase_request_id, p.erp_pr_no, p.status, p.registered_at, p.deleted_at, p.created_at,
                                       ARRAY(SELECT l.item_name FROM venfit.purchase_request_line l
                                             WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL AND l.item_name IS NOT NULL
                                             ORDER BY l.line_no) AS item_names,
                                       (SELECT count(*) FROM venfit.purchase_request_line l
                                        WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL) AS line_count,
                                       EXISTS (SELECT 1 FROM venfit.purchase_request_line l
                                               WHERE l.purchase_request_id = p.purchase_request_id AND\s\
                                """
                                        + ON_HOLD
                                        + ") AS on_hold, "
                                        + STAGE
                                        + """
                                        \sAS stage
                                        FROM venfit.purchase_request p
                                        WHERE p.tenant_id = :tenant AND p.status IN ('REGISTERED', 'DELETED')
                                          AND ((:requester AND p.requester_emp_no = :emp) OR (:buyer AND p.buyer_emp_no = :emp))
                                          AND (:prNo::text IS NULL OR p.erp_pr_no = :prNo::text)
                                          AND (:q::text IS NULL OR EXISTS (
                                              SELECT 1 FROM venfit.purchase_request_line l
                                              WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL
                                                AND strpos(lower(l.item_name), lower(:q::text)) > 0))
                                          AND (:from::timestamptz IS NULL OR p.created_at >= :from::timestamptz)
                                          AND (:until::timestamptz IS NULL OR p.created_at < :until::timestamptz)
                                          AND (:afterId::uuid IS NULL OR (p.created_at, p.purchase_request_id) < (:afterTime::timestamptz, :afterId::uuid))
                                          AND (:stage::text IS NULL OR :stage::text =\s\
                                        """
                                        + STAGE
                                        + ") ORDER BY p.created_at DESC, p.purchase_request_id DESC LIMIT :limit")
                        .param("tenant", access.tenantId())
                        .param("emp", user.empNo())
                        .param("requester", user.roles().contains(Role.REQUESTER))
                        .param("buyer", user.roles().contains(Role.BUYER) && !filter.mine())
                        .param("prNo", text(filter.prNo()))
                        .param("q", text(filter.q()))
                        .param("from", startOfDay("from", filter.from()))
                        .param("until", until)
                        .param("afterTime", after == null ? null : after.createdAt().toString())
                        .param("afterId", after == null ? null : after.id())
                        .param("stage", filter.stage() == null ? null : filter.stage().name())
                        .param("limit", size + 1)
                        .query((rs, i) -> row(rs, asOf))
                        .list();
        var page = Page.of(rows, size, Row::cursor);
        return new Page<>(page.data().stream().map(Row::summary).toList(), page.meta());
    }

    private static Row row(ResultSet rs, Instant asOf) throws SQLException {
        UUID id = rs.getObject("purchase_request_id", UUID.class);
        return new Row(
                new Cursor(instant(rs, "created_at"), id),
                new Summary(
                        id,
                        rs.getString("erp_pr_no"),
                        rs.getString("status"),
                        instant(rs, "registered_at"),
                        List.of((String[]) rs.getArray("item_names").getArray()),
                        rs.getInt("line_count"),
                        stage(rs, "stage"),
                        rs.getBoolean("on_hold"),
                        instant(rs, "deleted_at"),
                        asOf));
    }

    private static String text(String value) {
        return StringUtils.hasText(value) ? value.strip() : null;
    }

    private static String text(String field, String value) {
        if (value != null && value.indexOf('\0') >= 0) {
            throw invalid(field);
        }
        return text(value);
    }

    private static String startOfDay(String field, LocalDate date) {
        return date == null
                ? null
                : timestamp(field, date.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant());
    }

    /** SQL에 넘길 시각. 1~9999년 밖은 PostgreSQL이 읽지 못한다. */
    static String timestamp(String field, Instant at) {
        if (at.isBefore(Instant.parse("0001-01-01T00:00:00Z"))
                || !at.isBefore(Instant.parse("+10000-01-01T00:00:00Z"))) {
            throw invalid(field);
        }
        return at.toString();
    }

    static ApiException invalid(String field) {
        return new ApiException(ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", List.of(field));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** 품목행 하나의 단계. 추천이 끝나기 전이면 null이다. */
    public Stage stage(UUID purchaseRequestLineId) {
        return jdbc.sql(
                        "SELECT s.stage FROM "
                                + LINES
                                + " WHERE l.tenant_id = ? AND l.purchase_request_line_id = ?")
                .params(access.tenantId(), purchaseRequestLineId)
                .query((rs, i) -> Optional.ofNullable(stage(rs, "stage")))
                .single()
                .orElse(null);
    }

    private static Stage stage(ResultSet rs, String column) throws SQLException {
        String stage = rs.getString(column);
        return stage == null ? null : Stage.valueOf(stage);
    }

    /** U-021이 보여 주는 구매요청의 단계. 추천이 끝나기 전이면 null이다. */
    public Stage requestStage(UUID purchaseRequestId) {
        return lines(purchaseRequestId).stage();
    }

    Lines lines(UUID purchaseRequestId) {
        return jdbc.sql(
                        """
                        SELECT l.line_no, l.item_name, l.specs, l.requested_qty, l.requested_uom, l.erp_qty, l.erp_uom, l.conversion_evidence,
                               l.requested_delivery_date, l.closed_reason, l.closed_at, l.purchase_request_line_id, l.erp_line_ref, l.erp_item_code, l.line_status,
                               (SELECT e.status FROM venfit.eval_run e WHERE e.purchase_request_line_id = l.purchase_request_line_id
                                ORDER BY e.created_at DESC, e.eval_run_id DESC LIMIT 1) AS eval_run_status,
                               (SELECT COALESCE(jsonb_agg(jsonb_build_object('rfqVendorId', v.rfq_vendor_id, 'vendorId', v.vendor_id,
                                                                             'vendorName', COALESCE(n.vendor_name, v.vendor_id::text), 'status', v.status)
                                                          ORDER BY v.selected_at, v.vendor_id), '[]')
                                FROM venfit.rfq_vendor v LEFT JOIN common_mirror.vendor n ON n.vendor_id = v.vendor_id
                                WHERE v.rfq_id = (SELECT q.rfq_id FROM venfit.rfq q WHERE q.purchase_request_line_id = l.purchase_request_line_id
                                                  ORDER BY q.created_at DESC, q.rfq_id DESC LIMIT 1)) AS rfq_vendor_statuses,
                               (SELECT jsonb_build_object('rfqVendorId', v.rfq_vendor_id, 'vendorId', v.vendor_id, 'vendorName', COALESCE(n.vendor_name, v.vendor_id::text))
                                FROM venfit.quote_comparison c JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = c.selected_rfq_vendor_id
                                LEFT JOIN common_mirror.vendor n ON n.vendor_id = v.vendor_id
                                WHERE c.purchase_request_line_id = l.purchase_request_line_id AND c.status = 'CONFIRMED'
                                ORDER BY c.version_no DESC LIMIT 1) AS selection,
                               (SELECT max(c.version_no) FROM venfit.quote_comparison c
                                WHERE c.purchase_request_line_id = l.purchase_request_line_id AND c.kind = 'COMPARISON') AS comparison_version_no,
                               (SELECT d.status FROM venfit.draft d WHERE d.purchase_request_line_id = l.purchase_request_line_id AND d.kind = 'ERP_TRANSFER'
                                ORDER BY (d.status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')) DESC,
                                         d.created_at DESC, d.draft_id DESC LIMIT 1) AS erp_transfer_status,
                               \
                        """
                                + ON_HOLD
                                + """
                                       AS on_hold, s.stage, first_value(s.stage) OVER (\
                                """
                                + SLOWEST_FIRST
                                + ") AS request_stage FROM "
                                + LINES
                                + """
                                \sWHERE l.purchase_request_id = ? AND l.tenant_id = ? ORDER BY l.line_no\
                                """)
                .params(purchaseRequestId, access.tenantId())
                .query(rs -> {
                    Stage stage = null;
                    var lines = new ArrayList<BuyerLine>();
                    while (rs.next()) {
                        stage = stage(rs, "request_stage");
                        lines.add(buyerLine(rs));
                    }
                    return new Lines(stage, lines);
                });
    }

    /**
     * 상태로 보아 지금 할 수 있는 일. 보류한 행에는 없고, 끝난 행에는 보류와 관계없이 통지 메일만 있다. 업체 선정은 검토판의 견적이 그대로일 때만 있다. 수신자,
     * 대체 모델 재확인, ERP 확인은 각 승인 API가 한다.
     */
    List<NextAction> nextActions(UUID purchaseRequestId) {
        record Candidate(NextAction action, UUID reviewId, OffsetDateTime reviewCreatedAt) {}
        return jdbc
                .sql(
                        """
                        WITH line AS (\
                        """
                                + Approvals.LINE
                                + """
                                l.purchase_request_id = ?),
                                waiting AS (\
                                """
                                + Approvals.WAITING
                                + """
                                ),
                                action AS (
                                    SELECT 1 AS step, 'SELECT_RFQ_TARGET' AS type, l.id AS target, l.id, l.line_no,
                                           NULL::timestamptz AS created_at, NULL::uuid AS review_id, NULL::timestamptz AS review_created_at
                                    FROM line l
                                    WHERE l.open AND NOT l.selected AND\s\
                                """
                                + SELECTABLE
                                + " AND NOT "
                                + TARGET_CONFIRMED
                                + """

                                    UNION ALL
                                    SELECT CASE kind WHEN 'NEGO_TARGET' THEN 3 WHEN 'ERP_TRANSFER' THEN 5 ELSE 2 END,\s\
                                """
                                + Approvals.ACTION
                                + """
                                ,
                                           CASE kind WHEN 'NEGO_TARGET' THEN draft_version_id ELSE draft_id END, id, line_no, created_at, NULL, NULL
                                    FROM waiting
                                    UNION ALL
                                    SELECT 4, 'SELECT_VENDOR', l.id, l.id, l.line_no, NULL, c.quote_comparison_id, c.created_at\s\
                                """
                                + VENDOR_SELECTION_PENDING
                                + " AND "
                                + TRANSFER_DRAFT_READY
                                + """
                                )
                                SELECT type, target, id, review_id, review_created_at FROM action ORDER BY line_no, step, created_at, target\
                                """)
                .params(access.tenantId(), purchaseRequestId)
                .query((rs, i) ->
                        new Candidate(
                                new NextAction(
                                        rs.getString("type"),
                                        rs.getObject("target", UUID.class),
                                        rs.getObject("id", UUID.class)),
                                rs.getObject("review_id", UUID.class),
                                rs.getObject("review_created_at", OffsetDateTime.class)))
                .list()
                .stream()
                .filter(candidate ->
                        candidate.reviewId() == null
                                || comparisons.areReviewQuotesFresh(
                                        candidate.action().purchaseRequestLineId(),
                                        candidate.reviewId(),
                                        candidate.reviewCreatedAt()))
                .map(Candidate::action)
                .toList();
    }

    private BuyerLine buyerLine(ResultSet rs) throws SQLException {
        String selection = rs.getString("selection");
        return new BuyerLine(
                rs.getObject("purchase_request_line_id", UUID.class),
                rs.getString("erp_line_ref"),
                rs.getString("erp_item_code"),
                line(rs),
                rs.getString("line_status"),
                rs.getString("eval_run_status"),
                List.of(
                        json.readValue(
                                rs.getString("rfq_vendor_statuses"), RfqVendorStatus[].class)),
                selection == null ? null : json.readValue(selection, Selection.class),
                rs.getObject("comparison_version_no", Integer.class),
                rs.getString("erp_transfer_status"));
    }

    private Line line(ResultSet rs) throws SQLException {
        return new Line(
                rs.getInt("line_no"),
                rs.getString("item_name"),
                tree(rs.getString("specs")),
                rs.getString("requested_qty"),
                rs.getString("requested_uom"),
                rs.getString("erp_qty"),
                rs.getString("erp_uom"),
                tree(rs.getString("conversion_evidence")),
                rs.getObject("requested_delivery_date", LocalDate.class),
                stage(rs, "stage"),
                rs.getBoolean("on_hold"),
                rs.getString("closed_reason"),
                instant(rs, "closed_at"));
    }

    private JsonNode tree(String value) {
        return value == null ? null : json.readTree(value);
    }
}
