package com.venfit.backend.vendor;

import com.venfit.backend.vendor.Evaluations.Exclusion;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** U-043. 끝난 평가에서 아직 보여 주지 않은 추천 업체에 다음 회차를 붙인다. 호출 트랜잭션에서 저장한다. */
public final class MoreCandidates {

    private MoreCandidates() {}

    private record Waiting(
            UUID evalCandidateId, String regNo, String status, OffsetDateTime checkedAt) {}

    /**
     * 새 회차. 보여 줄 업체가 없으면 비어 있다. 평가 뒤 영업 상태가 나빠진 업체는 T-13과 같은 기준으로 제외하며, 이 저장은 결과가 비어 있어도 남겨야 한다.
     * 되돌리면 U-040의 hasMore가 계속 true다.
     */
    public static Optional<Integer> show(JdbcClient jdbc, UUID tenant, UUID evalRunId) {
        List<Waiting> waiting =
                jdbc.sql(
                                """
                                SELECT c.eval_candidate_id, c.business_reg_no AS reg_no, s.status_name AS status, s.checked_at
                                FROM venfit.eval_candidate c
                                LEFT JOIN common_mirror.business_registration b ON b.vendor_id = c.vendor_id AND b.registration_no = c.business_reg_no
                                LEFT JOIN LATERAL (SELECT * FROM common_mirror.business_status x WHERE x.registration_no = b.registration_no
                                                   ORDER BY checked_at DESC, business_status_id DESC LIMIT 1) s ON true
                                WHERE c.tenant_id = ? AND c.eval_run_id = ? AND c.status = 'RECOMMENDABLE' AND c.shown_round IS NULL
                                """)
                        .params(tenant, evalRunId)
                        .query(Waiting.class)
                        .list();
        for (Waiting w : waiting) {
            Exclusion exclusion = Evaluations.businessExclusion(w.regNo(), w.status());
            jdbc.sql(
                            """
                            UPDATE venfit.eval_candidate SET biz_status = :bizStatus, biz_status_as_of = :asOf, updated_at = now(),
                                exclusion_reason = :exclusion, status = CASE WHEN :exclusion::text IS NULL THEN status ELSE 'EXCLUDED' END,
                                rank = CASE WHEN :exclusion::text IS NULL THEN rank END
                            WHERE eval_candidate_id = :candidate
                            """)
                    .param("bizStatus", w.status())
                    .param("asOf", w.checkedAt())
                    .param("exclusion", exclusion == null ? null : exclusion.name())
                    .param("candidate", w.evalCandidateId())
                    .update();
        }
        int shown =
                jdbc.sql(
                                """
                                UPDATE venfit.eval_candidate c SET shown_round = r.shown_rounds + 1, updated_at = now()
                                FROM venfit.eval_run r
                                WHERE r.eval_run_id = c.eval_run_id AND c.eval_candidate_id IN (
                                    SELECT eval_candidate_id FROM venfit.eval_candidate
                                    WHERE tenant_id = ? AND eval_run_id = ? AND status = 'RECOMMENDABLE' AND shown_round IS NULL
                                    ORDER BY rank, vendor_id LIMIT ?)
                                """)
                        .params(tenant, evalRunId, Evaluations.SHOWN_PER_ROUND)
                        .update();
        if (shown == 0) {
            return Optional.empty();
        }
        return jdbc.sql(
                        "UPDATE venfit.eval_run SET shown_rounds = shown_rounds + 1, updated_at = now() WHERE tenant_id = ? AND eval_run_id = ? RETURNING shown_rounds")
                .params(tenant, evalRunId)
                .query(Integer.class)
                .optional();
    }
}
