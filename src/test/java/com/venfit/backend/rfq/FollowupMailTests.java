package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** 재문의·협상 메일의 T-14, U-051~U-058. 독촉은 회신 확인이 더 있어 ReminderTests에 있다. */
class FollowupMailTests extends RfqApiTest {

    private static final String KIND = "REINQUIRY_MAIL";

    List<String> vendors;

    @BeforeEach
    void sendRequest() {
        vendors = request(1014L, 1001L);
        vendors.forEach(v -> approve(draft(v, "견적 요청"), key()));
        ADAPTER.calls.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"REINQUIRY", "NEGOTIATION"})
    void isSentWithTheErpRfqNumberAndLeavesTheVendor(String mailKind) {
        String kind = mailKind + "_MAIL";
        String vendor = vendors.getFirst();
        assertThat(tool(kind, vendor).status()).isEqualTo(404);
        prepare(kind, vendor);
        jdbc.sql("UPDATE venfit.draft SET context = '{\"missing\": 1}' WHERE kind = ?")
                .param(kind)
                .update();
        String before = vendor(vendor);
        Draft draft = followup(kind, vendor);
        assertThat(vendor(vendor)).isEqualTo(before);

        ADAPTER.pr = "WAIT";
        ADAPTER.send = "FAILED";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("FAILED");
        assertThat(vendor(vendor)).isEqualTo(before);
        assertThat(remaining(draft, mailKind)).isEqualTo(3);

        ADAPTER.pr = "NO_CONDITION";
        ADAPTER.send = "SENT";
        String key = key();
        assertThat(approve(draft, key).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(approve(draft, key).status()).isEqualTo(202);
        assertThat(ADAPTER.sends()).hasSize(2);
        assertThat(ADAPTER.count("GET", "/purchase-requests/")).isEqualTo(2);
        JsonNode mail = json.readTree(ADAPTER.sends().getLast().body());
        assertThat(mail.path("kind").asString()).isEqualTo(mailKind);
        assertThat(mail.path("rfqNo").asString()).isEqualTo("7000000001");
        assertThat(mail.path("rfq").isNull() || mail.path("rfq").isMissingNode()).isTrue();
        assertThat(vendor(vendor)).isEqualTo(before);
        assertThat(count("draft WHERE context ->> 'missing' = '1'")).isEqualTo(1);

        var quota = read("/api/v1/mail-drafts/" + draft.draftId()).data().path("quotaRemaining");
        assertThat(quota.path(mailKind).asInt()).isEqualTo(2);
        assertThat(quota.valueStream().mapToInt(JsonNode::asInt).sum()).isEqualTo(8);
        var counts =
                read("/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq"))
                        .data()
                        .path("vendors")
                        .valueStream()
                        .map(v -> v.path("sentCounts").path(mailKind).asInt())
                        .toList();
        assertThat(counts).containsExactlyInAnyOrder(1, 0);
    }

    @Test
    void theFourthMailIsBlockedForThatVendorAndKindOnly() {
        String vendor = vendors.getFirst();
        for (int i = 0; i < 3; i++) {
            prepare(KIND, vendor);
            assertThat(approve(followup(KIND, vendor), key()).data().path("status").asString())
                    .isEqualTo("SUCCEEDED");
        }
        prepare(KIND, vendor);
        var fourth = approve(followup(KIND, vendor), key());
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(fourth.code()).isEqualTo("SEND_LIMIT_REACHED");
        assertThat(ADAPTER.sends()).hasSize(3);
        prepare("NEGOTIATION_MAIL", vendor);
        assertThat(approve(followup("NEGOTIATION_MAIL", vendor), key()).status()).isEqualTo(202);
        prepare(KIND, vendors.get(1));
        assertThat(approve(followup(KIND, vendors.get(1)), key()).status()).isEqualTo(202);
    }

    /** 결과를 모르는 메일이 세 번째였을 수 있다. */
    @Test
    void anUnknownResultBlocksTheNextMailUntilItIsSettled() {
        String vendor = vendors.getFirst();
        for (int i = 0; i < 2; i++) {
            prepare(KIND, vendor);
            approve(followup(KIND, vendor), key());
        }
        prepare(KIND, vendor);
        ADAPTER.send = "UNKNOWN";
        String execution =
                approve(followup(KIND, vendor), key()).data().path("executionId").asString();
        ADAPTER.send = "SENT";
        prepare(KIND, vendor);
        Draft next = followup(KIND, vendor);
        assertThat(approve(next, key()).code()).isEqualTo("ALREADY_SENT");
        assertThat(ADAPTER.sends()).hasSize(3);
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sent).hasSize(5);
        assertThat(approve(next, key()).code()).isEqualTo("SEND_LIMIT_REACHED");
        assertThat(ADAPTER.sent).hasSize(5);
    }

    @Test
    void simultaneousApprovalsSendOnce() {
        prepare(KIND, vendors.getFirst());
        Draft draft = followup(KIND, vendors.getFirst());
        var codes =
                Stream.of(key(), key())
                        .map(k -> CompletableFuture.supplyAsync(() -> approve(draft, k).status()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(codes).containsExactlyInAnyOrder(202, 409);
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void theCommonChecksStillApply() {
        String vendor = vendors.getFirst();
        prepare(KIND, vendor);
        Draft draft = followup(KIND, vendor);
        login("P99999", Role.BUYER);
        assertThat(approve(draft, key()).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(approve(draft, key()).code()).isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        hold("HOLD");
        assertThat(approve(draft, key()).code()).isEqualTo("BUYER_HOLD");
        hold("RESUME");
        ADAPTER.tradable = false;
        assertThat(approve(draft, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        ADAPTER.tradable = true;
        ADAPTER.otherEmail = "other@v14.example";
        assertThat(approve(draft, key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        ADAPTER.otherEmail = null;
        selectVendor();
        assertRefused(draft, "ALREADY_SELECTED");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertRefused(draft, "LINE_CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    /** 구매요청이 삭제됐거나 확인하지 못하면 보내지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"REINQUIRY_MAIL", "NEGOTIATION_MAIL"})
    void isNotSentWithoutConfirmingTheErpLine(String kind) {
        String vendor = vendors.getFirst();
        prepare(kind, vendor);
        Draft draft = followup(kind, vendor);
        ADAPTER.pr = "DELETED";
        assertThat(approve(draft, key()).code()).isEqualTo("LINE_CLOSED");
        for (String mode : List.of("DOWN", "NO_LINE")) {
            ADAPTER.pr = mode;
            assertThat(approve(draft, key()).code()).as(mode).isEqualTo("ERP_UNAVAILABLE");
        }
        assertThat(ADAPTER.sends()).isEmpty();
        ADAPTER.pr = "APPROVED";
        assertThat(approve(draft, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"REINQUIRY_MAIL", "NEGOTIATION_MAIL"})
    void isRefusedWhileTheErpRequestIsClosed(String kind) {
        String vendor = vendors.getFirst();
        prepare(kind, vendor);
        Draft draft = followup(kind, vendor);
        String key = key();
        ADAPTER.pr = "CLOSED";
        var refused = approve(draft, key);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("ERP_NOT_READY");
        assertThat(refused.body().path("error").path("details").get(0).asString())
                .isEqualTo("CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();

        ADAPTER.pr = "APPROVED";
        assertThat(approve(draft, key).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REINQUIRY_MAIL", "NEGOTIATION_MAIL"})
    void doesNotRetryQueuedMailWhileTheErpRequestIsClosed(String kind) {
        String vendor = vendors.getFirst();
        prepare(kind, vendor);
        Draft draft = followup(kind, vendor);
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        var queued = approve(draft, key()).data();
        assertThat(queued.path("status").asString()).isEqualTo("UNKNOWN");
        String execution = queued.path("executionId").asString();
        assertThat(ADAPTER.sends()).hasSize(1);

        ADAPTER.pr = "CLOSED";
        ADAPTER.send = "SENT";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(1);

        ADAPTER.pr = "APPROVED";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(2);
    }

    @Test
    void missingRfqNoRejectionIsEnforcedByAdapter() {
        String vendor = vendors.getFirst();
        prepare(KIND, vendor);
        Draft draft = followup(KIND, vendor);
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL WHERE rfq_vendor_id = ?::uuid")
                .param(vendor)
                .update();
        var rejected = approve(draft, key());
        assertThat(rejected.status()).isEqualTo(202);
        assertThat(rejected.data().path("status").asString()).isEqualTo("REJECTED");
        assertThat(ADAPTER.sent).hasSize(2);
    }

    private void assertRefused(Draft draft, String code) {
        assertThat(approve(draft, key()).code()).isEqualTo(code);
        assertThat(tool(KIND, draft.rfqVendorId()).code()).isEqualTo(code);
        assertThat(
                        call(patch("/api/v1/mail-drafts/" + draft.draftId())
                                        .header("If-Match", draft.hash())
                                        .contentType("application/json")
                                        .content("{\"subject\":\"수정\"}"))
                                .code())
                .isEqualTo(code);
    }

    private int remaining(Draft draft, String mailKind) {
        return read("/api/v1/mail-drafts/" + draft.draftId())
                .data()
                .path("quotaRemaining")
                .path(mailKind)
                .asInt();
    }

    private String vendor(String rfqVendorId) {
        return value(
                "SELECT status || sent_at || erp_rfq_no FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                        + rfqVendorId
                        + "'");
    }
}
