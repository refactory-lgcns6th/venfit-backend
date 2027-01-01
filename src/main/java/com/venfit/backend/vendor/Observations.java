package com.venfit.backend.vendor;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.NulChars;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

/** T-30. 수집 결과와 검증한 고객사 근거를 함께 저장한다. */
@Service
class Observations {

    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;
    private final Documents documents;
    private final Evaluations evaluations;
    private final WorkRecords workRecords;
    private final MetadataCollections collections;

    Observations(
            JdbcClient jdbc,
            Access access,
            JsonMapper json,
            Documents documents,
            Evaluations evaluations,
            WorkRecords workRecords,
            MetadataCollections collections) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.documents = documents;
        this.evaluations = evaluations;
        this.workRecords = workRecords;
        this.collections = collections;
    }

    enum Result {
        FOUND,
        UNRESOLVED
    }

    enum UnresolvedReason {
        NOT_TRIED,
        NO_RESULT,
        ACCESS_BLOCKED,
        AMBIGUOUS,
        SEARCH_ERROR,
        CONFLICT,
        LIMIT_REACHED
    }

    record Observation(
            UUID evalRunId,
            Integer callNo,
            String metaCode,
            @JsonInclude(JsonInclude.Include.NON_NULL)
                    @JsonDeserialize(using = MetaVersionDeserializer.class)
                    Integer metaVersion,
            String productModelRef,
            String siteRef,
            LocalDate validUntil,
            Result result,
            JsonNode value,
            LocalDate referenceDate,
            String sourceUrl,
            String storageRef,
            String snippet,
            UnresolvedReason unresolvedReason) {}

    static final class MetaVersionDeserializer extends ValueDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() == JsonToken.VALUE_NUMBER_INT) {
                var version = parser.getBigIntegerValue();
                return version.bitLength() <= 31 ? version.intValue() : 0;
            }
            // 잘못된 형식도 validate에서 metaVersion 입력 오류로 처리한다.
            parser.skipChildren();
            return 0;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Saved(UUID vendorMetaId, UUID evidenceId) {}

    private record Target(UUID id, String status) {}

    private record Recorded(String hash, String result) {}

    @Transactional
    Saved save(ToolRun run, UUID lineId, long vendorId, String key, Observation observation) {
        if (observation.evalRunId() == null) {
            throw invalid("evalRunId");
        }
        // 업무 기록의 품목행 참조가 T-10의 품목행·평가 잠금 순서와 충돌하지 않게 한다.
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_line_id = ? FOR KEY SHARE")
                .params(access.tenantId(), lineId)
                .query(Integer.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
        evaluations.lock(run, lineId, observation.evalRunId());
        String requestKey = RfqLines.key(key);
        // PostgreSQL의 글자와 jsonb에는 NUL을 넣을 수 없다
        if (NulChars.in(json.valueToTree(observation))) {
            throw invalid("observation");
        }
        String body = json.writeValueAsString(observation);
        String canonical =
                jdbc.sql(
                                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0)), ?::jsonb::text AS body")
                        .params(access.tenantId() + "/observation/" + requestKey, body)
                        .query((rs, row) -> rs.getString("body"))
                        .single();
        String hash = Hashes.sha256((vendorId + "\n" + canonical).getBytes(StandardCharsets.UTF_8));
        var previous =
                jdbc.sql(
                                """
                                SELECT detail ->> 'payload_hash' AS hash, detail ->> 'result' AS result
                                FROM venfit.work_record
                                WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'EVAL_COLLECT_ITEM'
                                  AND detail ->> 'idempotency_key' = ?
                                """)
                        .params(access.tenantId(), requestKey)
                        .query(Recorded.class)
                        .optional();
        if (previous.isPresent()) {
            Recorded first = previous.get();
            if (!first.hash().equals(hash)) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용을 보냈습니다.");
            }
            return json.readValue(first.result(), Saved.class);
        }

        validate(observation);
        Target target = target(lineId, vendorId, observation);
        if (!Set.of("QUEUED", "UPDATING").contains(target.status())) {
            throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "저장할 수 있는 수집 항목이 아닙니다.");
        }
        Saved result =
                observation.result() == Result.FOUND
                        ? found(vendorId, observation)
                        : new Saved(null, null);
        String status = observation.result().name();
        jdbc.sql(
                        """
                        UPDATE venfit.eval_collect_item
                        SET status = ?, unresolved_reason = ?, vendor_meta_id = ?, updated_at = now()
                        WHERE tenant_id = ? AND eval_collect_item_id = ?
                        """)
                .params(
                        status,
                        observation.result() == Result.UNRESOLVED
                                ? observation.unresolvedReason().name()
                                : null,
                        result.vendorMetaId(),
                        access.tenantId(),
                        target.id())
                .update();
        workRecords.add(
                "STATUS_CHANGED",
                "TOOL",
                run.actor(),
                lineId,
                "EVAL_COLLECT_ITEM",
                target.id(),
                target.status(),
                status,
                Map.of("idempotency_key", requestKey, "payload_hash", hash, "result", result));
        collections.release(observation.evalRunId(), observation.callNo(), vendorId);
        return result;
    }

    private Target target(UUID lineId, long vendorId, Observation observation) {
        var scope = new CollectScope(observation.productModelRef(), observation.siteRef());
        List<Target> matches =
                jdbc.sql(
                                """
                                SELECT i.eval_collect_item_id AS id, i.status
                                FROM venfit.eval_collect_item i
                                JOIN venfit.collection_call c USING (tenant_id, eval_run_id, call_no)
                                WHERE i.tenant_id = :tenant AND c.purchase_request_line_id = :line AND i.eval_run_id = :eval
                                  AND i.call_no = :call AND i.vendor_id = :vendor AND i.meta_code = :code
                                  AND i.status <> 'LOCK_WAITING'
                                  AND %s IS NOT DISTINCT FROM %s
                                FOR UPDATE OF i
                                """
                                        .formatted(
                                                CollectScope.comparable("i.subject_ref"),
                                                CollectScope.comparable(":subject::text")))
                        .param("tenant", access.tenantId())
                        .param("line", lineId)
                        .param("eval", observation.evalRunId())
                        .param("call", observation.callNo())
                        .param("vendor", vendorId)
                        .param("code", observation.metaCode())
                        .param("subject", scope.subjectRef())
                        .query(Target.class)
                        .list();
        if (matches.size() != 1) {
            throw RfqLines.notFound();
        }
        return matches.getFirst();
    }

    private Saved found(long vendorId, Observation observation) {
        var doc =
                documents.requireWebExcerpt(
                        observation.sourceUrl(), observation.storageRef(), observation.snippet());
        if (observation.value() == null || observation.value().isNull()) {
            throw invalid("value");
        }
        UUID evidence =
                jdbc.sql(
                                """
                                INSERT INTO venfit.local_evidence
                                  (tenant_id, raw_doc_id, source_url, storage_ref, snippet, reference_date, checked_at)
                                VALUES (?, ?, ?, ?, ?, ?, now()) RETURNING evidence_id
                                """)
                        .params(
                                access.tenantId(),
                                doc.rawDocId(),
                                doc.sourceUrl(),
                                observation.storageRef(),
                                observation.snippet(),
                                observation.referenceDate())
                        .query(UUID.class)
                        .single();
        UUID meta =
                jdbc.sql(
                                """
                                INSERT INTO venfit.vendor_meta
                                  (tenant_id, vendor_id, meta_code, meta_version, collection_origin, value, product_model_ref, site_ref, valid_until, evidence_id)
                                VALUES (?, ?, ?, ?, 'CUSTOMER', ?::jsonb, ?, ?, ?, ?) RETURNING vendor_meta_id
                                """)
                        .params(
                                access.tenantId(),
                                vendorId,
                                observation.metaCode(),
                                observation.metaVersion(),
                                json.writeValueAsString(observation.value()),
                                observation.productModelRef(),
                                observation.siteRef(),
                                observation.validUntil(),
                                evidence)
                        .query(UUID.class)
                        .single();
        return new Saved(meta, evidence);
    }

    private static void validate(Observation observation) {
        if (observation.callNo() == null || observation.callNo() < 1 || observation.callNo() > 3) {
            throw invalid("callNo");
        }
        String code = observation.metaCode();
        if (code == null || code.isBlank() || code.equals("business_status")) {
            throw invalid("metaCode");
        }
        if (observation.productModelRef() != null
                && !VendorFacts.validRef(observation.productModelRef(), VendorFacts.MODEL_REF)) {
            throw invalid("productModelRef");
        }
        if (observation.siteRef() != null
                && !VendorFacts.validRef(observation.siteRef(), VendorFacts.SITE_REF)) {
            throw invalid("siteRef");
        }
        if (observation.result() == null) {
            throw invalid("result");
        }
        if (observation.metaVersion() == null
                ? observation.result() == Result.FOUND
                : observation.metaVersion() <= 0) {
            throw invalid("metaVersion");
        }
        if (observation.result() == Result.UNRESOLVED && observation.unresolvedReason() == null) {
            throw invalid("unresolvedReason");
        }
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "수집 결과 입력을 확인해 주세요.", List.of(field));
    }
}
