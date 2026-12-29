package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** U-021. 품목행 계산은 PurchaseRequestDetailsTests가 확인한다. */
class PurchaseRequestDetailApiTests extends RfqApiTest {

    private static final String PATH =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";

    @Test
    void eachRoleGetsItsOwnFieldsWithTheErpStatus() {
        ADAPTER.pr = "VDF_APPROVED";
        var buyer = read(PATH);
        assertThat(buyer.status()).isEqualTo(200);
        assertThat(buyer.body().has("meta")).isFalse();
        assertThat(buyer.data().path("erpDocStatus").asString()).isEqualTo("Approved");
        assertThat(buyer.data().has("purchaseRequestId")).isTrue();
        assertThat(ADAPTER.calls.getFirst().token()).isEqualTo("token-P20101");

        login("M20101", Role.REQUESTER);
        var requester = read(PATH);
        assertThat(requester.data().path("erpDocStatus").asString()).isEqualTo("Approved");
        assertThat(requester.data().propertyNames())
                .containsExactlyInAnyOrder(
                        "erpPrNo", "status", "erpDocStatus", "stage", "lines", "asOf");

        // 담당 요청이면서 본인 요청이면 담당자 응답이다.
        jdbc.sql("UPDATE venfit.purchase_request SET requester_emp_no = 'P20101'").update();
        login("P20101", Role.BUYER, Role.REQUESTER);
        assertThat(read(PATH).data().has("purchaseRequestId")).isTrue();
    }

    @Test
    void savedContentRemainsWhenErpIsDown() {
        ADAPTER.pr = "DOWN";
        var reply = read(PATH);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("meta").toString())
                .isEqualTo("{\"partial\":true,\"failedSources\":[\"ERP\"]}");
        assertThat(reply.data().path("erpDocStatus").isNull()).isTrue();
        assertThat(reply.data().path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(reply.data().path("lines").size()).isEqualTo(1);
    }

    @Test
    void erpRefusalHidesTheSavedContent() {
        ADAPTER.pr = "FORBIDDEN";
        var reply = read(PATH);
        assertThat(reply.status()).isEqualTo(403);
        assertThat(reply.code()).isEqualTo("ERP_FORBIDDEN");
        assertThat(reply.body().has("data")).isFalse();
    }

    @Test
    void endedLoginAsksToLogInAgain() {
        TempCommon.loginEnded = true;
        try {
            var reply = read(PATH);
            assertThat(reply.status()).isEqualTo(401);
            assertThat(reply.code()).isEqualTo("AUTH_REQUIRED");
        } finally {
            TempCommon.loginEnded = false;
        }
    }

    @Test
    void mixedLineStatusesAreNotReportedAsOne() {
        ADAPTER.pr = "VDF_MIXED";
        var reply = read(PATH);
        assertThat(reply.data().path("erpDocStatus").isNull()).isTrue();
        assertThat(reply.body().has("meta")).isFalse();
    }

    @Test
    void doesNotAskErpBeforeRegistrationOrForOthers() {
        jdbc.sql("UPDATE venfit.purchase_request SET erp_pr_no = NULL, status = 'CONFIRM_WAIT'")
                .update();
        var draft = read(PATH);
        assertThat(draft.status()).isEqualTo(200);
        assertThat(draft.data().path("erpDocStatus").isNull()).isTrue();
        assertThat(draft.body().has("meta")).isFalse();

        login("P99999", Role.BUYER);
        var hidden = read(PATH);
        var missing = read("/api/v1/purchase-requests/" + UUID.randomUUID());
        assertThat(hidden.status()).isEqualTo(404);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(hidden.body().path("error").path("message"))
                .isEqualTo(missing.body().path("error").path("message"));
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void readingAgainChangesNothing() {
        String before = saved();
        read(PATH);
        read(PATH);
        assertThat(saved()).isEqualTo(before);
        assertThat(ADAPTER.calls).hasSize(2).allMatch(c -> "GET".equals(c.method()));
        assertThat(ADAPTER.sent).isEmpty();
    }

    /** U-034 */
    @Test
    void approvalsGiveTheLatestVersionToApprove() {
        Draft first = draft();
        Draft draft = draft(first.rfqVendorId(), "새 제목");
        assertThat(draft.draftId()).isEqualTo(first.draftId());
        assertThat(draft.hash()).isNotEqualTo(first.hash());
        var reply = read("/api/v1/approvals?type=RFQ_MAIL");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data().size()).isEqualTo(1);
        var item = reply.data().path(0);
        assertThat(item.propertyNames())
                .containsExactlyInAnyOrder(
                        "type",
                        "draftId",
                        "purchaseRequestLineId",
                        "vendorId",
                        "vendorName",
                        "versionNo",
                        "payloadHash",
                        "dueAt",
                        "createdAt");
        assertThat(item.path("draftId").asString()).isEqualTo(draft.draftId());
        assertThat(item.path("versionNo").asInt()).isEqualTo(2);
        assertThat(item.path("payloadHash").asString()).isEqualTo(draft.hash());
        assertThat(read("/api/v1/approvals?type=NEGO_TARGET").data().size()).isZero();

        var wrong = read("/api/v1/approvals?type=ALL");
        assertThat(wrong.status()).isEqualTo(400);
        assertThat(wrong.code()).isEqualTo("INVALID_QUERY");
    }

    /** U-020. 거르기와 쪽 나누기는 PurchaseRequestDetailsTests가 확인한다. */
    @Test
    void listReadsSavedValuesOnly() {
        String list = "/api/v1/purchase-requests";
        String before = saved();
        var reply = read(list + "?prNo=0010001046&from=2020-01-01&mine=false");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("meta").path("nextCursor").isNull()).isTrue();
        assertThat(reply.data().size()).isEqualTo(1);
        assertThat(reply.data().path(0).propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestId",
                        "erpPrNo",
                        "status",
                        "registeredAt",
                        "itemNames",
                        "lineCount",
                        "stage",
                        "onHold",
                        "asOf");
        assertThat(read(list + "?prNo=none").data().size()).isZero();
        assertThat(saved()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();

        for (String wrong :
                List.of(
                        "stage=DONE",
                        "from=2026-02-30",
                        "to=20261201",
                        "from=+999999999-12-31",
                        "to=+999999999-12-31",
                        "cursor=x",
                        "cursor=x_y",
                        "limit=0",
                        "limit=101")) {
            var refused = read(list + "?" + wrong);
            assertThat(refused.status()).as(wrong).isEqualTo(400);
            assertThat(refused.code()).as(wrong).isEqualTo("INVALID_QUERY");
        }
        login("P20101", Role.ADMIN);
        assertThat(read(list).status()).isEqualTo(403);
    }

    private String saved() {
        return value(
                """
                SELECT concat_ws('/', (SELECT p.xmin::text || p::text FROM venfit.purchase_request p), (SELECT l.xmin::text || l::text FROM venfit.purchase_request_line l),
                    (SELECT count(*) FROM venfit.execution), (SELECT count(*) FROM venfit.task_run), (SELECT count(*) FROM venfit.work_record))\
                """);
    }
}
