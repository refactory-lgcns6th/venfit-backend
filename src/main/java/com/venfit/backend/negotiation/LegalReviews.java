package com.venfit.backend.negotiation;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.negotiation.NegotiationTargets.Content;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 단가 인하를 요청하는 협상 메일의 법률 근거 검토 요청(U-079), 결과 저장(T-20), 사유 확인(U-080). 등급만으로 발송을 막지 않는다. */
@Service
class LegalReviews {

    private static final String TASK = "LEGAL_REVIEW";
    private static final String TEXT = "[^\\x00]*";

    private final NegotiationSupport support;
    private final RfqLines lines;
    private final Tasks tasks;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    LegalReviews(
            NegotiationSupport support,
            RfqLines lines,
            Tasks tasks,
            WorkRecords records,
            Access access,
            JdbcClient jdbc,
            JsonMapper json) {
        this.support = support;
        this.lines = lines;
        this.tasks = tasks;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    record ReviewRequest(@NotNull Integer versionNo, @NotBlank String payloadHash) {}

    record ReviewRequested(UUID taskRunId) {}

    record LegalRef(@NotNull UUID legalChunkId) {}

    record ReviewSave(
            @NotNull Integer versionNo,
            @NotBlank String payloadHash,
            @NotNull @Pattern(regexp = "OK|CAUTION|RISK|UNDETERMINED") String reviewRating,
            @NotBlank @Pattern(regexp = TEXT) String reasonText,
            @Pattern(regexp = TEXT) String revisionSuggestion,
            List<@NotNull @Pattern(regexp = TEXT) String> missingInfo,
            List<@NotNull LegalRef> legalRefs) {}

    record ReviewSaved(UUID draftVersionId, boolean requiresRiskAck) {}

    record Acknowledge(
            @NotNull Integer versionNo,
            @NotBlank String payloadHash,
            @Pattern(regexp = TEXT) String note) {}

    record Acknowledged(String legalAckBy, OffsetDateTime legalAckAt) {}

    record Fact(String name, String value) {}

    record Citation(
            UUID legalChunkId,
            String articleNo,
            String docTitle,
            String docVersion,
            LocalDate effectiveDate,
            String sourceUrl,
            String excerpt) {}

    /** draft_version.legal_review */
    record Review(
            String reviewRating,
            String reasonText,
            boolean requiresRiskAck,
            List<Fact> facts,
            String revisionSuggestion,
            List<String> missingInfo,
            List<Citation> legalRefs) {}

    private record Mail(
            UUID draftVersionId,
            UUID rfqVendorId,
            UUID purchaseRequestLineId,
            int versionNo,
            String payloadHash,
            String status,
            boolean priceCutRequested,
            String legalReview,
            String legalAckBy,
            OffsetDateTime legalAckAt,
            String target) {}

    /** U-079. 다시 요청하면 앞 검토와 확인은 쓰지 않는다. */
    @Transactional
    ReviewRequested request(UUID draftId, String key, ReviewRequest request) {
        String buyer = lines.buyer();
        UUID lineId = mail(draftId).purchaseRequestLineId();
        lines.owned(lineId);
        Map<String, Object> payload =
                Map.of(
                        "draftId",
                        draftId,
                        "versionNo",
                        request.versionNo(),
                        "payloadHash",
                        request.payloadHash());
        lines.serialize(TASK + "/" + key);
        var line = lines.lock(lineId);
        var before = support.before(key, TASK, lineId, payload);
        if (before.isPresent()) {
            return new ReviewRequested(before.get().taskRunId());
        }
        Mail mail = mail(draftId);
        requireVersion(mail, request.versionNo(), request.payloadHash());
        if (!mail.priceCutRequested()) {
            throw new ApiException(ErrorCode.NO_PRICE_CUT_REQUEST, "단가 인하 요청이 없는 메일입니다.");
        }
        lines.requireMailable(line, "NEGOTIATION_MAIL", mail.rfqVendorId());
        if (!List.of("APPROVAL_WAIT", "LEGAL_REVIEW", "ACK_WAIT").contains(mail.status())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "보냈거나 쓰고 있거나 끝난 초안입니다. 다시 확인해 주세요.");
        }
        jdbc.sql(
                        "UPDATE venfit.draft_version SET legal_review = NULL, legal_ack_by = NULL, legal_ack_at = NULL, updated_at = now() WHERE draft_version_id = ?")
                .param(mail.draftVersionId())
                .update();
        status(draftId, "LEGAL_REVIEW");
        // created_at은 트랜잭션 시작 시각이므로 품목행을 잠근 순서로 요청 번호를 매긴다.
        var input = new HashMap<>(payload);
        input.put(
                "reviewRequestNo",
                latestRun(draftId, mail).map(ReviewRun::requestNo).orElse(0L) + 1);
        return new ReviewRequested(
                tasks.enqueue(new TaskCommand("USER_ACTION", key, TASK, lineId, buyer, input)));
    }

    private record ReviewRun(UUID id, long requestNo) {}

    private Optional<ReviewRun> latestRun(UUID draftId, Mail mail) {
        return jdbc.sql(
                        """
                        SELECT task_run_id, COALESCE((payload ->> 'reviewRequestNo')::bigint, 0) AS request_no
                        FROM venfit.task_run
                        WHERE tenant_id = ? AND purchase_request_line_id = ? AND task = 'LEGAL_REVIEW'
                          AND payload ->> 'draftId' = ? AND payload ->> 'versionNo' = ?
                        ORDER BY request_no DESC, created_at DESC, task_run_id DESC
                        LIMIT 1\
                        """)
                .params(
                        access.tenantId(),
                        mail.purchaseRequestLineId(),
                        draftId.toString(),
                        Integer.toString(mail.versionNo()))
                .query((rs, i) ->
                        new ReviewRun(
                                rs.getObject("task_run_id", UUID.class), rs.getLong("request_no")))
                .optional();
    }

    /** T-20. 인용한 조문의 내용과 출처, 거래 사실은 서버의 값으로 저장한다. */
    @Transactional
    ReviewSaved save(UUID taskRunId, UUID headerLineId, UUID draftId, ReviewSave request) {
        UUID lineId = mail(draftId).purchaseRequestLineId();
        RfqLines.requireSameLine(headerLineId, lineId);
        var line = lines.lock(lineId);
        Mail mail = mail(draftId);
        requireVersion(mail, request.versionNo(), request.payloadHash());
        var latest = latestRun(draftId, mail);
        if (latest.isPresent() && !latest.get().id().equals(taskRunId)) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "다시 요청한 법률 검토가 있습니다.");
        }
        if (mail.legalReview() != null) {
            Review saved = json.readValue(mail.legalReview(), Review.class);
            if (saved.reviewRating().equals(request.reviewRating())
                    && saved.reasonText().equals(request.reasonText())) {
                return new ReviewSaved(mail.draftVersionId(), saved.requiresRiskAck());
            }
        }
        lines.requireMailable(line, "NEGOTIATION_MAIL", mail.rfqVendorId());
        if (!"LEGAL_REVIEW".equals(mail.status())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "법률 검토를 기다리는 초안이 아닙니다.");
        }
        boolean ack = List.of("RISK", "UNDETERMINED").contains(request.reviewRating());
        var review =
                new Review(
                        request.reviewRating(),
                        request.reasonText(),
                        ack,
                        facts(mail),
                        request.revisionSuggestion(),
                        request.missingInfo() == null ? List.of() : request.missingInfo(),
                        citations(request));
        jdbc.sql(
                        "UPDATE venfit.draft_version SET legal_review = ?::jsonb, updated_at = now() WHERE draft_version_id = ?")
                .params(json.writeValueAsString(review), mail.draftVersionId())
                .update();
        status(draftId, ack ? "ACK_WAIT" : "APPROVAL_WAIT");
        records.add(
                "STATUS_CHANGED",
                "AGENT",
                "legal.review.save",
                lineId,
                "DRAFT_VERSION",
                mail.draftVersionId(),
                Map.of("review_rating", request.reviewRating()));
        return new ReviewSaved(mail.draftVersionId(), ack);
    }

    /** U-080. 발송 승인이 아니다. 처음 확인한 기록을 유지한다. */
    @Transactional
    Acknowledged acknowledge(UUID draftId, Acknowledge request) {
        String buyer = lines.buyer();
        UUID lineId = mail(draftId).purchaseRequestLineId();
        lines.owned(lineId);
        lines.lock(lineId);
        Mail mail = mail(draftId);
        requireVersion(mail, request.versionNo(), request.payloadHash());
        if (mail.legalAckAt() != null) {
            return new Acknowledged(mail.legalAckBy(), mail.legalAckAt());
        }
        if (mail.legalReview() == null) {
            throw new ApiException(ErrorCode.LEGAL_REVIEW_REQUIRED, "아직 법률 검토 결과가 없습니다.");
        }
        if (!"ACK_WAIT".equals(mail.status())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "사유 확인을 기다리는 초안이 아닙니다.");
        }
        Acknowledged acknowledged =
                jdbc.sql(
                                """
                                UPDATE venfit.draft_version SET legal_ack_by = ?, legal_ack_at = now(), updated_at = now(),
                                       legal_review = legal_review || jsonb_strip_nulls(jsonb_build_object('ackNote', ?::text))
                                WHERE draft_version_id = ? RETURNING legal_ack_by, legal_ack_at\
                                """)
                        .params(Arrays.asList(buyer, request.note(), mail.draftVersionId()))
                        .query(Acknowledged.class)
                        .single();
        status(draftId, "APPROVAL_WAIT");
        records.add(
                "STATUS_CHANGED",
                "USER",
                buyer,
                lineId,
                "DRAFT_VERSION",
                mail.draftVersionId(),
                Map.of("legal_ack", true));
        return acknowledged;
    }

    private Mail mail(UUID draftId) {
        return jdbc.sql(
                        """
                        SELECT n.draft_version_id, d.rfq_vendor_id, r.purchase_request_line_id, n.version_no, n.payload_hash, d.status, n.price_cut_requested, n.legal_review,
                               n.legal_ack_by, n.legal_ack_at, t.content AS target
                        FROM venfit.draft d JOIN venfit.draft_version n ON n.draft_id = d.draft_id AND n.version_no = d.current_version_no
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = d.rfq_vendor_id JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        LEFT JOIN venfit.draft_version t ON t.draft_version_id = d.basis_draft_version_id
                        WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind LIKE '%\\_MAIL'\
                        """)
                .params(draftId, access.tenantId())
                .query(Mail.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    private static void requireVersion(Mail mail, int versionNo, String payloadHash) {
        if (mail.versionNo() != versionNo || !mail.payloadHash().equals(payloadHash)) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "초안이 바뀌었습니다. 다시 확인해 주세요.");
        }
    }

    private void status(UUID draftId, String status) {
        jdbc.sql("UPDATE venfit.draft SET status = ?, updated_at = now() WHERE draft_id = ?")
                .params(status, draftId)
                .update();
    }

    /** 인용한 조문이 모두 지금 쓰이는 것이어야 한다. 인용이 없으면 판단 불가만 저장한다. */
    private List<Citation> citations(ReviewSave request) {
        List<UUID> ids =
                request.legalRefs() == null
                        ? List.of()
                        : request.legalRefs().stream()
                                .map(LegalRef::legalChunkId)
                                .distinct()
                                .toList();
        if (ids.isEmpty()) {
            if (!"UNDETERMINED".equals(request.reviewRating())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "인용한 근거가 없으면 판단 불가로만 저장할 수 있습니다.",
                        List.of("legalRefs"));
            }
            return List.of();
        }
        List<Citation> found =
                jdbc.sql(
                                """
                                SELECT legal_chunk_id, article_no, doc_title, doc_version, effective_date, source_url, content AS excerpt
                                FROM venfit.legal_chunk WHERE legal_chunk_id IN (:ids) AND is_active ORDER BY doc_title, article_no\
                                """)
                        .param("ids", ids)
                        .query(Citation.class)
                        .list();
        if (found.size() != ids.size()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "없거나 지금 쓰이지 않는 조문을 인용했습니다.", List.of("legalRefs"));
        }
        return found;
    }

    /** 검토에 쓴 거래 사실. 이 업체의 견적과 승인한 목표뿐이다. */
    private List<Fact> facts(Mail mail) {
        var facts = new ArrayList<Fact>();
        support.validQuote(mail.rfqVendorId())
                .ifPresent(q -> {
                    fact(facts, "finalAmount", NegotiationSupport.won(q.finalAmount()));
                    fact(
                            facts,
                            "unitPrice",
                            q.unitPrice() == null ? null : q.unitPrice().toPlainString());
                    fact(
                            facts,
                            "quotedQty",
                            q.quotedQty() == null ? null : q.quotedQty().toPlainString());
                    fact(facts, "uom", q.uom());
                    fact(facts, "deliveryDate", q.deliveryDate());
                    fact(facts, "leadTimeDays", q.leadTimeDays());
                    fact(facts, "paymentTerms", q.paymentTerms());
                });
        Content target = json.readValue(mail.target(), Content.class);
        fact(facts, "targetAmount", target.targetAmount());
        fact(facts, "targetDeliveryDate", target.targetDeliveryDate());
        fact(facts, "targetLeadDays", target.targetLeadDays());
        return facts;
    }

    private static void fact(List<Fact> facts, String name, Object value) {
        if (value != null) {
            facts.add(new Fact(name, value.toString()));
        }
    }
}
