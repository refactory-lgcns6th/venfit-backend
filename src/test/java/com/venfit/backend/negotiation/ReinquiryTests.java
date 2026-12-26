package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** U-074 */
class ReinquiryTests extends NegotiationApiTest {

    @Test
    void reusesTheOpenDraftForNewFieldsAndKeepsTheFirstResultPerKey() {
        String key = key();
        var first = reinquire(key, vendor, "leadTimeDays", "moq");
        assertThat(first.status()).isEqualTo(202);
        String draftId = first.data().path("draftId").asString();
        assertThat(reinquire(key, vendor, "moq", "leadTimeDays").data()).isEqualTo(first.data());
        assertThat(reinquire(key, vendor, "moq").code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(value("SELECT payload FROM venfit.task_run WHERE task = 'REINQUIRY_DRAFT'"))
                .contains(draftId, vendor, "leadTimeDays");

        var written = followup("REINQUIRY_MAIL", vendor);
        assertThat(written.draftId()).isEqualTo(draftId);
        assertThat(reinquire(key(), vendor, "validUntil").data().path("draftId").asString())
                .isEqualTo(draftId);
        assertThat(
                        value(
                                "SELECT context -> 'missingFields' FROM venfit.draft WHERE kind = 'REINQUIRY_MAIL'"))
                .isEqualTo("[\"validUntil\"]");
        // 앞에 쓴 글은 새 누락 항목을 담지 않으므로 승인할 수 없다.
        assertThat(approve(written, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(
                        approve(followup("REINQUIRY_MAIL", vendor), key())
                                .data()
                                .path("status")
                                .asString())
                .isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(reinquire(key(), vendor, "moq").data().path("draftId").asString())
                .isNotEqualTo(draftId);
    }

    @Test
    void refusesWrongRequests() {
        assertThat(reinquire(key(), vendor).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(reinquire(key(), vendor, "price").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(reinquire("short", vendor, "moq").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(reinquire(key(), LINE, "moq").status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(reinquire(key(), vendor, "moq").status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(reinquire(key(), vendor, "moq").status()).isEqualTo(403);
        login("P20101", Role.BUYER);

        jdbc.sql("UPDATE venfit.rfq_vendor SET last_reply_at = NULL WHERE rfq_vendor_id = ?::uuid")
                .param(vendors.get(1))
                .update();
        assertThat(reinquire(key(), vendors.get(1), "moq").code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        for (int i = 0; i < 3; i++) {
            reinquire(key(), vendor, "moq");
            approve(followup("REINQUIRY_MAIL", vendor), key());
        }
        var fourth = reinquire(key(), vendor, "moq");
        assertThat(fourth.status()).isEqualTo(429);
        assertThat(fourth.code()).isEqualTo("SEND_LIMIT_REACHED");
        assertThat(reinquire(key(), vendors.get(2), "moq").status()).isEqualTo(202);

        selectVendor();
        assertThat(reinquire(key(), vendors.get(2), "moq").code()).isEqualTo("ALREADY_SELECTED");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(reinquire(key(), vendors.get(2), "moq").code()).isEqualTo("LINE_CLOSED");
    }

    @Test
    void simultaneousRequestsMakeOneDraft() {
        var ids =
                Stream.of(key(), key())
                        .map(k ->
                                CompletableFuture.supplyAsync(() ->
                                        reinquire(k, vendor, "moq")
                                                .data()
                                                .path("draftId")
                                                .asString()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .distinct()
                        .toList();
        assertThat(ids).hasSize(1);
        assertThat(count("draft WHERE kind = 'REINQUIRY_MAIL'")).isEqualTo(1);
    }

    private Reply reinquire(String key, String rfqVendorId, String... fields) {
        return write(
                LINES + "/reinquiries",
                key,
                Map.of("rfqVendorId", rfqVendorId, "missingFields", List.of(fields)));
    }
}
