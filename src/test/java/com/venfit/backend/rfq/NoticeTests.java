package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** U-125와 통지 메일의 T-14, U-052~U-058 */
class NoticeTests extends RfqApiTest {

    List<String> vendors;
    Draft request;
    String path;

    /** 유니진공(1014)에 견적요청을 보내고 한결세라믹(1001)은 초안만 둔 채 품목행이 삭제됐다. */
    @BeforeEach
    void closeLine() {
        vendors = request(1014L, 1001L);
        approve(draft(vendors.get(0), "견적 요청"), key());
        request = draft(vendors.get(1), "견적 요청");
        path = "/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/notice-drafts";
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'ENDED'").update();
        ADAPTER.calls.clear();
    }

    @Test
    void noticeIsWrittenApprovedAndSentAfterTheLineClosed() {
        String before = vendor();
        var created = notice(key(), "구매 취소", vendors.get(0));
        assertThat(created.status()).isEqualTo(202);
        String draftId = created.data().path("draftIds").get(0).asString();
        assertThat(
                        count(
                                "task_run WHERE task = 'NOTICE_DRAFT' AND task_run_id = '"
                                        + created.data().path("taskRunId").asString()
                                        + "' AND payload ->> 'reason' = '구매 취소'"
                                        + " AND payload -> 'draftIds' ->> 0 = '"
                                        + draftId
                                        + "' AND payload -> 'rfqVendorIds' ->> 0 = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("work_record WHERE detail::text LIKE '%구매 취소%'")).isZero();

        var empty = read("/api/v1/mail-drafts/" + draftId);
        assertThat(empty.status()).isEqualTo(200);
        assertThat(empty.data().path("status").asString()).isEqualTo("WRITING");
        assertThat(empty.data().path("kind").asString()).isEqualTo("NOTICE_MAIL");
        assertThat(empty.data().path("versionNo").asInt(-1)).isZero();
        assertThat(empty.data().path("subject").asString("x")).isEmpty();
        assertThat(empty.data().path("body").asString("x")).isEmpty();
        assertThat(read("/api/v1/mail-drafts/" + draftId + "?versionNo=1").status()).isEqualTo(404);
        assertThat(approve(new Draft(null, draftId, 0, "x"), key()).code())
                .isEqualTo("VERSION_MISMATCH");
        assertThat(
                        write(
                                        "/api/v1/mail-drafts/" + draftId + "/reject",
                                        null,
                                        Map.of("reason", "빈 초안"))
                                .status())
                .isEqualTo(404);

        Draft draft = write(vendors.get(0));
        assertThat(draft.draftId()).isEqualTo(draftId);
        assertThat(draft.versionNo()).isEqualTo(1);
        var edited =
                call(patch("/api/v1/mail-drafts/" + draftId)
                                .header("If-Match", draft.hash())
                                .contentType("application/json")
                                .content("{\"subject\":\"취소 안내\"}"))
                        .data();
        draft = new Draft(vendors.get(0), draftId, 2, edited.path("payloadHash").asString());
        assertThat(
                        write(
                                        "/api/v1/mail-drafts/" + draftId + "/reject",
                                        null,
                                        Map.of("reason", "다시"))
                                .status())
                .isEqualTo(200);
        draft = write(vendors.get(0));

        ADAPTER.pr = "CLOSED";
        var sent = approve(draft, key());
        assertThat(sent.data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.count("GET", "/purchase-requests/")).isZero();
        assertThat(ADAPTER.sends()).hasSize(1);
        JsonNode mail = json.readTree(ADAPTER.sends().getFirst().body());
        assertThat(mail.path("kind").asString()).isEqualTo("NOTICE");
        assertThat(mail.path("rfq").isNull() || mail.path("rfq").isMissingNode()).isTrue();
        assertThat(mail.path("rfqNo").asString()).isEqualTo("7000000001");
        assertThat(count("mail_message WHERE mail_kind = 'NOTICE' AND direction = 'OUT'"))
                .isEqualTo(1);
        assertThat(vendor()).isEqualTo(before);
        var quota = read("/api/v1/mail-drafts/" + draftId).data().path("quotaRemaining");
        assertThat(quota.valueStream().mapToInt(JsonNode::asInt).sum()).isEqualTo(9);

        // 이미 보낸 업체에도 새 통지를 만들 수 있다.
        assertThat(notice(key(), "추가 안내", vendors.get(0)).data().path("draftIds").get(0).asString())
                .isNotEqualTo(draftId);
    }

    @Test
    void sameKeyGivesTheFirstResult() {
        String key = key();
        var replies =
                Stream.of(1, 2)
                        .map(i ->
                                CompletableFuture.supplyAsync(
                                        () -> notice(key, "취소", vendors.get(0))))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies).allMatch(r -> r.status() == 202);
        assertThat(replies.get(0).data()).isEqualTo(replies.get(1).data());
        assertThat(notice(key, "다른 사유", vendors.get(0)).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        // 다른 키라도 쓰고 있는 초안이 있으면 그것을 쓴다.
        assertThat(notice(key(), "취소", vendors.get(0)).data().path("draftIds"))
                .isEqualTo(replies.get(0).data().path("draftIds"));
        assertThat(count("draft WHERE kind = 'NOTICE_MAIL'")).isEqualTo(1);
        assertThat(count("task_run WHERE task = 'NOTICE_DRAFT'")).isEqualTo(2);

        ADAPTER.send = "UNKNOWN";
        approve(write(vendors.get(0)), key());
        assertThat(notice(key(), "취소", vendors.get(0)).code()).isEqualTo("ALREADY_SENT");
        assertThat(notice(key, "취소", vendors.get(0)).data()).isEqualTo(replies.get(0).data());
        assertThat(count("draft WHERE kind = 'NOTICE_MAIL'")).isEqualTo(1);
    }

    @Test
    void refusesWrongRequests() {
        assertThat(notice("not-hex", "취소", vendors.get(0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(notice(key(), "취소").code()).isEqualTo("NO_TARGET_SELECTED");
        assertThat(notice(key(), " ", vendors.get(0)).code()).isEqualTo("REASON_REQUIRED");
        assertThat(notice(key(), "취소", vendors.get(0), vendors.get(1)).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(notice(key(), "취소", UUID.randomUUID().toString()).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(
                        write(
                                        "/api/v1/rfqs/" + UUID.randomUUID() + "/notice-drafts",
                                        key(),
                                        Map.of("rfqVendorIds", vendors, "reason", "취소"))
                                .status())
                .isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(notice(key(), "취소", vendors.get(0)).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(notice(key(), "취소", vendors.get(0)).code()).isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        assertThat(tool("NOTICE_MAIL", vendors.get(0)).status()).isEqualTo(404);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL").update();
        assertThat(notice(key(), "취소", vendors.get(0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(
                        count("draft WHERE kind = 'NOTICE_MAIL'")
                                + count("task_run WHERE task = 'NOTICE_DRAFT'"))
                .isZero();
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        assertThat(notice(key(), "취소", vendors.get(0)).status()).isEqualTo(202);
    }

    @Test
    void otherMailsOfAClosedLineStayBlocked() {
        notice(key(), "취소", vendors.get(0));
        assertThat(approve(request, key()).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("RFQ_MAIL", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("RFQ_MAIL", vendors.get(1)).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("REMINDER_MAIL", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("REINQUIRY_MAIL", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("NEGOTIATION_MAIL", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        assertThat(tool("OTHER_MAIL", vendors.get(0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(
                        call(patch("/api/v1/mail-drafts/" + request.draftId())
                                        .header("If-Match", request.hash())
                                        .contentType("application/json")
                                        .content("{\"subject\":\"수정\"}"))
                                .code())
                .isEqualTo("LINE_CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void noticeKeepsTheOtherChecks() {
        notice(key(), "취소", vendors.get(0));
        Draft draft = write(vendors.get(0));
        hold("HOLD");
        assertThat(approve(draft, key()).code()).isEqualTo("BUYER_HOLD");
        hold("RESUME");
        ADAPTER.otherEmail = "other@v14.example";
        assertThat(approve(draft, key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        ADAPTER.otherEmail = null;
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(
                        count(
                                "approval a JOIN venfit.draft_version n USING (draft_version_id) WHERE n.draft_id = '"
                                        + draft.draftId()
                                        + "'"))
                .isZero();
        // erp_rfq_no 유무 정책은 백엔드가 아닌 어댑터가 판정한다.
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL").update();
        var rejected = approve(draft, key());
        assertThat(rejected.status()).isEqualTo(202);
        assertThat(rejected.data().path("status").asString()).isEqualTo("REJECTED");
        assertThat(
                        count(
                                "approval a JOIN venfit.draft_version n USING (draft_version_id) WHERE n.draft_id = '"
                                        + draft.draftId()
                                        + "' AND a.effect_status <> 'VOID'"))
                .isZero();
    }

    @Test
    void failedOrUnknownNoticeKeepsTheVendorAndCanBeRecovered() {
        String before = vendor();
        notice(key(), "취소", vendors.get(0));
        Draft draft = write(vendors.get(0));
        ADAPTER.send = "FAILED";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("FAILED");
        assertThat(value("SELECT status FROM venfit.draft WHERE kind = 'NOTICE_MAIL'"))
                .isEqualTo("APPROVAL_WAIT");
        assertThat(vendor()).isEqualTo(before);
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        // 통지는 삭제된 품목행에도 보낸다.
        ADAPTER.pr = "DELETED";
        String execution = approve(draft, key()).data().path("executionId").asString();
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        var sends = ADAPTER.sends();
        assertThat(sends.getLast().key()).isEqualTo(sends.get(sends.size() - 2).key());
        assertThat(sends.getLast().body()).isEqualTo(sends.get(sends.size() - 2).body());
        assertThat(count("mail_message WHERE mail_kind = 'NOTICE'")).isEqualTo(1);
        assertThat(vendor()).isEqualTo(before);
    }

    private Reply notice(String key, String reason, String... rfqVendorIds) {
        return write(path, key, Map.of("rfqVendorIds", List.of(rfqVendorIds), "reason", reason));
    }

    @Override
    protected Reply tool(String kind, String rfqVendorId) {
        return write(
                "/tools/v1/mail-drafts",
                null,
                Map.of(
                        "kind",
                        kind,
                        "rfqVendorId",
                        rfqVendorId,
                        "subject",
                        "구매 취소 안내",
                        "body",
                        "취소되었습니다."));
    }

    /** T-14로 통지 메일을 쓴다. */
    private Draft write(String rfqVendorId) {
        var data = tool("NOTICE_MAIL", rfqVendorId).data();
        return new Draft(
                rfqVendorId,
                data.path("draftId").asString(),
                data.path("versionNo").asInt(),
                data.path("payloadHash").asString());
    }

    private String vendor() {
        return value(
                "SELECT status || sent_at || erp_rfq_no FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                        + vendors.get(0)
                        + "'");
    }
}
