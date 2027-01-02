package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

/** U-075, T-18, U-136, U-076, U-077, U-126 */
class NegotiationTargetTests extends NegotiationApiTest {

    @Test
    void startsWithABlankVersionTheBuyerCanFill() {
        String comparison = compare();
        String key = key();
        var started = negotiate(key, comparison, vendor, vendors.get(1));
        assertThat(started.status()).isEqualTo(202);
        assertThat(negotiate(key, comparison, vendors.get(1), vendor).data())
                .isEqualTo(started.data());
        assertThat(negotiate(key, comparison, vendor).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(status(vendor)).isEqualTo("NEGOTIATING");
        assertThat(status(vendors.get(2))).isEqualTo("QUOTED");
        assertThat(count("work_record WHERE kind = 'STATUS_CHANGED' AND to_status = 'NEGOTIATING'"))
                .isEqualTo(2);

        var blank = versions().getFirst();
        assertThat(blank.path("status").asString()).isEqualTo("CONDITION_WAIT");
        assertThat(blank.path("missingInputs").valueStream().map(n -> n.asString()))
                .containsExactly("targetAmount", "targetDeliveryDate", "targetLeadDays");
        String v1 = blank.path("draftVersionId").asString();
        var noEdits = edit(v1, Map.of());
        assertThat(noEdits.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(noEdits.body().at("/error/details").toString()).isEqualTo("[]");
        var refused = approveTarget(v1, key());
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body().path("error").path("details").size()).isEqualTo(3);

        // 담당자는 범위 밖의 금액도 넣을 수 있다.
        var amountOnly = edit(v1, Map.of("targetAmount", 100000, "note", "대량 구매 예정"));
        assertThat(amountOnly.data().path("versionNo").asInt()).isEqualTo(2);
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("CONDITION_WAIT");
        assertThat(edit(v1, Map.of("targetLeadDays", 7)).code()).isEqualTo("SUPERSEDED");
        var full = edit(id(amountOnly), Map.of("targetLeadDays", 7));
        var latest = versions().getFirst();
        assertThat(latest.path("draftVersionId").asString()).isEqualTo(id(full));
        assertThat(latest.path("status").asString()).isEqualTo("APPROVAL_WAIT");
        assertThat(latest.path("targetAmount").asString()).isEqualTo("100000.00");
        assertThat(latest.path("edited").path("editedBy").asString()).isEqualTo("P20101");
        assertThat(latest.path("edited").path("targetAmount").asString()).isEqualTo("100000.00");
        assertThat(latest.path("proposed").path("targetAmount").isNull()).isTrue();
        assertThat(versions())
                .extracting(v -> v.path("status").asString())
                .containsExactly("APPROVAL_WAIT", "SUPERSEDED", "SUPERSEDED");
        assertThat(
                        count(
                                "work_record WHERE detail::text LIKE '%100000%' OR detail::text LIKE '%대량%'"))
                .isZero();
    }

    @Test
    void acceptsOnlyProposalsInsideTheRange() {
        String comparison = compare();
        assertThat(propose(comparison, 196000, 7).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        negotiate(key(), comparison, vendor);
        assertThat(propose(comparison, 195999, 7).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(propose(comparison, 196001, 7).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(propose(comparison, "196000.5", 7).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(propose(comparison, 196000, 0).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(
                        write(
                                        "/tools/v1/rfq-vendors/" + vendor + "/negotiation-targets",
                                        null,
                                        Map.of(
                                                "quoteComparisonId",
                                                comparison,
                                                "basis",
                                                List.of(
                                                        Map.of(
                                                                "type",
                                                                "MIN_QUOTE",
                                                                "value",
                                                                "1.00",
                                                                "source",
                                                                "유니진공"))))
                                .code())
                .isEqualTo("VALIDATION_FAILED");

        var partial = propose(comparison, 196000, null);
        assertThat(partial.data().path("versionNo").asInt()).isEqualTo(2);
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("CONDITION_WAIT");
        var full = propose(comparison, 196000, 7);
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("APPROVAL_WAIT");
        var edited = edit(id(full), Map.of("targetAmount", 190000));
        var latest = versions().getFirst();
        assertThat(latest.path("proposed").path("targetAmount").asString()).isEqualTo("196000.00");
        assertThat(latest.path("targetAmount").asString()).isEqualTo("190000.00");
        // 같은 제안이 늦게 다시 와도 담당자의 값을 덮지 않는다.
        assertThat(id(propose(comparison, 196000, 7))).isEqualTo(id(edited));
        assertThat(propose(comparison, 196000, 9).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(versions().getFirst().path("draftVersionId").asString()).isEqualTo(id(edited));
    }

    @Test
    void laterProposalDoesNotVoidTheApproval() {
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        String target = id(propose(comparison, 196000, 7));
        assertThat(approveTarget(target, key()).status()).isEqualTo(200);
        assertThat(id(propose(comparison, 196000, 7))).isEqualTo(target);
        assertThat(propose(comparison, 196000, 9).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(
                        value(
                                "SELECT effect_status FROM venfit.approval WHERE draft_version_id = '"
                                        + target
                                        + "'"))
                .isEqualTo("VALID");
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("DONE");
    }

    @Test
    void approvalIsKeptOnceAndVoidedByANewVersion() {
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        String target = id(propose(comparison, 196000, 7));
        String key = key();
        var approvals =
                Stream.of(key, key())
                        .map(k ->
                                CompletableFuture.supplyAsync(
                                        () -> approveTarget(target, k).data()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .distinct()
                        .toList();
        assertThat(approvals).hasSize(1);
        assertThat(approvals.getFirst().path("decision").asString()).isEqualTo("APPROVED");
        assertThat(approveTarget(target, key).data()).isEqualTo(approvals.getFirst());
        assertThat(
                        count(
                                "approval WHERE request_key IS NOT NULL AND draft_version_id = '"
                                        + target
                                        + "'"))
                .isEqualTo(1);
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("DONE");
        assertThat(versions().getFirst().path("approvedBy").asString()).isEqualTo("P20101");

        String next = id(edit(target, Map.of("targetLeadDays", 5)));
        assertThat(draftStatus("NEGO_TARGET")).isEqualTo("APPROVAL_WAIT");
        assertThat(
                        value(
                                "SELECT effect_status FROM venfit.approval WHERE draft_version_id = '"
                                        + target
                                        + "'"))
                .isEqualTo("VOID");
        assertThat(approveTarget(target, key()).code()).isEqualTo("SUPERSEDED");
        // 동시에 승인한 두 요청 중 저장된 쪽의 키
        String used =
                value(
                        "SELECT request_key FROM venfit.approval WHERE draft_version_id = '"
                                + target
                                + "'");
        assertThat(approveTarget(next, used).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(approveTarget(next, key()).status()).isEqualTo(200);
    }

    @Test
    void fallbackResultNeedsAReviewEvenAfterAnEdit() {
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        String target = id(propose(comparison, 196000, 7));
        fallback(target);
        var shown = versions().getFirst();
        assertThat(shown.path("isFallbackModel").asBoolean()).isTrue();
        assertThat(approveTarget(target, key()).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
        assertThat(acknowledge(target, "x").code()).isEqualTo("VERSION_MISMATCH");
        var acked = acknowledge(target, shown.path("payloadHash").asString());
        assertThat(acked.data().path("fallbackAckBy").asString()).isEqualTo("P20101");
        assertThat(acknowledge(target, shown.path("payloadHash").asString()).data())
                .isEqualTo(acked.data());

        String edited = id(edit(target, Map.of("targetLeadDays", 5)));
        assertThat(approveTarget(edited, key()).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
        acknowledge(edited, versions().getFirst().path("payloadHash").asString());
        assertThat(approveTarget(edited, key()).status()).isEqualTo(200);
        login("P99999", Role.BUYER);
        assertThat(acknowledge(target, "x").status()).isEqualTo(404);
    }

    @Test
    void refusesWrongRequests() {
        String comparison = compare();
        jdbc.sql(
                        "UPDATE venfit.quote SET status = 'INCOMPLETE', updated_at = clock_timestamp() WHERE rfq_vendor_id = ?::uuid")
                .param(vendors.get(1))
                .update();
        assertThat(negotiate(key(), comparison, vendor, vendors.get(1)).code())
                .isEqualTo("NO_VALID_QUOTE");
        assertThat(status(vendor)).isEqualTo("QUOTED");
        assertThat(negotiate(key(), comparison, vendor).code()).isEqualTo("REVIEW_VERSION_STALE");
        String next = compare();
        assertThat(negotiate(key(), next).code()).isEqualTo("NO_TARGET_SELECTED");
        assertThat(negotiate(key(), next, LINE).status()).isEqualTo(404);
        String path = "/api/v1/rfq-vendors/" + vendor + "/negotiation-targets";
        login("P99999", Role.BUYER);
        assertThat(List.of(read(path).status(), negotiate(key(), next, vendor).status()))
                .containsOnly(404);
        login("P20101", Role.ADMIN);
        assertThat(List.of(read(path).status(), negotiate(key(), next, vendor).status()))
                .containsOnly(403);
        login("P20101", Role.BUYER);
        negotiate(key(), next, vendor);
        String v1 = versions().getFirst().path("draftVersionId").asString();
        assertThat(edit(v1, Map.of("targetDeliveryDate", "2020-01-01")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(edit(v1, Map.of("targetAmount", 0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(edit(v1, Map.of()).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(edit(LINE, Map.of("targetAmount", 1)).status()).isEqualTo(404);
        selectVendor();
        assertThat(negotiate(key(), next, vendor).code()).isEqualTo("ALREADY_SELECTED");
    }

    /** T-37. 화면 응답에서 승인자와 수정자만 뺀다. */
    @Test
    void agentReadsTargetsWithoutEmployees() {
        target(190000);
        String path = "/rfq-vendors/" + vendor + "/negotiation-targets";
        var screen = read("/api/v1" + path).data();
        var latest = (ObjectNode) screen.path("versions").get(0);
        assertThat(latest.path("approvedBy").asString()).isEqualTo("P20101");
        assertThat(latest.path("edited").path("editedBy").asString()).isEqualTo("P20101");
        for (var version : screen.path("versions")) {
            ((ObjectNode) version).remove("approvedBy");
            if (version.path("edited") instanceof ObjectNode edited) {
                edited.remove("editedBy");
            }
        }
        var tool = read("/tools/v1" + path);
        assertThat(tool.data()).isEqualTo(screen);
        assertThat(tool.body().toString()).doesNotContain("P20101");
        assertThat(tool.data().path("versions").get(0).path("approvedAt").isNull()).isFalse();
        toolLine = UUID.randomUUID().toString();
        assertThat(read("/tools/v1" + path).status()).isEqualTo(404);
    }
}
