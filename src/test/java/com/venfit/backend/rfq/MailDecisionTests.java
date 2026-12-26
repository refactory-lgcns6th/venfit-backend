package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** U-055, U-056 */
class MailDecisionTests extends RfqApiTest {

    static final String SECRET = "단가가 비싸 보류";

    @Test
    void rejectedDraftMustBeReviewedAgain() {
        Draft draft = draft();
        assertThat(reject(draft, " ").code()).isEqualTo("REASON_REQUIRED");
        assertThat(write(path(draft, "reject"), null, Map.of()).code())
                .isEqualTo("REASON_REQUIRED");
        var first = reject(draft, SECRET);
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.data().path("decision").asString()).isEqualTo("REJECTED");
        assertThat(reject(draft, "또 거절").data()).isEqualTo(first.data());
        assertThat(
                        count(
                                "approval WHERE decision = 'REJECTED' AND effect_status = 'VOID' AND note = '"
                                        + SECRET
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("work_record WHERE detail::text LIKE '%비싸%'")).isZero();
        assertThat(status()).isEqualTo("WRITING");
        assertThat(approve(draft, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(ADAPTER.sends()).isEmpty();

        // 내용을 그대로 두고 저장하면 새 판 없이 승인 대기로 돌아가고, 다시 거절하면 새 거절이다.
        var same =
                call(
                        patch("/api/v1/mail-drafts/" + draft.draftId())
                                .header("If-Match", draft.hash())
                                .contentType("application/json")
                                .content("{}"));
        assertThat(same.data().path("versionNo").asInt()).isEqualTo(1);
        assertThat(status()).isEqualTo("APPROVAL_WAIT");
        assertThat(reject(draft, "다시").data()).isNotEqualTo(first.data());

        Draft next = draft(draft.rfqVendorId(), "새 제목");
        assertThat(next.draftId()).isEqualTo(draft.draftId());
        assertThat(next.versionNo()).isEqualTo(2);
        assertThat(approve(next, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(reject(next, "늦은 거절").code()).isEqualTo("ALREADY_SENT");
    }

    @Test
    void onlyTheBuyerDecides() {
        Draft draft = draft();
        ADAPTER.send = "FAILED";
        String approval = approval(draft);
        login("P99999", Role.BUYER);
        assertThat(reject(draft, SECRET).status()).isEqualTo(404);
        assertThat(revoke(approval).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(reject(draft, SECRET).code()).isEqualTo("FORBIDDEN");
        assertThat(revoke(approval).code()).isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        assertThat(
                        write(
                                        "/api/v1/mail-approvals/" + approval + "/revoke",
                                        null,
                                        Map.of("reason", ""))
                                .code())
                .isEqualTo("REASON_REQUIRED");
        assertThat(revoke(reject(draft, SECRET).data().path("approvalId").asString()).status())
                .isEqualTo(404);
        assertThat(count("approval WHERE decision = 'WITHDRAWN'")).isZero();
    }

    @Test
    void unsentApprovalIsWithdrawnOnce() {
        Draft draft = draft();
        jdbc.sql(
                        """
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                        SELECT tenant_id, draft_version_id, 'APPROVED', 'VALID', payload_hash, 'P20101', now() FROM venfit.draft_version\
                        """)
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'EXECUTING'").update();
        String approval = value("SELECT approval_id FROM venfit.approval");
        var replies =
                Stream.of(1, 2)
                        .map(i -> CompletableFuture.supplyAsync(() -> revoke(approval)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies)
                .allMatch(r ->
                        r.status() == 200
                                && r.data().path("decision").asString().equals("WITHDRAWN"));
        assertThat(replies.get(0).data()).isEqualTo(replies.get(1).data());
        assertThat(
                        count(
                                "approval WHERE decision = 'WITHDRAWN' AND effect_status = 'VOID' AND prev_approval_id = '"
                                        + approval
                                        + "' AND note = '"
                                        + SECRET
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("approval WHERE effect_status = 'VALID'")).isZero();
        assertThat(status()).isEqualTo("APPROVAL_WAIT");
        assertThat(count("work_record WHERE target_type = 'APPROVAL' AND kind = 'STATUS_CHANGED'"))
                .isEqualTo(1);
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void withdrawingAFailedApprovalKeepsTheLaterOne() {
        Draft draft = draft();
        ADAPTER.send = "FAILED";
        String failed = approval(draft);
        ADAPTER.send = "UNKNOWN";
        approval(draft);
        assertThat(revoke(failed).status()).isEqualTo(200);
        assertThat(status()).isEqualTo("EXECUTING");
        assertThat(count("approval WHERE effect_status = 'VALID'")).isEqualTo(1);
    }

    @Test
    void sentMailIsNotWithdrawn() {
        String approval = approval(draft());
        assertThat(revoke(approval).code()).isEqualTo("ALREADY_SENT");
        assertThat(count("approval")).isEqualTo(1);
        assertThat(count("work_record WHERE detail ->> 'revoke_requested' = 'true'")).isZero();
    }

    @Test
    void revokeRequestStopsTheMailThatMayNotHaveLeft() {
        ADAPTER.send = "LOST";
        String approval = approval(draft());
        assertThat(revoke(approval).code()).isEqualTo("ALREADY_SENT");
        assertThat(revoke(approval).code()).isEqualTo("ALREADY_SENT");
        assertThat(
                        count(
                                "work_record WHERE target_id = '"
                                        + approval
                                        + "' AND detail ->> 'revoke_requested' = 'true'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "approval WHERE decision = 'APPROVED' AND effect_status = 'VALID' AND note = '"
                                        + SECRET
                                        + "'"))
                .isEqualTo(1);
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution()).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(ADAPTER.sent).isEmpty();
    }

    @Test
    void revokeRequestedMailIsStillLookedUp() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String approval = approval(draft());
        // ERP를 확인하는 사이에 철회를 요청해도 보내지 않는다.
        ADAPTER.duringPr = () -> revoke(approval);
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution()).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        ADAPTER.duringPr = null;
        ADAPTER.result = "SENT";
        assertThat(reconcile(execution()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sent).hasSize(1);
    }

    private String approval(Draft draft) {
        return approve(draft, key()).data().path("approvalId").asString();
    }

    private Reply reject(Draft draft, String reason) {
        return write(path(draft, "reject"), null, Map.of("reason", reason));
    }

    private Reply revoke(String approvalId) {
        return write(
                "/api/v1/mail-approvals/" + approvalId + "/revoke", null, Map.of("reason", SECRET));
    }

    private static String path(Draft draft, String action) {
        return "/api/v1/mail-drafts/" + draft.draftId() + "/" + action;
    }

    private String status() {
        return value("SELECT status FROM venfit.draft");
    }

    private String execution() {
        return value("SELECT execution_id FROM venfit.execution");
    }
}
