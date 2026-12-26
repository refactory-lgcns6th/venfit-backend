package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** 도담: 담당자가 입력하고 승인한 주소로 보내며 ERP 견적요청 번호가 없다. */
@TestPropertySource(properties = "venfit.erp-type=DODAM")
class DodamMailTests extends RfqApiTest {

    @BeforeEach
    void dodam() {
        ADAPTER.dodam = true;
    }

    private Draft addressed() {
        Draft draft = draft();
        var empty = read("/api/v1/mail-drafts/" + draft.draftId()).data();
        assertThat(empty.path("to").size()).isZero();
        assertThat(empty.path("recipientCheck").asString()).isEqualTo("NOT_APPLICABLE");
        assertThat(approve(draft, key()).code()).isEqualTo("RECIPIENT_NOT_ALLOWED");
        var edited =
                call(patch("/api/v1/mail-drafts/" + draft.draftId())
                                .header("If-Match", draft.hash())
                                .contentType("application/json")
                                .content(
                                        json.writeValueAsString(
                                                Map.of("to", List.of("buyer@vendor.example")))))
                        .data();
        return new Draft(
                draft.rfqVendorId(),
                draft.draftId(),
                edited.path("versionNo").asInt(),
                edited.path("payloadHash").asString());
    }

    @Test
    void sendsToTheAddressTheBuyerApprovedWithoutAnRfqNumber() {
        jdbc.sql("DELETE FROM venfit.tenant_code_map").update();
        Draft draft = addressed();
        var sent = approve(draft, key()).data();
        assertThat(sent.path("status").asString()).isEqualTo("SUCCEEDED");
        var mail = json.readTree(ADAPTER.sends().getFirst().body());
        assertThat(mail.path("to").get(0).asString()).isEqualTo("buyer@vendor.example");
        assertThat(mail.path("rfq").isObject()).isFalse();
        assertThat(count("rfq_vendor WHERE status = 'REPLY_WAIT' AND erp_rfq_no IS NULL"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "tenant_code_map WHERE status = 'CONFIRMED' AND vendor_id = 1014 AND confirmed_by = 'SYSTEM'"))
                .isEqualTo(1);
        // 번호를 채우려고 다시 부르지 않는다.
        assertThat(reconcile(sent.path("executionId").asString()).data().path("status").asString())
                .isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);

        prepare("REINQUIRY_MAIL", draft.rfqVendorId());
        assertThat(
                        approve(followup("REINQUIRY_MAIL", draft.rfqVendorId()), key())
                                .data()
                                .path("status")
                                .asString())
                .isEqualTo("SUCCEEDED");
        assertThat(json.readTree(ADAPTER.sends().getLast().body()).path("to").get(0).asString())
                .isEqualTo("buyer@vendor.example");
    }

    @Test
    void lostResponseIsRecoveredWithTheSameKey() {
        Draft draft = addressed();
        ADAPTER.send = "DROP";
        var lost = approve(draft, key()).data();
        assertThat(lost.path("status").asString()).isEqualTo("UNKNOWN");
        ADAPTER.send = "SENT";
        assertThat(reconcile(lost.path("executionId").asString()).data().path("status").asString())
                .isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sent).hasSize(1);
    }

    @Test
    void approvalAndTradeStatusAreStillRequired() {
        Draft draft = addressed();
        ADAPTER.pr = "WAIT";
        assertThat(approve(draft, key()).code()).isEqualTo("ERP_NOT_READY");
        ADAPTER.pr = "APPROVED";
        ADAPTER.tradable = false;
        assertThat(approve(draft, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        // 사업자등록번호가 둘이라 어느 거래처인지 모르면 거래 상태를 확인할 수 없다.
        ADAPTER.tradable = true;
        jdbc.sql(
                        "INSERT INTO common_mirror.business_registration VALUES ('0000009014', 1014, 900000001)")
                .update();
        assertThat(approve(draft, key()).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void aVendorWithoutARegistrationNumberIsNotEligible() {
        Draft draft = addressed();
        jdbc.sql("DELETE FROM common_mirror.business_registration WHERE vendor_id = 1014").update();
        var refused = approve(draft, key());
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    /** 받는 주소를 ERP와 대조하지 않으므로 사내 도메인을 모르면 뜨지 않는다. */
    @Test
    void doesNotStartWithoutTheInternalDomains() {
        var suppliers = mock(RfqSuppliers.class);
        when(suppliers.dodam()).thenReturn(true);
        assertThatThrownBy(() ->
                        new MailDrafts(null, suppliers, null, null, null, null, null, List.of("")))
                .isInstanceOf(IllegalStateException.class);
    }
}
