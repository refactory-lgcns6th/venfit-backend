package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 결과를 모르는 메일의 수동 해소 */
class MailResolveTests extends RfqApiTest {

    private static final String NOTE = "ERP 화면에서 직접 확인함";
    private static final Map<String, Object> NOT_SENT =
            Map.of(
                    "resolution",
                    "CONFIRMED_NOT_SENT",
                    "documentClosed",
                    true,
                    "evidenceNote",
                    NOTE);

    @Test
    void confirmedNotSentNeedsANewApproval() {
        Draft draft = draft();
        String execution = lost(draft);
        String key = key();
        var first = resolve(execution, key, NOT_SENT);
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.data().path("status").asString()).isEqualTo("NOT_PROCESSED");
        assertThat(first.data().path("erpLookupStatus").asString()).isEqualTo("NOT_FOUND");
        assertThat(resolve(execution, key, NOT_SENT).data()).isEqualTo(first.data());
        assertThat(resolve(execution, key, sent("7")).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(resolve(execution, key(), NOT_SENT).code()).isEqualTo("ALREADY_COMPLETED");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(count("approval WHERE effect_status = 'VOID'")).isEqualTo(1);
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("DRAFT_APPROVAL_WAIT");
        assertThat(
                        count(
                                "work_record WHERE kind = 'STATUS_CHANGED' AND target_type = 'EXECUTION' AND actor = 'P20101'"
                                        + " AND from_status = 'UNKNOWN' AND to_status = 'NOT_PROCESSED' AND detail ->> 'evidence_note' = '"
                                        + NOTE
                                        + "'"))
                .isEqualTo(1);

        ADAPTER.send = "SENT";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @Test
    void confirmedSentWaitsForTheReply() {
        Draft draft = draft();
        String execution = lost(draft);
        ADAPTER.result = "UNKNOWN";
        var reply = resolve(execution, key(), sent("7"));
        assertThat(reply.data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(reply.data().path("messageId").asString()).isEqualTo("7");
        assertThat(ADAPTER.calls.getLast().path()).isEqualTo("/mail/v1/messages/7");
        assertThat(ADAPTER.calls.getLast().token()).doesNotContain("-write");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'REPLY_WAIT' AND sent_at = '2026-12-26T05:00:00Z'"))
                .isEqualTo(1);
        assertThat(count("mail_message WHERE direction = 'OUT' AND message_id = '7'")).isEqualTo(1);
        assertThat(approve(draft, key()).code()).isEqualTo("ALREADY_SENT");
    }

    /** 발송됨으로 풀 때 몰랐던 견적요청 번호는 다시 확인해 채운다. */
    @Test
    void theRfqNumberIsFilledWhenTheErpKnowsItLater() {
        String execution = lost(draft());
        ADAPTER.result = "UNKNOWN";
        resolve(execution, key(), sent("7"));
        String missing = "rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no IS NULL";

        // 결과를 모르거나, 조회가 안 되거나, 발행 전이거나, 다른 메일의 번호이면 비워 둔다.
        reconciled(execution);
        ADAPTER.result = "DOWN";
        reconciled(execution);
        ADAPTER.result = "403 ERP_FORBIDDEN";
        reconciled(execution);
        ADAPTER.result = "SENT";
        ADAPTER.unpublished = true;
        reconciled(execution);
        ADAPTER.unpublished = false;
        ADAPTER.mailKey = key();
        reconciled(execution);
        ADAPTER.mailKey = "";
        reconciled(execution);
        assertThat(count(missing)).isEqualTo(1);

        ADAPTER.mailKey = null;
        String before = value("SELECT last_checked_at::text FROM venfit.execution");
        login("A00001", Role.OPERATOR);
        reconciled(execution);
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no = '7000000007'"))
                .isEqualTo(1);
        assertThat(value("SELECT last_checked_at::text FROM venfit.execution")).isEqualTo(before);

        // 번호가 있으면 다시 묻지 않는다.
        ADAPTER.calls.clear();
        reconciled(execution);
        assertThat(ADAPTER.calls).isEmpty();
        assertThat(count("mail_message WHERE direction = 'OUT'")).isEqualTo(1);
    }

    @Test
    void lookingForTheRfqNumberNeverSendsAgain() {
        String execution = lost(draft());
        ADAPTER.result = "UNKNOWN";
        resolve(execution, key(), sent("7"));
        for (String result : List.of("QUEUED", "FAILED", "UNKNOWN", "SENT")) {
            ADAPTER.result = result;
            reconciled(execution);
        }
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    /** 담당자의 입력과 달라도 ERP에서 확인된 결과를 저장한다. */
    @Test
    void theErpResultWinsOverTheInput() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft());
        var reply = resolve(execution, key(), NOT_SENT);
        assertThat(reply.data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(reply.data().path("messageId").asString()).isEqualTo("1");
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no = '7000000001'"))
                .isEqualTo(1);
        assertThat(count("approval WHERE effect_status = 'VALID'")).isEqualTo(1);
    }

    @Test
    void theErpFailureWinsOverTheInput() {
        ADAPTER.send = "UNKNOWN";
        String execution = unknown(draft());
        // 번호를 이미 아는 발송에서도 입력은 업무 기록에 남으므로 형식을 본다.
        assertThat(resolve(execution, key(), sent("7\0008")).code()).isEqualTo("VALIDATION_FAILED");
        ADAPTER.result = "FAILED";
        var reply = resolve(execution, key(), sent(null));
        assertThat(reply.data().path("status").asString()).isEqualTo("FAILED");
        assertThat(count("mail_message")).isZero();
    }

    /** 닫은 문서도 ERP에서는 아직 보내지 않은 메일로 보인다. 이어서 보내지 않는다. */
    @Test
    void aQueuedMailIsNeverSentByResolving() {
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = unknown(draft());
        ADAPTER.send = "SENT";
        assertThat(resolve(execution, key(), sent(null)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(resolve(execution, key(), NOT_SENT).data().path("status").asString())
                .isEqualTo("NOT_PROCESSED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void withoutAMailNumberItStaysUnknownAndBlocked() {
        Draft draft = draft();
        String execution = lost(draft);
        assertThat(resolve(execution, key(), sent(null)).code()).isEqualTo("VALIDATION_FAILED");
        assertStillUnknown();
        assertThat(approve(draft, key()).code()).isEqualTo("ALREADY_SENT");
    }

    @Test
    void theNumberOfAnotherMailIsRefused() {
        var vendors = request(1014L, 1001L);
        assertThat(approve(draft(vendors.getFirst(), "견적 요청"), key()).status()).isEqualTo(202);
        ADAPTER.send = "LOST";
        String execution = unknown(draft(vendors.getLast(), "견적 요청"));
        assertThat(resolve(execution, key(), sent("1")).code()).isEqualTo("VALIDATION_FAILED");
        assertStillUnknown();
    }

    /** 조회되지 않을 때 풀면 두 번 보내거나 ERP의 견적요청 번호를 잃는다. */
    @Test
    void nothingIsResolvedWhileTheErpCannotTell() {
        String execution = lost(draft());
        for (var expected :
                Map.of("DOWN", "MAIL_UNAVAILABLE", "403 ERP_FORBIDDEN", "ERP_FORBIDDEN")
                        .entrySet()) {
            ADAPTER.result = expected.getKey();
            for (var body : List.of(NOT_SENT, sent("7"))) {
                assertThat(resolve(execution, key(), body).code()).isEqualTo(expected.getValue());
            }
        }
        ADAPTER.result = "SENT";
        TempCommon.loginEnded = true;
        try {
            assertThat(resolve(execution, key(), NOT_SENT).code()).isEqualTo("AUTH_REQUIRED");
        } finally {
            TempCommon.loginEnded = false;
        }
        assertStillUnknown();
    }

    /** VDF처럼 보낸 시각을 주지 않으면 담당자가 확인한 시각을 쓴다. */
    @Test
    void theConfirmedTimeIsUsedWhenTheErpHasNone() {
        String execution = lost(draft());
        ADAPTER.noSentAt = true;
        assertThat(resolve(execution, key(), sent("7")).data().path("status").asString())
                .isEqualTo("SUCCEEDED");
        assertThat(
                        count(
                                "rfq_vendor WHERE sent_at = '2026-12-26T05:00:00Z' AND erp_rfq_no = '7000000007'"))
                .isEqualTo(1);
    }

    /** 우리 기록에 없는 번호라도 ERP가 준 요청 키가 다르거나 없으면 이 메일의 것으로 보지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"SENT", "FAILED", "UNKNOWN", "QUEUED"})
    void anEnteredNumberNeedsTheRequestKeyOfThisMail(String result) {
        String execution = lost(draft());
        ADAPTER.result = result;
        for (String owner : List.of(key(), "")) {
            ADAPTER.mailKey = owner;
            assertThat(resolve(execution, key(), sent("7")).code()).isEqualTo("VALIDATION_FAILED");
        }
        assertStillUnknown();
        assertThat(count("rfq_vendor WHERE erp_rfq_no IS NOT NULL")).isZero();
    }

    @Test
    void theFailureOfThisMailIsSavedByItsEnteredNumber() {
        String execution = lost(draft());
        ADAPTER.result = "FAILED";
        assertThat(resolve(execution, key(), sent("7")).data().path("status").asString())
                .isEqualTo("FAILED");
        assertThat(count("mail_message")).isZero();
    }

    @Test
    void theNumberOfAnotherUnknownMailIsRefused() {
        var vendors = request(1014L, 1001L);
        ADAPTER.send = "UNKNOWN";
        String other = unknown(draft(vendors.getFirst(), "견적 요청"));
        ADAPTER.send = "DROP";
        String execution = unknown(draft(vendors.getLast(), "견적 요청"));
        String requestKey =
                jdbc.sql("SELECT request_key FROM venfit.execution WHERE execution_id = ?::uuid")
                        .param(execution)
                        .query(String.class)
                        .single();
        ADAPTER.mailKey = requestKey;
        var entered = resolve(execution, key(), sent("1"));
        assertThat(entered.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(entered.body().at("/error/details").toString())
                .isEqualTo("[{\"field\":\"messageId\"}]");
        jdbc.sql("UPDATE venfit.execution SET external_ref = '1' WHERE execution_id = ?::uuid")
                .param(execution)
                .update();
        for (var body : List.of(NOT_SENT, sent("7"))) {
            var stored = resolve(execution, key(), body);
            assertThat(stored.code()).isEqualTo("VALIDATION_FAILED");
            assertThat(stored.body().at("/error/details").toString()).isEqualTo("[]");
        }
        jdbc.sql("UPDATE venfit.execution SET external_ref = NULL WHERE execution_id = ?::uuid")
                .param(execution)
                .update();
        jdbc.sql("UPDATE venfit.execution SET external_ref = ? WHERE execution_id = ?::uuid")
                .params(requestKey, other)
                .update();
        ADAPTER.dodam = true;
        var lookedUp = resolve(execution, key(), NOT_SENT);
        assertThat(lookedUp.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(lookedUp.body().at("/error/details").toString()).isEqualTo("[]");
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isEqualTo(2);
    }

    /** 도담은 요청 키가 메일 번호라 다른 번호는 이 메일의 것이 아니다. */
    @Test
    void dodamAcceptsOnlyTheRequestKey() {
        String execution = lost(draft());
        ADAPTER.dodam = true;
        assertThat(resolve(execution, key(), sent(key())).code()).isEqualTo("VALIDATION_FAILED");
        assertStillUnknown();
        String number = value("SELECT request_key FROM venfit.execution");
        var reply = resolve(execution, key(), sent(number.toUpperCase(Locale.ROOT)));
        assertThat(reply.data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(reply.data().path("messageId").asString()).isEqualTo(number);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNSENT", "SENT"})
    void badInputChangesNothing(String kind) {
        String execution = lost(draft());
        ADAPTER.calls.clear();
        Map<String, Object> good = kind.equals("SENT") ? sent("7") : NOT_SENT;
        var bad =
                kind.equals("SENT")
                        ? List.of(
                                with(good, "sentAt", null),
                                with(good, "sentAt", "2999-01-01T00:00:00Z"),
                                with(good, "messageId", "../7"))
                        : List.of(
                                with(good, "documentClosed", null),
                                with(good, "documentClosed", false),
                                with(good, "messageId", "7"),
                                with(good, "sentAt", "2026-12-26T05:00:00Z"));
        for (var body : bad) {
            assertThat(resolve(execution, key(), body).code())
                    .as(body.toString())
                    .isEqualTo("VALIDATION_FAILED");
        }
        assertThat(resolve(execution, key(), with(good, "evidenceNote", "짧음")).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(resolve(execution, key(), with(good, "evidenceNote", "가".repeat(501))).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(resolve(execution, key(), with(good, "resolution", null)).status())
                .isEqualTo(422);
        assertThat(ADAPTER.calls).isEmpty();
        assertStillUnknown();
    }

    @Test
    void onlyTheBuyerInChargeCanResolve() {
        String execution = lost(draft());
        ADAPTER.calls.clear();
        for (Role role : List.of(Role.REQUESTER, Role.ADMIN, Role.OPERATOR)) {
            login("A00001", role);
            assertThat(resolve(execution, key(), NOT_SENT).code()).isEqualTo("FORBIDDEN");
        }
        login("P99999", Role.BUYER);
        assertThat(resolve(execution, key(), NOT_SENT).status()).isEqualTo(404);
        assertThat(ADAPTER.calls).isEmpty();
        assertStillUnknown();
    }

    @Test
    void simultaneousAnswersAreSavedOnce() {
        String execution = lost(draft());
        ADAPTER.result = "UNKNOWN";
        var codes =
                Stream.of(NOT_SENT, sent("7"))
                        .map(body ->
                                CompletableFuture.supplyAsync(
                                        () -> resolve(execution, key(), body).status()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(codes).containsExactlyInAnyOrder(200, 409);
        assertThat(count("work_record WHERE target_type = 'EXECUTION'")).isEqualTo(1);
    }

    private void reconciled(String execution) {
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    private void assertStillUnknown() {
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isEqualTo(1);
        assertThat(count("work_record WHERE target_type = 'EXECUTION'")).isZero();
    }

    /** VDF가 메일 번호를 돌려주지 못한 발송 */
    private String lost(Draft draft) {
        ADAPTER.send = "LOST";
        return unknown(draft);
    }

    private String unknown(Draft draft) {
        var data = approve(draft, key()).data();
        assertThat(data.path("status").asString()).isEqualTo("UNKNOWN");
        return data.path("executionId").asString();
    }

    private Reply resolve(String execution, String key, Map<String, Object> body) {
        return write("/api/v1/mail-sends/" + execution + "/resolve", key, body);
    }

    private static Map<String, Object> sent(String messageId) {
        return with(
                Map.of(
                        "resolution",
                        "CONFIRMED_SENT",
                        "sentAt",
                        "2026-12-26T05:00:00Z",
                        "evidenceNote",
                        NOTE),
                "messageId",
                messageId);
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        var changed = new HashMap<>(body);
        changed.put(field, value);
        return changed;
    }
}
