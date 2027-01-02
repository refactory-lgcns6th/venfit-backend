package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.purchase.PrDeletions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** E-02. ERP에서 삭제된 품목행의 업무 종료 */
class PrDeletionTests extends RfqApiTest {

    private static final String OTHER = "10000000-0000-4000-8000-000000000012";

    @Autowired PrDeletions deletions;
    @Autowired TransactionTemplate tx;

    /** 첫 품목행: 유니진공(1014)에 보냈고 한결세라믹(1001)은 초안만 있다. */
    List<String> vendors;

    Draft unsent;
    Draft other;

    @BeforeEach
    void twoLines() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code,
                                requested_qty, requested_uom, line_status, erp_line_ref)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code, requested_qty, requested_uom, line_status, '00002'
                        FROM venfit.purchase_request_line\
                        """)
                .param(OTHER)
                .update();
        vendors = request(1014L, 1001L);
        approve(draft(vendors.get(0), "견적 요청"), key());
        unsent = draft(vendors.get(1), "견적 요청");
        targets.select(UUID.fromString(OTHER), 1014, null, "P20101");
        toolLine = OTHER;
        other =
                draft(
                        write(
                                        "/api/v1/purchase-request-lines/" + OTHER + "/rfqs",
                                        key(),
                                        rfqBody(1014L))
                                .data()
                                .path("rfqVendorIds")
                                .get(0)
                                .asString(),
                        "견적 요청");
        toolLine = LINE;
        ADAPTER.calls.clear();
    }

    @Test
    void closesOnlyTheDeletedLineOnce() {
        transfer("APPROVAL_WAIT", "VALID");
        ADAPTER.pr = "DELETED";
        deletions.run();
        deletions.run();

        assertThat(line(LINE)).isEqualTo("LINE_DELETED");
        assertThat(line(OTHER)).isEqualTo("null");
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("REGISTERED");
        assertThat(
                        count(
                                "rfq WHERE status = 'ENDED' AND purchase_request_line_id = '"
                                        + LINE
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("rfq WHERE status = 'OPEN'")).isEqualTo(1);
        assertThat(vendor(vendors.get(0))).isEqualTo("ENDED");
        assertThat(vendor(vendors.get(1))).isEqualTo("ENDED");
        assertThat(vendor(other.rfqVendorId())).isNotEqualTo("ENDED");
        assertThat(draftStatus(unsent)).isEqualTo("CLOSED");
        assertThat(count("draft WHERE kind = 'ERP_TRANSFER' AND status = 'CLOSED'")).isEqualTo(1);
        assertThat(count("approval WHERE effect_status = 'EXPIRED'")).isEqualTo(1);
        assertThat(openApprovals()).isZero();
        assertThat(
                        count(
                                "work_record WHERE target_type = 'PURCHASE_REQUEST_LINE' AND to_status = 'LINE_DELETED'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "notification WHERE kind = 'PR_DELETED' AND recipient_emp_no = 'P20101' AND target_ref ->> 'eventScope' = 'LINE' AND target_ref -> 'purchaseRequestLineIds' ->> 0 = '"
                                        + LINE
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("notification")).isEqualTo(1);

        // 끝난 품목행은 막히고, 다른 품목행은 그대로 보낸다.
        assertThat(approve(unsent, key()).code()).isEqualTo("LINE_CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();
        ADAPTER.pr = "APPROVED";
        assertThat(approve(other, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    /** 닫힌 초안을 승인하면 메일 종류와 관계없이 품목행이 끝났다고 알린다. */
    @ParameterizedTest
    @ValueSource(strings = {"REMINDER_MAIL", "REINQUIRY_MAIL", "NEGOTIATION_MAIL"})
    void approvingAClosedDraftSaysTheLineIsClosed(String kind) {
        jdbc.sql("UPDATE venfit.draft SET kind = ? WHERE draft_id = ?::uuid")
                .params(kind, unsent.draftId())
                .update();
        ADAPTER.pr = "DELETED";
        deletions.run();
        assertThat(draftStatus(unsent)).isEqualTo("CLOSED");
        assertThat(approve(unsent, key()).code()).isEqualTo("LINE_CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    /** 먼저 닫힌 품목행은 ERP 응답에 남아 있을 수도, 빠질 수도 있다. */
    @ParameterizedTest
    @ValueSource(strings = {"ALL_DELETED", "ONLY_SECOND_DELETED"})
    void lastDeletedLineEndsTheWholeRequest(String answer) {
        // 등록 전 초안에서 지운 행은 ERP에 없다
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status, closed_at, closed_reason)
                        SELECT tenant_id, purchase_request_id, 9, 'x', 'NEEDS_ANSWER', now(), 'LINE_DELETED' FROM venfit.purchase_request\
                        """)
                .update();
        ADAPTER.pr = "DELETED";
        deletions.run();
        ADAPTER.pr = answer;
        deletions.run();
        deletions.run();
        assertThat(line(LINE)).isEqualTo("LINE_DELETED");
        assertThat(line(OTHER)).isEqualTo("PR_DELETED");
        assertThat(count("purchase_request WHERE status = 'DELETED' AND deleted_at IS NOT NULL"))
                .isEqualTo(1);
        assertThat(draftStatus(other)).isEqualTo("CLOSED");
        assertThat(count("notification WHERE target_ref ->> 'eventScope' = 'PR'")).isEqualTo(1);
        assertThat(count("notification")).isEqualTo(2);
    }

    /** 응답에 없는 품목행은 삭제가 아니다. */
    @Test
    void missingLineIsNotDeleted() {
        ADAPTER.pr = "ONLY_FIRST_DELETED";
        deletions.run();
        assertThat(line(LINE)).isEqualTo("LINE_DELETED");
        assertThat(line(OTHER)).isEqualTo("null");
        assertThat(count("purchase_request WHERE deleted_at IS NULL")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "DOWN",
                "FORBIDDEN",
                "NOT_FOUND",
                "NO_LINE",
                "CLOSED",
                "NO_CONDITION",
                "APPROVED"
            })
    void anythingButAnExplicitDeletionClosesNothing(String answer) {
        ADAPTER.pr = answer;
        deletions.run();
        assertThat(count("purchase_request_line WHERE closed_at IS NOT NULL")).isZero();
        assertThat(count("notification")).isZero();
        assertThat(draftStatus(unsent)).isEqualTo("APPROVAL_WAIT");
    }

    /** 결과를 모르는 발송은 그대로 두고, 결과가 정해질 때 업체를 끝낸다. */
    @Test
    void startedSendKeepsWaitingForItsResult() {
        ADAPTER.send = "UNKNOWN";
        String execution = approve(unsent, key()).data().path("executionId").asString();
        String running = draftStatus(unsent);
        ADAPTER.pr = "DELETED";
        deletions.run();
        assertThat(draftStatus(unsent)).isEqualTo(running);
        assertThat(vendor(vendors.get(1))).isEqualTo("SEND_RESULT_WAIT");
        ADAPTER.result = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(vendor(vendors.get(1))).isEqualTo("ENDED");
        assertThat(draftStatus(unsent)).isEqualTo("DONE");
    }

    /** 승인한 뒤 아직 나가지 않은 메일은 그사이 ERP에서 삭제되면 보내지 않는다. */
    @Test
    void queuedSendIsNotResumedAfterTheErpDeletion() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = approve(unsent, key()).data().path("executionId").asString();
        ADAPTER.pr = "DELETED";
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    /** 삭제된 뒤 발송 실패로 정해진 초안은 다시 승인을 기다리지 않는다. */
    @Test
    void sendThatFailsAfterTheDeletionIsClosed() {
        ADAPTER.send = "UNKNOWN";
        String execution = approve(unsent, key()).data().path("executionId").asString();
        ADAPTER.pr = "DELETED";
        deletions.run();
        ADAPTER.result = "FAILED";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("FAILED");
        assertThat(draftStatus(unsent)).isEqualTo("CLOSED");
        assertThat(vendor(vendors.get(1))).isEqualTo("ENDED");
    }

    /** ERP가 멈췄으면 남은 구매요청을 모두 기다리지 않는다. */
    @Test
    void stopsWhenTheErpIsDown() {
        jdbc.sql(
                        """
                        WITH p AS (INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status, request_key, erp_pr_no)
                                   SELECT tenant_id, conversation_id, requester_emp_no, status, 'other' || n, 'other' || n FROM venfit.purchase_request, generate_series(1, 5) n
                                   RETURNING tenant_id, purchase_request_id)
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                        SELECT p.tenant_id, p.purchase_request_id, 1, l.raw_text, l.line_status FROM p, venfit.purchase_request_line l WHERE l.line_no = 1
                        """)
                .update();
        ADAPTER.pr = "DOWN";
        deletions.run();
        assertThat(ADAPTER.calls).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXECUTING", "PARTIAL", "CORRECTION_WAIT", "DONE"})
    void startedTransferIsLeftAlone(String status) {
        transfer(status, "CONSUMED");
        ADAPTER.pr = "DELETED";
        deletions.run();
        assertThat(line(LINE)).isEqualTo("LINE_DELETED");
        assertThat(value("SELECT status FROM venfit.draft WHERE kind = 'ERP_TRANSFER'"))
                .isEqualTo(status);
        assertThat(count("approval WHERE effect_status = 'EXPIRED'")).isZero();
    }

    /** 보류한 채 삭제된 품목행은 재개할 수 없으므로 통지는 보류와 관계없이 보낸다. */
    @Test
    void noticeCanBeSentAfterTheDeletionEvenWhenHeld() {
        jdbc.sql(
                        "INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind) SELECT tenant_id, purchase_request_id, purchase_request_line_id, 'HOLD', 'USER' FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                                + LINE
                                + "'")
                .update();
        ADAPTER.pr = "DELETED";
        deletions.run();
        String rfq =
                value(
                        "SELECT rfq_id FROM venfit.rfq WHERE purchase_request_line_id = '"
                                + LINE
                                + "'");
        var created =
                write(
                        "/api/v1/rfqs/" + rfq + "/notice-drafts",
                        key(),
                        Map.of("rfqVendorIds", List.of(vendors.get(0)), "reason", "구매 취소"));
        assertThat(created.status()).isEqualTo(202);
        var written = tool("NOTICE_MAIL", vendors.get(0)).data();
        deletions.run();
        var notice =
                new Draft(
                        vendors.get(0),
                        written.path("draftId").asString(),
                        written.path("versionNo").asInt(),
                        written.path("payloadHash").asString());
        assertThat(approve(notice, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    /** 삭제 확인과 승인이 겹쳐도 교착 없이 한쪽 결과로 끝나고, 같은 삭제를 둘이 처리해도 한 번만 남는다. */
    @Test
    void approvalAndTwoChecksAtTheSameTime() {
        for (int i = 0; i < 2; i++) {
            var version = i == 0 ? unsent : other;
            ADAPTER.pr = "APPROVED";
            var approval = CompletableFuture.supplyAsync(() -> approve(version, key()));
            var checks =
                    Stream.of(1, 2)
                            .map(n ->
                                    CompletableFuture.runAsync(() -> {
                                        ADAPTER.pr = "ALL_DELETED";
                                        deletions.run();
                                    }))
                            .toList();
            approval.join();
            checks.forEach(CompletableFuture::join);
        }
        deletions.run();
        assertThat(line(LINE)).isEqualTo("PR_DELETED");
        assertThat(line(OTHER)).isEqualTo("PR_DELETED");
        assertThat(count("notification")).isEqualTo(1);
        assertThat(
                        count(
                                "work_record WHERE target_type = 'PURCHASE_REQUEST_LINE' AND to_status = 'PR_DELETED'"))
                .isEqualTo(2);
        assertThat(openApprovals()).isZero();
    }

    /** 담당 구매자를 모르거나 조회하지 못한 차례에는 비워 두고, 알게 된 차례에 한 번만 채운다. */
    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "DOWN", "OTHER_PR"})
    void fillsTheMissingBuyerOnceItIsKnown(String first) {
        withoutBuyer();
        ADAPTER.pr = "UNKNOWN".equals(first) ? "APPROVED" : first;
        ADAPTER.buyerEmpNo = "UNKNOWN".equals(first) ? null : "P20101";
        deletions.run();
        deletions.run();
        assertBuyer(null, 0, 0);

        ADAPTER.pr = "APPROVED";
        ADAPTER.buyerEmpNo = "P20101";
        ADAPTER.calls.clear();
        deletions.run();
        assertThat(ADAPTER.calls).hasSize(1);
        deletions.run();
        assertBuyer("P20101", 2, 1);
    }

    @Test
    void deletedRequestGetsNoBuyer() {
        withoutBuyer();
        ADAPTER.pr = "ALL_DELETED";
        deletions.run();
        ADAPTER.pr = "APPROVED";
        deletions.run();
        assertThat(value("SELECT status FROM venfit.purchase_request")).isEqualTo("DELETED");
        assertBuyer(null, 0, 0);
    }

    /** 일부만 삭제됐으면 남은 품목행만 담당 구매자에게 알린다. */
    @Test
    void buyerIsToldOnlyAboutTheRemainingLine() {
        withoutBuyer();
        ADAPTER.pr = "DELETED";
        deletions.run();
        assertThat(line(LINE)).isEqualTo("LINE_DELETED");
        assertBuyer("P20101", 1, 1);
        assertThat(value("SELECT target_ref ->> 'purchaseRequestLineIds' FROM venfit.notification"))
                .isEqualTo("[\"" + OTHER + "\"]");
    }

    @Test
    void keepsTheBuyerAlreadyAssigned() {
        ADAPTER.pr = "APPROVED";
        ADAPTER.buyerEmpNo = "P20102";
        deletions.run();
        assertBuyer("P20101", 0, 0);
    }

    /** 구매요청 행을 잡아 두고 둘 다 기다리는 것을 확인한 뒤 놓는다. */
    @Test
    void checkAndRequesterFillTheBuyerTogetherOnce() {
        withoutBuyer();
        ADAPTER.pr = "APPROVED";
        login("M20101", Role.REQUESTER);
        var calls =
                tx.execute(status -> {
                    jdbc.sql("SELECT 1 FROM venfit.purchase_request FOR UPDATE")
                            .query(Integer.class)
                            .list();
                    var started =
                            List.of(
                                    CompletableFuture.runAsync(deletions::run),
                                    CompletableFuture.runAsync(() ->
                                            assertThat(
                                                            read("/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001/submission")
                                                                    .status())
                                                    .isEqualTo(200)));
                    await().pollInSameThread()
                            .atMost(Duration.ofSeconds(20))
                            .until(() -> {
                                // 트랜잭션 안에서는 접속 목록이 처음 읽은 때로 고정돼 새 연결이 보이지 않는다
                                jdbc.sql("SELECT pg_stat_clear_snapshot()::text")
                                        .query(String.class)
                                        .list();
                                return count(
                                                "purchase_request, pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'")
                                        == 2;
                            });
                    return started;
                });
        calls.forEach(CompletableFuture::join);
        assertBuyer("P20101", 2, 1);
    }

    private void withoutBuyer() {
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
    }

    private void assertBuyer(String buyer, int conversations, int notifications) {
        assertThat(count("purchase_request WHERE buyer_emp_no IS NOT NULL"))
                .isEqualTo(buyer == null ? 0 : 1);
        if (buyer != null) {
            assertThat(value("SELECT buyer_emp_no FROM venfit.purchase_request")).isEqualTo(buyer);
        }
        assertThat(count("conversation WHERE channel = 'BUYER'")).isEqualTo(conversations);
        assertThat(count("notification WHERE kind = 'NEW_PR'")).isEqualTo(notifications);
        assertThat(count("notification")).isEqualTo(notifications);
    }

    private void transfer(String status, String effect) {
        jdbc.sql(
                        """
                        WITH d AS (INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no)
                                   SELECT tenant_id, 'ERP_TRANSFER', purchase_request_line_id, ?, 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING tenant_id, draft_id),
                        n AS (INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                              SELECT tenant_id, draft_id, 1, '{}', 'x' FROM d RETURNING tenant_id, draft_version_id)
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                        SELECT tenant_id, draft_version_id, 'APPROVED', ?, 'x', 'P20101', now() FROM n
                        """)
                .params(status, LINE, effect)
                .update();
    }

    /** 실행하지 않은 초안에 남은 승인. 이미 보낸 메일의 승인은 그대로 둔다. */
    private int openApprovals() {
        return count(
                """
                approval a JOIN venfit.draft_version n ON n.draft_version_id = a.draft_version_id
                JOIN venfit.draft d ON d.draft_id = n.draft_id WHERE a.effect_status = 'VALID' AND d.status <> 'DONE'\
                """);
    }

    private String line(String id) {
        return value(
                "SELECT closed_reason FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                        + id
                        + "'");
    }

    private String vendor(String id) {
        return value("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = '" + id + "'");
    }

    private String draftStatus(Draft draft) {
        return value("SELECT status FROM venfit.draft WHERE draft_id = '" + draft.draftId() + "'");
    }
}
