package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RfqTargetChoiceTests extends RfqApiTest {

    private static final String PATH =
            "/api/v1/purchase-request-lines/" + LINE + "/rfq-target-choices";
    private static final String CANDIDATE = "10000000-0000-4000-8000-000000000031";

    @Test
    void createsDraftFromVdfDemoPurchaseRequest() {
        assertThat(value("SELECT erp_pr_no FROM venfit.purchase_request")).isEqualTo("0010001046");
        var selected = choose(1014, "SELECTED", CANDIDATE);
        assertThat(selected.status()).isEqualTo(200);
        String rfqVendorId = selected.data().path("rfqVendorId").asString();
        assertThat(rfqVendorId).isNotBlank();
        assertThat(selected.data().path("selectedVendorIds").toString()).isEqualTo("[1014]");
        assertThat(value("SELECT eval_candidate_id FROM venfit.rfq_vendor")).isEqualTo(CANDIDATE);

        var removed = choose(1014, "REMOVED", CANDIDATE);
        assertThat(removed.status()).isEqualTo(200);
        assertThat(removed.data().path("rfqVendorId").asString()).isEqualTo(rfqVendorId);
        assertThat(removed.data().path("selectedVendorIds").size()).isZero();
        assertThat(choose(1014, "SELECTED", CANDIDATE).data()).isEqualTo(selected.data());

        String other = "10000000-0000-4000-8000-000000000032";
        assertThat(choose(1001, "SELECTED", other).status()).isEqualTo(200);
        assertThat(choose(1001, "REMOVED", other).data().path("selectedVendorIds").toString())
                .isEqualTo("[1014]");
        assertThat(write(RfqRequestTests.PATH, key(), rfqBody(1014L, 1001L)).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        var requested = write(RfqRequestTests.PATH, key(), rfqBody(1014L));
        assertThat(requested.status()).isEqualTo(202);
        assertThat(requested.data().path("rfqVendorIds").get(0).asString()).isEqualTo(rfqVendorId);
        assertThat(requested.data().path("taskRunId").asString()).isNotBlank();
        assertThat(count("work_record WHERE kind = 'RFQ_TARGET_CONFIRMED'")).isEqualTo(1);

        var draft =
                write(
                        "/tools/v1/mail-drafts",
                        null,
                        Map.of(
                                "kind",
                                "RFQ_MAIL",
                                "rfqVendorId",
                                rfqVendorId,
                                "subject",
                                "글라스 리프트 핀 견적요청",
                                "body",
                                BODY,
                                "attachments",
                                List.of()));
        assertThat(draft.status()).isEqualTo(200);
        assertThat(draft.data().path("draftId").asString()).isNotBlank();
        assertThat(draft.data().path("versionNo").asInt()).isEqualTo(1);
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'DRAFT_APPROVAL_WAIT' AND recipient = 'sales@v14.example'"))
                .isEqualTo(1);
        assertThat(count("draft")).isEqualTo(1);
        assertThat(ADAPTER.sent).isEmpty();
    }

    @Test
    void rejectsUnauthorizedAndUnshownCandidates() {
        login("P20101", Role.REQUESTER);
        assertThat(choose(1014, "SELECTED", CANDIDATE).status()).isEqualTo(403);
        login("P99999", Role.BUYER);
        assertThat(choose(1014, "SELECTED", CANDIDATE).status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        assertThat(choose(1001, "SELECTED", CANDIDATE).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET shown_round = NULL WHERE eval_candidate_id = ?::uuid")
                .param(CANDIDATE)
                .update();
        assertThat(choose(1014, "SELECTED", CANDIDATE).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(choose(1014, "OTHER", CANDIDATE).status()).isEqualTo(422);
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        assertThat(choose(1014, "SELECTED", CANDIDATE).code()).isEqualTo("LINE_CLOSED");
        assertThat(count("rfq_vendor")).isZero();
    }

    @Test
    void requiresFallbackReviewAndRejectsSentVendorChanges() {
        jdbc.sql(
                        """
                        WITH recommendation AS (
                            INSERT INTO venfit.task_run (tenant_id, purchase_request_line_id, event_id, start_kind, task, status, payload)
                            SELECT tenant_id, purchase_request_line_id, 'test', 'ERP_EVENT', 'VENDOR_RECOMMEND', 'DONE',
                                   jsonb_build_object('evalRunId', eval_run_id)
                            FROM venfit.eval_run
                            RETURNING task_run_id, tenant_id
                        )
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier,
                            model_policy_version, region, is_fallback_model, prompt_version, input_hash, status, estimated_cost_usd)
                        SELECT tenant_id, task_run_id, 'vendor_rank', 'test', 'test', 'MID', 1, 'test', true, 'test', 'test', 'PASS', 0
                        FROM recommendation
                        """)
                .update();
        assertThat(choose(1014, "SELECTED", CANDIDATE).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
        assertThat(count("rfq_vendor")).isZero();
        jdbc.sql("UPDATE venfit.eval_run SET fallback_ack_at = now(), fallback_ack_by = 'P20101'")
                .update();
        assertThat(choose(1014, "SELECTED", CANDIDATE).status()).isEqualTo(200);

        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT', sent_at = now()").update();
        assertThat(choose(1014, "REMOVED", CANDIDATE).code()).isEqualTo("RFQ_ALREADY_SENT");
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT'")).isEqualTo(1);
    }

    private Reply choose(long vendorId, String action, String candidateId) {
        return write(
                PATH,
                null,
                Map.of("vendorId", vendorId, "action", action, "evalCandidateId", candidateId));
    }
}
