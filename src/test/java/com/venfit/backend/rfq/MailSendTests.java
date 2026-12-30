package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.ExposureTests;
import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** U-054, U-057, U-058 */
@ExtendWith(OutputCaptureExtension.class)
class MailSendTests extends RfqApiTest {

    @Test
    void sendsApprovedVersionOnce() {
        Draft draft = draft();
        String key = key();
        var first = approve(draft, key);
        assertThat(first.status()).isEqualTo(202);
        assertThat(first.data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(approve(draft, key).data()).isEqualTo(first.data());
        assertThat(approve(draft, key()).code()).isEqualTo("ALREADY_SENT");
        var sends = ADAPTER.sends();
        assertThat(sends).hasSize(1);
        assertThat(sends.getFirst().key()).isEqualTo(key);
        assertThat(sends.getFirst().token()).isEqualTo("token-P20101-write");
        var mail = json.readTree(sends.getFirst().body());
        assertThat(mail.path("to").get(0).asString()).isEqualTo("sales@v14.example");
        assertThat(mail.path("body").asString()).isEqualTo(BODY);
        assertThat(mail.path("rfq").path("lineNo").asString()).isEqualTo("00001");
        assertThat(mail.path("rfq").path("contactCode").asString()).isEqualTo("S1");
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'REPLY_WAIT' AND sent_at IS NOT NULL AND erp_rfq_no = '7000000001'"))
                .isEqualTo(1);
        assertThat(count("mail_message WHERE direction = 'OUT' AND message_id = '1'")).isEqualTo(1);
        assertThat(
                        count(
                                "work_record w JOIN venfit.draft_version n ON n.draft_version_id = w.target_id WHERE w.kind = 'DRAFT_CREATED' AND w.detail ->> 'version_no' = '1'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "work_record w JOIN venfit.approval a ON a.approval_id = w.target_id WHERE w.kind = 'APPROVED'"
                                        + " AND w.detail ->> 'draft_version_id' = a.draft_version_id::text AND (w.detail ->> 'decided_at')::timestamptz = a.decided_at"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "work_record w JOIN venfit.mail_message m ON m.mail_message_id = w.target_id WHERE w.kind = 'MAIL_SENT'"))
                .isEqualTo(1);
        assertThat(count("work_record WHERE detail::text ~ '@|비밀본문'")).isZero();
        var view = read("/api/v1/mail-sends/" + first.data().path("executionId").asString()).data();
        assertThat(view.path("externalRef").asString()).isEqualTo("1");
        assertThat(view.path("approvalId")).isEqualTo(first.data().path("approvalId"));
    }

    @ParameterizedTest
    @CsvSource({
        "SENT,SUCCEEDED",
        "422 VALIDATION_FAILED,REJECTED",
        "401 AUTH_REQUIRED,REJECTED",
        "FAILED,FAILED",
        "DROP,UNKNOWN",
        "LOST,UNKNOWN"
    })
    void recordsAndLogsHaveNoTokenPriceOrMailBody(
            String mode, String status, CapturedOutput output) {
        ADAPTER.errorMessage = ExposureTests.ERP_TEXT;
        ADAPTER.send = mode;
        Draft draft = draft(request(1014L).getFirst(), "견적 요청", ExposureTests.MAIL_BODY);
        var sent = approve(draft, key()).data();
        assertThat(sent.path("status").asString()).isEqualTo(status);
        assertThat(ADAPTER.sends().getFirst().body()).contains(ExposureTests.MAIL_BODY);
        // 결과 확인이 실패할 때 남는 내용도 본다.
        ADAPTER.result = "DOWN";
        reconcile(sent.path("executionId").asString());
        ExposureTests.assertNotRecorded(jdbc, output, "work_record", "execution", "task_run");
    }

    @Test
    void simultaneousApprovalsSendOnce() {
        Draft draft = draft();
        String key = key();
        var replies =
                Stream.of(key, key)
                        .map(k -> CompletableFuture.supplyAsync(() -> approve(draft, k)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies).allMatch(r -> r.status() == 202);
        assertThat(replies.get(0).data().path("executionId"))
                .isEqualTo(replies.get(1).data().path("executionId"));
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void simultaneousApprovalsWithNewKeysSendOnce() {
        Draft draft = draft();
        var codes =
                Stream.of(key(), key())
                        .map(k -> CompletableFuture.supplyAsync(() -> approve(draft, k).status()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(codes).containsExactlyInAnyOrder(202, 409);
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(count("approval")).isEqualTo(1);
    }

    /** 메일 번호를 모르면 VDF에는 물어볼 길이 없다. 나갔는지 모르는 메일을 다시 부르지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"DROP", "LOST"})
    void aMailWithoutAnAnswerIsNeverSentAgain(String mode) {
        Draft draft = draft();
        String key = key();
        ADAPTER.send = mode;
        String execution = unknown(draft, key);
        int left = ADAPTER.sent.size();
        ADAPTER.send = "SENT";
        assertThat(approve(draft, key).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(approve(draft, key()).code()).isEqualTo("ALREADY_SENT");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(ADAPTER.sent).hasSize(left);
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("SEND_RESULT_WAIT");
        assertThat(count("work_record WHERE kind = 'MAIL_SENT'")).isZero();
    }

    @Test
    void knownMessageIsLookedUpAndRfqNoIsFilledFromA11WithoutResending() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft(), key());
        assertThat(read("/api/v1/mail-sends/" + execution).data().path("externalRef").asString())
                .isEqualTo("1");
        ADAPTER.result = "UNKNOWN";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        ADAPTER.result = "DOWN";
        var down = reconcile(execution);
        assertThat(down.status()).isEqualTo(200);
        assertThat(down.data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);

        // A-11 순수 읽기가 SENT와 rfqNo를 함께 돌려주므로 A-10을 다시 부르지 않고 erp_rfq_no를 채운다.
        ADAPTER.result = "SENT";
        ADAPTER.send = "LOST";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.calls.getLast().token()).doesNotContain("-write");
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no = '7000000001' AND sent_at = '2026-12-26T01:02:03Z'"))
                .isEqualTo(1);
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(ADAPTER.sent).hasSize(1);
        assertThat(count("mail_message")).isEqualTo(1);
    }

    @Test
    void queuedMailResumesOnlyWhenStillAllowed() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = unknown(draft(), key());
        hold("HOLD");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        hold("RESUME");
        ADAPTER.tradable = false;
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        ADAPTER.tradable = true;
        ADAPTER.pr = "DOWN";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        ADAPTER.pr = "APPROVED";
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        var first = ADAPTER.sends().getFirst();
        assertThat(ADAPTER.sends())
                .hasSize(2)
                .allMatch(c -> c.key().equals(first.key()) && c.body().equals(first.body()));
        assertThat(count("mail_message")).isEqualTo(1);
        assertThat(count("work_record WHERE kind = 'MAIL_SENT'")).isEqualTo(1);
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no = '7000000001'"))
                .isEqualTo(1);
        assertThat(ADAPTER.sent).hasSize(1);
    }

    @Test
    void queuedMailOfAClosedLineIsNotSentAgain() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = unknown(draft(), key());
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void conditionsAreReadAgainRightBeforeResuming() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = unknown(draft(), key());
        ADAPTER.send = "SENT";
        for (var change :
                List.of(
                        List.of(
                                "UPDATE venfit.purchase_request_line SET closed_at = now()",
                                "UPDATE venfit.purchase_request_line SET closed_at = NULL"),
                        List.of(
                                "UPDATE venfit.approval SET effect_status = 'VOID'",
                                "UPDATE venfit.approval SET effect_status = 'VALID'"))) {
            ADAPTER.duringPr = () -> jdbc.sql(change.getFirst()).update();
            assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
            jdbc.sql(change.getLast()).update();
        }
        ADAPTER.duringPr = () -> hold("HOLD");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);
        ADAPTER.duringPr = null;
        hold("RESUME");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void onlyAClosedMailIsARejectionWhenReconciling() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        Draft draft = draft();
        String execution = unknown(draft, key());
        // 이미 나간 메일이어도 구매요청 확인에서 올 수 있는 오류다.
        for (String mode :
                List.of("422 VALIDATION_FAILED", "409 ERP_NOT_READY", "403 ERP_FORBIDDEN")) {
            ADAPTER.send = mode;
            assertThat(reconcile(execution).data().path("status").asString())
                    .as(mode)
                    .isEqualTo("UNKNOWN");
        }
        ADAPTER.send = "422 VALIDATION_FAILED MAIL_CLOSED";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("REJECTED");
        assertThat(count("approval WHERE effect_status = 'VOID'")).isEqualTo(1);
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("DRAFT_APPROVAL_WAIT");
        ADAPTER.send = "SENT";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void mailFoundSentAfterTheLineEndedDoesNotWaitForReplies() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft(), key());
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("ENDED");
    }

    @Test
    void startedExecutionIsTreatedAsUnknown() {
        ADAPTER.send = "UNKNOWN";
        ADAPTER.result = "UNKNOWN";
        Draft draft = draft();
        String execution = unknown(draft, key());
        jdbc.sql("UPDATE venfit.execution SET status = 'STARTED'").update();
        assertThat(approve(draft, key()).code()).isEqualTo("ALREADY_SENT");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(value("SELECT status FROM venfit.execution")).isEqualTo("UNKNOWN");
        ADAPTER.result = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sent).hasSize(1);
    }

    @Test
    void recoveryKeepsVendorThatAlreadyMovedOn() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft(), key());
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'QUOTE_REVIEW'").update();
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("QUOTE_REVIEW");
    }

    @Test
    void adminAndOperatorOnlyLookUpTheResult() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = unknown(draft(), key());
        ADAPTER.calls.clear();
        ADAPTER.send = "SENT";
        for (Role role : List.of(Role.ADMIN, Role.OPERATOR)) {
            login("A00001", role);
            assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        }
        // 구매 담당자를 겸해도 자기 구매요청이 아니면 보내지 못한다.
        login("A00001", Role.ADMIN, Role.BUYER);
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(ADAPTER.calls).hasSize(3).noneMatch(c -> c.token().contains("-write"));

        ADAPTER.result = "SENT";
        login("OP0001", Role.OPERATOR);
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void othersCannotReconcile() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft(), key());
        ADAPTER.calls.clear();
        login("P20101", Role.REQUESTER);
        assertThat(reconcile(execution).code()).isEqualTo("FORBIDDEN");
        login("P99999", Role.BUYER);
        assertThat(reconcile(execution).status()).isEqualTo(404);
        assertThat(read("/api/v1/mail-sends/" + execution).status()).isEqualTo(404);
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void rejectedOrFailedMailCanBeApprovedAgain() {
        Draft draft = draft();
        for (String mode : List.of("422 VALIDATION_FAILED", "401 AUTH_REQUIRED", "FAILED")) {
            ADAPTER.send = mode;
            var reply = approve(draft, key());
            assertThat(reply.data().path("status").asString())
                    .isEqualTo(mode.equals("FAILED") ? "FAILED" : "REJECTED");
            assertThat(value("SELECT status FROM venfit.rfq_vendor"))
                    .isEqualTo("DRAFT_APPROVAL_WAIT");
            assertThat(count("approval WHERE effect_status <> 'VOID'")).isZero();
        }
        ADAPTER.send = "SENT";
        Draft next = draft(draft.rfqVendorId(), "고친 제목");
        var view = read("/api/v1/mail-drafts/" + draft.draftId()).data();
        assertThat(view.path("needsReapproval").asBoolean()).isTrue();
        assertThat(view.path("changesFromLastApproved").get(0).asString()).isEqualTo("subject");
        assertThat(approve(next, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void aVendorWithoutARegistrationNumberIsNotEligible() {
        Draft draft = draft();
        jdbc.sql("DELETE FROM common_mirror.business_registration WHERE vendor_id = 1014").update();
        var refused = approve(draft, key());
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void nothingIsSavedBeforeEveryCheckPasses() {
        Draft draft = draft();
        ADAPTER.pr = "WAIT";
        assertThat(approve(draft, key()).code()).isEqualTo("ERP_NOT_READY");
        ADAPTER.pr = "DOWN";
        assertThat(approve(draft, key()).status()).isEqualTo(503);
        ADAPTER.pr = "APPROVED";
        ADAPTER.otherEmail = "other@v14.example";
        assertThat(approve(draft, key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        ADAPTER.supplierDown = true;
        assertThat(approve(draft, key()).status()).isEqualTo(503);
        ADAPTER.supplierDown = false;
        ADAPTER.otherEmail = null;
        ADAPTER.tradable = false;
        assertThat(approve(draft, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        ADAPTER.tradable = true;
        hold("HOLD");
        assertThat(approve(draft, key()).code()).isEqualTo("BUYER_HOLD");
        hold("RESUME");
        assertThat(approve(draft, "not-hex").code()).isEqualTo("VALIDATION_FAILED");
        login("P99999", Role.BUYER);
        assertThat(approve(draft, key()).status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(approve(draft, key()).code()).isEqualTo("LINE_CLOSED");
        assertThat(count("approval") + count("execution") + ADAPTER.sends().size()).isZero();
    }

    @Test
    void keyIsTheSameWithOrWithoutHyphens() {
        var draft = draft();
        String key = UUID.randomUUID().toString();
        var first = approve(draft, key);
        assertThat(first.status()).isEqualTo(202);
        assertThat(approve(draft, key.replace("-", "").toUpperCase()).data())
                .isEqualTo(first.data());
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void internalOrMissingRecipientIsNotAllowed() {
        ADAPTER.otherEmail = "buyer@mail.CORP.example";
        assertThat(approve(draft(), key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        ADAPTER.registered = false;
        assertThat(approve(draft(request(1001L).getFirst(), "견적 요청"), key()).code())
                .isEqualTo("RECIPIENT_NOT_ALLOWED");
        assertThat(count("approval")).isZero();
    }

    /** 막힌 까닭만 남기고 주소는 남기지 않는다. */
    @Test
    void blockedRecipientIsRecordedWithoutTheAddress() {
        String blocked =
                "work_record WHERE kind = 'STATUS_CHANGED' AND target_type = 'DRAFT' AND detail ->> 'code' = 'RECIPIENT_NOT_ALLOWED'";
        String last =
                "SELECT target_id || ' ' || actor || ' ' || (detail ->> 'reason') FROM venfit."
                        + blocked
                        + " ORDER BY work_record_id DESC LIMIT 1";
        ADAPTER.otherEmail = "buyer@corp.example";
        Draft internal = draft();
        approve(internal, key());
        assertThat(value(last)).isEqualTo(internal.draftId() + " P20101 INTERNAL_ADDRESS");
        ADAPTER.otherEmail = null;
        Draft changed = draft(request(1001L).getFirst(), "견적 요청");
        ADAPTER.otherEmail = "new@hangyeol.example";
        approve(changed, key());
        assertThat(value(last)).isEqualTo(changed.draftId() + " P20101 NOT_IN_ERP");
        assertThat(count(blocked)).isEqualTo(2);
        assertThat(count("work_record WHERE detail::text LIKE '%@%'")).isZero();
        assertThat(ADAPTER.sends()).isEmpty();
        ADAPTER.otherEmail = null;
        assertThat(approve(changed, key()).status()).isEqualTo(202);
        assertThat(count(blocked)).isEqualTo(2);
        ADAPTER.registered = false;
        Draft unknown = draft(request(1016L).getFirst(), "견적 요청");
        assertThat(approve(unknown, key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        assertThat(value(last)).isEqualTo(unknown.draftId() + " P20101 NO_RECIPIENT");
    }

    @Test
    void changedVersionNeedsNewApproval() {
        Draft first = draft();
        Draft second = draft(first.rfqVendorId(), "고친 제목");
        assertThat(approve(first, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(
                        approve(
                                        new Draft(
                                                first.rfqVendorId(),
                                                first.draftId(),
                                                2,
                                                first.hash()),
                                        key())
                                .code())
                .isEqualTo("VERSION_MISMATCH");
        assertThat(ADAPTER.sends()).isEmpty();
        // 승인한 뒤 저장된 내용이 달라졌으면 보내지 않는다.
        jdbc.sql(
                        "UPDATE venfit.draft_version SET content = jsonb_set(content, '{subject}', '\"바뀐 제목\"') WHERE version_no = 2")
                .update();
        assertThat(approve(second, key()).data().path("status").asString()).isEqualTo("REJECTED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    private String unknown(Draft draft, String key) {
        var data = approve(draft, key).data();
        assertThat(data.path("status").asString()).isEqualTo("UNKNOWN");
        return data.path("executionId").asString();
    }

    /** 메일을 보낼 때 확인한 ERP 거래처 코드가 대응표에 남아 선정한 업체의 견적을 ERP로 보낼 수 있다. */
    @Test
    void keepsTheSupplierCodeFoundInTheErp() {
        String map =
                "SELECT source_key || '/' || status || '/' || COALESCE(vendor_id::text, '-') || '/' || COALESCE(confirmed_by, '-') FROM venfit.tenant_code_map WHERE source_key = 'V14'";
        jdbc.sql("DELETE FROM venfit.tenant_code_map").update();
        var ids = request(1014L);
        assertThat(approve(draft(ids.getFirst(), "견적 요청"), key()).status()).isEqualTo(202);
        assertThat(value(map)).isEqualTo("V14/CONFIRMED/1014/SYSTEM");
        assertThat(value("SELECT source_text FROM venfit.tenant_code_map")).isEqualTo("유니진공");
    }

    /** 담당자가 정한 대응은 그대로 두고, 등록번호로 업체를 정하지 못하면 후보로만 남긴다. */
    @Test
    void leavesUnclearSupplierCodesToTheBuyer() {
        String map =
                "SELECT source_key || '/' || status || '/' || COALESCE(vendor_id::text, '-') || '/' || COALESCE(confirmed_by, '-') FROM venfit.tenant_code_map WHERE source_key = 'V14'";
        Draft draft = draft();
        jdbc.sql(
                        "UPDATE venfit.tenant_code_map SET vendor_id = 1001, confirmed_by = 'P20101' WHERE source_key = 'V14'")
                .update();
        ADAPTER.pr = "WAIT";
        approve(draft, key());
        assertThat(value(map)).isEqualTo("V14/CONFIRMED/1001/P20101");

        jdbc.sql("DELETE FROM venfit.tenant_code_map").update();
        // 평가할 때 본 등록번호가 다른 업체의 것이 된 경우
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET eval_candidate_id = (SELECT eval_candidate_id FROM venfit.eval_candidate WHERE vendor_id = 1014)")
                .update();
        jdbc.sql(
                        "UPDATE common_mirror.business_registration SET vendor_id = 1001 WHERE registration_no = '0000001014'")
                .update();
        approve(draft, key());
        assertThat(value(map)).isEqualTo("V14/CANDIDATE/-/-");
        jdbc.sql(
                        "UPDATE common_mirror.business_registration SET vendor_id = 1014 WHERE registration_no = '0000001014'")
                .update();
        approve(draft, key());
        assertThat(value(map)).isEqualTo("V14/CONFIRMED/1014/SYSTEM");
    }
}
