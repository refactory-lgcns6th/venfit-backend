package com.venfit.backend.vendor;

import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 새 평가 실행에 후보와 평가 자료를 이어받는다. 호출 트랜잭션에서 실행과 함께 저장한다. */
public final class EvaluationCopies {

    private EvaluationCopies() {}

    public static void copy(
            JdbcClient jdbc, UUID tenant, UUID previous, UUID run, Set<String> removedCriteria) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                            is_existing_supplier, erp_vendor_code, erp_trading_status, trade_snapshot, item_match, status, exclusion_reason, rank,
                            shown_round, reason, reason_evidence_ids)
                        SELECT tenant_id, ?, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                            is_existing_supplier, erp_vendor_code, erp_trading_status, trade_snapshot, item_match, status, exclusion_reason, rank,
                            shown_round, reason, reason_evidence_ids
                        FROM venfit.eval_candidate WHERE tenant_id = ? AND eval_run_id = ?
                        """)
                .params(run, tenant, previous)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_evidence (tenant_id, eval_candidate_id, evidence_ref, source_kind, source_versions, snapshot, saved_at)
                        SELECT e.tenant_id, n.eval_candidate_id, e.evidence_ref, e.source_kind, e.source_versions, e.snapshot, e.saved_at
                        FROM venfit.eval_evidence e
                        JOIN venfit.eval_candidate o ON o.tenant_id = e.tenant_id AND o.eval_candidate_id = e.eval_candidate_id
                        JOIN venfit.eval_candidate n ON n.eval_run_id = ? AND n.vendor_id = o.vendor_id
                        WHERE o.tenant_id = ? AND o.eval_run_id = ?
                        """)
                .params(run, tenant, previous)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, applies_to,
                            valid_until, unknown_reason, reason, llm_usage_id, is_final)
                        SELECT j.tenant_id, n.eval_candidate_id, j.criterion_key, j.round, j.verdict, j.judged_by, j.evidence_ids, j.applies_to,
                            j.valid_until, j.unknown_reason, j.reason, j.llm_usage_id, j.is_final
                        FROM venfit.eval_judgment j
                        JOIN venfit.eval_candidate o ON o.tenant_id = j.tenant_id AND o.eval_candidate_id = j.eval_candidate_id
                        JOIN venfit.eval_candidate n ON n.eval_run_id = ? AND n.vendor_id = o.vendor_id
                        WHERE o.tenant_id = ? AND o.eval_run_id = ? AND j.is_final AND NOT (j.criterion_key = ANY (?))
                        """)
                .params(run, tenant, previous, removedCriteria.toArray(String[]::new))
                .update();
    }
}
