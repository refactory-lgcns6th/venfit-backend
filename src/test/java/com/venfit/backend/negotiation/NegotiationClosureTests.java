package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** U-081과 협상 전후의 최종 검토(U-090, U-096) */
class NegotiationClosureTests extends NegotiationApiTest {

    @Test
    void closesOnceAndStopsTheUnsentMail() {
        String target = target(196000);
        Draft mail = mail(writeMail(target, "납기를 7일로 앞당길 수 있는지 알려 주세요."));
        quote(vendor, 190000, 7);
        assertThat(status(vendor)).isEqualTo("NEGOTIATING");
        String key = key();
        var closed =
                Stream.of(key, key())
                        .map(k -> CompletableFuture.supplyAsync(() -> close(vendor, k).data()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .distinct()
                        .toList();
        assertThat(closed).hasSize(1);
        assertThat(closed.getFirst().path("negoClosedBy").asString()).isEqualTo("P20101");
        assertThat(close(vendor, key).data()).isEqualTo(closed.getFirst());
        assertThat(status(vendor)).isEqualTo("QUOTED");
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("CLOSED");
        assertThat(approve(mail, key()).status()).isEqualTo(409);
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(
                        count(
                                "work_record WHERE from_status = 'NEGOTIATING' AND to_status = 'QUOTED' AND detail ->> 'end_reason' = '목표 충족'"))
                .isEqualTo(1);
    }

    @Test
    void anOldRequestDoesNotCloseARestartedNegotiation() {
        negotiate(key(), compare(), vendor);
        String key = key();
        var first = close(vendor, key);
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("CLOSED");
        assertThat(negotiate(key(), compare(), vendor, vendors.get(1)).status()).isEqualTo(202);
        assertThat(close(vendor, key).data()).isEqualTo(first.data());
        assertThat(status(vendor)).isEqualTo("NEGOTIATING");
        assertThat(close(vendors.get(1), key).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(close(vendor, key()).data()).isNotEqualTo(first.data());
        assertThat(status(vendor)).isEqualTo("QUOTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"STARTED", "UNKNOWN"})
    void waitsForTheMailBeingSent(String sending) {
        String target = target(196000);
        approve(mail(writeMail(target, "납기를 7일로 앞당길 수 있는지 알려 주세요.")), key());
        jdbc.sql(
                        "UPDATE venfit.execution SET status = ? WHERE target_id IN (SELECT n.draft_version_id FROM venfit.draft_version n JOIN venfit.draft d USING (draft_id) WHERE d.kind = 'NEGOTIATION_MAIL')")
                .param(sending)
                .update();
        assertThat(close(vendor, key()).code()).isEqualTo("SEND_IN_PROGRESS");
        assertThat(status(vendor)).isEqualTo("NEGOTIATING");
    }

    /** 보내는 중에 철회를 요청해도 결과가 나올 때까지 기다린다. 오래 멈춘 발송은 기다리지 않는다. */
    @Test
    void waitsForTheMailBeingSentEvenAfterARevokeRequest() {
        String target = target(196000);
        String approval =
                approve(mail(writeMail(target, "납기를 7일로 앞당길 수 있는지 알려 주세요.")), key())
                        .data()
                        .path("approvalId")
                        .asString();
        jdbc.sql(
                        "UPDATE venfit.execution SET status = 'STARTED', external_ref = NULL WHERE approval_id = ?::uuid")
                .param(approval)
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'EXECUTING' WHERE kind = 'NEGOTIATION_MAIL'")
                .update();
        assertThat(
                        write(
                                        "/api/v1/mail-approvals/" + approval + "/revoke",
                                        null,
                                        Map.of("reason", "보내지 않음"))
                                .code())
                .isEqualTo("ALREADY_SENT");
        assertThat(count("work_record WHERE detail ->> 'revoke_requested' = 'true'")).isEqualTo(1);
        assertThat(edit(target, Map.of("targetLeadDays", 5)).code()).isEqualTo("SEND_IN_PROGRESS");
        assertThat(close(vendor, key()).code()).isEqualTo("SEND_IN_PROGRESS");
        jdbc.sql(
                        "UPDATE venfit.execution SET started_at = now() - interval '11 minutes' WHERE approval_id = ?::uuid")
                .param(approval)
                .update();
        assertThat(close(vendor, key()).status()).isEqualTo(200);
    }

    /** 철회를 요청해 다시 보내지도 확인하지도 못하는 메일 때문에 협상이 끝나지 않는 일은 없다. */
    @Test
    void doesNotWaitForAnUnconfirmedMailTheBuyerRevoked() {
        String target = target(196000);
        ADAPTER.send = "DROP";
        String approval =
                approve(mail(writeMail(target, "납기를 7일로 앞당길 수 있는지 알려 주세요.")), key())
                        .data()
                        .path("approvalId")
                        .asString();
        assertThat(close(vendor, key()).code()).isEqualTo("SEND_IN_PROGRESS");
        assertThat(
                        write(
                                        "/api/v1/mail-approvals/" + approval + "/revoke",
                                        null,
                                        Map.of("reason", "보내지 않음"))
                                .code())
                .isEqualTo("ALREADY_SENT");
        assertThat(edit(target, Map.of("targetLeadDays", 5)).status()).isEqualTo(200);
        assertThat(close(vendor, key()).status()).isEqualTo(200);
        assertThat(status(vendor)).isEqualTo("QUOTED");
    }

    /** 도담은 보냈는지 모르거나 찾지 못한 메일도 요청 키를 번호로 돌려준다. 그 번호 때문에 협상이 막히지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"LOST", "UNKNOWN"})
    void aMailThatWasNeverFoundDoesNotKeepTheNegotiationWaiting(String result) {
        String target = target(196000);
        ADAPTER.dodam = true;
        ADAPTER.contactDirectorySupported = false;
        ADAPTER.send = result;
        var sent = approve(mail(writeMail(target, "납기를 7일로 앞당길 수 있는지 알려 주세요.")), key()).data();
        jdbc.sql("UPDATE venfit.execution SET last_checked_at = NULL").update();
        var checked = reconcile(sent.path("executionId").asString()).data();
        assertThat(checked.path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(checked.path("lastCheckedAt").isString()).isTrue();
        write(
                "/api/v1/mail-approvals/" + sent.path("approvalId").asString() + "/revoke",
                null,
                Map.of("reason", "보내지 않음"));
        assertThat(close(vendor, key()).status()).isEqualTo(200);
    }

    @Test
    void refusesWrongRequests() {
        assertThat(close(vendor, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        negotiate(key(), compare(), vendor);
        String path = "/api/v1/rfq-vendors/" + vendor + "/negotiation-closure";
        assertThat(write(path, key(), Map.of("endReason", " ")).code())
                .isEqualTo("REASON_REQUIRED");
        assertThat(write(path, key(), Map.of()).code()).isEqualTo("REASON_REQUIRED");
        login("P99999", Role.BUYER);
        assertThat(close(vendor, key()).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(close(vendor, key()).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.quote SET status = 'INCOMPLETE' WHERE rfq_vendor_id = ?::uuid")
                .param(vendor)
                .update();
        assertThat(close(vendor, key()).status()).isEqualTo(200);
        assertThat(status(vendor)).isEqualTo("QUOTE_REVIEW");
    }

    /** 검토판을 만든 뒤 협상을 시작하면 그 검토판으로는 선정하지 못한다. */
    @Test
    void aReviewMadeBeforeTheNegotiationIsNeverSelectable() {
        String comparison = compare();
        String old = review(comparison).data().path("quoteComparisonId").asString();
        assertThat(old).isNotEmpty();
        assertThat(count("task_run WHERE task = 'FINAL_REVIEW'")).isEqualTo(1);
        negotiate(key(), comparison, vendor);
        assertThat(select(old).code()).isEqualTo("REVIEW_VERSION_STALE");
        assertThat(review(compare()).code()).isEqualTo("NEGOTIATION_NOT_CLOSED");
        close(vendor, key());
        assertThat(select(old).code()).isEqualTo("REVIEW_VERSION_STALE");
        assertThat(compare()).isEqualTo(comparison);
        var next = review(comparison);
        assertThat(next.status()).isEqualTo(200);
        assertThat(next.data().path("quoteComparisonId").asString()).isNotEqualTo(old);
        assertThat(count("task_run WHERE task = 'FINAL_REVIEW'")).isEqualTo(2);
    }

    private Reply close(String rfqVendorId, String key) {
        return write(
                "/api/v1/rfq-vendors/" + rfqVendorId + "/negotiation-closure",
                key,
                Map.of("endReason", "목표 충족"));
    }

    /** U-090 */
    private Reply review(String comparison) {
        return write(
                LINES + "/final-reviews",
                key(),
                Map.of(
                        "basisQuoteComparisonId",
                        comparison,
                        "earlyDecision",
                        Map.of("reason", "납기가 급함")));
    }

    /** U-096 */
    private Reply select(String reviewId) {
        return write(
                LINES + "/erp-transfers",
                key(),
                Map.of(
                        "quoteComparisonId",
                        reviewId,
                        "rfqVendorId",
                        vendor,
                        "selectionReason",
                        "최저가",
                        "draftId",
                        UUID.randomUUID(),
                        "versionNo",
                        1,
                        "approvedPayloadHash",
                        "x"));
    }
}
