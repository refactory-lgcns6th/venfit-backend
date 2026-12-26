package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 회신 기한 연장·추가 후보·받은 견적 검토 결정(U-063). 업체에는 아무것도 보내지 않는다. */
@Service
class DeadlineDecisions {

    private final RfqLines lines;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    DeadlineDecisions(
            RfqLines lines, WorkRecords records, Access access, JdbcClient jdbc, JsonMapper json) {
        this.lines = lines;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    record DeadlineDecision(
            @NotNull @Pattern(regexp = "EXTEND|SEARCH_MORE|REVIEW_RECEIVED") String action,
            List<@NotNull UUID> rfqVendorIds,
            OffsetDateTime newDeadlineAt,
            @Pattern(regexp = "[^\\x00]*") String reason) {}

    record DeadlineDecided(UUID rfqId, List<VendorDeadline> vendors) {}

    record VendorDeadline(UUID rfqVendorId, String status, OffsetDateTime replyDeadline) {}

    private record Vendor(
            UUID rfqVendorId, String status, OffsetDateTime replyDeadline, OffsetDateTime sentAt) {}

    @Transactional
    DeadlineDecided decide(UUID rfqId, String key, DeadlineDecision request) {
        String buyer = lines.buyer();
        UUID lineId = lines.ofRfq(rfqId);
        lines.owned(lineId);
        if (request.rfqVendorIds() == null || request.rfqVendorIds().isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "업체를 선택해 주세요.");
        }
        if (request.reason() == null || request.reason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
        }
        // 업체의 순서와 시간대 표기는 달라도 같은 요청이다.
        List<UUID> ids = request.rfqVendorIds().stream().distinct().sorted().toList();
        String hash =
                Hashes.sha256(
                        json.writeValueAsString(
                                        List.of(
                                                rfqId,
                                                request.action(),
                                                ids,
                                                request.newDeadlineAt() == null
                                                        ? ""
                                                        : request.newDeadlineAt()
                                                                .toInstant()
                                                                .toString(),
                                                request.reason()))
                                .getBytes(StandardCharsets.UTF_8));
        lines.serialize("DEADLINE_DECISION/" + key);
        var line = lines.lock(lineId);
        var before = existing(key, hash);
        if (before.isPresent()) {
            return before.get();
        }
        line.requireOpen();
        List<Vendor> vendors = vendors(rfqId, ids);
        if (vendors.size() != ids.size()) {
            throw RfqLines.notFound();
        }
        lines.requireOpen(line, ids.getFirst());
        if (lines.selected(lineId)) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 업체 선정이 끝난 품목행입니다.");
        }
        if ("EXTEND".equals(request.action())) {
            extend(lineId, buyer, vendors, request);
        } else {
            requireDecidable(vendors, request);
        }
        var decided =
                new DeadlineDecided(
                        rfqId,
                        vendors(rfqId, ids).stream()
                                .map(v ->
                                        new VendorDeadline(
                                                v.rfqVendorId(), v.status(), v.replyDeadline()))
                                .toList());
        records.add(
                "STATUS_CHANGED",
                "USER",
                buyer,
                lineId,
                "PURCHASE_REQUEST_LINE",
                lineId,
                Map.of(
                        "deadline_action",
                        request.action(),
                        "reason",
                        request.reason(),
                        "request_key",
                        key,
                        "request_hash",
                        hash,
                        "response",
                        decided));
        return decided;
    }

    /** 하나라도 어긋나면 아무 업체도 바꾸지 않는다. */
    private void extend(UUID lineId, String buyer, List<Vendor> vendors, DeadlineDecision request) {
        if (vendors.stream()
                .anyMatch(v ->
                        v.sentAt() == null || List.of("REMOVED", "ENDED").contains(v.status()))) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "견적요청을 보내지 않았거나 끝난 업체가 있습니다.");
        }
        // DB가 저장하는 자리까지만 비교해야 같은 기한을 뒤로 보지 않는다.
        OffsetDateTime to =
                request.newDeadlineAt() == null
                        ? null
                        : request.newDeadlineAt().truncatedTo(ChronoUnit.MICROS);
        if (to == null
                || !to.isAfter(OffsetDateTime.now())
                || vendors.stream()
                        .anyMatch(
                                v -> v.replyDeadline() != null && !to.isAfter(v.replyDeadline()))) {
            throw new ApiException(ErrorCode.INVALID_DUE_DATE, "새 회신 기한은 지금과 업체의 기존 기한보다 뒤여야 합니다.");
        }
        // 회신을 연결한 시각과 앞뒤를 가리므로 품목행을 잠근 뒤의 시각을 남긴다.
        OffsetDateTime extendedAt =
                jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
        for (Vendor vendor : vendors) {
            String status =
                    List.of("NO_REPLY", "REPLY_CHECK_WAIT", "DEADLINE_DECISION_WAIT")
                                    .contains(vendor.status())
                            ? "REPLY_WAIT"
                            : vendor.status();
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET reply_deadline = ?, status = ?, updated_at = now() WHERE rfq_vendor_id = ?")
                    .params(to, status, vendor.rfqVendorId())
                    .update();
            records.vendorStatus(
                    "USER",
                    buyer,
                    lineId,
                    vendor.rfqVendorId(),
                    vendor.status(),
                    status,
                    Map.of(
                            "deadline_action",
                            "EXTEND",
                            "previous_deadline",
                            String.valueOf(vendor.replyDeadline()),
                            "new_deadline",
                            to.withOffsetSameInstant(ZoneOffset.UTC),
                            "extended_at",
                            extendedAt.toString(),
                            "reason",
                            request.reason()));
        }
    }

    private static void requireDecidable(List<Vendor> vendors, DeadlineDecision request) {
        if (request.newDeadlineAt() != null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "새 회신 기한은 기한을 연장할 때만 넣습니다.",
                    List.of("newDeadlineAt"));
        }
        if ("REVIEW_RECEIVED".equals(request.action())
                && vendors.stream()
                        .anyMatch(v ->
                                v.sentAt() == null
                                        || v.replyDeadline().isAfter(OffsetDateTime.now()))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "견적요청을 보내지 않았거나 회신 기한이 지나지 않은 업체가 있습니다.",
                    List.of("rfqVendorIds"));
        }
    }

    private List<Vendor> vendors(UUID rfqId, List<UUID> ids) {
        return jdbc.sql(
                        """
                        SELECT v.rfq_vendor_id, v.status, v.sent_at, CASE WHEN\s\
                        """
                                + RfqTargets.CONFIRMED
                                + """
                                 THEN v.reply_deadline END AS reply_deadline
                                FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE v.rfq_id = :rfqId AND v.rfq_vendor_id IN (:ids) ORDER BY v.rfq_vendor_id\
                                """)
                .param("rfqId", rfqId)
                .param("ids", ids)
                .query(Vendor.class)
                .list();
    }

    /** 같은 키로 이미 정한 결과. */
    private Optional<DeadlineDecided> existing(String key, String hash) {
        return jdbc.sql(
                        """
                        SELECT detail ->> 'request_hash' AS hash, detail ->> 'response' AS response FROM venfit.work_record
                        WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'PURCHASE_REQUEST_LINE' AND detail ->> 'deadline_action' IS NOT NULL
                          AND detail ->> 'request_key' = ?\
                        """)
                .params(access.tenantId(), key)
                .query((rs, i) -> {
                    if (!hash.equals(rs.getString("hash"))) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 결정을 했습니다.");
                    }
                    return json.readValue(rs.getString("response"), DeadlineDecided.class);
                })
                .optional();
    }
}
