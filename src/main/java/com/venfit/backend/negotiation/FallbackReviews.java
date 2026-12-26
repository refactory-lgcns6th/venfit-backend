package com.venfit.backend.negotiation;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.constraints.NotBlank;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 대체 모델이 쓴 메일 초안과 협상 목표의 재확인(U-126). 승인이 아니다. */
@Service
class FallbackReviews {

    private final RfqLines lines;
    private final Access access;
    private final JdbcClient jdbc;

    FallbackReviews(RfqLines lines, Access access, JdbcClient jdbc) {
        this.lines = lines;
        this.access = access;
        this.jdbc = jdbc;
    }

    record FallbackCheck(@NotBlank String payloadHash) {}

    record FallbackAcked(UUID draftVersionId, String fallbackAckBy, OffsetDateTime fallbackAckAt) {}

    private record Version(UUID purchaseRequestLineId, String payloadHash) {}

    @Transactional
    FallbackAcked acknowledge(UUID draftVersionId, FallbackCheck request) {
        String buyer = lines.buyer();
        Version version =
                jdbc.sql(
                                """
                                SELECT r.purchase_request_line_id, n.payload_hash
                                FROM venfit.draft_version n JOIN venfit.draft d ON d.draft_id = n.draft_id
                                JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = d.rfq_vendor_id JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE n.draft_version_id = ? AND n.tenant_id = ? AND d.kind <> 'ERP_TRANSFER'\
                                """)
                        .params(draftVersionId, access.tenantId())
                        .query(Version.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        lines.owned(version.purchaseRequestLineId());
        if (!request.payloadHash().equals(version.payloadHash())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "내용이 바뀌었습니다. 다시 확인해 주세요.");
        }
        // 처음 확인한 사람과 시각을 유지한다.
        return jdbc.sql(
                        """
                        UPDATE venfit.draft_version SET fallback_ack_by = COALESCE(fallback_ack_by, ?), fallback_ack_at = COALESCE(fallback_ack_at, now()), updated_at = now()
                        WHERE draft_version_id = ? RETURNING draft_version_id, fallback_ack_by, fallback_ack_at\
                        """)
                .params(buyer, draftVersionId)
                .query(FallbackAcked.class)
                .single();
    }
}
