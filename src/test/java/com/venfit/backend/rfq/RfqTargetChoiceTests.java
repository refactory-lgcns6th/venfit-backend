package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RfqTargetChoiceTests extends RfqApiTest {

    private static final String PATH =
            "/api/v1/purchase-request-lines/" + LINE + "/rfq-target-choices";
    private static final String ACK =
            "/api/v1/eval-runs/10000000-0000-4000-8000-000000000021/fallback-review/acknowledge";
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
        var acked = write(ACK, null, Map.of());
        assertThat(acked.status()).isEqualTo(200);
        assertThat(acked.data().path("evalRunId").asString())
                .isEqualTo("10000000-0000-4000-8000-000000000021");
        assertThat(acked.data().path("fallbackAckBy").asString()).isEqualTo("P20101");
        assertThat(
                        read("/api/v1/purchase-request-lines/" + LINE + "/recommendation")
                                .data()
                                .path("runs")
                                .get(0)
                                .path("fallbackAckAt")
                                .isString())
                .isTrue();
        assertThat(choose(1014, "SELECTED", CANDIDATE).status()).isEqualTo(200);

        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT', sent_at = now()").update();
        assertThat(choose(1014, "REMOVED", CANDIDATE).code()).isEqualTo("RFQ_ALREADY_SENT");
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT'")).isEqualTo(1);
    }

    @Test
    void acknowledgesOnlyAFinishedRecommendationOfTheBuyerAndKeepsTheFirstRecord() {
        login("P99999", Role.BUYER);
        assertThat(write(ACK, null, Map.of()).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(write(ACK, null, Map.of()).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.eval_run SET status = 'RANKING'").update();
        assertThat(write(ACK, null, Map.of()).status()).isEqualTo(404);
        assertThat(count("eval_run WHERE fallback_ack_at IS NOT NULL")).isZero();

        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE'").update();
        var first = write(ACK, null, Map.of());
        assertThat(first.status()).isEqualTo(200);
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20102'").update();
        login("P20102", Role.BUYER);
        assertThat(write(ACK, null, Map.of()).data()).isEqualTo(first.data());
    }

    /** 다시 고른 업체는 U-050 확정을 새로 받아야 초안을 쓸 수 있다. */
    @Test
    void releasesDraftedVendorAndClosesItsDraft() {
        choose(1014, "SELECTED", CANDIDATE);
        Draft old = draft(confirm(), "견적 요청");

        assertThat(choose(1014, "REMOVED", CANDIDATE).status()).isEqualTo(200);
        assertThat(count("rfq_vendor WHERE status = 'REMOVED'")).isEqualTo(1);
        assertThat(count("draft WHERE status = 'CLOSED'")).isEqualTo(1);
        assertThat(approve(old, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(tool("RFQ_MAIL", old.rfqVendorId()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");

        assertThat(choose(1014, "SELECTED", CANDIDATE).status()).isEqualTo(200);
        assertThat(tool("RFQ_MAIL", old.rfqVendorId()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        Draft renewed = draft(confirm(), "견적 요청");
        assertThat(renewed.draftId()).isNotEqualTo(old.draftId());
        assertThat(approve(old, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(approve(renewed, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    /** 재추천 결과에 없는 업체는 화면이 추천 결과의 번호를 모르므로 업체 번호만으로 해제한다. */
    @Test
    void releasesVendorThatIsNoLongerRecommended() {
        choose(1014, "SELECTED", CANDIDATE);
        jdbc.sql("UPDATE venfit.eval_candidate SET status = 'EXCLUDED', shown_round = NULL")
                .update();
        var released = write(PATH, null, Map.of("vendorId", 1014, "action", "REMOVED"));
        assertThat(released.status()).isEqualTo(200);
        assertThat(released.data().path("selectedVendorIds").size()).isZero();
        assertThat(count("rfq_vendor WHERE status = 'REMOVED'")).isEqualTo(1);
        assertThat(choose(1014, "REMOVED", UUID.randomUUID().toString()).status()).isEqualTo(200);

        var missing = write(PATH, null, Map.of("vendorId", 1014, "action", "SELECTED"));
        assertThat(missing.status()).isEqualTo(422);
        assertThat(missing.code()).isEqualTo("VALIDATION_FAILED");
        login("P99999", Role.BUYER);
        assertThat(write(PATH, null, Map.of("vendorId", 1014, "action", "REMOVED")).status())
                .isEqualTo(404);
    }

    @Test
    void selectingDraftedVendorAgainKeepsItsDraft() {
        choose(1014, "SELECTED", CANDIDATE);
        Draft draft = draft(confirm(), "견적 요청");
        var again = choose(1014, "SELECTED", CANDIDATE);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.data().path("rfqVendorId").asString()).isEqualTo(draft.rfqVendorId());
        assertThat(again.data().path("selectedVendorIds").toString()).isEqualTo("[]");
        var added = choose(1001, "SELECTED", "10000000-0000-4000-8000-000000000032");
        assertThat(added.data().path("selectedVendorIds").toString()).isEqualTo("[1001]");
        assertThat(write(RfqRequestTests.PATH, key(), rfqBody(1001L)).status()).isEqualTo(202);
        assertThat(count("rfq_vendor WHERE status = 'DRAFT_APPROVAL_WAIT'")).isEqualTo(1);
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void vendorWithUnknownSendResultCannotBeReleased() {
        choose(1014, "SELECTED", CANDIDATE);
        Draft draft = draft(confirm(), "견적 요청");
        ADAPTER.send = "UNKNOWN";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(choose(1014, "REMOVED", CANDIDATE).code()).isEqualTo("RFQ_ALREADY_SENT");
        assertThat(count("rfq_vendor WHERE status = 'SEND_RESULT_WAIT'")).isEqualTo(1);
        assertThat(count("draft WHERE status = 'CLOSED'")).isZero();
    }

    private String confirm() {
        return write(RfqRequestTests.PATH, key(), rfqBody(1014L))
                .data()
                .path("rfqVendorIds")
                .get(0)
                .asString();
    }

    private Reply choose(long vendorId, String action, String candidateId) {
        return write(
                PATH,
                null,
                Map.of("vendorId", vendorId, "action", action, "evalCandidateId", candidateId));
    }
}
