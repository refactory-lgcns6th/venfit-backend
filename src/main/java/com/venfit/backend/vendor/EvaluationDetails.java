package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.erpclient.ErpClient.Transaction;
import com.venfit.backend.rfq.RfqLines;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 업체별 평가 근거 상세(U-041). 평가할 때 저장한 값만 주고, 없는 값을 현재 자료로 채우지 않는다. */
@Service
class EvaluationDetails {

    /** 과거 실적으로 알 수 없어 견적으로 확인할 항목: 현재 단가, 납기, 공급 가능 수량. */
    private static final List<String> TO_CONFIRM_BY_RFQ =
            List.of("UNIT_PRICE", "DELIVERY_DATE", "AVAILABLE_QTY");

    private final RfqLines lines;
    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    EvaluationDetails(RfqLines lines, JdbcClient jdbc, Access access, JsonMapper json) {
        this.lines = lines;
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    JsonNode read(UUID lineId, long vendorId, UUID evalRunId) {
        lines.owned(lineId);
        return jdbc.sql(
                        """
                        WITH run AS ( -- 최신 실행을 고르는 순서는 추천 결과(U-040)와 같아야 한다
                            SELECT * FROM venfit.eval_run
                            WHERE tenant_id = :tenant AND purchase_request_line_id = :line
                              AND (:run::uuid IS NULL OR eval_run_id = :run::uuid)
                            ORDER BY created_at DESC, eval_run_id DESC LIMIT 1
                        ), criteria AS (
                            SELECT n, COALESCE(c ->> 'criterionKey', c ->> 'key') AS key,
                                   COALESCE(c ->> 'criterionSource', c ->> 'source') AS source,
                                   COALESCE(NULLIF(c ->> 'metaCode', ''), NULLIF(c ->> 'meta_code', '')) AS meta_code, c -> 'value' AS value
                            FROM run r CROSS JOIN LATERAL jsonb_array_elements(
                                CASE WHEN jsonb_typeof(r.criteria) = 'array' THEN r.criteria ELSE '[]'::jsonb END
                            ) WITH ORDINALITY x (c, n)
                        ), candidate AS (
                            SELECT c.*, CASE WHEN jsonb_typeof(c.item_match -> 'matches') = 'array'
                                            THEN c.item_match #> '{matches,0}' END AS matched_item
                            FROM run r JOIN venfit.eval_candidate c USING (tenant_id, eval_run_id) WHERE c.vendor_id = :vendor
                        ), judgments AS (
                            SELECT j.*, t.source, t.meta_code
                            FROM venfit.eval_judgment j JOIN candidate c USING (tenant_id, eval_candidate_id)
                            LEFT JOIN criteria t ON t.key = j.criterion_key WHERE j.is_final
                        ), evidences AS ( -- 내용을 저장하기 전의 평가는 참조만 남아 있다
                            SELECT j.eval_judgment_id, x.n, x.ref, e.source_kind, e.snapshot
                            FROM judgments j CROSS JOIN LATERAL unnest(j.evidence_ids) WITH ORDINALITY x (ref, n)
                            LEFT JOIN venfit.eval_evidence e ON e.tenant_id = j.tenant_id AND e.eval_candidate_id = j.eval_candidate_id AND e.evidence_ref = x.ref
                        ), used_items AS ( -- 자료를 고르는 규칙은 저장할 때(T-13)의 Evaluations.supported()와 같아야 한다
                            SELECT j.eval_judgment_id, i AS item
                            FROM judgments j JOIN evidences e USING (eval_judgment_id) CROSS JOIN LATERAL jsonb_array_elements(e.snapshot -> 'items') i
                            WHERE (i ->> 'code' = COALESCE(j.meta_code, j.criterion_key)
                                  -- metaCode가 없고 조건 키가 항목 코드가 아니거나, 미확인 판정의 근거에 그 항목이 없으면 전부 본다
                                  OR j.meta_code IS NULL AND (
                                      j.criterion_key <> ALL (:itemCodes) AND NOT EXISTS (SELECT 1 FROM evidences a
                                          WHERE a.eval_judgment_id = j.eval_judgment_id
                                            AND a.snapshot -> 'items' @> jsonb_build_array(jsonb_build_object('code', j.criterion_key)))
                                      OR j.verdict = 'UNKNOWN'
                                          AND NOT e.snapshot -> 'items' @> jsonb_build_array(jsonb_build_object('code', j.criterion_key))))
                              AND CASE WHEN (i ->> 'scopeKnown')::boolean
                                  THEN i ->> 'productModelRef' IS NOT DISTINCT FROM j.applies_to ->> 'productModelRef'
                                      AND i ->> 'siteRef' IS NOT DISTINCT FROM j.applies_to ->> 'siteRef'
                                  ELSE j.verdict = 'UNKNOWN' END
                        )
                        SELECT c.trade_snapshot::text AS trades, (jsonb_build_object(
                            'evalCandidateId', c.eval_candidate_id, 'bizStatus', c.biz_status,
                            'bizStatusAsOf', to_char(c.biz_status_as_of AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                            'erpTradingStatus', c.erp_trading_status,
                            'isRefreshing', EXISTS (SELECT 1 FROM venfit.vendor_refresh_lock k
                                                    WHERE k.tenant_id = :tenant AND k.vendor_id = :vendor AND k.is_updating AND k.lease_until > now()),
                            'itemMatch', (SELECT jsonb_build_object('internalName', item_name) FROM venfit.purchase_request_line WHERE purchase_request_line_id = :line)
                                || CASE WHEN jsonb_typeof(c.matched_item -> 'rawName') = 'string'
                                             AND c.matched_item ->> 'rawName' ~ '[^[:space:]]'
                                        THEN jsonb_strip_nulls(jsonb_build_object(
                                            'vendorRaw', c.matched_item -> 'rawName',
                                            'listingItemId', CASE WHEN jsonb_typeof(c.matched_item -> 'itemId') = 'number' THEN c.matched_item -> 'itemId' END,
                                            'termId', CASE WHEN jsonb_typeof(c.matched_item -> 'termId') = 'string' THEN c.matched_item -> 'termId' END))
                                        ELSE '{}'::jsonb END,
                            'specMatches', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'specName', s.name, 'requested', s.value,
                                -- 같은 규격의 값이 여럿이면 무엇으로 판정했는지 알 수 없어 고르지 않는다
                                'vendorValue', (SELECT jsonb_build_object('rawValue', min(v.spec ->> 'value')) FROM used_items u
                                                -- 공용 자료의 규격은 객체 하나, 조사로 저장한 규격(T-30)은 목록이다
                                                CROSS JOIN LATERAL jsonb_path_query(u.item, '$.value[*]') v (spec)
                                                WHERE u.eval_judgment_id = j.eval_judgment_id AND v.spec ->> 'name' = s.name
                                                HAVING count(DISTINCT v.spec ->> 'value') = 1),
                                'result', CASE j.verdict WHEN 'MET' THEN 'MATCH' WHEN 'UNMET' THEN 'MISMATCH' ELSE 'UNKNOWN' END,
                                'reviewRequired', COALESCE(j.verdict, 'UNKNOWN') = 'UNKNOWN'
                            ) ORDER BY s.n) FROM (SELECT *, COALESCE(value ->> 'specName', value ->> 'name') AS name FROM criteria
                                                  WHERE source = 'PR_EXTRA' AND meta_code = 'product_spec') s
                                LEFT JOIN judgments j ON j.criterion_key = s.key), '[]'::jsonb),
                            'judgments', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'criterionKey', j.criterion_key, 'criterionSource', j.source, 'verdict', j.verdict, 'reason', j.reason,
                                'evidences', COALESCE((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
                                    'evidenceId', e.ref, 'sourceUrl', e.snapshot -> 'sourceUrl', 'locator', e.snapshot -> 'locator',
                                    'capturedAt', to_char((e.snapshot ->> 'capturedAt')::timestamptz AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                                    'checkedAt', to_char((e.snapshot ->> 'checkedAt')::timestamptz AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                                    -- 발췌문은 고객사 자료만, 그 관측이 철회되지 않았을 때만 보여 준다. 관측이 없으면 확인할 수 없어 뺀다
                                    'snippet', CASE WHEN e.source_kind = 'CUSTOMER' AND (
                                        SELECT bool_and(m.revoked_at IS NULL) FROM venfit.vendor_meta m
                                        WHERE m.tenant_id = :tenant AND m.vendor_id = :vendor AND 'CUSTOMER:' || m.evidence_id = split_part(e.ref, '@', 1)
                                    ) THEN e.snapshot -> 'snippet' END
                                )) ORDER BY e.n) FROM evidences e WHERE e.eval_judgment_id = j.eval_judgment_id), '[]'::jsonb)
                            ) || jsonb_strip_nulls(jsonb_build_object(
                                'appliesTo', j.applies_to,
                                'validUntil', COALESCE(j.valid_until, (SELECT min((u.item ->> 'validUntil')::date) FROM used_items u WHERE u.eval_judgment_id = j.eval_judgment_id))
                            )) ORDER BY j.criterion_key) FROM judgments j), '[]'::jsonb),
                            'unknownItems', COALESCE((SELECT jsonb_agg(jsonb_build_object('criterionKey', key, 'reason', reason)
                                || jsonb_strip_nulls(jsonb_build_object('needed', meta_code)) ORDER BY key)
                                FROM (SELECT criterion_key AS key, unknown_reason AS reason, meta_code FROM judgments WHERE verdict = 'UNKNOWN'
                                      UNION ALL
                                      SELECT key, 'NOT_TRIED', meta_code FROM criteria WHERE key NOT IN (SELECT criterion_key FROM judgments)) x), '[]'::jsonb)
                        ) || jsonb_strip_nulls(jsonb_build_object( -- 지금의 판정과 추천 사유가 참조하는 근거 중 가장 나중에 저장된 것의 업체명
                            'vendorNameAtEvaluation', (SELECT e.snapshot ->> 'vendorName' FROM venfit.eval_evidence e
                                WHERE e.tenant_id = :tenant AND e.eval_candidate_id = c.eval_candidate_id
                                  AND (e.evidence_ref = ANY (c.reason_evidence_ids) OR e.evidence_ref IN (SELECT ref FROM evidences))
                                ORDER BY e.saved_at DESC, e.evidence_ref LIMIT 1)
                        )))::text AS result FROM candidate c
                        """)
                .param("tenant", access.tenantId())
                .param("line", lineId)
                .param("vendor", vendorId)
                .param("run", evalRunId)
                .param("itemCodes", Evaluations.ITEM_CODES.toArray(String[]::new))
                .query((rs, i) -> {
                    var result = (ObjectNode) json.readTree(rs.getString("result"));
                    result.set(
                            "pastVsRfq",
                            json.valueToTree(
                                    Map.of(
                                            "past",
                                            past(rs.getString("trades")),
                                            "toConfirmByRfq",
                                            TO_CONFIRM_BY_RFQ)));
                    return result;
                })
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 평가할 때 고정한 거래 실적. U-042의 records와 모양이 다르면 화면이 잘못 읽지 않게 비운다. */
    private List<Transaction> past(String snapshot) {
        if (snapshot == null) {
            return List.of();
        }
        JsonNode saved = json.readTree(snapshot);
        JsonNode records = saved.isArray() ? saved : saved.path("records");
        if (!records.isArray()) {
            return List.of();
        }
        try {
            Transaction[] past =
                    json.readerFor(Transaction[].class)
                            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                            .readValue(records);
            boolean complete =
                    Stream.of(past)
                            .allMatch(t ->
                                    t != null
                                            && Stream.of(
                                                            t.date(),
                                                            t.itemCode(),
                                                            t.itemName(),
                                                            t.qty(),
                                                            t.unitPrice(),
                                                            t.appliedAt())
                                                    .allMatch(Objects::nonNull));
            return complete ? List.of(past) : List.of();
        } catch (JacksonException e) {
            return List.of();
        }
    }
}
