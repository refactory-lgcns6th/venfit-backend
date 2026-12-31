package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.rfq.RfqApiTest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

/** 견적요청을 보내고 세 업체의 유효 견적을 받은 상태에서 시작한다. */
abstract class NegotiationApiTest extends RfqApiTest {

    static final String LINES = "/api/v1/purchase-request-lines/" + LINE;

    /** 유니진공 196000, 한결세라믹 208000, 진공그립텍 202000 */
    List<String> vendors;

    String vendor;

    @BeforeEach
    void receiveQuotes() {
        vendors = request(1014L, 1001L, 1016L);
        vendors.forEach(v -> approve(draft(v, "견적 요청"), key()));
        vendor = vendors.getFirst();
        quote(vendor, 196000, 10);
        quote(vendors.get(1), 208000, 14);
        quote(vendors.get(2), 202000, 12);
        ADAPTER.calls.clear();
    }

    /** U-072 */
    String compare() {
        return write(LINES + "/comparisons", null, Map.of())
                .data()
                .path("quoteComparisonId")
                .asString();
    }

    String status(String rfqVendorId) {
        return value(
                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = '" + rfqVendorId + "'");
    }

    String draftStatus(String kind) {
        return value(
                "SELECT status FROM venfit.draft WHERE kind = '"
                        + kind
                        + "' ORDER BY created_at DESC LIMIT 1");
    }

    /** U-075 */
    Reply negotiate(String key, String comparison, String... rfqVendorIds) {
        return write(
                LINES + "/negotiation-targets",
                key,
                Map.of("rfqVendorIds", List.of(rfqVendorIds), "quoteComparisonId", comparison));
    }

    /** T-18 */
    Reply propose(String comparison, Object amount, Integer leadDays) {
        var body =
                new HashMap<String, Object>(
                        Map.of("quoteComparisonId", comparison, "basis", List.of()));
        body.put("targetAmount", amount);
        body.put("targetLeadDays", leadDays);
        return write("/tools/v1/rfq-vendors/" + vendor + "/negotiation-targets", null, body);
    }

    /** U-076 */
    Reply edit(String baseDraftVersionId, Map<String, Object> values) {
        var body = new HashMap<>(values);
        body.put("baseDraftVersionId", baseDraftVersionId);
        return write("/api/v1/rfq-vendors/" + vendor + "/negotiation-targets", null, body);
    }

    /** U-077 */
    Reply approveTarget(String draftVersionId, String key) {
        return write("/api/v1/negotiation-targets/" + draftVersionId + "/approve", key, Map.of());
    }

    /** U-136의 최신 판부터 */
    List<JsonNode> versions() {
        return read("/api/v1/rfq-vendors/" + vendor + "/negotiation-targets")
                .data()
                .path("versions")
                .valueStream()
                .toList();
    }

    static String id(Reply reply) {
        return reply.data().path("draftVersionId").asString();
    }

    /** 판에 대체 모델 호출을 연결한다. */
    void fallback(String draftVersionId) {
        jdbc.sql(
                        """
                        WITH u AS (
                            INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, is_fallback_model, prompt_version,
                                input_hash, status, estimated_cost_usd)
                            SELECT tenant_id, task_run_id, 'nego_target', '협상', 'fallback', 'MID', 1, 'local', true, '1', 'x', 'PASS', 0 FROM venfit.task_run LIMIT 1 RETURNING llm_usage_id)
                        UPDATE venfit.draft_version SET llm_usage_id = u.llm_usage_id FROM u WHERE draft_version_id = ?::uuid\
                        """)
                .param(draftVersionId)
                .update();
    }

    Reply acknowledge(String draftVersionId, String hash) {
        return write(
                "/api/v1/draft-versions/" + draftVersionId + "/fallback-review/acknowledge",
                null,
                Map.of("payloadHash", hash));
    }

    /** 목표를 승인하고 U-078까지 한다. 승인한 목표 판의 ID를 돌려준다. */
    String target(int amount) {
        negotiate(key(), compare(), vendor);
        String target =
                id(
                        edit(
                                versions().getFirst().path("draftVersionId").asString(),
                                Map.of("targetAmount", amount, "targetLeadDays", 7)));
        approveTarget(target, key());
        assertThat(requestMail(target, key()).status()).isEqualTo(202);
        return target;
    }

    /** U-078 */
    Reply requestMail(String targetVersionId, String key) {
        return write("/api/v1/negotiation-targets/" + targetVersionId + "/drafts", key, Map.of());
    }

    /** T-14 */
    Reply writeMail(String targetVersionId, String body) {
        return writeMail(targetVersionId, "납기 문의", body);
    }

    Reply writeMail(String targetVersionId, String subject, String body) {
        return write(
                "/tools/v1/mail-drafts",
                null,
                Map.of(
                        "kind",
                        "NEGOTIATION_MAIL",
                        "rfqVendorId",
                        vendor,
                        "basisDraftVersionId",
                        targetVersionId,
                        "subject",
                        subject,
                        "body",
                        body));
    }

    Draft mail(Reply written) {
        return new Draft(
                vendor,
                written.data().path("draftId").asString(),
                written.data().path("versionNo").asInt(),
                written.data().path("payloadHash").asString());
    }

    /** U-052 */
    JsonNode shown(Draft draft) {
        return read("/api/v1/mail-drafts/" + draft.draftId()).data();
    }
}
