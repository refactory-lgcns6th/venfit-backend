package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.MailText.Attachment;
import com.venfit.backend.rfq.ReplyCollector.Sent;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 회신 목록(U-059), 원문(U-060), 연결 안 된 회신 목록(U-135)과 연결(U-062), 후보 제외, 질문 답변 완료(U-134), 도구의 회신 조회(T-15)와
 * 분류(T-31).
 */
@Service
public class Replies {

    private static final Logger log = LoggerFactory.getLogger(Replies.class);

    private static final List<String> QUOTE_TYPES = List.of("QUOTE", "SUPPLEMENT", "REVISED_QUOTE");

    private static final int MAX_TEXT = 20_000;

    private final RfqLines lines;
    private final ReplyCollector collector;
    private final AttachmentStore files;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;

    Replies(
            RfqLines lines,
            ReplyCollector collector,
            AttachmentStore files,
            WorkRecords records,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            ApplicationEventPublisher events,
            TransactionTemplate tx) {
        this.lines = lines;
        this.collector = collector;
        this.files = files;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
        this.tx = tx;
    }

    record ReplyView(
            UUID mailMessageId,
            UUID rfqVendorId,
            String vendorName,
            String replyType,
            String processStatus,
            OffsetDateTime receivedAt,
            boolean isLate,
            boolean afterHandoff,
            List<UUID> quoteIds,
            List<Attachment> attachments) {}

    record MailView(
            UUID mailMessageId,
            String sender,
            String subject,
            String bodyText,
            OffsetDateTime receivedAt,
            String replyType,
            List<Attachment> attachments,
            UUID rfqVendorId,
            JsonNode candidateBindings) {}

    record Unlinked(
            UUID mailMessageId,
            String sender,
            String subject,
            OffsetDateTime receivedAt,
            String processStatus,
            JsonNode candidateBindings) {}

    record LinkRequest(
            @NotEmpty List<@NotNull UUID> rfqVendorIds,
            @NotNull @Pattern(regexp = "QUOTE|SUPPLEMENT|REVISED_QUOTE|ACK|QUESTION|DECLINE|OTHER")
                    String replyType) {}

    record LinkedView(UUID mailMessageId, List<UUID> rfqVendorIds, String processStatus) {}

    record Exclusion(@NotNull UUID rfqVendorId, String reason) {}

    record Excluded(UUID mailMessageId, UUID rfqVendorId, String processStatus) {}

    record ReplyDone(UUID rfqVendorId, boolean needsBuyerReply, OffsetDateTime completedAt) {}

    record ToolReply(
            UUID mailMessageId, String replyType, OffsetDateTime receivedAt, String safeText) {}

    record Classified(UUID mailMessageId, String replyType) {}

    /** U-059. 연결을 기다리는 회신은 이 견적요청이 후보일 때만 넣고, 업체는 비워 둔다. */
    @Transactional(readOnly = true)
    List<ReplyView> list(UUID rfqId, UUID rfqVendorId) {
        lines.buyer();
        lines.owned(lines.ofRfq(rfqId));
        return jdbc.sql(
                        """
                        SELECT m.mail_message_id, v.rfq_vendor_id, c.vendor_name, m.reply_type, m.process_status, m.received_at, m.is_late, m.attachments,
                              \
                        """
                                + ReplyCollector.afterHandoff(
                                        "m.mail_message_id", "v.rfq_vendor_id")
                                + """
                                        AS after_handoff,
                                       ARRAY(SELECT q.quote_id FROM venfit.quote q WHERE q.mail_message_id = m.mail_message_id AND q.rfq_vendor_id = v.rfq_vendor_id ORDER BY q.version_no) AS quote_ids
                                FROM venfit.mail_message m
                                LEFT JOIN (venfit.mail_message_link k JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = k.rfq_vendor_id AND v.rfq_id = :rfqId) ON k.mail_message_id = m.mail_message_id
                                LEFT JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                                WHERE m.tenant_id = :tenant AND m.direction = 'IN'
                                  AND (v.rfq_id IS NOT NULL OR (m.process_status = 'LINK_WAIT'
                                       AND m.candidate_bindings @> jsonb_build_array(jsonb_build_object('rfqId', CAST(:rfqId AS uuid)))))
                                  AND (CAST(:rfqVendorId AS uuid) IS NULL OR v.rfq_vendor_id = :rfqVendorId OR (m.process_status = 'LINK_WAIT'
                                       AND m.candidate_bindings @> jsonb_build_array(jsonb_build_object('rfqVendorId', CAST(:rfqVendorId AS uuid)))))
                                ORDER BY m.received_at, m.created_at\
                                """)
                .param("rfqId", rfqId)
                .param("tenant", access.tenantId())
                .param("rfqVendorId", rfqVendorId)
                .query((rs, i) ->
                        new ReplyView(
                                rs.getObject("mail_message_id", UUID.class),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getString("vendor_name"),
                                rs.getString("reply_type"),
                                rs.getString("process_status"),
                                rs.getObject("received_at", OffsetDateTime.class),
                                rs.getBoolean("is_late"),
                                rs.getBoolean("after_handoff"),
                                List.of((UUID[]) rs.getArray("quote_ids").getArray()),
                                attachments(rs.getString("attachments"))))
                .list();
    }

    /** 지금 담당자가 볼 수 있는 회신 한 통. candidates는 내 담당인 후보만 담는다. */
    record Received(
            UUID mailMessageId,
            String sender,
            String subject,
            OffsetDateTime receivedAt,
            String replyType,
            String processStatus,
            String attachments,
            UUID linkedId,
            JsonNode candidates) {}

    /** U-060 */
    MailView mail(UUID mailMessageId) {
        Received mail = visible(mailMessageId);
        return new MailView(
                mailMessageId,
                mail.sender(),
                mail.subject(),
                bodyText(mailMessageId),
                mail.receivedAt(),
                mail.replyType(),
                attachments(mail.attachments()),
                mail.linkedId(),
                mail.candidates());
    }

    /** U-135 */
    Page<Unlinked> unlinked(String processStatus, UUID cursor, Integer requestedLimit) {
        lines.buyer();
        if (processStatus != null && !"LINK_WAIT".equals(processStatus)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY,
                    "processStatus는 LINK_WAIT만 쓸 수 있습니다.",
                    List.of("processStatus"));
        }
        int limit = Page.limit(requestedLimit);
        var params = new HashMap<String, Object>();
        params.put("cursor", cursor);
        params.put("rows", limit + 1);
        var rows =
                visible(
                                """
                                AND m.process_status = 'LINK_WAIT' AND (CAST(:cursor AS uuid) IS NULL OR (m.created_at, m.mail_message_id)
                                    < (SELECT c.created_at, c.mail_message_id FROM venfit.mail_message c WHERE c.mail_message_id = :cursor AND c.tenant_id = :tenant))
                                ORDER BY m.created_at DESC, m.mail_message_id DESC LIMIT :rows\
                                """,
                                params,
                                collector.readable(null))
                        .stream()
                        .map(m ->
                                new Unlinked(
                                        m.mailMessageId(),
                                        m.sender(),
                                        m.subject(),
                                        m.receivedAt(),
                                        m.processStatus(),
                                        m.candidates()))
                        .toList();
        return Page.of(rows, limit, Unlinked::mailMessageId);
    }

    /** U-062. 내 담당 후보가 있으면 그 안에서, 후보가 없으면 내가 이미 보낸 견적요청 업체에서 고른다. */
    LinkedView link(UUID mailMessageId, LinkRequest request) {
        String buyer = lines.buyer();
        var readable = collector.readable(mailMessageId);
        Received mail =
                visible("AND m.mail_message_id = :id", Map.of("id", mailMessageId), readable)
                        .stream()
                        .findFirst()
                        .orElseThrow(RfqLines::notFound);
        // 분류(T-31)처럼 잠금을 잡기 전에 원문을 읽는다.
        boolean hasBody =
                QUOTE_TYPES.contains(request.replyType())
                        && attachments(mail.attachments()).stream().noneMatch(Attachment::allowed)
                        && hasBody(mailMessageId, this::bodyText);
        return tx.execute(status -> link(mailMessageId, request, buyer, readable, hasBody));
    }

    private LinkedView link(
            UUID mailMessageId,
            LinkRequest request,
            String buyer,
            List<String> readable,
            boolean hasBody) {
        collector.lockMailbox();
        // 기다리는 동안 다른 담당자가 연결했으면 더는 보이지 않는다.
        Received mail =
                visible(
                                "AND m.mail_message_id = :id AND m.process_status = 'LINK_WAIT'",
                                Map.of("id", mailMessageId),
                                readable)
                        .stream()
                        .findFirst()
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.ALREADY_ATTRIBUTED, "이미 견적요청에 연결된 회신입니다."));
        List<UUID> ids = request.rfqVendorIds().stream().distinct().toList();
        var candidates =
                mail.candidates()
                        .valueStream()
                        .map(c -> UUID.fromString(c.path("rfqVendorId").asString()))
                        .toList();
        List<Sent> vendors =
                jdbc
                        .sql(
                                """
                                SELECT v.rfq_vendor_id, v.vendor_id, r.purchase_request_line_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                                JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                                WHERE v.rfq_vendor_id IN (:ids) AND v.tenant_id = :tenant AND p.buyer_emp_no = :buyer AND (:candidate OR v.sent_at IS NOT NULL)\
                                """)
                        .param("ids", ids)
                        .param("tenant", access.tenantId())
                        .param("buyer", buyer)
                        .param("candidate", !candidates.isEmpty())
                        .query(Sent.class)
                        .stream()
                        .sorted(Comparator.comparing(v -> ids.indexOf(v.rfqVendorId())))
                        .toList();
        if (vendors.size() != ids.size()
                || (!candidates.isEmpty() && !candidates.containsAll(ids))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "이 회신에 연결할 수 없는 업체가 있습니다.",
                    List.of("rfqVendorIds"));
        }
        vendors.stream()
                .map(Sent::purchaseRequestLineId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .forEach(lines::lock);
        vendors.forEach(
                v -> lines.requireOpen(lines.get(v.purchaseRequestLineId()), v.rfqVendorId()));
        collector.link(mailMessageId, vendors, buyer);
        classified(mailMessageId, request.replyType(), hasBody);
        return new LinkedView(mailMessageId, ids, "LINKED");
    }

    /** 그 업체의 회신이 아니라고 확인한 후보를 뺀다. 멈춘 독촉과 무응답 처리는 다음 회신 수집이 기한을 보고 다시 정한다. */
    Excluded exclude(UUID mailMessageId, Exclusion request) {
        String buyer = lines.buyer();
        String reason = request.reason() == null ? "" : request.reason().strip();
        if (reason.isEmpty()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "이 업체의 회신이 아니라고 판단한 근거를 입력해 주세요.");
        }
        if (reason.length() > 500 || reason.indexOf('\0') >= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "근거는 500자 이하이고 제어 문자를 넣을 수 없습니다.",
                    List.of("reason"));
        }
        UUID vendor = request.rfqVendorId();
        UUID lineId = lineOf(vendor);
        lines.owned(lineId);
        boolean done =
                Boolean.TRUE.equals(
                        tx.execute(t -> {
                            collector.lockMailbox();
                            return removeCandidate(mailMessageId, vendor, lineId, buyer, reason)
                                    || (collector.excluded(mailMessageId, vendor)
                                            && !linked(mailMessageId));
                        }));
        if (!done) {
            // 후보가 아닌 이유를 답하기 전에 볼 수 있는 회신인지 확인한다. ERP를 부를 수 있어 트랜잭션 밖이다.
            if ("LINK_WAIT".equals(visible(mailMessageId).processStatus())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "이 회신의 후보가 아닌 업체입니다.", List.of("rfqVendorId"));
            }
            throw new ApiException(ErrorCode.ALREADY_ATTRIBUTED, "이미 견적요청에 연결된 회신입니다.");
        }
        return new Excluded(mailMessageId, vendor, "LINK_WAIT");
    }

    /** 지금 후보일 때만 빼고 기록한다. */
    private boolean removeCandidate(
            UUID mailMessageId, UUID vendor, UUID lineId, String buyer, String reason) {
        var clue =
                jdbc.sql(
                                """
                                SELECT b ->> 'clue' FROM venfit.mail_message m CROSS JOIN LATERAL jsonb_array_elements(m.candidate_bindings) b
                                WHERE m.mail_message_id = ? AND m.tenant_id = ? AND m.direction = 'IN' AND m.process_status = 'LINK_WAIT'
                                  AND b ->> 'rfqVendorId' = CAST(? AS text)\
                                """)
                        .params(mailMessageId, access.tenantId(), vendor)
                        .query(String.class)
                        .optional();
        if (clue.isEmpty()) {
            return false;
        }
        jdbc.sql(
                        """
                        UPDATE venfit.mail_message SET updated_at = now(), candidate_bindings = (
                            SELECT COALESCE(jsonb_agg(b), '[]') FROM jsonb_array_elements(candidate_bindings) b WHERE b ->> 'rfqVendorId' <> CAST(? AS text))
                        WHERE mail_message_id = ?\
                        """)
                .params(vendor, mailMessageId)
                .update();
        records.add(
                "STATUS_CHANGED",
                "USER",
                buyer,
                lineId,
                "MAIL_MESSAGE",
                mailMessageId,
                Map.of("excluded_rfq_vendor_id", vendor, "reason", reason, "clue", clue.get()));
        return true;
    }

    /** 제외한 뒤에 어느 업체에든 연결했는지. */
    private boolean linked(UUID mailMessageId) {
        return jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM venfit.mail_message_link WHERE mail_message_id = ?)")
                .param(mailMessageId)
                .query(Boolean.class)
                .single();
    }

    private UUID lineOf(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT r.purchase_request_line_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE v.rfq_vendor_id = ? AND v.tenant_id = ?\
                        """)
                .params(rfqVendorId, access.tenantId())
                .query(UUID.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** U-134. 이미 꺼져 있으면 마지막으로 끈 시각을 준다. */
    @Transactional
    ReplyDone completeReply(UUID rfqVendorId) {
        String buyer = lines.buyer();
        UUID lineId = lineOf(rfqVendorId);
        lines.owned(lineId);
        lines.lock(lineId);
        if (jdbc.sql(
                                "UPDATE venfit.rfq_vendor SET needs_buyer_reply = false, updated_at = now() WHERE rfq_vendor_id = ? AND needs_buyer_reply")
                        .param(rfqVendorId)
                        .update()
                == 1) {
            records.add(
                    "STATUS_CHANGED",
                    "USER",
                    buyer,
                    lineId,
                    "RFQ_VENDOR",
                    rfqVendorId,
                    Map.of("needs_buyer_reply", false));
        }
        return new ReplyDone(
                rfqVendorId,
                false,
                jdbc.sql(
                                """
                                SELECT created_at FROM venfit.work_record WHERE tenant_id = ? AND target_type = 'RFQ_VENDOR' AND target_id = ? AND kind = 'STATUS_CHANGED'
                                  AND detail ->> 'needs_buyer_reply' = 'false' ORDER BY work_record_id DESC LIMIT 1\
                                """)
                        .params(access.tenantId(), rfqVendorId)
                        .query(OffsetDateTime.class)
                        .optional()
                        .orElse(null));
    }

    /** 볼 수 없으면 없는 것으로 답한다. ERP에 물어볼 수 있으므로 트랜잭션 밖에서 부른다. */
    Received visible(UUID mailMessageId) {
        lines.buyer();
        return visible(
                        "AND m.mail_message_id = :id",
                        Map.of("id", mailMessageId),
                        collector.readable(mailMessageId))
                .stream()
                .findFirst()
                .orElseThrow(RfqLines::notFound);
    }

    /** 연결된 견적요청이나 후보 중에 내 담당이 있거나, 후보가 하나도 없는 미연결 회신 중 ERP가 이 담당자에게 보여 주는 것(readable)이면 보인다. */
    private List<Received> visible(String condition, Map<String, ?> params, List<String> readable) {
        return jdbc.sql(
                        """
                        WITH mine AS (
                            SELECT v.rfq_vendor_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                            JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                            JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                            WHERE p.buyer_emp_no = :buyer AND p.tenant_id = :tenant)
                        SELECT m.*, k.rfq_vendor_id AS linked_id, b.bindings
                        FROM venfit.mail_message m
                        LEFT JOIN LATERAL (SELECT rfq_vendor_id FROM venfit.mail_message_link WHERE mail_message_id = m.mail_message_id
                                           AND rfq_vendor_id IN (SELECT rfq_vendor_id FROM mine) ORDER BY created_at LIMIT 1) k ON true
                        LEFT JOIN LATERAL (SELECT jsonb_agg(e) AS bindings FROM jsonb_array_elements(m.candidate_bindings) e
                                           WHERE m.process_status = 'LINK_WAIT' AND CAST(e ->> 'rfqVendorId' AS uuid) IN (SELECT rfq_vendor_id FROM mine)) b ON true
                        WHERE m.tenant_id = :tenant AND m.direction = 'IN' AND (k.rfq_vendor_id IS NOT NULL OR b.bindings IS NOT NULL
                              OR (m.process_status = 'LINK_WAIT' AND COALESCE(m.candidate_bindings, '[]') = '[]' AND m.message_id IN (:readable)))
                        """
                                + condition)
                .param("buyer", lines.buyer())
                .param("tenant", access.tenantId())
                .param("readable", readable.isEmpty() ? List.of("") : readable)
                .params(params)
                .query((rs, i) ->
                        new Received(
                                rs.getObject("mail_message_id", UUID.class),
                                rs.getString("sender"),
                                rs.getString("subject"),
                                rs.getObject("received_at", OffsetDateTime.class),
                                rs.getString("reply_type"),
                                rs.getString("process_status"),
                                rs.getString("attachments"),
                                rs.getObject("linked_id", UUID.class),
                                json.readTree(
                                        rs.getString("bindings") == null
                                                ? "[]"
                                                : rs.getString("bindings"))))
                .list();
    }

    /** 받은 메일 원문에서 글자만 뽑는다. 볼 권한은 부르는 쪽이 확인한다. */
    public String bodyText(UUID mailMessageId) {
        return new MailText(
                        files.read(
                                jdbc.sql(
                                                """
                                                SELECT d.storage_ref FROM venfit.mail_message m JOIN venfit.raw_doc d ON d.raw_doc_id = m.raw_doc_id
                                                WHERE m.mail_message_id = ? AND m.tenant_id = ? AND m.direction = 'IN'\
                                                """)
                                        .params(mailMessageId, access.tenantId())
                                        .query(String.class)
                                        .optional()
                                        .orElseThrow(RfqLines::notFound)),
                        false)
                .text();
    }

    /** 원문을 지금 읽지 못하면 있는 것으로 본다. 회신 연결을 막지 않고, 추출 작업이 다시 시도해 끝내 못 읽으면 담당자에게 넘긴다. */
    public static boolean hasBody(UUID mailMessageId, Function<UUID, String> reader) {
        try {
            String body = reader.apply(mailMessageId);
            return body != null && !body.isBlank();
        } catch (RuntimeException e) {
            log.warn(
                    "회신 본문을 읽지 못함 mail_message_id={} error={}",
                    mailMessageId,
                    e.getClass().getSimpleName());
            return true;
        }
    }

    /** T-15. 이 견적요청에 연결된 회신만 준다. 저장소에서 원문을 읽는 동안 DB 연결을 잡지 않게 트랜잭션을 열지 않는다. */
    List<ToolReply> forAgent(
            UUID headerLineId, UUID rfqId, UUID rfqVendorId, OffsetDateTime since) {
        UUID lineId = lines.ofRfq(rfqId);
        RfqLines.requireSameLine(headerLineId, lineId);
        return jdbc
                .sql(
                        """
                        SELECT m.mail_message_id, m.reply_type, m.received_at FROM venfit.mail_message m
                        WHERE m.tenant_id = :tenant AND m.direction = 'IN' AND (CAST(:since AS timestamptz) IS NULL OR m.received_at > :since)
                          AND EXISTS (SELECT 1 FROM venfit.mail_message_link k JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = k.rfq_vendor_id
                                      WHERE k.mail_message_id = m.mail_message_id AND v.rfq_id = :rfqId AND (CAST(:rfqVendorId AS uuid) IS NULL OR v.rfq_vendor_id = :rfqVendorId))
                        ORDER BY m.received_at, m.created_at\
                        """)
                .param("tenant", access.tenantId())
                .param("since", since)
                .param("rfqId", rfqId)
                .param("rfqVendorId", rfqVendorId)
                .query((rs, i) ->
                        new ToolReply(
                                rs.getObject("mail_message_id", UUID.class),
                                rs.getString("reply_type"),
                                rs.getObject("received_at", OffsetDateTime.class),
                                null))
                .list()
                .stream()
                .map(r ->
                        new ToolReply(
                                r.mailMessageId(),
                                r.replyType(),
                                r.receivedAt(),
                                safeText(bodyText(r.mailMessageId()))))
                .toList();
    }

    // shortcut: 입력 검사기가 없어 글자만 뽑아 길이를 제한한다. 검사기가 생기면 통과한 본문만 준다.
    public static String safeText(String text) {
        if (text.length() <= MAX_TEXT) {
            return text;
        }
        return text.substring(
                0, Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT);
    }

    private record Linked(String processStatus, String replyType, String attachments) {}

    /** T-31 */
    Classified classify(UUID headerLineId, UUID mailMessageId) {
        linkedLines(headerLineId, mailMessageId);
        Linked mail = linked(mailMessageId, "");
        if (mail.replyType() != null) {
            return new Classified(mailMessageId, mail.replyType());
        }
        // 저장소가 느려도 잠금을 쥐고 기다리지 않게 원문을 먼저 읽는다. 받은 원문은 바뀌지 않는다.
        // shortcut: 허용된 PDF나 본문의 낱말로 QUOTE와 OTHER만 가른다. 분류 주체가 정해지면 나머지 종류까지 그 결과를 쓴다.
        boolean pdf = attachments(mail.attachments()).stream().anyMatch(Attachment::allowed);
        String body = pdf ? "" : bodyText(mailMessageId);
        String type = pdf || quoteWords(body) ? "QUOTE" : "OTHER";
        return tx.execute(t -> classify(headerLineId, mailMessageId, type, !body.isBlank()));
    }

    private Classified classify(
            UUID headerLineId, UUID mailMessageId, String type, boolean hasBody) {
        // 연결(U-062)·선정과 같은 순서로 메일함 → 품목행 → 메일을 잠근다. 회신 하나가 여러 품목행에 연결될 수 있다.
        collector.lockMailbox();
        linkedLines(headerLineId, mailMessageId).forEach(lines::lock);
        Linked mail = linked(mailMessageId, " FOR UPDATE");
        if (mail.replyType() != null) {
            return new Classified(mailMessageId, mail.replyType());
        }
        classified(mailMessageId, type, hasBody);
        return new Classified(mailMessageId, type);
    }

    /** 이 회신이 연결된 품목행. 부른 품목행이 없으면 404다. */
    private List<UUID> linkedLines(UUID headerLineId, UUID mailMessageId) {
        var linkedLines =
                jdbc.sql(
                                """
                                SELECT DISTINCT r.purchase_request_line_id FROM venfit.mail_message m
                                LEFT JOIN venfit.mail_message_link k ON k.mail_message_id = m.mail_message_id
                                JOIN venfit.rfq_vendor v ON v.rfq_vendor_id IN (m.rfq_vendor_id, k.rfq_vendor_id) JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE m.mail_message_id = ? AND m.tenant_id = ? ORDER BY 1\
                                """)
                        .params(mailMessageId, access.tenantId())
                        .query(UUID.class)
                        .list();
        if (!linkedLines.contains(headerLineId)) {
            throw RfqLines.notFound();
        }
        return linkedLines;
    }

    private Linked linked(UUID mailMessageId, String lock) {
        Linked mail =
                jdbc.sql(
                                """
                                SELECT process_status, reply_type, attachments FROM venfit.mail_message
                                WHERE mail_message_id = ? AND tenant_id = ? AND direction = 'IN'\
                                """
                                        + lock)
                        .params(mailMessageId, access.tenantId())
                        .query(Linked.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        if (!"LINKED".equals(mail.processStatus())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "견적요청에 연결된 회신만 분류할 수 있습니다.");
        }
        return mail;
    }

    /** 견적은 견적 쪽으로 넘기고, 질문은 연결된 업체에 담당자 답변이 필요하다고 표시한다. */
    private void classified(UUID mailMessageId, String type, boolean hasBody) {
        jdbc.sql(
                        "UPDATE venfit.mail_message SET reply_type = ?, updated_at = now() WHERE mail_message_id = ?")
                .params(type, mailMessageId)
                .update();
        if (QUOTE_TYPES.contains(type)) {
            events.publishEvent(new QuoteReplyClassified(mailMessageId, hasBody));
        } else if ("QUESTION".equals(type)) {
            jdbc.sql(
                            """
                            UPDATE venfit.rfq_vendor SET needs_buyer_reply = true, updated_at = now()
                            WHERE rfq_vendor_id IN (SELECT rfq_vendor_id FROM venfit.mail_message_link WHERE mail_message_id = ?)\
                            """)
                    .param(mailMessageId)
                    .update();
        }
    }

    private static boolean quoteWords(String body) {
        return body.contains("견적") && (body.contains("합계") || body.contains("납기"));
    }

    private List<Attachment> attachments(String stored) {
        return stored == null ? List.of() : json.readValue(stored, new TypeReference<>() {});
    }
}
