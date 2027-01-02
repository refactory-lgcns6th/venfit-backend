package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.node.ObjectNode;

/** T-14, U-051, U-052 */
class MailDraftTests extends RfqApiTest {

    @Test
    void serverFillsRecipientAndAddsVersions() {
        Draft first = draft();
        var tool =
                Map.of(
                        "kind",
                        "RFQ_MAIL",
                        "rfqVendorId",
                        first.rfqVendorId(),
                        "subject",
                        "고친 제목",
                        "body",
                        BODY,
                        "attachments",
                        List.of(),
                        "to",
                        List.of("attacker@evil.example"));
        var second = write("/tools/v1/mail-drafts", null, tool);
        assertThat(second.data().path("draftId").asString()).isEqualTo(first.draftId());
        assertThat(second.data().path("versionNo").asInt()).isEqualTo(2);

        var view = read("/api/v1/mail-drafts/" + first.draftId());
        assertThat(view.etag()).isEqualTo("\"" + view.data().path("payloadHash").asString() + "\"");
        assertThat(view.data().path("to").get(0).asString()).isEqualTo("sales@v14.example");
        assertThat(view.data().path("recipientCheck").asString()).isEqualTo("MATCHED");
        assertThat(view.data().path("isFallbackModel").isBoolean()).isTrue();
        assertThat(view.data().path("quotaRemaining").path("REMINDER").asInt()).isEqualTo(3);
        assertThat(view.data().path("status").asString()).isEqualTo("APPROVAL_WAIT");
        assertThat(
                        read("/api/v1/mail-drafts/" + first.draftId() + "?versionNo=1")
                                .data()
                                .path("payloadHash")
                                .asString())
                .isEqualTo(first.hash());
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("DRAFT_APPROVAL_WAIT");
    }

    @Test
    void recipientIsCheckedOnEveryRead() {
        String path = "/api/v1/mail-drafts/" + draft().draftId();
        ADAPTER.otherEmail = "SALES@V14.example";
        assertThat(recipientCheck(path)).isEqualTo("MATCHED");
        ADAPTER.otherEmail = "new@v14.example";
        assertThat(recipientCheck(path)).isEqualTo("EMAIL_NOT_MATCHED");
        ADAPTER.registered = false;
        assertThat(recipientCheck(path)).isEqualTo("VENDOR_NOT_REGISTERED");
        ADAPTER.supplierDown = true;
        assertThat(recipientCheck(path)).isEqualTo("CHECK_FAILED");
    }

    private String recipientCheck(String path) {
        return read(path).data().path("recipientCheck").asString();
    }

    @Test
    void rejectsWrongDrafts() {
        String vendor = request(1014L).getFirst();
        assertThat(tool(vendor, "kind", "OTHER_MAIL").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(tool(vendor, "kind", "REMINDER_MAIL").status()).isEqualTo(404);
        assertThat(tool(vendor, "subject", "제목\r\nBcc: x@x.example").code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(tool(vendor, "subject", "제\0목").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(tool(vendor, "subject", "제\n목").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(tool(vendor, "body", "첫 줄\n본\0문").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(
                        tool(vendor, "attachments", List.of(Map.of("rawDocId", UUID.randomUUID())))
                                .code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(tool(UUID.randomUUID().toString(), "kind", "RFQ_MAIL").status()).isEqualTo(404);
        var other =
                MockMvcRequestBuilders.post("/tools/v1/mail-drafts")
                        .header("X-Pr-Line-Id", UUID.randomUUID())
                        .contentType("application/json")
                        .content(json.writeValueAsString(body(vendor)));
        assertThat(call(other).status()).isEqualTo(404);
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT'").update();
        assertThat(tool(vendor, "kind", "RFQ_MAIL").code()).isEqualTo("RFQ_ALREADY_SENT");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(tool(vendor, "kind", "RFQ_MAIL").code()).isEqualTo("LINE_CLOSED");
        assertThat(count("draft")).isZero();
    }

    private Reply tool(String vendor, String field, Object value) {
        var body = new HashMap<>(body(vendor));
        body.put(field, value);
        return write("/tools/v1/mail-drafts", null, body);
    }

    private static Map<String, Object> body(String vendor) {
        return Map.of("kind", "RFQ_MAIL", "rfqVendorId", vendor, "subject", "견적 요청", "body", BODY);
    }

    @Test
    void showsRfqToItsBuyerOnly() {
        Draft draft = draft();
        String rfq = "/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq");
        var data = read(rfq).data();
        assertThat(data.path("snapshot").propertyNames())
                .containsExactlyInAnyOrder(
                        "itemName", "erpItemCode", "specs", "qty", "uom", "requestedDeliveryDate");
        assertThat(data.path("conditions").path("paymentTerms").asString()).isEqualTo("월말 60일");
        assertThat(data.path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(data.path("replyDeadline").asString()).endsWith("Z");
        var vendor = data.path("vendors").get(0);
        assertThat(vendor.path("vendorName").asString()).isEqualTo("유니진공");
        assertThat(vendor.path("sentCounts").path("REMINDER").asInt(-1)).isZero();
        assertThat(vendor.path("drafts").get(0).path("draftId").asString())
                .isEqualTo(draft.draftId());
        login("P99999", Role.BUYER);
        assertThat(read(rfq).status()).isEqualTo(404);
        assertThat(read("/api/v1/mail-drafts/" + draft.draftId()).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(read(rfq).code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void unconfirmedVendorHasNoDraftAndNoDeadline() {
        select(1014, 1001);
        String chosen = value("SELECT rfq_vendor_id FROM venfit.rfq_vendor WHERE vendor_id = 1014");
        String other = value("SELECT rfq_vendor_id FROM venfit.rfq_vendor WHERE vendor_id = 1001");
        String rfq = "/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq");
        assertThat(tool(chosen, "kind", "RFQ_MAIL").code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(read(rfq).data().path("replyDeadline").isNull()).isTrue();
        assertThat(read(rfq).data().path("vendors").valueStream())
                .hasSize(2)
                .allMatch(v -> v.path("replyDeadline").isNull());

        request(1014L);
        assertThat(tool(chosen, "kind", "RFQ_MAIL").status()).isEqualTo(200);
        assertThat(tool(other, "kind", "RFQ_MAIL").code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(count("draft")).isEqualTo(1);
        var data = read(rfq).data();
        assertThat(data.path("replyDeadline").asString()).endsWith("Z");
        assertThat(data.path("vendors").valueStream())
                .hasSize(2)
                .allMatch(v ->
                        v.path("replyDeadline").isNull() == (v.path("vendorId").asLong() == 1001));
    }

    /** 같은 품목행의 끝난 견적요청에서 확정한 기록은 새 견적요청에 쓰지 않는다. */
    @Test
    void earlierRfqDoesNotConfirmTheNextOne() {
        request(1014L);
        jdbc.sql("UPDATE venfit.rfq SET status = 'CLOSED'").update();
        select(1014);
        String vendor =
                value(
                        "SELECT v.rfq_vendor_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE r.status = 'OPEN'");
        assertThat(tool(vendor, "kind", "RFQ_MAIL").code()).isEqualTo("VENDOR_NOT_ELIGIBLE");
    }

    /** T-35. 화면 응답에서 다른 업체만 뺀다. */
    @Test
    void agentSeesOnlyItsVendorOfTheRfq() {
        List<String> vendors = request(1014L, 1001L);
        draft(vendors.getFirst(), "견적 요청");
        String path = "/tools/v1/rfq-vendors/" + vendors.getFirst() + "/rfq";
        var screen =
                (ObjectNode) read("/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq")).data();
        var own =
                screen.path("vendors")
                        .valueStream()
                        .filter(v -> v.path("rfqVendorId").asString().equals(vendors.getFirst()))
                        .toList();
        assertThat(screen.path("vendors")).hasSize(2);
        screen.putArray("vendors").addAll(own);
        assertThat(read(path).data()).isEqualTo(screen);
        assertThat(read("/tools/v1/rfq-vendors/" + UUID.randomUUID() + "/rfq").status())
                .isEqualTo(404);
        toolLine = UUID.randomUUID().toString();
        assertThat(read(path).status()).isEqualTo(404);
    }

    /** T-36. 화면 응답에서 받는 사람과 승인 기록만 뺀다. */
    @Test
    void agentReadsDraftWithoutRecipientAndApprovals() {
        Draft draft = draft();
        approve(draft, key());
        String path = "/mail-drafts/" + draft.draftId();
        var screen = (ObjectNode) read("/api/v1" + path).data();
        assertThat(screen.path("approvals")).hasSize(1);
        var tool = read("/tools/v1" + path);
        assertThat(tool.body().toString()).doesNotContain("sales@v14.example", "P20101");
        assertThat(tool.data())
                .isEqualTo(screen.without(List.of("to", "recipientCheck", "approvals")));
        assertThat(read("/tools/v1" + path + "?versionNo=1").data()).isEqualTo(tool.data());
        assertThat(read("/tools/v1" + path + "?versionNo=9").status()).isEqualTo(404);

        prepare("REINQUIRY_MAIL", draft.rfqVendorId());
        String empty = value("SELECT draft_id FROM venfit.draft WHERE kind = 'REINQUIRY_MAIL'");
        var unwritten = read("/tools/v1/mail-drafts/" + empty).data();
        assertThat(unwritten.path("versionNo").asInt(-1)).isZero();
        assertThat(unwritten.path("body").asString()).isEmpty();
        toolLine = UUID.randomUUID().toString();
        assertThat(read("/tools/v1" + path).status()).isEqualTo(404);
    }
}
