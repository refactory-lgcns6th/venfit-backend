package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** U-078과 협상 메일의 T-14, U-052~U-054 */
class NegotiationMailTests extends NegotiationApiTest {

    private static final String DELIVERY = "납기를 7일로 앞당길 수 있는지 알려 주세요.";

    @Test
    void isWrittenOnlyFromAnApprovedTargetAndSent() {
        negotiate(key(), compare(), vendor);
        String draftTarget =
                id(
                        edit(
                                versions().getFirst().path("draftVersionId").asString(),
                                Map.of("targetAmount", 196000, "targetLeadDays", 7)));
        assertThat(requestMail(draftTarget, key()).code()).isEqualTo("TARGET_NOT_APPROVED");
        approveTarget(draftTarget, key());
        String key = key();
        var requested = requestMail(draftTarget, key);
        assertThat(requested.status()).isEqualTo(202);
        assertThat(requestMail(draftTarget, key).data()).isEqualTo(requested.data());
        assertThat(value("SELECT payload FROM venfit.task_run WHERE task = 'NEGOTIATION_DRAFT'"))
                .contains(draftTarget, requested.data().path("draftId").asString());
        login("P99999", Role.BUYER);
        assertThat(requestMail(draftTarget, key()).status()).isEqualTo(404);
        login("P20101", Role.BUYER);

        assertThat(writeMail(LINE, DELIVERY).code()).isEqualTo("TARGET_NOT_APPROVED");
        Draft mail = mail(writeMail(draftTarget, DELIVERY));
        assertThat(shown(mail).path("basisDraftVersionId").asString()).isEqualTo(draftTarget);
        assertThat(shown(mail).path("priceCutRequested").asBoolean()).isFalse();
        assertThat(approve(mail, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
        assertThat(status(vendor)).isEqualTo("NEGOTIATING");
        assertThat(shown(mail).path("quotaRemaining").path("NEGOTIATION").asInt()).isEqualTo(2);
        assertThat(requestMail(draftTarget, key()).data().path("draftId").asString())
                .isNotEqualTo(mail.draftId());
    }

    @Test
    void aChangedTargetStopsTheMail() {
        String target = target(196000);
        Draft mail = mail(writeMail(target, DELIVERY));
        String next = id(edit(target, Map.of("targetLeadDays", 5)));
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("SUPERSEDED");
        assertThat(approve(mail, key()).code()).isEqualTo("TARGET_NOT_APPROVED");
        assertThat(requestMail(target, key()).code()).isEqualTo("TARGET_NOT_APPROVED");
        assertThat(writeMail(target, DELIVERY).status()).isEqualTo(404);
        approveTarget(next, key());
        requestMail(next, key());
        assertThat(writeMail(target, DELIVERY).code()).isEqualTo("TARGET_NOT_APPROVED");
        assertThat(approve(mail(writeMail(next, DELIVERY)), key()).status()).isEqualTo(202);
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    /** 승인하는 동안 목표가 바뀌면 보내지 않는다. */
    @Test
    void theTargetIsCheckedAgainRightBeforeSending() {
        String target = target(196000);
        Draft mail = mail(writeMail(target, DELIVERY));
        jdbc.sql(
                        """
                        CREATE FUNCTION venfit.test_void() RETURNS trigger LANGUAGE plpgsql AS
                        'BEGIN UPDATE venfit.approval SET effect_status = ''VOID'' WHERE draft_version_id = (SELECT basis_draft_version_id FROM venfit.draft WHERE draft_id = NEW.draft_id); RETURN NEW; END'\
                        """)
                .update();
        try {
            jdbc.sql(
                            """
                            CREATE TRIGGER test_void AFTER UPDATE ON venfit.draft FOR EACH ROW WHEN (NEW.status = 'EXECUTING') EXECUTE FUNCTION venfit.test_void()\
                            """)
                    .update();
            assertThat(approve(mail, key()).data().path("status").asString()).isEqualTo("REJECTED");
        } finally {
            jdbc.sql("DROP FUNCTION venfit.test_void() CASCADE").update();
        }
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(
                        value(
                                "SELECT result ->> 'code' FROM venfit.execution WHERE status = 'REJECTED'"))
                .isEqualTo("TARGET_NOT_APPROVED");
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("SUPERSEDED");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "한결세라믹은 더 빠릅니다.",
                "한결 세라믹 기준",
                "다른 곳은 208,000원입니다.",
                "２０８，０００원",
                "개당 101000원",
                "20만 8천 원",
                "20만8천원",
                "20만 8000원",
                "208천원",
                "20.8만원",
                "208 000원",
                "208.000원",
                "수량 2 208 000원"
            })
    void neverMentionsAnotherVendorOrItsAmounts(String body) {
        String target = target(196000);
        var rejected = writeMail(target, body);
        assertThat(rejected.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(rejected.body().at("/error/details").toString())
                .isEqualTo("[{\"field\":\"body\"}]");
        Draft mail = mail(writeMail(target, "보내 주신 견적 196,000원, 개당 98,000원을 확인했습니다. 유니진공 담당자님께."));
        assertThat(mail.versionNo()).isEqualTo(1);
        assertThat(edit(mail, body).code()).isEqualTo("VALIDATION_FAILED");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    한결세라믹 견적 | 208000원입니다. | [{"field":"subject"},{"field":"body"}]
                    208000원 견적 | 한결세라믹입니다. | [{"field":"subject"},{"field":"body"}]
                    한결세라믹 견적 | 납기 문의 | [{"field":"subject"}]
                    납기 문의 | 208000원입니다. | [{"field":"body"}]
                    한결 | 세라믹 견적 | []
                    """)
    void reportsEveryFieldContainingAnotherVendorNameOrAmount(
            String subject, String body, String expectedDetails) {
        var rejected = writeMail(target(196000), subject, body);
        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(rejected.body().at("/error/details").toString()).isEqualTo(expectedDetails);
    }

    /** 업체 이름이 세금 표현이나 흔한 영문·숫자와 같을 수 있다. */
    @ParameterizedTest
    @CsvSource({
        "유니진공, VAT, VAT 별도입니다., true",
        "유니진공, VAT, VAT포함, true",
        "유니진공, VAT, vat 별도, true",
        "유니진공, VAT, vat 는 별도입니다., true",
        "유니진공, VAT, VAT 미포함, true",
        "유니진공, VAT, VAT 불포함, true",
        "유니진공, VAT, VAT 제외, true",
        "유니진공, VAT, VAT 10%, true",
        "유니진공, VAT, 부가세(VAT), true",
        "유니진공, VAT, ＶＡＴ 별도, true",
        "유니진공, VAT, VAT사 견적보다, false",
        "유니진공, VAT, VAT 별도이며 VAT 견적보다, false",
        "유니진공, LS, TOOLS 납기, true",
        "유니진공, LS, LS 견적, false",
        "유니진공, LS, L S 견적, false",
        "유니진공, LS, LS VAT 별도, false",
        "유니진공, LS, LS는 빠릅니다., false",
        "유니진공, 100, 수량 100개, true",
        "유니진공, A.B(C, AXB(C 규격, true",
        "유니진공, A.B(C, A.B (C 견적, false",
        "(주)유니 LS, LS, 유 니LS 담당자님께, true",
        "(주)유니 LS, LS, 유니LS 담당자님께 LS 견적, false",
        "유니진공, VAT, '부가가치세(VAT)', true",
        "유니진공, VAT, 'VAT(10%) 별도', true",
        "유니진공, VAT, 'VAT 10% 별도', true",
        "유니진공, VAT, 'VAT가 포함된 금액', true",
        "유니진공, VAT, 'VAT 포함 금액입니다', true",
        "유니진공, VAT, '금액(VAT 10%) 기준', true",
        "유니진공, VAT, 'VAT 10%\n감사합니다.', true",
        "유니진공, VAT, 'VAT 별도\n업체명: 유니진공', true",
        "유니진공, VAT, 'VAT 별도 사양입니다.', false",
        "유니진공, VAT, 'VAT 제외한 업체', false",
        "유니진공, VAT, 'VAT를 제외한 다른 업체', false",
        "유니진공, VAT, 'VAT 제외한 다른\n업체', false",
        "유니진공, VAT, 'VAT 포함 업체 3곳', false",
        "유니진공, VAT, 'VAT 포함 3사', false",
        "유니진공, VAT, 'VAT가 포함된 업체들', false",
        "유니진공, VAT, 'VAT 10% 저렴', false",
        "유니진공, VAT, 'VAT(10%) 저렴', false",
        "유니진공, VAT, 'VAT보다 10%', false",
        "유니진공, 100, '100사의 견적', false",
        "유니진공, 100, '100 업체', false",
        "유니진공, 100, '100 회사', false",
        "유니진공, 100, '100원', true",
        "유니진공, 100, '1100사', true",
        "유니진공, 100, '100사이즈', true",
        "유니진공, LS, 'LSCo., Ltd. 견적보다', false",
        "유니진공, LS, 'LSInc. 견적', false",
        "유니진공, LS, 'LSCorp 견적', false",
        "유니진공, LS, 'LSCoLtd 견적', false",
        "유니진공, LS, 'LScope 규격', true",
        "유니진공, VAT, 'VAT를 제외하고 나머지 두 공급처에 견적을 요청했습니다', false",
        "유니진공, VAT, 'VAT 제외하면 가장 빠릅니다', false",
        "유니진공, VAT, 'VAT 제외한\n업체', false",
        "유니진공, VAT, 'VAT 10% 적용', true",
        "유니진공, VAT, 'VAT 10% 부과', true",
        "유니진공, VAT, 'VAT 10%로 계산했습니다', true",
        "유니진공, VAT, 'VAT 미포함이고 배송 포함입니다.', true",
        "유니진공, VAT, 'VAT 제외한 단가', true",
        "유니진공, 100, '(주)100 납기', false",
        "유니진공, 100, '㈜100의 납기', false",
        "유니진공, 100, '100 견적보다', false",
        "유니진공, 100, '100의 견적보다', false",
        "유니진공, 100, '수량: 100\n회사명: 유니진공', true",
        "유니진공, 100, '품번 AB100 업체 보유 재고', true",
        "유니진공, 100, '유니진공(주) 100개', true",
        "유니진공, VAT, '납품업체: VAT\n10% 적용', false",
        "유니진공, VAT, '납품업체: VAT\n별도 문의', false",
        "유니진공, VAT, '납품업체: VAT\n별도', false"
    })
    void vendorNamesAreToldApartFromOrdinaryWords(
            String mine, String other, String body, boolean allowed) {
        jdbc.sql(
                        "UPDATE common_mirror.vendor SET vendor_name = CASE vendor_id WHEN 1014 THEN ? ELSE ? END WHERE vendor_id IN (1014, 1001)")
                .params(mine, other)
                .update();
        var written = writeMail(target(196000), body);
        assertThat(written.status()).isEqualTo(allowed ? 200 : 422);
        assertThat(written.code()).isEqualTo(allowed ? "" : "VALIDATION_FAILED");
    }

    @Test
    void aLongRepeatedSuffixIsHandled() {
        jdbc.sql("UPDATE common_mirror.vendor SET vendor_name = 'LS' WHERE vendor_id = 1001")
                .update();
        assertThat(writeMail(target(196000), "LS" + "co".repeat(8000)).status()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({
        "196000, 납기를 7일로 맞춰 주세요., false",
        "196000, 단가 인하를 부탁드립니다., true",
        "196000, 견적 금액을 조금 낮춰 주세요., true",
        "190000, 납기를 7일로 맞춰 주세요., true",
        "196000, '견적 금액을 180,000원으로 맞춰 주세요.', true",
        "196000, '180,000원에 가능할까요?', true",
        "196000, 180000으로 부탁드립니다., true",
        "196000, 18만원에 부탁드립니다., true",
        "196000, 단가를 5% 빼 주세요., true",
        "196000, 5프로만 부탁드립니다., true",
        "196000, 조금 더 싸게 부탁드립니다., true",
        "196000, D/C 부탁드립니다., true",
        "196000, 확인하여 주시면 감사하겠습니다. MAT-100110 (DC 24V) 구매요청 0010001046, false"
    })
    void priceCutIsDecidedByCode(int amount, String body, boolean expected) {
        Draft mail = mail(writeMail(target(amount), body));
        assertThat(shown(mail).path("priceCutRequested").asBoolean()).isEqualTo(expected);
        var sent = approve(mail, key());
        assertThat(expected ? sent.code() : sent.data().path("status").asString())
                .isEqualTo(expected ? "LEGAL_REVIEW_REQUIRED" : "SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(expected ? 0 : 1);
        if (!expected) {
            return;
        }
        edit(mail, "할인을 부탁드립니다.");
        assertThat(shown(mail).path("priceCutRequested").asBoolean()).isTrue();
    }

    /** 내용을 바꾸지 않고 다시 저장해도 확인하지 않은 법률 위험은 건너뛰지 못한다. */
    @Test
    void savingARejectedMailAgainKeepsTheRiskAcknowledgement() {
        Draft mail = mail(writeMail(target(190000), "단가 인하를 부탁드립니다."));
        jdbc.sql(
                        "UPDATE venfit.draft_version SET legal_review = '{\"requiresRiskAck\": true}' WHERE draft_id = ?::uuid")
                .param(mail.draftId())
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'ACK_WAIT' WHERE draft_id = ?::uuid")
                .param(mail.draftId())
                .update();
        assertThat(
                        write(
                                        "/api/v1/mail-drafts/" + mail.draftId() + "/reject",
                                        null,
                                        Map.of("reason", "다시 검토"))
                                .status())
                .isEqualTo(200);
        assertThat(edit(mail, "단가 인하를 부탁드립니다.").status()).isEqualTo(200);
        assertThat(draftStatus("NEGOTIATION_MAIL")).isEqualTo("ACK_WAIT");
        assertThat(
                        write(
                                        "/api/v1/mail-drafts/"
                                                + mail.draftId()
                                                + "/legal-review/acknowledge",
                                        null,
                                        Map.of(
                                                "versionNo",
                                                mail.versionNo(),
                                                "payloadHash",
                                                mail.hash()))
                                .status())
                .isEqualTo(200);
        assertThat(approve(mail, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
    }

    /** 결과를 모르는 메일은 같은 목표로 다시 확인해야 하므로 그동안 목표를 바꾸지 못한다. */
    @Test
    void theTargetCannotChangeWhileTheMailResultIsUnknown() {
        String target = target(196000);
        Draft mail = mail(writeMail(target, DELIVERY));
        ADAPTER.send = "UNKNOWN";
        String execution = approve(mail, key()).data().path("executionId").asString();
        assertThat(edit(target, Map.of("targetLeadDays", 5)).code()).isEqualTo("SEND_IN_PROGRESS");
        assertThat(
                        propose(
                                        value(
                                                "SELECT quote_comparison_id FROM venfit.draft WHERE kind = 'NEGO_TARGET'"),
                                        null,
                                        5)
                                .code())
                .isEqualTo("SEND_IN_PROGRESS");
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(edit(target, Map.of("targetLeadDays", 5)).status()).isEqualTo(200);
    }

    @Test
    void fallbackMailNeedsAReviewBeforeSending() {
        Draft mail = mail(writeMail(target(196000), DELIVERY));
        var shown = shown(mail);
        fallback(shown.path("draftVersionId").asString());
        assertThat(shown(mail).path("isFallbackModel").asBoolean()).isTrue();
        assertThat(approve(mail, key()).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
        acknowledge(shown.path("draftVersionId").asString(), mail.hash());
        assertThat(shown(mail).path("fallbackAckAt").isNull()).isFalse();
        assertThat(approve(mail, key()).status()).isEqualTo(202);
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void theFourthDraftIsRefused() {
        String target = target(196000);
        for (int i = 0; i < 3; i++) {
            requestMail(target, key());
            approve(mail(writeMail(target, DELIVERY)), key());
        }
        assertThat(requestMail(target, key()).code()).isEqualTo("SEND_LIMIT_REACHED");
        assertThat(ADAPTER.sends()).hasSize(3);
    }

    private Reply edit(Draft mail, String body) {
        return call(
                patch("/api/v1/mail-drafts/" + mail.draftId())
                        .header("If-Match", mail.hash())
                        .contentType("application/json")
                        .content(json.writeValueAsString(Map.of("body", body))));
    }
}
